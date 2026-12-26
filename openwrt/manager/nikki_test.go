package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"testing"
)

func TestRuntimePostMixin(t *testing.T) {
	key := randomKey()
	raw := []byte(`
mode: rule
external-controller: '[::]:9090'
external_controller_tls: ':9091'
external-controller-unix: /tmp/control.sock
external-controller-pipe: pipe
external-controller-cors: {allow-origins: ['*']}
external-ui: dashboard
external-ui-url: https://example.test/
external-doh-server: /dns
secret: 000001
tls: {certificate: /tmp/cert}
mitm: {enable: true}
script: {code: invalid}
iptables: {enable: true}
ntp: {enable: true, write-to-system: true}
allow-lan: true
port: 8080
socks-port: 1080
mixed-port: 7890
redir-port: 7891
tproxy-port: 7892
ipv6: true
listeners: [{name: proxy, type: mixed, port: 8888}]
profile: {store-selected: true, store-fake-ip: true}
tun:
  enable: true
  device: nikki
  auto-route: true
  auto_redirect: true
  auto-detect-interface: true
  dns-hijack: ['any:53']
  mtu: 1500
dns:
  enable: true
  listen: '[::]:1053'
  enhanced-mode: fake-ip
  fake-ip-range: 198.18.0.1/16
  fake-ip-range6: 'fc00::1/16'
  nameserver-policy: {z.test: 1.1.1.1, a.test: 9.9.9.9}
  fallback: [1.1.1.1]
  fallback-filter: {geoip: false}
geodata-mode: true
geox-url: {geoip: https://example.test/geo.dat, mmdb: https://example.test/geo.mmdb}
proxy-providers:
  Zulu: {type: file, path: /etc/nikki/run/providers/proxy/local.yaml}
  Alpha: {type: http, path: ./providers/proxy/a.yaml, url: https://example.test/a}
rules: ['DOMAIN,z.test,DIRECT', 'MATCH,REJECT']
`)
	out, err := renderRuntime(raw, key)
	if err != nil {
		t.Fatal(err)
	}
	if secret, err := fullSecret(out); err != nil || secret != key {
		t.Fatal("controller changed across reload")
	}
	var got map[string]any
	if json.Unmarshal(out, &got) != nil {
		t.Fatal("invalid output")
	}
	for _, k := range []string{"external-controller-tls", "external-controller-unix", "external-controller-pipe",
		"external-controller-cors", "external-ui", "external-ui-url", "external-doh-server", "tls", "mitm",
		"script", "ntp", "iptables", "geodata-mode"} {
		if _, exists := got[k]; exists {
			t.Fatalf("retained %s", k)
		}
	}
	tun := got["tun"].(map[string]any)
	if tun["device"] != "kakushi" || tun["enable"] != true || tun["auto-route"] != false ||
		tun["auto-redirect"] != false || tun["auto-detect-interface"] != false ||
		tun["disable-icmp-forwarding"] != true || tun["mtu"] != float64(1500) || tun["dns-hijack"] == nil {
		t.Fatal("TUN policy mismatch")
	}
	dns := got["dns"].(map[string]any)
	if dns["listen"] != "[::]:1053" || dns["enhanced-mode"] != "fake-ip" || dns["fake-ip-range6"] != "fc00::1/16" ||
		dns["fallback-filter"].(map[string]any)["geoip"] != false {
		t.Fatal("DNS policy mismatch")
	}
	for k, port := range map[string]int{"port": 8080, "socks-port": 1080, "mixed-port": 7890, "redir-port": 7891, "tproxy-port": 7892} {
		if got[k] != float64(port) {
			t.Fatalf("lost %s", k)
		}
	}
	if got["ipv6"] != true || got["allow-lan"] != true || len(got["listeners"].([]any)) != 1 ||
		got["geox-url"].(map[string]any)["geoip"] != nil || got["geox-url"].(map[string]any)["mmdb"] == nil ||
		!bytes.Contains(out, []byte(`"nameserver-policy":{"z.test":"1.1.1.1","a.test":"9.9.9.9"}`)) ||
		!bytes.Contains(out, []byte(`"proxy-providers":{"Zulu":{"path":"providers/proxy/local.yaml"`)) {
		t.Fatal("lost listener, geo source, order or provider path")
	}
	standalone, err := renderRuntime(raw, "")
	if err != nil {
		t.Fatal(err)
	}
	if secret, err := fullSecret(standalone); err != nil || secret != "000001" {
		t.Fatal("mixin secret lost")
	}
}

func TestRuntimeTunListenerAndInvalidSettings(t *testing.T) {
	out, err := renderRuntime([]byte(directProfile+"listeners: [{type: tun, name: tun-in, device: old, mtu: 1400}]"), "")
	if err != nil {
		t.Fatal(err)
	}
	if key, err := fullSecret(out); err != nil || len(key) != 64 ||
		!bytes.Contains(out, []byte(`"device":"kakushi"`)) || !bytes.Contains(out, []byte(`"mtu":1400`)) {
		t.Fatal("named TUN not promoted or no generated controller credential")
	}
	for _, extra := range []string{
		"tun: {enable: true}\nlisteners: [{type: tun}]",
		"listeners: [{type: tun, proxy: a}]",
		"tun: {auto-route: true, AUTO_ROUTE: true}",
		"secret: a\nSecret: b",
		"proxy-providers: {p: {type: file, path: /tmp/outside}}",
		"rule-providers: {p: {type: http, path: ./config.yaml}}",
		"rule-providers: {p: {type: file, path: ../private}}",
	} {
		if _, err := renderRuntime([]byte(directProfile+extra), ""); err == nil {
			t.Fatal("unsafe or conflicting runtime settings accepted")
		}
	}
}

func TestStandaloneConversion(t *testing.T) {
	raw := []byte(directProfile + "secret: a\nexternal-controller: ':9090'\ntun: {enable: true}\nport: 8000\n")
	out, err := renderFiltered(raw, "")
	if err != nil {
		t.Fatal(err)
	}
	var got map[string]any
	if json.Unmarshal(out, &got) != nil || got["mixed-port"] != float64(7890) || got["allow-lan"] != false ||
		got["bind-address"] != "127.0.0.1" || got["secret"] != nil || got["external-controller"] != nil ||
		got["tun"] != nil || got["port"] != nil || got["tproxy-port"] != nil {
		t.Fatal("standalone conversion exposed services or credentials")
	}
}

func TestConversionPublication(t *testing.T) {
	dir := t.TempDir()
	target := filepath.Join(dir, "candidate.yaml")
	link := filepath.Join(dir, "link")
	data := []byte(directProfile)
	ctx := context.Background()
	check := func(_ context.Context, path string) error {
		b, err := readConversionSource(path, profileLimit)
		info, statErr := os.Stat(path)
		if err != nil || statErr != nil || info.Mode().Perm() != 0600 || !bytes.Equal(b, data) {
			t.Fatal("validation input or permissions differ")
		}
		return nil
	}
	if err := publishConversion(ctx, target, data, false, check); err != nil {
		t.Fatal(err)
	}
	if os.Symlink(target, link) != nil {
		t.Fatal("could not create symlink")
	}
	if _, err := readConversionSource(link, profileLimit); err == nil {
		t.Fatal("followed source symlink")
	}
	if _, err := readConversionSource(target, 1); err == nil {
		t.Fatal("accepted oversized file")
	}
	if publishConversion(ctx, target, data, false, check) == nil || publishConversion(ctx, link, data, true, check) == nil {
		t.Fatal("replaced existing CLI output or symlink")
	}
	reject := errors.New("reject")
	bad := func(context.Context, string) error { return reject }
	if err := publishConversion(ctx, target, []byte("invalid"), true, bad); !errors.Is(err, reject) {
		t.Fatal("failed validation ignored")
	}
	if b, err := os.ReadFile(target); err != nil || !bytes.Equal(b, data) {
		t.Fatal("failed validation changed previous candidate")
	}
	data = []byte("rules: ['MATCH,REJECT']\n")
	if err := publishConversion(ctx, target, data, true, check); err != nil {
		t.Fatal(err)
	}
	if b, err := os.ReadFile(target); err != nil || !bytes.Equal(b, data) {
		t.Fatal("validated candidate not installed")
	}
	if files, err := os.ReadDir(dir); err != nil || len(files) != 2 {
		t.Fatal("left temporary files")
	}
}
