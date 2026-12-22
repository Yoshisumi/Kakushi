#[cfg(target_os = "android")]
pub fn android_dns(
    network: u64,
    query: &[u8],
    answer: &mut [u8],
    timeout_ms: i32,
    cancel: &std::io::PipeReader,
) -> std::io::Result<usize> {
    use std::os::fd::AsRawFd;

    unsafe extern "C" {
        fn kakushi_android_dns(
            network: u64,
            query: *const u8,
            length: usize,
            answer: *mut u8,
            capacity: usize,
            timeout_ms: i32,
            cancel_fd: i32,
        ) -> i32;
    }

    // SAFETY: the synchronous shim borrows both disjoint slices and the live
    // pipe fd only for this call. It writes at most capacity bytes and never
    // closes or retains the fd.
    let result = unsafe {
        kakushi_android_dns(
            network,
            query.as_ptr(),
            query.len(),
            answer.as_mut_ptr(),
            answer.len(),
            timeout_ms,
            cancel.as_raw_fd(),
        )
    };
    if result < 0 {
        return Err(std::io::Error::from_raw_os_error(result.saturating_neg()));
    }
    let len = result as usize;
    if len == 0 || len > answer.len() {
        return Err(std::io::ErrorKind::InvalidData.into());
    }
    Ok(len)
}

#[cfg(not(target_os = "android"))]
pub fn android_dns(
    _: u64,
    _: &[u8],
    _: &mut [u8],
    _: i32,
    _: &std::io::PipeReader,
) -> std::io::Result<usize> {
    Err(std::io::ErrorKind::Unsupported.into())
}
