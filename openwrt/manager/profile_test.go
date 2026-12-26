package main

import (
	"encoding/json"
	"reflect"
	"strings"
	"testing"
)

func rendered(t *testing.T, input string) map[string]any {
	t.Helper()
	b, err := renderProfile([]byte(input), "test-runtime")
	if err != nil {
		t.Fatal(err)
	}
	var out map[string]any
	if err := json.Unmarshal(b, &out); err != nil {
		t.Fatal(err)
	}
	return out
}

func TestProfileOnlyManagedListeners(t *testing.T) {
	got := rendered(t, `
rules: ["MATCH,DIRECT"]
mode: rule
allow-lan: false
bind-address: "::"
tproxy-port: 1234
mixed-port: 7890
port: 7891
socks-port: 7892
redir-port: 7893
external-controller: ":9090"
external-controller-cors: {allow-origins: ["*"]}
external-doh-server: /dns-query
secret: from-input
listeners: [{type: http, port: 9092}]
tunnels: [tcp, udp]
tuic-server: {enable: true}
ss-config: example
vmess-config: example
tun: {enable: true, auto-route: true, dns-hijack: ["any:53"]}
iptables: {enable: true}
mesh: {tailscale: {enable: true}}
mitm: {enable: true}
ntp: {enable: true, write-to-system: true}
profile: {store-selected: false, store-fake-ip: true}
dns:
  enable: true
  LISTEN: "0.0.0.0:53"
  listen-routing-mark: 123
  enhanced-mode: fake-ip
  fake-ip-range: 198.18.0.1/16
  nameserver: [system://]
  nameserver-policy: {"+.Example.test": "1.1.1.1"}
`)
	delete(got, "sniffer")
	want := map[string]any{
		"allow-lan": true, "bind-address": "0.0.0.0", "tproxy-port": float64(27893),
		"external-controller": controller, "secret": "test-runtime", "log-level": "warning",
		"profile": map[string]any{"store-selected": true},
		"mode":    "rule", "rules": []any{"MATCH,DIRECT"},
		"dns": map[string]any{
			"enable": true, "enhanced-mode": "redir-host",
			"nameserver":        []any{"system://"},
			"nameserver-policy": map[string]any{"+.Example.test": "1.1.1.1"},
		},
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatal("unexpected runtime services or resolver policy")
	}
}

func TestProfileDNSPolicyOrder(t *testing.T) {
	b, err := renderProfile([]byte(directProfile+`
policy: &policy
  vip.example.test: 1.1.1.1
  "+.example.test": 9.9.9.9
dns:
  nameserver-policy: *policy
  proxy-server-nameserver: [1.1.1.1]
  proxy-server-nameserver-policy:
    <<: *policy
    login.example.test: 8.8.8.8
`), "test")
	if err != nil {
		t.Fatal(err)
	}
	for _, fragment := range []string{
		`"nameserver-policy":{"vip.example.test":"1.1.1.1","+.example.test":"9.9.9.9"}`,
		`"proxy-server-nameserver-policy":{"login.example.test":"8.8.8.8","vip.example.test":"1.1.1.1","+.example.test":"9.9.9.9"}`,
	} {
		if !strings.Contains(string(b), fragment) {
			t.Fatal("DNS policy matching order changed")
		}
	}
}

func TestProfileProviderPaths(t *testing.T) {
	got := rendered(t, `
remote: &remote
  TYPE: HTTP
  Path: ../../config.yaml
  PATH-IN-BUNDLE: /etc/forbidden
  interval: 3600
proxy-providers:
  Remote:
    <<: *remote
    URL: https://example.test/proxies
    header: {X-Example: [Test]}
  Local:
    type: inline
    path: /tmp/something
    payload: [{name: Demo, type: direct}]
rule-providers:
  Sites:
    <<: *remote
    url: http://example.test/list
    behavior: domain
    format: mrs
  Private:
    type: inline
    PATH: selected.bin
    behavior: domain
    payload: [local.test]
proxy-groups: [{type: select, name: Group, use: [Remote, Local]}]
rules: ["RULE-SET,Sites,Group", "RULE-SET,Private,DIRECT", "MATCH,DIRECT"]
`)
	for _, key := range []string{"proxy-providers", "rule-providers"} {
		entries := got[key].(map[string]any)
		if len(entries) != 2 {
			t.Fatal("provider missing")
		}
		for _, entry := range entries {
			p := entry.(map[string]any)
			for field := range p {
				if strings.Contains(strings.ToLower(field), "path") {
					t.Fatal("imported provider controls a path")
				}
			}
			switch p["type"] {
			case "http":
				if p["url"] == nil || p["interval"] != float64(3600) {
					t.Fatal("lost provider options")
				}
			case "inline":
				if len(p["payload"].([]any)) != 1 {
					t.Fatal("lost inline entries")
				}
			default:
				t.Fatal("unknown provider type")
			}
		}
	}
	p := got["proxy-providers"].(map[string]any)["Remote"].(map[string]any)
	if p["header"].(map[string]any)["X-Example"] == nil {
		t.Fatal("header spelling changed")
	}
}

func TestProfileRejectsUnsafeProviders(t *testing.T) {
	for _, key := range []string{"proxy-providers", "rule-providers"} {
		for _, entry := range []string{
			`{type: file, path: /etc/forbidden}`,
			`{Type: FILE, PATH: ../outside}`,
			`{type: file, path: config.yaml}`,
			`{TYPE: file, type: http, url: https://example.test/data}`,
			`{type: http, url: file:///etc/forbidden}`,
			`{type: http, url: https:///missing-host}`,
			`{type: http, url: https://user@example.test/data}`,
			`{type: http}`,
			`{type: inline, payload: []}`,
			`{type: unknown}`,
			`{path: config.yaml}`,
			`{<<: *base}`,
			`null`,
			`[]`,
		} {
			input := "base: &base {type: file, path: config.yaml}\nrules: ['MATCH,DIRECT']\n" + key + ":\n  P: " + entry
			if _, err := renderProfile([]byte(input), "test"); err == nil || strings.Contains(err.Error(), "example.test") {
				t.Fatalf("unsafe %s entry %s accepted or disclosed", key, entry)
			}
		}
	}
}

const directProfile = "rules: ['MATCH,DIRECT']\n"

func TestProfileDomainRecovery(t *testing.T) {
	for _, extra := range []string{"", "sniffer: {sniff: {}, sniffing: []}", "dns: {enable: false, listen: ':53'}"} {
		cfg := rendered(t, directProfile+extra)
		s := cfg["sniffer"].(map[string]any)
		if s["enable"] != true || s["parse-pure-ip"] != true || s["override-destination"] != true || s["force-dns-mapping"] != false {
			t.Fatal("missing pure-IP domain recovery")
		}
		protocols := s["sniff"].(map[string]any)
		if len(protocols) != 2 {
			t.Fatal("unexpected automatic protocol set")
		}
		for _, name := range []string{"TLS", "QUIC"} {
			ports := protocols[name].(map[string]any)["ports"]
			if !reflect.DeepEqual(ports, []any{float64(443), float64(8443)}) {
				t.Fatal("unexpected automatic ports")
			}
		}
		if dns, ok := cfg["dns"].(map[string]any); ok && dns["listen"] != nil {
			t.Fatal("DNS listener retained")
		}
	}
}

func TestProfileExplicitSniffer(t *testing.T) {
	sniffer := func(section string) map[string]any {
		return rendered(t, directProfile+"sniffer: "+section)["sniffer"].(map[string]any)
	}
	if s := sniffer("{Enable: false}"); s["enable"] != false || s["sniff"] != nil {
		t.Fatal("opt-out overridden")
	}
	s := sniffer(`
  parse-pure-ip: false
  override-destination: false
  force-dns-mapping: true
  skip-domain: ["+.example.test"]
  sniff: {TLS: {ports: [9443], override-destination: true}}`)
	modern := s["sniff"].(map[string]any)
	tls := modern["TLS"].(map[string]any)
	if s["enable"] != true || s["parse-pure-ip"] != false || s["override-destination"] != false ||
		s["force-dns-mapping"] != true || len(modern) != 1 || tls["override-destination"] != true ||
		tls["ports"].([]any)[0] != float64(9443) || s["skip-domain"].([]any)[0] != "+.example.test" {
		t.Fatal("explicit sniff policy changed")
	}
	s = sniffer("{enable: true, sniffing: [HTTP], port-whitelist: [8080]}")
	if s["sniff"] != nil || !reflect.DeepEqual(s["sniffing"], []any{"HTTP"}) || s["port-whitelist"].([]any)[0] != float64(8080) {
		t.Fatal("legacy sniff policy changed")
	}
}

func TestProfileRejectsMalformedAndOversizedYAML(t *testing.T) {
	for name, input := range map[string]string{
		"empty":              "",
		"empty profile":      "proxies: []\nrules: []",
		"only services":      "tun: {enable: true}",
		"duplicate":          directProfile + directProfile,
		"multiple documents": directProfile + "---\n" + directProfile,
		"invalid section":    directProfile + "dns: ['x']",
		"cyclic alias":       directProfile + "x: &x [*x]",
		"large input":        directProfile + strings.Repeat(" ", profileLimit),
		"large expansion":    "x: &x " + strings.Repeat("x", 65536) + "\nrules:\n" + strings.Repeat("  - *x\n", 70),
	} {
		t.Run(name, func(t *testing.T) {
			if _, err := renderProfile([]byte(input), "test"); err == nil {
				t.Fatal("accepted invalid input")
			}
		})
	}
}

func TestProfileCheckReport(t *testing.T) {
	for _, report := range []string{
		`{"warnings":[]}`,
		`{"warnings":[{"level":"info","code":"invalid_host"}]}`,
		`{"warnings":[{"level":"warning","code":"proxy_quarantined"},{"level":"warning","code":"group_members_dropped"}]}`,
	} {
		if err := checkProfileReport([]byte(report)); err != nil {
			t.Fatal(err)
		}
	}
	for _, report := range []string{
		`{"error":"private-value"}`, `{}`, `{"warnings":null}`, `invalid`,
		`{"warnings":[{"level":"warning","code":"group_refused","message":"private-value"}]}`,
		`{"warnings":[{"level":"warning","code":"provider_emptied"}]}`,
		`{"warnings":[{"level":"warning","code":"rule_unknown_script"}]}`,
		`{"warnings":[{"level":"warning","code":"listener_skipped"}]}`,
		`{"warnings":[{"level":"warning","code":"listener_option"}]}`,
	} {
		if err := checkProfileReport([]byte(report)); err == nil || strings.Contains(err.Error(), "private-value") {
			t.Fatal("accepted or disclosed an invalid profile report")
		}
	}
}

func TestProfileMihomoScalarsAndNikkiOrder(t *testing.T) {
	for _, value := range []string{"000145", "1e22", "false", "2026-12-01", "0x000a"} {
		got := rendered(t, `
base: &base {type: SOCKS5, server: proxy.test, port: '01080', password: `+value+`}
nikki-proxies: [{<<: *base, name: 007}]
proxies: [{name: main, type: direct, dialer_proxy: 007}]
nikki-proxy-groups: [{name: 008, type: SELECT, proxies: [007]}]
proxy-groups: [{name: all, type: select, proxies: [008, main], empty-fallback: DIRECT}]
proxy-providers:
  009: {type: inline, payload: [{<<: *base, name: inner, port: 00443}]}
nikki-rules: ["DOMAIN,example.test,008"]
rules: ["MATCH,all"]
sniffer: {sniff: {TLS: {port: [443, 8443]}}}
dns: {fallback: [1.1.1.1]}
`)
		proxies := got["proxies"].([]any)
		first := proxies[0].(map[string]any)
		if first["name"] != "007" || first["type"] != "socks5" || first["port"] != float64(1080) ||
			first["password"] != value || proxies[1].(map[string]any)["dialer-proxy"] != "007" {
			t.Fatal("proxy spelling, credentials or order changed")
		}
		payload := got["proxy-providers"].(map[string]any)["009"].(map[string]any)["payload"].([]any)
		if p := payload[0].(map[string]any); p["password"] != value || p["port"] != float64(443) {
			t.Fatal("inline provider merge lost")
		}
		groups := got["proxy-groups"].([]any)
		g := groups[0].(map[string]any)
		if g["empty-fallback"] != "REJECT" || g["proxies"].([]any)[0] != "007" ||
			groups[1].(map[string]any)["empty-fallback"] != "DIRECT" ||
			!reflect.DeepEqual(got["rules"], []any{"DOMAIN,example.test,008", "MATCH,all"}) {
			t.Fatal("group fallback or mixin order changed")
		}
		tls := got["sniffer"].(map[string]any)["sniff"].(map[string]any)["TLS"].(map[string]any)
		if tls["port"] != nil || !reflect.DeepEqual(tls["ports"], []any{float64(443), float64(8443)}) {
			t.Fatal("nikki sniff port list was not translated")
		}
		filter := got["dns"].(map[string]any)["fallback-filter"].(map[string]any)
		if filter["geoip"] != true || filter["geoip-code"] != "CN" {
			t.Fatal("mihomo fallback defaults lost")
		}
	}
}

func TestProfileCanonicalCollisions(t *testing.T) {
	for _, raw := range []string{
		"proxies: [{name: a, NAME: b, type: direct}]",
		"proxies: [{name: 007, type: direct}]\nproxy-groups: [{name: '007', type: select}]",
		"proxies: [{name: a, type: socks5, port: 65536}]",
		"proxy-providers: {p: {type: inline, payload: [{name: a, type: direct, port: -1}]}}",
		"sub-rules: {x: [false]}",
		"rule_providers: {p: {type: file, path: /etc/passwd}}",
		"proxy_groups: []\nproxy-groups: []",
		"nikki-rules: not-a-list",
		"unknown: {<<: 123}",
	} {
		if _, err := renderProfile([]byte(directProfile+raw), "test"); err == nil {
			t.Fatal("accepted ambiguous or malformed profile")
		}
	}
}
