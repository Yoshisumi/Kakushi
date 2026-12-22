"""Route staged Concord system:// exchanges through the selected Android Network."""
from pathlib import Path
import sys


HERE = Path(__file__).resolve().parent
sys.dont_write_bytecode = True
sys.path.insert(0, str(HERE.parent / "tools"))
from sources import PINS, read

source = (HERE.parent / "FlClash/concord").resolve()
revision = PINS["FlClash/concord"][1]
stage = Path(sys.argv[1]).absolute()
if (stage.resolve() != stage or stage.is_relative_to(source)
        or (stage / ".git").exists() or (stage / ".git").is_symlink()):
    raise SystemExit("expected a staged Concord source tree, not a checkout")
changes = {}


def patch(relative, edits):
    dest = stage / relative
    if dest.resolve() != dest or not dest.is_file() or dest.stat().st_nlink != 1:
        raise SystemExit(f"unsafe source path: {relative}")
    original = read(source, "cat-file", "blob", f"{revision}:{relative}")
    text = original.decode()
    for old, new in edits:
        if text.count(old) != 1:
            raise SystemExit(f"review the platform DNS adaptation of {relative}: {old!r}")
        text = text.replace(old, new)
    current = dest.read_bytes()
    if current != text.encode():
        if current != original:
            raise SystemExit(f"unexpected staged source: {relative}")
        changes[dest] = text


def insert(anchor, filename):
    return anchor, (HERE / filename).read_text(encoding="ascii") + "\n" + anchor


patch("crates/proto/src/types/live.rs", [
    ("        pub dns_servers: Option<Vec<String>>,", """        pub dns_servers: Option<Vec<String>>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        pub dns_network: Option<i64>,"""),
])
patch("crates/api/tests/behaviour.rs", [
    ("                dns_servers: None,", "                dns_servers: None,\n                dns_network: None,"),
])
patch("crates/api/src/control/network.rs", [
    ("        if let Some(servers) = params.dns_servers {", """        if let Some(network) = params.dns_network {
            self.engine
                .update_dns_network(network as u64, params.dns_servers.unwrap_or_default());
        } else if let Some(servers) = params.dns_servers {"""),
])

# Share one budget across runtime replacements, even while a cancelled query
# still occupies a blocking thread. Keep the legacy asynchronous entry point.
patch("crates/engine/src/engine.rs", [
    ("    system_dns: Option<Vec<SocketAddr>>,", """    system_dns: Option<Vec<SocketAddr>>,
    dns_network: Option<u64>,"""),
    ("    dns_update_seq: AtomicU64,", """    dns_update_seq: AtomicU64,
    dns_slots: Arc<tokio::sync::Semaphore>,"""),
    ("            dns_update_seq: AtomicU64::new(0),", """            dns_update_seq: AtomicU64::new(0),
            dns_slots: Arc::new(tokio::sync::Semaphore::new(32)),"""),
    ('tracing::warn!("[DNS] updateDns: invalid address {server}");',
     'tracing::warn!("[DNS] updateDns: invalid address");'),
    ("""            tracing::info!("[DNS] updateDns {value}");""", "            held.dns_network = None;"),
    ("    /// `handleUpdateDns`: the newest value", """    pub fn update_dns_network(&self, network: u64, addresses: Vec<String>) {
        let mut held = lock(&self.runtime_settings);
        self.dns_update_seq.fetch_add(1, Ordering::SeqCst);
        held.dns_network = Some(network);
        held.system_dns = (network == 0).then(|| {
            addresses
                .join(",")
                .split(',')
                .filter_map(|s| s.parse().ok())
                .collect()
        });
        if let Some(runtime) = self.runtime() {
            self.install_system_dns(&runtime, &held);
        }
    }

    fn install_system_dns(&self, runtime: &concord_tunnel::Runtime, settings: &RuntimeSettings) {
        if let Some(network) = settings.dns_network {
            runtime.dns.set_system_network(
                network,
                settings.system_dns.clone().unwrap_or_default(),
                self.dns_slots.clone(),
            );
        } else if let Some(servers) = settings.system_dns.clone() {
            runtime.dns.set_system_servers(servers);
        }
    }

    /// `handleUpdateDns`: the newest value"""),
])
patch("crates/engine/src/engine/update.rs", [
    ("""        if let Some(servers) = settings.system_dns.clone() {
            runtime.dns.set_system_servers(servers);
        }""", "        self.install_system_dns(runtime, &settings);"),
])
patch("crates/dns/src/engine.rs", [
    ("""            group.clear_cache();
        }""", """            group.clear_cache();
        }
        self.enhancer.advance_generation();"""),
    ("    pub fn set_system_servers(", """    pub fn set_system_network(
        &self,
        network: u64,
        servers: Vec<SocketAddr>,
        slots: Arc<tokio::sync::Semaphore>,
    ) {
        self.reset_connections();
        self.system.set_network(network, servers, slots, || self.clear_groups());
    }

    pub fn set_system_servers("""),
    ("""        self.system.set(servers);
        self.reset_connections_and_clear_cache();""", """        self.reset_connections();
        self.system.set(servers, || self.clear_groups());"""),
])

# Cache invalidation detaches old flights, but their original listeners still
# get the replies. Fence reverse writes after detaching all groups. Neither
# existing mappings nor the fake IP pools are invalidated by a network change.
patch("crates/dns/src/enhance.rs", [
    ("type Mapping = LruCache<IpAddr, (Host, Option<u64>)>;", """pub(crate) struct Mapping {
    generation: u64,
    entries: LruCache<IpAddr, (Host, Option<u64>)>,
}"""),
    ("        self.mapping = Some(Mutex::new(LruCache::new(MAPPING_SIZE)));", """        self.mapping = Some(Mutex::new(Mapping {
            generation: 0,
            entries: LruCache::new(MAPPING_SIZE),
        }));"""),
    ("        self.insert_mappings([ip], host, query);", """        self.insert_mappings([ip], host, query, None);
    }

    fn generation(&self) -> Option<u64> {
        self.mapping.as_ref().map(|m| lock(m).generation)
    }

    pub(crate) fn advance_generation(&self) {
        if let Some(mapping) = &self.mapping {
            let mut mapping = lock(mapping);
            mapping.generation = mapping.generation.wrapping_add(1);
        }"""),
    ("""        query: Option<u64>,
    ) {
        if let Some(mapping) = &self.mapping {
            let mut mapping = lock(mapping);
            for ip in ips {
                mapping.insert(ip, (Host::from(host), query));""", """        query: Option<u64>,
        generation: Option<u64>,
    ) {
        if let Some(mapping) = &self.mapping {
            let mut mapping = lock(mapping);
            if generation.is_some_and(|g| g != mapping.generation) {
                return;
            }
            for ip in ips {
                mapping.entries.insert(ip, (Host::from(host), query));"""),
    ("theirs.entries_oldest_first()", "theirs.entries.entries_oldest_first()"),
    ("mine.insert(ip, entry.clone());", "mine.entries.insert(ip, entry.clone());"),
    ("mapping.get(&ip).map(|(host, query)| (host.clone(), *query))", """mapping
            .entries
            .get(&ip)
            .map(|(host, query)| (host.clone(), *query))"""),
    ("        let (resp, queries) = traced(", """        let generation = self.enhancer.generation();
        let (resp, queries) = traced("""),
    ("insert_mappings(ips, host, queries.last().copied());",
     "insert_mappings(ips, host, queries.last().copied(), generation);"),
    ("        let generation = self.scripts.generation();", """        let epoch = self.enhancer.generation();
        let generation = self.scripts.generation();"""),
    ("Some(host), &ips, ttl);", "Some(host), &ips, ttl, epoch);"),
    ("host, &record.ips, HOSTS_TTL);", "host, &record.ips, HOSTS_TTL, None);"),
    ("        ttl: u32,\n    ) {", "        ttl: u32,\n        epoch: Option<u64>,\n    ) {"),
    ("self.enhancer.insert_mapping(*ip, host, None);",
     "self.enhancer.insert_mappings([*ip], host, None, epoch);"),
])

# Take a single snapshot of the mode and its payload. An unavailable platform
# resolver must never enter the empty-address fallback, even with DNS disabled.
patch("crates/dns/src/system.rs", [
    insert("struct Refreshed {", "platform-client.rs"),
    ("handed_over: Mutex<Option<Vec<SocketAddr>>>", "handed_over: Mutex<Option<SystemSource>>"),
    ("""    pub(crate) fn set(&self, servers: Vec<SocketAddr>) {
        {
            let mut slot = lock(&self.handed_over);
            *slot = Some(servers);
        }
        self.flush();
    }""", """    pub(crate) fn set(&self, servers: Vec<SocketAddr>, reset: impl FnOnce()) {
        self.replace(SystemSource::Servers(servers), reset);
    }

    fn replace(&self, source: SystemSource, reset: impl FnOnce()) {
        let mut slot = lock(&self.handed_over);
        // Detach flights before cancellation can trigger a retry on the new network.
        // Keep the next snapshot private until the old pipes are closed.
        reset();
        if let Some(SystemSource::Platform(client)) = slot.replace(source) {
            client.retire();
        }
    }"""),
    ("    pub(crate) fn set_blacklist(", """    pub(crate) fn set_network(
        &self,
        network: u64,
        servers: Vec<SocketAddr>,
        slots: Arc<tokio::sync::Semaphore>,
        reset: impl FnOnce(),
    ) {
        let source = match network {
            0 if servers.is_empty() => SystemSource::Unavailable,
            0 => SystemSource::Servers(servers),
            _ => SystemSource::Platform(Arc::new(NetworkClient {
                network,
                slots,
                retired: tokio::sync::Notify::new(),
                writers: Arc::new(Mutex::new(Some(HashMap::new()))),
                next: std::sync::atomic::AtomicU64::new(0),
            })),
        };
        self.replace(source, reset);
    }

    pub(crate) fn set_blacklist("""),
    ("pub(crate) fn servers(&self) -> Vec<SocketAddr>", "fn servers(&self) -> SystemSource"),
    ("return fresh.servers.clone();", "return SystemSource::Servers(fresh.servers.clone());"),
    ("\n        servers\n", "\n        SystemSource::Servers(servers)\n"),
    ("        let mut addrs = self.servers.servers();", """        let mut addrs = match self.servers.servers() {
            SystemSource::Unavailable => return (Vec::new(), false),
            SystemSource::Platform(client) => return (vec![client], false),
            SystemSource::Servers(addrs) => addrs,
        };"""),
])
patch("crates/platform/src/lib.rs", [insert("mod accept;", "platform-wire.rs")])
patch("crates/dns/src/tests/mod.rs", [
    insert("#[tokio::test]\nasync fn the_last_system_servers_win", "platform-tests.rs"),
])

for dest, text in changes.items():
    dest.write_text(text)
