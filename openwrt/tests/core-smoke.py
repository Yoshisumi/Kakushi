"""Run in a private network namespace with only lo up. No external traffic."""
import http.client
import http.server
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
import threading
import time


class Origin(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(204 if self.path == "/probe" else 200)
        self.end_headers()
        if self.path != "/probe":
            self.wfile.write(b"kakushi-echo")

    def log_message(self, *args):
        pass


def request(port, method, path, body=None, token=None):
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
    headers = {"Authorization": "Bearer " + token} if token else {}
    try:
        conn.request(method, path, json.dumps(body) if body else None, headers)
        response = conn.getresponse()
        return response.status, response.read()
    finally:
        conn.close()


def udp_roundtrip(port):
    with socket.create_connection(("127.0.0.1", port), timeout=10) as control, \
            socket.socket(type=socket.SOCK_DGRAM) as client, \
            socket.socket(type=socket.SOCK_DGRAM) as origin:
        origin.bind(("127.0.0.1", 0))
        origin.settimeout(10)
        client.settimeout(10)
        control.sendall(b"\x05\x01\x00")
        with control.makefile("rb") as stream:
            assert stream.read(2) == b"\x05\x00"
            control.sendall(b"\x05\x03\x00\x01" + bytes(6))
            reply = stream.read(10)
            assert reply[:4] == b"\x05\x00\x00\x01"
            relay = ("127.0.0.1", int.from_bytes(reply[8:10], "big"))
            header = b"\x00\x00\x00\x01\x7f\x00\x00\x01" + origin.getsockname()[1].to_bytes(2, "big")
            client.sendto(header + b"ping", relay)
            data, peer = origin.recvfrom(128)
            assert data == b"ping"
            origin.sendto(b"pong", peer)
            assert client.recv(128) == header + b"pong"


def exercise(home, origin, command):
    token = secrets.token_hex(32)
    port, mixed = 19810, 19811
    probe = f"http://127.0.0.1:{origin}/probe"
    profile = {
        "mixed-port": mixed, "mode": "rule", "allow-lan": False,
        "external-controller": f"127.0.0.1:{port}", "secret": token,
        "profile": {"store-selected": True},
        "proxies": [{"name": name, "type": "direct"} for name in ("A", "B")],
        "proxy-groups": [
            {"name": "Auto", "type": "url-test", "proxies": ["A", "B"],
             "url": probe, "interval": 60, "lazy": False},
            {"name": "Route", "type": "select", "proxies": ["REJECT", "Auto"]},
        ],
        "rules": ["MATCH,Route"],
    }
    cfg = home / "config.yaml"
    cfg.write_text(json.dumps(profile))
    subprocess.run([*command, "-t", "-c", cfg], check=True, cwd=home,
                   timeout=45, capture_output=True)

    def api(method, path, status, body=None):
        code, data = request(port, method, path, body, token)
        assert code == status, (method, path, code, status)
        return json.loads(data) if data else None

    for index, enabled in enumerate((False, True, False, True)):
        env = dict(os.environ, KAKUSHI_URLTEST_PIN=str(int(enabled)))
        proc = subprocess.Popen([*command, "run", "-d", home, "-c", cfg], cwd=home,
                                env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            until = time.monotonic() + 45
            while True:
                assert proc.poll() is None, ("Concord exited", proc.returncode)
                try:
                    if request(port, "GET", "/version")[0] == 401:
                        break
                except ConnectionError:
                    pass
                assert time.monotonic() < until, "controller timeout"
                time.sleep(.15)
            groups = api("GET", "/proxies", 200)["proxies"]
            assert not groups["Auto"].get("fixed")
            if not index:
                api("PUT", "/proxies/Route", 204, {"name": "Auto"})
            assert api("GET", "/proxies/Route", 200)["now"] == "Auto"
            api("PUT", "/proxies/Auto", 204 if enabled else 400, {"name": "B"})
            if enabled:
                assert api("GET", "/proxies/Auto", 200)["fixed"] == "B"
                api("DELETE", "/proxies/Auto", 204)
                assert not api("GET", "/proxies/Auto", 200).get("fixed")
                api("PUT", "/proxies/Auto", 204, {"name": "B"})
            assert request(mixed, "GET", f"http://127.0.0.1:{origin}/echo") == (200, b"kakushi-echo")
            udp_roundtrip(mixed)
            print("PASS controller auth, selector, URL Test pin =", enabled, "HTTP and SOCKS5 UDP", flush=True)
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=15)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
                raise


if __name__ == "__main__":
    assert __debug__ and socket.if_nameindex() == [(1, "lo")]
    binaries = Path(sys.argv[1]).resolve()
    emulator = sys.argv[2:]
    result = subprocess.check_output([*emulator, binaries / "manager", "list"], timeout=30)
    assert "dashboard" in json.loads(result)
    print("PASS manager CLI", flush=True)
    with tempfile.TemporaryDirectory() as tmp, http.server.ThreadingHTTPServer(("127.0.0.1", 0), Origin) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        exercise(Path(tmp), server.server_port, [*emulator, binaries / "concord"])
