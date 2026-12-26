// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"bytes"
	"context"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strings"
	"unicode"
	"unicode/utf8"

	"gopkg.in/yaml.v3"
)

func pmEditorText(b []byte) bool {
	if len(b) > pmEditorLimit || len(bytes.TrimSpace(b)) == 0 || !utf8.Valid(b) || bytes.IndexByte(b, 0) >= 0 {
		return false
	}
	lines := 1
	var prev rune
	for _, r := range string(b) {
		if strings.ContainsRune("\r\n\u0085\u2028\u2029\v\f", r) && !(prev == '\r' && r == '\n') {
			lines++
		}
		prev = r
	}
	return lines <= 32768
}

// Remote YAML becomes a persistent input to yq, the pre-mixin test and
// Concord. Check the original document, not just the fields surviving
// conversion. Do not silently rewrite an editor save or archive restore.
func pmSafeNode(n *yaml.Node, parent string) bool {
	if n.Kind == yaml.AliasNode || n.Anchor != "" || n.Style&yaml.TaggedStyle != 0 {
		return false
	}
	switch n.Kind {
	case yaml.MappingNode:
		for i := 0; i < len(n.Content); i += 2 {
			k, v := n.Content[i], n.Content[i+1]
			if k.Kind != yaml.ScalarNode || k.ShortTag() != "!!str" || k.Value == "<<" ||
				k.Value != strings.TrimSpace(k.Value) || !pmSafeNode(k, "") {
				return false
			}
			key := profileKey(k.Value)
			compact := strings.ReplaceAll(key, "-", "")
			switch compact {
			case "script", "scripts", "exec", "execute", "command", "cmd", "shell", "plugin", "pluginopts",
				"binary", "program", "args", "hook", "providerpath", "pathinbundle", "filename", "file",
				"ca", "cert", "key", "privatekey", "clientkey", "clientcert", "clientcertificate",
				"tlskey", "tlscert", "certificate", "listen", "listeners", "tun", "externalui", "externalcontroller":
				return false
			case "path":
				// Only an HTTP request target, never a provider cache path.
				if (parent != "ws-opts" && parent != "http-opts" && parent != "h2-opts") ||
					v.Kind != yaml.ScalarNode || !strings.HasPrefix(v.Value, "/") ||
					strings.Contains(v.Value[1:], "/") || strings.ContainsAny(v.Value, "%?#") {
					return false
				}
			}
			if strings.HasSuffix(compact, "file") && key != "profile" || strings.HasSuffix(compact, "path") && compact != "path" ||
				!pmSafeNode(v, key) {
				return false
			}
		}
	case yaml.SequenceNode:
		for _, child := range n.Content {
			if !pmSafeNode(child, parent) {
				return false
			}
		}
	case yaml.ScalarNode:
		v := strings.ToLower(strings.TrimSpace(n.Value))
		if strings.IndexFunc(n.Value, unicode.IsControl) >= 0 || strings.ContainsAny(v, "\\`") ||
			strings.Contains(v, "$(") || strings.Contains(v, "${") || strings.Contains(v, "../") ||
			strings.Contains(v, "/etc/kakushi") || strings.Contains(v, "file:") ||
			strings.HasPrefix(v, ".") && (v == ".." || strings.HasPrefix(v, "./")) ||
			strings.HasPrefix(v, "~") || strings.HasPrefix(v, "/") && parent != "path" ||
			strings.Contains(v, "://") && !(strings.HasPrefix(v, "https://") || strings.HasPrefix(v, "http://") ||
				strings.HasPrefix(v, "tls://") || strings.HasPrefix(v, "quic://")) {
			return false
		}
		if parent == "type" {
			switch v {
			case "ss", "ssr", "vmess", "vless", "trojan", "hysteria", "hysteria2", "tuic", "anytls",
				"socks5", "http", "snell", "direct", "reject", "select", "url-test", "fallback",
				"load-balance", "relay", "inline", "none":
			default:
				return false
			}
		}
		if strings.Contains(strings.ReplaceAll(v, " ", ""), "script,") {
			return false
		}
	default:
		return false
	}
	return true
}

func pmYAML(raw []byte) bool {
	if len(raw) == 0 || len(raw) > fullLimit || !utf8.Valid(raw) || bytes.IndexByte(raw, 0) >= 0 {
		return false
	}
	// Bound node-heavy inputs before constructing yaml.Node trees.
	separators := 0
	for _, b := range raw {
		switch b {
		case '\n', '\r', ',', ':', '[', '{':
			separators++
		}
	}
	if separators > 200000 {
		return false
	}
	root, src, err := parseProfile(raw, fullLimit)
	if err != nil || !pmSafeNode(root, "") {
		return false
	}
	// Only routing data and ordinary client defaults. Service management,
	// certificates, additional listeners and shared filesystem paths stay local.
	for k, v := range src {
		switch k {
		case "proxies", "proxy-groups", "proxy-providers", "rule-providers", "rules", "sub-rules",
			"mode", "log-level", "ipv6", "unified-delay", "tcp-concurrent", "find-process-mode",
			"disable-keep-alive", "keep-alive-idle", "keep-alive-interval", "dns", "hosts", "sniffer",
			"port", "mixed-port", "socks-port":
		case "allow-lan":
			if v != false {
				return false
			}
		case "profile":
			fields, ok := profileFields(v)
			if !ok {
				return false
			}
			for name, flag := range fields {
				if _, ok := flag.(bool); !ok || name != "store-selected" && name != "store-fake-ip" {
					return false
				}
			}
		default:
			return false
		}
	}
	proxies, _ := src["proxies"].([]any)
	providers, _ := src["proxy-providers"].(map[string]any)
	rules, _ := src["rules"].([]any)
	// A provider may itself be named "ws-opts". Do not interpret its path
	// as a WebSocket target. sanitizeProviders strips paths from the parsed
	// map only; the persistent YAML must never contain them in the first place.
	for _, key := range []string{"proxy-providers", "rule-providers"} {
		entries, _ := src[key].(map[string]any)
		for _, entry := range entries {
			fields, ok := profileFields(entry)
			if !ok {
				return false
			}
			if _, exists := fields["path"]; exists {
				return false
			}
		}
	}
	return len(proxies)+len(providers)+len(rules) > 0 &&
		sanitizeProviders(src["proxy-providers"]) == nil && sanitizeProviders(src["rule-providers"]) == nil
}

type pmUpload struct {
	name, stage, target string
	raw                 []byte
	info                os.FileInfo
}

func (u *pmUpload) prepare(ctx context.Context, s pmStore, dir *os.Root) string {
	if ctx.Err() != nil || !pmYAML(u.raw) {
		return "invalid"
	}
	stage := ".pm-" + randomKey()
	f, err := dir.OpenFile(stage, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return "failed"
	}
	u.stage = stage
	if _, err = f.Write(u.raw); err == nil {
		err = f.Sync()
	}
	if err == nil {
		u.info, err = f.Stat()
	}
	if closeErr := f.Close(); err != nil || closeErr != nil {
		return "failed"
	}
	path := s.home + "/profiles/" + stage
	if ctx.Err() != nil || !pmDirect(path) || s.check(ctx, path) != nil {
		return "invalid"
	}
	return ""
}

func pmNewName(dir *os.Root, name, active string, reserved map[string]bool) string {
	ext := filepath.Ext(name)
	if !strings.EqualFold(ext, ".yaml") && !strings.EqualFold(ext, ".yml") {
		ext = ""
	}
	for i := 1; i <= 1024; i++ {
		label := name
		if i > 1 {
			label = fmt.Sprintf("%s (%d)%s", strings.TrimSuffix(name, ext), i, ext)
		}
		if !pmValidName(label) {
			return ""
		}
		file := pmFilename(label)
		if reserved[file] || active == "file:"+file {
			continue
		}
		if _, err := dir.Lstat(file); os.IsNotExist(err) {
			reserved[file] = true
			return file
		}
	}
	return ""
}

func (s pmStore) publish(ctx context.Context, conn net.Conn, q pmRequest, r pmRow, uploads []pmUpload) string {
	base := s.home + "/profiles"
	if !pmDirect(s.home) || os.MkdirAll(base, 0700) != nil || !pmDirect(base) {
		return "failed"
	}
	dir, err := os.OpenRoot(base)
	if err != nil {
		return "failed"
	}
	defer dir.Close()
	var release func()
	defer func() {
		for _, u := range uploads {
			if u.stage != "" {
				dir.Remove(u.stage)
			}
		}
		if release != nil {
			release()
		}
	}()
	for i := range uploads {
		if q.op == "profiles.write" && !pmEditorText(uploads[i].raw) {
			return "invalid"
		}
		if code := uploads[i].prepare(ctx, s, dir); code != "" {
			return code
		}
	}
	if q.op == "profiles.restore" {
		if ctx.Err() != nil || !pmFrame(conn, pmJSON{"validated": true}) {
			return "abort"
		}
		if !pairAck(conn) || ctx.Err() != nil {
			return "denied"
		}
	}
	// Resolve again after an upload or approval wait. A LuCI save, selection
	// change or restart must invalidate the controller's earlier snapshot.
	var code string
	release, code = s.begin(ctx, q.op)
	if code != "" {
		return code
	}
	c, code := s.catalog(ctx)
	if code != "" {
		return code
	}
	if _, code := c.resolve(q); code != "" {
		return code
	}
	reserved := make(map[string]bool)
	for i := range uploads {
		u := &uploads[i]
		info, err := dir.Lstat(u.stage)
		if err != nil || !pmRegular(info) || pcFileRevision(info) != pcFileRevision(u.info) || ctx.Err() != nil {
			return "stale"
		}
		if q.op == "profiles.write" {
			old := filepath.Base(r.Path)
			if info, err := dir.Lstat(old); err != nil || !r.matches(info) {
				return "stale"
			}
			if ctx.Err() != nil || dir.Rename(u.stage, old) != nil {
				return "failed"
			}
			return ""
		}
		u.target = pmNewName(dir, u.name, c.active, reserved)
		if u.target == "" {
			return "local"
		}
	}
	// Link provides atomic no-clobber publication. On partial failure only
	// remove links still pointing to our own private staging inodes.
	for i, u := range uploads {
		if ctx.Err() != nil || dir.Link(u.stage, u.target) != nil {
			for _, done := range uploads[:i] {
				if info, e := dir.Lstat(done.target); e == nil && os.SameFile(info, done.info) {
					dir.Remove(done.target)
				}
			}
			return "failed"
		}
	}
	return ""
}
