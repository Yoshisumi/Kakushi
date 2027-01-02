"""Kakushi's embedded-core policy, applied only to a staged Concord checkout."""
from pathlib import Path
import sys


sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools"))
from sources import PINS, read
import kakusu_input as fork

kakusu = "--kakusu" in sys.argv

source = Path(__file__).resolve().parents[1] / "FlClash/concord"
stage = Path(sys.argv[1]).resolve()
revision = PINS["FlClash/concord"][1]
if stage == source.resolve() or source.resolve() in stage.parents or (stage / ".git").exists():
    raise SystemExit("expected a staged Concord source tree, not a checkout")


def patch(relative, edits):
    dest = stage / relative
    if dest.resolve() != dest or not dest.is_file() or dest.stat().st_nlink != 1:
        raise SystemExit(f"unsafe source path: {relative}")
    # Derive the same output on clean and incremental builds. Avoid touching
    # the timestamp of an unchanged file: Cargo would rebuild each ABI.
    text = (fork.files()[relative][0] if kakusu else
            read(source, "cat-file", "blob", f"{revision}:{relative}")).decode()
    for old, new in edits:
        if text.count(old) != 1:
            raise SystemExit(f"review the Kakushi adaptation of {relative}")
        text = text.replace(old, new)
    if dest.read_text() != text:
        dest.write_text(text)


# The foreground dashboard needs two counters every second. Avoid the
# detailed diagnostics walk (rules, DNS, providers, TUN and allocator state).
# Do not change the wire shape of any upstream view.
patch("crates/proto/src/types/stats.rs", [
    ("    Summary,\n    Detail,", "    Summary,\n    Detail,\n    Dashboard,"),
    ('            "detail" => Ok(Self::Detail),',
     '            "detail" => Ok(Self::Detail),\n            "dashboard" => Ok(Self::Dashboard),'),
    ('&["summary", "detail"]', '&["summary", "detail", "dashboard"]'),
    ("""    pub struct CoreStats {
        pub rss: u64,""", """    pub struct CoreStats {
        pub rss: u64,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        pub open_connections: Option<u64>,"""),
])
patch("crates/api/src/convert/stats.rs", [
    ("        rss: stats.rss,", "        rss: stats.rss,\n        open_connections: None,"),
])
patch("crates/api/src/control/lifecycle.rs", [
    ("        let stats = match params.view {", """        if params.view == Some(StatsView::Dashboard) {
            return Ok(CoreStats {
                rss: self.engine.memory_stats().rss,
                open_connections: Some(self.engine.connection_count() as u64),
                ..CoreStats::default()
            });
        }
        let stats = match params.view {"""),
])

# The upstream selector normally returns the first member if a manual or
# default selection disappears. That member can be DIRECT. Reject *inside*
# the pick, before the service receives a resource event, even for an empty
# group with an explicit fallback. A user clearing a pick still selects first.
patch("crates/group/src/group.rs", [
    ("""        if self.parts.explicit_fallback && fallback {
            return Pick::Node(Node::Leaf(self.parts.empty_fallback.clone()));
        }
""", ""),
    ("""        if fallback {
            return Pick::Node(Node::Leaf(self.parts.empty_fallback.clone()));
        }""", """        if fallback {
            if !self.parts.explicit_fallback || self.empty_fallback().name().as_ref() == "REJECT" {
                return Pick::Rejected {
                    reason: Arc::from("group has no available member"),
                    shown: Arc::from("REJECT"),
                };
            }
            return Pick::Node(Node::Leaf(self.parts.empty_fallback.clone()));
        }"""),
] if kakusu else [
    ("""    ) -> Pick {
        match members.emptiness() {""", """    ) -> Pick {
        if let Policy::Select { default_selected } = &self.parts.policy {
            let chosen = self.parts.shared.selections.get(&self.parts.name)
                .unwrap_or_else(|| default_selected.clone());
            if !chosen.is_empty() {
                if let Some(node) = members.find(&chosen) {
                    return Pick::Node(node.clone());
                }
                if !self.lists(members, &chosen) {
                    let unsupported = self.parts.quarantined.contains(&*chosen)
                        || members.ghosts().iter().any(|ghost| ghost.name == chosen);
                    return Pick::Rejected {
                        reason: Arc::from(if unsupported {
                            "selected node is not supported by this core"
                        } else {
                            "selected node is unavailable"
                        }),
                        shown: Arc::from(""),
                    };
                }
            }
        }
        match members.emptiness() {"""),
    ("""            Emptiness::Fallback => {
                return Pick::Node(Node::Leaf(self.parts.empty_fallback.clone()));
            }""", """            Emptiness::Fallback => {
                // An unknown fallback resolves to COMPATIBLE upstream. Refuse
                // that implicit direct path even if the filter empties later.
                // A rejected pick also beats disable-udp on an outer group.
                if !self.parts.explicit_fallback || self.empty_fallback().name().as_ref() == "REJECT" {
                    return Pick::Rejected {
                        reason: Arc::from("group has no available member"),
                        shown: Arc::from("REJECT"),
                    };
                }
                return Pick::Node(Node::Leaf(self.parts.empty_fallback.clone()));
            }"""),
    ("""            Policy::Select { default_selected } => {
                let chosen = self
                    .parts
                    .shared
                    .selections
                    .get(&self.parts.name)
                    .or_else(|| Some(default_selected.clone()).filter(|name| !name.is_empty()));
                if let Some(chosen) = chosen {
                    if let Some(node) = members.find(&chosen) {
                        return Pick::Node(node.clone());
                    }
                    let ghost = members.ghosts().iter().find(|ghost| ghost.name == chosen);
                    if ghost.is_some() || self.parts.quarantined.contains(&*chosen) {
                        return Pick::Rejected {
                            reason: Arc::from(format!(
                                "the selected node {chosen} is not supported by this core"
                            )),
                            shown: ghost.map_or_else(|| chosen.clone(), |ghost| ghost.name.clone()),
                        };
                    }
                }
                Pick::Node(first.clone())
            }""", """            Policy::Select { .. } => Pick::Node(first.clone()),"""),
])

if kakusu:
    patch("crates/group/src/outbounds/select.rs", [
        # A deliberate clear stores Some("") to override default-selected.
        # Only a missing *named* choice should fail closed.
        ("""        if let Some(node) = members.find(&chosen) {""", """        if chosen.is_empty() {
            return None;
        }
        if let Some(node) = members.find(&chosen) {"""),
        ("""        } else {
            return None;
        };
        Some(Pick::Rejected {""", """        } else if default.is_some() {
            String::from("selected node is unavailable")
        } else {
            return None;
        };
        Some(Pick::Rejected {"""),
    ])

# The configuration parser accepts any method name. Consult the actual
# outbound's method table before an unattended refresh replaces a profile.
patch("crates/proxy/src/lib.rs", [
    ("mod ss;", """mod ss;

pub fn supports_ss_method(name: &str) -> bool {
    matches!(name, "chacha20" | "xchacha20") || ss::crypto::parse_method(name).is_ok()
}"""),
])

# Earlier builds could cache the parsed subset of a partly invalid domain
# list. Only reuse compiled sets produced under the complete-set policy.
patch("crates/engine/src/resources/rule_cache.rs", [
    ("const REVISION: u32 = 2;", "const REVISION: u32 = 3;"),
])

# Do this at domain insertion, after comments, YAML quoting and any CIDRs
# have been handled. A misplaced list header or a downloaded error page
# otherwise counts as a successful update with no matching domains.
patch("crates/rules/src/ruleset/mod.rs", [
    ("""    if entry.contains('/') {
        return Some(format!(
            "skip invalid domain from rule provider: invalid domain {entry:?}: slash is not allowed"
        ));
    }""", r"""    if entry.chars().any(|c| {
        c.is_whitespace() || c.is_control() ||
            matches!(c, '/' | ':' | ',' | '<' | '>' | '{' | '}' | '[' | ']' | '"' | '\'' | '\u{fffd}')
    }) {
        return Some("invalid domain in rule provider".to_owned());
    }"""),
])

# Keep large, simple block lists streaming. A flow sequence or a second
# key needs the document parser: the line reader would drop one list.
patch("crates/rules/src/ruleset/lines.rs", [
    # A text list can have Surge-style headers. Do not confuse a comment
    # with a malformed classical rule or publish it as a bare domain.
    ("""!line.starts_with('#') && !line.starts_with("//")""",
     """!line.starts_with(['#', ';']) && !line.starts_with("//")"""),
    ("pub(crate) fn has_head(buf: &[u8]) -> bool {", r"""pub(super) fn single_block(buf: &[u8]) -> Result<bool, RuleSetError> {
    let text = std::str::from_utf8(buf).map_err(|_| RuleSetError::InvalidFormat)?;
    let (mut start, mut end, mut head, mut block) = (true, false, false, true);
    for line in unmarked(text).lines().map(str::trim) {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        if end {
            return Err(RuleSetError::InvalidFormat);
        }
        if start && line.starts_with("%YAML ") {
            continue;
        }
        if let Some(rest) = line.strip_prefix("---")
            && (rest.is_empty() || rest.starts_with(char::is_whitespace))
        {
            if !start {
                return Err(RuleSetError::InvalidFormat);
            }
            start = false;
            if after_scalar(rest) {
                continue;
            }
        }
        start = false;
        if line.strip_prefix("...").is_some_and(after_scalar) {
            end = true;
        } else if !head && is_head(line) {
            head = true;
        } else if block && head && line.starts_with('-') {
            if item_of(line).is_none_or(|item| item.trim().is_empty()) {
                return Err(RuleSetError::InvalidFormat);
            }
        } else {
            block = false;
        }
    }
    Ok(block && head)
}

pub(crate) fn has_head(buf: &[u8]) -> bool {"""),
])
patch("crates/rules/src/ruleset/convert.rs", [
    ("                    .filter(|entry| !entry.is_empty())\n", ""),
])
patch("crates/rules/src/ruleset/detect.rs", [
    ("""            line.trim_ascii()
        })
        .find(|line| {
            !(line.is_empty()
                || line.starts_with(b"#")
                || line.starts_with(b"//")
                || line.starts_with(b"---"))
        })""", """            let line = line.trim_ascii();
            line.strip_prefix(b"---")
                .filter(|rest| rest.is_empty() || rest[0].is_ascii_whitespace())
                .map_or(line, |rest| rest.trim_ascii_start())
        })
        .find(|line| {
            !(line.is_empty() || line.starts_with(b"#") || line.starts_with(b";") || line.starts_with(b"//")
                || line.starts_with(b"%YAML "))
        })"""),
    ("""    if let Some(entries) = entries {
        return Ok((format, entries));""", """    if let Some(mut entries) = entries {
        entries.retain(|entry| !entry.is_empty());
        return Ok((format, entries));"""),
    ("""        let (format, entries) = match format {
            Some(format) => (format, None),""", """        let (format, mut entries) = match format {
            Some(format) => (format, None),"""),
    ("        let behavior = behavior.or((format == Format::DomainSet).then_some(Behavior::Domain));",
     r"""        if format == Format::Yaml {
            if !lines::single_block(bytes)? && entries.is_none() {
                let YamlDocument::Entries(items) = convert::yaml_document(bytes) else {
                    return Err(RuleSetError::InvalidFormat);
                };
                entries = Some(items);
            }
            if entries.as_ref().is_some_and(|items| items.iter().any(String::is_empty)) {
                return Err(RuleSetError::InvalidFormat);
            }
        } else if matches!(format, Format::Text | Format::DomainSet) && first_line(bytes).is_some_and(|line| {
            line.starts_with(['{', '<']) || line.split_once(':').is_some_and(|(key, _)|
                matches!(key.trim().trim_matches(['"', '\'']), "payload" | "rules"))
        }) {
            // A broken flow document must not be interpreted as a bare domain.
            return Err(RuleSetError::InvalidFormat);
        }
        let behavior = behavior.or((format == Format::DomainSet).then_some(Behavior::Domain));"""),
])

# Each ParsedRuleSet warning represents a skipped entry or compilation
# failure. Check *after* the upstream repair attempts, before commit_cache.
patch("crates/engine/src/resources/rule_providers.rs", [
    ("impl RuleProvider {", """type GeoSource<'a> = (&'a super::GeoUrls, &'a dyn Fetcher);

fn complete(parsed: &ParsedRuleSet) -> bool {
    parsed.set.count() > 0 && parsed.warnings.is_empty() && parsed.geo_faults.is_empty()
}

impl RuleProvider {"""),
    ("""        if let Some(parsed) = fallback {
            provider.publish(parsed);
        }""", """        // Reapplying the same resource can carry forward a
        // functioning rule set. Do not replace it with fallback entries.
        if let Some(parsed) = fallback
            && complete(&parsed)
            && provider.handle.count() == 0
        {
            provider.publish(parsed);
        }"""),
    ("""    async fn fetch_geo_faults(&self, faults: &[GeoFault]) {
        let urls = self.geo.urls.load_full();""", """    async fn fetch_geo_faults(&self, faults: &[GeoFault], (urls, fetcher): GeoSource<'_>) {"""),
    ("self.geo.fetch_missing(file, &urls, &*self.fetcher)", "self.geo.fetch_missing(file, urls, fetcher)"),
    ("self.geo.replace_invalid(file, &urls, &*self.fetcher)", "self.geo.replace_invalid(file, urls, fetcher)"),
    ("fn parse_repairing<E, F>(&self, parse:", "fn parse_repairing<E, F>(&self, source: GeoSource<'_>, parse:"),
    ("self.fetch_geo_faults(&parsed.geo_faults)", "self.fetch_geo_faults(&parsed.geo_faults, source)"),
    ("fn parse_entries(&self, provider: &RuleProvider, entries: &[String])",
     "fn parse_entries(&self, provider: &RuleProvider, entries: &[String], source: GeoSource<'_>)"),
    (".parse_repairing(|| {", ".parse_repairing(source, || {"),
    (".parse_repairing(|| self.parse(provider, body.clone(), compiled.clone()))",
     ".parse_repairing((&self.geo.urls.load_full(), &*self.fetcher), || self.parse(provider, body.clone(), compiled.clone()))"),
    ("""        if let RuleSource::Inline { payload } = &provider.def.source {
            let parsed = self.parse_entries(provider, payload).await;
            provider.publish(parsed);""", """        self.initial_using(provider, (&self.geo.urls.load_full(), &*self.fetcher)).await
    }

    pub(crate) async fn initial_using(
        &self,
        provider: &RuleProvider,
        source: GeoSource<'_>,
    ) -> Result<bool, RuleLoadError> {
        if let RuleSource::Inline { payload } = &provider.def.source {
            if provider.updated_at().is_some() {
                return Ok(false);
            }
            let parsed = self.parse_entries(provider, payload, source).await;
            if !complete(&parsed) {
                return Err(ResourceError::Other("empty or incomplete inline rule provider".into()).into());
            }
            provider.publish(parsed);"""),
    ("self.parse_entries(provider, &provider.def.fallback)", "self.parse_entries(provider, &provider.def.fallback, source)"),
    ("""            Some(parsed)
        };
        let mut gate = commit_cache""", """            if !complete(&parsed) {
                return Err(ResourceError::Other("empty or incomplete rule provider".into()).into());
            }
            Some(parsed)
        };
        let mut gate = commit_cache"""),
    ("""    #[tokio::test]
    async fn rule_provider_publishes_the_other_entries_when_a_geo_download_fails()""", r"""    #[tokio::test]
    async fn kakushi_empty_update_keeps_rules_and_cache() {
        let original = b"DOMAIN,a.example\n";
        let fixture = GeoProviderTest::new(original);
        let p = fixture.providers.get("p").unwrap();
        fixture.providers.initial(p).await.unwrap();
        for body in ["# empty\n", "DOMAIN,b.example\nINVALID\n"] {
            assert!(fixture.providers.side_load(p, body.as_bytes().to_vec()).await.is_err());
            fixture.assert_published(original, "a.example", 1);
            assert_eq!(std::fs::read(&fixture.target).unwrap(), original);
        }
    }

    #[tokio::test]
    async fn kakushi_invalid_yaml_does_not_replace_a_valid_rule_set() {
        let original = b"payload:\n  # note\n  - 'DOMAIN,a.example' # inline\n";
        for format in [Some(RuleFormat::Yaml), None] {
            let mut fixture = GeoProviderTest::new(original);
            let list = &mut Arc::get_mut(&mut fixture.providers).unwrap().list;
            let def = &mut Arc::get_mut(list.first_mut().unwrap()).unwrap().def;
            def.format = format;
            let p = fixture.providers.get("p").unwrap();
            fixture.providers.initial(p).await.unwrap();
            fixture.assert_published(original, "a.example", 1);
            for item in ["- 'missing.example", "- [bad]", "- null", "missing.example"] {
                let data = format!("payload:\n  - DOMAIN,b.example\n  {item}\n");
                assert!(fixture.providers.side_load(p, data.into_bytes()).await.is_err());
                fixture.assert_published(original, "a.example", 1);
                assert_eq!(std::fs::read(&fixture.target).unwrap(), original);
            }
        }
    }

    #[tokio::test]
    async fn kakushi_text_headers_do_not_discard_valid_rules() {
        let original = b"\xef\xbb\xbf; updated: 2026-01-01\r\nDOMAIN-SUFFIX,a.test\r\n  ; end\r\n";
        for format in [None, Some(RuleFormat::Text)] {
            let mut fixture = GeoProviderTest::new(original);
            let list = &mut Arc::get_mut(&mut fixture.providers).unwrap().list;
            let p = Arc::get_mut(list.first_mut().unwrap()).unwrap();
            p.def.format = format;
            if format.is_none() {
                // Auto detection can narrow a suffix-only list to Domain.
                p.def.behavior = None;
                p.handle = RuleSetStore::new().declare("p", None);
            }
            let p = fixture.providers.get("p").unwrap();
            fixture.providers.initial(p).await.unwrap();
            fixture.assert_published(original, "x.a.test", 1);
            for invalid in [";no entries\n", "; header\nDOMAIN,b.test\nBAD-ENTRY\n"] {
                assert!(fixture.providers.side_load(p, invalid.as_bytes().to_vec()).await.is_err());
                fixture.assert_published(original, "x.a.test", 1);
                assert_eq!(std::fs::read(&fixture.target).unwrap(), original);
            }
        }
    }

    #[tokio::test]
    async fn kakushi_domain_lists_preserve_matches_and_reject_wrong_formats() {
        for format in [Some(RuleFormat::Text), Some(RuleFormat::DomainSet), None] {
            let original = b"; updated: today\n# plain domains\n+.a.example\n*.b.example\n;note\n_svc.c.example\n";
            let mut fixture = GeoProviderTest::new(original);
            let list = &mut Arc::get_mut(&mut fixture.providers).unwrap().list;
            let p = Arc::get_mut(list.first_mut().unwrap()).unwrap();
            p.def.format = format;
            p.def.behavior = Some(RuleBehavior::Domain);
            p.handle = RuleSetStore::new().declare("p", concord_rules::Behavior::Domain);
            let p = fixture.providers.get("p").unwrap();
            fixture.providers.initial(p).await.unwrap();
            for query in ["a.example", "www.a.example", "www.b.example", "_svc.c.example"] {
                fixture.assert_published(original, query, 3);
            }
            for data in [
                &b"<!DOCTYPE HTML>\n"[..], b"{\"error\":\"unavailable\"}\n", b";onlycomment\n",
                b"new.example\nBad Gateway\n", b"new.example\n\xff.test\n",
                b"new.example\npayload:\n- bad.example\n", b"DOMAIN,new.example\n",
            ] {
                assert!(fixture.providers.side_load(p, data.to_vec()).await.is_err());
                fixture.assert_published(original, "a.example", 3);
                assert_eq!(std::fs::read(&fixture.target).unwrap(), original);
            }
            for data in [b"payload:\n- new.example\n".as_slice(), b"--- {payload: [new.example]}\n"] {
                let update = fixture.providers.side_load(p, data.to_vec()).await;
                if format.is_none() {
                    update.unwrap();
                    fixture.assert_published(data, "new.example", 1);
                } else {
                    assert!(update.is_err());
                    fixture.assert_published(original, "a.example", 3);
                    assert_eq!(std::fs::read(&fixture.target).unwrap(), original);
                }
            }
        }
    }

    #[tokio::test]
    async fn kakushi_mixed_flow_and_block_rules_keep_both_lists() {
        for format in [None, Some(RuleFormat::Yaml)] {
            for body in [
                "payload: ['DOMAIN,a.example']\nrules:\n  - DOMAIN,b.example\n",
                "rules:\n  - DOMAIN,b.example\npayload: ['DOMAIN,a.example']\n",
                "payload: ['DOMAIN,a.example', 'DOMAIN,b.example']\n",
                "payload:\n  - DOMAIN,a.example\n  - DOMAIN,b.example\n",
            ] {
                let mut fixture = GeoProviderTest::new(body.as_bytes());
                let list = &mut Arc::get_mut(&mut fixture.providers).unwrap().list;
                Arc::get_mut(list.first_mut().unwrap()).unwrap().def.format = format;
                let p = fixture.providers.get("p").unwrap();
                fixture.providers.initial(p).await.unwrap();
                assert_eq!(p.handle.count(), 2);
                for domain in ["a.example", "b.example"] {
                    fixture.assert_published(body.as_bytes(), domain, 2);
                }
            }
        }
    }

    #[tokio::test]
    async fn kakushi_bad_flow_yaml_cannot_replace_working_rules() {
        let original = b"payload:\n  - DOMAIN,a.example\n";
        for format in [None, Some(RuleFormat::Yaml)] {
            let mut fixture = GeoProviderTest::new(original);
            let list = &mut Arc::get_mut(&mut fixture.providers).unwrap().list;
            Arc::get_mut(list.first_mut().unwrap()).unwrap().def.format = format;
            let p = fixture.providers.get("p").unwrap();
            fixture.providers.initial(p).await.unwrap();
            for data in [
                "payload: ['DOMAIN,b.example', '']\n",
                "payload: ['DOMAIN,b.example', '  ']\n",
                "payload: ['DOMAIN,b.example', null]\n",
                "payload: ['DOMAIN,b.example'\nrules:\n  - DOMAIN,c.example\n",
                "payload: ['']\nrules:\n  - DOMAIN,c.example\n",
                "payload:\n  - DOMAIN,c.example\npayload:\n  - DOMAIN,b.example\n",
                "payload: ['DOMAIN,c.example']\n---\nrules: ['DOMAIN,b.example']\n",
            ] {
                assert!(fixture.providers.side_load(p, data.as_bytes().to_vec()).await.is_err());
                fixture.assert_published(original, "a.example", 1);
                assert_eq!(std::fs::read(&fixture.target).unwrap(), original);
            }
        }
    }

    #[tokio::test]
    async fn kakushi_invalid_cache_and_fallback_keep_carried_rules() {
        let previous = GeoProviderTest::new(b"DOMAIN,a.example\n");
        previous.providers.initial(previous.providers.get("p").unwrap()).await.unwrap();
        for entry in ["INVALID", "DOMAIN,b.example"] {
            let next = GeoProviderTest::new(b"# empty\n");
            next.providers.carry_from(&previous.providers);
            let p = next.providers.get("p").unwrap();
            let source = next.providers.geo.urls.load_full();
            let fallback = next.providers.parse_entries(p, &[entry.into()], (&source, &*next.providers.fetcher)).await;
            assert!(next.providers.load_cache(p, &next.target, Some(fallback)).await.is_err());
            assert!(p.handle.match_domain("a.example", &next.geo));
            assert!(!p.handle.match_domain("b.example", &next.geo));
        }
    }

    #[tokio::test]
    async fn kakushi_failed_geo_repair_keeps_rules_and_cache()"""),
    ("""        finished(side_load).await.unwrap();

        assert_eq!(std::fs::read(&fixture.target).unwrap(), body);
        fixture.assert_published(body, "b.example", 1);
        fixture
            .providers
            .side_load(fixture.providers.get("p").unwrap(), body.to_vec())
            .await
            .unwrap();
        fixture.assert_no_more_requests();""", r"""        assert!(finished(side_load).await.is_err());
        let original = b"DOMAIN,a.example\n";
        assert_eq!(std::fs::read(&fixture.target).unwrap(), original);
        fixture.assert_published(original, "a.example", 1);
        fixture.assert_no_more_requests();"""),
    ("async fn a_geo_file_that_fails_keeps_none_of_the_others_from_being_used()",
     "async fn kakushi_partial_geo_repair_does_not_publish_the_remaining_rules()"),
    ("""        finished(initial).await.unwrap();

        fixture.assert_published(body, "site.example", 2);
        fixture.assert_no_more_requests();
    }

    #[tokio::test]
    async fn a_geo_file_installed_by_another_download_is_used_after_a_failed_one()""",
     """        assert!(finished(initial).await.is_err());
        assert!(fixture.geo.site_slot("cn").is_ok());
        let p = fixture.providers.get("p").unwrap();
        assert_eq!(p.handle.count(), 0);
        assert_eq!(p.updated_at(), None);
        fixture.assert_no_more_requests();
    }

    #[tokio::test]
    async fn a_geo_file_installed_by_another_download_is_used_after_a_failed_one()"""),
    ("async fn rule_provider_gives_up_on_a_geo_file_that_stays_missing()",
     "async fn kakushi_does_not_publish_when_geo_disappears_after_repair()"),
    ("""        finished(initial).await.unwrap();

        fixture.assert_published(body, "b.example", 1);""",
     """        assert!(finished(initial).await.is_err());
        let p = fixture.providers.get("p").unwrap();
        assert_eq!(p.handle.count(), 0);
        assert_eq!(committed(p), None);"""),
])

# Inline rule providers are deliberately absent from provider.list. Parse them
# while building the candidate; otherwise a MATCH below RULE-SET could briefly
# win before start_background runs, or permanently win after an empty parse.
patch("crates/engine/src/apply.rs", [
    ("""        rule_providers.carry_from(previous);
    }""", """        rule_providers.carry_from(previous);
    }
    // Until commit, the shared updater still refers to the old profile.
    let fetcher = shared.fetcher.fetch_as_with_skip(&globals.identity, globals.skip_cert_verify);
    for provider in &rule_providers.list {
        if !provider.is_listed() {
            rule_providers.initial_using(provider, (&globals.geo_urls, &fetcher)).await?;
        }
    }"""),
    ("""    let program = compile_program(shared, &globals, &mut profile, &env).await?;""",
     """    let program = compile_program(shared, &globals, &mut profile, &env).await?;
    // A missing ASN database makes IP-ASN and SRC-IP-ASN silently fall
    // through. Finish the normal fetch/install before publishing any routes.
    for &file in program.deferred_geo() {
        fetch_geo(shared, &globals, GeoProblem::Missing(file)).await?;
    }"""),
    ("    let deferred_geo = program.deferred_geo().to_vec();", "    let deferred_geo = Vec::new();"),
])

patch("crates/engine/src/engine/tests.rs", [
    ("""#[tokio::test]
async fn a_panicked_holder_of_the_answer_token_still_lets_first_loads_wait()""", r"""#[tokio::test]
async fn kakushi_inline_rules_are_valid_before_setup_returns() {
    let dir = tempfile::tempdir().unwrap();
    let engine = Engine::new(EngineConfig {
        sink: Arc::new(NoEvents),
        android: true,
        platform: Arc::new(NativePlatform::new()),
    });
    engine.init_async(dir.path().to_str().unwrap(), 37).await.unwrap();
    let held = engine.hold_first_loads();
    for (payload, valid) in [("[]", false), ("[bad/path]", false),
                             ("[a.example, bad/path]", false), ("[a.example]", true)] {
        let config = format!(
            "rule-providers:\n  p: {{type: inline, behavior: domain, payload: {payload}}}\n\
             rules: ['RULE-SET,p,REJECT', 'MATCH,DIRECT']\n"
        );
        std::fs::write(dir.path().join("config.yaml"), config).unwrap();
        let result = engine.setup(SetupRequest {
            source: crate::ProfileSource::Working,
            selected: BTreeMap::new(),
            options: CoreOptions::default(),
        }).await;
        assert_eq!(result.is_ok(), valid);
        if valid {
            let providers = engine.shared.rule_providers.load_full().unwrap();
            assert_eq!(providers.get("p").unwrap().handle.count(), 1);
        }
    }
    drop(held);
    engine.shutdown().await;
}

#[tokio::test]
async fn kakushi_inline_geosite_uses_the_candidate_download() {
    let dir = tempfile::tempdir().unwrap();
    let engine = Engine::new(EngineConfig {
        sink: Arc::new(NoEvents),
        android: true,
        platform: Arc::new(NativePlatform::new()),
    });
    engine.init_async(dir.path().to_str().unwrap(), 37).await.unwrap();
    let server = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = server.local_addr().unwrap().port();
    engine.shared.geo.urls.store(Arc::new(crate::resources::GeoUrls {
        geosite: format!("http://127.0.0.1:{port}/previous"),
        ..Default::default()
    }));
    let config = format!(
        "geox-url:\n  geosite: http://127.0.0.1:{port}/candidate\n\
         rule-providers:\n  p: {{type: inline, behavior: classical, payload: ['GEOSITE,cn']}}\n\
         rules: ['RULE-SET,p,REJECT', 'MATCH,DIRECT']\n"
    );
    std::fs::write(dir.path().join("config.yaml"), config).unwrap();
    let task = tokio::spawn(async move {
        let (mut client, _) = server.accept().await.unwrap();
        let mut header = Vec::new();
        while !header.ends_with(b"\r\n\r\n") && header.len() < 8192 {
            header.push(client.read_u8().await.unwrap());
        }
        assert!(header.starts_with(b"GET /candidate "));
        let data = minimal_geosite_bytes();
        let reply = format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", data.len());
        client.write_all(reply.as_bytes()).await.unwrap();
        client.write_all(&data).await.unwrap();
    });
    tokio::time::timeout(Duration::from_secs(10), async {
        engine.setup(setup_request()).await.unwrap();
        task.await.unwrap();
    }).await.unwrap();
    let providers = engine.shared.rule_providers.load_full().unwrap();
    assert!(providers.get("p").unwrap().handle.match_domain("baidu.com", &engine.shared.geo.store));
    engine.shutdown().await;
}

#[tokio::test]
async fn kakushi_asn_is_required_before_publication() {
    for kind in ["IP-ASN", "SRC-IP-ASN"] {
        let dir = tempfile::tempdir().unwrap();
        let engine = Engine::new(EngineConfig {
            sink: Arc::new(NoEvents),
            android: true,
            platform: Arc::new(NativePlatform::new()),
        });
        engine.init_async(dir.path().to_str().unwrap(), 37).await.unwrap();
        let config = format!(
            "geox-url:\n  asn: http://127.0.0.1:{}/missing\nrules: ['{kind},13335,REJECT', 'MATCH,DIRECT']\n",
            port_to_bind_later()
        );
        std::fs::write(dir.path().join("config.yaml"), config).unwrap();
        assert!(matches!(
            engine.setup(setup_request()).await,
            Err(Failure::ConfigRejected { .. })
        ));
        let mut data = minimal_mmdb_bytes();
        let label = b"GeoLite2-Country";
        let start = data.windows(label.len()).position(|s| s == label).unwrap();
        let asn = b"GeoLite2-ASN";
        data[start - 1] = (2 << 5) | asn.len() as u8;
        data.splice(start..start + label.len(), asn.iter().copied());
        std::fs::write(dir.path().join("ASN.mmdb"), data).unwrap();
        engine.setup(setup_request()).await.unwrap();
        assert!(engine.shared.geo.store.has_asn());
        engine.shutdown().await;
    }
}

#[tokio::test]
async fn a_panicked_holder_of_the_answer_token_still_lets_first_loads_wait()"""),
])

# The UI ranks sites, not hostnames. Keep the private section of Concord's
# public suffix list, never send raw hosts over the usage channel.
patch("crates/engine/src/usage.rs", [
    ("        host: key.host.clone(),", "        host: String::new(),"),
    ("""    if host.parse::<IpAddr>().is_ok() {
        return host.to_string();
    }
    concord_group::registrable_domain(host).unwrap_or_else(|| host.to_string())""", """    let host = host.strip_suffix('.').unwrap_or(host);
    if host.parse::<IpAddr>().is_ok() {
        return String::new();
    }
    concord_group::registrable_domain(host).unwrap_or_default()"""),
    ("    const ROOM: usize = 1 << 20;", """    const ROOM: usize = 1 << 20;

    #[test]
    fn kakushi_only_registrable_domains_leave_the_ledger() {
        assert_eq!(domain_of("private.alice.github.io."), "alice.github.io");
        assert_eq!(domain_of("shop.example.co.uk"), "example.co.uk");
        assert_eq!(domain_of("192.0.2.1"), "");
        assert_eq!(domain_of("192.0.2.1."), "");
        assert_eq!(domain_of("localhost"), "");
        assert_eq!(domain_of("github.io"), "");
    }"""),
])

# The Android policy deliberately differs from the upstream first-member
# fallback. Exercise the changed contract in the generated test target.
patch("crates/group/src/tests/groups.rs", [
    (r"""async fn an_emptied_group_falls_back_to_compatible() {
    let rig = Rig::new(&with_provider(
        "  - {name: none, type: select, use: [p], filter: zzz}\n",
    ));
    assert_eq!(rig.leaf("none"), "COMPATIBLE");
}""", r"""async fn kakushi_empty_filtered_group_only_allows_explicit_fallback() {
    let rig = Rig::new(&with_provider(
        "  - {name: none, type: select, use: [p], filter: zzz}
  - {name: safe, type: select, use: [p], filter: zzz, empty-fallback: REJECT}
  - {name: explicit, type: select, use: [p], filter: zzz, empty-fallback: DIRECT}
  - {name: outer, type: select, proxies: [safe], disable-udp: true}
",
    ));
    assert_eq!(rig.leaf("none"), "<rejected>");
    assert_eq!(rig.leaf("outer"), "<rejected>");
    assert_eq!(rig.leaf("explicit"), "DIRECT");
    rig.store.set("explicit", "gone");
    assert_eq!(rig.leaf("explicit"), "<rejected>");
}

#[tokio::test]
async fn kakushi_provider_refresh_never_exposes_direct_after_a_lost_pick() {
    let rig = Rig::new("proxy-providers:
  p: {type: file, path: nodes.yaml}
proxy-groups:
  - {name: saved, type: select, proxies: [DIRECT], use: [p]}
  - {name: filtered, type: select, use: [p], filter: ^JP, empty-fallback: REJECT}
  - {name: nested, type: select, proxies: [saved], disable-udp: true}
");
    let provider = rig.out.provider("p").unwrap();
    let original = b"proxies: [{name: JP-a, type: direct}]\n";
    provider.side_load(original).await.unwrap();
    rig.out.select("saved", "JP-a").await.unwrap();
    assert_eq!(rig.leaf("nested"), "JP-a");
    assert_eq!(rig.leaf("filtered"), "JP-a");
    provider.side_load(b"proxies: [{name: US-b, type: direct}]\n").await.unwrap();
    assert_eq!(rig.leaf("nested"), "<rejected>");
    assert_eq!(rig.leaf("filtered"), "<rejected>");
    provider.side_load(original).await.unwrap();
    assert_eq!(rig.leaf("nested"), "JP-a");
    rig.out.select("saved", "").await.unwrap();
    assert_eq!(rig.leaf("nested"), "DIRECT");
}"""),
    ("async fn a_quarantined_provider_node_is_rejected_when_selected()",
     "async fn kakushi_a_quarantined_provider_node_is_rejected_when_selected()"),
    ("""async fn a_stored_pick_of_a_removed_member_falls_back_to_the_first() {
    let rig = Rig::new(&config("  - {name: g, type: select, proxies: [a, b]}\\n"));
    rig.store.set("g", "gone");
    assert_eq!(rig.leaf("g"), "a");""", r"""async fn kakushi_disappearing_selection_never_uses_the_first_member() {
    let rig = Rig::new(&config("  - {name: g, type: select, proxies: [DIRECT, b]}\n"));
    assert_eq!(rig.leaf("g"), "DIRECT");
    rig.store.set("g", "gone");
    assert_eq!(rig.leaf("g"), "<rejected>");
    rig.out.select("g", "b").await.unwrap();
    assert_eq!(rig.leaf("g"), "b");
    let rig = Rig::new(&config(
        "  - {name: g, type: select, proxies: [DIRECT, b], default-selected: gone}\n",
    ));
    assert_eq!(rig.leaf("g"), "<rejected>");"""),
])
