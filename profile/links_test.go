package main

import (
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

func TestNodeProtocols(t *testing.T) {
	var id [16]byte
	if _, err := rand.Read(id[:]); err != nil {
		t.Fatal(err)
	}
	uuid := fmt.Sprintf("%x-%x-%x-%x-%x", id[:4], id[4:6], id[6:8], id[8:10], id[10:])
	secret := base64.RawURLEncoding.EncodeToString(id[:])
	user := base64.RawURLEncoding.EncodeToString([]byte("aes-128-gcm:" + secret))
	input := []string{
		"ss://" + user + "@a.invalid:443",
		"vless://" + uuid + "@a.invalid:443?security=tls",
		"vmess://" + uuid + "@b.invalid:443?security=tls",
		"trojan://" + secret + "@c.invalid:443",
		"hy2://" + secret + "@d.invalid",
		"tuic://" + uuid + ":" + secret + "@e.invalid:443",
		"anytls://" + secret + "@f.invalid:443",
	}
	result, _ := linkFixture(t, strings.Join(input, "\n"), false)
	if result["count"] != len(input) {
		t.Fatal("protocol conversion failed", result["line"])
	}
}

func TestNaiveLinksAndSubscriptions(t *testing.T) {
	user, pass, pin := linkRandom(t, 8), linkRandom(t, 12), linkRandom(t, 32)
	h2 := "naive+https://" + user + ":" + pass + "%40%2B@n.invalid?backend=rust&sni=s.invalid&fingerprint=" + pin +
		"&extra-headers=" + url.QueryEscape("X-Test: one:two\r\nY-Test: three") + "&insecure-concurrency=2#H2"
	h3 := "naive+quic://[2001:db8::1]:8443?udp=true&udp-over-tcp=1&udp-over-tcp-version=2#H3"
	p := linkProxy(t, h2)
	if p["type"] != "naive" || p["quic"] != false || p["port"] != float64(443) || p["name"] != "H2" ||
		p["sni"] != "s.invalid" || p["fingerprint"] != pin || p["username"] != user || p["password"] != pass+"@+" ||
		p["headers"].(map[string]any)["X-Test"] != "one:two" || p["insecure-concurrency"] != float64(2) ||
		p["udp"] != nil || p["skip-cert-verify"] != nil {
		t.Fatal("Naive H2 options changed")
	}
	p = linkProxy(t, h3)
	if p["type"] != "naive" || p["quic"] != true || p["port"] != float64(8443) || p["server"] != "2001:db8::1" ||
		p["udp"] != true || p["udp-over-tcp"] != true || p["udp-over-tcp-version"] != float64(2) {
		t.Fatal("Naive H3/UoT options changed")
	}
	input := h2 + "\nsocks5://s.invalid:1080#other\n" + h3
	for _, text := range []string{input, base64.RawURLEncoding.EncodeToString([]byte(input))} {
		res, source := linkFixture(t, text, true)
		if res["count"] != 3 || len(res) != 1 {
			t.Fatal("mixed subscription not staged")
		}
		cmd := concordInput(t, source)
		group := overrideChild(workDocument(t, cmd), "proxy-groups").Content[0]
		assertItems(t, group, "proxies", "other")
		cmd.Kernel = "kakusu"
		group = overrideChild(workDocument(t, cmd), "proxy-groups").Content[0]
		assertItems(t, group, "proxies", "H2", "other", "H3")
	}
}

func TestNaiveLinkFailuresLeaveStagingIntact(t *testing.T) {
	for _, query := range []string{
		"backend=%zz", "backend=", "backend=rust&backend=chromium", "sni=x.invalid&sni=y.invalid",
		"udp-over-tcp=invalid", "udp-over-tcp-version=3", "extra-headers=X-A:1%0D%0Ax-a:2",
		"extra-headers=X-A:1%0AX-B:2", "extra-headers=%3A1", "insecure-concurrency=bad",
		"fingerprint=bad", "security=none", "pbk=bad", "udp-proxy=DIRECT", "dialer-proxy=other",
	} {
		text := "socks5://ok.invalid:1080\nnaive+https://n.invalid?" + query
		r, after := linkFixture(t, text, true)
		if r["error"] != "links" || r["line"] != 2 || len(r) != 2 || text != after {
			t.Fatal("malformed Naive URI skipped or partially applied")
		}
	}
}

func linkFixture(t *testing.T, text string, subscription bool) (response, string) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "incoming")
	if err := os.WriteFile(path, []byte(text), 0600); err != nil {
		t.Fatal(err)
	}
	result := convertLinks(command{Directory: path, Subscription: subscription})
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	return result, string(data)
}

func TestShareLinks(t *testing.T) {
	const input = "socks5://a.invalid:1080#DIRECT\r\nsocks5://b.invalid:1080#DIRECT\n" +
		"socks5://a.invalid:1080#DIRECT\nsocks5://c.invalid:1080#Proxy\nsocks5://d.invalid:1080#DIRECT%20(2)"
	encoded := base64.StdEncoding.EncodeToString([]byte(input))
	for _, text := range []string{input, encoded, encoded[:36] + "\r\n" + encoded[36:],
		base64.RawURLEncoding.EncodeToString([]byte(input))} {
		result, data := linkFixture(t, text, true)
		var config struct {
			Proxies []struct{ Name string }
			Groups  []struct {
				Type    string
				Proxies []string
			} `json:"proxy-groups"`
			Rules []string
		}
		if result["count"] != 4 || json.Unmarshal([]byte(data), &config) != nil ||
			len(config.Proxies) != 4 || len(config.Groups) != 1 || config.Groups[0].Type != "select" ||
			len(config.Groups[0].Proxies) != 4 || len(config.Rules) != 1 || config.Rules[0] != "MATCH,Proxy" {
			t.Fatal("invalid profile")
		}
		used := map[string]bool{"DIRECT": true, "Proxy": true}
		for i, p := range config.Proxies {
			if used[p.Name] || config.Groups[0].Proxies[i] != p.Name {
				t.Fatal("duplicate or mismatched node")
			}
			used[p.Name] = true
		}
	}
}

func TestLinkErrors(t *testing.T) {
	for _, line := range []string{"https://x.invalid", "http://x.invalid", "broken", "vless://x.invalid",
		"vmess://bad!", "trojan://x.invalid:443", "socks://x.invalid:65536", "vless://x.invalid:443?type=ws&ed=bad"} {
		input := "socks5://a.invalid:1080\n" + line
		result, data := linkFixture(t, input, false)
		if result["line"] != 2 || result["error"] != "links" || data != input || len(result) != 2 {
			t.Fatal("invalid line was skipped or persisted")
		}
	}
	for _, input := range []string{"# comment\nproxies: []", "proxy-providers:\n  a:\n    url: https://x.invalid", "-----BEGIN AGE ENCRYPTED FILE-----"} {
		result, data := linkFixture(t, input, true)
		if len(result) != 0 || data != input {
			t.Fatal("modified existing profile")
		}
	}
}

func TestShareOptions(t *testing.T) {
	var id [16]byte
	if _, err := rand.Read(id[:]); err != nil {
		t.Fatal(err)
	}
	secret := base64.RawURLEncoding.EncodeToString(id[:])
	encode := func(s string) string { return base64.RawURLEncoding.EncodeToString([]byte(s)) }
	vm := encode(`{"ps":"west","add":"vm.invalid","port":"8443","id":"` + secret + `","aid":0,"net":"ws","path":"/stream","host":"example.test","tls":"tls","sni":"server.test"}`)
	for _, tc := range []struct {
		input, kind, key string
		want             any
	}{
		{"vmess://" + vm, "vmess", "servername", "server.test"},
		{"vmess://" + vm, "vmess", "network", "ws"},
		{"ss://" + encode("aes-128-gcm:"+secret+"@a.invalid:8080") + "#edge", "ss", "name", "edge"},
		{"ss://" + encode("aes-128-gcm:"+secret) + "@a.invalid:8080/?plugin=obfs-local%3Bobfs%3Dhttp", "ss", "plugin", "obfs"},
		{"ssr://" + encode("b.invalid:443:origin:aes-256-cfb:plain:"+encode(secret)+"/?remarks="+encode("east")), "ssr", "name", "east"},
		{"socks5h://" + encode("name:"+secret) + "@[2001:db8::1]:1080", "socks5", "server", "2001:db8::1"},
		{"vless://" + secret + "@v.invalid:443?security=reality&pbk=" + linkPublicKey(t) + "&type=grpc&serviceName=api", "vless", "tls", true},
		{"hy2://" + secret + "@c.invalid:443,450-456/?sni=example.test", "hysteria2", "ports", "443,450-456"},
		{"hysteria://d.invalid:443?auth=" + secret + "&upmbps=10&downmbps=15", "hysteria", "up", "10"},
		{"anytls://" + secret + "@e.invalid:443?insecure=1", "anytls", "skip-cert-verify", true},
		{"tuic://" + secret + "@f.invalid:443?congestion_control=bbr", "tuic", "congestion-controller", "bbr"},
		{"trojan://" + secret + "@g.invalid:443?type=ws&path=%2Ftest&dialer-proxy=ignored", "trojan", "network", "ws"},
	} {
		r, data := linkFixture(t, tc.input, false)
		var doc struct{ Proxies []map[string]any }
		if r["count"] != 1 || json.Unmarshal([]byte(data), &doc) != nil || len(doc.Proxies) != 1 {
			t.Fatal("link parse", tc.kind, tc.key)
		}
		p := doc.Proxies[0]
		if p["type"] != tc.kind || p[tc.key] != tc.want || p["dialer-proxy"] != nil || strings.Contains(p["name"].(string), secret) {
			t.Fatal("link options", tc.kind, tc.key)
		}
	}
}

func linkPublicKey(t *testing.T) string {
	t.Helper()
	k, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal("test key generation failed")
	}
	return base64.RawURLEncoding.EncodeToString(k.PublicKey().Bytes())
}

func linkRandom(t *testing.T, size int) string {
	t.Helper()
	b := make([]byte, size)
	if _, err := rand.Read(b); err != nil {
		t.Fatal("test data generation failed")
	}
	return hex.EncodeToString(b)
}

func linkProxy(t *testing.T, input string) map[string]any {
	t.Helper()
	r, data := linkFixture(t, input, false)
	var doc struct{ Proxies []map[string]any }
	if r["count"] != 1 || json.Unmarshal([]byte(data), &doc) != nil || len(doc.Proxies) != 1 {
		t.Fatal("expected one converted proxy")
	}
	return doc.Proxies[0]
}

func TestLinkAuthentication(t *testing.T) {
	user, pass := linkRandom(t, 12), linkRandom(t, 18)
	pair := user + ":" + pass
	for _, c := range []struct{ scheme, auth, want string }{
		{"anytls", pair, pass}, {"anytls", user, user}, {"hy2", pair, pair}, {"trojan", user, user},
		{"hy2", pair + "%40%3A", pair + "@:"},
		{"hy2", user + "%3A" + pass + "%252F+%2B", pair + "%2F++"},
		{"anytls", user + ":" + pass + "%3A%40%2B", pass + ":@+"}, {"trojan", pass + "%3A%40%2B", pass + ":@+"},
		{"tuic", pair, pass},
	} {
		p := linkProxy(t, c.scheme+"://"+c.auth+"@a.invalid:443")
		if p["password"] != c.want {
			t.Fatal("credential changed", c.scheme)
		}
	}
	pin := linkRandom(t, 32)
	parts := make([]string, 0, 32)
	for i := 0; i < len(pin); i += 2 {
		parts = append(parts, pin[i:i+2])
	}
	formatted := strings.Join(parts, ":")
	p := linkProxy(t, "anytls://"+user+"@a.invalid:443?hpkp="+formatted+"&insecure=1")
	if p["fingerprint"] != formatted {
		t.Fatal("formatted pin changed")
	}
	vm := `{"add":"a.invalid","port":443,"id":"` + user + `","tls":"tls","security":"auto","pcs":"` + pin + `","allowInsecure":true}`
	p = linkProxy(t, "vmess://"+base64.StdEncoding.EncodeToString([]byte(vm)))
	if p["fingerprint"] != pin || p["client-fingerprint"] != "chrome" || p["skip-cert-verify"] != true {
		t.Fatal("VMess JSON pin lost")
	}
	for _, c := range []struct{ scheme, query string }{
		{"anytls", "hpkp="}, {"hy2", "pinSHA256="}, {"trojan", "pcs="}, {"vless", "security=tls&pcs="}, {"vmess", "security=tls&pcs="},
	} {
		p := linkProxy(t, c.scheme+"://"+user+"@a.invalid:443?insecure=1&"+c.query+pin)
		if p["fingerprint"] != pin || p["skip-cert-verify"] != true {
			t.Fatal("certificate pin lost", c.scheme)
		}
		if (c.scheme == "trojan" || c.scheme == "vless" || c.scheme == "vmess") && p["client-fingerprint"] != "chrome" {
			t.Fatal("client fingerprint", c.scheme)
		}
	}
}

func TestVlessEncodedAuthority(t *testing.T) {
	id := linkRandom(t, 16)
	encode := func(s string) string { return base64.RawURLEncoding.EncodeToString([]byte(s)) }
	for _, test := range []struct{ address, host string }{
		{"node.invalid:443", "node.invalid"}, {"localhost:443", "localhost"},
		{"[2001:db8::2]:443", "2001:db8::2"}, {encode("a.invalid") + ":443", "a.invalid"},
		{encode("b.invalid:443"), "b.invalid"}, {encode("[2001:db8::1]:443"), "2001:db8::1"},
	} {
		p := linkProxy(t, "vless://"+id+"@"+test.address+"?security=tls")
		if p["server"] != test.host || p["port"] != float64(443) || p["uuid"] != id {
			t.Fatal("incorrect authority")
		}
	}
	for _, bad := range []string{"user@host.invalid:443", "a.invalid:443/path", "a.invalid:0", "a..invalid:443"} {
		if r, _ := linkFixture(t, "vless://"+id+"@"+encode(bad), false); r["error"] != "links" {
			t.Fatal("invalid encoded authority accepted")
		}
	}
}

func TestTuicDisablingSniCannotSilentlyDisableVerification(t *testing.T) {
	addr := "tuic://" + linkRandom(t, 16) + "@a.invalid:443?disable_sni=1"
	for _, extra := range []string{"", "&allow-insecure=false", "&insecure=0"} {
		if r, data := linkFixture(t, addr+extra, true); r["error"] != "links" || data != addr+extra {
			t.Fatal("unexpected loss of TUIC identity verification")
		}
	}
	pin := linkRandom(t, 32)
	p := linkProxy(t, addr+"&pcs="+pin)
	if p["fingerprint"] != pin || p["disable-sni"] != true || p["skip-cert-verify"] != nil {
		t.Fatal("lost TUIC certificate pin")
	}
}

func TestLinkReality(t *testing.T) {
	id, key, sid := linkRandom(t, 16), linkPublicKey(t), linkRandom(t, 8)
	for _, scheme := range []string{"vless", "vmess"} {
		for _, security := range []string{"tls", "reality"} {
			p := linkProxy(t, scheme+"://"+id+"@a.invalid:443?security="+security+"&pbk="+key+"&sid="+sid+"&support-x25519mlkem768=1")
			o, _ := p["reality-opts"].(map[string]any)
			if p["tls"] != true || p["client-fingerprint"] != "chrome" || o["public-key"] != key || o["short-id"] != sid || o["support-x25519mlkem768"] != true || p["uuid"] != id {
				t.Fatal("REALITY mismatch", scheme, security)
			}
		}
	}
	vm := `{"add":"a.invalid","port":443,"id":"` + id + `","tls":"tls","pbk":"` + key + `","sid":"` + sid + `","fp":"firefox","support-x25519mlkem768":false,"net":"ws","path":"/a?ed=128"}`
	p := linkProxy(t, "vmess://"+base64.StdEncoding.EncodeToString([]byte(vm)))
	o, _ := p["reality-opts"].(map[string]any)
	ws, _ := p["ws-opts"].(map[string]any)
	if p["uuid"] != id || p["client-fingerprint"] != "firefox" || o["public-key"] != key || o["short-id"] != sid || o["support-x25519mlkem768"] != false || p["xudp"] != true || ws["path"] != "/a" || ws["max-early-data"] != float64(128) {
		t.Fatal("VMess JSON identity or transport lost")
	}
}

func TestLinkRejectIdentityLoss(t *testing.T) {
	id, key, pin := linkRandom(t, 16), linkPublicKey(t), linkRandom(t, 32)
	addr := id + "@a.invalid:443?"
	v := "vless://" + addr
	a := "anytls://" + addr + "insecure=1&"
	ss := "ss://" + base64.RawURLEncoding.EncodeToString([]byte("aes-128-gcm:"+id)) + "@a.invalid:443?"
	bad := []string{
		a + "hpkp=" + pin + "&pcs=" + linkRandom(t, 32), a + "hpkp=" + pin + "&hpkp=", a + "hpkp=" + pin[:62], a + "pinSHA512=" + pin,
		a + "allowInsecure=false", a + "pbk=" + key, a + "security=reality", ss + "hpkp=" + pin,
		a + "peerCertSHA256=" + pin, a + "tlsPin=" + pin, a + "password=" + linkRandom(t, 12),
		v + "security=tls&pbk=&insecure=1", v + "security=tls&pbk=" + key + "&pcs=" + pin,
		v + "security=tls&sni=a.invalid&peer=b.invalid", v + "security=tls&support-x25519mlkem768=1",
		v + "security=tls&type=xhttp&extra=" + url.QueryEscape(`{"downloadSettings":{"security":"reality"}}`),
		v + "security=reality", v + "security=none&pbk=" + key, v + "security=tls&sid=aa", v + "security=tls&pbk=" + key[:42],
		v + "security=tls&pbk=" + key + "&sid=abc", v + "security=tls&pbk=" + key + "&sid=" + linkRandom(t, 9),
		v + "security=tls&pbk=" + key + "&fp=none", v + "security=tls&pbk=" + key + "&support-x25519mlkem768=maybe",
		v + "security=tls&pbk=" + key + "&fp=unknown", v + "security=tls&security=none", v + "pcs=" + pin,
		v + "security=tls&realitySettings=unsupported", v + "security=tls&pbk=" + key + "&pbk=" + linkPublicKey(t),
		"trojan://" + addr + "pcs=" + pin + "&pinSHA256=" + linkRandom(t, 32), "vmess://" + addr + "security=reality&pbk=",
		ss + "plugin=restls", ss + "plugin=obfs-local%3Bobfs%3Dunsupported", ss + "plugin=v2ray-plugin%3Bmode%3Dquic",
		"hysteria://" + addr + "up=10", "hysteria://" + addr + "downmbps=10",
	}
	for _, fields := range []string{`"security":"reality"`, `"pcs":"` + pin + `","pcs":""`, `"pbk":[]`, `"pinSHA512":"` + pin + `"`} {
		vm := `{"add":"a.invalid","port":443,"id":"` + id + `","tls":"tls",` + fields + `}`
		bad = append(bad, "vmess://"+base64.StdEncoding.EncodeToString([]byte(vm)))
	}
	for i, input := range bad {
		text := "socks5://a.invalid:1080\n" + input
		r, data := linkFixture(t, text, true)
		if r["error"] != "links" || r["line"] != 2 || len(r) != 2 || data != text {
			t.Fatalf("unsafe import at case %d", i)
		}
	}
}

func TestLinkTransportFields(t *testing.T) {
	id := linkRandom(t, 16)
	addr := id + "@a.invalid:443?"
	for _, scheme := range []string{"vmess", "vless"} {
		base := scheme + "://" + addr
		p := linkProxy(t, base+"type=tcp&headerType=http&method=POST&path=%2Fa")
		http, _ := p["http-opts"].(map[string]any)
		if p["xudp"] != true || p["network"] != "http" || http["method"] != "POST" {
			t.Fatal("HTTP disguise")
		}
		p = linkProxy(t, base+"type=http&packetEncoding=packet")
		if p["packet-addr"] != true || p["xudp"] == true || p["network"] != "h2" || p["h2-opts"] == nil {
			t.Fatal("H2 or packet address")
		}
		p = linkProxy(t, base+"type=xhttp&mode=auto&path=%2Fstream&host=a.invalid&packetEncoding=none&extra="+url.QueryEscape(`{"noGRPCHeader":true,"xPaddingBytes":"100-200","xmux":{"maxConnections":3,"maxConcurrency":"4-6","hKeepAlivePeriod":30}}`))
		x, _ := p["xhttp-opts"].(map[string]any)
		reuse, _ := x["reuse-settings"].(map[string]any)
		if reuse["max-connections"] != "3" || reuse["max-concurrency"] != "4-6" || reuse["h-keep-alive-period"] != float64(30) {
			t.Fatal("XHTTP connection reuse fields")
		}
		if p["xudp"] == true || p["packet-addr"] == true || x["mode"] != "auto" || x["host"] != "a.invalid" || x["path"] != "/stream" || x["no-grpc-header"] != true || x["x-padding-bytes"] != "100-200" {
			t.Fatal("XHTTP fields")
		}
	}
	ss := "ss://" + base64.RawURLEncoding.EncodeToString([]byte("aes-128-gcm:"+id)) + "@a.invalid:443?"
	for _, field := range []string{"uot=1", "udp-over-tcp=true"} {
		p := linkProxy(t, ss+field+"&plugin="+url.QueryEscape("v2ray-plugin;obfs=websocket;obfs-host=a.invalid;tls"))
		o, _ := p["plugin-opts"].(map[string]any)
		if p["udp-over-tcp"] != true || o["mode"] != "websocket" || o["host"] != "a.invalid" || o["tls"] != true || p["password"] != id {
			t.Fatal("SS plugin options")
		}
	}
	for _, plugin := range []string{"simple-obfs;mode=tls;host=a.invalid", "obfs-local;obfs=tls;obfs-host=a.invalid"} {
		p := linkProxy(t, ss+"plugin="+url.QueryEscape(plugin))
		o, _ := p["plugin-opts"].(map[string]any)
		if p["plugin"] != "obfs" || o["mode"] != "tls" || o["host"] != "a.invalid" {
			t.Fatal("obfs parameters lost")
		}
	}
	p := linkProxy(t, "tuic://"+addr+"disable_sni=1&insecure=1")
	if p["disable-sni"] != true || p["skip-cert-verify"] != true || p["token"] != id {
		t.Fatal("TUIC SNI or token")
	}
	p = linkProxy(t, "hysteria://a.invalid:443?up=2&down=5&auth="+id)
	if p["up"] != "2" || p["down"] != "5" || p["auth-str"] != id {
		t.Fatal("Hysteria fields")
	}
	encode := func(s string) string { return base64.StdEncoding.EncodeToString([]byte(s)) }
	label := "aa>" + id
	p = linkProxy(t, "ssr://"+encode("a.invalid:443:origin:aes-256-cfb:plain:"+encode(id)+"/?remarks="+encode(label)))
	if p["name"] != label || p["password"] != id {
		t.Fatal("SSR base64 changed")
	}
}

func TestLinkConcordCheck(t *testing.T) {
	bin := os.Getenv("KAKUSHI_CONCORD_CHECK")
	if bin == "" {
		return
	}
	bin, err := filepath.Abs(bin)
	if err != nil {
		t.Fatal("test binary path")
	}
	u := linkRandom(t, 16)
	id := u[:8] + "-" + u[8:12] + "-" + u[12:16] + "-" + u[16:20] + "-" + u[20:]
	key, pin := linkPublicKey(t), linkRandom(t, 32)
	links := []string{
		"vless://" + id + "@a.invalid:443?security=tls&pbk=" + key + "&sni=a.invalid&sid=" + linkRandom(t, 4),
		"vmess://" + id + "@b.invalid:443?security=reality&pbk=" + key + "&sni=b.invalid",
		"trojan://" + u + "@c.invalid:443?pcs=" + pin,
		"anytls://" + u + ":" + linkRandom(t, 16) + "@d.invalid:443?hpkp=" + pin + "&insecure=1",
		"hy2://" + u + "@e.invalid:443?pinSHA256=" + pin,
	}
	r, data := linkFixture(t, strings.Join(links, "\n"), false)
	dir := t.TempDir()
	if r["count"] != len(links) || os.WriteFile(filepath.Join(dir, "config.yaml"), []byte(data), 0600) != nil {
		t.Fatal("synthetic profile")
	}
	cmd := exec.Command(bin, "-t", "--android", "-c", "config.yaml")
	cmd.Dir = dir
	cmd.Env = []string{"HOME=" + dir}
	if cmd.Run() != nil {
		t.Fatal("Concord rejected converted links")
	}
}

func TestShareLimits(t *testing.T) {
	var b strings.Builder
	for n := 0; n <= maxLinks; n++ {
		fmt.Fprintf(&b, "socks://a.invalid:%d\n", n+1)
	}
	input := b.String()
	if r, out := linkFixture(t, input, false); r["line"] != maxLinks+1 || out != input {
		t.Fatal("count limit")
	}
	for _, line := range []string{"socks5://x.invalid:0", "socks5://x.invalid:1080#" + strings.Repeat("a", 16384),
		"socks5://x.invalid:1080#%FF", "socks5://x.invalid:1080?test=%GG", "socks://[bad]:1000/path"} {
		if r, out := linkFixture(t, line, false); r["error"] != "links" || out != line {
			t.Fatal("invalid link accepted")
		}
	}
}

func TestShareStagingAliases(t *testing.T) {
	dir := t.TempDir()
	input := "socks5://example.invalid:1080"
	file := filepath.Join(dir, "source")
	if err := os.WriteFile(file, []byte(input), 0600); err != nil {
		t.Fatal(err)
	}
	for name, link := range map[string]func(string, string) error{"symlink": os.Symlink, "hardlink": os.Link} {
		path := filepath.Join(dir, name)
		if err := link(file, path); err != nil {
			t.Fatal(err)
		}
		if convertLinks(command{Directory: path})["error"] != "read" {
			t.Fatal("accepted an alias to another file")
		}
	}
	if data, err := os.ReadFile(file); err != nil || string(data) != input {
		t.Fatal("source was modified")
	}
}
