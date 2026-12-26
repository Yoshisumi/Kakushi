// SPDX-License-Identifier: GPL-3.0-only
// The nikki-* prepend order and sniff.port translation follow OpenWrt-nikki
// 2026.12.12 (nikki/files/nikki.init and ucode/mixin.uc, GPL-3.0-or-later).
package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"time"
	"unicode"

	"gopkg.in/yaml.v3"
)

const (
	dataDir        = "/etc/kakushi"
	runDir         = "/var/run/kakushi"
	profilePath    = dataDir + "/profile.yaml"
	executable     = "/usr/libexec/kakushi/concord"
	controllerPort = 9090
	profileLimit   = 1 << 20
	tproxyPort     = 27893
	renderLimit    = 4 << 20
)

var controller = "127.0.0.1:" + strconv.Itoa(controllerPort)

func randomKey() string {
	var b [32]byte
	rand.Read(b[:])
	return hex.EncodeToString(b[:])
}

func atomicWrite(name string, data []byte) error {
	f, err := os.CreateTemp(filepath.Dir(name), ".new-")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	_, err = f.Write(data)
	if err == nil {
		err = f.Sync()
	}
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	return os.Rename(f.Name(), name)
}

func download(ctx context.Context, raw string, limit int64) ([]byte, error) {
	fail := errors.New("HTTPS 下载失败或文件过大")
	u, err := url.Parse(raw)
	if err != nil || u.Scheme != "https" || u.Hostname() == "" || u.User != nil {
		return nil, fail
	}
	client := http.Client{Timeout: 90 * time.Second, CheckRedirect: func(r *http.Request, via []*http.Request) error {
		if len(via) >= 5 || r.URL.Scheme != "https" || r.URL.User != nil {
			return fail
		}
		return nil
	}}
	req, err := http.NewRequestWithContext(ctx, "GET", raw, nil)
	if err != nil {
		return nil, fail
	}
	req.Header.Set("User-Agent", "Kakushi-OpenWrt/0.2.0 (Clash)")
	resp, err := client.Do(req)
	if err != nil {
		return nil, fail
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 || resp.ContentLength > limit {
		return nil, fail
	}
	b, err := io.ReadAll(io.LimitReader(resp.Body, limit+1))
	if err != nil || len(b) == 0 || int64(len(b)) > limit {
		return nil, fail
	}
	return b, nil
}

// Charge aliases before decoding them. A short list of references to a long
// scalar can otherwise grow past the output limit inside json.Marshal.
func fitsProfile(n *yaml.Node, depth int, remaining *int) bool {
	if n == nil || depth > 64 || n.ShortTag() == "!!binary" {
		return false
	}
	*remaining -= 24 + len(n.Value)
	if *remaining < 0 {
		return false
	}
	if n.Kind == yaml.AliasNode {
		return fitsProfile(n.Alias, depth+1, remaining)
	}
	for _, child := range n.Content {
		if !fitsProfile(child, depth+1, remaining) {
			return false
		}
	}
	return true
}

func profileKey(key string) string {
	return strings.ReplaceAll(strings.ToLower(key), "_", "-")
}

// As in profile/config.go, resolve each alias in the *destination* field's
// context. Decoding the whole document into interface{} first loses "007",
// dates and exponent-shaped credentials, including those inside templates.
func profileValue(n *yaml.Node, field string) (any, bool) {
	switch n.Kind {
	case yaml.AliasNode:
		return profileValue(n.Alias, field)
	case yaml.ScalarNode:
		switch n.ShortTag() {
		case "!!null":
			return nil, true
		case "!!str", "!!timestamp":
			return n.Value, true
		case "!!int", "!!float", "!!bool":
			switch field {
			case "port":
				p, err := strconv.Atoi(n.Value)
				if err == nil {
					return p, true
				}
				return n.Value, true
			case "name", "proxies", "nikki-proxies", "use", "dialer-proxy", "empty-fallback",
				"default-selected", "proxy", "server", "server-name", "servername", "sni", "secret",
				"auth", "auth-str", "obfs", "obfs-password", "password", "username", "uuid",
				"private-key", "public-key", "pre-shared-key", "preshared-key", "short-id",
				"token", "client-id", "header", "headers":
				return n.Value, true
			}
			var value any
			err := n.Decode(&value)
			return value, err == nil
		}
	case yaml.SequenceNode:
		items := make([]any, len(n.Content))
		for i, item := range n.Content {
			v, ok := profileValue(item, field)
			if !ok {
				return nil, false
			}
			items[i] = v
		}
		return items, n.ShortTag() == "!!seq"
	case yaml.MappingNode:
		fields := make(map[string]any, len(n.Content)/2)
		var merge *yaml.Node
		for i := 0; i < len(n.Content); i += 2 {
			k, v := n.Content[i], n.Content[i+1]
			if k.Kind == yaml.AliasNode {
				k = k.Alias
			}
			if k.Kind != yaml.ScalarNode || k.ShortTag() == "!!null" {
				return nil, false
			}
			if k.ShortTag() == "!!merge" {
				if merge != nil || k.Value != "<<" {
					return nil, false
				}
				merge = v
				continue
			}
			if _, exists := fields[k.Value]; exists {
				return nil, false
			}
			key := profileKey(k.Value)
			if field == "header" || field == "headers" {
				key = field
			}
			value, ok := profileValue(v, key)
			if !ok {
				return nil, false
			}
			fields[k.Value] = value
		}
		if merge != nil {
			v, ok := profileValue(merge, field)
			if !ok {
				return nil, false
			}
			sources, list := v.([]any)
			if !list {
				sources = []any{v}
			}
			for _, source := range sources {
				m, ok := source.(map[string]any)
				if !ok {
					return nil, false
				}
				for key, value := range m {
					if _, exists := fields[key]; !exists {
						fields[key] = value
					}
				}
			}
		}
		return fields, n.ShortTag() == "!!map"
	}
	return nil, false
}

// Concord folds field names. Reject ambiguous spellings before filtering, but
// never fold user-defined names (providers, headers, domains or proxies).
func profileFields(value any) (map[string]any, bool) {
	fields, ok := value.(map[string]any)
	if !ok && value != nil {
		return nil, false
	}
	out := make(map[string]any, len(fields))
	for key, v := range fields {
		key = profileKey(key)
		if _, duplicate := out[key]; duplicate {
			return nil, false
		}
		out[key] = v
	}
	return out, true
}

func normalizeEntries(items []any, groups bool, names map[string]bool) bool {
	for i, item := range items {
		entry, ok := profileFields(item)
		name, _ := entry["name"].(string)
		kind, _ := entry["type"].(string)
		if !ok || strings.TrimSpace(name) == "" || strings.IndexFunc(name, unicode.IsControl) >= 0 ||
			names[name] || strings.TrimSpace(kind) == "" {
			return false
		}
		names[name] = true
		entry["type"] = strings.ToLower(kind)
		if groups {
			for _, key := range []string{"proxies", "use"} {
				if entry[key] == nil {
					continue
				}
				refs, ok := entry[key].([]any)
				if !ok {
					return false
				}
				for _, ref := range refs {
					if s, _ := ref.(string); strings.TrimSpace(s) == "" {
						return false
					}
				}
			}
			fallback, ok := entry["empty-fallback"].(string)
			if !ok && entry["empty-fallback"] != nil {
				return false
			}
			if strings.TrimSpace(fallback) == "" {
				entry["empty-fallback"] = "REJECT"
			}
		} else if port, exists := entry["port"]; exists {
			text, _ := port.(string)
			if n, ok := port.(int); ok {
				text = strconv.Itoa(n)
			}
			p, err := strconv.ParseUint(text, 10, 16)
			if err != nil || p == 0 {
				return false
			}
			entry["port"] = int(p)
		}
		items[i] = entry
	}
	return true
}

func normalizeRouting(src map[string]any) bool {
	names := map[string]bool{}
	for _, key := range []string{"proxies", "proxy-groups", "rules"} {
		mixin := "nikki-" + key
		if src[key] == nil && src[mixin] == nil {
			delete(src, key)
			continue
		}
		base, baseOK := src[key].([]any)
		first, firstOK := src[mixin].([]any)
		if !baseOK && src[key] != nil || !firstOK && src[mixin] != nil {
			return false
		}
		items := append(first, base...)
		delete(src, mixin)
		src[key] = items
		if key != "rules" && !normalizeEntries(items, key == "proxy-groups", names) {
			return false
		}
	}
	validRules := func(value any) bool {
		rules, ok := value.([]any)
		for _, item := range rules {
			rule, _ := item.(string)
			if !strings.Contains(rule, ",") || strings.ContainsAny(rule, "\x00\r\n") {
				return false
			}
		}
		return ok
	}
	if src["rules"] != nil && !validRules(src["rules"]) {
		return false
	}
	sub, ok := src["sub-rules"].(map[string]any)
	if !ok && src["sub-rules"] != nil {
		return false
	}
	for _, rules := range sub {
		if !validRules(rules) {
			return false
		}
	}
	return true
}

func sanitizeProviders(value any) error {
	bad := errors.New("代理或规则提供者配置无效，仅支持 http 和 inline")
	providers, ok := value.(map[string]any)
	if !ok && value != nil {
		return bad
	}
	for name, entry := range providers {
		p, ok := profileFields(entry)
		if !ok || strings.TrimSpace(name) == "" {
			return bad
		}
		kind, _ := p["type"].(string)
		kind = strings.ToLower(kind)
		switch kind {
		case "http":
			raw, _ := p["url"].(string)
			u, err := url.Parse(raw)
			if err != nil || (u.Scheme != "https" && u.Scheme != "http") || u.Hostname() == "" || u.User != nil {
				return bad
			}
		case "inline":
			payload, _ := p["payload"].([]any)
			if len(payload) == 0 {
				return bad
			}
		default:
			return bad
		}
		// Without a path Concord derives separate URL-based cache names under
		// proxies/ and rules/. No imported file may select config.yaml or a peer's cache.
		p["type"] = kind
		delete(p, "path")
		delete(p, "path-in-bundle")
		providers[name] = p
	}
	return nil
}

func domainRecovery(s map[string]any) {
	// TProxy receives IPs without corresponding router DNS mappings. Concord
	// requires a protocol list even when sniffing is enabled.
	if s["enable"] == false {
		return
	}
	if s["enable"] == nil {
		s["enable"] = true
		for key, value := range map[string]bool{"parse-pure-ip": true, "override-destination": true, "force-dns-mapping": false} {
			if s[key] == nil {
				s[key] = value
			}
		}
	}
	if modern, ok := s["sniff"].(map[string]any); s["sniff"] != nil && (!ok || len(modern) > 0) {
		return
	}
	if legacy, ok := s["sniffing"].([]any); s["sniffing"] != nil && (!ok || len(legacy) > 0) {
		return
	}
	if ports, _ := s["port-whitelist"].([]any); len(ports) > 0 {
		s["sniffing"] = []string{"TLS", "QUIC"}
		return
	}
	s["sniff"] = map[string]any{
		"TLS":  map[string]any{"ports": []int{443, 8443}},
		"QUIC": map[string]any{"ports": []int{443, 8443}},
	}
}

// Concord matches DNS policies in document order, with explicit keys before
// merged ones. Only take the order from the tree; use the decoded values.
func profileEntries(n *yaml.Node, visit func(string, *yaml.Node)) {
	if n == nil {
		return
	}
	switch n.Kind {
	case yaml.AliasNode:
		profileEntries(n.Alias, visit)
	case yaml.SequenceNode:
		for _, src := range n.Content {
			profileEntries(src, visit)
		}
	case yaml.MappingNode:
		var merge *yaml.Node
		for i := 0; i < len(n.Content); i += 2 {
			k, v := n.Content[i], n.Content[i+1]
			if k.ShortTag() == "!!merge" {
				merge = v
			} else {
				if k.Kind == yaml.AliasNode {
					k = k.Alias
				}
				visit(k.Value, v)
			}
		}
		profileEntries(merge, visit)
	}
}

func profileFieldNode(n *yaml.Node, key string) (found *yaml.Node) {
	profileEntries(n, func(k string, v *yaml.Node) {
		if found == nil && profileKey(k) == key {
			found = v
		}
	})
	return found
}

func orderProfileMap(doc *yaml.Node, section map[string]any, key string) bool {
	items, _ := section[key].(map[string]any)
	if len(items) < 2 {
		return true
	}
	raw := json.RawMessage{'{'}
	ok := true
	profileEntries(profileFieldNode(doc, key), func(name string, _ *yaml.Node) {
		v, exists := items[name]
		if !exists {
			return
		}
		value, err := json.Marshal(v)
		if err != nil {
			ok = false
			return
		}
		if len(raw) > 1 {
			raw = append(raw, ',')
		}
		label, _ := json.Marshal(name)
		raw = append(raw, label...)
		raw = append(raw, ':')
		raw = append(raw, value...)
		delete(items, name)
	})
	section[key] = append(raw, '}')
	return ok && len(items) == 0
}

func orderDNSPolicies(doc *yaml.Node, resolver map[string]any) bool {
	dns := profileFieldNode(doc, "dns")
	return orderProfileMap(dns, resolver, "nameserver-policy") &&
		orderProfileMap(dns, resolver, "proxy-server-nameserver-policy")
}

var errInvalidProfile = errors.New("无效的 Clash YAML 配置或缺少代理与规则")

func parseProfile(raw []byte, limit int) (*yaml.Node, map[string]any, error) {
	if len(raw) == 0 || len(raw) > limit {
		return nil, nil, errInvalidProfile
	}
	var doc yaml.Node
	dec := yaml.NewDecoder(bytes.NewReader(raw))
	budget := limit * 4
	if dec.Decode(&doc) != nil || len(doc.Content) != 1 || dec.Decode(new(yaml.Node)) != io.EOF ||
		doc.Content[0].Kind != yaml.MappingNode || !fitsProfile(&doc, 0, &budget) {
		return nil, nil, errInvalidProfile
	}
	root := doc.Content[0]
	value, valid := profileValue(root, "")
	src, ok := profileFields(value)
	if !valid || !ok || !normalizeRouting(src) {
		return nil, nil, errInvalidProfile
	}
	for _, key := range []string{"proxy-providers", "rule-providers"} {
		providers, ok := src[key].(map[string]any)
		if !ok && src[key] != nil {
			return nil, nil, errInvalidProfile
		}
		for name, item := range providers {
			entry, ok := profileFields(item)
			if !ok || item == nil || strings.TrimSpace(name) == "" {
				return nil, nil, errInvalidProfile
			}
			if kind, ok := entry["type"].(string); ok {
				entry["type"] = strings.ToLower(kind)
			}
			if payload, ok := entry["payload"].([]any); ok && key == "proxy-providers" &&
				!normalizeEntries(payload, false, map[string]bool{}) {
				return nil, nil, errInvalidProfile
			}
			providers[name] = entry
		}
	}
	if src["sniffer"] != nil {
		s, ok := profileFields(src["sniffer"])
		if !ok {
			return nil, nil, errInvalidProfile
		}
		protocols, _ := s["sniff"].(map[string]any)
		for protocol, item := range protocols {
			options, ok := profileFields(item)
			if !ok {
				return nil, nil, errInvalidProfile
			}
			if ports := options["port"]; ports != nil && options["ports"] == nil {
				options["ports"] = ports
			}
			delete(options, "port")
			protocols[protocol] = options
		}
		src["sniffer"] = s
	}
	if src["dns"] != nil {
		dns, ok := profileFields(src["dns"])
		if !ok {
			return nil, nil, errInvalidProfile
		}
		// mihomo defaults to GeoIP CN when fallback servers are in use.
		if fallback, _ := dns["fallback"].([]any); len(fallback) > 0 {
			filter, ok := profileFields(dns["fallback-filter"])
			if !ok {
				return nil, nil, errInvalidProfile
			}
			if filter["geoip"] == nil {
				filter["geoip"] = true
			}
			if filter["geoip"] == true && filter["geoip-code"] == nil {
				filter["geoip-code"] = "CN"
			}
			dns["fallback-filter"] = filter
		}
		src["dns"] = dns
	}
	return root, src, nil
}

func marshalProfile(doc *yaml.Node, dst map[string]any, limit int) ([]byte, error) {
	for _, key := range []string{"proxy-providers", "rule-providers", "sub-rules", "hosts"} {
		if !orderProfileMap(doc, dst, key) {
			return nil, errInvalidProfile
		}
	}
	if dns, ok := dst["dns"].(map[string]any); ok && !orderDNSPolicies(doc, dns) {
		return nil, errInvalidProfile
	}
	// JSON is a YAML subset and avoids scalar reinterpretation by another parser.
	out, err := json.Marshal(dst)
	if err != nil || len(out) > limit {
		return nil, errInvalidProfile
	}
	return out, nil
}

func renderProfile(raw []byte, secret string) ([]byte, error) {
	if secret == "" {
		return nil, errInvalidProfile
	}
	return renderFiltered(raw, secret)
}

// Only carry routing/profile data across the trust boundary. In particular a
// subscription must not be able to start a TUN, MITM server or public API.
func renderFiltered(raw []byte, secret string) ([]byte, error) {
	doc, src, err := parseProfile(raw, profileLimit)
	if err != nil {
		return nil, err
	}
	bad := errInvalidProfile
	for _, key := range []string{"proxy-providers", "rule-providers"} {
		if err := sanitizeProviders(src[key]); err != nil {
			return nil, err
		}
	}
	proxies, _ := src["proxies"].([]any)
	providers, _ := src["proxy-providers"].(map[string]any)
	rules, _ := src["rules"].([]any)
	if len(proxies)+len(providers)+len(rules) == 0 {
		return nil, bad
	}
	sniffer, ok := profileFields(src["sniffer"])
	if !ok {
		return nil, bad
	}
	domainRecovery(sniffer)
	dst := map[string]any{
		"log-level": "warning",
		"profile":   map[string]bool{"store-selected": true},
		"sniffer":   sniffer,
	}
	if secret == "" {
		dst["allow-lan"], dst["bind-address"], dst["mixed-port"] = false, "127.0.0.1", 7890
	} else {
		dst["allow-lan"], dst["bind-address"], dst["tproxy-port"] = true, "0.0.0.0", tproxyPort
		dst["external-controller"], dst["secret"] = controller, secret
	}
	for _, k := range strings.Fields(`mode ipv6 unified-delay tcp-concurrent proxies proxy-groups proxy-providers
		rule-providers rules sub-rules hosts find-process-mode disable-keep-alive keep-alive-idle keep-alive-interval`) {
		if v, ok := src[k]; ok {
			dst[k] = v
		}
	}
	if src["dns"] != nil {
		dns, ok := profileFields(src["dns"])
		if !ok {
			return nil, bad
		}
		// Only the core's internal resolver uses these settings. No DNS listener,
		// fake addresses or changes to dnsmasq.
		resolver := map[string]any{"enhanced-mode": "redir-host"}
		for _, k := range strings.Fields(`enable ipv6 ipv6-timeout prefer-h3 use-hosts use-system-hosts append-system
			respect-rules nameserver default-nameserver nameserver-policy proxy-server-nameserver
			proxy-server-nameserver-policy direct-nameserver direct-nameserver-follow-policy
			fallback fallback-filter fallback-lazy-query cache-algorithm cache-max-size`) {
			if v, ok := dns[k]; ok {
				resolver[k] = v
			}
		}
		dst["dns"] = resolver
	}
	return marshalProfile(doc, dst, renderLimit)
}

// Standalone -t can succeed even when an entire group or provider was
// disabled. Keep mixed subscriptions usable, but fail on lost policies.
// Never return the core's paths or messages: they can contain profile data.
func checkProfileReport(data []byte) error {
	var report struct {
		Warnings []struct{ Level, Code string }
	}
	if json.Unmarshal(data, &report) != nil || report.Warnings == nil {
		return errors.New("无法读取 Concord 校验结果，已保留原配置")
	}
	for _, w := range report.Warnings {
		if w.Level != "warning" {
			continue
		}
		switch w.Code {
		case "group_refused", "provider_emptied":
			return errors.New("Concord 无法使用配置中的代理组或提供者，已保留原配置")
		case "rule_unknown_script", "invalid_host":
			return errors.New("配置依赖无法加载的脚本，已保留原配置")
		case "listener_skipped", "listener_option", "out_of_range":
			return errors.New("Concord 无法按配置启用监听或端口，已保留原配置")
		}
	}
	return nil
}

func validate(ctx context.Context, raw []byte, secret string) error {
	b, err := renderProfile(raw, secret)
	if err != nil {
		return err
	}
	name := runDir + "/candidate.yaml"
	if atomicWrite(name, b) != nil {
		return errors.New("无法写入运行配置")
	}
	defer os.Remove(name)
	return checkConcord(ctx, name)
}

func checkConcord(ctx context.Context, name string) error {
	checkCtx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	fail := errors.New("Concord 校验失败，已保留原配置")
	cmd := exec.CommandContext(checkCtx, executable, "-t", "-c", name)
	stdout, err := cmd.StdoutPipe()
	if err != nil || cmd.Start() != nil {
		return fail
	}
	report, readErr := io.ReadAll(io.LimitReader(stdout, renderLimit+1))
	stdout.Close()
	if cmd.Wait() != nil || readErr != nil || len(report) > renderLimit {
		return fail
	}
	return checkProfileReport(report)
}

func importProfile(ctx context.Context, yamlText, subscription string) error {
	if (yamlText == "") == (subscription == "") {
		return errors.New("请选择一种导入方式")
	}
	raw := []byte(yamlText)
	if subscription != "" {
		var err error
		raw, err = download(ctx, subscription, profileLimit)
		if err != nil {
			return err
		}
	}
	if err := validate(ctx, raw, randomKey()); err != nil {
		return err
	}
	if atomicWrite(profilePath, raw) != nil {
		return errors.New("无法保存配置")
	}
	return nil
}
