#[cfg(not(target_os = "android"))]
const POLLING_NETWORK: u64 = 0x1234_5678_0000_0001;

#[cfg(not(target_os = "android"))]
static POLLING: std::sync::OnceLock<tokio::sync::mpsc::UnboundedSender<bool>> =
    std::sync::OnceLock::new();

#[cfg(not(target_os = "android"))]
pub(crate) fn platform_dns(
    network: u64,
    query: &[u8],
    answer: &mut [u8],
    timeout: i32,
    reader: &std::io::PipeReader,
) -> std::io::Result<usize> {
    if network != POLLING_NETWORK {
        return concord_platform::android_dns(network, query, answer, timeout, reader);
    }
    use std::io::Read;
    let events = POLLING.get().unwrap();
    events.send(true).unwrap();
    assert_eq!((&*reader).read(&mut [0])?, 0);
    let _ = events.send(false);
    Err(std::io::ErrorKind::Interrupted.into())
}

#[cfg(not(target_os = "android"))]
#[tokio::test]
async fn kakushi_switch_cancels_slot_waiters_even_when_handle_is_reused() {
    use crate::client::{Client, decode};
    use crate::dialer::{Cx, Shared};
    use crate::system::SystemClient;

    let (resolver, sink) = build(&config(&["system://".to_string()]));
    let client = SystemClient::new(
        resolver.system.clone(),
        Arc::new(Shared::of(&deps(&sink))),
        Vec::new(),
    );
    let slots = Arc::new(tokio::sync::Semaphore::new(32));
    let held = slots.acquire_many(32).await.unwrap();
    resolver.set_system_network(7, Vec::new(), slots.clone());
    let req = decode(&query_bytes("queued.test", RecordType::A)).unwrap();
    let pending = client.exchange(&req, Cx::new(Initiator::App));
    tokio::pin!(pending);
    assert!(futures_util::poll!(&mut pending).is_pending());
    resolver.set_system_network(0, Vec::new(), slots.clone());
    resolver.set_system_network(7, Vec::new(), slots.clone());
    let err = tokio::time::timeout(Duration::from_secs(1), pending)
        .await
        .unwrap()
        .unwrap_err();
    assert_eq!(err.kind(), std::io::ErrorKind::Interrupted);
    drop(held);
    let err = client
        .exchange(&req, Cx::new(Initiator::App))
        .await
        .unwrap_err();
    assert_eq!(err.kind(), std::io::ErrorKind::Unsupported);
    assert_eq!(slots.available_permits(), 32);
}

#[cfg(not(target_os = "android"))]
#[test]
fn kakushi_switch_skips_queued_blocking_work() {
    use crate::client::{Client, decode};
    use crate::dialer::{Cx, Shared};
    use crate::system::SystemClient;

    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .max_blocking_threads(1)
        .build()
        .unwrap()
        .block_on(async {
            let (resolver, sink) = build(&config(&["system://".to_string()]));
            let client = SystemClient::new(
                resolver.system.clone(),
                Arc::new(Shared::of(&deps(&sink))),
                Vec::new(),
            );
            let slots = Arc::new(tokio::sync::Semaphore::new(32));
            resolver.set_system_network(9, Vec::new(), slots.clone());
            let (release, gate) = std::sync::mpsc::channel::<()>();
            let busy = tokio::task::spawn_blocking(move || gate.recv());
            let req = decode(&query_bytes("worker.test", RecordType::A)).unwrap();
            let pending = client.exchange(&req, Cx::new(Initiator::App));
            tokio::pin!(pending);
            assert!(futures_util::poll!(&mut pending).is_pending());
            assert_eq!(slots.available_permits(), 31);
            resolver.set_system_network(10, Vec::new(), slots.clone());
            release.send(()).unwrap();
            busy.await.unwrap().unwrap();
            assert_eq!(
                pending.await.unwrap_err().kind(),
                std::io::ErrorKind::Interrupted
            );
            assert_eq!(slots.available_permits(), 32);
        });
}

#[cfg(not(target_os = "android"))]
#[tokio::test]
async fn kakushi_switch_to_servers_closes_platform_pipe_without_repolling() {
    use crate::client::{Client, decode};
    use crate::dialer::{Cx, Shared};
    use crate::system::SystemClient;

    let (tx, mut events) = tokio::sync::mpsc::unbounded_channel();
    POLLING.set(tx).unwrap();
    let (resolver, sink) = build(&config(&["system://".to_string()]));
    let client = SystemClient::new(
        resolver.system.clone(),
        Arc::new(Shared::of(&deps(&sink))),
        Vec::new(),
    );
    let slots = Arc::new(tokio::sync::Semaphore::new(32));
    resolver.set_system_network(POLLING_NETWORK, Vec::new(), slots.clone());
    let req = decode(&query_bytes("poll.test", RecordType::A)).unwrap();
    let pending = client.exchange(&req, Cx::new(Initiator::App));
    tokio::pin!(pending);
    assert!(futures_util::poll!(&mut pending).is_pending());
    let limit = Duration::from_secs(2);
    assert_eq!(
        tokio::time::timeout(limit, events.recv()).await.unwrap(),
        Some(true)
    );
    resolver.set_system_servers(vec!["127.0.0.1:53".parse().unwrap()]);
    assert_eq!(
        tokio::time::timeout(limit, events.recv()).await.unwrap(),
        Some(false)
    );
    assert_eq!(
        pending.await.unwrap_err().kind(),
        std::io::ErrorKind::Interrupted
    );
    assert_eq!(slots.available_permits(), 32);
}

#[cfg(not(target_os = "android"))]
#[tokio::test]
async fn kakushi_network_discards_cached_answers_and_never_uses_default_udp() {
    use crate::client::{Client, decode};
    use crate::dialer::{Cx, Shared};
    use crate::system::SystemClient;

    let server = serve_udp(answer_with(Ipv4Addr::new(10, 6, 0, 1)), Duration::ZERO).await;
    let (resolver, sink) = build(&config(&["system://".to_string()]));
    let client = SystemClient::new(
        resolver.system.clone(),
        Arc::new(Shared::of(&deps(&sink))),
        vec![server.addr],
    );
    let host = "platform.test";
    resolver.set_system_servers(vec![server.addr]);
    assert_eq!(
        lookup_v4(&resolver, host).await.unwrap(),
        vec![ip("10.6.0.1")]
    );
    let hits = server.hits();

    let slots = Arc::new(tokio::sync::Semaphore::new(32));
    resolver.set_system_network(1 << 40, Vec::new(), slots.clone());
    let req = decode(&query_bytes(host, RecordType::A)).unwrap();
    let err = client
        .exchange(&req, Cx::new(Initiator::App))
        .await
        .unwrap_err();
    assert_eq!(err.kind(), std::io::ErrorKind::Unsupported);
    assert_eq!(slots.available_permits(), 32);
    assert!(lookup_v4(&resolver, host).await.is_err());
    assert_eq!(server.hits(), hits);
}

#[tokio::test]
async fn kakushi_explicit_empty_blocks_default_but_legacy_empty_and_valid_servers_work() {
    use crate::client::{Client, decode};
    use crate::dialer::{Cx, Shared};
    use crate::system::SystemClient;

    let fallback = serve_udp(answer_with(Ipv4Addr::new(10, 6, 0, 2)), Duration::ZERO).await;
    let selected = serve_udp(answer_with(Ipv4Addr::new(10, 6, 0, 3)), Duration::ZERO).await;
    let mut cfg = config(&[]);
    cfg.enable = false;
    let (resolver, sink) = build(&cfg);
    let client = SystemClient::new(
        resolver.system.clone(),
        Arc::new(Shared::of(&deps(&sink))),
        vec![fallback.addr],
    );
    let req = decode(&query_bytes("empty.test", RecordType::A)).unwrap();
    let slots = Arc::new(tokio::sync::Semaphore::new(32));
    resolver.set_system_network(0, Vec::new(), slots.clone());
    assert!(
        client
            .exchange(&req, Cx::new(Initiator::App))
            .await
            .is_err()
    );
    assert_eq!(fallback.hits(), 0);

    resolver.set_system_network(0, vec![selected.addr], slots);
    assert_eq!(
        lookup_v4(&resolver, "selected.test").await.unwrap(),
        vec![ip("10.6.0.3")]
    );
    assert_eq!(selected.hits(), 1);
    resolver.set_system_servers(Vec::new());
    client
        .exchange(&req, Cx::new(Initiator::App))
        .await
        .unwrap();
    assert_eq!(fallback.hits(), 1);
}

#[tokio::test]
async fn kakushi_detached_flight_must_not_send_on_restored_network() {
    let selected = serve_udp(answer_with(Ipv4Addr::new(10, 6, 0, 4)), Duration::ZERO).await;
    let (resolver, _) = build(&config(&["system://".to_string()]));
    let slots = Arc::new(tokio::sync::Semaphore::new(32));
    resolver.set_system_network(0, Vec::new(), slots.clone());

    // On the single-thread runtime the flight is registered, but its task
    // cannot have run yet. A queued retry crosses precisely the same boundary.
    let pending = lookup_v4(&resolver, "detached.test");
    tokio::pin!(pending);
    assert!(futures_util::poll!(&mut pending).is_pending());
    resolver.set_system_network(0, vec![selected.addr], slots);
    assert!(pending.await.is_err());
    assert_eq!(selected.hits(), 0);
    assert_eq!(
        lookup_v4(&resolver, "detached.test").await.unwrap(),
        vec![ip("10.6.0.4")]
    );
    assert_eq!(selected.hits(), 1);
}

#[tokio::test]
async fn kakushi_other_resolver_cannot_split_a_shared_flight() {
    let server = serve_udp(answer_with(Ipv4Addr::new(10, 6, 0, 6)), Duration::ZERO).await;
    let (resolver, _) = build(&config(&["system://".to_string()]));
    let (other, _) = build(&config(&["system://".to_string()]));
    resolver.set_system_servers(vec![server.addr]);
    let first = lookup_v4(&resolver, "shared.test");
    tokio::pin!(first);
    assert!(futures_util::poll!(&mut first).is_pending());
    other.set_system_servers(vec![server.addr]);
    let next = lookup_v4(&resolver, "shared.test");
    tokio::pin!(next);
    assert!(futures_util::poll!(&mut next).is_pending());
    assert_eq!(first.await.unwrap(), vec![ip("10.6.0.6")]);
    assert_eq!(next.await.unwrap(), vec![ip("10.6.0.6")]);
    assert_eq!(server.hits(), 1);
}

#[tokio::test]
async fn kakushi_dual_and_bootstrap_inherit_the_original_network() {
    let server = serve_udp(answer_with(Ipv4Addr::new(10, 6, 0, 5)), Duration::ZERO).await;
    let (resolver, _) = build(&config(&["system://".to_string()]));
    let slots = Arc::new(tokio::sync::Semaphore::new(32));
    resolver.set_system_network(0, Vec::new(), slots.clone());
    let cx = crate::dialer::Cx::new(Initiator::App);
    let pending = resolver.main.lookup_dual("both.test", Initiator::App);
    tokio::pin!(pending);
    assert!(futures_util::poll!(&mut pending).is_pending());
    resolver.set_system_network(0, vec![server.addr], slots);
    assert!(pending.await.is_err());
    assert!(
        resolver
            .main
            .lookup_ips("boot.test", true, cx)
            .await
            .is_err()
    );
    assert_eq!(server.hits(), 0);
    assert_eq!(
        lookup_v4(&resolver, "boot.test").await.unwrap(),
        vec![ip("10.6.0.5")]
    );
    assert_eq!(server.hits(), 1);
}

#[tokio::test]
async fn kakushi_late_reply_cannot_overwrite_new_reverse_mapping() {
    let old = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let addr = Ipv4Addr::new(93, 184, 216, 34);
    let new = serve_udp(answer_with(addr), Duration::ZERO).await;
    let mut cfg = config(&["system://".to_string()]);
    cfg.enhanced_mode = EnhancedMode::RedirHost;
    let (resolver, _) = build(&cfg);
    resolver.set_system_servers(vec![old.local_addr().unwrap()]);
    let kept = ip("93.184.216.35");
    resolver.insert_host_by_ip(kept, "kept.test");

    let pending = ask_a(&resolver, "old.test");
    tokio::pin!(pending);
    assert!(futures_util::poll!(&mut pending).is_pending());
    let mut buf = [0; 4096];
    let (len, peer) = tokio::time::timeout(Duration::from_secs(2), old.recv_from(&mut buf))
        .await
        .unwrap()
        .unwrap();
    let reply = answer_with(addr)(&parse(&buf[..len])).unwrap();
    resolver.set_system_servers(vec![new.addr]);
    let shared = IpAddr::V4(addr);
    assert_eq!(first_a(&ask_a(&resolver, "new.test").await), Some(shared));
    let current = resolver.find_answer_by_ip(shared).unwrap();
    assert_eq!(current.0.as_str(), "new.test");

    old.send_to(&reply.to_vec().unwrap(), peer).await.unwrap();
    assert_eq!(first_a(&pending.await), Some(shared));
    assert_eq!(resolver.find_answer_by_ip(shared), Some(current));
    assert_eq!(resolver.find_host_by_ip(kept).as_deref(), Some("kept.test"));
}
