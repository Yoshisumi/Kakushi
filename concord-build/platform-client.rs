// Order publications across resolver instances without sharing their state.
// Only a newer publication in the *same* SystemServers invalidates a flight.
static DNS_CLOCK: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

pub(crate) fn network_stamp() -> u64 {
    DNS_CLOCK.load(std::sync::atomic::Ordering::SeqCst)
}

#[derive(Clone)]
enum SystemSource {
    Unavailable,
    Servers(Vec<SocketAddr>),
    Platform(Arc<NetworkClient>),
}

struct NetworkClient {
    network: u64,
    slots: Arc<tokio::sync::Semaphore>,
    retired: tokio::sync::Notify,
    // A fresh registry per publication, even when Android reuses the handle.
    writers: Arc<Mutex<Option<HashMap<u64, io::PipeWriter>>>>,
    next: std::sync::atomic::AtomicU64,
}

impl NetworkClient {
    fn retire(&self) {
        // Close all pipes synchronously, even for futures no longer polled.
        let writers = lock(&self.writers).take();
        drop(writers);
        self.retired.notify_waiters();
    }
}

struct PendingPipe<'a>(&'a NetworkClient, u64);

impl Drop for PendingPipe<'_> {
    fn drop(&mut self) {
        if let Some(writers) = lock(&self.0.writers).as_mut() {
            writers.remove(&self.1);
        }
    }
}

fn network_changed() -> io::Error {
    io::ErrorKind::Interrupted.into()
}

#[async_trait]
impl Client for NetworkClient {
    async fn exchange(&self, req: &Message, cx: Cx) -> io::Result<Message> {
        use crate::client::{by_deadline, checked, decode, encode, timed_out};

        by_deadline(cx, async {
            let retired = self.retired.notified();
            if lock(&self.writers).is_none() {
                return Err(network_changed());
            }
            let permit = tokio::select! {
                biased;
                _ = retired => return Err(network_changed()),
                permit = self.slots.clone().acquire_owned() => permit.map_err(io::Error::other)?,
            };
            let network = self.network;
            let query = encode(req)?;
            let (reader, writer) = io::pipe()?;
            let id = self.next.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            let writers = self.writers.clone();
            lock(&writers)
                .as_mut()
                .ok_or_else(network_changed)?
                .insert(id, writer);
            let pending = PendingPipe(self, id);
            let answer = tokio::task::spawn_blocking(move || {
                let _permit = permit;
                let remaining = cx
                    .deadline
                    .saturating_duration_since(tokio::time::Instant::now());
                if remaining.is_zero() {
                    return Err(timed_out());
                }
                let timeout = remaining.as_millis().clamp(1, i32::MAX as u128) as i32;
                let mut buf = vec![0; crate::msg::MAX_MESSAGE_BYTES];
                // The blocking pool can queue work after a slot was granted.
                // The Android shim also checks the pipe just before sending.
                if !lock(&writers)
                    .as_ref()
                    .is_some_and(|pipes| pipes.contains_key(&id))
                {
                    return Err(network_changed());
                }
                #[cfg(all(test, not(target_os = "android")))]
                let len = crate::tests::platform_dns(network, &query, &mut buf, timeout, &reader)?;
                #[cfg(not(all(test, not(target_os = "android"))))]
                let len =
                    concord_platform::android_dns(network, &query, &mut buf, timeout, &reader)?;
                buf.truncate(len);
                Ok(buf)
            })
            .await;
            // Dropping the future also closes the writer, waking poll with POLLHUP.
            drop(pending);
            let answer = answer.map_err(io::Error::other)??;
            // Android may rewrite the transaction ID on its dedicated result fd.
            let mut response = checked(req, decode(&answer)?)?;
            response.metadata.id = req.metadata.id;
            Ok(response)
        })
        .await
    }

    fn address(&self) -> String {
        "android".to_owned()
    }
}
