package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"net/netip"
	"strconv"
	"strings"
	"unicode"

	"gopkg.in/yaml.v3"
)

var errOverride = errors.New("invalid override")
var errLocalAuth = errors.New("invalid local proxy authentication")

// Classify every key at its exact nesting level. DNS listen addresses and
// routing marks must never pass through.
var overrideFields = map[string]map[string]string{
	"root": {
		"mode": "text", "ipv6": "bool", "unified-delay": "bool", "tcp-concurrent": "bool",
		"geodata-mode": "bool", "find-process-mode": "text", "hosts": "mapping",
		"keep-alive-idle": "number", "keep-alive-interval": "number", "disable-keep-alive": "bool",
		"etag-support": "bool", "profile": "profile", "experimental": "experimental",
		"dns": "dns", "sniffer": "sniffer", "clash-for-android": "android",
	},
	"android": {"append-system-dns": "bool"},
	"profile": {"store-fake-ip": "bool"},
	"experimental": {"quic-go-disable-gso": "bool", "quic-go-disable-ecn": "bool",
		"dialer-ip4p-convert": "bool"},
	"dns": {
		"enable": "bool", "prefer-h3": "bool", "ipv6": "bool", "ipv6-timeout": "number",
		"use-hosts": "bool", "use-system-hosts": "bool", "respect-rules": "bool",
		"nameserver": "list", "default-nameserver": "list", "fallback": "list",
		"fallback-filter": "filter", "fallback-lazy-query": "bool", "enhanced-mode": "text",
		"fake-ip-range": "text", "fake-ip-range6": "text", "fake-ip-filter": "list",
		"fake-ip-filter-mode": "text", "fake-ip-disable-mapping": "bool", "fake-ip-ttl": "number",
		"cache-algorithm": "cache", "cache-max-size": "number", "nameserver-policy": "mapping",
		"proxy-server-nameserver": "list", "proxy-server-nameserver-policy": "mapping",
		"direct-nameserver": "list", "direct-nameserver-follow-policy": "bool",
	},
	"filter": {"geoip": "bool", "geoip-code": "text", "ipcidr": "list", "domain": "list", "geosite": "list"},
	"sniffer": {
		"enable": "bool", "override-destination": "bool", "force-domain": "list",
		"skip-src-address": "list", "skip-dst-address": "list", "skip-domain": "list",
		"force-dns-mapping": "bool", "parse-pure-ip": "bool", "sniff": "sniff",
	},
	"sniff":    {"HTTP": "protocol", "TLS": "protocol", "QUIC": "protocol"},
	"protocol": {"ports": "ports", "override-destination": "bool"},
}

func validOverride(n *yaml.Node, kind string, ui bool) bool {
	if n.Anchor != "" || n.Kind == yaml.AliasNode || n.Style&yaml.TaggedStyle != 0 {
		return false
	}
	switch kind {
	case "text":
		return n.ShortTag() == "!!str" && strings.TrimSpace(n.Value) != ""
	case "bool":
		return n.ShortTag() == "!!bool"
	case "cache":
		return n.Value == "lru" || n.Value == "arc"
	case "number", "port":
		var i int
		if n.ShortTag() != "!!int" || n.Decode(&i) != nil {
			return false
		}
		if kind == "port" {
			return i == 0 || (i >= 1024 && i <= 65535)
		}
		return i >= 0 && i <= 65536
	case "list", "ports":
		if n.Kind != yaml.SequenceNode {
			return false
		}
		for _, v := range n.Content {
			if !validOverride(v, "text", ui) && !(kind == "ports" && validOverride(v, "number", ui)) {
				return false
			}
		}
		return true
	case "entry":
		return validOverride(n, "text", ui) || (len(n.Content) > 0 && validOverride(n, "list", ui))
	}
	fields, known := overrideFields[kind]
	if n.Kind != yaml.MappingNode || (!known && kind != "mapping") || len(n.Content) > 2048 {
		return false
	}
	seen := make(map[string]bool)
	for i := 0; i < len(n.Content); i += 2 {
		key, value := n.Content[i], n.Content[i+1]
		if !validOverride(key, "text", ui) || seen[key.Value] {
			return false
		}
		seen[key.Value] = true
		child := fields[key.Value]
		if kind == "mapping" {
			child = "entry"
		} else if ui && kind == "root" {
			// Only explicit, dedicated controls can enable ports or logging.
			switch key.Value {
			case "mixed-port", "port", "socks-port":
				child = "port"
			case "log-level":
				child = "text"
			}
		}
		if !validOverride(value, child, ui) {
			return false
		}
	}
	return true
}

func overrideChild(parent *yaml.Node, key string) *yaml.Node {
	if parent != nil && parent.Kind == yaml.MappingNode {
		for i := 0; i < len(parent.Content); i += 2 {
			if parent.Content[i].Value == key {
				return parent.Content[i+1]
			}
		}
	}
	return nil
}

func parseOverride(data []byte, ui bool) (*yaml.Node, error) {
	dec := yaml.NewDecoder(bytes.NewReader(data))
	var doc yaml.Node
	if len(data) > 128*1024 || dec.Decode(&doc) != nil || len(doc.Content) != 1 ||
		dec.Decode(new(yaml.Node)) != io.EOF || !validOverride(doc.Content[0], "root", ui) {
		return nil, errOverride
	}
	// Strip comments and presentation details from the working copy too.
	// Anchors, aliases and explicit tags have already been refused above.
	budget := profileExpansion{nodes: 128 << 10, bytes: 128 << 10}
	return budget.expand(doc.Content[0], 0)
}

func overrideLayers(args map[string]any) ([]*yaml.Node, error) {
	var layers []*yaml.Node
	fields := make(map[string]any, len(args))
	for k, v := range args {
		if k != "yaml" {
			fields[k] = v
			continue
		}
		text, ok := v.(string)
		if !ok || len(text) > 32768 {
			return nil, errOverride
		}
		layer, err := parseOverride([]byte(text), false)
		if err != nil {
			return nil, err
		}
		layers = append(layers, layer)
	}
	if len(fields) > 0 {
		data, err := json.Marshal(fields)
		if err != nil {
			return nil, errOverride
		}
		layer, err := parseOverride(data, true)
		if err != nil {
			return nil, err
		}
		layers = append(layers, layer)
	}
	return layers, nil
}

func flag(m *yaml.Node, key string) bool {
	return strings.EqualFold(fieldValue(m, key), "true")
}

func portValue(m *yaml.Node, key string) int {
	value, _ := strconv.Atoi(fieldValue(m, key))
	return value
}

func defaults(values map[string]any) *yaml.Node {
	var out yaml.Node
	// Only fixed, application-owned defaults reach Encode.
	if err := out.Encode(values); err != nil {
		panic(err)
	}
	return &out
}

func mobileDNS(builtin bool) *yaml.Node {
	servers := []string{"system://"}
	if builtin {
		servers = []string{"223.5.5.5", "119.29.29.29", "8.8.4.4", "1.0.0.1", "system://"}
	}
	return defaults(map[string]any{
		"enable": true, "listen": "", "ipv6": false, "enhanced-mode": "fake-ip", "fake-ip-range": "28.0.0.0/8",
		"nameserver": servers, "default-nameserver": []string{"system://"},
		"fake-ip-filter": []string{
			"+.stun.*.*", "+.stun.*.*.*", "+.stun.*.*.*.*", "+.stun.*.*.*.*.*",
			"lens.l.google.com", "*.n.n.srv.nintendo.net", "+.stun.playstation.net",
			"xbox.*.*.microsoft.com", "*.*.xboxlive.com", "*.msftncsi.com",
			"*.msftconnecttest.com", "*.mcdn.bilivideo.cn", "WORKGROUP",
		},
	})
}

// The same allow-list bounds the source and both patch layers. A source
// may contain desktop host options; patches reject unknown fields earlier.
func mergeSettings(dst, src *yaml.Node, kind string, source bool) error {
	if src.Kind != yaml.MappingNode {
		return errOverride
	}
	seen := map[string]bool{}
	// Hosts and DNS policy maps can contain thousands of ordered entries.
	index := map[string]int{}
	if kind == "mapping" {
		for i := 0; i < len(dst.Content); i += 2 {
			index[dst.Content[i].Value] = i + 1
		}
	}
	for i := 0; i < len(src.Content); i += 2 {
		k, v := src.Content[i].Value, src.Content[i+1]
		if kind == "sniff" {
			k = strings.ToUpper(k)
		}
		if seen[k] {
			return errOverride
		}
		seen[k] = true
		child := overrideFields[kind][k]
		if !source && kind == "root" {
			switch k {
			case "port", "mixed-port", "socks-port":
				child = "port"
			case "log-level":
				child = "text"
			}
		}
		if kind == "mapping" {
			if strings.TrimSpace(k) == "" || !validOverride(v, "entry", false) {
				return errOverride
			}
			if pos, exists := index[k]; exists {
				dst.Content[pos] = v
			} else {
				dst.Content = append(dst.Content, src.Content[i], v)
			}
			continue
		}
		if kind == "sniffer" && source {
			switch k {
			case "sniffing":
				child = "list"
			case "port-whitelist":
				child = "ports"
			}
		}
		if child == "" || child == "experimental" || kind == "root" && (k == "geodata-mode" || k == "etag-support") {
			continue
		}
		if source && v.Tag == "!!null" && (child == "dns" || child == "sniffer" || child == "mapping" || child == "profile") {
			continue
		}
		if child == "mapping" || overrideFields[child] != nil {
			m := overrideChild(dst, k)
			if m == nil {
				m = mapping()
				setField(dst, k, m)
			}
			if err := mergeSettings(m, v, child, source); err != nil {
				return err
			}
			continue
		}
		// Leave explicit empty/null upstream lists for final validation:
		// the user can supply a replacement in a higher priority layer.
		if source && kind == "dns" && (k == "nameserver" || k == "default-nameserver") && v.Tag == "!!null" {
			setField(dst, k, v)
			continue
		}
		// The editor bounds new values. Existing DNS caches use Concord's
		// non-negative i32 range, and a single Fake IP family may be empty.
		if source && kind == "dns" && k == "cache-max-size" {
			var size int32
			if v.Tag != "!!int" || v.Decode(&size) != nil || size < 0 {
				return errOverride
			}
		} else if source && kind == "dns" && (k == "fake-ip-range" || k == "fake-ip-range6") && v.Tag == "!!str" && v.Value == "" {
			// concordFakeIPRoutes checks that at least one pool is usable.
		} else if !validOverride(v, child, false) {
			return errOverride
		}
		if child == "bool" {
			v.Value = strings.ToLower(v.Value)
			if v.Value != "true" && v.Value != "false" {
				return errOverride
			}
		}
		if child == "ports" && !stringItems(v) {
			return errOverride
		}
		if child == "text" && kind != "mapping" {
			var choices string
			switch k {
			case "mode":
				choices = "rule direct global"
			case "log-level":
				choices = "debug info warning error silent"
			case "find-process-mode":
				choices = "strict always off"
			case "enhanced-mode":
				choices = "normal redir-host fake-ip"
			case "fake-ip-filter-mode":
				choices = "blacklist whitelist rule"
			}
			if choices != "" {
				v.Value = strings.ToLower(v.Value)
				if strings.ContainsAny(v.Value, " \t\r\n") || !strings.Contains(" "+choices+" ", " "+v.Value+" ") {
					return errOverride
				}
			}
		}
		setField(dst, k, v)
	}
	return nil
}

func applyOverrides(src *yaml.Node, args map[string]any, rootDNS bool) (*yaml.Node, error) {
	layers, err := overrideLayers(args)
	if err != nil {
		return nil, err
	}
	root := defaults(map[string]any{
		"mode": "rule", "ipv6": true, "unified-delay": false, "tcp-concurrent": false, "log-level": "info",
		"find-process-mode": "strict", "port": 0, "socks-port": 0, "mixed-port": 0, "allow-lan": false,
		"bind-address": "127.0.0.1", "profile": map[string]any{"store-selected": true},
		"sniffer": map[string]any{},
	})
	force := false
	for _, layer := range layers {
		if enable := overrideChild(overrideChild(layer, "dns"), "enable"); enable != nil {
			force = strings.EqualFold(enable.Value, "true")
		}
	}
	d := overrideChild(src, "dns")
	if d != nil && d.Tag != "!!null" && d.Kind != yaml.MappingNode {
		return nil, errOverride
	}
	enable := overrideChild(d, "enable")
	disabled := enable != nil && enable.Tag == "!!bool" && strings.EqualFold(enable.Value, "false")
	if d == nil || len(d.Content) == 0 || !force && disabled {
		removeField(src, "dns")
		setField(root, "dns", mobileDNS(false))
	} else {
		setField(root, "dns", defaults(map[string]any{
			"enable": true, "listen": "", "ipv6": false, "enhanced-mode": "redir-host", "fake-ip-range": "198.18.0.1/16",
			"nameserver": []string{"system://"}, "default-nameserver": []string{"system://"},
		}))
	}
	if err := mergeSettings(root, src, "root", true); err != nil {
		return nil, err
	}
	for _, layer := range layers {
		if err := mergeSettings(root, layer, "root", false); err != nil {
			return nil, err
		}
	}
	a, b, c := portValue(root, "port"), portValue(root, "socks-port"), portValue(root, "mixed-port")
	if a != 0 && (a == b || a == c) || b != 0 && b == c {
		return nil, errOverride
	}
	d = overrideChild(root, "dns")
	if !flag(d, "enable") {
		d = mobileDNS(true)
		setField(root, "dns", d)
	}
	for _, k := range []string{"nameserver", "default-nameserver"} {
		if list := overrideChild(d, k); list == nil || len(list.Content) == 0 {
			return nil, errOverride
		}
	}
	// Avoid requesting a GEO database for inactive fallback policies. With
	// fallback servers the default is GeoIP CN; an explicit false wins.
	if fallback := overrideChild(d, "fallback"); fallback != nil && len(fallback.Content) > 0 {
		filter := overrideChild(d, "fallback-filter")
		if filter == nil {
			filter = mapping()
			setField(d, "fallback-filter", filter)
		}
		if overrideChild(filter, "geoip") == nil {
			setField(filter, "geoip", &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!bool", Value: "true"})
		}
		if flag(filter, "geoip") && overrideChild(filter, "geoip-code") == nil {
			setField(filter, "geoip-code", scalar("CN"))
		}
	} else {
		removeField(d, "fallback-filter")
	}
	if flag(overrideChild(root, "clash-for-android"), "append-system-dns") {
		ns := overrideChild(d, "nameserver")
		hasSystem := false
		for _, server := range ns.Content {
			if server.Value == "system" || server.Value == "system://" {
				hasSystem = true
			}
		}
		if !hasSystem {
			ns.Content = append(ns.Content, scalar("system://"))
		}
	}
	removeField(root, "clash-for-android")
	sniffer := overrideChild(root, "sniffer")
	// Android's shared resolver must bypass transparent capture: it also
	// answers excluded apps and Concord's own system:// queries. A captured
	// app can therefore dial a stale or bogus IP with no local DNS mapping.
	// Only fill an absent policy, never replace explicit profile/user choices.
	automatic := rootDNS && overrideChild(sniffer, "enable") == nil
	if overrideChild(sniffer, "enable") == nil {
		setField(sniffer, "enable", &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!bool", Value: strconv.FormatBool(rootDNS)})
	}
	if automatic {
		for _, key := range []string{"parse-pure-ip", "override-destination", "force-dns-mapping"} {
			if overrideChild(sniffer, key) == nil {
				setField(sniffer, key, &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!bool", Value: strconv.FormatBool(key != "force-dns-mapping")})
			}
		}
		// Concord shares its sniffer across all listeners. Do not rewrite
		// explicit local SOCKS/HTTP destinations alongside transparent flows.
		if a != 0 || b != 0 || c != 0 {
			skip := overrideChild(sniffer, "skip-src-address")
			if skip == nil {
				skip = sequence()
				setField(sniffer, "skip-src-address", skip)
			}
			skip.Content = append(skip.Content, scalar("127.0.0.0/8"), scalar("::1/128"))
		}
	}
	if flag(sniffer, "enable") {
		modern, legacy := overrideChild(sniffer, "sniff"), overrideChild(sniffer, "sniffing")
		if (modern == nil || len(modern.Content) == 0) && (legacy == nil || len(legacy.Content) == 0) {
			protocols := map[string]any{
				"TLS":  map[string]any{"ports": []string{"443", "8443"}},
				"QUIC": map[string]any{"ports": []string{"443", "8443"}},
			}
			if !automatic {
				protocols["HTTP"] = map[string]any{"ports": []string{"80", "8080-8880"}}
			}
			setField(sniffer, "sniff", defaults(protocols))
		}
	}
	if _, err := concordFakeIPRoutes(root); err != nil {
		return nil, err
	}
	return root, nil
}

var aclFields = []string{"skip-auth-prefixes", "lan-allowed-ips", "lan-disallowed-ips"}

func localAuth(src, root *yaml.Node) error {
	socks := portValue(root, "mixed-port") != 0 || portValue(root, "socks-port") != 0
	if !socks && portValue(root, "port") == 0 {
		return nil
	}
	users := overrideChild(src, "authentication")
	seen := map[string]bool{}
	if users != nil {
		if users.Kind != yaml.SequenceNode {
			return errLocalAuth
		}
		for _, entry := range users.Content {
			name, pass, ok := strings.Cut(entry.Value, ":")
			if entry.Tag != "!!str" || !ok || strings.TrimSpace(name) == "" || pass == "" || seen[name] ||
				strings.IndexFunc(entry.Value, unicode.IsControl) >= 0 || socks && (len(name) > 255 || len(pass) > 255) {
				return errLocalAuth
			}
			seen[name] = true
		}
		if len(seen) > 0 {
			setField(root, "authentication", users)
		}
	}
	for _, k := range aclFields {
		list := overrideChild(src, k)
		if list == nil || list.Tag == "!!null" {
			if list == nil && k == "lan-allowed-ips" {
				list = sequence()
				list.Content = []*yaml.Node{scalar("0.0.0.0/0"), scalar("::/0")}
			} else {
				list = sequence()
			}
		}
		if list.Kind != yaml.SequenceNode {
			return errLocalAuth
		}
		for _, v := range list.Content {
			p, err := netip.ParsePrefix(v.Value)
			if v.Tag != "!!str" || err != nil {
				return errLocalAuth
			}
			v.Value = p.String()
		}
		if k != "skip-auth-prefixes" || len(seen) > 0 {
			setField(root, k, list)
		}
	}
	return nil
}
