package main

import (
	"bytes"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/url"
	"os"
	"strconv"
	"strings"
	"syscall"
	"unicode"
	"unicode/utf8"
)

const maxLinks = 2048

// Only the private staging file crosses JNI. Existing profiles continue through the ordinary validate action unchanged.
func convertLinks(r command) response {
	info, err := os.Lstat(r.Directory)
	if err != nil || !info.Mode().IsRegular() || info.Size() > 16<<20 {
		return response{"error": "read"}
	}
	f, err := os.OpenFile(r.Directory, os.O_RDWR, 0)
	if err != nil {
		return response{"error": "read"}
	}
	defer f.Close()
	opened, err := f.Stat()
	if err != nil || !os.SameFile(info, opened) || opened.Sys().(*syscall.Stat_t).Nlink != 1 {
		return response{"error": "read"}
	}
	data, err := io.ReadAll(io.LimitReader(f, info.Size()+1))
	if err != nil || int64(len(data)) != info.Size() {
		return response{"error": "read"}
	}
	// Store all recognized nodes, even on a Concord import. The Linux
	// snapshot reuses the assembly below with its single-core URI parser.
	return stageLinks(f, data, r, profileLink, validProfileLink)
}

func stageLinks(f *os.File, data []byte, r command, shareParse func(string, string) shareNode, validShareNode func(map[string]any) bool) response {
	data = bytes.TrimSpace(bytes.TrimPrefix(data, []byte("\xef\xbb\xbf")))
	if !bytes.ContainsRune(data, ':') {
		decoded, err := shareDecode(string(data))
		if err == nil {
			data = bytes.TrimPrefix(decoded, []byte("\xef\xbb\xbf"))
		}
	}
	used := map[string]int{"DIRECT": 1, "REJECT": 1, "REJECT-DROP": 1, "PASS": 1,
		"PASS-RULE": 1, "COMPATIBLE": 1, "GLOBAL": 1, "Proxy": 1}
	var proxies []map[string]any
	var names []string
	seen := make(map[string]bool)
	lineNo := 0
	for len(data) > 0 {
		var raw []byte
		raw, data, _ = bytes.Cut(data, []byte{'\n'})
		lineNo++
		line := strings.TrimSpace(string(raw))
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		scheme, body, found := strings.Cut(line, "://")
		if r.Subscription && len(proxies) == 0 && (!found || strings.ContainsAny(scheme, ": \t")) {
			return response{}
		}
		if seen[line] {
			continue
		}
		bad := response{"error": "links", "line": lineNo}
		if !found || len(line) > 16384 || !utf8.ValidString(line) || len(seen) >= maxLinks {
			return bad
		}
		seen[line] = true
		item := shareParse(strings.ToLower(scheme), body)
		if item == nil || !validShareNode(item) {
			return bad
		}
		name, _ := item["name"].(string)
		name = strings.TrimSpace(name)
		if name == "" || len(name) > 256 || strings.Contains(name, "://") || strings.IndexFunc(name, unicode.IsControl) >= 0 {
			name = strings.ToUpper(item["type"].(string))
		}
		base := name
		for used[name] > 0 {
			used[base]++
			name = fmt.Sprintf("%s (%d)", base, used[base])
		}
		used[name] = 1
		item["name"] = name
		names = append(names, name)
		proxies = append(proxies, item)
	}
	if len(proxies) == 0 {
		return response{"error": "links"}
	}
	profile, err := json.MarshalIndent(map[string]any{
		"proxies":      proxies,
		"proxy-groups": []any{map[string]any{"name": "Proxy", "type": "select", "proxies": names}},
		"rules":        []string{"MATCH,Proxy"},
	}, "", "  ")
	// Android owns this private staging inode and removes it on failure or
	// restart. No second copy outside the operation's cleanup lease.
	if err != nil || len(profile) > 16<<20 {
		return response{"error": "profile"}
	}
	if _, err = f.WriteAt(profile, 0); err != nil || f.Truncate(int64(len(profile))) != nil || f.Sync() != nil {
		return response{"error": "profile"}
	}
	return response{"count": len(names)}
}

func validProfileLink(node map[string]any) bool {
	// URI userinfo is optional for Naive. profileLink already checked
	// the host and port before processing its query.
	return node["type"] == "naive" || validShareNode(node)
}

// DuckSoft Naive URIs as emitted by Kakusu. Parse only named protocol
// options; a URI cannot add a proxy chain, a provider or a local path.
func profileLink(scheme, body string) shareNode {
	if scheme != "naive+https" && scheme != "naive+quic" {
		return shareParse(scheme, body)
	}
	u, err := url.Parse(scheme + "://" + body)
	if err != nil || u.Path != "" && u.Path != "/" || strings.HasSuffix(u.Host, ":") {
		return nil
	}
	host := u.Hostname()
	port, err := strconv.ParseUint(shareFirst(u.Port(), "443"), 10, 16)
	if err != nil || port == 0 || host == "" || strings.ContainsAny(host, "/@?#\\[]") ||
		strings.Contains(host, ":") && net.ParseIP(host) == nil ||
		strings.IndexFunc(host, unicode.IsSpace) >= 0 || strings.IndexFunc(host, unicode.IsControl) >= 0 {
		return nil
	}
	user := u.User.Username()
	pass, _ := u.User.Password()
	if !utf8.ValidString(user+pass) || !utf8.ValidString(u.Fragment) || strings.IndexFunc(user+pass, unicode.IsControl) >= 0 {
		return nil
	}
	q, err := url.ParseQuery(u.RawQuery)
	if err != nil {
		return nil
	}
	p := shareNode{"type": "naive", "server": host, "port": int(port), "quic": scheme == "naive+quic",
		"name": shareFirst(u.Fragment, net.JoinHostPort(host, strconv.Itoa(int(port))))}
	p.put("username", user)
	p.put("password", pass)
	ech := shareNode{}
	for key, values := range q {
		if len(values) != 1 || !utf8.ValidString(values[0]) {
			return nil
		}
		value := values[0]
		if key != "extra-headers" && strings.IndexFunc(value, unicode.IsControl) >= 0 {
			return nil
		}
		switch key {
		case "extra-headers":
			headers := naiveHeaders(value)
			if headers == nil {
				return nil
			}
			p["headers"] = headers
		case "backend":
			if value != "rust" && value != "chromium" {
				return nil
			}
			p[key] = value
		case "name-cert-verify", "quic-congestion-control", "ip-version":
			if strings.TrimSpace(value) == "" {
				return nil
			}
			p[key] = value
		case "insecure-concurrency":
			n, err := strconv.ParseInt(value, 10, 64)
			if err != nil {
				return nil
			}
			p[key] = n
		case "tunnel-timeout", "udp-over-tcp-version", "stream-receive-window", "quic-session-receive-window":
			n, err := strconv.ParseUint(value, 10, 64)
			if err != nil || key == "udp-over-tcp-version" && n != 1 && n != 2 {
				return nil
			}
			p[key] = n
		case "udp", "tfo", "mptcp", "ech-opts.enable":
			b, err := strconv.ParseBool(value)
			if err != nil {
				return nil
			}
			if key == "ech-opts.enable" {
				ech["enable"] = b
			} else {
				p[key] = b
			}
		case "ech-opts.config", "ech-opts.query-server-name":
			ech[strings.TrimPrefix(key, "ech-opts.")] = value
		default:
			switch shareOptionName(key) {
			case "udpproxy", "dialerproxy", "proxy", "backend", "quic":
				return nil
			}
			continue
		}
		q.Del(key)
	}
	if len(ech) > 0 {
		p["ech-opts"] = ech
	}
	if !shareNormalize(q) || q.Has("fp") || q.Has("alpn") || !shareTLS(p, q) {
		return nil
	}
	if q.Has("uot") {
		p["udp-over-tcp"] = q.Get("uot") == "true"
	}
	return p
}

func naiveHeaders(text string) map[string]string {
	headers := map[string]string{}
	seen := map[string]bool{}
	if text == "" {
		return headers
	}
	for line := range strings.SplitSeq(strings.TrimSuffix(text, "\r\n"), "\r\n") {
		key, value, ok := strings.Cut(line, ":")
		key, value = strings.Trim(key, " \t"), strings.Trim(value, " \t")
		lower := strings.ToLower(key)
		if !ok || key == "" || seen[lower] {
			return nil
		}
		for _, c := range key {
			if c <= ' ' || c >= 127 || strings.ContainsRune("()<>@,;:\\\"/[]?={}", c) {
				return nil
			}
		}
		for _, c := range value {
			if c != '\t' && unicode.IsControl(c) {
				return nil
			}
		}
		seen[lower] = true
		headers[key] = value
	}
	return headers
}

func validShareNode(p map[string]any) bool {
	host, _ := p["server"].(string)
	port, err := strconv.Atoi(fmt.Sprint(p["port"]))
	if err != nil || port < 1 || port > 65535 || host == "" || strings.ContainsAny(host, "/@?#\\[]") ||
		(strings.Contains(host, ":") && net.ParseIP(host) == nil) ||
		strings.IndexFunc(host, unicode.IsSpace) >= 0 || strings.IndexFunc(host, unicode.IsControl) >= 0 {
		return false
	}
	has := func(key string) bool {
		s, _ := p[key].(string)
		return strings.TrimSpace(s) != ""
	}
	switch p["type"] {
	case "vmess", "vless":
		return has("uuid")
	case "tuic":
		return has("token") || (has("uuid") && has("password"))
	case "ss", "ssr":
		return has("cipher") && has("password")
	case "hysteria", "socks5":
		return true
	default:
		return has("password")
	}
}

func shareDecode(s string) ([]byte, error) {
	enc := base64.StdEncoding
	if strings.ContainsAny(s, "-_") {
		enc = base64.URLEncoding
	}
	if !strings.HasSuffix(s, "=") {
		enc = enc.WithPadding(base64.NoPadding)
	}
	b, err := enc.DecodeString(s)
	if err != nil || !utf8.Valid(b) {
		return nil, os.ErrInvalid
	}
	return b, nil
}

type shareNode map[string]any

func (p shareNode) put(k, v string) {
	if v != "" {
		p[k] = v
	}
}

func shareFirst(values ...string) string {
	for _, v := range values {
		if v != "" {
			return v
		}
	}
	return ""
}

// Some VLESS exporters encode the full host:port; others encode just
// the host. Never parse a decoded string as a URL or replace an ordinary
// single-label name just because it happens to be valid Base64.
func vlessAddress(host, port string) (string, string) {
	if strings.ContainsAny(host, ".:") || len(host) > 360 {
		return host, port
	}
	raw, err := shareDecode(host)
	if err != nil {
		return host, port
	}
	decoded := string(raw)
	if port == "" {
		decoded, port, err = net.SplitHostPort(decoded)
		if err != nil {
			return "", ""
		}
	} else if !strings.ContainsAny(decoded, ".:") {
		return host, port
	}
	if net.ParseIP(decoded) != nil {
		return decoded, port
	}
	if len(decoded) > 253 {
		return "", ""
	}
	for _, label := range strings.Split(strings.TrimSuffix(decoded, "."), ".") {
		if len(label) == 0 || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
			return "", ""
		}
		for _, c := range label {
			if c != '-' && !(c >= '0' && c <= '9') && !(c >= 'a' && c <= 'z') && !(c >= 'A' && c <= 'Z') {
				return "", ""
			}
		}
	}
	return decoded, port
}

// Decode only recognized fields. In particular the query string cannot
// inject arbitrary profile options, local paths, or references to providers.
func shareParse(scheme, body string) shareNode {
	switch scheme {
	case "hy2":
		scheme = "hysteria2"
	case "socks", "socks5h":
		scheme = "socks5"
	case "ssr":
		return shareSSR(body)
	case "vmess":
		if addr, _, _ := strings.Cut(body, "#"); !strings.Contains(addr, "@") {
			return shareVMess(body)
		}
	case "ss", "vless", "trojan", "hysteria", "hysteria2", "anytls", "tuic", "socks5":
	default:
		return nil
	}
	addr, fragment, hasFragment := strings.Cut(body, "#")
	addr, query, _ := strings.Cut(addr, "?")
	q, err := url.ParseQuery(query)
	if err != nil || !shareNormalize(q) {
		return nil
	}
	if hasFragment {
		fragment, err = url.PathUnescape(fragment)
		if err != nil || !utf8.ValidString(fragment) {
			return nil
		}
	}
	var user, pass string
	var paired bool
	if scheme == "ss" && !strings.Contains(addr, "@") {
		b, err := shareDecode(addr)
		if err != nil {
			return nil
		}
		i := bytes.LastIndexByte(b, '@')
		if i < 0 {
			return nil
		}
		user, pass, paired = strings.Cut(string(b[:i]), ":")
		addr = string(b[i+1:])
	}
	// Hysteria 2 also accepts comma-separated port ranges in the authority.
	var ports string
	if scheme == "hysteria2" {
		if i := strings.LastIndexByte(addr, ':'); i > strings.LastIndexByte(addr, '@') && i > strings.LastIndexByte(addr, ']') {
			s := strings.TrimSuffix(addr[i+1:], "/")
			if strings.ContainsAny(s, ",-") {
				for _, part := range strings.Split(s, ",") {
					lo, hi, ranged := strings.Cut(part, "-")
					n, err := strconv.ParseUint(lo, 10, 16)
					if err != nil || n == 0 {
						return nil
					}
					if ranged {
						m, e := strconv.ParseUint(hi, 10, 16)
						if e != nil || m < n {
							return nil
						}
					}
				}
				ports = s
				addr = addr[:i+1] + strings.FieldsFunc(s, func(c rune) bool { return c == '-' || c == ',' })[0]
			}
		}
	}
	u, err := url.Parse(scheme + "://" + addr)
	if err != nil || u.Hostname() == "" || u.Path != "" && u.Path != "/" || strings.HasSuffix(u.Host, ":") {
		return nil
	}
	if u.User != nil {
		user = u.User.Username()
		pass, paired = u.User.Password()
	}
	if (scheme == "ss" || scheme == "socks5") && user != "" && !paired {
		b, err := shareDecode(user)
		if err != nil {
			return nil
		}
		user, pass, paired = strings.Cut(string(b), ":")
		if !paired {
			return nil
		}
	}
	if !utf8.ValidString(user+pass) || strings.IndexFunc(user+pass, unicode.IsControl) >= 0 {
		return nil
	}
	host, port := u.Hostname(), u.Port()
	if scheme == "vless" {
		host, port = vlessAddress(host, port)
	}
	if port == "" && (scheme == "hysteria2" || scheme == "hysteria") {
		port = "443"
	}
	n, err := strconv.ParseUint(port, 10, 16)
	if err != nil || n == 0 {
		return nil
	}
	p := shareNode{"type": scheme, "server": host, "port": int(n), "name": fragment}
	if scheme != "socks5" {
		p["udp"] = true
	}
	switch scheme {
	case "ss":
		p["cipher"], p["password"] = user, pass
		if q.Get("uot") == "true" {
			p["udp-over-tcp"] = true
		}
		if plugin := q.Get("plugin"); plugin != "" && !sharePlugin(p, plugin) {
			return nil
		}
	case "socks5":
		p.put("username", user)
		p.put("password", pass)
		if q.Get("udp") == "1" || q.Get("udp") == "true" {
			p["udp"] = true
		}
	case "tuic":
		if paired {
			p["uuid"], p["password"] = user, pass
		} else {
			p["token"] = user
		}
		p.put("congestion-controller", shareFirst(q.Get("congestion_control"), q.Get("congestion-control")))
		p.put("udp-relay-mode", shareFirst(q.Get("udp_relay_mode"), q.Get("udp-relay-mode")))
		if q.Get("disable_sni") == "true" {
			// Concord's TUIC implementation sets skip_cert_verify when
			// disabling SNI. Require either a pin or explicit consent.
			if q.Get("insecure") == "false" || !q.Has("pin") && q.Get("insecure") != "true" {
				return nil
			}
			p["disable-sni"] = true
		}
	case "hysteria":
		if paired || user != "" && q.Get("auth") != "" && user != q.Get("auth") {
			return nil
		}
		p.put("auth-str", shareFirst(q.Get("auth"), user))
		p.put("protocol", q.Get("protocol"))
		p.put("obfs", q.Get("obfs"))
		up, down := shareFirst(q.Get("up"), q.Get("upmbps")), shareFirst(q.Get("down"), q.Get("downmbps"))
		if strings.TrimSpace(up) == "" || strings.TrimSpace(down) == "" {
			return nil
		}
		p["up"], p["down"] = up, down
		p.put("ports", q.Get("mport"))
	case "hysteria2":
		// url.Parse has decoded the two fields once, preserving literal
		// plus signs. HY2 uses the whole userinfo including its separator.
		if u.User == nil || user == "" && !paired {
			return nil
		}
		if paired {
			user += ":" + pass
		}
		p["password"] = user
		p.put("obfs", q.Get("obfs"))
		p.put("obfs-password", q.Get("obfs-password"))
		p.put("ports", shareFirst(ports, q.Get("mport")))
		p.put("up", q.Get("up"))
		p.put("down", q.Get("down"))
	case "anytls":
		if paired {
			user = pass
		}
		p["password"] = user
	case "trojan":
		// Trojan carries a single username; a literal colon is %3A.
		if paired && pass != "" {
			return nil
		}
		p["password"] = user
		if !shareTransport(p, q) {
			return nil
		}
	case "vless", "vmess":
		if paired {
			return nil
		}
		p["uuid"] = user
		if scheme == "vmess" {
			aid, err := strconv.ParseUint(shareFirst(q.Get("aid"), q.Get("alterId"), "0"), 10, 16)
			if err != nil {
				return nil
			}
			p["alterId"], p["cipher"] = int(aid), shareFirst(q.Get("encryption"), q.Get("scy"), "auto")
		} else {
			p.put("flow", strings.ToLower(q.Get("flow")))
			p.put("encryption", q.Get("encryption"))
		}
		if !shareTransport(p, q) {
			return nil
		}
	}
	if !shareTLS(p, q) {
		return nil
	}
	return p
}

var shareSeparators = strings.NewReplacer("-", "", "_", "")

func shareOptionName(k string) string { return strings.ToLower(shareSeparators.Replace(k)) }

// Keep harmless extension fields out of the profile, but reject unrecognized
// identity mechanisms instead of falling back to a less restrictive policy.
func shareIdentityOption(k string) bool {
	for _, word := range []string{"pin", "hpkp", "pcs", "fingerprint", "cert", "reality", "publickey", "privatekey", "shortid", "pbk", "x25519", "supportx25519", "mlkem", "mldsa", "echconfig", "insecure", "verify", "tlssettings", "security", "downloadsettings", "spki", "password", "uuid", "token", "clientfingerprint", "tlsverify", "allowinsecure"} {
		if strings.HasPrefix(k, word) {
			return true
		}
	}
	return strings.Contains(k, "cert") || strings.Contains(k, "pinsha") || strings.HasSuffix(k, "pin") || k == "ech" || k == "ca" || k == "pqv" || k == "sni" || k == "sid" || k == "tls" || k == "fp" || k == "servername" || k == "disablesni"
}

// Collapse equivalent spellings before any Get. Repeated values must agree,
// including options carried in a VMess JSON object.
func shareNormalize(q url.Values) bool {
	canonical := url.Values{}
	for raw, vs := range q {
		if !utf8.ValidString(raw) || strings.TrimSpace(raw) != raw || strings.IndexFunc(raw, unicode.IsControl) >= 0 {
			return false
		}
		for _, v := range vs {
			if !utf8.ValidString(v) || strings.IndexFunc(v, unicode.IsControl) >= 0 {
				return false
			}
			key := raw
			opt := shareOptionName(raw)
			switch opt {
			case "hpkp", "pcs", "pinsha256", "fingerprint":
				key = "pin"
				h := strings.ReplaceAll(v, ":", "")
				if len(h) != 64 {
					return false
				}
				if _, err := hex.DecodeString(h); err != nil {
					return false
				}
				if canonical.Has(key) {
					if !strings.EqualFold(strings.ReplaceAll(canonical.Get(key), ":", ""), h) {
						return false
					}
					continue
				}
			case "fp", "clientfingerprint":
				key = "fp"
				v = strings.ToLower(v)
			case "sni", "peer", "servername":
				key = "sni"
			case "pbk", "publickey":
				if v == "" {
					return false
				}
				key = "pbk"
			case "sid", "shortid":
				key = "sid"
			case "security", "tls":
				key = "security"
				switch strings.ToLower(v) {
				case "1", "true", "tls", "xtls":
					v = "tls"
				case "false", "0", "none":
					v = "none"
				case "reality":
					v = "reality"
				case "":
					continue
				default:
					return false
				}
			case "insecure", "allowinsecure", "skipcertverify", "supportx25519mlkem768", "disablesni", "uot", "udpovertcp":
				key = "insecure"
				switch opt {
				case "supportx25519mlkem768":
					key = "support-x25519mlkem768"
				case "disablesni":
					key = "disable_sni"
				case "uot", "udpovertcp":
					key = "uot"
				}
				b, err := strconv.ParseBool(v)
				if err != nil {
					return false
				}
				v = strconv.FormatBool(b)
			case "packetencoding":
				key = "packetEncoding"
			default:
				if shareIdentityOption(opt) && v != "" {
					return false
				}
			}
			if canonical.Has(key) && canonical.Get(key) != v {
				return false
			}
			canonical.Set(key, v)
		}
	}
	clear(q)
	for k, vs := range canonical {
		q[k] = vs
	}
	return true
}

func shareTLS(p shareNode, q url.Values) bool {
	kind := p["type"]
	if kind != "hysteria" && q.Get("auth") != "" {
		return false
	}
	v := kind == "vmess" || kind == "vless"
	security := q.Get("security")
	pbk, sid := q.Get("pbk"), q.Get("sid")
	const pq = "support-x25519mlkem768"
	reality := security == "reality" || pbk != "" || sid != "" || q.Has(pq)
	if q.Get("disable_sni") == "true" && kind != "tuic" {
		return false
	}
	if kind == "ss" || kind == "ssr" {
		return !reality && security != "tls" && !q.Has("pin") && !q.Has("insecure") && q.Get("sni") == "" && q.Get("fp") == ""
	}
	if v || kind == "socks5" {
		if security == "tls" || security == "reality" || reality && security == "" {
			p["tls"] = true
		}
		if p["tls"] != true && (q.Has("pin") || reality) {
			return false
		}
	} else if security == "none" {
		return false
	}
	key := "sni"
	if v {
		key = "servername"
	}
	p.put(key, q.Get("sni"))
	fp := q.Get("fp")
	if kind == "trojan" || v && p["tls"] == true {
		fp = shareFirst(fp, "chrome")
	}
	if reality {
		// A successful REALITY handshake authenticates the peer by its
		// public key. The ordinary chain verifier only runs on fallback.
		if !v && kind != "trojan" || security == "none" || q.Has("pin") {
			return false
		}
		raw, err := base64.RawURLEncoding.Strict().DecodeString(pbk)
		if err != nil || len(raw) != 32 || bytes.Equal(raw, make([]byte, 32)) || len(sid) > 16 {
			return false
		}
		if _, err = hex.DecodeString(sid); err != nil {
			return false
		}
		switch fp {
		case "chrome", "firefox", "safari", "ios", "android", "edge", "360", "qq", "random", "chrome120", "firefox120", "safari16",
			"chrome_psk", "chrome_psk_shuffle", "chrome_padding_psk_shuffle", "chrome_pq", "chrome_pq_psk", "randomized":
		default:
			return false
		}
		o := map[string]any{"public-key": pbk, "short-id": sid}
		if q.Has(pq) {
			o[pq] = q.Get(pq) == "true"
		}
		p["reality-opts"] = o
	}
	p.put("client-fingerprint", fp)
	p.put("fingerprint", q.Get("pin"))
	if a := q.Get("alpn"); a != "" {
		p["alpn"] = strings.Split(a, ",")
	}
	if q.Get("insecure") == "true" {
		p["skip-cert-verify"] = true
	}
	return true
}

func sharePlugin(p shareNode, plugin string) bool {
	name, params, _ := strings.Cut(plugin, ";")
	switch name {
	case "obfs", "obfs-local", "simple-obfs", "simple-obfs-local":
		name = "obfs"
	case "v2ray-plugin", "gost-plugin", "shadow-tls":
	default:
		return false
	}
	opts := map[string]any{}
	for _, part := range strings.Split(params, ";") {
		if part == "" {
			continue
		}
		k, s, pair := strings.Cut(part, "=")
		var value any = s
		switch k {
		case "obfs", "mode":
			k = "mode"
		case "obfs-host", "host":
			k = "host"
		case "tls", "mux", "skip-cert-verify":
			if !pair {
				s = "true"
			}
			b, err := strconv.ParseBool(s)
			if err != nil {
				return false
			}
			value = b
		case "path", "password", "version":
		default:
			if shareIdentityOption(shareOptionName(k)) {
				return false
			}
			continue
		}
		if old, ok := opts[k]; ok && old != value {
			return false
		}
		opts[k] = value
	}
	switch name {
	case "obfs":
		if opts["mode"] != "http" && opts["mode"] != "tls" {
			return false
		}
	case "v2ray-plugin", "gost-plugin":
		if opts["mode"] == nil {
			opts["mode"] = "websocket"
		}
		if opts["mode"] != "websocket" {
			return false
		}
	}
	p["plugin"], p["plugin-opts"] = name, opts
	return true
}

func shareTransport(p shareNode, q url.Values) bool {
	if p["type"] != "trojan" {
		switch strings.ToLower(q.Get("packetEncoding")) {
		case "none":
		case "packet", "packetaddr", "packet-addr":
			p["packet-addr"] = true
		case "", "xudp":
			p["xudp"] = true
		default:
			return false
		}
	}
	host, path := q.Get("host"), q.Get("path")
	ed, err := strconv.ParseUint(shareFirst(q.Get("ed"), "0"), 10, 31)
	if err != nil {
		return false
	}
	network := strings.ToLower(shareFirst(q.Get("type"), q.Get("net"), "tcp"))
	if (network == "tcp" || network == "raw") && strings.EqualFold(q.Get("headerType"), "http") {
		network = "http"
	} else if network == "http" {
		network = "h2"
	}
	if p["type"] == "trojan" && (network == "http" || network == "h2") {
		return false
	}
	switch network {
	case "tcp", "raw":
		network = "tcp"
	case "ws", "httpupgrade":
		opts := map[string]any{"path": shareFirst(path, "/")}
		if host != "" {
			opts["headers"] = map[string]string{"Host": host}
		}
		if network == "httpupgrade" {
			network = "ws"
			opts["v2ray-http-upgrade"] = true
			if q.Get("ed") != "" {
				opts["v2ray-http-upgrade-fast-open"] = true
			}
		} else if ed > 0 {
			opts["max-early-data"] = int(ed)
			opts["early-data-header-name"] = "Sec-WebSocket-Protocol"
		}
		if header := q.Get("eh"); header != "" {
			opts["early-data-header-name"] = header
		}
		p["ws-opts"] = opts
	case "grpc":
		p["grpc-opts"] = map[string]string{"grpc-service-name": shareFirst(q.Get("serviceName"), path)}
	case "h2", "http":
		opts := map[string]any{}
		if network == "h2" {
			if host != "" {
				opts["host"] = []string{host}
			}
			opts["path"] = shareFirst(path, "/")
		} else {
			if host != "" {
				opts["headers"] = map[string][]string{"Host": {host}}
			}
			opts["path"] = []string{shareFirst(path, "/")}
			if method := q.Get("method"); method != "" {
				opts["method"] = method
			}
		}
		p[network+"-opts"] = opts
	case "xhttp":
		opts := shareNode{}
		for _, field := range []string{"host", "path", "mode"} {
			opts.put(field, q.Get(field))
		}
		if extra := q.Get("extra"); extra != "" && !shareXHTTP(opts, extra) {
			return false
		}
		p["xhttp-opts"] = opts
	default:
		return false
	}
	p["network"] = network
	return true
}

var shareXHTTPText = map[string]string{
	"sessionPlacement": "session-placement", "sessionIDPlacement": "session-placement",
	"sessionKey": "session-key", "sessionIDKey": "session-key",
	"sessionIDTable": "session-table", "sessionIDLength": "session-length",
	"xPaddingBytes": "x-padding-bytes", "xPaddingKey": "x-padding-key",
	"xPaddingHeader": "x-padding-header", "xPaddingPlacement": "x-padding-placement",
	"xPaddingMethod": "x-padding-method", "uplinkHTTPMethod": "uplink-http-method",
	"seqPlacement": "seq-placement", "seqKey": "seq-key",
	"uplinkDataPlacement": "uplink-data-placement", "uplinkDataKey": "uplink-data-key",
}

func shareXHTTPReuse(raw json.RawMessage) shareNode {
	var fields map[string]json.RawMessage
	if json.Unmarshal(raw, &fields) != nil || fields == nil {
		return nil
	}
	reuse := shareNode{}
	for key, val := range fields {
		if shareIdentityOption(shareOptionName(key)) {
			return nil
		}
		if key == "hKeepAlivePeriod" {
			var n int64
			if json.Unmarshal(val, &n) != nil {
				return nil
			}
			reuse["h-keep-alive-period"] = n
			continue
		}
		dst := map[string]string{
			"maxConnections": "max-connections", "maxConcurrency": "max-concurrency",
			"cMaxReuseTimes": "c-max-reuse-times", "hMaxRequestTimes": "h-max-request-times",
			"hMaxReusableSecs": "h-max-reusable-secs",
		}[key]
		if dst == "" {
			continue
		}
		var text string
		if json.Unmarshal(val, &text) != nil {
			if _, err := strconv.ParseInt(string(val), 10, 64); err != nil {
				return nil
			}
			text = string(val)
		}
		reuse.put(dst, text)
	}
	return reuse
}

// XHTTP may carry another TLS endpoint. Do not import split connections
// until both sets of credentials can be checked independently.
func shareXHTTP(opts shareNode, text string) bool {
	var extra map[string]json.RawMessage
	if json.Unmarshal([]byte(text), &extra) != nil || extra == nil {
		return false
	}
	for key, raw := range extra {
		switch key {
		case "downloadSettings", "tlsSettings", "realitySettings":
			return false
		case "xmux":
			reuse := shareXHTTPReuse(raw)
			if reuse == nil {
				return false
			}
			if len(reuse) > 0 {
				opts["reuse-settings"] = reuse
			}
		case "headers":
			var h map[string]string
			if json.Unmarshal(raw, &h) != nil {
				return false
			}
			for k, v := range h {
				if strings.IndexFunc(k+v, unicode.IsControl) >= 0 {
					return false
				}
			}
			opts["headers"] = h
		case "noGRPCHeader", "xPaddingObfsMode":
			var b bool
			if json.Unmarshal(raw, &b) != nil {
				return false
			}
			dst := "no-grpc-header"
			if key == "xPaddingObfsMode" {
				dst = "x-padding-obfs-mode"
			}
			opts[dst] = b
		case "uplinkChunkSize", "scMaxEachPostBytes", "scMinPostsIntervalMs":
			var n int64
			if json.Unmarshal(raw, &n) != nil || n < 0 {
				return false
			}
			opts[map[string]string{"uplinkChunkSize": "uplink-chunk-size", "scMaxEachPostBytes": "sc-max-each-post-bytes", "scMinPostsIntervalMs": "sc-min-posts-interval-ms"}[key]] = n
		default:
			if shareIdentityOption(shareOptionName(key)) {
				return false
			}
			dst := shareXHTTPText[key]
			if dst == "" {
				continue
			}
			var s string
			if json.Unmarshal(raw, &s) != nil {
				if key != "sessionIDLength" {
					return false
				}
				if _, err := strconv.ParseUint(string(raw), 10, 32); err != nil {
					return false
				}
				s = string(raw)
			}
			if strings.IndexFunc(s, unicode.IsControl) >= 0 || opts[dst] != nil && opts[dst] != s {
				return false
			}
			opts.put(dst, s)
		}
	}
	return true
}

func shareVMess(body string) shareNode {
	text, frag, _ := strings.Cut(body, "#")
	b, err := shareDecode(text)
	if err != nil {
		return nil
	}
	// Preserve repeated JSON keys for the same conflict checks as URL
	// parameters. Unmarshalling directly into a map would keep only the last.
	d := json.NewDecoder(bytes.NewReader(b))
	if token, err := d.Token(); err != nil || token != json.Delim('{') {
		return nil
	}
	q := url.Values{}
	for d.More() {
		key, err := d.Token()
		k, ok := key.(string)
		var v json.RawMessage
		if err != nil || !ok || d.Decode(&v) != nil {
			return nil
		}
		if string(v) == "null" {
			if shareIdentityOption(shareOptionName(k)) {
				return nil
			}
			continue
		}
		var s string
		if v[0] == '"' {
			if json.Unmarshal(v, &s) != nil {
				return nil
			}
		} else if k == "alpn" && v[0] == '[' {
			var list []string
			if json.Unmarshal(v, &list) != nil {
				return nil
			}
			s = strings.Join(list, ",")
		} else if v[0] == '{' || v[0] == '[' {
			if k != "extra" {
				return nil
			}
			s = string(v)
		} else {
			s = string(v)
		}
		// Legacy JSON also uses security for the VMess payload cipher.
		if k == "security" {
			switch s {
			case "auto", "aes-128-gcm", "chacha20-poly1305", "aes-128-cfb", "zero":
				k = "scy"
			}
		}
		q.Add(k, s)
	}
	if token, err := d.Token(); err != nil || token != json.Delim('}') || d.Decode(new(json.RawMessage)) != io.EOF || !shareNormalize(q) {
		return nil
	}
	q.Set("headerType", q.Get("type"))
	q.Del("type")
	if strings.EqualFold(q.Get("headerType"), "http") {
		q.Set("net", "tcp")
	}
	if strings.EqualFold(q.Get("net"), "ws") || strings.EqualFold(q.Get("net"), "httpupgrade") {
		if path, err := url.Parse(q.Get("path")); err == nil && path.RawQuery != "" {
			params, err := url.ParseQuery(path.RawQuery)
			if err != nil {
				return nil
			}
			for _, k := range []string{"ed", "eh"} {
				if val := params.Get(k); val != "" {
					if q.Has(k) && q.Get(k) != val || strings.IndexFunc(val, unicode.IsControl) >= 0 {
						return nil
					}
					q.Set(k, val)
				}
			}
			if params.Has("ed") {
				params.Del("ed")
				path.RawQuery = params.Encode()
				q.Set("path", path.String())
			}
		}
	}
	name, err := url.PathUnescape(frag)
	if err != nil {
		return nil
	}
	port, err := strconv.ParseUint(q.Get("port"), 10, 16)
	if err != nil {
		return nil
	}
	aid, err := strconv.ParseUint(shareFirst(q.Get("aid"), "0"), 10, 16)
	if err != nil {
		return nil
	}
	p := shareNode{"name": shareFirst(name, q.Get("ps")), "type": "vmess", "server": q.Get("add"), "port": int(port), "uuid": q.Get("id"), "cipher": shareFirst(q.Get("scy"), "auto"), "alterId": int(aid), "udp": true}
	if !shareTLS(p, q) || !shareTransport(p, q) {
		return nil
	}
	return p
}

func shareSSR(body string) shareNode {
	b, err := shareDecode(body)
	if err != nil {
		return nil
	}
	addr, query, _ := strings.Cut(string(b), "/?")
	q, err := url.ParseQuery(strings.ReplaceAll(query, "+", "%2B"))
	if err != nil || !shareNormalize(q) {
		return nil
	}
	fields := strings.Split(addr, ":")
	i := len(fields) - 5
	if i < 1 {
		return nil
	}
	port, err := strconv.ParseUint(fields[i], 10, 16)
	if err != nil {
		return nil
	}
	pass, err := shareDecode(fields[i+4])
	if err != nil {
		return nil
	}
	p := shareNode{"type": "ssr", "server": strings.Trim(strings.Join(fields[:i], ":"), "[]"), "port": int(port), "protocol": fields[i+1], "cipher": fields[i+2], "obfs": fields[i+3], "password": string(pass), "udp": true}
	if !shareTLS(p, q) {
		return nil
	}
	for k, key := range map[string]string{"remarks": "name", "obfsparam": "obfs-param", "protoparam": "protocol-param"} {
		data, err := shareDecode(q.Get(k))
		if err != nil {
			return nil
		}
		p.put(key, string(data))
	}
	return p
}
