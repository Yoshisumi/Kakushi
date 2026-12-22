package main

import (
	"strings"
	"unicode"
	"unicode/utf8"

	"gopkg.in/yaml.v3"
)

// Positions are one-based in the compact additions. Base routing expressions
// are passed intact to Concord, including logical rules and sub-rules.
func extraRuleError(root *yaml.Node, extra []string) int {
	if len(extra) == 0 {
		return 0
	}
	targets := make(map[string]bool)
	for _, name := range strings.Fields(`DIRECT REJECT REJECT-DROP GLOBAL PASS PASS-RULE COMPATIBLE
		REJECT-NO-DROP REJECT-TINYGIF REJECT-IMG REJECT-DICT REJECT-ARRAY REJECT-200 REJECT-VIDEO`) {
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
		if len(f) != 3 && !(len(f) == 4 && f[3] == "no-resolve") || !targets[f[2]] || strings.TrimSpace(f[1]) == "" {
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
