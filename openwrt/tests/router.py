#!/usr/bin/env python3
"""Exercise real OpenWrt tools, rpcd, Concord and forwarding, offline.

Run unprivileged on a Linux test host with user namespaces enabled:
python3 tests/router.py ROOTFS FIXTURES OUT [--package | --upgrade]
FIXTURES holds signed base and kmods/ indexes and their ip-full, TProxy dependencies.
The outer process creates disposable user, mount, PID and network namespaces.
"""
import base64
import hashlib
import http.client
import json
import os
from pathlib import Path
import select
import shutil
import socket
import subprocess as sp
import sys
import tempfile
import time
from urllib.parse import parse_qs, urlsplit


SCRIPT = Path(__file__).resolve()
LAN = "192.168.56.1"
CLIENT = "192.168.56.2"
WAN = "93.184.216.1"
DEST = "93.184.216.2"
PORT = 20971
MANAGER = "/usr/libexec/kakushi/manager"
PROFILE = """mode: rule
ipv6: false
proxy-groups:
  - name: Route
    type: select
    proxies: [DIRECT, REJECT]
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


def echo():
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
    key = parse_qs(address.fragment.split("?", 1)[1])["secret"][0]
    assert len(key) == 64

    def call(path, code, auth=True, body=None):
        c = http.client.HTTPConnection(LAN, address.port, timeout=4)
        h = {"Authorization": "Bearer " + key} if auth else {}
        if body:
            h["Content-Type"] = "application/json"
        c.request("PUT" if body else "GET", path, body, h)
        r = c.getresponse()
        data = r.read()
        c.close()
        if r.status != code:
            sys.exit(30)
        return data
    assert b"<script" in call("/ui/", 200, False)
    call("/proxies", 401, False)
    assert "version" in json.loads(call("/version", 200))
    for choice in ("REJECT", "DIRECT"):
        call("/proxies/Route", 204, body=json.dumps({"name": choice}))
        assert json.loads(call("/proxies", 200))["proxies"]["Route"]["now"] == choice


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
    def ubus(method, **params):
        response = inside("ubus", "-S", "call", "kakushi", method, json.dumps(params))
        return json.loads(response)
    def idle():
        s = ubus("status")
        return s if not s["busy"] else None
    def job(method, expect_error=False, **params):
        assert ubus(method, **params).get("ok"), method
        s = wait_for(idle, method)
        if bool(s.get("error")) != expect_error:
            raise RuntimeError(f"{method}: {s.get('error', 'unexpected status')}")
        return s
    def action(op):
        return job("action", op=op)
    def check_network(active):
        assert (b"table ip kakushi" in inside("nft", "list", "tables")) == active
        assert (b"17893" in inside("/usr/libexec/ip-full", "-4", "rule", "show")) == active
        assert (b"table 17893" in inside("/usr/libexec/ip-full", "-4", "route", "show", "table", "all")) == active
        assert b"table ip sentinel" in inside("nft", "list", "tables")
    def pid():
        pids = [int(p.parent.name) for p in Path("/proc").glob("[0-9]*/comm")
                if p.read_text().strip() == "concord"]
        assert len(pids) == 1
        return pids[0]
    def test_client(**payload):
        run(*lan, sys.executable, "-IB", SCRIPT, "client", data=json.dumps(payload).encode())
    def dashboard():
        response = ubus("dashboard")
        assert response["ok"]
        test_client(url=response["url"])
        return response["url"]
    def http_upload():
        # A fresh local rpcd account restricted to this package, in the
        # disposable filesystem only. Never pass session IDs in argv or logs.
        spawn("chroot", root, "uhttpd", "-f", "-p", "127.0.0.1:19990", "-u", "/ubus", "-h", "/www")
        def listening():
            with socket.socket() as s:
                return s.connect_ex(("127.0.0.1", 19990)) == 0
        wait_for(listening, "uhttpd")
        def rpc(session, obj, method, params, denied=False):
            c = http.client.HTTPConnection("127.0.0.1", 19990, timeout=5)
            body = json.dumps(dict(jsonrpc="2.0", id=1, method="call", params=[session, obj, method, params]))
            c.request("POST", "/ubus", body, {"Content-Type": "application/json"})
            response = c.getresponse()
            reply = json.loads(response.read())
            c.close()
            if denied:
                assert reply.get("result") == [6] or reply.get("error", {}).get("code") == -32002
                return
            assert response.status == 200 and reply.get("result", [None])[0] == 0, method
            return reply["result"][1]
        def login(name):
            return rpc("0"*32, "session", "login", dict(username=name, password=login_value))["ubus_rpc_session"]
        session = login("test-writer")
        reader = login("test-reader")
        assert not rpc(reader, "kakushi", "status", {})["running"]
        rpc(reader, "kakushi", "upload", {}, denied=True)
        data = (PROFILE.encode() + b"# ").ljust(1024 * 1024, b"x")
        uid = os.urandom(16).hex()
        for offset in range(0, len(data), 2048):
            chunk = base64.b64encode(data[offset:offset+2048]).decode()
            args = dict(id=uid, offset=offset, data=chunk, last=offset+2048 >= len(data))
            if offset == 2048:
                assert not rpc(login("test-writer"), "kakushi", "upload", args)["ok"]
            assert rpc(session, "kakushi", "upload", args)["ok"], offset
        assert wait_for(idle, "HTTP upload")["configured"]
        assert (root / "etc/kakushi/profile.yaml").read_bytes() == data
        print("PASS uhttpd /ubus, read/write ACL, upload session isolation and", len(data)//1024, "KiB YAML", flush=True)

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
    login_value = os.urandom(24).hex()
    login_hash = run("openssl", "passwd", "-6", "-stdin", data=login_value.encode()).decode().strip()
    with (root / "etc/config/rpcd").open("a") as config:
        for role in ("reader", "writer"):
            config.write(f"\nconfig login\n option username 'test-{role}'\n list read 'luci-app-kakushi'\n")
            config.write(f" option password '{login_hash}'\n")
            if role == "writer":
                config.write(" list write 'luci-app-kakushi'\n")
    spawn("chroot", root, "ubusd")
    wait_for(lambda: (root / "tmp/run/ubus/ubus.sock").is_socket(), "ubus")
    # Non-PID-1 procd attaches only to this disposable ubus, without booting the OS.
    spawn("chroot", root, "procd", "-S")
    wait_for(lambda: b"service" in inside("ubus", "list", check=False), "procd")
    inside("/etc/init.d/rpcd", "start")
    wait_for(lambda: b"session" in inside("ubus", "list", check=False), "rpcd")
    apk = ("apk", "--no-network", "--repositories-file", "/dev/null",
           "--repository", "/fixtures/packages.adb", "--repository", "/fixtures/kmods/packages.adb")
    if opkg:
        dependencies = []
        for feed in ("base", "kmods"):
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
        inside(*apk, "add", "--no-scripts", "kmod-nft-tproxy")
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
    if package:
        install(out / "previous" if upgrade else out)
    else:
        shutil.copytree(SCRIPT.parents[1] / "root", root, dirs_exist_ok=True, symlinks=True)
        for name, src in [(MANAGER, "manager"), ("/usr/libexec/kakushi/concord", "concord"),
                          ("/usr/share/kakushi/zashboard.zip", "zashboard.zip")]:
            dest = root / name[1:]
            dest.parent.mkdir(exist_ok=True, parents=True)
            shutil.copy(out / src, dest)
        plugin = root / "usr/libexec/rpcd/kakushi"
        plugin.parent.mkdir(exist_ok=True, parents=True)
        if not plugin.is_symlink():
            plugin.symlink_to(MANAGER)
        if not (root / "etc/config/kakushi").exists():
            (root / "etc/config/kakushi").write_text("config main 'main'\n option enabled '0'\n option device 'br-lan'\n")
        inside("/etc/init.d/rpcd", "reload")
        manager = spawn("chroot", root, MANAGER, "serve")
    wait_for(lambda: b"kakushi" in inside("ubus", "list", check=False), "rpcd plugin")
    wait_for(lambda: (root / "tmp/run/kakushi/control.sock").exists(), "manager")
    s = ubus("status")
    assert not (s["running"] or s["enabled"] or s["configured"]) and s["panel"] == "v3.30.0"
    inside("nft", "add", "table", "ip", "sentinel")
    check_network(False)
    assert job("save", device="br-lan", enabled=True)["enabled"]
    assert not job("save", device="br-lan", enabled=False)["enabled"]
    http_upload()
    assert job("import", yaml=PROFILE, url="")["configured"]
    previous = (root / "etc/kakushi/profile.yaml").read_bytes()
    job("import", expect_error=True, yaml="not: [valid", url="")
    assert previous == (root / "etc/kakushi/profile.yaml").read_bytes()
    print("PASS OpenWrt", "opkg" if opkg else "apk", "dependencies, procd, rpcd, UCI, profile rollback", flush=True)
    if not upgrade:
        old_tcp = socket.create_server(("0.0.0.0", 17893))
        old_udp = socket.socket(type=socket.SOCK_DGRAM)
        old_udp.bind(("0.0.0.0", 17893))
        assert action("start-paused")["paused"]
        check_network(False)
        before = pid()
        test_client(traffic=CLIENT)
        assert action("resume")["active"] and pid() == before
        print("PASS start-paused and resume with foreign TCP/UDP listeners on 17893", flush=True)
    else:
        assert action("start")["active"]
    initial = pid()
    check_network(True)
    address = dashboard()
    test_client(traffic=WAN)
    print("PASS transparent TCP/UDP, authenticated panel, node selection", flush=True)
    # Stall a local TLS handshake to model a subscription that does not answer.
    with socket.create_server(("127.0.0.1", 0)) as slow:
        slow.settimeout(5)
        assert ubus("import", yaml="", url=f"https://127.0.0.1:{slow.getsockname()[1]}/")["ok"]
        with slow.accept()[0]:
            assert ubus("status")["transferring"]
            assert ubus("action", op="pause")["ok"]
            wait_for(lambda: ubus("status")["paused"], "pause during transfer")
    assert wait_for(idle, "failed subscription")["error"]
    assert (root / "etc/kakushi/profile.yaml").read_bytes() == previous
    check_network(False)
    assert initial == pid() and address == dashboard()
    test_client(traffic=CLIENT)
    print("PASS pause: same PID and panel session, TCP/UDP forwarded directly", flush=True)
    assert action("resume")["active"]
    check_network(True)
    assert initial == pid()
    test_client(traffic=WAN)
    panel = out / "zashboard.zip"
    inside(MANAGER, "install-panel", "/usr/share/kakushi/zashboard.zip",
           hashlib.sha256(panel.read_bytes()).hexdigest())
    assert ubus("status")["panel"] == "local" and address == dashboard() and initial == pid()
    print("PASS resume and independent dashboard update without restarting Concord", flush=True)
    assert action("pause")["paused"] and action("restart")["paused"]
    check_network(False)
    assert initial != pid()
    os.kill(pid(), 9)
    wait_for(lambda: not ubus("status")["running"], "paused core exit")
    assert action("start")["paused"]
    check_network(False)
    assert action("resume")["active"]
    os.kill(pid(), 9)
    wait_for(lambda: not ubus("status")["running"], "core exit cleanup")
    check_network(False)
    assert action("start")["active"] and not action("stop")["running"]
    check_network(False)
    assert action("start")["active"]
    if package:
        assert job("save", device="br-lan", enabled=True)["enabled"]
        assert action("pause")["paused"]
        if upgrade:
            install(out)
            installed = inside("opkg", "status", "luci-app-kakushi") if opkg else inside("apk", "list", "-I", "luci-app-kakushi")
            assert b"0.1.0-r3" in installed
            wait_for(lambda: b"kakushi" in inside("ubus", "list", check=False), "upgraded plugin")
        else:
            inside("/etc/init.d/kakushi", "restart")
        wait_for(lambda: ubus("status").get("paused"), "procd restart while paused")
        assert ubus("status")["enabled"] and ubus("status")["panel"] == "local"
        assert (root / "etc/kakushi/profile.yaml").read_bytes() == previous
        if upgrade:
            print("PASS r2 -> r3 upgrade preserving paused state, UCI, profile and panel", flush=True)
        check_network(False)
        assert action("resume")["active"]
        inside("/etc/init.d/kakushi", "stop")
    else:
        manager.terminate()
        assert manager.wait(timeout=15) == 0
    check_network(False)
    print("PASS restart while paused, abnormal core exit, stop, supervisor shutdown, foreign table intact", flush=True)
    if package:
        if opkg:
            inside("opkg", "remove", "luci-app-kakushi")
        else:
            inside(*apk, "del", "luci-app-kakushi")
        assert (root / "etc/kakushi/profile.yaml").read_bytes() == previous
        assert not (root / MANAGER[1:]).exists()
        print("PASS package install and uninstall, user profile retained", flush=True)


if __name__ == "__main__":
    if not __debug__:
        sys.exit("Assertions required")
    if sys.argv[1] == "echo":
        echo()
    elif sys.argv[1] == "client":
        client()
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
