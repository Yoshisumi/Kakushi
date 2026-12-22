//! Plain C entry point in libconcord.so. Do not load the session JNI glue
//! (which starts the core) in the Android UI / subscription process.

/// # Safety
/// `bytes` must stay readable for `size` bytes until the call returns.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn kakushi_check_profile(
    bytes: *const u8,
    size: usize,
    additions: usize,
) -> i32 {
    if bytes.is_null() || size == 0 || size > 32 << 20 || additions > 256 {
        return -1;
    }
    // SAFETY: the caller lends an immutable byte slice. scope joins its
    // child even on unwind. Use the same 32 MiB parsing stack as engine::ops.
    let input = unsafe { std::slice::from_raw_parts(bytes, size) };
    std::panic::catch_unwind(|| {
        std::thread::scope(|scope| {
            std::thread::Builder::new()
                .name("profile-check".to_string())
                .stack_size(32 << 20)
                .spawn_scoped(scope, || concord_engine::preflight::check(input, additions))
                .ok()
                .and_then(|handle| handle.join().ok())
                .unwrap_or(-1)
        })
    })
    .unwrap_or(-1)
}
