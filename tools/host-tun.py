"""Use the socket-pair packet fixture in the Linux JNI test build only."""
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
