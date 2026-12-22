package main

import (
	"bytes"
	"io"
	"net/url"
	"path/filepath"
	"strconv"
	"strings"
	"unicode"

	"gopkg.in/yaml.v3"
)

func scalar(s string) *yaml.Node {
	return &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!str", Value: s}
}

func mapping() *yaml.Node  { return &yaml.Node{Kind: yaml.MappingNode, Tag: "!!map"} }
func sequence() *yaml.Node { return &yaml.Node{Kind: yaml.SequenceNode, Tag: "!!seq"} }

func fieldValue(m *yaml.Node, key string) string {
	if v := overrideChild(m, key); v != nil {
		return v.Value
	}
	return ""
}

func setField(m *yaml.Node, key string, v *yaml.Node) {
	for i := 0; i < len(m.Content); i += 2 {
		if m.Content[i].Value == key {
			m.Content[i+1] = v
			return
		}
	}
	m.Content = append(m.Content, scalar(key), v)
}

func removeField(m *yaml.Node, key string) {
	for i := 0; i < len(m.Content); i += 2 {
		if m.Content[i].Value == key {
			m.Content = append(m.Content[:i], m.Content[i+2:]...)
			return
		}
	}
}

// Expand each alias independently: filtering one provider must never change
// another one. Bound both the expanded node count and repeated scalar bytes.
// Keeping ordered mapping nodes preserves first-match DNS policy precedence.
type profileExpansion struct {
	nodes, bytes int
}

func (b *profileExpansion) expand(n *yaml.Node, depth int) (*yaml.Node, error) {
	if n == nil || depth > 64 || b.nodes <= 0 || len(n.Value) > b.bytes {
		return nil, errOverride
	}
	b.nodes--
	b.bytes -= len(n.Value)
	switch n.Kind {
	case yaml.AliasNode:
		return b.expand(n.Alias, depth+1)
	case yaml.ScalarNode:
		switch n.ShortTag() {
		case "!!str", "!!int", "!!float", "!!bool", "!!null", "!!timestamp", "!!merge":
		default:
			return nil, errOverride
		}
		// Strip comments, directives and anchors. Leave the original lexical
		// value intact until the field's intended type is known.
		v := &yaml.Node{Kind: n.Kind, Tag: n.ShortTag(), Value: n.Value}
		if v.Tag == "!!str" && n.Style != 0 {
			v.Style = yaml.DoubleQuotedStyle
		}
		return v, nil
	case yaml.SequenceNode:
		if n.ShortTag() != "!!seq" {
			return nil, errOverride
		}
		out := sequence()
		for _, item := range n.Content {
			child, err := b.expand(item, depth+1)
			if err != nil {
				return nil, err
			}
			out.Content = append(out.Content, child)
		}
		return out, nil
	case yaml.MappingNode:
		if n.ShortTag() != "!!map" {
			return nil, errOverride
		}
		out := mapping()
		var merges []*yaml.Node
		seen := map[string]bool{}
		for i := 0; i < len(n.Content); i += 2 {
			k, err := b.expand(n.Content[i], depth+1)
			if err != nil || k.Kind != yaml.ScalarNode || k.Tag == "!!null" || seen[k.Value] {
				return nil, errOverride
			}
			seen[k.Value] = true
			v, err := b.expand(n.Content[i+1], depth+1)
			if err != nil {
				return nil, err
			}
			if k.Tag == "!!merge" {
				if k.Value != "<<" {
					return nil, errOverride
				}
				if v.Kind == yaml.SequenceNode {
					merges = v.Content
				} else {
					merges = []*yaml.Node{v}
				}
				continue
			}
			if k.Tag != "!!str" || k.Value == "<<" {
				k.Style = yaml.DoubleQuotedStyle
			}
			k.Tag = "!!str"
			out.Content = append(out.Content, k, v)
		}
		// Explicit fields always win, then the first mapping in the merge list.
		for _, src := range merges {
			if src.Kind != yaml.MappingNode {
				return nil, errOverride
			}
			for i := 0; i < len(src.Content); i += 2 {
				key := src.Content[i].Value
				if !seen[key] {
					seen[key] = true
					out.Content = append(out.Content, src.Content[i], src.Content[i+1])
				}
			}
		}
		return out, nil
	}
	return nil, errOverride
}

func profileDocument(data []byte) (*yaml.Node, error) {
	dec := yaml.NewDecoder(bytes.NewReader(data))
	var doc yaml.Node
	if len(data) > 16<<20 || dec.Decode(&doc) != nil || len(doc.Content) != 1 ||
		doc.Content[0].Kind != yaml.MappingNode || dec.Decode(new(yaml.Node)) != io.EOF {
		return nil, errOverride
	}
	b := profileExpansion{nodes: 500000, bytes: 32 << 20}
	return b.expand(doc.Content[0], 0)
}

// Selection migration only needs declarations. Do not require the previous
// profile's resources, overrides or proxy types to be usable on this build.
func profileGroupNames(data []byte) ([]string, error) {
	root, err := profileDocument(data)
	if err != nil {
		return nil, err
	}
	groups := overrideChild(root, "proxy-groups")
	if groups == nil || groups.Tag == "!!null" {
		return []string{}, nil
	}
	if groups.Kind != yaml.SequenceNode {
		return nil, errOverride
	}
	names := make([]string, 0, len(groups.Content))
	seen := make(map[string]bool)
	for _, g := range groups.Content {
		if !canonicalEntry(g) {
			return nil, errOverride
		}
		name := overrideChild(g, "name")
		if !profileString(name) || strings.TrimSpace(name.Value) == "" || seen[name.Value] {
			return nil, errOverride
		}
		seen[name.Value] = true
		names = append(names, name.Value)
	}
	return names, nil
}

func profileString(n *yaml.Node) bool {
	if n == nil || n.Kind != yaml.ScalarNode || n.Tag == "!!null" || n.Tag == "!!merge" {
		return false
	}
	if n.Tag != "!!str" {
		n.Tag = "!!str"
		n.Style = yaml.DoubleQuotedStyle
	}
	return true
}

func stringItems(n *yaml.Node) bool {
	if n == nil || n.Kind != yaml.SequenceNode {
		return false
	}
	for _, v := range n.Content {
		if !profileString(v) || strings.TrimSpace(v.Value) == "" {
			return false
		}
	}
	return true
}

func validBaseRules(n *yaml.Node) bool {
	if n == nil || n.Kind != yaml.SequenceNode {
		return false
	}
	for _, rule := range n.Content {
		if rule.Tag != "!!str" || !strings.Contains(rule.Value, ",") || strings.ContainsAny(rule.Value, "\r\n\x00") {
			return false
		}
	}
	return true
}

// A numeric-looking password (including leading zeros or an exponent) is
// opaque text. Never convert it through an integer or a floating-point value.
func normalizeProxy(n *yaml.Node) bool {
	if n.Kind == yaml.SequenceNode {
		for _, v := range n.Content {
			if !normalizeProxy(v) {
				return false
			}
		}
	}
	if n.Kind != yaml.MappingNode {
		return true
	}
	for i := 0; i < len(n.Content); i += 2 {
		v := n.Content[i+1]
		switch strings.ReplaceAll(strings.ToLower(n.Content[i].Value), "_", "-") {
		case "auth", "obfs":
			// Legacy Hysteria uses these scalars as opaque credentials.
			// Other protocols may use structured values for the same keys.
			if v.Kind == yaml.ScalarNode && v.Tag != "!!null" {
				profileString(v)
			} else if !normalizeProxy(v) {
				return false
			}
		case "password", "username", "uuid", "private-key", "public-key", "pre-shared-key", "preshared-key", "short-id", "auth-str", "obfs-password", "token", "client-id", "server-name", "servername", "sni", "dialer-proxy":
			if !profileString(v) {
				return false
			}
		default:
			if !normalizeProxy(v) {
				return false
			}
		}
	}
	return true
}

// Concord folds ASCII case and '_' for proxy options. Normalize the fields
// interpreted here before any lookup, especially before scoping a composite
// dialer to its source. Do not rewrite arbitrary header keys or host names.
func canonicalEntry(entry *yaml.Node) bool {
	if entry == nil || entry.Kind != yaml.MappingNode {
		return false
	}
	seen := map[string]bool{}
	for i := 0; i < len(entry.Content); i += 2 {
		k := entry.Content[i]
		key := strings.ReplaceAll(strings.ToLower(k.Value), "_", "-")
		if seen[key] {
			return false
		}
		seen[key] = true
		switch key {
		case "name", "type", "port", "dialer-proxy", "empty-fallback", "proxies", "use", "path", "url", "payload":
			k.Value = key
		}
	}
	return true
}

func normalizeEntries(entries *yaml.Node, groups bool, seen map[string]bool) bool {
	if entries == nil || entries.Kind != yaml.SequenceNode {
		return false
	}
	for _, entry := range entries.Content {
		if !canonicalEntry(entry) || !normalizeProxy(entry) {
			return false
		}
		name := overrideChild(entry, "name")
		kind := overrideChild(entry, "type")
		if !profileString(name) || strings.TrimSpace(name.Value) == "" || strings.IndexFunc(name.Value, unicode.IsControl) >= 0 ||
			seen[name.Value] || !profileString(kind) || strings.TrimSpace(kind.Value) == "" {
			return false
		}
		seen[name.Value] = true
		kind.Value = strings.ToLower(kind.Value)
		if groups {
			for _, k := range []string{"proxies", "use"} {
				if items := overrideChild(entry, k); items != nil && !stringItems(items) {
					return false
				}
			}
			fallback := overrideChild(entry, "empty-fallback")
			if fallback == nil || fallback.Tag == "!!null" || (fallback.Kind == yaml.ScalarNode && strings.TrimSpace(fallback.Value) == "") {
				setField(entry, "empty-fallback", scalar("REJECT"))
			} else if !profileString(fallback) {
				return false
			}
		} else if port := overrideChild(entry, "port"); port != nil {
			p, err := strconv.ParseUint(port.Value, 10, 16)
			if err != nil || p == 0 {
				return false
			}
			port.Tag, port.Value, port.Style = "!!int", strconv.Itoa(int(p)), 0
		}
	}
	return true
}

func normalizeProviders(entries *yaml.Node, rules bool) bool {
	if entries.Kind != yaml.MappingNode {
		return false
	}
	for i := 0; i < len(entries.Content); i += 2 {
		p := entries.Content[i+1]
		if strings.TrimSpace(entries.Content[i].Value) == "" || !canonicalEntry(p) {
			return false
		}
		kind := overrideChild(p, "type")
		if !profileString(kind) {
			return false
		}
		kind.Value = strings.ToLower(kind.Value)
		switch kind.Value {
		case "file":
			name := fieldValue(p, "path")
			if !validResourceName(name) {
				return false
			}
		case "http":
			u, err := url.Parse(fieldValue(p, "url"))
			if err != nil || (u.Scheme != "https" && u.Scheme != "http") || u.Hostname() == "" {
				return false
			}
		case "inline":
			items := overrideChild(p, "payload")
			if items == nil || len(items.Content) == 0 {
				return false
			}
			if rules {
				if !stringItems(items) {
					return false
				}
			} else if !normalizeEntries(items, false, map[string]bool{}) {
				return false
			}
		default:
			return false
		}
	}
	return true
}

func sanitized(data []byte, args map[string]any, extra []string) (*yaml.Node, error) {
	return (command{Args: args, Rules: extra}).sanitize(data)
}

func (r command) sanitize(data []byte) (*yaml.Node, error) {
	src, err := profileDocument(data)
	if err != nil {
		return nil, err
	}
	rootDNS := r.Action == "concord" && r.TransparentPort != 0 && r.ResolverPort != 0 ||
		r.Action == "preview" && r.PreviewRootDNS
	root, err := applyOverrides(src, r.Args, rootDNS)
	if err != nil {
		return nil, err
	}
	for _, key := range []string{"proxies", "proxy-groups", "proxy-providers", "rule-providers", "rules", "sub-rules"} {
		v := overrideChild(src, key)
		if v == nil || v.Tag == "!!null" {
			if strings.HasSuffix(key, "-providers") || key == "sub-rules" {
				v = mapping()
			} else {
				v = sequence()
			}
		}
		setField(root, key, v)
	}
	seen := map[string]bool{}
	if !normalizeEntries(overrideChild(root, "proxies"), false, seen) ||
		!normalizeEntries(overrideChild(root, "proxy-groups"), true, seen) {
		return nil, errOverride
	}
	if !normalizeProviders(overrideChild(root, "proxy-providers"), false) ||
		!normalizeProviders(overrideChild(root, "rule-providers"), true) {
		return nil, errConcordResource
	}
	sub := overrideChild(root, "sub-rules")
	if sub.Kind != yaml.MappingNode {
		return nil, errOverride
	}
	for i := 1; i < len(sub.Content); i += 2 {
		if !validBaseRules(sub.Content[i]) {
			return nil, errOverride
		}
	}
	rules := overrideChild(root, "rules")
	if !validBaseRules(rules) {
		return nil, errOverride
	}
	if extra := r.Rules; len(extra) > 0 {
		out := sequence()
		for _, line := range extra {
			out.Content = append(out.Content, scalar(line))
		}
		rules.Content = append(out.Content, rules.Content...)
	}
	if err := localAuth(src, root); err != nil {
		return nil, err
	}
	return root, nil
}

func readProfileFile(path string) ([]byte, error) {
	if real, err := filepath.EvalSymlinks(path); err != nil || real != path {
		return nil, errOverride
	}
	info, err := concordRegular(path)
	if err != nil || info == nil || info.Size() <= 0 || info.Size() > 16<<20 {
		return nil, errOverride
	}
	f, err := concordOpen(path, info)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, info.Size()+1))
	if err != nil || int64(len(data)) != info.Size() {
		return nil, errOverride
	}
	return data, nil
}

func loadProfile(r command, path string) (*yaml.Node, response) {
	data, err := readProfileFile(path)
	if err != nil {
		return nil, response{"error": "read"}
	}
	if bytes.HasPrefix(data, []byte("-----BEGIN AGE ")) || bytes.HasPrefix(data, []byte("age-encryption.org/")) {
		return nil, response{"error": "concord_encrypted"}
	}
	root, err := r.sanitize(data)
	switch err {
	case nil:
	case errLocalAuth:
		return nil, response{"error": "local_auth"}
	case errConcordResource:
		return nil, response{"error": "concord_resource"}
	default:
		return nil, response{"error": "profile"}
	}
	if line := extraRuleError(root, r.Rules); line != 0 {
		return nil, response{"error": "extra_rule", "line": line}
	}
	return root, nil
}

func validateProfile(r command) response {
	root, fail := loadProfile(r, r.Directory)
	if fail != nil {
		return fail
	}
	if r.Subscription && len(overrideChild(root, "proxies").Content) == 0 && len(overrideChild(root, "proxy-providers").Content) == 0 {
		return response{"error": "profile"}
	}
	if fail := preflight(root, r); fail != nil {
		return fail
	}
	return response{}
}

// Pure Go tests exercise the adapter without the Rust library. Both JNI
// builds always install the callback; a missing symbol refuses validation.
var checkConverted func([]byte, int) int

func preflight(root *yaml.Node, r command) response {
	sources, err := providerSources(root)
	if err != nil {
		return response{"error": "concord_resource"}
	}
	// Imported files may be completed with resources later. An unattended
	// subscription must never replace a usable profile with a missing file.
	if r.Subscription {
		remaining := int64(512 << 20)
		for _, name := range sources {
			f, _, err := openLocalSource(r.ResourceDirectory, name, &remaining)
			if err != nil {
				return response{"error": "concord_resource"}
			}
			f.Close()
		}
	}
	data, err := yaml.Marshal(root)
	if err != nil || len(data) == 0 || len(data) > 32<<20 {
		return response{"error": "profile"}
	}
	if checkConverted != nil {
		switch code := checkConverted(data, len(r.Rules)); {
		case code == 0:
		case code == -3:
			return response{"error": "library"}
		case code == -2:
			return response{"error": "concord_incompatible"}
		case code > 0 && code <= len(r.Rules):
			return response{"error": "extra_rule", "line": code}
		default:
			return response{"error": "profile"}
		}
	}
	return nil
}
