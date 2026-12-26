#!/usr/bin/env python3
"""Exercise real OpenWrt tools, rpcd, Concord and forwarding, offline.

Run unprivileged on a Linux test host with user namespaces enabled:
python3 tests/full-router.py ROOTFS FIXTURES OUT [--package | --upgrade]
FIXTURES holds signed base and kmods/ indexes and their ip-full, TProxy dependencies.
The outer process creates disposable user, mount, PID and network namespaces.
"""
import base64
from contextlib import closing
import hashlib
import http.client
import http.server
import json
import os
from pathlib import Path
import select
import shutil
import socket
import ssl
import struct
import subprocess as sp
import sys
import tempfile
import threading
import time
from urllib.parse import parse_qs, urlencode, urlsplit


SCRIPT = Path(__file__).resolve()
LAN = "192.168.56.1"
CLIENT = "192.168.56.2"
WAN = "93.184.216.1"
DEST = "93.184.216.2"
PORT = 20971
MANAGER = "/usr/libexec/kakushi/manager"
ANDROID_CP = os.environ.get("KAKUSHI_ANDROID_CP")
JAVA = os.environ.get("KAKUSHI_JAVA")
PROBE_URL = "http://www.gstatic.com/generate_204"
PROFILE = f"""mode: rule
ipv6: false
hosts:
  www.gstatic.com: {DEST}
proxies:
  - name: First
    type: direct
  - name: Second
    type: direct
proxy-groups:
  - name: Route
    type: select
    proxies: [DIRECT, REJECT]
  - name: Auto
    type: url-test
    proxies: [First, Second]
    url: {PROBE_URL}
    interval: 3600
rules: ['MATCH,Route']
"""


def run(*cmd, data=b"", check=True):
    p = sp.run(cmd, input=data, capture_output=True, timeout=25)
    if check and p.returncode:
        if cmd[0] == "chroot" and cmd[2] in ("apk", "opkg", "usign"):
            print(p.stderr.decode(errors="replace")[-800:], flush=True)
        raise RuntimeError(f"{Path(cmd[0]).name}: exit {p.returncode}")
    return p.stdout


def wait_for(fn, label, timeout=12):
    start = time.monotonic()
    while time.monotonic() - start < timeout:
        if value := fn():
            return value
        time.sleep(0.12)
    raise RuntimeError("timeout: " + label)


class Probe(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def do_HEAD(self):
        if self.path != "/generate_204" or self.headers.get("Host") not in ("www.gstatic.com", "www.gstatic.com:80"):
            self.close_connection = True
            return
        self.send_response(204)
        self.end_headers()


def echo():
    # Only the isolated WAN peer owns DEST; the test profile resolves the public probe here.
    probes = http.server.ThreadingHTTPServer((DEST, 80), Probe)
    threading.Thread(target=probes.serve_forever, daemon=True).start()
    with socket.create_server((DEST, PORT)) as tcp, socket.socket(type=socket.SOCK_DGRAM) as udp:
        udp.bind((DEST, PORT))
        print("ready", flush=True)
        while True:
            ready, _, _ = select.select([tcp, udp], [], [])
            if tcp in ready:
                conn, peer = tcp.accept()
                with conn:
                    if conn.recv(128):
                        conn.sendall(peer[0].encode())
            if udp in ready:
                _, peer = udp.recvfrom(128)
                udp.sendto(peer[0].encode(), peer)


def client():
    request = json.load(sys.stdin)
    if "traffic" in request:
        for proto in [socket.SOCK_STREAM, socket.SOCK_DGRAM]:
            with socket.socket(type=proto) as s:
                s.settimeout(3)
                s.connect((DEST, PORT))
                s.sendall(b"hello")
                actual = s.recv(128).decode()
                if actual != request["traffic"]:
                    sys.exit(20 + int(proto))
        return
    address = urlsplit(request["url"])
    assert address.hostname == LAN and address.port == 9090 and address.path == "/ui/"
    setup = parse_qs(address.fragment.split("?", 1)[1])
    assert setup["port"] == ["9090"]
    key = setup["secret"][0]
    assert len(key) == 64

    def call(path, code, auth=True, body=None, method="GET"):
        c = http.client.HTTPConnection(LAN, address.port, timeout=7)
        h = {"Authorization": "Bearer " + key} if auth else {}
        if body:
            h["Content-Type"] = "application/json"
        c.request("PUT" if body else method, path, body, h)
        r = c.getresponse()
        data = r.read()
        c.close()
        if r.status != code:
            sys.exit(30)
        return data
    def automatic(fixed=None):
        group = json.loads(call("/proxies", 200))["proxies"]["Auto"]
        assert group["now"] in group["all"]
        if fixed is None:
            assert not group.get("fixed")
        else:
            assert group["fixed"] == group["now"] == fixed

    auto = "/proxies/Auto"
    choice_body = json.dumps({"name": "Second"})
    if "urltest_pin" in request:
        automatic()
        if request["urltest_pin"]:
            call(auto, 204, body=choice_body)
            automatic("Second")
            call(auto, 204, method="DELETE")
            automatic()
            call(auto, 204, body=choice_body)
            automatic("Second")
        else:
            call(auto, 403, body=choice_body)
            automatic()
        return

    assert b"<script" in call("/ui/", 200, False)
    call("/proxies", 401, False)
    assert "version" in json.loads(call("/version", 200))
    for choice in ("REJECT", "DIRECT"):
        call("/proxies/Route", 204, body=json.dumps({"name": choice}))
        assert json.loads(call("/proxies", 200))["proxies"]["Route"]["now"] == choice

    def probe_query(url=PROBE_URL, timeout=5000):
        return "?" + urlencode({"url": url, "timeout": timeout})

    query = probe_query()
    node = "/proxies/First/delay"
    group = "/group/Auto/delay"
    provider = "/providers/proxies/Fixture/healthcheck"
    member = "/providers/proxies/Fixture/Third/healthcheck"
    call(auto, 403, body=choice_body)
    automatic()
    for path in (node, group, member):
        call(path + query, 401, False)
        call(path + probe_query("http://127.0.0.1/generate_204"), 400)
    call(node + probe_query(PROBE_URL + "/other"), 400)
    for timeout in (0, 32768, "bad"):
        call(node + probe_query(timeout=timeout), 400)
    call(node + query + "&timeout=1", 400)
    call(group + "?timeout=5000", 400)
    call(group + query + "&url=" + PROBE_URL, 400)
    call(provider, 401, False)
    call(provider + query, 400)
    automatic()
    assert json.loads(call(node + query, 200))["delay"] > 0
    delays = json.loads(call(group + query, 200))
    assert set(delays) == {"First", "Second"} and all(ms > 0 for ms in delays.values())
    automatic()

    def members():
        return json.loads(call("/providers/proxies", 200))["providers"]["Fixture"]["proxies"]

    # Concord loads file providers asynchronously, including after hot reload.
    third, = wait_for(members, "provider members", timeout=5)
    assert third["name"] == "Third"
    call(provider, 204)
    assert members()[0]["extra"][PROBE_URL]["history"][-1]["delay"] > 0
    assert json.loads(call(member + query, 200))["delay"] > 0
    assert json.loads(call("/group/FromProvider/delay" + query, 200))["Third"] > 0
    automatic()


def paired_client():
    """An independent Android wire client, in the LAN client's network namespace."""
    request = json.load(sys.stdin)
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    tls.check_hostname = False
    # Peer trust is the invitation's SPKI pin, not a public CA.
    tls.verify_mode = ssl.CERT_NONE
    tls.load_cert_chain(request["cert"], request["key"])
    def exact(n):
        data = stream.read(n)
        assert len(data) == n
        return data
    def frame():
        n, = struct.unpack(">I", exact(4))
        assert 2 <= n <= 384 * 1024
        return json.loads(exact(n))
    with socket.create_connection((request.get("host", LAN), 42570), timeout=13) as sock:
        with tls.wrap_socket(sock) as conn, conn.makefile("rb") as stream:
            pub = run("openssl", "x509", "-inform", "DER", "-pubkey", "-noout", data=conn.getpeercert(True))
            key = run("openssl", "pkey", "-pubin", "-outform", "DER", data=pub)
            assert hashlib.sha256(key).hexdigest() == request["pin"]
            if "offer" in request:
                endpoint, pin, nonce, code = request["offer"].removeprefix("kakushi://pair/#").split("!")
                assert pin == request["pin"] and endpoint == LAN + ":42570"
                def utf(s):
                    b = s.encode()
                    return struct.pack(">H", len(b)) + b
                conn.sendall(struct.pack(">I", 0x4b500101) + utf(code) + utf(nonce) + utf("Kakushi 手机"))
                assert exact(1) == b"\x01"
                assert exact(int.from_bytes(exact(2), "big")) == b"Kakushi for OpenWrt"
                if not request.get("disconnect"):
                    conn.sendall(b"\x01")
                    assert exact(1) == b"\x01"
                return
            msg = request["command"]
            payload = json.dumps(msg, separators=(",", ":")).encode()
            kind = 0x4b500103 if "args" in msg else 0x4b500102
            conn.sendall(struct.pack(">II", kind, len(payload)) + payload)
            if msg.get("bytes"):
                assert frame() == {"ready": True}
                conn.sendall(PROFILE.encode())
            print(json.dumps(frame()))


def test_pair(root, inside, lan):
    def rpc(op, **args):
        # Never put an invite, code or approval handle in process arguments.
        query = json.dumps({"op": op, "data": json.dumps(args)})
        if op in ("status", "invite", "disable", "enable", "cancel"):
            reply = json.loads(inside("ubus", "call", "luci.kakushi", "pair", query))
        else:
            reply = json.loads(inside(MANAGER, "pair-rpc", data=query.encode()))
        if reply.get("ok") is not True:
            raise RuntimeError("pair " + op + ": " + str(reply.get("error", "no reply")))
        return reply
    state = rpc("status")
    assert not state["enabled"] and state["peers"] == [] and state["local"] == LAN + ":42570"
    assert not (root / "etc/rc.d/S99kakushi-pair").exists()
    identities = root / "etc/kakushi/devices"
    assert (identities / "identity").stat().st_mode & 0o777 == 0o600
    folder = root.parent / "test-client"
    folder.mkdir(mode=0o700)
    cert, key = str(folder / "client.crt"), str(folder / "client.key")
    run("openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes",
        "-subj", "/CN=Kakushi", "-keyout", key, "-out", cert, "-days", "1")
    pub = run("openssl", "x509", "-in", cert, "-pubkey", "-noout")
    pin = hashlib.sha256(run("openssl", "pkey", "-pubin", "-outform", "DER", data=pub)).hexdigest()
    args = (*lan, sys.executable, "-IB", SCRIPT, "paired")
    def payload(**kw):
        return json.dumps(dict(cert=cert, key=key, pin=state["pin"], **kw)).encode()
    def command(op, **kw):
        obj = json.loads(run(*args, data=payload(command=dict(op=op, **kw))))
        if "error" in obj:
            raise RuntimeError("remote " + op + " failed")
        return obj
    if ANDROID_CP:
        # Ephemeral identity and invitations stay on private pipes.
        cert_der = run("openssl", "x509", "-in", cert, "-outform", "DER")
        key_der = run("openssl", "pkcs8", "-in", key, "-topk8", "-nocrypt", "-outform", "DER")
        identity = b"".join(struct.pack(">I", len(b)) + b for b in (cert_der, key_der))
        java = (*lan, JAVA, "-XX:-UsePerfData", "-classpath", ANDROID_CP, "app.yoshisumi.kakushi.AndroidPeer")
        def write(client, text):
            client.stdin.write(identity + struct.pack(">H", len(text)) + text.encode("ascii"))
            client.stdin.close()
        for url in ("", "https://example.org/pair", "tcp://example.org:4443"):
            rpc("invite", port=42570, public=url)
            with sp.Popen((*java, "join"), stdin=sp.PIPE, stdout=sp.DEVNULL) as client:
                write(client, rpc("status")["invite"]["link"])
                p = wait_for(lambda: rpc("status").get("pending"), "Android join")
                assert p["pin"] == pin and p["name"] == "Android JVM"
                rpc("approve", id=p["id"])
                assert client.wait(timeout=20) == 0
            rpc("remove", id="in:" + pin)
        with sp.Popen((*java, "host"), stdin=sp.PIPE, stdout=sp.PIPE) as client:
            write(client, state["pin"])
            assert select.select([client.stdout], [], [], 10)[0]
            size = int.from_bytes(client.stdout.read(2), "big")
            assert 0 < size <= 540
            rpc("join", link=client.stdout.read(size).decode("ascii"))
            wait_for(lambda: rpc("status")["join"] == "success", "join Android")
            ticket = rpc("control", id="out:" + pin, request={"op":"status"})["ticket"]
            wait_for(lambda: rpc("result", id=ticket).get("phase") == "idle", "control Android")
            assert client.wait(timeout=10) == 0
            rpc("remove", id="out:" + pin)
        print("PASS Android JVM device protocol: LAN, WebSocket upstream, TCP, remote management, reverse pairing", flush=True)
    for url in ("https://example.org/kakushi", "tcp://example.org:4443"):
        rpc("invite", port=42570, public=url)
        invitation = rpc("status")["invite"]
        assert invitation["link"].startswith("kakushi://pair/#" + url + "!")
        assert 290 <= invitation["seconds"] <= 300 and base64.b64decode(invitation["qr"]).startswith(b"\x89PNG")
        rpc("cancel")
    for drop in (True, False):
        rpc("invite", port=42570, public="")
        offer = rpc("status")["invite"]["link"]
        with sp.Popen(args, stdin=sp.PIPE, stdout=sp.DEVNULL) as client:
            client.stdin.write(payload(offer=offer, disconnect=drop))
            client.stdin.close()
            pending = wait_for(lambda: rpc("status").get("pending"), "pairing confirmation")
            assert pending["name"] == "Kakushi 手机" and pending["pin"] == pin
            assert not rpc("status")["peers"]
            rpc("approve", id=pending["id"])
            assert client.wait(timeout=10) == 0
        state = rpc("status")
        assert "invite" not in state and state["enabled"] == (not drop)
        if drop:
            assert state["peers"] == []
    assert (identities / "peers.json").stat().st_mode & 0o777 == 0o600
    assert len(state["peers"]) == 1 and state["peers"][0]["id"] == "in:" + pin
    assert offer.encode() not in (identities / "peers.json").read_bytes()
    status = command("status")
    assert status["management"] and status["phase"] == "idle"
    # Keep the control UI closed during the outage. Recovery must not depend
    # on a status RPC, a fresh invitation or a user toggling the service.
    def listening(address):
        with socket.socket() as s:
            s.settimeout(0.3)
            return s.connect_ex((address, 42570)) == 0
    for old, new in ((LAN, "192.168.56.10"), ("192.168.56.10", LAN)):
        run("ip", "addr", "del", old + "/24", "dev", "br-lan")
        time.sleep(2.2)  # span two listener health checks
        run("ip", "addr", "add", new + "/24", "dev", "br-lan")
        wait_for(lambda: listening(new), "pair listener after LAN change")
        reply = json.loads(run(*args, data=payload(host=new, command={"op": "status"})))
        assert reply["management"] and reply["phase"] == "idle"
    assert rpc("status")["enabled"]
    print("PASS paired mTLS after LAN loss, renumbering and return, no LuCI or new invite", flush=True)
    run("ip", "addr", "del", LAN + "/24", "dev", "br-lan")
    with socket.socket() as occupied:
        occupied.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        time.sleep(2.2)
        occupied.bind(("0.0.0.0", 42570))
        occupied.listen(1)
        run("ip", "addr", "add", LAN + "/24", "dev", "br-lan")
        time.sleep(1.2)
        pending = rpc("status")
        assert pending["enabled"] and not pending["local"]
    wait_for(lambda: listening(LAN), "pair port released")
    assert command("status")["management"]
    print("PASS control stays enabled while the original port is busy and recovers on release", flush=True)
    # Only the disposable router's daemon, in its own PID namespace.
    daemon, = [path.parent for path in Path("/proc").glob("[0-9]*/cmdline")
               if path.read_bytes().split(b"\0")[:2] == [MANAGER.encode(), b"pair-serve"]]
    assert os.getpid() == 1 and (daemon / "exe").samefile(root / MANAGER[1:])
    os.kill(int(daemon.name), 9)
    wait_for(lambda: not daemon.exists() and listening(LAN), "pair procd respawn")
    status = command("status")
    assert status["management"] and status["phase"] == "idle"
    print("PASS same-boot recovery after unexpected pairing daemon exit", flush=True)
    assert command("profiles", view=status["view"])["total"] == 0
    command("profiles.add", args={"name": "Mobile"}, bytes=len(PROFILE.encode()))
    profiles = command("profiles.list", args={}, bytes=0)["data"]
    assert profiles["total"] == 1 and profiles["idle"]
    command("profiles.select", args={"view": profiles["view"], "id": profiles["rows"][0]["id"]}, bytes=0)
    assert command("status")["canStart"]
    rpc("disable")
    assert not rpc("status")["enabled"]
    inside("/etc/init.d/kakushi-pair", "stop")
    wait_for(lambda: not (root / "tmp/run/kakushi-pair/rpc").exists(), "pair shutdown")
    after = rpc("status")
    assert not after["enabled"] and after["pin"] == state["pin"] and after["peers"] == state["peers"]
    rpc("enable", port=42570, public="")
    assert command("status")["canStart"]
    print("PASS pairing, public invites, mTLS, disconnect before receipt, profile push, restart and opt-in", flush=True)
    def revoke():
        rpc("remove", id="in:" + pin)
        assert not rpc("status")["enabled"] and not rpc("status")["peers"]
        with socket.socket() as s:
            assert s.connect_ex((LAN,42570)) != 0
        print("PASS last-device revocation shuts down listener", flush=True)
    return command, revoke


def router(root, fixtures, out, package, upgrade):
    assert os.geteuid() == 0 and os.getpid() == 1 and socket.if_nameindex() == [(1, "lo")]
    os.environ.clear()
    os.environ.update(PATH="/usr/sbin:/usr/bin:/sbin:/bin", HOME="/root", TMPDIR="/tmp")
    opkg = (root / "bin/opkg").is_file()
    procs = []
    def spawn(*args):
        p = sp.Popen(args, stdin=sp.DEVNULL, stdout=sp.PIPE, stderr=sp.DEVNULL)
        procs.append(p)
        return p
    def inside(*args, **kw):
        return run("chroot", root, *args, **kw)
    def ip(*args):
        run("ip", *args)
    def link(local, peer, host, addr):
        p = spawn("unshare", "-n", "sleep", "300")
        wait_for(lambda: os.readlink(f"/proc/{p.pid}/ns/net") != os.readlink("/proc/self/ns/net"), "netns")
        ip("link", "add", local, "type", "veth", "peer", "name", peer)
        ip("link", "set", peer, "netns", str(p.pid))
        ip("addr", "add", host + "/24", "dev", local)
        ip("link", "set", local, "up")
        prefix = ("nsenter", "-t", str(p.pid), "-n")
        for cmd in [("link", "set", "lo", "up"), ("link", "set", peer, "up"),
                    ("addr", "add", addr + "/24", "dev", peer), ("route", "add", "default", "via", host)]:
            run(*prefix, "ip", *cmd)
        return prefix
    def pid():
        pids = [int(p.parent.name) for p in Path("/proc").glob("[0-9]*/comm")
                if p.read_text().strip() == "concord"]
        assert len(pids) == 1
        return pids[0]
    def test_client(**payload):
        run(*lan, sys.executable, "-IB", SCRIPT, "client", data=json.dumps(payload).encode())
    def controller_denies_pin():
        config = json.loads((home / "config.yaml").read_bytes())
        headers = {"Authorization": "Bearer " + config["secret"], "Content-Type": "application/json"}
        with closing(http.client.HTTPConnection("127.0.0.1", 9090, timeout=7)) as conn:
            conn.request("GET", "/proxies", headers=headers)
            reply = conn.getresponse()
            assert reply.status == 200
            assert "Second" in json.loads(reply.read())["proxies"]["Auto"]["all"]
            conn.request("PUT", "/proxies/Auto", json.dumps({"name": "Second"}), headers)
            reply = conn.getresponse()
            reply.read()
            assert reply.status == 400, "expected Concord to reject manual selection"
    ip("link", "set", "lo", "up")
    Path("/proc/sys/net/ipv4/ip_forward").write_text("1\n")
    lan = link("br-lan", "lan-peer", LAN, CLIENT)
    remote = link("wan0", "wan-peer", WAN, DEST)
    server = spawn(*remote, sys.executable, "-IB", SCRIPT, "echo")
    assert select.select([server.stdout], [], [], 5)[0] and server.stdout.readline().strip() == b"ready"
    test_client(traffic=CLIENT)
    run("mount", "-t", "proc", "proc", root / "proc")
    for name in ("null", "random", "urandom", "zero"):
        device = root / "dev" / name
        device.touch()
        run("mount", "--bind", "/dev/" + name, device)
    shutil.copytree(fixtures, root / "fixtures")
    for directory in ("tmp/run/ubus", "tmp/lock", "tmp/opkg-lists"):
        (root / directory).mkdir(exist_ok=True, parents=True)
    stub = root / "usr/share/rpcd/ucode/test.lan"
    stub.write_text("return {'network.interface': {status:{ args:{'interface':''}, call:function() {return {l3_device:'br-lan'};} }}};")
    inside('nft','-f','-',data=b'add table inet fw4\nadd chain inet fw4 input\nadd chain inet fw4 forward\n')
    (root / 'dev/net').mkdir(exist_ok=True)
    (root / 'dev/net/tun').touch()
    run('mount','--bind','/dev/net/tun',root/'dev/net/tun')
    spawn("chroot", root, "ubusd")
    wait_for(lambda: (root / "tmp/run/ubus/ubus.sock").is_socket(), "ubus")
    # Non-PID-1 procd attaches only to this disposable ubus, without booting the OS.
    spawn("chroot", root, "procd", "-S")
    wait_for(lambda: b"service" in inside("ubus", "list", check=False), "procd")
    inside("/etc/init.d/rpcd", "start")
    wait_for(lambda: b"session" in inside("ubus", "list", check=False), "rpcd")
    apk = ("apk", "--no-network", "--repositories-file", "/dev/null",
           "--repository", "/fixtures/packages.adb", "--repository", "/fixtures/kmods/packages.adb", "--repository", "/fixtures/packages/packages.adb")
    if opkg:
        dependencies = []
        for feed in ("base", "kmods", "packages"):
            inside("usign", "-V", "-P", "/etc/opkg/keys", "-m", f"/fixtures/{feed}/Packages")
            directory = root / "fixtures" / feed
            index = (directory / "Packages").read_text().split("\n\n")
            for f in sorted(directory.glob("*.ipk")):
                entry, = [p for p in index if "\nFilename: " + f.name + "\n" in p]
                assert "\nSHA256sum: " + hashlib.sha256(f.read_bytes()).hexdigest() + "\n" in entry
                dependencies.append(f"/fixtures/{feed}/{f.name}")
        inside("opkg", "install", *dependencies)
    else:
        inside("apk", "verify", "/fixtures/packages.adb", "/fixtures/kmods/packages.adb")
        inside(*apk, "add", "ip-full")
        inside(*apk,"add","--no-scripts","kmod-nft-tproxy","kmod-tun","kmod-nft-socket","kmod-inet-diag","kmod-dummy")
    def install(directory):
        bundle, = directory.glob("luci-app-kakushi_*.ipk" if opkg else "luci-app-kakushi-*.apk")
        shutil.copyfile(bundle, root / "fixtures" / bundle.name)
        if opkg:
            inside("opkg", "install", "/fixtures/" + bundle.name)
        else:
            inside(*apk, "add", "--allow-untrusted", "/fixtures/" + bundle.name)
        assert (root / "etc/rc.d/S99kakushi").is_symlink()
        if directory != out:
            return
        for name, src in [(MANAGER, "manager"), ("/usr/libexec/kakushi/concord", "concord"),
                          ("/usr/share/kakushi/zashboard.zip", "zashboard.zip")]:
            assert (root / name[1:]).read_bytes() == (out / src).read_bytes()
    if upgrade:
        install(out / 'previous')
        section = 'config' if inside('uci', '-q', 'get', 'kakushi.config', check=False).strip() else 'main'
        inside('uci','set',f'kakushi.{section}.enabled=0')
        inside('uci','commit','kakushi')
    install(out)
    assert inside('uci', 'get', 'kakushi.mixin.api_listen').strip() == b'127.0.0.1:9090'
    if upgrade:
        assert inside('uci', 'get', 'kakushi.config.enabled').strip() == b'0'
    wait_for(lambda:b'luci.kakushi' in inside('ubus','list',check=False),'RPC')
    def rpc(method):return json.loads(inside('ubus','call','luci.kakushi',method))
    def service(action):return inside('/etc/init.d/kakushi',action)
    assert not rpc('state')['running']
    print('PASS package, rpcd, disabled by default',flush=True)
    paired, revoke = test_pair(root, inside, lan)
    home = root / 'etc/kakushi/run'
    run('openssl', 'req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:P-256', '-nodes',
        '-subj', '/CN=localhost', '-keyout', home / 'demo.key', '-out', home / 'demo.crt', '-days', '1')
    profile = PROFILE + f"""listeners:
  - name: Secure
    type: mixed
    listen: {LAN}
    port: 24443
    udp: false
    certificate: /etc/nikki/run/demo.crt
    private-key: /etc/nikki/run/demo.key
"""
    cfg=root/'etc/kakushi/profiles/demo.yaml'; cfg.parent.mkdir(exist_ok=True);cfg.write_text(profile)
    def edit(data, offset, last, session='', path='/etc/kakushi/profiles/demo.yaml'):
        request = dict(path=path, data=data, offset=offset, last=last, id=session)
        return json.loads(inside('ubus','call','luci.kakushi','edit_chunk',json.dumps(request)))
    chunk = edit('# test\n', 0, False)
    assert chunk['success'] and chunk['offset'] == 7 and cfg.read_text() == profile
    assert not edit(profile, 7, True, 'wrong').get('success')
    assert not edit(profile, 0, True, path='/etc/config/kakushi').get('success')
    assert edit(profile, 7, True, chunk['id'])['success']
    assert cfg.read_text() == '# test\n' + profile and cfg.stat().st_mode & 0o777 == 0o600
    assert edit(profile, 0, True)['success'] and cfg.read_text() == profile
    print('PASS editor staging, interrupted and invalid saves leave original intact',flush=True)
    hits = []
    class Remote(http.server.BaseHTTPRequestHandler):
        def log_message(self, *args): pass
        def do_GET(self):
            hits.append((self.path, self.headers.get('X-Example')))
            if self.path == '/data':
                self.send_response(200)
                self.send_header('Subscription-Userinfo','upload=1; download=2; total=100')
                self.end_headers()
                self.wfile.write(b'proxies: []\n')
            else:
                self.send_response(302)
                self.send_header('Location','/data' if self.path == '/start' else f'http://{LAN}:{self.server.server_port}/data')
                self.end_headers()
    with http.server.HTTPServer(('',0),Remote) as httpd:
        threading.Thread(target=httpd.serve_forever,daemon=True).start()
        base = f'http://127.0.0.1:{httpd.server_port}'
        for item in ['demo=subscription','demo.url='+base+'/start','example=subscription_header',
                     'example.subscription=demo','example.name=X-Example','example.value=ok']:
            inside('uci','set','kakushi.'+item)
        inside('uci','commit','kakushi')
        inside('/etc/init.d/kakushi','update_subscription','demo')
        assert inside('uci','get','kakushi.demo.used').strip() == b'3 B'
        inside('uci','set','kakushi.demo.url='+base+'/cross')
        inside('uci','commit','kakushi')
        inside('/etc/init.d/kakushi','update_subscription','demo',check=False)
        assert inside('uci','get','kakushi.demo.success').strip() == b'0'
        assert hits == [('/start','ok'),('/data','ok'),('/cross','ok')]
        assert (root/'etc/kakushi/subscriptions/demo.yaml').read_bytes() == b'proxies: []\n'
        httpd.shutdown()
    print('PASS subscription counters, same-origin redirect, cross-origin refusal and cache retention',flush=True)
    inside(MANAGER,'convert','/etc/kakushi/profiles/demo.yaml','/tmp/export.yaml')
    assert (root/'tmp/export.yaml').stat().st_mode & 0o777 == 0o600
    # Only runtime profiles accept file providers. Inline ones are absent from the controller list.
    (home / "providers/proxy/probe.yaml").write_text("proxies: [{name: Third, type: direct}]\n")
    profile = profile.replace("rules: ['MATCH,Route']", """  - name: FromProvider
    type: select
    use: [Fixture]
rules: ['MATCH,Route']""")
    profile += f"""proxy-providers:
  Fixture:
    type: file
    path: providers/proxy/probe.yaml
    health-check:
      enable: false
      url: {PROBE_URL}
      timeout: 5000
"""
    cfg.write_text(profile)
    inside('uci','set','kakushi.mixin.dns_hosts=1')
    for k,v in {'config.profile':'file:demo.yaml','config.enabled':'1','proxy.router_proxy':'0','proxy.tcp_mode':'tun','proxy.udp_mode':'tun','proxy.tun_timeout':'4','mixin.dns_nameserver_policy':'0','mixin.dns_nameserver':'0','log.scheduled_clear':'0'}.items():
        inside('uci','set','kakushi.'+k+'='+v)
    inside('uci','commit','kakushi')
    def audit():
        print('runtime', (root/'etc/kakushi/run/config.yaml').exists(), 'state', rpc('state'), flush=True)
        for line in (root/'tmp/log/kakushi/app.log').read_text().splitlines()[-6:]:print(line,flush=True)
    try:
        service('check_profile')
        service('pause');service('start');assert rpc('state')['paused'];initial=pid()
        assert json.loads((home / "config.yaml").read_bytes())["external-controller"] == "127.0.0.1:9090"
        inside(MANAGER, "ready")
        status = paired("status")
        assert status["phase"] == "running" and status["paused"] and status["mode"] == "rule"
        paired("mode", view=status["view"], mode="direct")
        changed = paired("status")
        assert changed["mode"] == "direct"
        paired("mode", view=changed["view"], mode="rule")
        paired("profiles.add", args={"name": "在线配置"}, bytes=len(PROFILE.encode()))
        status = paired("status")
        assert status["mode"] == "rule" and status["profile"] == "demo.yaml" and pid() == initial
        page = paired("profiles.list", args={}, bytes=0)["data"]
        assert any(r["name"] == "在线配置" and not r["active"] for r in page["rows"])
        print("PASS mode switching and online profile import preserve selection and PID", flush=True)
        groups = paired("groups", view=status["view"])["rows"]
        group = next(g for g in groups if g["name"] == "Route")
        nodes = paired("nodes", view=status["view"], group=group["id"])
        assert nodes["total"] == 2
        chosen = next(n for n in nodes["rows"] if n["name"] == "REJECT")
        paired("select", view=status["view"], group=group["id"], target=chosen["id"], membership=nodes["membership"])
        nodes = paired("nodes", view=status["view"], group=group["id"])
        assert any(n["name"] == "REJECT" and n["checked"] for n in nodes["rows"])
        paired("select", view=status["view"], group=group["id"], target=next(n["id"] for n in nodes["rows"] if n["name"] == "DIRECT"), membership=nodes["membership"])
        print("PASS authenticated status, group navigation and node switching", flush=True)
        url=wait_for(lambda: rpc('dashboard')['url'],'panel');test_client(url=url)
        controller_denies_pin()
        print('PASS panel node/group delays, automatic pin denied, provider checks and probe restrictions', flush=True)
        test_client(traffic=CLIENT)
        tls = ssl.create_default_context(cafile=str(home / 'demo.crt'))
        with tls.wrap_socket(socket.create_connection((LAN,24443), timeout=4), server_hostname='localhost') as conn:
            conn.sendall(b'CONNECT example.org:443 HTTP/1.1\r\nHost: example.org:443\r\n\r\n')
            assert b'407' in conn.recv(256)
        try:
            with socket.create_connection((LAN,24443),timeout=3) as conn:
                conn.sendall(b'CONNECT example.org:443 HTTP/1.1\r\n\r\n')
                assert b'HTTP/' not in conn.recv(256)
        except ConnectionResetError:
            pass
        print('PASS Mixed TLS certificate, proxy authentication required, plaintext rejected',flush=True)
        cfg.write_text(profile.replace('Route','NewRoute'));service('hot_reload');assert pid()==initial and rpc('state')['paused']
        assert b'NewRoute' in (root/'etc/kakushi/run/config.yaml').read_bytes()
        cfg.write_text('invalid: [');inside('/etc/init.d/kakushi','hot_reload',check=False)
        assert b'NewRoute' in (root/'etc/kakushi/run/config.yaml').read_bytes() and pid()==initial
        print('PASS CLI conversion, pause, controller, same PID reload and invalid rollback',flush=True)
        service('resume');assert rpc('state')['active'];test_client(traffic=WAN)
        generation = root/'var/run/kakushi/network/owner'
        old_owner = generation.read_bytes()
        cfg.write_text(profile);service('hot_reload');assert rpc('state')['active'] and initial==pid() and rpc('dashboard')['url']==url
        assert generation.read_bytes() == old_owner, 'profile-only reload replaced nft table'
        test_client(url=url);test_client(traffic=WAN)
        for enabled in ('0', '1'):
            inside('uci','set','kakushi.proxy.enabled='+enabled)
            inside('uci','set','kakushi.config.scheduled_restart='+enabled)
            inside('uci','commit','kakushi')
            service('hot_reload')
            assert rpc('state')['active'] == (enabled == '1') and initial == pid()
            assert (root/'etc/crontabs/root').read_text().count('/etc/init.d/kakushi restart #kakushi') == int(enabled)
            test_client(traffic=WAN if enabled == '1' else CLIENT)
        print('PASS policy retained on profile reload; capture toggle and cron refreshed',flush=True)
        service('pause');assert pid()==initial and rpc('state')['paused'];test_client(traffic=CLIENT)
        assert b'inet kakushi' not in inside('nft','list','tables')
        paired("resume", view=paired("status")["view"]);test_client(traffic=WAN);assert pid()==initial
        print('PASS TUN TCP/UDP, active reload, resume and unchanged panel',flush=True)
        paired("stop", view=paired("status")["view"]);assert b'inet kakushi' not in inside('nft','list','tables')
        assert paired("status")["phase"] == "idle"
        service('pause')
        paired("start", view=paired("status")["view"])
        assert paired("status")["phase"] == "running"
        # A second opt-in must not resurrect the pin from selected.bin.
        for enabled in (True, False, True, False):
            inside("uci", "set", f"kakushi.config.urltest_pin={int(enabled)}")
            inside("uci", "commit", "kakushi")
            previous = pid()
            service("reload")
            inside(MANAGER, "ready")
            assert pid() != previous
            assert rpc("state")["paused"]
            test_client(url=wait_for(lambda: rpc("dashboard")["url"], "panel"), urltest_pin=enabled)
            def saved():
                return json.loads((home / "selected.bin").read_bytes())
            wait_for(lambda: saved().get("Auto") == ("Second" if enabled else None), "pin cache")
            assert saved().get("Route") == "DIRECT"
        controller_denies_pin()
        print("PASS URLTest pin opt-in, unpin, re-pin and reset on disable; controller denies by default", flush=True)
        service("stop")
        print("PASS remote resume, stop, start independent of pairing listener", flush=True)
        revoke()
    except Exception:
        audit();raise
    if opkg:inside('opkg','remove','luci-app-kakushi')
    else:inside(*apk,'del','luci-app-kakushi')
    assert cfg.read_text()==profile and not (root/MANAGER[1:]).exists()
    print('PASS uninstall with original YAML retained', flush=True)


if __name__ == "__main__":
    if not __debug__:
        sys.exit("Assertions required")
    if sys.argv[1] == "echo":
        echo()
    elif sys.argv[1] == "client":
        client()
    elif sys.argv[1] == "paired":
        paired_client()
    elif sys.argv[1] == "inside":
        router(*map(Path, sys.argv[2:5]), len(sys.argv) == 6, "--upgrade" in sys.argv)
    else:
        assert os.getuid() != 0 and (len(sys.argv) == 4 or (len(sys.argv) == 5 and sys.argv[4] in ("--package", "--upgrade")))
        source, fixtures, out = [Path(arg).resolve(strict=True) for arg in sys.argv[1:4]]
        assert any(ver in (source / "etc/openwrt_release").read_text() for ver in ("25.12.6", "24.10.8"))
        with tempfile.TemporaryDirectory(prefix="kakushi-router-") as tmp:
            root = Path(tmp) / "root"
            shutil.copytree(source, root, symlinks=True)
            sp.run(["unshare", "-Urnmpf", "--mount-proc", sys.executable, "-IB", SCRIPT, "inside",
                    root, fixtures, out, *sys.argv[4:]], check=True, timeout=150)
