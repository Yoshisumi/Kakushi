package main

import (
	"crypto/sha256"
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

const profileSample = `
mixed-port: 7890
allow-lan: true
external-controller: 0.0.0.0:9090
tun: {enable: true, file-descriptor: 99}
dns: {enable: false, listen: ":1053"}
hosts: {kakushi.test: 192.0.2.42}
proxy-groups:
  - name: 出站
    type: select
    proxies: [DIRECT, REJECT]
rules:
  - MATCH,出站
`

func concordInput(t *testing.T, text string) command {
	t.Helper()
	base := t.TempDir()
	profile := filepath.Join(base, "profiles", "test")
	home := filepath.Join(base, "concord", "test")
	for _, dir := range []string{profile, home} {
		if err := os.MkdirAll(dir, 0700); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.WriteFile(filepath.Join(profile, "config.yaml"), []byte(text), 0600); err != nil {
		t.Fatal(err)
	}
	return command{Action: "concord", Directory: profile, Runtime: home}
}

func TestRuntimeTransparentPorts(t *testing.T) {
	r := concordInput(t, profileSample+"\ntproxy-port: 9072\n")
	r.Args = map[string]any{"mixed-port": float64(7890)}
	r.TransparentPort, r.ResolverPort = 41000, 41001
	if result := prepareProfile(r); result["error"] != nil {
		t.Fatal(result["error"])
	}
	data, err := os.ReadFile(filepath.Join(r.Runtime, "config.yaml"))
	if err != nil || !strings.Contains(string(data), "tproxy-port: 41000") ||
		!strings.Contains(string(data), "listen: 127.0.0.1:41001") || strings.Contains(string(data), "9072") {
		t.Fatal("unexpected transparent listener configuration")
	}
	for _, pair := range [][2]int{{0, 41001}, {53, 0}, {41000, 41000}, {41000, 7890}, {65536, 0}} {
		r.TransparentPort, r.ResolverPort = pair[0], pair[1]
		if prepareProfile(r)["error"] != "ports" {
			t.Fatal("accepted invalid listener pair", pair)
		}
	}
}

func TestRootDomainRecovery(t *testing.T) {
	for _, tc := range []struct {
		name, source, override string
		capture, hijack, want  bool
	}{
		{"transparent", "", "", true, true, true},
		{"empty protocols", "sniffer: {sniff: {}, sniffing: []}", "", true, true, true},
		{"normal DNS", "dns: {enable: true, enhanced-mode: redir-host}", "", true, true, true},
		{"no DNS capture", "", "", true, false, false},
		{"VPN or local", "", "", false, false, false},
		{"profile off", "sniffer: {enable: false}", "", true, true, false},
		{"local off", "sniffer: {enable: true}", "sniffer: {enable: false}", true, true, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			source := profileSample + tc.source + "\n"
			if strings.HasPrefix(tc.source, "dns:") {
				source = strings.Replace(source, `dns: {enable: false, listen: ":1053"}`, "", 1)
			}
			r := concordInput(t, source)
			if tc.override != "" {
				r.Args = map[string]any{"yaml": tc.override}
			}
			preview := r
			preview.Action, preview.PreviewRootDNS = "preview", tc.capture && tc.hijack
			if summary := run(preview); summary["sniff"] != tc.want {
				t.Fatal("preview mismatch", summary["error"])
			}
			if tc.capture {
				r.TransparentPort = 41000
			}
			if tc.hijack {
				r.ResolverPort = 41001
			}
			if summary := run(r); summary["sniff"] != tc.want {
				t.Fatal("runtime mismatch", summary["error"])
			}
			data, err := os.ReadFile(filepath.Join(r.Runtime, "config.yaml"))
			if err != nil {
				t.Fatal(err)
			}
			root, err := profileDocument(data)
			if err != nil {
				t.Fatal(err)
			}
			s := overrideChild(root, "sniffer")
			if flag(s, "enable") != tc.want {
				t.Fatal("wrong runtime policy")
			}
			if tc.want {
				if !flag(s, "parse-pure-ip") || !flag(s, "override-destination") ||
					flag(s, "force-dns-mapping") || len(overrideChild(s, "sniff").Content) != 4 {
					t.Fatal("wrong automatic recovery policy")
				}
				for _, proto := range []string{"TLS", "QUIC"} {
					ports := overrideChild(overrideChild(overrideChild(s, "sniff"), proto), "ports")
					if ports == nil || len(ports.Content) != 2 || ports.Content[0].Value != "443" || ports.Content[1].Value != "8443" {
						t.Fatal("wrong ports", proto)
					}
				}
			}
			if raw, err := os.ReadFile(filepath.Join(r.Directory, "config.yaml")); err != nil || string(raw) != source {
				t.Fatal("original config changed")
			}
		})
	}
}

func TestRootDomainRecoveryRespectsPolicy(t *testing.T) {
	r := concordInput(t, profileSample+`
sniffer:
  skip-domain: [skip.test]
  parse-pure-ip: false
  sniff: {TLS: {ports: [9443], override-destination: false}}
`)
	r.TransparentPort, r.ResolverPort = 41000, 41001
	root, fail := loadProfile(r, filepath.Join(r.Directory, "config.yaml"))
	if fail != nil {
		t.Fatal(fail["error"])
	}
	s := overrideChild(root, "sniffer")
	m := overrideChild(s, "sniff")
	tls := overrideChild(m, "TLS")
	if !flag(s, "enable") || flag(s, "parse-pure-ip") || len(m.Content) != 2 ||
		flag(tls, "override-destination") || overrideChild(tls, "ports").Content[0].Value != "9443" ||
		overrideChild(s, "skip-domain").Content[0].Value != "skip.test" {
		t.Fatal("custom sniffer settings were replaced")
	}
	r.Args = map[string]any{"sniffer": map[string]any{"enable": false}}
	if summary := run(r); summary["sniff"] != false {
		t.Fatal("UI opt-out was ignored")
	}
}

func TestRootDomainRecoverySkipsLocalProxy(t *testing.T) {
	r := concordInput(t, profileSample+"\nsniffer: {skip-src-address: ['10.1.0.0/16']}\n")
	r.TransparentPort, r.ResolverPort = 41000, 41001
	r.Args = map[string]any{"mixed-port": float64(7890)}
	root, fail := loadProfile(r, filepath.Join(r.Directory, "config.yaml"))
	if fail != nil {
		t.Fatal(fail["error"])
	}
	skip := overrideChild(overrideChild(root, "sniffer"), "skip-src-address")
	var got []string
	if skip == nil || skip.Decode(&got) != nil || !slices.Equal(got, []string{"10.1.0.0/16", "127.0.0.0/8", "::1/128"}) {
		t.Fatal("loopback exclusions must extend the existing list")
	}
}

func TestConcordSanitized(t *testing.T) {
	input := profileSample + `
listeners: [{name: incoming, type: mixed, listen: "0.0.0.0", port: 9011}]
external-controller-tls: ":9901"
mesh: {tailscale: {enable: true}}
mitm: {enable: true}
redir-port: 9072
tproxy-port: 9910
proxies: [{name: sample, type: socks5, server: 192.0.2.1, port: 1080}]
`
	cmd := concordInput(t, input)
	cmd.Args = map[string]any{
		"mixed-port": float64(17890), "tcp-concurrent": true,
		"yaml":    "dns:\n  enhanced-mode: fake-ip\n  nameserver-policy:\n    '+.test': 192.0.2.3\n",
		"sniffer": map[string]any{"enable": true},
	}
	cmd.Rules = []string{"DOMAIN-SUFFIX,example.test,REJECT"}
	result := run(cmd)
	if result["error"] != nil || result["mixed"] != 17890 || result["rules"] != 2 || result["dns"] != "fake-ip" {
		t.Fatal("settings not respected", result["error"])
	}
	b, err := os.ReadFile(filepath.Join(cmd.Runtime, "config.yaml"))
	var config map[string]any
	if err != nil || yaml.Unmarshal(b, &config) != nil {
		t.Fatal("missing generated profile")
	}
	for _, key := range []string{"tun", "external-controller", "external-controller-tls", "mesh", "mitm", "listeners", "tproxy-port", "redir-port"} {
		if _, ok := config[key]; ok {
			t.Errorf("unexpected %s", key)
		}
	}
	dns := config["dns"].(map[string]any)
	if config["allow-lan"] != false || config["bind-address"] != "127.0.0.1" ||
		dns["listen"] != "" || config["rules"].([]any)[0] != cmd.Rules[0] ||
		config["mixed-port"] != 17890 || config["tcp-concurrent"] != true ||
		dns["nameserver-policy"].(map[string]any)["+.test"] != "192.0.2.3" {
		t.Fatal("incorrect configuration boundary")
	}
	original, _ := os.ReadFile(filepath.Join(cmd.Directory, "config.yaml"))
	if string(original) != input {
		t.Fatal("source changed")
	}
	cmd.Action = "preview"
	out, _ := json.Marshal(run(cmd))
	if strings.Contains(string(out), "example.test") || strings.Contains(string(out), "192.0.") {
		t.Fatal("preview leaked contents")
	}
	if binary := os.Getenv("KAKUSHI_CONCORD_CHECK"); binary != "" {
		check := exec.Command(binary, "-t", "--android", "-c", "config.yaml")
		check.Dir = cmd.Runtime
		check.Env = []string{"HOME=" + cmd.Runtime}
		err := check.Run()
		if err != nil {
			t.Fatal("Concord rejected generated synthetic profile", err)
		}
	}
}

func TestConcordResourceScope(t *testing.T) {
	input := profileSample + `
proxy-providers:
  remote: {type: http, url: https://example.test/config, path: ../config.yaml}
rule-providers:
  local: {type: file, path: ./rules.yaml, behavior: domain}
`
	cmd := concordInput(t, input)
	source := filepath.Join(cmd.Directory, "rules.yaml")
	if run(cmd)["error"] != "concord_provider_file" {
		t.Fatal("accepted missing file")
	}
	if os.Symlink(filepath.Join(cmd.Directory, "config.yaml"), source) != nil ||
		run(cmd)["error"] != "concord_provider_file" {
		t.Fatal("accepted symlink")
	}
	if os.Remove(source) != nil || os.WriteFile(source, []byte("payload: [example.test]"), 0600) != nil ||
		run(cmd)["error"] != nil {
		t.Fatal("could not stage file")
	}
	b, _ := os.ReadFile(filepath.Join(cmd.Runtime, "config.yaml"))
	if strings.Contains(string(b), "../") || !strings.Contains(string(b), "local-") {
		t.Fatal("provider paths not replaced")
	}
	for _, name := range []string{"../other", "/etc/passwd", "config.yaml", "cache.db"} {
		if run(concordInput(t, strings.Replace(input, "./rules.yaml", name, 1)))["error"] == nil {
			t.Fatal("unsafe file reference")
		}
	}
}

func TestConcordResourceSnapshots(t *testing.T) {
	cmd := concordInput(t, profileSample+"\nrule-providers:\n  local: {type: file, path: rules.yaml, behavior: domain}\n")
	write := func(dir, name, data string) {
		t.Helper()
		if err := os.WriteFile(filepath.Join(dir, name), []byte(data), 0600); err != nil {
			t.Fatal(err)
		}
	}
	check := func(name, data string) {
		t.Helper()
		got, err := os.ReadFile(filepath.Join(cmd.Runtime, name))
		if err != nil || string(got) != data {
			t.Errorf("unexpected snapshot: %s", name)
		}
	}
	prepare := func() {
		t.Helper()
		if run(cmd)["error"] != nil {
			t.Fatal("preparation failed")
		}
	}
	unmanaged := "local-" + strings.Repeat("a", 64)
	write(cmd.Runtime, unmanaged, "other")
	write(cmd.Runtime, "cache.db", "cache")
	write(cmd.Directory, "rules.yaml", "payload: [example.test]")
	write(cmd.Directory, "geoip.db", "fallback")
	write(cmd.Directory, "Country.mmdb", "preferred")
	write(cmd.Directory, "geosite.dat", "old")
	write(cmd.Directory, "ASN.mmdb", "asn")
	prepare()
	check("Country.mmdb", "preferred")
	site := filepath.Join(cmd.Directory, "geosite.dat")
	info, err := os.Stat(site)
	if err != nil {
		t.Fatal(err)
	}
	write(cmd.Directory, "geosite.dat", "new")
	if os.Chtimes(site, info.ModTime(), info.ModTime()) != nil ||
		os.Remove(filepath.Join(cmd.Directory, "Country.mmdb")) != nil {
		t.Fatal("fixture update failed")
	}
	prepare()
	check("GeoSite.dat", "new")
	check("Country.mmdb", "fallback")
	write(cmd.Runtime, "ASN.mmdb", "download")
	write(cmd.Directory, "config.yaml", profileSample)
	if os.Rename(site, site+".off") != nil || os.Remove(filepath.Join(cmd.Directory, "ASN.mmdb")) != nil {
		t.Fatal("fixture removal failed")
	}
	prepare()
	for _, name := range []string{"GeoSite.dat", fmt.Sprintf("local-%x", sha256.Sum256([]byte("rules.yaml")))} {
		if _, err := os.Lstat(filepath.Join(cmd.Runtime, name)); !os.IsNotExist(err) {
			t.Errorf("stale snapshot: %s", name)
		}
	}
	check("ASN.mmdb", "download")
	check(unmanaged, "other")
	check("cache.db", "cache")
}

func TestConcordGeoFailure(t *testing.T) {
	cmd := concordInput(t, profileSample)
	source := filepath.Join(cmd.Directory, "ASN.mmdb")
	target := filepath.Join(cmd.Runtime, "ASN.mmdb")
	if os.WriteFile(source, []byte("old"), 0600) != nil || run(cmd)["error"] != nil ||
		os.WriteFile(source, []byte("changed"), 0600) != nil ||
		os.Symlink(source, filepath.Join(cmd.Directory, "GeoSite.dat")) != nil {
		t.Fatal("fixture failed")
	}
	if run(cmd)["error"] != "concord_geo_file" {
		t.Fatal("accepted source link")
	}
	if b, err := os.ReadFile(target); err != nil || string(b) != "old" {
		t.Error("partial update on failure")
	}
	if os.Remove(filepath.Join(cmd.Directory, "GeoSite.dat")) != nil ||
		os.Remove(target) != nil || os.Symlink(source, target) != nil ||
		run(cmd)["error"] != "concord_snapshot" {
		t.Fatal("accepted destination link")
	}
}

func TestConcordGeoCache(t *testing.T) {
	cmd := concordInput(t, profileSample)
	source := filepath.Join(cmd.Directory, "GeoSite.dat")
	target := filepath.Join(cmd.Runtime, "GeoSite.dat")
	if os.WriteFile(target, []byte("download"), 0600) != nil ||
		os.WriteFile(source, []byte("profile"), 0600) != nil || run(cmd)["error"] != nil {
		t.Fatal("fixture failed")
	}
	if b, err := os.ReadFile(target); err != nil || string(b) != "profile" {
		t.Fatal("profile did not take precedence")
	}
	if os.Remove(source) != nil || run(cmd)["error"] != nil {
		t.Fatal("cleanup failed")
	}
	if b, err := os.ReadFile(target); err != nil || string(b) != "download" {
		t.Fatal("lost core download")
	}
}

func TestAndroidGeoSource(t *testing.T) {
	for source, prefix := range map[string]string{
		"github": "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/",
		"mirror": "https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@release/",
		"jsd-cf": "https://testingcf.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@release/",
		"manual": "",
	} {
		root := mapping()
		setField(root, "geox-url", scalar("ignored"))
		if androidGeoSource(root, source) != nil || fieldValue(root, "geo-auto-update") != "false" {
			t.Fatal(source)
		}
		if !globalGeoPointer.MatchString("1:" + source) {
			t.Fatal("unsupported database source marker", source)
		}
		for key, file := range map[string]string{"mmdb": "geoip.metadb", "geosite": "geosite.dat", "asn": "GeoLite2-ASN.mmdb"} {
			url := fieldValue(overrideChild(root, "geox-url"), key)
			if source == "manual" && url != "" || source != "manual" && url != prefix+file {
				t.Fatal(source, key)
			}
		}
	}
	if androidGeoSource(mapping(), "other") == nil || !globalGeoPointer.MatchString("0:manual") {
		t.Fatal("source validation")
	}
}

func TestConcordGlobalGeo(t *testing.T) {
	for _, name := range []string{"GeoSite.dat", "GEOSITE.DAT"} {
		t.Run(name, func(t *testing.T) {
			cmd := concordInput(t, profileSample)
			cmd.ResourceDirectory = filepath.Join(filepath.Dir(filepath.Dir(cmd.Runtime)), "global-geo")
			target := filepath.Join(cmd.Runtime, name)
			marker := filepath.Join(cmd.ResourceDirectory, "GeoSite.dat.current")
			manual := filepath.Join(cmd.Directory, "geosite.dat")
			write := func(path, data string) {
				t.Helper()
				if err := os.WriteFile(path, []byte(data), 0600); err != nil {
					t.Fatal(err)
				}
			}
			check := func(want string) {
				t.Helper()
				if result := run(cmd); result["error"] != nil {
					t.Fatal(result["error"])
				}
				if data, err := os.ReadFile(target); err != nil || string(data) != want {
					t.Fatalf("wrong database for %s", want)
				}
			}
			write(target, "download")
			check("download")
			if err := os.Mkdir(cmd.ResourceDirectory, 0700); err != nil {
				t.Fatal(err)
			}
			write(filepath.Join(cmd.ResourceDirectory, "0-GeoSite.dat"), "first")
			check("download") // uncommitted slot
			write(marker, "0:github")
			check("first")
			write(manual, "manual")
			write(filepath.Join(cmd.ResourceDirectory, "1-GeoSite.dat"), "second")
			write(marker, "1:mirror")
			check("manual")
			if err := os.Remove(manual); err != nil {
				t.Fatal(err)
			}
			check("second")
			check("second")
			if err := os.Remove(marker); err != nil {
				t.Fatal(err)
			}
			check("download")
		})
	}
}

func TestConcordGlobalGeoPaths(t *testing.T) {
	cmd := concordInput(t, profileSample)
	cmd.ResourceDirectory = cmd.Directory
	reject := func() {
		t.Helper()
		if run(cmd)["error"] != "concord_geo_file" {
			t.Fatal("accepted unsafe database source")
		}
	}
	reject()
	dir := filepath.Join(filepath.Dir(filepath.Dir(cmd.Runtime)), "global-geo")
	cmd.ResourceDirectory = dir
	if err := os.Symlink(cmd.Directory, dir); err != nil {
		t.Fatal(err)
	}
	reject()
	if os.Remove(dir) != nil || os.Mkdir(dir, 0700) != nil {
		t.Fatal("fixture failed")
	}
	marker := filepath.Join(dir, "ASN.mmdb.current")
	slot := filepath.Join(dir, "0-ASN.mmdb")
	for _, value := range []string{"0:../other", "2:github", "0:githubx", "0:github"} {
		if err := os.WriteFile(marker, []byte(value), 0600); err != nil {
			t.Fatal(err)
		}
		if result := run(cmd); result["error"] != nil {
			t.Fatal("incomplete global metadata blocked fallback", result["error"])
		}
		if _, err := os.Lstat(filepath.Join(cmd.Runtime, "ASN.mmdb")); !os.IsNotExist(err) {
			t.Fatal("accepted an incomplete global entry")
		}
	}
	if err := os.Symlink(filepath.Join(cmd.Directory, "config.yaml"), slot); err != nil {
		t.Fatal(err)
	}
	reject()
	if os.Remove(marker) != nil || os.Symlink(slot, marker) != nil {
		t.Fatal("fixture failed")
	}
	reject()
}

func TestConcordRefreshWhileOverridden(t *testing.T) {
	cmd := concordInput(t, profileSample)
	target := filepath.Join(cmd.Runtime, "Country.mmdb")
	source := filepath.Join(cmd.Directory, "Country.mmdb")
	write := func(name, value string) {
		if err := os.WriteFile(name, []byte(value), 0600); err != nil {
			t.Fatal(err)
		}
	}
	check := func(want string) {
		t.Helper()
		if result := run(cmd); result["error"] != nil {
			t.Fatal(result["error"])
		}
		if b, err := os.ReadFile(target); err != nil || string(b) != want {
			t.Fatal("wrong active database")
		}
	}
	write(target, "first download")
	write(source, "manual")
	check("manual")
	write(target, "new download")
	// Model an interruption between publishing the intent to replace
	// the backup and moving the newly downloaded database.
	marker := filepath.Join(cmd.Runtime, ".kakushi-snapshots-v1")
	data, err := os.ReadFile(marker)
	var records map[string]concordRecord
	if err != nil || json.Unmarshal(data, &records) != nil {
		t.Fatal("missing initial journal")
	}
	record := records["Country.mmdb"]
	record.PreviousCache = record.Cache
	info, err := os.Stat(target)
	if err != nil {
		t.Fatal(err)
	}
	record.Cache, err = concordDigest(target, info)
	if err != nil {
		t.Fatal(err)
	}
	records["Country.mmdb"] = record
	data, err = json.Marshal(records)
	if err != nil {
		t.Fatal(err)
	}
	write(marker, string(data))
	check("manual")
	check("manual")
	if err := os.Remove(source); err != nil {
		t.Fatal(err)
	}
	check("new download")
}

func TestConcordGeoInterruptedBackup(t *testing.T) {
	for _, phase := range []string{"link-denied", "moved", "moved-then-import-removed", "changed-backup"} {
		t.Run(phase, func(t *testing.T) {
			cmd := concordInput(t, profileSample)
			name := "ASN.mmdb"
			target := filepath.Join(cmd.Runtime, name)
			cache := filepath.Join(cmd.Runtime, ".kakushi-original-"+name)
			source := filepath.Join(cmd.Directory, name)
			write := func(path, text string) {
				if err := os.WriteFile(path, []byte(text), 0600); err != nil {
					t.Fatal(err)
				}
			}
			write(target, "download")
			write(source, "import")
			info, err := os.Stat(target)
			if err != nil {
				t.Fatal(err)
			}
			digest, err := concordDigest(target, info)
			if err != nil {
				t.Fatal(err)
			}
			// A failed 0.7.8 link leaves the intent, but no hidden backup.
			data, err := json.Marshal(map[string]concordRecord{name: {Next: "stale", Cache: digest}})
			if err != nil {
				t.Fatal(err)
			}
			write(filepath.Join(cmd.Runtime, ".kakushi-snapshots-v1"), string(data))
			if phase != "link-denied" {
				if err := os.Rename(target, cache); err != nil {
					t.Fatal(err)
				}
			}
			if phase == "changed-backup" {
				write(cache, "changed")
				if run(cmd)["error"] != "concord_snapshot" {
					t.Fatal("accepted modified backup")
				}
				return
			}
			if phase != "moved-then-import-removed" {
				for range 2 {
					if run(cmd)["error"] != nil {
						t.Fatal("could not resume")
					}
					if b, err := os.ReadFile(target); err != nil || string(b) != "import" {
						t.Fatal("missing override")
					}
				}
			}
			if os.Remove(source) != nil || run(cmd)["error"] != nil {
				t.Fatal("could not restore")
			}
			restored, err := os.Stat(target)
			if err != nil || !os.SameFile(info, restored) {
				t.Fatal("lost original download")
			}
		})
	}
}

func TestConcordSnapshotMarker(t *testing.T) {
	cmd := concordInput(t, profileSample)
	source := filepath.Join(cmd.Directory, "GeoSite.dat")
	target := filepath.Join(cmd.Runtime, "GeoSite.dat")
	marker := filepath.Join(cmd.Runtime, ".kakushi-snapshots-v1")
	if os.WriteFile(source, []byte("site"), 0600) != nil ||
		os.Symlink(source, marker) != nil || run(cmd)["error"] != "concord_snapshot" {
		t.Fatal("accepted marker link")
	}
	if _, err := os.Lstat(target); !os.IsNotExist(err) {
		t.Fatal("published before saving ownership")
	}
	if os.Remove(marker) != nil || os.WriteFile(marker, []byte(`{"../other":{}}`), 0600) != nil ||
		run(cmd)["error"] != "concord_snapshot" {
		t.Fatal("accepted out-of-scope marker")
	}
	if os.Remove(marker) != nil || run(cmd)["error"] != nil || os.Rename(source, target) != nil {
		t.Fatal("fixture failed")
	}
	// A replacement with the same bytes is no longer our snapshot.
	if run(cmd)["error"] != nil || run(cmd)["error"] != nil {
		t.Fatal("reconciliation failed")
	}
	if b, err := os.ReadFile(target); err != nil || string(b) != "site" {
		t.Fatal("removed replacement")
	}
}

func TestConcordRejectsUnsafeOverrides(t *testing.T) {
	for _, patch := range []string{"dns: {listen: ':1234'}", "allow-lan: true", "mixed-port: 5555"} {
		cmd := concordInput(t, profileSample)
		cmd.Args = map[string]any{"yaml": patch}
		if run(cmd)["error"] == nil {
			t.Fatal("override crossed policy boundary")
		}
	}
	if run(concordInput(t, "-----BEGIN AGE ENCRYPTED FILE-----\n"))["error"] != "concord_encrypted" {
		t.Fatal("encrypted profile must not be staged as plaintext")
	}
}

func TestConcordReportsOnlyEffectiveFakeIPRoutes(t *testing.T) {
	for _, test := range []struct {
		mode       string
		ipv6, dns6 bool
		expected   []string
	}{
		{"fake-ip", true, true, []string{"10.77.0.0/16", "fc00::/18"}},
		{"fake-ip", true, false, []string{"10.77.0.0/16"}},
		{"fake-ip", false, true, []string{"10.77.0.0/16"}},
		{"redir-host", true, true, []string{}},
	} {
		cmd := concordInput(t, fmt.Sprintf(`
ipv6: %t
dns:
  ipv6: %t
  enhanced-mode: %s
  fake-ip-range: 10.77.0.1/16
  fake-ip-range6: 'fc00::1/18'
rules: ['MATCH,REJECT']
`, test.ipv6, test.dns6, test.mode))
		summary := run(cmd)
		got, ok := summary["fakeIpRoutes"].([]string)
		if !ok || got == nil || !slices.Equal(got, test.expected) {
			t.Fatalf("wanted %v, got %v (error=%v)", test.expected, got, summary["error"])
		}
		cmd.Action = "preview"
		if _, disclosed := run(cmd)["fakeIpRoutes"]; disclosed {
			t.Fatal("only the service needs pool addresses")
		}
	}
}
