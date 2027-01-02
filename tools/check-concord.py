"""Check synthetic Clash profiles without real subscriptions or proxy listeners."""

import argparse
import hmac
import json
import secrets
import socket
import subprocess
import tempfile
import uuid
from pathlib import Path


def cases():
    token = secrets.token_hex(16)
    uid = str(uuid.uuid4())
    yield "rules", """mode: rule
rules:
  - DOMAIN-SUFFIX,example.test,DIRECT
  - PROCESS-NAME,app.yoshisumi.kakushi,DIRECT
  - IP-CIDR,192.0.2.0/24,REJECT,no-resolve
  - MATCH,DIRECT
"""
    yield "inline rules", """rule-providers:
  sample: {type: inline, behavior: domain, payload: [example.test]}
rules: ['RULE-SET,sample,REJECT', 'MATCH,DIRECT']
"""
    inline = """proxy-providers:
  sample:
    type: inline
    payload: [{name: demo, type: socks5, server: 192.0.2.1, port: 1080}]
proxy-groups: [{name: grp, type: select, use: [sample]}]
rules: ['MATCH,grp']
"""
    yield "inline nodes", inline
    yield "override-expr", inline.replace("    payload:", """    override:
      override-expr: ['.udp = true']
    payload:""")
    yield "geodata-mode", "geodata-mode: true\n"
    yield "TUN gvisor", "tun: {enable: true, stack: gvisor}\n"
    yield "smart options", "proxy-groups: [{name: grp, type: smart, proxies: [DIRECT], uselightgbm: true}]\n"
    yield "dialer-proxy", """proxies:
  - {name: one, type: socks5, server: 192.0.2.1, port: 1080}
  - {name: two, type: socks5, server: 192.0.2.2, port: 1080, dialer-proxy: one}
rules: ['MATCH,two']
"""
    yield "fake-ip", """dns:
  enable: true
  enhanced-mode: fake-ip
  fake-ip-range: 198.18.0.1/16
  nameserver: [192.0.2.53]
  fake-ip-filter: ['+.example.test']
"""
    yield "TUN stack", "tun: {enable: true, stack: gvisor, include-package: [app.yoshisumi.kakushi]}\n"
    yield "port 80", "port: 80\n"
    yield "DNS DHCP", "dns: {enable: true, nameserver: ['dhcp://wlan0']}\n"
    yield "unknown rule", "rules: ['UNKNOWN,example.test,DIRECT']\n"
    yield "bad port rule", "rules: ['DST-PORT,70000,REJECT']\n"
    yield "missing target", "rules: ['MATCH,missing']\n"
    yield "URL rule", "rules: ['URL-REGEX,example,REJECT']\n"
    for group in ("select", "fallback", "url-test", "load-balance", "smart", "relay"):
        yield group, (
            "proxy-groups:\n"
            f"  - {{name: grp, type: {group}, proxies: [DIRECT, REJECT], "
            "url: 'https://example.test/', interval: 300}\nrules: ['MATCH,grp']\n"
        )
    for name, opts in [
        ("http", ""), ("socks5", ""),
        ("ss", f"cipher: aes-128-gcm, password: '{token}'"),
        ("ss-192", f"cipher: aes-192-gcm, password: '{token}'"),
        ("vmess", f"uuid: '{uid}', alterId: 0, cipher: auto"),
        ("vless", f"uuid: '{uid}', tls: true"),
        ("trojan", f"password: '{token}'"),
        ("anytls", f"password: '{token}'"),
        ("hysteria2", f"password: '{token}'"),
        ("tuic", f"uuid: '{uid}', password: '{token}'"),
        ("trusttunnel", f"username: demo, password: '{token}'"),
        ("naive", f"username: demo, password: '{token}'"),
        ("sudoku", f"key: '{token}'"),
        ("unknown", ""),
    ]:
        kind = "ss" if name == "ss-192" else name
        yield name, (
            "proxies:\n"
            f"  - {{name: node, type: {kind}, server: example.test, port: 443, {opts}}}\n"
            "proxy-groups: [{name: grp, type: select, proxies: [node]}]\nrules: ['MATCH,grp']\n"
        )


def check(binary, directory):
    result = subprocess.run(
        [binary, "-t", "--android", "-c", "config.yaml"], cwd=directory, env={"HOME": str(directory), "LANG": "C"},
        capture_output=True, timeout=15,
    )
    if result.returncode not in (0, 1):
        raise RuntimeError(f"Unexpected validator status: {result.returncode}")
    report = json.loads(result.stdout)
    if result.returncode and "error" in report:
        return "reject"
    return summarize(report["warnings"])


def summarize(warnings):
    return ", ".join(sorted({f"{w['level']}:{w['code']}" for w in warnings})) or "ok"


def apply_concord(binary, root):
    """Desktop embedding check. Only config.apply, never engine.start or tun.start."""
    with socket.socket(socket.AF_UNIX) as listener:
        address = str(root / "host.sock")
        listener.bind(address)
        listener.settimeout(5)
        listener.listen(1)
        proc = subprocess.Popen([binary, address], env={"HOME": str(root)}, cwd=root,
                                stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            key = secrets.token_hex(16).encode()
            proc.stdin.write(key + b"\n")
            proc.stdin.close()
            with listener.accept()[0] as channel, channel.makefile("rb") as reader:
                channel.settimeout(8)

                def receive():
                    size = int.from_bytes(reader.read(4), "little")
                    if not 0 < size <= 2**20:
                        raise RuntimeError("Invalid IPC frame size")
                    data = reader.read(size)
                    if len(data) != size:
                        raise RuntimeError("Incomplete IPC frame")
                    return data

                def send(data):
                    channel.sendall(len(data).to_bytes(4, "little") + data)

                # Host side of concord/crates/ipc/src/auth.rs; one random key per process.
                nonce = receive()
                if len(nonce) != 16:
                    raise RuntimeError("Invalid nonce")
                host = secrets.token_bytes(16)

                def proof(role):
                    return hmac.digest(key, b"concord-ipc/1" + bytes([role]) + nonce + host, "sha256")

                send(host + proof(2))
                if not hmac.compare_digest(receive(), proof(1)):
                    raise RuntimeError("Invalid IPC proof")
                calls = [
                    ("core.hello", {"protocol": {"min": 1, "max": 1},
                                    "client": {"name": "app.yoshisumi.kakushi", "version": "0.9.0-alpha-r1"}}),
                    ("core.init", {"home": str(root)}),
                    ("config.apply", {}),
                ]
                for seq, (method, params) in enumerate(calls, 1):
                    send(json.dumps(dict(jsonrpc="2.0", id=seq, method=method, params=params)).encode())
                    while (result := json.loads(receive())).get("id") != seq:
                        continue
                    if "error" in result:
                        error = result["error"]
                        if method == "config.apply" and error.get("code") == -32011:
                            return "reject+fallback" if error["data"].get("fellBack") else "reject"
                        raise RuntimeError(f"{method} failed")
                return summarize(result["result"]["warnings"])
        finally:
            try:
                proc.wait(timeout=2)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("concord", type=Path)
    parser.add_argument("--apply", action="store_true", help="also check proxy construction via Linux Concord IPC")
    args = parser.parse_args()
    print("case\tConcord (--android)" + ("\tConcord (apply)" if args.apply else ""))
    for name, profile in cases():
        row = [name]
        with tempfile.TemporaryDirectory() as directory:
            (Path(directory) / "config.yaml").write_text(profile, encoding="utf-8")
            row.append(check(args.concord.resolve(strict=True), directory))
        if args.apply:
            with tempfile.TemporaryDirectory() as directory:
                (Path(directory) / "config.yaml").write_text(profile, encoding="utf-8")
                row.append(apply_concord(args.concord.resolve(strict=True), Path(directory)))
        print(*row, sep="\t")


if __name__ == "__main__":
    main()
