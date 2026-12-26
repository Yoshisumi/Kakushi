package main

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/sha256"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
	"time"
)

const testPanelHost = "192.168.1.1:9090"

// The simulated controllers use random ports, separate from the netns test.
func panelHandler(host, key, secret, backend string) http.Handler {
	return newPanelHandler(host, key, secret, backend, &controllerClient, false)
}

func panelRequest(method, path, key string) *http.Request {
	r := httptest.NewRequest(method, path, nil)
	r.Host = testPanelHost
	r.Header.Set("Origin", "http://"+testPanelHost)
	if key != "" {
		r.Header.Set("Authorization", "Bearer "+key)
	}
	return r
}

func TestPanelBoundary(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		t.Error("rejected request reached controller")
	}))
	defer upstream.Close()
	key := randomKey()
	h := panelHandler(testPanelHost, key, randomKey(), upstream.Listener.Addr().String())
	for _, tc := range []struct {
		method, path string
		status       int
		change       func(*http.Request)
	}{
		{"GET", "/version", 401, func(r *http.Request) { r.Header.Del("Authorization") }},
		{"GET", "/version", 401, func(r *http.Request) { r.Header.Set("Authorization", key) }},
		{"GET", "/version", 401, func(r *http.Request) { r.Header.Add("Authorization", key) }},
		{"GET", "/version", 401, func(r *http.Request) { r.Header.Set("Authorization", "Bearer "+randomKey()) }},
		{"GET", "/version", 403, func(r *http.Request) { r.Host = "other.invalid" }},
		{"GET", "/proxies", 403, func(r *http.Request) { r.Header.Set("Origin", "null") }},
		{"GET", "/proxies", 403, func(r *http.Request) { r.Header.Add("Origin", "https://other.invalid") }},
		{"GET", "/traffic", 401, func(r *http.Request) { r.Header.Del("Authorization"); r.URL.RawQuery = "token=" + key }},
		{"GET", "/traffic", 401, func(r *http.Request) {
			r.Header.Del("Authorization")
			r.Header.Set("Connection", "Upgrade")
			r.Header.Set("Upgrade", "websocket")
			r.URL.RawQuery = "token=" + key + "&token=" + key
		}},
		{"GET", "/version", 403, func(r *http.Request) {
			r.Header.Del("Authorization")
			r.Header.Set("Connection", "Upgrade")
			r.Header.Set("Upgrade", "websocket")
			r.URL.RawQuery = "token=" + key
		}},
		{"PUT", "/proxies/group", 413, func(r *http.Request) { r.Body = io.NopCloser(strings.NewReader(strings.Repeat(" ", (64<<10)+1))) }},
		{"PUT", "/proxies/group", 400, nil},
		{"GET", "/configs/backup", 403, nil},
		{"GET", "//storage/zashboard", 403, nil},
		{"GET", "/group/group/delay", 400, nil},
		{"GET", "/providers/proxies/provider/healthcheck?timeout=1", 400, nil},
		{"GET", "/proxies/node/delay", 400, nil},
		{"GET", "/proxies//delay", 403, nil},
		{"GET", "/group/%2e%2e/delay", 403, nil},
		{"GET", "/providers/proxies/%00/member/healthcheck", 403, nil},
		{"GET", "/providers/proxies/provider/member/healthcheck/extra", 403, nil},
		{"DELETE", "/proxies/group/node", 403, nil},
		{"DELETE", "/proxies/group", 401, func(r *http.Request) { r.Header.Del("Authorization") }},
		{"DELETE", "/proxies/group", 400, func(r *http.Request) { r.ContentLength = 1 }},
		{"DELETE", "/proxies/group", 400, func(r *http.Request) { r.TransferEncoding = []string{"chunked"} }},
		{"PUT", "/providers/proxies/provider", 403, nil},
		{"GET", "/providers/proxies/provider/healthcheck", 401, func(r *http.Request) { r.Header.Del("Authorization") }},
		{"PUT", "/proxies/", 403, nil},
		{"PUT", "/proxies/%2e%2e", 403, nil},
		{"PUT", "/proxies/group/node", 403, nil},
		{"PATCH", "/configs", 403, nil},
		{"PUT", "/configs", 403, nil},
		{"DELETE", "/connections", 403, nil},
		{"POST", "/restart", 403, nil},
		{"POST", "/upgrade/ui", 403, nil},
	} {
		r := panelRequest(tc.method, tc.path, key)
		if tc.change != nil {
			tc.change(r)
		}
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if w.Code != tc.status {
			t.Errorf("%s %s: got %d, want %d", tc.method, tc.path, w.Code, tc.status)
		}
	}
}

func TestPanelProbes(t *testing.T) {
	key, secret := randomKey(), randomKey()
	name := url.PathEscape("代理 / A+B")
	for _, tc := range []struct{ path, target, timeout string }{
		{"/proxies/" + name + "/delay", "https://www.gstatic.com/generate_204", "2000"},
		{"/proxies/" + name + "/delay", "http://cp.cloudflare.com/generate_204", "5000"},
		{"/providers/proxies/" + name + "/" + name + "/healthcheck", "https://ipv6.google.com/generate_204", "32767"},
		{"/providers/proxies/" + name + "/healthcheck", "", ""},
	} {
		q := url.Values{}
		if tc.target != "" {
			q.Set("url", tc.target)
			q.Set("timeout", tc.timeout)
		}
		upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Method != "GET" || r.URL.EscapedPath() != tc.path || r.URL.RawQuery != q.Encode() ||
				r.Header.Get("Authorization") != "Bearer "+secret || r.Header.Get("Cookie") != "" {
				t.Error("invalid probe forwarded")
			}
			if tc.target == "" {
				w.WriteHeader(204)
				return
			}
			io.WriteString(w, `{"delay":77}`)
		}))
		h := panelHandler(testPanelHost, key, secret, upstream.Listener.Addr().String())
		r := panelRequest("GET", tc.path, key)
		r.Header.Set("Cookie", "a=b")
		r.URL.RawQuery = q.Encode()
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		upstream.Close()
		if tc.target == "" && w.Code != 204 || tc.target != "" && (w.Code != 200 || w.Body.String() != `{"delay":77}`) {
			t.Errorf("probe status %d", w.Code)
		}
	}
}

func TestPanelInvalidProbeParameters(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		t.Error("invalid probe reached controller")
	}))
	defer upstream.Close()
	key := randomKey()
	h := panelHandler(testPanelHost, key, randomKey(), upstream.Listener.Addr().String())
	const valid = "url=https://www.gstatic.com/generate_204&timeout="
	for _, raw := range []string{
		valid + "0", valid + "-1", valid + "32768", valid + "1&timeout=2", valid + "5&token=x",
		valid + "1&url=", valid + "1&%ZZ", "timeout=5000", "url=http://127.0.0.1/&timeout=5",
		"url=https://www.gstatic.com@127.0.0.1/generate_204&timeout=5",
		"url=https://www.gstatic.com/generate_204%3Fa&timeout=5", "url=file:///etc&timeout=5",
	} {
		for _, path := range []string{"/proxies/node/delay", "/group/group/delay", "/providers/proxies/p/m/healthcheck"} {
			w := httptest.NewRecorder()
			h.ServeHTTP(w, panelRequest("GET", path+"?"+raw, key))
			if w.Code != http.StatusBadRequest {
				t.Errorf("invalid probe %s: %d", path, w.Code)
			}
		}
	}
}

func TestPanelSetup(t *testing.T) {
	key := randomKey()
	u, err := url.Parse(panelSetupURL("192.168.1.1", key))
	if err != nil || u.Host != testPanelHost || u.Scheme != "http" || u.RequestURI() != "/ui/" {
		t.Fatal("unexpected panel listener or credential outside fragment")
	}
	setup, err := url.Parse(u.Fragment)
	if err != nil || setup.Path != "/setup" {
		t.Fatal("invalid setup fragment")
	}
	q := setup.Query()
	if q.Get("hostname") != u.Hostname() || q.Get("protocol") != u.Scheme || q.Get("port") != u.Port() || q.Get("secret") != key ||
		q.Get("disableUpgradeCore") != "1" || q.Get("disableTunMode") != "1" {
		t.Fatal("invalid Zashboard setup parameters")
	}
	if controller != "127.0.0.1:9090" || lanIPv4("lo") != "" {
		t.Fatal("unexpected controller or LAN binding")
	}
}

// KAKUSHI_PANEL_NETNS_TEST=1 go test -run '^TestPanelListener$' -count=1 .
func TestPanelListener(t *testing.T) {
	if os.Getenv("KAKUSHI_PANEL_NETNS_TEST") != "1" {
		t.Skip("optional Linux network namespace test")
	}
	ns, err := os.Readlink("/proc/self/ns/net")
	if err != nil {
		t.Fatal(err)
	}
	parent := os.Getenv("KAKUSHI_PANEL_PARENT")
	if parent == "" {
		cmd := exec.Command("unshare", "-Urn", "--", os.Args[0], "-test.run=^TestPanelListener$")
		cmd.Env = append(os.Environ(), "KAKUSHI_PANEL_PARENT="+ns)
		if out, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("isolated listener: %v\n%s", err, out)
		}
		return
	}
	links, err := net.Interfaces()
	if parent == ns || os.Geteuid() != 0 || err != nil || len(links) != 1 || links[0].Name != "lo" || links[0].Flags&net.FlagUp != 0 {
		t.Fatal("fresh network namespace required")
	}
	for _, args := range []string{"link set lo up", "link add panel-lan type dummy", "link set panel-lan up", "addr add 192.168.1.1/24 dev panel-lan"} {
		if err := exec.Command("/usr/sbin/ip", strings.Fields(args)...).Run(); err != nil {
			t.Fatal(err)
		}
	}
	loopback, err := net.Listen("tcp4", controller)
	if err != nil {
		t.Fatal(err)
	}
	defer loopback.Close()
	if !ownsController(os.Getpid()) {
		t.Fatal("loopback controller ownership check failed")
	}
	secret := randomKey()
	unowned := panelClient(func() int { return 0 })
	for _, path := range []string{"/version", "/group/Auto/delay?" + groupTestQuery} {
		key := randomKey()
		w := httptest.NewRecorder()
		newPanelHandler(testPanelHost, key, secret, controller, unowned, false).ServeHTTP(w, panelRequest("GET", path, key))
		if w.Code != http.StatusBadGateway {
			t.Fatal("unowned controller accepted")
		}
		loopback.(*net.TCPListener).SetDeadline(time.Now().Add(time.Second))
		conn, err := loopback.Accept()
		if err != nil {
			t.Fatal(err)
		}
		conn.SetReadDeadline(time.Now().Add(time.Second))
		n, err := conn.Read(make([]byte, 1))
		conn.Close()
		if n != 0 || err != io.EOF {
			t.Fatal("unexpected data sent to unowned controller")
		}
	}
	if s, _, err := servePanel("panel-lan", "0.0.0.0", secret, os.Getpid); err == nil {
		s.Close()
		t.Fatal("accepted wildcard bind")
	}
	s, address, err := servePanel("panel-lan", "192.168.1.1", secret, os.Getpid)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	if other, _, err := servePanel("panel-lan", "192.168.1.1", secret, os.Getpid); err == nil {
		other.Close()
		t.Fatal("accepted occupied panel port")
	}
	if !strings.HasPrefix(address, "http://"+testPanelHost+"/ui/#/setup?") || strings.Contains(address, secret) {
		t.Fatal("unsafe dashboard URL")
	}
	out, err := exec.Command("/usr/bin/ss", "-H", "-lnt").Output()
	if err != nil || !bytes.Contains(out, []byte("192.168.1.1%panel-lan:9090")) {
		t.Fatal("missing interface-bound panel listener")
	}
}

func TestPanelWebSocket(t *testing.T) {
	key, secret := randomKey(), randomKey()
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.RequestURI() != "/logs?level=info" || r.Header.Get("Authorization") != "Bearer "+secret ||
			r.Header.Get("Origin") != "" || r.Header.Get("Upgrade") != "websocket" || r.Header.Get("Sec-WebSocket-Version") != "13" ||
			len(r.Header.Get("Sec-WebSocket-Key")) != 24 {
			t.Error("invalid WebSocket controller request")
		}
		conn, rw, err := w.(http.Hijacker).Hijack()
		if err != nil {
			t.Error("cannot upgrade test controller")
			return
		}
		defer conn.Close()
		rw.WriteString("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n\x81\x02{}")
		rw.Flush()
	}))
	defer upstream.Close()
	server := httptest.NewServer(panelHandler(testPanelHost, key, secret, upstream.Listener.Addr().String()))
	defer server.Close()
	client := server.Client()
	client.Timeout = 3 * time.Second
	req, err := http.NewRequest("GET", server.URL+"/logs?token="+key+"&level=info", nil)
	if err != nil {
		t.Fatal("invalid test request")
	}
	req.Host = testPanelHost
	req.Header.Set("Origin", "http://"+testPanelHost)
	req.Header.Set("Connection", "keep-alive, Upgrade")
	req.Header.Set("Upgrade", "websocket")
	req.Header.Set("Sec-WebSocket-Key", randomKey()[:24])
	req.Header.Set("Sec-WebSocket-Version", "13")
	resp, err := client.Do(req)
	if err != nil {
		t.Fatal("WebSocket request failed")
	}
	defer resp.Body.Close()
	if resp.StatusCode != 101 {
		t.Fatalf("WebSocket status %d", resp.StatusCode)
	}
	var frame [4]byte
	if _, err := io.ReadFull(resp.Body, frame[:]); err != nil || string(frame[:]) != "\x81\x02{}" {
		t.Error("WebSocket frame not forwarded")
	}
}

func TestPanelNodeSelection(t *testing.T) {
	key, secret := randomKey(), randomKey()
	path := "/proxies/" + url.PathEscape("组 A/测试")
	body := `{"name":"节点 B"}`
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer "+secret || r.Host == testPanelHost || r.URL.RawQuery != "" {
			t.Error("unexpected controller authentication or target")
		}
		for _, name := range []string{"Cookie", "Origin", "Referer", "Forwarded", "X-Forwarded-For", "X-Original-URL"} {
			if r.Header.Get(name) != "" {
				t.Errorf("inbound %s forwarded", name)
			}
		}
		w.Header().Set("Access-Control-Allow-Origin", "*")
		w.Header().Set("Set-Cookie", "session=1")
		if r.Method == "GET" && r.URL.EscapedPath() == "/group/"+url.PathEscape("组 A/测试") {
			io.WriteString(w, `{"name":"组 A/测试","type":"Selector"}`)
		}
		if r.Method == "PUT" {
			b, err := io.ReadAll(r.Body)
			if err != nil || r.URL.EscapedPath() != path || string(b) != body {
				t.Error("selection request changed")
			}
			w.WriteHeader(204)
		}
	}))
	defer upstream.Close()
	h := panelHandler(testPanelHost, key, secret, upstream.Listener.Addr().String())
	for _, p := range []string{"/version", "/configs", "/proxies", "/providers/proxies", "/rules", "/providers/rules", path} {
		r := panelRequest("GET", p, key)
		want := 200
		if p == path {
			r.Method = "PUT"
			r.Body = io.NopCloser(strings.NewReader(body))
			r.ContentLength = int64(len(body))
			r.Header.Set("Content-Type", "application/json")
			want = 204
		}
		r.URL.RawQuery = "token=" + key + "&extra=1"
		for _, name := range []string{"Cookie", "Referer", "Forwarded", "X-Forwarded-For", "X-Original-URL"} {
			r.Header.Set(name, "client")
		}
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if w.Code != want || w.Header().Get("Access-Control-Allow-Origin") != "" || w.Header().Get("Set-Cookie") != "" || w.Header().Get("Cache-Control") != "no-store" {
			t.Errorf("unexpected response for %s, status %d", p, w.Code)
		}
	}
}

func TestPanelGroupWritePolicy(t *testing.T) {
	key, secret := randomKey(), randomKey()
	for _, tc := range []struct {
		method string
		pin    bool
		body   string
		want   int
	}{
		{"PUT", true, `{"name":"Auto","type":"Selector"}`, 204},
		{"DELETE", true, `{"name":"Auto","type":"Selector"}`, 403},
		{"PUT", false, `{"name":"Auto","type":"URLTest"}`, 403},
		{"PUT", true, `{"name":"Auto","type":"URLTest"}`, 204},
		{"DELETE", false, `{"name":"Auto","type":"URLTest"}`, 204},
		{"DELETE", true, `{"name":"Auto","type":"URLTest"}`, 204},
		{"PUT", true, `{"name":"Auto","type":"Fallback"}`, 403},
		{"DELETE", true, `{"name":"Auto","type":"Fallback"}`, 403},
		{"PUT", true, `{"name":"Auto","type":"Smart"}`, 403},
		{"DELETE", true, `{"name":"Auto","type":"Smart"}`, 403},
		{"PUT", true, `{"name":"Auto","type":"LoadBalance"}`, 403},
		{"DELETE", true, `{"name":"Auto","type":"LoadBalance"}`, 403},
		{"PUT", true, `{"name":"Other","type":"Selector"}`, 403},
		{"DELETE", true, `{"name":"Other","type":"URLTest"}`, 403},
		{"PUT", true, `{"name":"Auto"}`, 403},
		{"PUT", true, `invalid`, 502},
	} {
		body := ""
		if tc.method == "PUT" {
			body = `{"name":"B","type":"Selector"}`
		}
		upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Header.Get("Authorization") != "Bearer "+secret || r.URL.RawQuery != "" {
				t.Error("unexpected controller authentication or query")
			}
			if r.Method == "GET" && r.URL.RequestURI() == "/group/Auto" {
				io.WriteString(w, tc.body)
				return
			}
			b, err := io.ReadAll(r.Body)
			if tc.want != 204 || r.Method != tc.method || r.URL.Path != "/proxies/Auto" || err != nil || string(b) != body {
				t.Error("unexpected upstream request or selection write")
			}
			w.WriteHeader(204)
		}))
		h := newPanelHandler(testPanelHost, key, secret, upstream.Listener.Addr().String(), &controllerClient, tc.pin)
		r := panelRequest(tc.method, "/proxies/%41uto?type=Selector", key)
		if body != "" {
			r.Body = io.NopCloser(strings.NewReader(body))
			r.ContentLength = int64(len(body))
		}
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		upstream.Close()
		if w.Code != tc.want {
			t.Errorf("%s pin=%t %s: got %d, want %d", tc.method, tc.pin, tc.body, w.Code, tc.want)
		}
	}
}

func TestPanelURLTestCoreVeto(t *testing.T) {
	key := randomKey()
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == "GET" && r.URL.Path == "/group/Auto" {
			io.WriteString(w, `{"name":"Auto","type":"URLTest"}`)
			return
		}
		if r.Method != "PUT" || r.URL.Path != "/proxies/Auto" {
			t.Error("unexpected controller request")
		}
		http.Error(w, "pin disabled by core", http.StatusForbidden)
	}))
	defer upstream.Close()
	h := newPanelHandler(testPanelHost, key, randomKey(), upstream.Listener.Addr().String(), &controllerClient, true)
	r := panelRequest("PUT", "/proxies/Auto", key)
	r.Body = io.NopCloser(strings.NewReader(`{"name":"B"}`))
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	if w.Code != http.StatusForbidden || w.Body.String() != "pin disabled by core\n" {
		t.Errorf("core rejection not forwarded: status %d", w.Code)
	}
}

func makePanelZip(t *testing.T, names ...string) []byte {
	t.Helper()
	var b bytes.Buffer
	z := zip.NewWriter(&b)
	for _, name := range names {
		f, err := z.Create(name)
		if err != nil {
			t.Fatal(err)
		}
		if strings.HasSuffix(name, "/") {
			continue
		}
		if _, err = io.WriteString(f, `<script type="module" src="./assets/main.js"></script>`); err != nil {
			t.Fatal(err)
		}
	}
	if err := z.Close(); err != nil {
		t.Fatal(err)
	}
	return b.Bytes()
}

func panelSHA(b []byte) string { return fmt.Sprintf("%x", sha256.Sum256(b)) }

func TestPanelArchive(t *testing.T) {
	const index, script = "dist/index.html", "dist/assets/main.js"
	for _, files := range [][]string{{index}, {script}, {index, script, script}, {index, script, "dist/../file"}, {index, script, `dist/a\b`}, {index, script, "outside"}} {
		b := makePanelZip(t, files...)
		if _, err := loadPanel(b, "local", panelSHA(b)); err == nil {
			t.Errorf("accepted invalid archive: %v", files)
		}
	}
	b := makePanelZip(t, "dist/", "dist/assets/", index, script)
	if _, err := loadPanel(b, "local", panelSHA(b)); err != nil {
		t.Fatal(err)
	}
	if _, err := loadPanel(b, "v3.30.0", panelSHA(b)); err == nil {
		t.Error("accepted replacement for pinned version")
	}
	if _, err := loadPanel(b, "local", builtinHash); err == nil {
		t.Error("accepted invalid digest")
	}
}

func TestPanelUpdate(t *testing.T) {
	before := currentPanel.Load()
	defer currentPanel.Store(before)
	dir := t.TempDir()
	src, dest := filepath.Join(dir, "panel.zip"), filepath.Join(dir, "panel.bundle")
	b := makePanelZip(t, "dist/index.html", "dist/assets/main.js")
	if err := os.WriteFile(src, b, 0600); err != nil {
		t.Fatal(err)
	}
	ctx := t.Context()
	if err := installPanel(ctx, src, panelSHA(b), dest, nil); err != nil {
		t.Fatal(err)
	}
	first := currentPanel.Load()
	if first == nil || first.version != "local" {
		t.Fatal("local update not applied")
	}
	saved, err := os.ReadFile(dest)
	if err != nil {
		t.Fatal(err)
	}
	meta := fmt.Sprintf(`{"tag_name":"v3.31.0","assets":[{"name":"dist-no-fonts.zip","digest":"sha256:%s"}]}`, panelSHA(b))
	for _, bad := range []string{
		strings.Replace(meta, "v3.31.0", "../bad", 1),
		strings.Replace(meta, "v3.31.0", builtinVersion, 1),
		strings.Replace(meta, "dist-no-fonts.zip", "dist.zip", 1),
		strings.Replace(meta, "sha256:", "", 1),
		strings.Replace(meta, "sha256:", "sha256:Z", 1),
		strings.Replace(meta, `"assets"`, `"prerelease":true,"assets"`, 1),
	} {
		if _, _, err := panelRelease([]byte(bad)); err == nil {
			t.Error("invalid release accepted")
		}
	}
	candidate := []byte("truncated")
	fetch := func(_ context.Context, address string, limit int64) ([]byte, error) {
		switch address {
		case "https://api.github.com/repos/Zephyruso/zashboard/releases/latest":
			if limit != 512<<10 {
				t.Fatal("unexpected metadata limit")
			}
			return []byte(meta), nil
		case "https://github.com/Zephyruso/zashboard/releases/download/v3.31.0/dist-no-fonts.zip":
			if limit != panelLimit {
				t.Fatal("unexpected archive limit")
			}
			return candidate, nil
		default:
			t.Fatal("unexpected download target")
			return nil, panelError
		}
	}
	if installPanel(ctx, "", "", dest, fetch) == nil || installPanel(ctx, src, builtinHash, dest, nil) == nil ||
		installPanel(ctx, src, panelSHA(b), dir, nil) == nil {
		t.Fatal("failed update reported success")
	}
	if actual, err := os.ReadFile(dest); err != nil || !bytes.Equal(saved, actual) || currentPanel.Load() != first {
		t.Fatal("failed update changed installed panel")
	}
	candidate = b
	if err := installPanel(ctx, "", "", dest, fetch); err != nil {
		t.Fatal(err)
	}
	if p := installedPanel(dest, ""); p == nil || p.version != "v3.31.0" || currentPanel.Load().version != p.version {
		t.Fatal("online update did not persist")
	}
	if err := os.WriteFile(dest, append(saved, 1), 0600); err != nil {
		t.Fatal(err)
	}
	if installedPanel(dest, "") != nil {
		t.Fatal("corrupt override was loaded")
	}
}

func TestPanelOfficialAssets(t *testing.T) {
	b, err := os.ReadFile("../../build/openwrt/zashboard.zip")
	if os.IsNotExist(err) {
		t.Skip("optional official distribution is absent")
	}
	if err != nil {
		t.Fatal(err)
	}
	p, err := loadPanel(b, "v3.30.0", builtinHash)
	if err != nil {
		t.Fatal(err)
	}
	bad := filepath.Join(t.TempDir(), "damaged.bundle")
	if err := os.WriteFile(bad, []byte("local\n"+builtinHash+"\ntruncated"), 0600); err != nil {
		t.Fatal(err)
	}
	fallback := installedPanel(bad, "../../build/openwrt/zashboard.zip")
	if fallback == nil || fallback.version != p.version {
		t.Fatal("built-in fallback missing")
	}
	old := currentPanel.Swap(p)
	defer currentPanel.Store(old)
	h := panelHandler(testPanelHost, randomKey(), randomKey(), controller)
	get := func(path string) *httptest.ResponseRecorder {
		w := httptest.NewRecorder()
		h.ServeHTTP(w, panelRequest("GET", path, ""))
		if w.Code != 200 || w.Body.Len() == 0 {
			t.Fatalf("unavailable asset %s: status %d", path, w.Code)
		}
		return w
	}
	html := get("/ui/").Body.String()
	refs := regexp.MustCompile(`(?:src|href)="\./([^"]+)"`).FindAllStringSubmatch(html, -1)
	if len(refs) == 0 {
		t.Fatal("no relative asset references")
	}
	for _, ref := range refs {
		w := get("/ui/" + ref[1])
		typ := w.Header().Get("Content-Type")
		if strings.HasSuffix(ref[1], ".js") && !strings.Contains(typ, "javascript") ||
			strings.HasSuffix(ref[1], ".css") && !strings.Contains(typ, "text/css") ||
			strings.HasSuffix(ref[1], ".webmanifest") && typ != "application/manifest+json" {
			t.Errorf("incorrect MIME type for %s", ref[1])
		}
	}
}
