"""Refresh pinned Android or Linux test sources under the caller's build lock."""
import argparse
from pathlib import Path
import shutil
import stat
import subprocess
import sys
import tempfile


HERE = Path(__file__).resolve().parent
sys.dont_write_bytecode = True
sys.path.insert(0, str(HERE.parent / "tools"))
from sources import PINS, snapshot
import kakusu_input as fork

FL = PINS["FlClash"][1]
REV = PINS["FlClash/concord"][1]


def expect(path, text, fragment, count=1):
    if text.count(fragment) != count:
        raise SystemExit(f"review Android adaptation in {path}: expected {count} × {fragment!r}")


def patch(path, before, after, unique):
    text = path.read_text()
    expect(path, text, before)
    text = text.replace(before, after)
    expect(path, text, unique)
    path.write_text(text)


def android_transparent(src):
    platform = src / "crates/platform/src"
    with (platform / "android_transparent.rs").open("xb") as out:
        out.write((HERE / "android-transparent.rs").read_bytes())
    patch(platform / "lib.rs", "mod tproxy_udp;", """#[cfg(target_os = "android")]
mod android_transparent;
#[cfg(target_os = "android")]
pub use android_transparent::android_tproxy_hosts;
mod tproxy_udp;""", "mod android_transparent;")

    tcp = "pub fn make_transparent(socket: &Socket, is_v6: bool) -> io::Result<()> {"
    patch(platform / "transparent.rs", tcp, tcp + """
    #[cfg(target_os = "android")]
    if crate::android_transparent::request(socket, is_v6)? {
        return Ok(());
    }""", "android_transparent::request(")
    udp = platform / "tproxy_udp.rs"
    patch(udp, """        if from.is_ipv6() {
            socket.set_ip_transparent_v6(true)?;
        } else {
            socket.set_ip_transparent_v4(true)?;
        }
        socket.bind(&from.into())?;""", """        #[cfg(target_os = "android")]
        crate::android_transparent::bind_reply(&socket, from)?;
        #[cfg(target_os = "linux")]
        {
            crate::make_transparent(&socket, from.is_ipv6())?;
            socket.bind(&from.into())?;
        }""", "android_transparent::bind_reply(")
    # A single family-6 request covers both transparent flags on an IPv6 UDP listener.
    patch(udp, """        socket.set_ip_transparent_v4(true)?;
        set_flag(socket, libc::SOL_IP, IP_ORIGDSTADDR)?;
        if is_v6 {
            socket.set_ip_transparent_v6(true)?;""", """        #[cfg(target_os = "android")]
        let delegated = crate::android_transparent::request(socket, is_v6)?;
        #[cfg(target_os = "linux")]
        let delegated = false;
        if !delegated {
            socket.set_ip_transparent_v4(true)?;
        }
        set_flag(socket, libc::SOL_IP, IP_ORIGDSTADDR)?;
        if is_v6 {
            if !delegated {
                socket.set_ip_transparent_v6(true)?;
            }""", "android_transparent::request(")

    listeners = src / "crates/inbound/src/listeners.rs"
    warn = '                    tracing::warn!("{} UDP listener failed: {err}", want.label);'
    patch(listeners, warn, """                    #[cfg(target_os = "android")]
                    if sockets.tcp == Tcp::TProxy && concord_platform::android_tproxy_hosts().is_some() {
                        return Err(err);
                    }
""" + warn, "sockets.tcp == Tcp::TProxy &&")
    # A single ListenerId owns all its BindKeys across reloads and counts once in bound().
    patch(listeners, "        wants.push(Want {", """        let bind = BindKey {
            host,
            port,
            mptcp: spec.mptcp && kind != ListenerKind::TProxy,
            mark: 0,
        };
        let global_binds = || {
            #[cfg(target_os = "android")]
            if kind == ListenerKind::TProxy
                && let Some(hosts) = concord_platform::android_tproxy_hosts()
            {
                return hosts.iter().map(|&ip| BindKey { host: BindHost::Ip(ip), ..bind }).collect();
            }
            vec![bind]
        };
        wants.push(Want {""", "let global_binds = ||")
    patch(listeners, """            binds: vec![BindKey {
                host,
                port,
                mptcp: spec.mptcp && kind != ListenerKind::TProxy,
                mark: 0,
            }],""", "            binds: global_binds(),", "binds: global_binds(),")

    # Upstream publishes individual bind failures as faults but returns success from engine.start.
    start = "            engine.start_admitted(&state).await;"
    patch(src / "crates/engine/src/engine/reconcile.rs", start, start + """
            #[cfg(target_os = "android")]
            if state.as_ref().is_some_and(|applied| applied.general.tproxy_port != 0)
                && concord_platform::android_tproxy_hosts().is_some()
                && engine.faults.list().iter().any(|fault| fault.service == Service::TProxy)
            {
                engine.stop_admitted().await;
                return Err(Failure::core("TProxy listener failed"));
            }""", 'Failure::core("TProxy listener failed")')

    dns = src / "crates/engine/src/dns_server.rs"
    # Android GKI provides IPv6 TPROXY but often has no ip6tables nat table.
    # Give intercepted DNS its own transparent listener on both families. TCP
    # replies keep the intercepted address automatically; UDP needs the
    # original IP:53 as the source. Direct loopback queries still use send_to.
    patch(dns, "    socket.set_nonblocking(true)?;\n    socket.bind(&addr.into())?;", """    socket.set_nonblocking(true)?;
    #[cfg(target_os = "android")]
    if concord_platform::android_tproxy_hosts().is_some() {
        if ty == Type::DGRAM {
            concord_platform::prepare_tproxy_udp(&socket, addr.is_ipv6())?;
        } else {
            concord_platform::make_transparent(&socket, addr.is_ipv6())?;
        }
    }
    socket.bind(&addr.into())?;""", "concord_platform::prepare_tproxy_udp(")
    patch(dns, """    let mut buf = vec![0u8; MAX_DATAGRAM];
    loop {
        let received = socket.recv_from(&mut buf).await;
        let Ok((len, peer)) = received else {
            continue;
        };""", """    let mut buf = vec![0u8; MAX_DATAGRAM];
    #[cfg(target_os = "android")]
    let transparent = concord_platform::android_tproxy_hosts().is_some();
    #[cfg(not(target_os = "android"))]
    let transparent = false;
    loop {
        let (len, peer, original) = if transparent {
            if socket.readable().await.is_err() {
                return;
            }
            let Ok(d) = concord_platform::recv_original_dst(&socket, &mut buf) else {
                continue;
            };
            (d.len, d.src, (d.dst.port() == 53).then_some(d.dst))
        } else {
            let Ok((len, peer)) = socket.recv_from(&mut buf).await else {
                continue;
            };
            (len, peer, None)
        };""", "let (len, peer, original) = if transparent")
    patch(dns, "                let _ = socket.send_to(&answer, peer).await;", """                if let Some(from) = original {
                    let Ok(Ok(reply)) = tokio::task::spawn_blocking(move || {
                        concord_platform::bind_foreign_udp(from, peer)
                    }).await else { return };
                    if let Ok(reply) = UdpSocket::from_std(reply) {
                        let _ = reply.send(&answer).await;
                    }
                } else {
                    let _ = socket.send_to(&answer, peer).await;
                }""", "concord_platform::bind_foreign_udp(from, peer)")
    patch(dns, """        let udp =
            UdpSocket::from_std(bound_socket(addr, Type::DGRAM, Protocol::UDP, mark)?.into())?;
        let stream = bound_socket(addr, Type::STREAM, Protocol::TCP, mark)?;
        stream.listen(concord_inbound::LISTEN_BACKLOG)?;
        let tcp = TcpListener::from_std(stream.into())?;""", """        let bind_pair = |addr: SocketAddr| -> io::Result<_> {
            let udp =
                UdpSocket::from_std(bound_socket(addr, Type::DGRAM, Protocol::UDP, mark)?.into())?;
            let stream = bound_socket(addr, Type::STREAM, Protocol::TCP, mark)?;
            stream.listen(concord_inbound::LISTEN_BACKLOG)?;
            Ok((udp, TcpListener::from_std(stream.into())?))
        };
        let primary = bind_pair(addr)?;
        #[cfg(target_os = "android")]
        let extra = if address.starts_with("127.0.0.1:") && addr.port() != 0
            && concord_platform::android_tproxy_hosts().is_some_and(|hosts| hosts.iter().any(IpAddr::is_ipv6))
        {
            Some(bind_pair(SocketAddr::new(Ipv6Addr::LOCALHOST.into(), addr.port()))?)
        } else {
            None
        };
        #[cfg(not(target_os = "android"))]
        let extra = None;""", "let primary = bind_pair(addr)?;")
    patch(dns, """        tasks.spawn(serve_udp(Arc::new(udp), config.clone(), tasks.clone()));
        tasks.spawn(serve_tcp(tcp, stop.clone(), config.clone(), tasks.clone()));""",
          """        for (udp, tcp) in std::iter::once(primary).chain(extra) {
            tasks.spawn(serve_udp(Arc::new(udp), config.clone(), tasks.clone()));
            tasks.spawn(serve_tcp(tcp, stop.clone(), config.clone(), tasks.clone()));
        }""", "std::iter::once(primary).chain(extra)")


def prepare(src, jni, host=False, kakusu=False):
    src.mkdir()
    jni.mkdir()
    if kakusu:
        fork.snapshot(src)
    else:
        snapshot("FlClash/concord", src)
    snapshot("FlClash", jni)
    # The proxy has its own idle timer, independent of tun.udp-timeout.
    # Keep QUIC mappings as long as the default TUN and OpenWrt mappings.
    patch(src / "crates/tunnel/src/runtime.rs",
          "pub const DEFAULT_UDP_TIMEOUT: Duration = Duration::from_secs(60);",
          "pub const DEFAULT_UDP_TIMEOUT: Duration = Duration::from_secs(300);",
          "DEFAULT_UDP_TIMEOUT: Duration = Duration::from_secs(300);")
    # Each helper verifies its replacement sites against pinned Git.
    for name in ("guards.py", "platform-dns.py", "fake-mapping.py"):
        subprocess.run([sys.executable, HERE / name, src, *(["--kakusu"] if kakusu else [])], check=True)
    # Reuse the actual apply parser, but never start the JNI session runtime
    # merely to check a subscription or an editor draft.
    for folder, body, anchor, declaration in (
        ("crates/engine/src", "preflight.rs", "pub mod ops;", "pub mod preflight;"),
        ("bins/android/src", "preflight-abi.rs", "mod abi;", "mod preflight;"),
    ):
        dest = src / folder
        with (dest / "preflight.rs").open("xb") as out:
            out.write((HERE / body).read_bytes())
        patch(dest / "lib.rs", anchor, anchor + "\n" + declaration, declaration)
    subprocess.run([sys.executable, HERE / "jni.py", jni], check=True)
    glue = jni / "src/glue.rs"
    text = glue.read_text()
    expect(glue, text, "com.follow.clash.core.", 0)
    expect(glue, text, '#[jni_mangle("app.yoshisumi.kakushi.ConcordNative")]', 5)
    for name in ("FrameReceiver", "PlatformHost"):
        expect(glue, text, f"app.yoshisumi.kakushi.{name},")
    expect(glue, text, "JNI callback interface unavailable")
    if kakusu:
        fork.isolate(src, jni, patch)
        expect(glue, glue.read_text(), '#[jni_mangle("app.yoshisumi.kakushi.KakusuNative")]', 5)

    if host:
        (src.parent / f"host-{REV}").touch()
        subprocess.run([sys.executable, HERE.parent / "tools/host-tun.py", src], check=True)
        lib = jni / "src/lib.rs"
        gate = '#[cfg(target_os = "android")]\n'
        text = lib.read_text()
        if gate not in text:
            raise SystemExit("review host JNI platform gates")
        lib.write_text(text.replace(gate, ""))
        patch(jni / "Cargo.toml", """[target.'cfg(target_os = "android")'.dependencies]""",
              "[dependencies]", "[dependencies]")
        (jni / "src/logcat.rs").write_text(
            'pub fn error(_: &str) { eprintln!("JNI error"); }\n'
            'pub fn warn(_: &str) { eprintln!("JNI warning"); }\n')
        return

    android_transparent(src)
    # Keep the Android platform resolver in Cargo's snapshot so dist can
    # track it and a changed shim invalidates the right crate.
    platform = src / "crates/platform"
    for origin, name in ((HERE / "platform-build.rs", "build.rs"),
                         (HERE.parent / "native/platform_dns_android.c", "platform_dns_android.c")):
        with (platform / name).open("xb") as out:
            out.write(origin.read_bytes())

    amd64 = '        ("x86_64", _) => ("amd64", None),\n'
    x86 = '        ("x86", "android") => ("386", None),\n'
    patch(src / "crates/tsnet/build_plan.rs", amd64, amd64 + x86, '("x86", "android")')
    head = "    uint64_t head;\n"
    patch(src / "crates/tsnet/go/cts.h", head,
          "#if defined(__ANDROID__) && defined(__i386__)\n    _Alignas(8)\n#endif\n" + head,
          "_Alignas(8)")
    patch(jni / "src/logcat.rs", 'c"FlClash"', 'c"Kakushi"', 'c"Kakushi"')


def check_tree(path):
    info = path.lstat()
    if stat.S_ISDIR(info.st_mode) and not path.is_mount():
        for child in path.iterdir():
            if child.name == ".git":
                raise SystemExit(f"refusing checkout: {path}")
            check_tree(child)
    elif not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
        raise SystemExit(f"unsafe generated path: {path}")


def check_destination(dest, legacy, marker):
    if dest.is_symlink() or (dest.exists() and not dest.is_dir()):
        raise SystemExit(f"unsafe destination: {dest}")
    if not dest.exists():
        return
    check_tree(dest)
    if not any(dest.iterdir()):
        return
    # Old empty stamps identify pre-migration copies only. Never skip staging.
    owner = dest / marker
    if owner.is_file() and owner.read_text() == dest.name:
        return
    if (not owner.exists() and not legacy.is_symlink() and legacy.is_file()
            and legacy.stat().st_nlink == 1 and legacy.stat().st_size == 0):
        # The old Linux stamp tracked the core, not the adjacent JNI crate.
        # Don't adopt a pre-existing directory containing any other files.
        if dest.name == "host-jni":
            expected = {"Cargo.toml", "Cargo.lock", "build.rs", "rust-toolchain.toml", "src",
                        "src/concord.rs", "src/glue.rs", "src/lib.rs", "src/logcat.rs", "src/open.rs"}
            if {str(f.relative_to(dest)) for f in dest.rglob("*")} != expected:
                raise SystemExit(f"refusing unmanaged host JNI directory: {dest}")
        return
    raise SystemExit(f"refusing unmanaged source directory: {dest}")


def sync(fresh, dest):
    for old in dest.iterdir():
        new = fresh / old.name
        if not new.exists() or new.is_dir() != old.is_dir():
            if old.is_dir():
                shutil.rmtree(old)
            else:
                old.unlink()
    for new in fresh.iterdir():
        old = dest / new.name
        if new.is_dir() and old.is_dir():
            sync(new, old)
        elif not old.exists() or old.read_bytes() != new.read_bytes():
            new.replace(old)
        elif old.stat().st_mode != new.stat().st_mode:
            old.chmod(stat.S_IMODE(new.stat().st_mode))


def main(work, host=False, kakusu=False):
    if (not work.is_absolute() or (not host and work.name != "work") or work.parent == Path("/")
            or work.resolve() != work or any(HERE.parent / name in (work, *work.parents) for name in PINS)):
        raise SystemExit(f"unsafe work directory: {work}")
    work.mkdir(parents=True, exist_ok=True)
    src, jni = work / "concord", work / ("host-jni" if host else "jni")
    marker = ".kakushi-host-generated" if host else ".kakushi-android-generated"
    if host:
        legacy = work / f"host-{REV}"
        check_destination(src, legacy, marker)
        check_destination(jni, legacy, marker)
    else:
        check_destination(src, work / f"source-{REV}-v1", marker)
        check_destination(jni, work / f"jni-{FL}-v1", marker)
    # Same filesystem for atomic file replacement. Validate both before syncing.
    with tempfile.TemporaryDirectory(prefix=".stage-", dir=work) as tmp:
        fresh = Path(tmp)
        prepare(fresh / src.name, fresh / jni.name, host, kakusu)
        check_tree(fresh)
        for dest in (src, jni):
            new = fresh / dest.name
            dest.mkdir(exist_ok=True)
            if not (dest / marker).exists():
                with (dest / marker).open("x") as owner:
                    owner.write(dest.name)
            (new / marker).write_text(dest.name)
            sync(new, dest)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", action="store_true")
    parser.add_argument("--kakusu", action="store_true")
    parser.add_argument("work", type=Path)
    args = parser.parse_args()
    main(args.work, args.host, args.kakusu)
