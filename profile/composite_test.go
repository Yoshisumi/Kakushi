package main

import (
	"crypto/rand"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"gopkg.in/yaml.v3"
)

func TestCompositeRetainsLexicalValuesAndDialerAliases(t *testing.T) {
	base := t.TempDir()
	id := "12345678-1234-1234-1234-123456789abc"
	dir := filepath.Join(base, "profiles", id)
	if err := os.MkdirAll(dir, 0700); err != nil {
		t.Fatal(err)
	}
	var random [2]byte
	if _, err := rand.Read(random[:]); err != nil {
		t.Fatal("entropy unavailable")
	}
	text := fmt.Sprintf("00%06d", int(random[0])*256+int(random[1]))
	raw := "alias: &digits " + text + `
proxies:
  - {name: hop, type: socks5, server: example.test, port: 8080}
  - {name: ext, type: vless, Dialer_Proxy: hop, reality-opts: {short-id: *digits}}
  - {name: last, type: hysteria2, obfs-password: *digits, password: *digits}
  - {name: old, type: hysteria, auth: *digits, obfs: *digits}
`
	write := func(src string) {
		t.Helper()
		if os.WriteFile(filepath.Join(dir, "config.yaml"), []byte(src), 0600) != nil {
			t.Fatal("could not write source")
		}
	}
	write(raw)
	cmd := command{Directory: base, Operation: id, Args: map[string]any{
		"sources": []string{id}, "groups": []compositeGroup{{Name: "Main", All: true}}, "target": "Main",
	}}
	if composeProfiles(cmd)["error"] != nil {
		t.Fatal("valid composite rejected")
	}
	var out struct {
		Proxies []map[string]any `yaml:"proxies"`
	}
	f, err := os.ReadFile(filepath.Join(base, ".composite-"+id))
	if err != nil || yaml.Unmarshal(f, &out) != nil || len(out.Proxies) != 4 {
		t.Fatal("invalid composite")
	}
	if out.Proxies[1]["dialer-proxy"] != "[1] hop" {
		t.Error("dialer reference not scoped to source")
	}
	if out.Proxies[1]["reality-opts"].(map[string]any)["short-id"] != text ||
		out.Proxies[2]["obfs-password"] != text || out.Proxies[2]["password"] != text ||
		out.Proxies[3]["auth"] != text || out.Proxies[3]["obfs"] != text {
		t.Error("numeric-looking string changed")
	}
	write(strings.Replace(raw, "Dialer_Proxy: hop", "dialer-proxy: hop, Dialer_Proxy: last", 1))
	remaining := int64(32 << 20)
	if compositeSource(base, id, &remaining) != nil {
		t.Fatal("ambiguous chain accepted")
	}
}

func TestCompositeRefresh(t *testing.T) {
	base := t.TempDir()
	id := "12345678-1234-1234-1234-123456789abc"
	legacy := filepath.Join(base, "mihomo")
	current := filepath.Join(base, "profiles", id)
	write := func(dir, name string) {
		t.Helper()
		if err := os.MkdirAll(dir, 0700); err != nil {
			t.Fatal(err)
		}
		text := `kakushi: {sources: ["../../other"]}
proxy-providers: {ignored: {url: "https://example.invalid/hidden"}}
rules: [MATCH]
proxies:
  - {name: ` + name + `, type: socks5, server: 127.0.0.1, port: 1080}
`
		if err := os.WriteFile(filepath.Join(dir, "config.yaml"), []byte(text), 0600); err != nil {
			t.Fatal(err)
		}
	}
	write(legacy, "Paris")
	write(current, "Paris")
	args := map[string]any{
		"sources": []string{"legacy", id},
		"groups":  []compositeGroup{{Name: "Main", All: true}, {Name: "Local", Nodes: []string{"[1] Paris"}}},
		"rules":   []string{"DOMAIN-SUFFIX,example.com,Local", "IP-CIDR,10.0.0.0/8,DIRECT"},
		"target":  "Main",
	}
	r := command{Directory: base, Operation: "preview", Args: args}
	if got := composeProfiles(r)["nodes"].([]string); len(got) != 2 || got[1] != "[2] Paris" {
		t.Fatal("duplicate names must be namespaced")
	}
	r.Operation = id
	file := filepath.Join(base, ".composite-"+id)
	for _, name := range []string{"Paris", "Tokyo"} {
		write(current, name)
		if composeProfiles(r)["error"] != nil || composeProfiles(r)["error"] == nil {
			t.Fatal("expected exclusive creation")
		}
		data, err := os.ReadFile(file)
		if err != nil || strings.Contains(string(data), "hidden") || strings.Contains(string(data), "other") {
			t.Fatal("unexpected inherited data")
		}
		var raw struct {
			Proxy      []map[string]any `yaml:"proxies"`
			Rule       []string         `yaml:"rules"`
			ProxyGroup []map[string]any `yaml:"proxy-groups"`
		}
		err = yaml.Unmarshal(data, &raw)
		if err != nil || len(raw.Proxy) != 2 || raw.Proxy[1]["name"] != "[2] "+name ||
			len(raw.Rule) != 3 || raw.Rule[2] != "MATCH,Main" {
			t.Fatal("invalid generated profile")
		}
		if err := os.Remove(file); err != nil {
			t.Fatal(err)
		}
	}
	write(legacy, "Berlin")
	if composeProfiles(r)["error"] == nil {
		t.Fatal("missing pinned node accepted")
	}
	write(legacy, "Paris")
	args["groups"] = []compositeGroup{{Name: "Main", Nodes: []string{"[2] Tokyo", "[1] Paris"}}}
	args["rules"] = []string{"DOMAIN,example.org,Main"}
	if composeProfiles(r)["error"] != nil {
		t.Fatal("manual order rejected")
	}
	data, err := os.ReadFile(file)
	if err != nil {
		t.Fatal(err)
	}
	var raw struct {
		Proxy      []map[string]any `yaml:"proxies"`
		Rule       []string         `yaml:"rules"`
		ProxyGroup []map[string]any `yaml:"proxy-groups"`
	}
	err = yaml.Unmarshal(data, &raw)
	if err != nil || len(raw.ProxyGroup) != 1 || raw.ProxyGroup[0]["type"] != "select" {
		t.Fatal("manual selector missing")
	}
	if list, ok := raw.ProxyGroup[0]["proxies"].([]any); !ok || len(list) != 2 || list[0] != "[2] Tokyo" {
		t.Fatal("node order changed")
	}
	if err := os.Remove(file); err != nil {
		t.Fatal(err)
	}
	args["sources"] = []string{"../mihomo"}
	args["groups"] = []compositeGroup{{Name: "Main", All: true}}
	if composeProfiles(r)["error"] == nil {
		t.Fatal("path accepted")
	}
	args["sources"] = []string{"legacy", id}
	if err := os.Rename(current, current+".old"); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(current+".old", current); err != nil {
		t.Fatal(err)
	}
	if composeProfiles(r)["error"] == nil {
		t.Fatal("symlink accepted")
	}
}

func TestCompositeRule(t *testing.T) {
	for _, rule := range []string{"MATCH,Main", "DOMAIN,a,Missing", "DOMAIN,a,Main,DIRECT",
		"IP-CIDR6,10.0.0.1/8,Main", "DOMAIN,https://example.com,Main", "DOMAIN,a\nb,Main"} {
		if compositeRule(rule, map[string]bool{"Main": true}) {
			t.Fatal("unsafe rule accepted")
		}
	}
}

func TestCompositeDialers(t *testing.T) {
	base := t.TempDir()
	id := "12345678-1234-1234-1234-123456789abc"
	dir := filepath.Join(base, "profiles", id)
	if err := os.MkdirAll(dir, 0700); err != nil {
		t.Fatal(err)
	}
	r := command{Directory: base, Operation: id, Args: map[string]any{
		"sources": []string{id}, "groups": []compositeGroup{{Name: "Main", All: true}}, "target": "Main",
	}}
	for _, dial := range []string{"missing", "one", "two", "DIRECT"} {
		s := `defaults: &defaults {type: socks5, server: example.invalid, port: 1080}
proxies:
  - {<<: *defaults, name: one, dialer-proxy: two}
  - {<<: *defaults, name: two, dialer-proxy: ` + dial + `}
`
		if err := os.WriteFile(filepath.Join(dir, "config.yaml"), []byte(s), 0600); err != nil {
			t.Fatal(err)
		}
		if (composeProfiles(r)["error"] == nil) != (dial == "DIRECT") {
			t.Fatal("dialer resolution", dial)
		}
	}
	var out struct {
		Proxies []map[string]any `yaml:"proxies"`
	}
	data, err := os.ReadFile(filepath.Join(base, ".composite-"+id))
	if err != nil || yaml.Unmarshal(data, &out) != nil || len(out.Proxies) != 2 || out.Proxies[0]["dialer-proxy"] != "[1] two" || out.Proxies[1]["dialer-proxy"] != "DIRECT" || out.Proxies[1]["server"] != "example.invalid" {
		t.Fatal("dialer or merge lost")
	}
}

func TestCompositeScopesUDPIndependentlyOfDialers(t *testing.T) {
	base := t.TempDir()
	id := "12345678-1234-1234-1234-123456789abc"
	dir := filepath.Join(base, "profiles", id)
	if err := os.MkdirAll(dir, 0700); err != nil {
		t.Fatal(err)
	}
	r := command{Action: "composite", Directory: base, Operation: id, Args: map[string]any{
		"sources": []string{id}, "groups": []compositeGroup{{Name: "Main", All: true}}, "target": "Main",
	}}
	for _, target := range []string{"missing", "Main", "web", "007"} {
		raw := `
proxies:
  - {name: web, type: naive, server: n.invalid, port: 443, UDP_PROXY: ` + target + `}
  - {name: 007, type: socks5, server: s.invalid, port: 1080, dialer-proxy: web, udp: true, udp-proxy: [bad]}
`
		if err := os.WriteFile(filepath.Join(dir, "config.yaml"), []byte(raw), 0600); err != nil {
			t.Fatal(err)
		}
		if (run(r)["error"] == nil) != (target == "007") {
			t.Fatal("unscoped composite delegation or false chain cycle")
		}
	}
	data, err := os.ReadFile(filepath.Join(base, ".composite-"+id))
	if err != nil {
		t.Fatal(err)
	}
	root, err := profileDocument(data)
	if err != nil {
		t.Fatal("invalid composite")
	}
	nodes := overrideChild(root, "proxies").Content
	if len(nodes) != 2 || fieldValue(nodes[0], "type") != "naive" || fieldValue(nodes[0], "udp-proxy") != "[1] 007" ||
		fieldValue(nodes[1], "dialer-proxy") != "[1] web" || overrideChild(nodes[1], "udp-proxy") != nil {
		t.Fatal("lost independent UDP and TCP routes")
	}
}

func TestCompositeSourceDocuments(t *testing.T) {
	base := t.TempDir()
	id := "12345678-1234-1234-1234-123456789abc"
	dir := filepath.Join(base, "profiles", id)
	if err := os.MkdirAll(dir, 0700); err != nil {
		t.Fatal(err)
	}
	valid := "proxies: [{name: 001, type: socks5, server: example.invalid, port: 1080}]\n"
	for _, s := range []string{valid, valid + "---\n" + valid, valid + "cycle: &a [*a]\n", valid + valid} {
		if err := os.WriteFile(filepath.Join(dir, "config.yaml"), []byte(s), 0600); err != nil {
			t.Fatal(err)
		}
		remaining := int64(32 << 20)
		nodes := compositeSource(base, id, &remaining)
		if s == valid {
			if len(nodes) != 1 || nodes[0]["name"] != "001" {
				t.Fatal("lexical node name lost")
			}
		} else if nodes != nil {
			t.Fatal("ambiguous or recursive document accepted")
		}
	}
}
