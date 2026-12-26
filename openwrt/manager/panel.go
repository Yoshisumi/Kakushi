package main

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"io/fs"
	"log"
	"mime"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"path"
	"regexp"
	"strconv"
	"strings"
	"sync/atomic"
	"syscall"
	"time"
)

const (
	panelLimit     = 16 << 20
	panelPort      = "9090"
	builtinPanel   = "/usr/share/kakushi/zashboard.zip"
	builtinVersion = "v3.30.0"
	panelOverride  = dataDir + "/zashboard.bundle"
	builtinHash    = "ec794e7c4daf4c839ecbc0a1292fdaf7bc7a6e3e4a4ce284db2b32379145c278"
)

var (
	panelError     = errors.New("Zashboard 校验失败，原面板保持不变")
	versionRE      = regexp.MustCompile(`^v[0-9]{1,9}\.[0-9]{1,9}\.[0-9]{1,9}$`)
	panelReference = regexp.MustCompile(`(?i)<(?:script|link)\s[^>]*?\b(?:src|href)\s*=\s*["'](?:\./)?([^"']+)["']`)
	currentPanel   atomic.Pointer[panel]
)

type panel struct {
	version string
	handler http.Handler
}

// ZIP streams cannot seek. FileServerFS seeks when sniffing unknown MIME types
// (e.g. .webmanifest on minimal OpenWrt installations).
type panelFiles map[string]*zip.File

func (files panelFiles) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if r.Method != "GET" && r.Method != "HEAD" {
		w.WriteHeader(http.StatusMethodNotAllowed)
		return
	}
	name := strings.TrimPrefix(r.URL.Path, "/ui/")
	if name == "" {
		name = "index.html"
	}
	f := files[name]
	if f == nil {
		http.NotFound(w, r)
		return
	}
	src, err := f.Open()
	if err != nil {
		w.WriteHeader(http.StatusInternalServerError)
		return
	}
	defer src.Close()
	ext := path.Ext(name)
	typ := mime.TypeByExtension(ext)
	switch ext {
	case ".webmanifest":
		typ = "application/manifest+json"
	case ".woff2":
		typ = "font/woff2"
	case ".ttf":
		typ = "font/ttf"
	}
	if typ == "" {
		typ = "application/octet-stream"
	}
	w.Header().Set("Content-Type", typ)
	w.Header().Set("Content-Length", strconv.FormatUint(f.UncompressedSize64, 10))
	if r.Method == "GET" {
		io.Copy(w, src)
	}
}

func loadPanel(b []byte, version, hash string) (*panel, error) {
	if len(b) > panelLimit || (version != "local" && !versionRE.MatchString(version)) || (version == builtinVersion && hash != builtinHash) {
		return nil, panelError
	}
	sum := sha256.Sum256(b)
	if hash != hex.EncodeToString(sum[:]) {
		return nil, panelError
	}
	z, err := zip.NewReader(bytes.NewReader(b), int64(len(b)))
	if err != nil || len(z.File) > 2048 {
		return nil, panelError
	}
	files := make(panelFiles)
	left := uint64(48 << 20)
	var index bytes.Buffer
	for _, f := range z.File {
		name, ok := strings.CutPrefix(f.Name, "dist/")
		if !ok || !fs.ValidPath(strings.TrimSuffix(f.Name, "/")) || strings.ContainsAny(name, "\\\x00") || f.UncompressedSize64 > left {
			return nil, panelError
		}
		if f.Mode().IsDir() && strings.HasSuffix(f.Name, "/") && f.UncompressedSize64 == 0 {
			continue
		}
		if !f.Mode().IsRegular() || files[name] != nil {
			return nil, panelError
		}
		files[name] = f
		left -= f.UncompressedSize64
		dst := io.Discard
		if name == "index.html" {
			if f.UncompressedSize64 > 256<<10 {
				return nil, panelError
			}
			dst = &index
		}
		src, err := f.Open()
		if err != nil {
			return nil, panelError
		}
		_, err = io.Copy(dst, src)
		src.Close()
		if err != nil {
			return nil, panelError
		}
	}
	// Verify the entry module and its sibling resources before replacing a
	// working bundle. Absolute paths would escape the /ui/ mount point.
	module := false
	for _, ref := range panelReference.FindAllStringSubmatch(index.String(), -1) {
		name := ref[1]
		if files[name] == nil || files[name].UncompressedSize64 == 0 {
			return nil, panelError
		}
		if strings.HasPrefix(strings.ToLower(ref[0]), "<script") && strings.HasPrefix(name, "assets/") && strings.HasSuffix(name, ".js") {
			module = true
		}
	}
	if !module {
		return nil, panelError
	}
	return &panel{version, files}, nil
}

func readPanelFile(name string, limit int64) ([]byte, error) {
	f, err := os.OpenFile(name, os.O_RDONLY|syscall.O_NONBLOCK|syscall.O_NOFOLLOW, 0)
	if err != nil {
		return nil, panelError
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Size() > limit {
		return nil, panelError
	}
	b, err := io.ReadAll(io.LimitReader(f, limit+1))
	if err != nil || int64(len(b)) > limit {
		return nil, panelError
	}
	return b, nil
}

func installedPanel(override, builtin string) *panel {
	if b, err := readPanelFile(override, panelLimit+128); err == nil {
		if fields := bytes.SplitN(b, []byte("\n"), 3); len(fields) == 3 && len(fields[0]) <= 30 && len(fields[1]) == 64 {
			if p, err := loadPanel(fields[2], string(fields[0]), string(fields[1])); err == nil {
				return p
			}
		}
	}
	b, _ := readPanelFile(builtin, panelLimit)
	p, _ := loadPanel(b, builtinVersion, builtinHash)
	return p
}

func initPanel() {
	currentPanel.Store(installedPanel(panelOverride, builtinPanel))
}

func panelRelease(meta []byte) (string, string, error) {
	var release struct {
		Tag               string `json:"tag_name"`
		Draft, Prerelease bool
		Assets            []struct{ Name, Digest string }
	}
	if json.Unmarshal(meta, &release) != nil || release.Draft || release.Prerelease || !versionRE.MatchString(release.Tag) {
		return "", "", panelError
	}
	var digest string
	for _, asset := range release.Assets {
		if asset.Name != "dist-no-fonts.zip" {
			continue
		}
		if digest != "" || !strings.HasPrefix(asset.Digest, "sha256:") {
			return "", "", panelError
		}
		digest = asset.Digest[7:]
		if len(digest) != 64 {
			return "", "", panelError
		}
	}
	if decoded, err := hex.DecodeString(digest); err != nil || len(decoded) != sha256.Size || (release.Tag == builtinVersion && digest != builtinHash) {
		return "", "", panelError
	}
	return release.Tag, digest, nil
}

func updatePanel(ctx context.Context, file, digest string) error {
	return installPanel(ctx, file, digest, panelOverride, download)
}

func installPanel(ctx context.Context, file, digest, dest string, fetch func(context.Context, string, int64) ([]byte, error)) error {
	var b []byte
	var err error
	version := "local"
	if file != "" {
		b, err = readPanelFile(file, panelLimit)
	} else {
		meta, e := fetch(ctx, "https://api.github.com/repos/Zephyruso/zashboard/releases/latest", 512<<10)
		if e != nil {
			return e
		}
		version, digest, err = panelRelease(meta)
		if err != nil {
			return err
		}
		b, err = fetch(ctx, "https://github.com/Zephyruso/zashboard/releases/download/"+version+"/dist-no-fonts.zip", panelLimit)
	}
	if err != nil {
		return err
	}
	p, err := loadPanel(b, version, digest)
	if err != nil {
		return err
	}
	if ctx.Err() != nil {
		return ctx.Err()
	}
	if atomicWrite(dest, append([]byte(version+"\n"+digest+"\n"), b...)) != nil {
		return errors.New("面板写入失败")
	}
	currentPanel.Store(p)
	return nil
}

func lanIPv4(device string) string {
	it, err := net.InterfaceByName(device)
	if err != nil || it.Flags&net.FlagLoopback != 0 || it.Flags&net.FlagUp == 0 {
		return ""
	}
	addresses, _ := it.Addrs()
	for _, a := range addresses {
		if ip, ok := a.(*net.IPNet); ok && ip.IP.To4() != nil && ip.IP.IsPrivate() {
			return ip.IP.String()
		}
	}
	return ""
}

// Match raw segments as Concord does: an encoded slash is part of a group
// name. Outbound probes have a separate policy (see panel_probe.go).
func panelRoute(method, escaped string, websocket bool) bool {
	if method == "GET" {
		switch escaped {
		case "/connections", "/traffic", "/memory", "/logs":
			return true
		case "/", "/version", "/configs", "/rules", "/providers/proxies", "/providers/rules", "/proxies", "/group":
			return !websocket
		}
	}
	if websocket || (method != "PUT" && method != "DELETE") {
		return false
	}
	raw, ok := strings.CutPrefix(escaped, "/proxies/")
	if !ok || raw == "" || strings.Contains(raw, "/") {
		return false
	}
	name, err := url.PathUnescape(raw)
	return err == nil && name != "." && name != ".." && !strings.ContainsAny(name, "\x00\r\n")
}

func panelAuthorized(r *http.Request, key string, websocket bool) bool {
	if key == "" {
		return false
	}
	var token string
	if websocket {
		q, err := url.ParseQuery(r.URL.RawQuery)
		if err != nil || len(q["token"]) != 1 || len(r.Header.Values("Authorization")) != 0 {
			return false
		}
		token = q.Get("token")
	} else {
		if len(r.Header.Values("Authorization")) != 1 {
			return false
		}
		var ok bool
		token, ok = strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
		if !ok {
			return false
		}
	}
	return subtle.ConstantTimeCompare([]byte(token), []byte(key)) == 1
}

func panelUpgrade(h http.Header) bool {
	for _, v := range h.Values("Connection") {
		for token := range strings.SplitSeq(v, ",") {
			if strings.EqualFold(strings.TrimSpace(token), "Upgrade") {
				return true
			}
		}
	}
	return false
}

// The procd panel can start before Concord. Verify each new loopback
// connection before HTTP writes credentials, including group probes and WS.
func panelClient(pid func() int) *http.Client {
	dialer := net.Dialer{Timeout: 3 * time.Second}
	transport := &http.Transport{
		IdleConnTimeout:     30 * time.Second,
		MaxIdleConnsPerHost: 16,
		DisableCompression:  true,
		DialContext: func(ctx context.Context, _, addr string) (net.Conn, error) {
			if addr != controller {
				return nil, errController
			}
			conn, err := dialer.DialContext(ctx, "tcp4", addr)
			if err != nil {
				return nil, err
			}
			if !ownsController(pid()) {
				conn.Close()
				return nil, errController
			}
			return conn, nil
		},
	}
	return &http.Client{Transport: transport, CheckRedirect: controllerClient.CheckRedirect}
}

// The browser gets only a per-run panel credential. Concord accepts a Bearer
// header even for WebSockets, so neither credential goes in its request URI.
func newPanelHandler(host, key, secret, backend string, client *http.Client, urlTestPin bool) http.Handler {
	target := &url.URL{Scheme: "http", Host: backend}
	singles, batches := make(chan struct{}, 16), make(chan struct{}, 2)
	proxy := httputil.ReverseProxy{
		Transport: client.Transport,
		ErrorLog:  log.New(io.Discard, "", 0),
		Rewrite: func(pr *httputil.ProxyRequest) {
			pr.SetURL(target)
			pr.Out.URL.User = nil
			pr.Out.Trailer = nil
			h := make(http.Header)
			pr.Out.Header = h
			h.Set("Authorization", "Bearer "+secret)
			if pr.In.Method == "PUT" {
				h.Set("Content-Type", "application/json")
			}
			if pr.In.Header.Get("Upgrade") != "" {
				h.Set("Connection", "Upgrade")
				h.Set("Upgrade", "websocket")
				for _, name := range []string{"Sec-WebSocket-Key", "Sec-WebSocket-Version"} {
					h.Set(name, pr.In.Header.Get(name))
				}
			}
			// The handler replaces the query with validated probe parameters
			// or strips it, including any WebSocket credential.
			pr.Out.URL.RawQuery = pr.In.URL.RawQuery
		},
		ModifyResponse: func(r *http.Response) error {
			r.Header.Del("Access-Control-Allow-Origin")
			r.Header.Del("Set-Cookie")
			return nil
		},
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// no-referrer can give even a same-origin PUT an opaque Origin.
		w.Header().Set("Referrer-Policy", "same-origin")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("X-Frame-Options", "DENY")
		w.Header().Set("Cache-Control", "no-store")
		origin := r.Header.Get("Origin")
		if r.Host != host || len(r.Header.Values("Origin")) > 1 || (origin != "" && origin != "http://"+host) {
			w.WriteHeader(403)
			return
		}
		if strings.HasPrefix(r.URL.Path, "/ui/") {
			if p := currentPanel.Load(); p != nil {
				w.Header().Set("Cache-Control", "no-cache")
				w.Header().Set("Content-Security-Policy", "connect-src 'self' ws://"+host+"; base-uri 'none'; frame-ancestors 'none'; object-src 'none'")
				p.handler.ServeHTTP(w, r)
			} else {
				w.WriteHeader(503)
			}
			return
		}
		upgrade := r.Header.Get("Upgrade")
		ws := strings.EqualFold(upgrade, "websocket")
		if upgrade != "" && (!ws || len(r.Header.Values("Upgrade")) != 1 || !panelUpgrade(r.Header)) {
			w.WriteHeader(403)
			return
		}
		if !panelAuthorized(r, key, ws) {
			w.WriteHeader(401)
			return
		}
		escaped := r.URL.EscapedPath()
		probe := panelProbe{}
		if !ws && r.Method == http.MethodGet {
			probe = parsePanelProbe(escaped)
		}
		if probe.kind == "" && !panelRoute(r.Method, escaped, ws) {
			w.WriteHeader(403)
			return
		}
		if r.Method == "PUT" {
			b, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 64<<10))
			if err != nil {
				w.WriteHeader(413)
				return
			}
			var selection struct {
				Name string `json:"name"`
			}
			if json.Unmarshal(b, &selection) != nil || selection.Name == "" {
				w.WriteHeader(400)
				return
			}
			r.Body = io.NopCloser(bytes.NewReader(b))
			r.ContentLength = int64(len(b))
			r.TransferEncoding = nil
		} else if r.ContentLength != 0 || len(r.TransferEncoding) != 0 {
			w.WriteHeader(400)
			return
		}
		if r.Method == "PUT" || r.Method == "DELETE" {
			// Check the live group on every write. Older cores lack the pin
			// switch, so gate URLTest PUT here too, but always allow unpin.
			group := strings.TrimPrefix(r.URL.Path, "/proxies/")
			var info struct{ Name, Type string }
			c := panelGroupController{backend, secret, client}
			status := c.get(r.Context(), "/group/"+url.PathEscape(group), 3*time.Second, panelGroupBodyLimit, &info)
			if status != http.StatusOK {
				w.WriteHeader(status)
				return
			}
			allowed := (info.Type == "Selector" && r.Method == "PUT") ||
				(info.Type == "URLTest" && (r.Method == "DELETE" || urlTestPin))
			if info.Name != group || !allowed {
				w.Header().Set("Content-Type", "application/json")
				w.WriteHeader(http.StatusForbidden)
				io.WriteString(w, `{"message":"Selection change not allowed for this group"}`)
				return
			}
		}
		query := ""
		if probe.kind != "" {
			var ok bool
			query, ok = probe.query(r.URL.RawQuery)
			if !ok {
				http.Error(w, "Invalid probe URL or timeout", http.StatusBadRequest)
				return
			}
			slots := singles
			if probe.kind != "node" {
				slots = batches
			}
			ctx, cancel := context.WithTimeout(r.Context(), 40*time.Second)
			defer cancel()
			r = r.WithContext(ctx)
			select {
			case slots <- struct{}{}:
				defer func() { <-slots }()
			case <-ctx.Done():
				w.WriteHeader(http.StatusGatewayTimeout)
				return
			}
			if probe.kind == "group" {
				c := panelGroupController{backend, secret, client}
				c.panelGroupDelay(w, r, probe.name, query)
				return
			}
		} else if r.URL.Path == "/logs" {
			if level := r.URL.Query().Get("level"); level != "" {
				query = "level=" + url.QueryEscape(level)
			}
		}
		r = r.Clone(r.Context())
		r.URL.RawQuery = query
		proxy.ServeHTTP(w, r)
	})
}

func panelSetupURL(ip, key string) string {
	// v3.30.0 combines search and hash parameters. Keep the credential in the
	// fragment so loading the dashboard never sends it in the HTTP request.
	return "http://" + net.JoinHostPort(ip, panelPort) + "/ui/#/setup?hostname=" + ip + "&port=" + panelPort + "&protocol=http&disableUpgradeCore=1&disableTunMode=1&secret=" + url.QueryEscape(key)
}

func servePanel(device, ip, secret string, pid func() int) (*http.Server, string, error) {
	if ip == "" || ip != lanIPv4(device) || secret == "" {
		return nil, "", errors.New("局域网面板接口不可用")
	}
	host := net.JoinHostPort(ip, panelPort)
	lc := net.ListenConfig{Control: func(_, _ string, c syscall.RawConn) error {
		var bindErr error
		err := c.Control(func(fd uintptr) {
			bindErr = syscall.SetsockoptString(int(fd), syscall.SOL_SOCKET, syscall.SO_BINDTODEVICE, device)
		})
		if err != nil {
			return err
		}
		return bindErr
	}}
	l, err := lc.Listen(context.Background(), "tcp4", host)
	if err != nil {
		return nil, "", errors.New("无法监听局域网面板端口 " + panelPort)
	}
	key := randomKey()
	s := &http.Server{
		Handler:           newPanelHandler(host, key, secret, controller, panelClient(pid), os.Getenv("KAKUSHI_URLTEST_PIN") == "1"),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       15 * time.Second,
		MaxHeaderBytes:    32 << 10,
		IdleTimeout:       60 * time.Second,
		ErrorLog:          log.New(io.Discard, "", 0),
	}
	go s.Serve(l)
	return s, panelSetupURL(ip, key), nil
}
