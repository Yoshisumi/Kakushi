package main

import (
	"path/filepath"
	"reflect"
	"testing"
)

func TestConcordFilteredProviders(t *testing.T) {
	cmd := concordInput(t, `
proxies:
  - {name: hop, type: naive, server: n.invalid, port: 443}
  - {name: same, type: direct}
proxy-providers:
  empty:
    type: inline
    payload: [{name: same, type: naive}, {name: orphan, type: naive}]
  filtered:
    type: inline
    filter: ^only$
    payload: [{name: only, type: naive}, {name: other, type: direct}]
  mixed:
    type: inline
    payload:
      - {name: inner, type: naive}
      - {name: ok, type: socks5, server: s.invalid, port: 1080, DIALER_PROXY: hop}
  remote:
    type: http
    url: https://nodes.invalid/p
    EXCLUDE_TYPE: ss|vmess
    proxy: hop
    override: {DIALER_PROXY: hop, additional-prefix: 'pre-'}
    header: {proxy: [hop]}
    payload: [{name: backup, type: naive}]
  already: {type: http, url: https://example.invalid/p, exclude-type: 'ss|NaIvE|ssh'}
  local: {type: file, path: p.yaml, dialer-proxy: hop}
rule-providers:
  sites: {type: http, url: https://rules.invalid/r, PROXY: hop, behavior: domain}
  names: {type: inline, behavior: domain, payload: [naive, hop]}
proxy-groups:
  - {name: Main, type: select, proxies: [hop, inner, same], use: [empty, mixed, filtered], DEFAULT_SELECTED: inner}
  - {name: Empty, type: select, use: [empty], use-position: {empty: 0}}
  - {name: Dynamic, type: select, proxies: [hop], include_all_providers: true}
  - {name: Ordered, type: select, proxies: [hop, DIRECT], use: [remote], use_position: {remote: '1'}}
  - {name: Static, type: select, proxies: [same, orphan]}
  - {name: Lost, type: select, proxies: [DIRECT], use: [empty], use-position: {empty: 0}}
rules: ['MATCH,Main']
`)
	root, fail := loadProfile(cmd, filepath.Join(cmd.Directory, "config.yaml"))
	if fail != nil {
		t.Fatal("could not filter providers", fail["error"])
	}
	providers := overrideChild(root, "proxy-providers")
	if overrideChild(providers, "empty") != nil || overrideChild(providers, "filtered") != nil {
		t.Fatal("empty inline payload survived")
	}
	mixed := overrideChild(overrideChild(providers, "mixed"), "payload")
	if len(mixed.Content) != 1 || fieldValue(mixed.Content[0], "dialer-proxy") != "REJECT" {
		t.Fatal("inline dialer bypassed")
	}
	remote := overrideChild(providers, "remote")
	assertItems(t, remote, "payload")
	assertItems(t, overrideChild(remote, "header"), "proxy", "hop")
	if fieldValue(remote, "exclude-type") != "ss|vmess|naive" || fieldValue(remote, "proxy") != "REJECT" ||
		fieldValue(overrideChild(remote, "override"), "dialer-proxy") != "REJECT" ||
		fieldValue(overrideChild(providers, "already"), "exclude-type") != "ss|NaIvE|ssh" ||
		fieldValue(overrideChild(providers, "local"), "exclude-type") != "naive" ||
		fieldValue(overrideChild(providers, "local"), "dialer-proxy") != "REJECT" {
		t.Fatal("external provider exclusions or dialer lost")
	}
	rules := overrideChild(root, "rule-providers")
	if fieldValue(overrideChild(rules, "sites"), "proxy") != "REJECT" || overrideChild(overrideChild(rules, "sites"), "exclude-type") != nil {
		t.Fatal("wrong rule-provider policy")
	}
	assertItems(t, overrideChild(rules, "names"), "payload", "naive", "hop")
	groups := overrideChild(root, "proxy-groups").Content
	assertItems(t, groups[0], "proxies", "same")
	assertItems(t, groups[0], "use", "mixed")
	assertItems(t, groups[1], "use")
	assertItems(t, groups[1], "proxies", "REJECT")
	assertItems(t, groups[2], "proxies")
	assertItems(t, groups[4], "proxies", "same")
	if overrideChild(groups[0], "default-selected") != nil || len(overrideChild(groups[1], "use-position").Content) != 0 ||
		overrideChild(groups[3], "default-selected") != nil || fieldValue(groups[5], "default-selected") != "REJECT" ||
		fieldValue(overrideChild(groups[3], "use-position"), "remote") != "0" {
		t.Fatal("group defaults or provider positions changed")
	}
}

func TestKakusuProviderUDPPrecedence(t *testing.T) {
	cmd := concordInput(t, `
proxy-providers:
  inline:
    type: inline
    override: {UDP: true}
    payload: [{name: one, type: direct, udp: false, udp-proxy: {password: []}}]
  remote:
    type: http
    url: https://nodes.invalid/p
    override: {udp: false}
    payload:
      - {name: n, type: naive, server: n.invalid, port: 443, udp: true, UDP_PROXY: 007}
      - {name: 007, type: direct}
proxy-groups: [{name: Main, type: select, use: [inline, remote]}]
rules: ['MATCH,Main']
`)
	cmd.Kernel = "kakusu"
	providers := overrideChild(workDocument(t, cmd), "proxy-providers")
	one := overrideChild(overrideChild(providers, "inline"), "payload").Content[0]
	remote := overrideChild(providers, "remote")
	n := overrideChild(remote, "payload").Content[0]
	if overrideChild(one, "udp-proxy") != nil || fieldValue(n, "udp-proxy") != "007" ||
		fieldValue(n, "type") != "naive" || overrideChild(remote, "exclude-type") != nil {
		t.Fatal("UDP override precedence or provider policy changed")
	}
}

func TestConcordFilteredRulesDialersAndDNS(t *testing.T) {
	cmd := concordInput(t, `
proxies:
  - {name: 'hop A', type: naive, server: n.invalid, port: 443}
  - {name: live, type: socks5, server: s.invalid, port: 1080, dialer-proxy: 'hop A'}
dns:
  nameserver: ['https://dns.invalid/query#hop%20A&h3=true', '8.8.8.8#DIRECT']
  nameserver-policy:
    a.test: '1.1.1.1#hop A'
    b.test: ['1.0.0.1#hop%20A', '9.9.9.9#other']
  fake-ip-filter: ['hop A']
rules:
  - DOMAIN,hop A,DIRECT
  - IP-CIDR,192.0.2.0/24,hop A,no-resolve
  - AND,((DOMAIN,hop A),(NETWORK,TCP)),hop A
  - DOMAIN-REGEX,ab{1,3},hop A
  - 'URL-REGEX,"a,hop A",DIRECT'
  - 'USER-AGENT,"test,1",hop A'
  - SUB-RULE,(DOMAIN,hop A),hop A
  - match, hop A
sub-rules:
  hop A: ['RULE-SET,hop A,hop A,no-resolve', 'MATCH,DIRECT']
`)
	cmd.Rules = []string{"DOMAIN,extra.invalid,hop A"}
	root := workDocument(t, cmd)
	if fieldValue(overrideChild(root, "proxies").Content[0], "dialer-proxy") != "REJECT" {
		t.Fatal("missing dialer bypassed")
	}
	assertItems(t, root, "rules", "DOMAIN,extra.invalid,REJECT", "DOMAIN,hop A,DIRECT",
		"IP-CIDR,192.0.2.0/24,REJECT,no-resolve", "AND,((DOMAIN,hop A),(NETWORK,TCP)),REJECT",
		"DOMAIN-REGEX,ab{1,3},REJECT", `URL-REGEX,"a,hop A",DIRECT`, `USER-AGENT,"test,1",REJECT`,
		"SUB-RULE,(DOMAIN,hop A),hop A", "match,REJECT")
	assertItems(t, overrideChild(root, "sub-rules"), "hop A", "RULE-SET,hop A,REJECT,no-resolve", "MATCH,DIRECT")
	dns := overrideChild(root, "dns")
	assertItems(t, dns, "nameserver", "https://dns.invalid/query#REJECT&h3=true", "8.8.8.8#DIRECT")
	policy := overrideChild(dns, "nameserver-policy")
	if policy.Content[0].Value != "a.test" || fieldValue(policy, "a.test") != "1.1.1.1#REJECT" {
		t.Fatal("DNS policy changed order or retained an invalid interface")
	}
	assertItems(t, policy, "b.test", "1.0.0.1#REJECT", "9.9.9.9#other")
	assertItems(t, dns, "fake-ip-filter", "hop A")
	cmd.Rules = append(cmd.Rules, "DOMAIN,extra.invalid,missing")
	if !reflect.DeepEqual(run(cmd), response{"error": "extra_rule", "line": 2}) {
		t.Fatal("a missing extra target was silently accepted")
	}
}

func TestPreviewExtraReferences(t *testing.T) {
	cmd := concordInput(t, `
proxies:
  - {name: node, type: direct}
  - {name: 123, type: direct}
  - {name: REJECT-IMG, type: direct}
proxy-groups:
  - {name: "My Group", type: select, proxies: [node]}
proxy-providers:
  pool: {type: inline, payload: [{name: member, type: direct}]}
rule-providers:
  sites: {type: file, path: ./missing.yaml, behavior: domain}
rules:
  - MATCH,unrelated
`)
	cmd.Action = "preview"
	cmd.Rules = []string{
		"DOMAIN,x,DIRECT", "DOMAIN,x,REJECT", "DOMAIN,x,REJECT-DROP",
		"DOMAIN,x,GLOBAL", "DOMAIN,x,PASS", "DOMAIN,x,PASS-RULE", "DOMAIN,x,COMPATIBLE",
		"DOMAIN,x,node", "DOMAIN,x,123", "DOMAIN,x,REJECT-IMG",
		"RULE-SET,sites,My Group,no-resolve", "GEOSITE,unloaded,DIRECT",
	}
	if result := run(cmd); result["error"] != nil || result["rules"] != len(cmd.Rules)+1 {
		t.Fatal("valid references rejected")
	}
	for _, bad := range []string{
		"DOMAIN,example.invalid,NONEXISTENT-GROUP", "DOMAIN,x,Node",
		"DOMAIN,x,pool", "DOMAIN,x,member", "DOMAIN,x,sites",
		"RULE-SET,pool,DIRECT", "RULE-SET,Sites,node", "RULE-SET,sites,missing,no-resolve",
		"DOMAIN-SUFFIX,+.example.test,REJECT", "DOMAIN,*.example.test,REJECT",
	} {
		cmd.Rules = []string{"DOMAIN,x,node", bad, "DOMAIN,x,other"}
		if !reflect.DeepEqual(run(cmd), response{"error": "extra_rule", "line": 2}) {
			t.Fatal("expected only error code and first failing position")
		}
	}
	cmd.Rules = nil
	if result := run(cmd); result["error"] != nil || result["rules"] != 1 {
		t.Fatal("clearing additions should ignore base rules")
	}
}

func TestPreviewExtraConcordReplies(t *testing.T) {
	cmd := concordInput(t, "mode: rule\n")
	cmd.Action = "preview"
	for _, name := range []string{"REJECT-NO-DROP", "REJECT-TINYGIF", "REJECT-IMG",
		"REJECT-DICT", "REJECT-ARRAY", "REJECT-200", "REJECT-VIDEO"} {
		cmd.Rules = []string{"DOMAIN,x,DIRECT", "DOMAIN,x," + name}
		if result := run(cmd); result["error"] != nil {
			t.Fatal("Concord builtin should be accepted")
		}
	}
	cmd.Rules = append(cmd.Rules, "DOMAIN,x,REJECT-200", "RULE-SET,missing,REJECT-IMG")
	if !reflect.DeepEqual(run(cmd), response{"error": "extra_rule", "line": 4}) {
		t.Fatal("incorrect first error position")
	}
}
