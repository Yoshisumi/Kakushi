package main

import (
	"crypto/rand"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"gopkg.in/yaml.v3"
)

func TestRejectedOverrides(t *testing.T) {
	for _, text := range []string{
		"mixed-port: 7890", "log-level: debug", "allow-lan: true", "bind-address: '*'",
		"external-controller: ':9090'", "tun: {file-descriptor: 5}", "iptables: {enable: true}",
		"dns: {listen: ':53'}", "listeners: []", "tunnels: []", "authentication: []",
		"hosts: {x: {nested: true}}", "sniffer: {sniff: {HTTP: {listen: 8080}}}",
		"ipv6: true\n---\nipv6: false", "<<: {mixed-port: 7890}", "dns: &d {ipv6: true}",
		"ipv6: true\nipv6: true", "mode: invalid", "dns: {nameserver: null}",
		"dns: {cache-max-size: -1}", "dns: {ipv6: 'true'}", "dns: [", "",
	} {
		if _, err := sanitized([]byte("mode: rule"), map[string]any{"yaml": text}, nil); err == nil {
			t.Errorf("accepted %q", text)
		}
	}
	for _, args := range []map[string]any{
		{"port": -1}, {"port": 80}, {"mixed-port": 65536}, {"socks-port": 1234.5},
		{"port": 8080, "mixed-port": 8080}, {"allow-lan": true}, {"yaml": 100},
		{"dns": map[string]any{"listen": ":1053"}}, {"tun": map[string]any{"enable": true}},
	} {
		if _, err := sanitized([]byte("mode: rule"), args, nil); err == nil {
			t.Error("unsafe structured override accepted")
		}
	}
}

func TestOverrideLayers(t *testing.T) {
	cmd := concordInput(t, `
mixed-port: 10000
allow-lan: true
log-level: debug
hosts: {old.test: 192.0.2.1}
dns: {listen: ":1053", use-hosts: true}
sniffer: {sniff: {tls: {ports: [8443], override-destination: true}}}
`)
	cmd.Args = map[string]any{
		"yaml": `
ipv6: true
hosts: {new.test: [192.0.2.2, 192.0.2.3]}
dns:
  cache-algorithm: arc
  nameserver-policy:
    z.test: 192.0.2.1
    a.test: 192.0.2.2
sniffer: {enable: true, sniff: {TLS: {ports: [443, 8443]}}}
`,
		"port": float64(8181), "socks-port": 1080, "ipv6": false, "mode": "direct",
		"unified-delay": true, "tcp-concurrent": true, "log-level": "warning",
		"dns":               map[string]any{"ipv6": true, "nameserver": []any{"192.0.2.2"}},
		"clash-for-android": map[string]any{"append-system-dns": true},
	}
	root := workDocument(t, cmd)
	if portValue(root, "mixed-port") != 0 || portValue(root, "port") != 8181 || portValue(root, "socks-port") != 1080 || flag(root, "allow-lan") || fieldValue(root, "bind-address") != "127.0.0.1" {
		t.Fatal("unsafe ingress")
	}
	if fieldValue(root, "mode") != "direct" || flag(root, "ipv6") || !flag(root, "unified-delay") || !flag(root, "tcp-concurrent") || fieldValue(root, "log-level") != "warning" {
		t.Fatal("general overrides not applied")
	}
	d := overrideChild(root, "dns")
	if len(overrideChild(root, "hosts").Content) != 4 || !flag(d, "use-hosts") || !flag(d, "ipv6") || fieldValue(d, "cache-algorithm") != "arc" ||
		overrideChild(d, "nameserver").Content[1].Value != "system://" || overrideChild(d, "nameserver-policy").Content[0].Value != "z.test" {
		t.Fatal("DNS merge failed")
	}
	sniff := overrideChild(overrideChild(root, "sniffer"), "sniff")
	tls := overrideChild(sniff, "TLS")
	if len(sniff.Content) != 2 || !flag(tls, "override-destination") || overrideChild(tls, "ports").Content[0].Value != "443" {
		t.Fatal("protocol options lost")
	}
}

func TestSourcePreservesLegacySniffPortsAndLargeDnsCaches(t *testing.T) {
	cmd := concordInput(t, `
sniffer: {enable: true, sniffing: [TLS], port-whitelist: [9443, '11000-12000']}
dns: {cache-max-size: 100000, enhanced-mode: fake-ip, fake-ip-range: "", fake-ip-range6: 'fd00::/64', ipv6: true}
`)
	root := workDocument(t, cmd)
	ports := overrideChild(overrideChild(root, "sniffer"), "port-whitelist")
	if ports == nil || len(ports.Content) != 2 || ports.Content[0].Value != "9443" || ports.Content[1].Value != "11000-12000" {
		t.Fatal("legacy sniffer ports lost")
	}
	routes, err := concordFakeIPRoutes(root)
	if err != nil || len(routes) != 1 || routes[0] != "fd00::/64" || portValue(overrideChild(root, "dns"), "cache-max-size") != 100000 {
		t.Fatal("unexpected resolver options")
	}
	for _, dns := range []string{
		`{cache-max-size: 2147483648}`, `{cache-max-size: -1}`,
		`{enhanced-mode: fake-ip, fake-ip-range: ''}`,
		`{enhanced-mode: fake-ip, fake-ip-range: '', fake-ip-range6: 'fd00::/64', ipv6: false}`,
	} {
		if _, err = sanitized([]byte("dns: "+dns), nil, nil); err == nil {
			t.Fatal("accepted invalid source DNS")
		}
	}
}

func TestMobileDNS(t *testing.T) {
	const off = "dns: {enable: false, nameserver: [192.0.2.1], direct-nameserver: [192.0.2.2], respect-rules: true}"
	for _, tc := range []struct{ source, patch, mode, upstream string }{
		{"mode: Rule", "", "fake-ip", "system://"},
		{"dns: {}", "", "fake-ip", "system://"},
		{"dns: null", "", "fake-ip", "system://"},
		{"base: &d {}\ndns: *d", "", "fake-ip", "system://"},
		{"base: &d {enable: false}\ndns: {<<: *d, nameserver: [192.0.2.1]}", "", "fake-ip", "system://"},
		{"dns: {ipv6: true}", "", "redir-host", "system://"},
		{"base: &d {dns: {nameserver: [192.0.2.1]}}\n<<: *d", "", "redir-host", "192.0.2.1"},
		{off, "", "fake-ip", "system://"},
		{off, "dns: {enable: true}", "redir-host", "192.0.2.1"},
		{off, "dns: {nameserver: [https://new.example.test/dns-query]}", "fake-ip", "https://new.example.test/dns-query"},
		{off, "dns: {enable: false}", "fake-ip", "223.5.5.5"},
	} {
		args := map[string]any{}
		if tc.patch != "" {
			args["yaml"] = tc.patch
		}
		root, err := sanitized([]byte(tc.source), args, nil)
		if err != nil {
			t.Fatal("mobile DNS rejected")
		}
		d := overrideChild(root, "dns")
		ns := overrideChild(d, "nameserver").Content
		if !flag(d, "enable") || fieldValue(d, "enhanced-mode") != tc.mode || ns[0].Value != tc.upstream || overrideChild(d, "default-nameserver").Content[0].Value != "system://" {
			t.Fatal("mobile resolver policy changed")
		}
		if tc.mode == "fake-ip" && (flag(d, "respect-rules") || overrideChild(d, "direct-nameserver") != nil) {
			t.Fatal("disabled DNS revived")
		}
		if tc.upstream == "223.5.5.5" && (len(ns) != 5 || ns[4].Value != "system://") {
			t.Fatal("built-in strategy changed")
		}
	}
	for _, k := range []string{"nameserver", "default-nameserver"} {
		for _, v := range []string{"[]", "null"} {
			src := []byte("dns: {" + k + ": " + v + "}")
			if _, err := sanitized(src, nil, nil); err == nil {
				t.Fatal("empty server list accepted")
			}
			if _, err := sanitized(src, map[string]any{"dns": map[string]any{k: []string{"system://"}}}, nil); err != nil {
				t.Fatal("replacement server list rejected")
			}
		}
	}
}

func TestFallbackFilterOnlyForActiveFallback(t *testing.T) {
	for _, tc := range []struct{ dns, geo, code string }{
		{"{}", "", ""},
		{"{fallback-filter: {geoip: true}}", "", ""},
		{"{fallback: [], fallback-filter: {geoip: true}}", "", ""},
		{"{fallback: [192.0.2.1]}", "true", "CN"},
		{"{fallback: [192.0.2.1], fallback-filter: {geoip: false, ipcidr: [240.0.0.0/4]}}", "false", ""},
		{"{fallback: [192.0.2.1], fallback-filter: {geoip-code: JP, domain: ['+.example.test']}}", "true", "JP"},
	} {
		root := workDocument(t, concordInput(t, "dns: "+tc.dns))
		filter := overrideChild(overrideChild(root, "dns"), "fallback-filter")
		if (filter == nil) != (tc.geo == "") || fieldValue(filter, "geoip") != tc.geo || fieldValue(filter, "geoip-code") != tc.code {
			t.Fatal("fallback GEO policy changed")
		}
		if tc.geo == "false" && overrideChild(filter, "ipcidr") == nil || tc.code == "JP" && overrideChild(filter, "domain") == nil {
			t.Fatal("fallback filter lost")
		}
	}
}

func TestLocalAuthIsInheritedOnlyForExplicitListeners(t *testing.T) {
	name := rand.Text()
	record := name + ":" + rand.Text() + ":" + rand.Text()
	profile := profileSample + "\nauthentication: ['" + record + "']\nskip-auth-prefixes: [192.0.2.0/24]\n"
	cmd := concordInput(t, profile)
	check := func(enabled bool) {
		t.Helper()
		summary := run(cmd)
		out, _ := json.Marshal(summary)
		if summary["error"] != nil || strings.Contains(string(out), name) {
			t.Fatal("preparation failed or revealed a local username")
		}
		file, err := os.ReadFile(filepath.Join(cmd.Runtime, "config.yaml"))
		var config map[string]any
		if err != nil || yaml.Unmarshal(file, &config) != nil {
			t.Fatal("failed to read working profile")
		}
		if !enabled {
			if strings.Contains(string(file), name) || summary["authPolicy"] != nil {
				t.Fatal("disabled listeners should not receive credentials")
			}
			return
		}
		credentials, _ := config["authentication"].([]any)
		prefixes, _ := config["skip-auth-prefixes"].([]any)
		if len(credentials) != 1 || credentials[0] != record || len(prefixes) != 1 ||
			prefixes[0] != "192.0.2.0/24" || summary["authPolicy"] == nil {
			t.Fatal("Concord discarded the local policy")
		}
	}
	check(false)
	for _, key := range []string{"port", "socks-port", "mixed-port"} {
		cmd.Args = map[string]any{key: 18790}
		check(true)
	}
	cmd.Action = "preview"
	preview := run(cmd)
	out, _ := json.Marshal(preview)
	if preview["authPolicy"] != nil || strings.Contains(string(out), name) {
		t.Fatal("profile preview revealed local policy details")
	}
}

func TestSourceACLWithoutAccounts(t *testing.T) {
	seen := map[string]bool{}
	for _, policy := range []string{"", "lan-allowed-ips: []", "lan-allowed-ips: [127.0.0.1/8]", "lan-disallowed-ips: [127.0.0.2/32]"} {
		cmd := concordInput(t, profileSample+"\n"+policy)
		cmd.Args = map[string]any{"mixed-port": 17890}
		summary := run(cmd)
		digest, _ := summary["authPolicy"].(string)
		if len(digest) != 64 || seen[digest] {
			t.Fatal("distinct source restrictions lost")
		}
		seen[digest] = true
		file, err := os.ReadFile(filepath.Join(cmd.Runtime, "config.yaml"))
		if err != nil {
			t.Fatal(err)
		}
		root, err := profileDocument(file)
		if err != nil || authDigest(root) != digest || overrideChild(root, "authentication") != nil {
			t.Fatal("inconsistent account-free policy")
		}
		if policy == "lan-allowed-ips: []" && len(overrideChild(root, "lan-allowed-ips").Content) != 0 {
			t.Fatal("empty allow-list changed")
		}
	}
}

func TestBadLocalAuthenticationNeverBecomesAnOpenPort(t *testing.T) {
	name := rand.Text()
	for _, invalid := range []string{
		name, name + ":", ":" + rand.Text(), name + ":\\n" + rand.Text(),
		name + ":" + rand.Text() + `","` + name + ":" + rand.Text(),
	} {
		profile := profileSample + "\nauthentication: [\"" + invalid + "\"]\n"
		cmd := concordInput(t, profile)
		cmd.Args = map[string]any{"mixed-port": 18790}
		if run(cmd)["error"] == nil {
			t.Fatal("invalid authentication accepted by Concord")
		}
	}
}

func TestLocalAuthRejectsMissingYamlEntries(t *testing.T) {
	record := "'" + rand.Text() + ":" + rand.Text() + "'"
	for i, fields := range []string{
		"authentication: [null]", "authentication: ~", "authentication: [" + record + ", ~]",
		"base: &base {authentication: [null]}\n<<: *base", "authentication: [false]",
		"lan-disallowed-ips: [null]", "skip-auth-prefixes: [null]",
		"lan-allowed-ips: ['']", "lan-disallowed-ips: [127.0.0.2/32, '']",
		"empty: &empty ''\nskip-auth-prefixes: [*empty]",
	} {
		data := profileSample + "\n" + fields + "\n"
		cmd := concordInput(t, data)
		cmd.Args = map[string]any{"mixed-port": 18790}
		if _, err := sanitized([]byte(data), cmd.Args, nil); err != errLocalAuth || run(cmd)["error"] != "local_auth" {
			t.Errorf("case %d: missing or invalid policy was not refused", i)
		}
		if _, err := sanitized([]byte(data), nil, nil); err != nil {
			t.Errorf("case %d: disabled listener must not require account data", i)
		}
		if _, err := sanitized([]byte(data), map[string]any{"port": 0, "mixed-port": float64(0)}, nil); err != nil {
			t.Errorf("case %d: explicit zero must leave ports off", i)
		}
	}
	for _, fields := range []string{
		"authentication: []", "lan-allowed-ips: []", "lan-allowed-ips: null",
		"base: &base {authentication: [" + record + "]}\n<<: *base",
		"items: &items [" + record + "]\nauthentication: *items",
		"cidr: &ip '127.0.0.1/32'\nlan-allowed-ips: [*ip]",
	} {
		if _, err := sanitized([]byte(profileSample+"\n"+fields), map[string]any{"port": 18790}, nil); err != nil {
			t.Fatal("a valid policy or explicit empty list was lost")
		}
	}
}
