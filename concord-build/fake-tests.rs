#[tokio::test]
async fn kakushi_fake_ip_disable_mapping_only_skips_real_answers_in_fake_mode() {
    use super::{ask_a, first_a};

    let server = serve_udp(answer_with(Ipv4Addr::new(93, 184, 216, 34)), Duration::ZERO).await;
    let upstream = server.udp_url();
    let real = ip("93.184.216.34");
    for (mode, flag, mapped) in [
        ("fake-ip", None, true),
        ("fake-ip", Some(false), true),
        ("fake-ip", Some(true), false),
        ("redir-host", Some(true), true),
        ("normal", Some(true), false),
    ] {
        let mut yaml = format!(
            "dns:\n  enable: true\n  enhanced-mode: {mode}\n  nameserver: ['{upstream}']\n  fake-ip-filter: [real.test]\n"
        );
        if let Some(value) = flag {
            yaml.push_str(&format!("  fake-ip-disable-mapping: {value}\n"));
        }
        let profile = concord_config::load_str(&yaml, &Default::default()).unwrap();
        assert_eq!(profile.dns.fake_ip_disable_mapping, flag.unwrap_or(false));
        let (resolver, _) = build(&profile.dns);
        assert_eq!(first_a(&ask_a(&resolver, "real.test").await), Some(real));
        assert_eq!(
            resolver.find_host_by_ip(real).as_deref(),
            mapped.then_some("real.test"),
            "{mode} {flag:?}"
        );
        if mode == "fake-ip" {
            let fake = first_a(&ask_a(&resolver, "fake.test").await).unwrap();
            assert!(resolver.mapping_enabled());
            assert!(resolver.is_exist_fake_ip(fake));
            assert_eq!(resolver.fake_ip_reverse(fake).as_deref(), Some("fake.test"));
            assert_eq!(resolver.find_host_by_ip(fake).as_deref(), Some("fake.test"));
        }
    }
}
