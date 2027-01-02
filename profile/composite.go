package main

import (
	"encoding/json"
	"net/netip"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"unicode"

	"gopkg.in/yaml.v3"
)

type compositePlan struct {
	Sources []string         `json:"sources" yaml:"sources"`
	Groups  []compositeGroup `json:"groups" yaml:"groups"`
	Rules   []string         `json:"rules" yaml:"rules"`
	Target  string           `json:"target" yaml:"target"`
}

type compositeGroup struct {
	Name  string   `json:"name" yaml:"name"`
	All   bool     `json:"all" yaml:"all"`
	Nodes []string `json:"nodes" yaml:"nodes"`
}

var compositeID = regexp.MustCompile(`^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$`)

func compositeLabel(s string) bool {
	return s != "" && len(s) <= 256 && strings.TrimSpace(s) == s &&
		!strings.ContainsAny(s, ",?@") && !strings.Contains(s, "://") &&
		strings.IndexFunc(s, unicode.IsControl) < 0
}

func compositeSource(base, id string, remaining *int64) []map[string]any {
	var file string
	switch {
	case id == "legacy":
		file = filepath.Join(base, "mihomo", "config.yaml")
	case compositeID.MatchString(id):
		file = filepath.Join(base, "profiles", id, "config.yaml")
	default:
		return nil
	}
	info, err := concordRegular(file)
	if err != nil || info == nil || info.Size() > *remaining {
		return nil
	}
	data, err := readProfileFile(file)
	if err != nil || int64(len(data)) != info.Size() {
		return nil
	}
	*remaining -= info.Size()
	// Import inline nodes only. Never interpret metadata, provider URLs, or
	// paths supplied by a source as references to other profiles.
	root, err := routingDocument(data)
	if err != nil {
		return nil
	}
	entries := overrideChild(root, "proxies")
	var proxies []map[string]any
	if entries == nil || len(entries.Content) > 4096 {
		return nil
	}
	// The staged composite is also the source for a future kernel switch.
	// Keep both protocols here; filter only its disposable runtime copy.
	for _, node := range entries.Content {
		if !routingFields(node) {
			return nil
		}
		activeUDPProxy(node, nil)
	}
	if !normalizeEntries(entries, false, map[string]bool{}) || entries.Decode(&proxies) != nil {
		return nil
	}
	return proxies
}

func compositeRule(rule string, targets map[string]bool) bool {
	p := strings.Split(rule, ",")
	if len(p) != 3 || !targets[p[2]] || !compositeLabel(p[1]) {
		return false
	}
	switch p[0] {
	case "IP-CIDR", "IP-CIDR6":
		ip, err := netip.ParsePrefix(p[1])
		return err == nil && ip.Addr().Is6() == (p[0] == "IP-CIDR6")
	case "DOMAIN", "DOMAIN-SUFFIX", "DOMAIN-KEYWORD", "PROCESS-NAME":
		return !strings.ContainsAny(p[1], " /\\()")
	}
	return false
}

func composeProfiles(r command) response {
	fail := response{"error": "composite"}
	data, err := json.Marshal(r.Args)
	var plan compositePlan
	if err != nil || len(data) > 256<<10 || json.Unmarshal(data, &plan) != nil ||
		len(plan.Sources) == 0 || len(plan.Sources) > 16 || len(plan.Groups) > 32 || len(plan.Rules) > 256 {
		return fail
	}
	base := r.Directory
	if !filepath.IsAbs(base) || filepath.Clean(base) != base {
		return fail
	}
	remaining := int64(32 << 20)
	seen := map[string]bool{}
	nodes := map[string]map[string]any{}
	var names []string
	for i, id := range plan.Sources {
		if seen[id] {
			return fail
		}
		seen[id] = true
		proxies := compositeSource(base, id, &remaining)
		if len(proxies) == 0 || len(proxies)+len(names) > 4096 {
			return fail
		}
		prefix := "[" + strconv.Itoa(i+1) + "] "
		for _, proxy := range proxies {
			name, _ := proxy["name"].(string)
			kind, _ := proxy["type"].(string)
			if !compositeLabel(name) || kind == "" || nodes[prefix+name] != nil {
				return fail
			}
			for _, field := range []string{"dialer-proxy", "udp-proxy"} {
				dial, ok := proxy[field]
				if !ok || dial == "" || dial == "DIRECT" || field == "udp-proxy" && dial == "REJECT" {
					continue
				}
				ref, ok := dial.(string)
				if !ok || !compositeLabel(ref) {
					return fail
				}
				proxy[field] = prefix + ref
			}
			proxy["name"] = prefix + name
			names = append(names, prefix+name)
			nodes[prefix+name] = proxy
		}
	}
	if r.Operation == "preview" {
		return response{"nodes": names}
	}
	if !compositeID.MatchString(r.Operation) || len(plan.Groups) == 0 {
		return fail
	}
	targets := map[string]bool{"DIRECT": true, "REJECT": true}
	selected := map[string]bool{}
	var groups []map[string]any
	budget := 2 << 20
	for _, group := range plan.Groups {
		if !compositeLabel(group.Name) || strings.HasPrefix(group.Name, "[") || targets[group.Name] {
			return fail
		}
		switch group.Name {
		case "GLOBAL", "PASS", "PASS-RULE", "COMPATIBLE", "REJECT-DROP":
			return fail
		}
		targets[group.Name] = true
		list := group.Nodes
		if group.All {
			list = names
		}
		if len(list) == 0 {
			return fail
		}
		members := map[string]bool{}
		for _, name := range list {
			budget -= len(name) + 8
			if budget < 0 || nodes[name] == nil || members[name] {
				return fail
			}
			members[name], selected[name] = true, true
		}
		groups = append(groups, map[string]any{"name": group.Name, "type": "select", "proxies": list})
	}
	if !targets[plan.Target] {
		return fail
	}
	for _, rule := range plan.Rules {
		if !compositeRule(rule, targets) {
			return fail
		}
	}
	var proxies []map[string]any
	// The core follows these two chains independently. A UDP exit may
	// itself dial through the TCP node, but neither chain may loop, escape
	// its source, or bind to an unrelated generated group.
	for _, field := range []string{"dialer-proxy", "udp-proxy"} {
		state := map[string]byte{}
		var valid func(string) bool
		valid = func(name string) bool {
			if !selected[name] {
				return false
			}
			if state[name] != 0 {
				return state[name] == 2
			}
			state[name] = 1
			dial, _ := nodes[name][field].(string)
			if dial != "" && dial != "DIRECT" && dial != "REJECT" && !valid(dial) {
				return false
			}
			state[name] = 2
			return true
		}
		for name := range selected {
			if !valid(name) {
				return fail
			}
		}
	}
	for _, name := range names {
		if !selected[name] {
			continue
		}
		proxies = append(proxies, nodes[name])
	}
	out, err := yaml.Marshal(map[string]any{
		"kakushi": plan, "mode": "rule", "proxies": proxies, "proxy-groups": groups,
		"rules": append(plan.Rules, "MATCH,"+plan.Target),
	})
	if err != nil || len(out) > 16<<20 {
		return fail
	}
	file := filepath.Join(base, ".composite-"+r.Operation)
	f, err := os.OpenFile(file, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return fail
	}
	_, err = f.Write(out)
	if err == nil {
		err = f.Sync()
	}
	if f.Close() != nil || err != nil {
		_ = os.Remove(file)
		return fail
	}
	return response{}
}
