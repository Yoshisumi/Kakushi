use std::env::{self, VarError};
use std::io;
use std::mem::{offset_of, size_of, zeroed};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};

fn broker_name() -> io::Result<Option<String>> {
    match env::var("KAKUSHI_TRANSPARENT_SOCKET") {
        Err(VarError::NotPresent) => Ok(None),
        Ok(name) if name.strip_prefix("kakushi-").is_some_and(|suffix| {
            suffix.len() == 32 && suffix.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
        }) => Ok(Some(name)),
        _ => Err(io::ErrorKind::InvalidInput.into()),
    }
}

pub fn android_tproxy_hosts() -> Option<&'static [IpAddr]> {
    const V4: IpAddr = IpAddr::V4(Ipv4Addr::LOCALHOST);
    const V6: IpAddr = IpAddr::V6(Ipv6Addr::LOCALHOST);
    if !matches!(broker_name(), Ok(Some(_))) {
        return None;
    }
    if matches!(env::var("KAKUSHI_TRANSPARENT_V6").as_deref(), Ok("1")) {
        Some(&[V4, V6])
    } else {
        Some(&[V4])
    }
}

fn connect_root(name: &str) -> io::Result<OwnedFd> {
    let flags = libc::SOCK_STREAM | libc::SOCK_CLOEXEC | libc::SOCK_NONBLOCK;
    // SAFETY: no pointers; a successful call returns a new descriptor.
    let fd = unsafe { libc::socket(libc::AF_UNIX, flags, 0) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: the new descriptor has no other owner.
    let stream = unsafe { OwnedFd::from_raw_fd(fd) };
    // SAFETY: sockaddr_un contains only integers and an inline byte array.
    let mut addr: libc::sockaddr_un = unsafe { zeroed() };
    addr.sun_family = libc::AF_UNIX as _;
    if name.len() >= addr.sun_path.len() {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    for (out, byte) in addr.sun_path.iter_mut().skip(1).zip(name.bytes()) {
        *out = byte as _;
    }
    // The leading NUL selects the abstract namespace. A trailing NUL changes the name.
    let len = offset_of!(libc::sockaddr_un, sun_path) + 1 + name.len();
    // SAFETY: len covers the family and exactly the initialized abstract address.
    if unsafe { libc::connect(fd, (&raw const addr).cast(), len as _) } != 0 {
        return Err(io::Error::last_os_error());
    }
    let mut peer = libc::ucred {
        pid: 0,
        uid: !0,
        gid: 0,
    };
    let mut len = size_of::<libc::ucred>() as libc::socklen_t;
    // SAFETY: peer is writable for len bytes; the descriptor is live.
    let rc = unsafe {
        libc::getsockopt(
            fd,
            libc::SOL_SOCKET,
            libc::SO_PEERCRED,
            (&raw mut peer).cast(),
            &raw mut len,
        )
    };
    if rc != 0 {
        return Err(io::Error::last_os_error());
    }
    if len as usize != size_of::<libc::ucred>() || peer.uid != 0 {
        return Err(io::ErrorKind::PermissionDenied.into());
    }
    Ok(stream)
}

fn send_socket(stream: &OwnedFd, socket: &impl AsRawFd, data: &[u8]) -> io::Result<()> {
    let mut iov = libc::iovec {
        iov_base: data.as_ptr().cast_mut().cast(),
        iov_len: data.len(),
    };
    let mut control = [0usize; 4];
    let fd_len = size_of::<RawFd>();
    // SAFETY: zero initializes the unused msghdr fields to null pointers and zero lengths.
    let mut msg: libc::msghdr = unsafe { zeroed() };
    msg.msg_iov = &raw mut iov;
    msg.msg_iovlen = 1;
    msg.msg_control = control.as_mut_ptr().cast();
    // SAFETY: one cmsghdr and one fd occupy 16 or 24 bytes on Android, aligned to usize.
    // All buffers and both descriptors stay live until sendmsg returns.
    let sent = unsafe {
        msg.msg_controllen = libc::CMSG_SPACE(fd_len as _) as _;
        let header = libc::CMSG_FIRSTHDR(&raw const msg);
        (*header).cmsg_level = libc::SOL_SOCKET;
        (*header).cmsg_type = libc::SCM_RIGHTS;
        (*header).cmsg_len = libc::CMSG_LEN(fd_len as _) as _;
        libc::CMSG_DATA(header)
            .cast::<RawFd>()
            .write_unaligned(socket.as_raw_fd());
        libc::sendmsg(stream.as_raw_fd(), &raw const msg, libc::MSG_NOSIGNAL)
    };
    match sent {
        n if n == data.len() as isize => Ok(()),
        -1 => Err(io::Error::last_os_error()),
        _ => Err(io::ErrorKind::WriteZero.into()),
    }
}

fn acknowledged(stream: &OwnedFd) -> io::Result<()> {
    let mut poll = libc::pollfd {
        fd: stream.as_raw_fd(),
        events: libc::POLLIN,
        revents: 0,
    };
    // SAFETY: one writable pollfd. Connect and send are nonblocking; only the ack waits.
    match unsafe { libc::poll(&raw mut poll, 1, 500) } {
        -1 => return Err(io::Error::last_os_error()),
        0 => return Err(io::ErrorKind::TimedOut.into()),
        _ => {}
    }
    let mut ack = 0u8;
    // SAFETY: the nonblocking receive can write only the one byte of ack.
    match unsafe { libc::recv(poll.fd, (&raw mut ack).cast(), 1, 0) } {
        1 if ack == 1 => Ok(()),
        -1 => Err(io::Error::last_os_error()),
        0 => Err(io::ErrorKind::UnexpectedEof.into()),
        _ => Err(io::ErrorKind::PermissionDenied.into()),
    }
}

/// Only an absent broker permits the caller to use the upstream socket options.
pub(crate) fn request(socket: &impl AsRawFd, is_v6: bool) -> io::Result<bool> {
    let Some(name) = broker_name()? else {
        return Ok(false);
    };
    let stream = connect_root(&name)?;
    send_socket(&stream, socket, &[if is_v6 { 6 } else { 4 }])?;
    acknowledged(&stream)?;

    // Linux UAPI linux/in.h and linux/in6.h. Check the shared socket before binding.
    const IP_TRANSPARENT: libc::c_int = 19;
    const IPV6_TRANSPARENT: libc::c_int = 75;
    let (level, option) = if is_v6 {
        (libc::SOL_IPV6, IPV6_TRANSPARENT)
    } else {
        (libc::SOL_IP, IP_TRANSPARENT)
    };
    let mut flag: libc::c_int = 0;
    let mut len = size_of::<libc::c_int>() as libc::socklen_t;
    // SAFETY: flag is writable for len bytes and the caller retains the socket.
    let rc = unsafe {
        libc::getsockopt(
            socket.as_raw_fd(),
            level,
            option,
            (&raw mut flag).cast(),
            &raw mut len,
        )
    };
    if rc != 0 {
        return Err(io::Error::last_os_error());
    }
    if len as usize != size_of::<libc::c_int>() || flag != 1 {
        return Err(io::ErrorKind::PermissionDenied.into());
    }
    Ok(true)
}

// IP_TRANSPARENT alone does not permit an Android app to bind a privileged
// UDP source port (e.g. a QUIC reply from port 443). Delegate the bind only
// for those replies; keep connect and data handling in the app.
pub(crate) fn bind_reply(socket: &socket2::Socket, from: std::net::SocketAddr) -> io::Result<()> {
    if from.port() >= 1024 || broker_name()?.is_none() {
        crate::make_transparent(socket, from.is_ipv6())?;
        return socket.bind(&from.into());
    }
    let mut data = vec![if from.is_ipv6() { 0x86 } else { 0x84 }];
    data.extend_from_slice(&from.port().to_be_bytes());
    match from.ip() {
        IpAddr::V4(addr) => data.extend_from_slice(&addr.octets()),
        IpAddr::V6(addr) => data.extend_from_slice(&addr.octets()),
    }
    let stream = connect_root(&broker_name()?.ok_or(io::ErrorKind::NotFound)?)?;
    send_socket(&stream, socket, &data)?;
    acknowledged(&stream)?;
    if socket.local_addr()?.as_socket() != Some(from) {
        return Err(io::ErrorKind::AddrNotAvailable.into());
    }
    Ok(())
}
