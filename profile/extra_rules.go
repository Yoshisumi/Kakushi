package main

import (
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf8"

	"gopkg.in/yaml.v3"
)

const builtinTargets = `DIRECT REJECT REJECT-DROP GLOBAL PASS PASS-RULE COMPATIBLE
	REJECT-NO-DROP REJECT-TINYGIF REJECT-IMG REJECT-DICT REJECT-ARRAY REJECT-200 REJECT-VIDEO`

// Positions are one-based in the compact additions. Check the original
// expression, including its length, even if its target became REJECT.
func extraRuleError(root *yaml.Node, extra []string, removedStatic map[string]bool) int {
	if len(extra) == 0 {
		return 0
	}
	targets := make(map[string]bool)
	for _, name := range strings.Fields(builtinTargets) {
		targets[name] = true
	}
	for _, key := range []string{"proxies", "proxy-groups"} {
		for _, entry := range overrideChild(root, key).Content {
			targets[fieldValue(entry, "name")] = true
		}
	}
	size := 0
	for i, line := range extra {
		size += len(line)
		if i >= 256 || size+i > 65536 || utf8.RuneCountInString(line) > 1024 || strings.Contains(line, "://") ||
			strings.IndexFunc(line, unicode.IsControl) >= 0 {
			return i + 1
		}
		f := strings.Split(line, ",")
		if len(f) != 3 && !(len(f) == 4 && f[3] == "no-resolve") ||
			(!targets[f[2]] && !removedStatic[f[2]]) || strings.TrimSpace(f[1]) == "" {
			return i + 1
		}
		switch f[0] {
		case "RULE-SET":
			if overrideChild(overrideChild(root, "rule-providers"), f[1]) == nil {
				return i + 1
			}
		case "DOMAIN", "DOMAIN-SUFFIX":
			if strings.ContainsAny(f[1], "*+") {
				return i + 1
			}
		case "DOMAIN-KEYWORD", "DOMAIN-REGEX", "PROCESS-NAME", "PROCESS-PATH",
			"DST-PORT", "SRC-PORT", "NETWORK", "GEOSITE", "GEOIP", "IP-CIDR", "IP-CIDR6", "IP-ASN", "SRC-IP-CIDR":
		default:
			return i + 1
		}
	}
	return 0
}

// A provider with a nonempty payload must still select at least one node.
// Only interpret the common subset of Go and core filter expressions here,
// leaving invalid or engine-specific expressions to the native parser.
func onlyNaiveMatches(provider *yaml.Node, nodes []*yaml.Node) bool {
	include, exclude := fieldValue(provider, "filter"), fieldValue(provider, "exclude-filter")
	if len(include)+len(exclude) > 1024 || strings.ContainsAny(include+exclude, `[\{`) {
		return false
	}
	inc, err1 := regexp.Compile(strings.ReplaceAll(include, "`", "|"))
	exc, err2 := regexp.Compile(strings.ReplaceAll(exclude, "`", "|"))
	if err1 != nil || err2 != nil {
		return false
	}
	denied := map[string]bool{}
	for t := range strings.SplitSeq(strings.ToLower(fieldValue(provider, "exclude-type")), "|") {
		denied[t] = true
	}
	matched := false
	for _, node := range nodes {
		name, kind := fieldValue(node, "name"), fieldValue(node, "type")
		if name == "" || denied[strings.ToLower(kind)] || !inc.MatchString(name) || exclude != "" && exc.MatchString(name) {
			continue
		}
		if !naiveType(kind) {
			return false
		}
		matched = true
	}
	return matched
}

func (p *kernelProfile) rejectRef(entry *yaml.Node, field string) {
	if p.removed[fieldValue(entry, field)] {
		setField(entry, field, scalar("REJECT"))
	}
}

func (p *kernelProfile) rewriteRoutes(root *yaml.Node) {
	nodes := overrideChild(root, "proxies").Content
	groups := overrideChild(root, "proxy-groups")
	providers := overrideChild(root, "proxy-providers").Content
	// A removed provider entry must not mask a static node, group, builtin
	// or a surviving node in another provider with the same name.
	for _, list := range [][]*yaml.Node{nodes, groups.Content} {
		for _, n := range list {
			name := fieldValue(n, "name")
			delete(p.removedStatic, name)
			delete(p.removed, name)
		}
	}
	for _, name := range strings.Fields(builtinTargets) {
		if !p.removedStatic[name] {
			delete(p.removed, name)
		}
	}
	for i := 1; i < len(providers); i += 2 {
		if payload := overrideChild(providers[i], "payload"); payload != nil {
			for _, n := range payload.Content {
				if name := fieldValue(n, "name"); !p.removedStatic[name] {
					delete(p.removed, name)
				}
			}
		}
	}
	for _, n := range nodes {
		p.rejectRef(n, "dialer-proxy")
	}
	for i := 1; i < len(providers); i += 2 {
		provider := providers[i]
		p.rejectRef(provider, "proxy")
		p.rejectRef(provider, "dialer-proxy")
		p.rejectRef(overrideChild(provider, "override"), "dialer-proxy")
		if payload := overrideChild(provider, "payload"); payload != nil {
			for _, node := range payload.Content {
				p.rejectRef(node, "dialer-proxy")
			}
		}
	}
	ruleProviders := overrideChild(root, "rule-providers").Content
	for i := 1; i < len(ruleProviders); i += 2 {
		routingFields(ruleProviders[i]) // already checked by normalizeProviders
		p.rejectRef(ruleProviders[i], "proxy")
	}
	hasGlobal := false
	for _, g := range groups.Content {
		routingFields(g) // already checked by normalizeEntries
		name := fieldValue(g, "name")
		hasGlobal = hasGlobal || name == "GLOBAL"
		p.rewriteGroup(g, len(providers) != 0)
	}
	rules := overrideChild(root, "rules")
	p.rewriteRules(rules)
	sub := overrideChild(root, "sub-rules").Content
	for i := 1; i < len(sub); i += 2 {
		p.rewriteRules(sub[i])
	}
	p.rewriteDNS(overrideChild(root, "dns"))
	if len(nodes) == 0 && len(providers) == 0 {
		// Exhausted rules and the first implicit GLOBAL slot both mean
		// DIRECT. A mode change is also possible after the initial apply.
		last := ""
		if len(rules.Content) > 0 {
			last, _, _ = strings.Cut(rules.Content[len(rules.Content)-1].Value, ",")
		}
		if !strings.EqualFold(strings.TrimSpace(last), "MATCH") {
			rules.Content = append(rules.Content, scalar("MATCH,REJECT"))
		}
		if !hasGlobal {
			members := []string{"REJECT"}
			for _, g := range groups.Content {
				members = append(members, fieldValue(g, "name"))
			}
			groups.Content = append(groups.Content, defaults(map[string]any{
				"name": "GLOBAL", "type": "select", "proxies": members, "empty-fallback": "REJECT",
			}))
		}
	}
}

func (p *kernelProfile) rewriteGroup(g *yaml.Node, providers bool) {
	p.rejectRef(g, "empty-fallback")
	lostDefault := p.removed[fieldValue(g, "default-selected")]
	if lostDefault {
		removeField(g, "default-selected")
	}
	members, use := overrideChild(g, "proxies"), overrideChild(g, "use")
	if members == nil {
		members = sequence()
	}
	dropped := make([]int, len(members.Content)+1)
	kept := members.Content[:0]
	for i, n := range members.Content {
		dropped[i+1] = dropped[i]
		if p.removed[n.Value] {
			dropped[i+1]++
		} else {
			kept = append(kept, n)
		}
	}
	members.Content = kept
	changed := len(kept) != len(dropped)-1
	if use != nil {
		used := use.Content[:0]
		for _, n := range use.Content {
			if p.emptyProviders[n.Value] {
				changed = true
			} else {
				used = append(used, n)
			}
		}
		use.Content = used
	}
	all := routingEnabled(overrideChild(g, "include-all"))
	allProviders := all || routingEnabled(overrideChild(g, "include-all-providers"))
	changed = changed || allProviders && len(p.emptyProviders) > 0
	dynamic := all || routingEnabled(overrideChild(g, "include-all-proxies")) ||
		allProviders && providers || use != nil && len(use.Content) != 0
	var lostFirstProvider, providerFirst bool
	if pos := overrideChild(g, "use-position"); pos != nil && pos.Kind == yaml.MappingNode && (changed || lostDefault || len(p.emptyProviders) != 0) {
		lostFirstProvider, providerFirst = p.adjustPositions(pos, dropped, use, allProviders)
	}
	rejectGroup := func() {
		list := sequence()
		list.Content = append(list.Content, scalar("REJECT"))
		setField(g, "proxies", list)
		setField(g, "empty-fallback", scalar("REJECT"))
	}
	if changed && len(kept) == 0 && !dynamic {
		rejectGroup()
		return
	}
	// Do not accidentally promote DIRECT when the first/default choice
	// disappears. Keep the other options, including an explicit DIRECT.
	if len(kept) == 0 || providerFirst || !lostDefault && !lostFirstProvider && dropped[1] == 0 {
		return
	}
	direct := func(name string) bool {
		switch name {
		case "DIRECT", "COMPATIBLE", "PASS", "PASS-RULE":
			return true
		}
		return false
	}
	if !direct(kept[0].Value) {
		return
	}
	if fieldValue(g, "type") != "select" {
		// Automatic policies can skip a failed REJECT probe. When no
		// upstream remains, do not leave a direct route as the only pick.
		if !dynamic {
			for _, member := range kept {
				if !direct(member.Value) && member.Value != "REJECT" {
					return
				}
			}
			rejectGroup()
		}
		return
	}
	if fieldValue(g, "default-selected") != "" {
		return
	}
	setField(g, "default-selected", scalar("REJECT"))
	for _, member := range kept {
		if member.Value == "REJECT" {
			return
		}
	}
	members.Content = append(kept, scalar("REJECT"))
}

// use-position counts static slots before each provider. Preserve that
// ordering even if a filtered slot used to precede an explicit DIRECT.
func (p *kernelProfile) adjustPositions(pos *yaml.Node, dropped []int, use *yaml.Node, all bool) (lost, first bool) {
	used := map[string]bool{}
	if use != nil {
		for _, name := range use.Content {
			used[name.Value] = true
		}
	}
	kept := pos.Content[:0]
	for i := 0; i < len(pos.Content); i += 2 {
		key, v := pos.Content[i], pos.Content[i+1]
		n, err := strconv.ParseInt(strings.TrimSpace(v.Value), 0, 32)
		if p.emptyProviders[key.Value] {
			lost = lost || err == nil && n <= 0
			continue
		}
		if err == nil && n > 0 {
			if drop := dropped[min(int(n), len(dropped)-1)]; drop != 0 {
				n -= int64(drop)
				v.Value, v.Tag, v.Style = strconv.Itoa(int(n)), "!!int", 0
			}
		}
		first = first || err == nil && n <= 0 && (all || used[key.Value])
		kept = append(kept, key, v)
	}
	pos.Content = kept
	return lost, first
}

// Match config/src/rule.rs split_rule. A SUB-RULE names another list.
// Never drop the rule or replace occurrences in a pattern/provider name.
func (p *kernelProfile) rewriteRules(rules *yaml.Node) {
	for _, rule := range rules.Content {
		line := rule.Value
		head, rest, _ := strings.Cut(line, ",")
		switch kind := strings.ToUpper(strings.Trim(head, " ")); kind {
		case "SUB-RULE":
			continue
		case "MATCH":
		case "NOT", "OR", "AND", "DOMAIN-REGEX", "PROCESS-NAME-REGEX", "PROCESS-PATH-REGEX":
			rest = rest[strings.LastIndexByte(rest, ',')+1:]
		default:
			if kind == "URL-REGEX" || kind == "USER-AGENT" {
				if body, quoted := strings.CutPrefix(strings.TrimLeft(rest, " "), `"`); quoted {
					for at := strings.IndexByte(body, '"'); at >= 0; at = strings.IndexByte(body, '"') {
						body = strings.TrimLeft(body[at+1:], " ")
						if strings.HasPrefix(body, ",") {
							rest = body
							break
						}
					}
				}
			}
			_, rest, _ = strings.Cut(rest, ",")
		}
		target, _, _ := strings.Cut(rest, ",")
		if p.removed[strings.Trim(target, " ")] {
			rule.Value = line[:len(line)-len(rest)] + "REJECT" + rest[len(target):]
		}
	}
}

func (p *kernelProfile) rewriteDNS(dns *yaml.Node) {
	for i := 0; i < len(dns.Content); i += 2 {
		v := dns.Content[i+1]
		switch dns.Content[i].Value {
		case "nameserver", "default-nameserver", "proxy-server-nameserver", "direct-nameserver", "fallback":
			p.rewriteUpstream(v)
		case "nameserver-policy", "proxy-server-nameserver-policy":
			for j := 1; j < len(v.Content); j += 2 {
				p.rewriteUpstream(v.Content[j])
			}
		}
	}
}

// The DNS dialer treats unknown names as interfaces. The core decodes
// the fragment once, then uses its last bare item as the dialer.
func (p *kernelProfile) rewriteUpstream(v *yaml.Node) {
	if v.Kind == yaml.SequenceNode {
		for _, server := range v.Content {
			p.rewriteUpstream(server)
		}
		return
	}
	base, fragment, ok := strings.Cut(v.Value, "#")
	if !ok {
		return
	}
	decoded, err := url.PathUnescape(fragment)
	if err != nil {
		decoded = fragment
	}
	for end := len(decoded); end >= 0; {
		start := strings.LastIndexByte(decoded[:end], '&') + 1
		part := decoded[start:end]
		if !strings.Contains(part, "=") {
			if p.removed[part] {
				next := decoded[:start] + "REJECT" + decoded[end:]
				v.Value = base + "#" + strings.ReplaceAll(next, "%", "%25")
			}
			return
		}
		end = start - 1
	}
}
