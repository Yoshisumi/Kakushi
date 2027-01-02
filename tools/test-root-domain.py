#!/usr/bin/env python3
r"""Exercise Kakushi's Root DNS policy through Linux Concord, using only loopback.

From the project root, with the existing Linux host builds:
  python3 tools/test-root-domain.py build/host/concord-lib/concord \
      --profile build/host/profile-lib/libprofile.so

The Go adapter receives the Android runtime ports. Only its sniffer block is
used on Linux: SOCKS5 supplies the original IP without TPROXY or DNS capture.
"""

import argparse
import ctypes
import hmac
import json
import re
import secrets
import select
import socket
import ssl
import subprocess
import sys
import tempfile
from contextlib import contextmanager
from pathlib import Path


LOCAL = "127.0.0.1"
DOMAIN = "root-domain.kakushi.test"
WRONG_IP = socket.inet_pton(socket.AF_INET, "203.0.113.42")
TIMEOUT = 8


class Failure(Exception):
    """Only fixed test diagnostics may reach the terminal."""


def require(condition, message):
    if not condition:
        raise Failure(message)


def generated_sniffer(library, root, resolver, policy):
    source = root / "profiles" / "test"
    runtime = root / "concord" / "test"
    for path in (source, runtime):
        path.mkdir(parents=True, mode=0o700)
    (source / "config.yaml").write_text("rules: ['MATCH,REJECT']\n" + policy, encoding="ascii")
    request = json.dumps({
        "action": "concord", "directory": str(source), "runtime": str(runtime),
        "transparentPort": 41000, "resolverPort": resolver,
    }).encode()
    exchange = library.profileExchange
    exchange.argtypes = [ctypes.c_char_p, ctypes.c_int]
    exchange.restype = ctypes.c_void_p
    free = ctypes.CDLL(None).free
    free.argtypes = [ctypes.c_void_p]
    free.restype = None
    answer = exchange(request, len(request))
    require(answer, "empty profile bridge response")
    try:
        report = json.loads(ctypes.string_at(answer))
    finally:
        free(answer)
    require("error" not in report, "profile conversion failed")
    # yaml.v3 emits either a block or a flow mapping. Never run the
    # rest of the Android profile, including its upstreams and listeners.
    text = (runtime / "config.yaml").read_text(encoding="utf-8")
    blocks = re.findall(r"^sniffer:(?: \{[^\n]*\}\n|\n(?: +[^\n]+\n)+)", text, re.MULTILINE)
    require(len(blocks) == 1, "missing or ambiguous generated sniffer block")
    return blocks[0]


def read_exact(stream, size):
    data = bytearray()
    while len(data) < size:
        part = stream.recv(size - len(data))
        require(part, "unexpected end of stream")
        data.extend(part)
    return bytes(data)


def start_engine(channel, key, home):
    def receive():
        size = int.from_bytes(read_exact(channel, 4), "little")
        require(0 < size <= 1 << 20, "invalid IPC frame")
        return read_exact(channel, size)

    def send(data):
        channel.sendall(len(data).to_bytes(4, "little") + data)

    nonce = receive()
    require(len(nonce) == 16, "invalid IPC challenge")
    host = secrets.token_bytes(16)

    def proof(role):
        return hmac.digest(key, b"concord-ipc/1" + bytes([role]) + nonce + host, "sha256")

    send(host + proof(2))
    require(hmac.compare_digest(receive(), proof(1)), "IPC authentication failed")
    calls = [
        ("core.hello", {"protocol": {"min": 1, "max": 1},
                        "client": {"name": "app.yoshisumi.kakushi", "version": "0.9.0-alpha-r1"}}),
        ("core.init", {"home": str(home)}),
        ("config.apply", {}),
        ("engine.start", {}),
    ]
    for seq, (method, params) in enumerate(calls, 1):
        send(json.dumps(dict(jsonrpc="2.0", id=seq, method=method, params=params)).encode())
        while (reply := json.loads(receive())).get("id") != seq:
            continue
        require("result" in reply and "error" not in reply, method + " failed")


@contextmanager
def engine(binary, home):
    with socket.socket(socket.AF_UNIX) as listener:
        endpoint = str(home / "host.sock")
        listener.bind(endpoint)
        listener.settimeout(TIMEOUT)
        listener.listen(1)
        proc = subprocess.Popen(
            [binary, endpoint], cwd=home, env={"HOME": str(home), "LANG": "C"},
            stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
        try:
            key = secrets.token_hex(16).encode()
            with proc.stdin:
                proc.stdin.write(key + b"\n")
            with listener.accept()[0] as channel:
                channel.settimeout(TIMEOUT)
                start_engine(channel, key, home)
                yield
        finally:
            try:
                proc.wait(timeout=2)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()


def client_hello():
    output = ssl.MemoryBIO()
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT).wrap_bio(
        ssl.MemoryBIO(), output, server_hostname=DOMAIN,
    )
    try:
        tls.do_handshake()
    except ssl.SSLWantReadError:
        pass
    data = output.read()
    require(data.startswith(b"\x16\x03") and DOMAIN.encode() in data, "missing TLS ClientHello SNI")
    return data


def probe(inbound, hit, miss, port, domain_rule, rewrite):
    hello = client_hello()
    suffix = port.to_bytes(2, "big")
    ip_target = b"\x01" + WRONG_IP + suffix
    name = DOMAIN.encode("ascii")
    domain_target = b"\x03" + bytes([len(name)]) + name + suffix
    greeting = b"\x05\x01\x00"
    accepted = b"\x05\x00"
    with socket.socket() as client:
        client.settimeout(TIMEOUT)
        client.connect((LOCAL, inbound))
        client.sendall(greeting)
        require(read_exact(client, 2) == accepted, "inbound SOCKS5 negotiation failed")
        client.sendall(b"\x05\x01\x00" + ip_target)
        reply = read_exact(client, 4)
        require(reply[:3] == b"\x05\x00\x00" and reply[3] in (1, 4), "inbound CONNECT failed")
        read_exact(client, 6 if reply[3] == 1 else 18)
        client.sendall(hello)

        ready, _, _ = select.select([hit, miss], [], [], TIMEOUT)
        require(ready, "no outbound SOCKS5 connection")
        require(ready == [hit if domain_rule else miss], f"wrong outbound rule on TLS/{port}")
        with ready[0].accept()[0] as stub:
            stub.settimeout(TIMEOUT)
            require(read_exact(stub, 3) == greeting, "unexpected outbound SOCKS5 greeting")
            stub.sendall(accepted)
            expected = domain_target if rewrite else ip_target
            require(read_exact(stub, 4) == b"\x05\x01\x00" + expected[:1], "wrong target address type")
            require(read_exact(stub, len(expected) - 1) == expected[1:], "wrong target address or port")
            stub.sendall(b"\x05\x00\x00\x01" + bytes(6))
            require(read_exact(stub, len(hello)) == hello, "ClientHello changed during relay")


def run_case(binary, library, label, resolver, policy, probes):
    with tempfile.TemporaryDirectory(prefix="root-domain-") as directory:
        root = Path(directory).resolve()
        sniffer = generated_sniffer(library, root, resolver, policy)
        with socket.create_server((LOCAL, 0)) as hit, socket.create_server((LOCAL, 0)) as miss, \
                socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as dns:
            dns.bind((LOCAL, 0))
            upstream = f"udp://{LOCAL}:{dns.getsockname()[1]}"
            with socket.socket() as reserved:
                reserved.bind((LOCAL, 0))
                inbound = reserved.getsockname()[1]
                (root / "config.yaml").write_text(sniffer + f"""mode: rule
allow-lan: false
bind-address: {LOCAL}
socks-port: {inbound}
dns:
  enable: true
  enhanced-mode: redir-host
  nameserver: ['{upstream}']
  default-nameserver: ['{upstream}']
proxies:
  - {{name: matched, type: socks5, server: {LOCAL}, port: {hit.getsockname()[1]}}}
  - {{name: unmatched, type: socks5, server: {LOCAL}, port: {miss.getsockname()[1]}}}
rules:
  - DOMAIN,{DOMAIN},matched
  - MATCH,unmatched
""", encoding="ascii")
            with engine(binary, root):
                for port, domain_rule, rewrite in probes:
                    probe(inbound, hit, miss, port, domain_rule, rewrite)
                    require(not select.select([dns], [], [], 0)[0], "unexpected DNS lookup")
                    print(f"PASS {label} TLS/{port}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("concord", type=Path, help="Linux Concord host executable")
    parser.add_argument("--profile", type=Path, required=True, help="Linux HOST_JNI=1 libprofile.so")
    args = parser.parse_args()
    label = "host inputs"
    try:
        binary = args.concord.resolve(strict=True)
        library = ctypes.CDLL(str(args.profile.resolve(strict=True)))
        cases = [
            ("no DNS capture", 0, "", [(443, False, False)]),
            ("explicit opt-out", 41001, "sniffer: {enable: false}\n", [(443, False, False)]),
            ("rule only", 41001,
             "sniffer: {enable: true, parse-pure-ip: true, override-destination: false}\n",
             [(443, True, False)]),
            ("Root DNS default", 41001, "", [(443, True, True), (8443, True, True), (9443, False, False)]),
        ]
        for label, resolver, policy, probes in cases:
            run_case(binary, library, label, resolver, policy, probes)
    except Failure as exc:
        sys.exit(f"FAIL {label}: {exc}")
    except Exception as exc:
        sys.exit(f"FAIL {label}: {type(exc).__name__}")


if __name__ == "__main__":
    main()
