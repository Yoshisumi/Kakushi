//! The same Android loader as config.apply, without an engine, home, or I/O.
//! Return only fixed statuses. ConfigError and warning text contain user data.

use std::collections::HashSet;
use std::sync::Arc;

use concord_config::dns::PolicyKey;
use concord_config::provider::{RuleBehavior, RuleSource};
use concord_config::proxy::ProxyKind;
use concord_rules::{CompileEnv, RuleSet, RuleSetStore, geo::GeoStore};

use crate::{apply, ops::LoadContext, resources::behavior_of, views::warning_views};

fn providers_valid(profile: &concord_config::Profile) -> bool {
    let names: HashSet<_> = profile
        .rule_providers
        .iter()
        .map(|p| p.name.as_str())
        .collect();
    let dns = &profile.dns;
    for policy in dns
        .nameserver_policy
        .iter()
        .chain(&dns.proxy_server_nameserver_policy)
    {
        if let PolicyKey::RuleSet(name) = &policy.key
            && !names.contains(name.as_str())
        {
            return false;
        }
    }
    for provider in &profile.rule_providers {
        let RuleSource::Inline { payload } = &provider.source else {
            continue;
        };
        if payload.is_empty() {
            return false;
        }
        match provider.behavior {
            Some(kind @ (RuleBehavior::Domain | RuleBehavior::IpCidr)) => {
                // Neither of these parsers touches GeoStore. Never compile
                // a classical entry here: it can require files or a download.
                let env =
                    CompileEnv::new(Arc::new(GeoStore::new("")), Arc::new(RuleSetStore::new()));
                let parsed = RuleSet::from_entries(behavior_of(kind), payload, &env);
                if !parsed.warnings.is_empty() || parsed.set.count() == 0 {
                    return false;
                }
            }
            Some(RuleBehavior::Classical) => {
                if payload
                    .iter()
                    .any(|e| concord_config::rule::parse_entry(e).is_err())
                {
                    return false;
                }
            }
            // Untyped lists can mix bare domains, prefixes and expressions.
            // Let the engine infer the behavior and verify the complete set.
            None => {}
        }
    }
    true
}

pub fn check(bytes: &[u8], additions: usize) -> i32 {
    let Ok(raw) = concord_config::parse_raw(bytes) else {
        return -1;
    };
    if additions > 256 || additions > raw.rules.len() {
        return -1;
    }
    // Local additions are prepended. Attribute syntax errors without parsing
    // user-controlled error strings or guessing line numbers in emitted YAML.
    for (i, line) in raw.rules.iter().take(additions).enumerate() {
        if concord_config::parse_rule(line).is_err() {
            return (i + 1) as i32;
        }
    }
    let context = LoadContext {
        android: true,
        home: None,
    };
    let Ok(profile) = apply::load(raw, &context) else {
        return -1;
    };
    if !providers_valid(&profile) {
        return -1;
    }
    for proxy in &profile.proxies {
        if let ProxyKind::Ss(opts) = &proxy.kind
            && !concord_proxy::supports_ss_method(&opts.cipher)
        {
            return -2;
        }
    }
    // Keep in sync with CoreBackend.kt. A provider may produce further
    // warnings later; the service checks the actual apply independently.
    if warning_views(&profile).iter().any(|w| {
        matches!(
            w.code(),
            "proxy_quarantined"
                | "provider_emptied"
                | "group_members_dropped"
                | "group_refused"
                | "group_default_ignored"
                | "rule_unknown_script"
                | "rule_never_matches"
                | "not_applied"
                | "listener_skipped"
                | "out_of_range"
        )
    }) {
        return -2;
    }
    0
}

#[cfg(test)]
mod tests {
    use super::check;

    #[test]
    fn kakushi_preflight_uses_android_rules_and_returns_positions_only() {
        assert_eq!(check(b"rules: ['MATCH,DIRECT']", 0), 0);
        assert_eq!(check(b"rules: ['DOMAIN,only']", 0), -1);
        assert_eq!(check(b"rules: ['MATCH,missing']", 0), -1);
        assert_eq!(check(b"rules: ['DOMAIN-SUFFIX,+.a.test,REJECT']", 0), -2);
        for line in [
            "NETWORK,icmp,DIRECT",
            "DST-PORT,70000,DIRECT",
            "DOMAIN-REGEX,(abc,DIRECT",
            "IP-CIDR,192.0.2.0/33,DIRECT",
        ] {
            let input = format!("rules: ['DOMAIN,a.test,DIRECT', '{line}']");
            assert_eq!(check(input.as_bytes(), 2), 2);
        }
    }

    #[test]
    fn kakushi_preflight_never_loads_files_or_starts_providers() {
        let input = b"proxy-providers:
  offline: {type: file, path: unavailable.yaml}
  remote: {type: http, url: 'https://provider.invalid/nodes', interval: 600}
proxy-groups: [{name: Pick, type: select, use: [offline, remote], empty-fallback: REJECT}]
rules: ['MATCH,Pick']";
        assert_eq!(check(input, 0), 0);
    }

    #[test]
    fn kakushi_preflight_checks_declared_dns_providers_and_inline_entries() {
        for key in ["nameserver-policy", "proxy-server-nameserver-policy"] {
            let yaml = format!(
                "rule-providers:\n  a: {{type: inline, behavior: domain, payload: [ok.example]}}\n\
                 dns:\n  enable: true\n  nameserver: [1.1.1.1]\n  proxy-server-nameserver: [1.1.1.1]\n  \
                 {key}: {{'rule-set:a': 1.1.1.1}}\nrules: ['MATCH,DIRECT']"
            );
            assert_eq!(check(yaml.as_bytes(), 0), 0);
            for invalid in [
                yaml.replace("rule-set:a", "rule-set:a,b"),
                yaml.replace("ok.example", "ok.example, bad/path"),
            ] {
                assert_ne!(check(invalid.as_bytes(), 0), 0);
            }
        }
        let geo = b"rule-providers:
  p: {type: inline, behavior: classical, payload: ['GEOSITE,cn', 'IP-ASN,13335']}
rules: ['RULE-SET,p,REJECT', 'MATCH,DIRECT']";
        assert_eq!(check(geo, 0), 0);
    }
}
