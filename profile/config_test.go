package main

import (
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"testing"

	"gopkg.in/yaml.v3"
)

const dualKernelSample = `
kernel: kakusu
external-controller: 0.0.0.0:9090
allow-lan: true
base: &base {TyPe: NaIvE, server: n.invalid, port: "0443", backend: rust}
proxies:
  - {<<: *base, name: h2, quic: false, UDP_Proxy: Packets}
  - {<<: *base, name: h3, quic: true, udp: true, udp-over-tcp: true, udp-over-tcp-version: 2}
  - {name: 007, type: socks5, server: s.invalid, port: 1080, udp: true}
  - {name: web, type: http, server: web.invalid, port: 3128, udp: false, udp-proxy: 007}
  - {name: keep, type: http, server: edge.invalid, port: 8080, UDP: true, UDP_PROXY: [missing, {password: []}]}
proxy-groups:
  - {name: Packets, type: select, proxies: [007]}
  - {name: Main, type: select, proxies: [h2, h3, keep, web], default-selected: h2}
  - {name: Auto, type: url-test, proxies: [h2, h3], url: https://test.invalid, interval: 60}
rules: ['DOMAIN,a.invalid,h3', 'MATCH,Main']
`

func TestKernelRequestSelectsPreflightPerCall(t *testing.T) {
	r := concordInput(t, dualKernelSample)
	old := checkConverted
	defer func() { checkConverted = old }()
	calls, status := 0, 0
	wantKakusu := false
	checkConverted = func(data []byte, additions int, kakusu bool) int {
		calls++
		root, err := profileDocument(data)
		if err != nil || additions != 1 || kakusu != wantKakusu || (len(overrideChild(root, "proxies").Content) == 5) != kakusu {
			t.Fatal("preflight used another kernel or conversion")
		}
		target := "REJECT"
		if kakusu {
			target = "h2"
		}
		if overrideChild(root, "rules").Content[0].Value != "DOMAIN,x.invalid,"+target {
			t.Fatal("wrong preflight addition")
		}
		return status
	}
	for _, test := range []struct {
		kernel, action string
		status         int
		fail           string
	}{
		{"", "validate", 0, ""}, {"kakusu", "preview", 0, ""}, {"concord", "preview", 0, ""},
		{"kakusu", "validate", -3, "library"}, {"concord", "validate", -2, "concord_incompatible"},
		{"kakusu", "validate", 1, "extra_rule"}, {"", "preview", 0, ""},
		{"other", "validate", 0, "request"}, {"../libkakusu.so", "preview", 0, "request"},
	} {
		status, wantKakusu = test.status, test.kernel == "kakusu"
		request := map[string]any{"action": test.action, "directory": r.Directory, "rules": []string{"DOMAIN,x.invalid,h2"}}
		if test.action == "validate" {
			request["directory"] = filepath.Join(r.Directory, "config.yaml")
			request["subscription"] = true
		}
		if test.kernel != "" {
			request["kernel"] = test.kernel
		}
		before := calls
		b, err := json.Marshal(request)
		if err != nil {
			t.Fatal(err)
		}
		raw := exchangeJSON(b)
		var result struct {
			Error string
			Line  int
		}
		if json.Unmarshal([]byte(raw), &result) != nil || result.Error != test.fail ||
			(test.fail == "request") != (before == calls) || calls > before+1 ||
			test.status == 1 && result.Line != 1 || strings.Contains(raw, ".invalid") {
			t.Fatal("incorrect or unsafe response", test.kernel, test.action)
		}
	}
}

func TestKernelSwitchPreservesProfileAndDelegation(t *testing.T) {
	cmd := concordInput(t, dualKernelSample)
	for _, kernel := range []string{"", "kakusu", "concord", "kakusu"} {
		cmd.Kernel = kernel
		root := workDocument(t, cmd)
		nodes := overrideChild(root, "proxies").Content
		groups := overrideChild(root, "proxy-groups").Content
		if overrideChild(root, "external-controller") != nil || overrideChild(root, "kernel") != nil ||
			flag(root, "allow-lan") || fieldValue(root, "bind-address") != "127.0.0.1" {
			t.Fatal("profile selected a kernel or exposed a listener")
		}
		cli := "KAKUSHI_CONCORD_CHECK"
		if kernel == "kakusu" {
			cli = "KAKUSHI_KAKUSU_CHECK"
			if len(nodes) != 5 || fieldValue(nodes[0], "type") != "naive" || fieldValue(nodes[0], "udp-proxy") != "Packets" ||
				flag(nodes[0], "quic") || !flag(nodes[1], "quic") || !flag(nodes[1], "udp") || !flag(nodes[1], "udp-over-tcp") ||
				fieldValue(nodes[1], "udp-over-tcp-version") != "2" || fieldValue(nodes[3], "udp-proxy") != "007" ||
				overrideChild(nodes[3], "udp-proxy").Tag != "!!str" || fieldValue(nodes[3], "type") != "http" ||
				fieldValue(groups[1], "default-selected") != "h2" || overrideChild(root, "rules").Content[0].Value != "DOMAIN,a.invalid,h3" {
				t.Fatal("Kakusu lost a transport, delegation, or route")
			}
		} else {
			if len(nodes) != 3 || fieldValue(nodes[0], "name") != "007" || fieldValue(nodes[1], "type") != "reject" ||
				fieldValue(nodes[1], "name") != "web" || overrideChild(nodes[1], "udp-proxy") != nil ||
				overrideChild(groups[1], "default-selected") != nil || overrideChild(root, "rules").Content[0].Value != "DOMAIN,a.invalid,REJECT" {
				t.Fatal("Concord retained an unsupported route")
			}
			assertItems(t, groups[1], "proxies", "keep", "web")
			assertItems(t, groups[2], "proxies", "REJECT")
		}
		last := nodes[len(nodes)-1]
		if fieldValue(last, "type") != "http" || !flag(last, "udp") || overrideChild(last, "udp-proxy") != nil {
			t.Fatal("an ignored malformed delegation affected an explicit udp:true")
		}
		if binary := os.Getenv(cli); binary != "" {
			check := exec.Command(binary, "-t", "--android", "-c", "config.yaml")
			check.Dir, check.Env = cmd.Runtime, []string{"HOME=" + cmd.Runtime}
			if err := check.Run(); err != nil {
				t.Fatal("native parser refused the runtime profile", cli, err)
			}
		}
	}
	path := filepath.Join(cmd.Directory, "config.yaml")
	if got, err := os.ReadFile(path); err != nil || string(got) != dualKernelSample {
		t.Fatal("source modified by kernel switch")
	}
	cmd.Kernel = "kakusu"
	cmd.Args = map[string]any{"kernel": "concord"}
	if run(cmd)["error"] == nil {
		t.Fatal("unknown override accepted")
	}
}

func assertItems(t *testing.T, parent *yaml.Node, key string, want ...string) {
	t.Helper()
	v := overrideChild(parent, key)
	var got []string
	if v == nil || v.Kind != yaml.SequenceNode || v.Decode(&got) != nil || !slices.Equal(got, want) {
		t.Fatal("unexpected items", key)
	}
}

func TestConcordNaiveSubscriptionAndEmptyGroups(t *testing.T) {
	for _, sample := range []string{
		"proxies: [{name: n, type: naive, server: n.invalid, port: 443}]",
		"proxy-providers: {a: {type: inline, payload: [{name: n, type: naive, server: n.invalid, port: 443}]}}",
	} {
		r := concordInput(t, "mode: global\n"+sample)
		validate := command{Action: "validate", Directory: filepath.Join(r.Directory, "config.yaml"), Subscription: true}
		for _, kernel := range []string{"concord", "kakusu"} {
			validate.Kernel = kernel
			if result := run(validate); len(result) != 0 {
				t.Fatal("rejected a Naive subscription", kernel)
			}
		}
		root := workDocument(t, r)
		assertItems(t, root, "rules", "MATCH,REJECT")
		assertItems(t, root, "proxies")
		g := overrideChild(root, "proxy-groups").Content[0]
		if fieldValue(g, "name") != "GLOBAL" || len(overrideChild(root, "proxy-providers").Content) != 0 {
			t.Fatal("global mode would use the implicit direct route")
		}
		assertItems(t, g, "proxies", "REJECT")
	}
	r := concordInput(t, `
PROXIES:
  - {type: naive, port: broken}
  - {type: naive-proxy, name: skip, port: 0}
  - {type: NaiveProxy, name: live, port: wrong}
  - {type: socks5, name: live, server: s.invalid, port: 1080}
Proxy_Groups:
  - {name: Main, type: select, proxies: [skip, DIRECT, live], empty_fallback: skip}
  - {name: Outer, type: select, proxies: [Main, live]}
  - {name: Auto, type: fallback, proxies: [skip, DIRECT]}
rules: ['MATCH,Outer']
`)
	groups := overrideChild(workDocument(t, r), "proxy-groups").Content
	assertItems(t, groups[0], "proxies", "DIRECT", "live", "REJECT")
	assertItems(t, groups[1], "proxies", "Main", "live")
	assertItems(t, groups[2], "proxies", "REJECT")
	if fieldValue(groups[0], "empty-fallback") != "REJECT" || fieldValue(groups[0], "default-selected") != "REJECT" {
		t.Fatal("removal promoted DIRECT")
	}
	r.Kernel = "kakusu"
	if run(r)["error"] == nil {
		t.Fatal("Kakusu accepted malformed nodes")
	}
}

func TestStagedProfileValidation(t *testing.T) {
	file := filepath.Join(t.TempDir(), "candidate")
	for text, valid := range map[string]bool{profileSample: true, "proxies: [": false, "mode: not-a-mode": false} {
		if os.WriteFile(file, []byte(text), 0600) != nil {
			t.Fatal("fixture")
		}
		result := run(command{Action: "validate", Directory: file})
		if (result["error"] == nil) != valid {
			t.Fatal("unexpected validation result")
		}
	}
}

func TestSubscriptionMustContainOutbounds(t *testing.T) {
	file := filepath.Join(t.TempDir(), "incoming")
	for text, valid := range map[string]bool{
		`{"message":"expired"}`:                    false,
		"proxies: []":                              false,
		"proxies: [{name: example, type: direct}]": true,
		"proxy-providers: {sample: {type: inline, payload: [{type: direct, name: node}]}}": true,
	} {
		if err := os.WriteFile(file, []byte(text), 0600); err != nil {
			t.Fatal(err)
		}
		result := run(command{Action: "validate", Directory: file, Subscription: true})
		if (result["error"] == nil) != valid {
			t.Fatal("incorrect subscription validation")
		}
	}
}

func TestEmptyTopLevelCollections(t *testing.T) {
	cmd := concordInput(t, `
proxies:
proxy-groups:
rule-providers: null
rules: ~
sub-rules:
proxy-providers:
  source: {type: inline, payload: [{type: direct, name: node}]}
`)
	root := workDocument(t, cmd)
	for _, name := range []string{"proxies", "proxy-groups", "rules"} {
		if v := overrideChild(root, name); v.Kind != yaml.SequenceNode || len(v.Content) != 0 {
			t.Fatal("null list not normalized")
		}
	}
	for _, name := range []string{"rule-providers", "sub-rules"} {
		if v := overrideChild(root, name); v.Kind != yaml.MappingNode || len(v.Content) != 0 {
			t.Fatal("null map not normalized")
		}
	}
	if groups, err := profileGroupNames([]byte("proxy-groups:\n")); err != nil || len(groups) != 0 {
		t.Fatal("selection migration should accept an empty list")
	}
}

func TestProviderPathsCannotBypassScoping(t *testing.T) {
	source := `
proxy-providers:
  from_web: {Type: http, URL: 'https://example.test/', PATH: ../config.yaml}
`
	root := workDocument(t, concordInput(t, source))
	provider := overrideChild(overrideChild(root, "proxy-providers"), "from_web")
	if fieldValue(provider, "type") != "http" || overrideChild(provider, "PATH") != nil || overrideChild(provider, "path") != nil {
		t.Fatal("cache path was not stripped")
	}
	cmd := concordInput(t, strings.Replace(source, "PATH:", "path: a, PATH:", 1))
	if run(cmd)["error"] == nil {
		t.Fatal("conflicting paths must be rejected")
	}
}

func workDocument(t *testing.T, cmd command) *yaml.Node {
	t.Helper()
	if result := run(cmd); result["error"] != nil {
		t.Fatal("generation failed", result["error"])
	}
	file := filepath.Join(cmd.Runtime, "config.yaml")
	b, err := os.ReadFile(file)
	if err != nil {
		t.Fatal(err)
	}
	if info, err := os.Stat(file); err != nil || info.Mode().Perm()&0077 != 0 {
		t.Fatal("working file permissions")
	}
	doc, err := profileDocument(b)
	if err != nil {
		t.Fatal("generated YAML is not a single mapping")
	}
	return doc
}

func TestAutomaticConversion(t *testing.T) {
	const source = `
base: &base
  type: socks5
  server: edge.example.test
  port: "1080"
opts: &opts {hidden: true, type: select}
policy: &policy
  'geosite:cn,private': [https://local.example.test/dns-query]
  '+.example.test': https://remote.example.test/dns-query
dns:
  enhanced-mode: fake-ip
  respect-rules: true
  nameserver: [https://remote.example.test/dns-query]
  default-nameserver: [https://192.0.2.4/dns-query]
  proxy-server-nameserver: [https://192.0.2.5/dns-query]
  nameserver-policy: *policy
  listen: ':1053'
  listen-routing-mark: 33
proxies:
  - {<<: *base, name: 007}
  - {<<: *base, name: second, dialer-proxy: 007}
proxy-groups:
  - {<<: *opts, name: hidden, proxies: [007, second]}
  - {<<: *opts, name: GLOBAL, hidden: false, proxies: [hidden]}
rules:
  - AND,((NETWORK,TCP),(DST-PORT,443)),hidden
  - MATCH,GLOBAL
sub-rules:
  internal: ['DOMAIN,example.test,DIRECT', 'MATCH,REJECT']
`
	names, err := profileGroupNames([]byte(source))
	if err != nil || !slices.Equal(names, []string{"hidden", "GLOBAL"}) {
		t.Fatal("migration lost declared groups")
	}
	for _, mode := range []string{"Rule", "Global", "RULE", "gLoBaL"} {
		cmd := concordInput(t, "mode: "+mode+"\n"+source)
		root := workDocument(t, cmd)
		if fieldValue(root, "mode") != strings.ToLower(mode) {
			t.Fatal("mode was lost")
		}
		d := overrideChild(root, "dns")
		if !flag(d, "respect-rules") || fieldValue(d, "enhanced-mode") != "fake-ip" || fieldValue(d, "listen") != "" || overrideChild(d, "listen-routing-mark") != nil {
			t.Fatal("incorrect DNS policy")
		}
		for key, want := range map[string]string{"nameserver": "https://remote.example.test/dns-query", "default-nameserver": "https://192.0.2.4/dns-query", "proxy-server-nameserver": "https://192.0.2.5/dns-query"} {
			got := overrideChild(d, key)
			if got == nil || len(got.Content) != 1 || got.Content[0].Value != want {
				t.Fatal("resolver changed", key)
			}
		}
		policy := overrideChild(d, "nameserver-policy")
		if policy == nil || len(policy.Content) != 4 || policy.Content[0].Value != "geosite:cn,private" || policy.Content[2].Value != "+.example.test" {
			t.Fatal("policy order or key changed")
		}
		nodes := overrideChild(root, "proxies").Content
		if len(nodes) != 2 || fieldValue(nodes[1], "dialer-proxy") != "007" || fieldValue(nodes[0], "name") != "007" || overrideChild(nodes[0], "port").Tag != "!!int" {
			t.Fatal("chain changed")
		}
		groups := overrideChild(root, "proxy-groups").Content
		if len(groups) != 2 || !flag(groups[0], "hidden") || flag(groups[1], "hidden") || fieldValue(groups[0], "empty-fallback") != "REJECT" {
			t.Fatal("group settings changed")
		}
		if overrideChild(root, "rules").Content[0].Value != "AND,((NETWORK,TCP),(DST-PORT,443)),hidden" || len(overrideChild(overrideChild(root, "sub-rules"), "internal").Content) != 2 {
			t.Fatal("logical rules changed")
		}
	}
}

func TestProfileLexicalStringsAndMergePrecedence(t *testing.T) {
	for _, value := range []string{"000127", "00192", "1e20", "0x00a1", "false", "2024-02-03", "123456789012345678901234567890"} {
		text := `first: &a {type: socks5, server: 192.0.2.1, port: 1080, password: ` + value + `}
later: &b {type: http, port: 3128}
proxies: [{<<: [*a, *b], name: outer, port: 8080}]
proxy-providers:
  p: {type: inline, payload: [{<<: *a, name: inner}]}
`
		root := workDocument(t, concordInput(t, text))
		outer := overrideChild(root, "proxies").Content[0]
		inner := overrideChild(overrideChild(overrideChild(root, "proxy-providers"), "p"), "payload").Content[0]
		if fieldValue(outer, "type") != "socks5" || fieldValue(outer, "port") != "8080" || fieldValue(inner, "port") != "1080" {
			t.Fatal("incorrect merge precedence")
		}
		for _, node := range []*yaml.Node{outer, inner} {
			v := overrideChild(node, "password")
			if v == nil || v.Tag != "!!str" || v.Value != value {
				t.Fatal("scalar was coerced")
			}
		}
	}
}

func TestLargeProfileBeyondEditorLimit(t *testing.T) {
	var src strings.Builder
	src.WriteString("mode: Rule\nrules:\n")
	for i := 0; i < 10000; i++ {
		fmt.Fprintf(&src, "  - DOMAIN-SUFFIX,synthetic-%05d.long-subdomain.example.test,REJECT\n", i)
	}
	if src.Len() <= 512<<10 {
		t.Fatal("fixture too small")
	}
	cmd := concordInput(t, src.String())
	if validateProfile(command{Directory: filepath.Join(cmd.Directory, "config.yaml")})["error"] != nil {
		t.Fatal("large candidate rejected")
	}
	if out := run(cmd); out["rules"] != 10000 {
		t.Fatal("large profile truncated")
	}
}

func TestRefuseAmbiguousInputWithoutPublishing(t *testing.T) {
	for i, source := range []string{
		"mode: rule\nmode: global", "dns: {enable: true, enable: false}",
		"proxy-groups: []\nProxy_Groups: []",
		"proxies: [{name: a, type: direct, name: b}]",
		"rules: ['MATCH,DIRECT']\n---\nmode: global", "rules: &loop [*loop]", "<<: [42]",
		"proxies: [null]", "proxy-groups: [null]", "proxy-providers: {a: {type: file, path: ../a}}",
		"rule-providers: {a: {type: inline, payload: []}}", "dns: {enhanced-mode: fake-ip, fake-ip-range: bad}",
		"-----BEGIN AGE ENCRYPTED FILE-----\n", "age-encryption.org/v1\n",
	} {
		cmd := concordInput(t, source)
		path := filepath.Join(cmd.Directory, "config.yaml")
		target := filepath.Join(cmd.Runtime, "config.yaml")
		if os.WriteFile(target, []byte("previous"), 0600) != nil {
			t.Fatal("fixture")
		}
		if run(cmd)["error"] == nil || validateProfile(command{Directory: path})["error"] == nil {
			t.Errorf("accepted case %d", i)
		}
		for file, want := range map[string]string{path: source, target: "previous"} {
			if got, err := os.ReadFile(file); err != nil || string(got) != want {
				t.Fatalf("changed file in case %d", i)
			}
		}
	}
}
