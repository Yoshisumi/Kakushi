"""Install network fixtures and regression tests in the Linux JNI snapshot only."""
from pathlib import Path
from hashlib import sha256
import sys

src = Path(sys.argv[1]).resolve()
rev = "1a5fa60285bc2a864a5cd539c55a81f13b31eba0"
path = src / "vendor/tun-rs/src/platform/linux/device.rs"
if (not (src.parent / f"host-{rev}").is_file() or (src / ".git").exists()
        or path.resolve() != path or not path.is_file() or path.stat().st_nlink != 1):
    raise SystemExit("expected tools/host-concord.sh Linux test snapshot")

# Android adopts a packet fd directly. Linux additionally issues TUNGETIFF,
# which only works on a real kernel interface. Use the fixture's connected,
# unnamed Unix datagrams for raw packet framing, retaining all actual I/O.
old = """        let flags = tun_flags(tun.as_raw_fd())?;
        validate_adopted_tun_flags(flags)?;"""
new = """        use nix::sys::socket::{getpeername, getsockopt, sockopt, SockType, UnixAddr};
        let fd = tun.as_raw_fd();
        // SAFETY: tun owns this descriptor for the duration of the query.
        let borrowed = unsafe { std::os::fd::BorrowedFd::borrow_raw(fd) };
        let packet_pair = cfg!(debug_assertions)
            && getsockopt(&borrowed, sockopt::SockType) == Ok(SockType::Datagram)
            && getpeername::<UnixAddr>(fd).is_ok_and(|addr| addr.is_unnamed());
        if !packet_pair {
            validate_adopted_tun_flags(tun_flags(fd)?)?;
        }"""
original = path.read_bytes()
def lines(text):
    return text.replace("\n", "\r\n").encode()

clean = original.replace(lines(new), lines(old))
if (sha256(clean).hexdigest() != "a9e2eb0e73545dfd683206310eb4dbedd4595daa0dc40ab6e6494d5b4e8d696a"
        or clean.count(lines(old)) != 1):
    raise SystemExit("review Linux tun-rs host fixture against the pinned source")
adapted = clean.replace(lines(old), lines(new))
if adapted != original:
    path.write_bytes(adapted)

# Exercise the real flow/session sweeper under Tokio's virtual clock. The
# upstream expiry test waits relative to the default, so also test its value
# and reuse across both the old 60 s boundary and the original creation time.
test = src / "crates/tunnel/src/udp/tests/lifecycle.rs"
if test.resolve() != test or test.stat().st_nlink != 1:
    raise SystemExit("expected a regular UDP lifecycle test in the host snapshot")
case = """
#[tokio::test(start_paused = true)]
async fn kakushi_udp_idle_timeout_tracks_last_activity() {
    let (tunnel, inner) = inner();
    let wires = [Arc::new(Wire::default()), Arc::new(Wire::default())];
    let gate = GateOutbound::arc(false, wires.clone().map(|w| w as Arc<dyn PacketSession>));
    let _runtime = test_runtime(&tunnel, &inner, gate.clone());
    assert_eq!(inner.live().udp_timeout, Duration::from_secs(300));
    let reply: Arc<dyn UdpReply> = Arc::new(Client::default());
    let inbound = InboundInfo::new(InboundKind::Socks5);
    let send = || {
        let flow = UdpFlow {
            inbound: &inbound, src: source(), conn: 0, dst: target(), dscp: 0,
        };
        handle(&inner, flow, UdpPayload::Borrowed(b"ask"), &reply);
    };
    for (count, idle) in [(1, 0), (2, 75), (3, 295)] {
        tokio::time::sleep(Duration::from_secs(idle)).await;
        send();
        tokio::time::sleep(Duration::from_millis(1)).await;
        assert_eq!(gate.dials.load(Ordering::SeqCst), 1);
        assert_eq!(lock(&wires[0].sent).len(), count);
    }
    tokio::time::sleep(Duration::from_secs(303)).await;
    assert!(wires[0].closed.load(Ordering::Relaxed));
    assert!(inner.nat.flows.is_empty());
    assert!(inner.nat.slots.is_empty());
    assert!(!inner.nat.scanning.load(Ordering::Acquire));
    send();
    tokio::time::sleep(Duration::from_millis(1)).await;
    assert_eq!(gate.dials.load(Ordering::SeqCst), 2);
    assert_eq!(lock(&wires[1].sent).len(), 1);
}
"""
if not test.read_text().endswith(case):
    with test.open("a") as out:
        out.write(case)
