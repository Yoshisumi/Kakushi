package main

import (
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"

	"gopkg.in/yaml.v3"
)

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
