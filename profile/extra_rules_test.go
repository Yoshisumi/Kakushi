package main

import (
	"reflect"
	"testing"
)

func TestPreviewExtraReferences(t *testing.T) {
	cmd := concordInput(t, `
proxies:
  - {name: node, type: direct}
  - {name: 123, type: direct}
  - {name: REJECT-IMG, type: direct}
proxy-groups:
  - {name: "My Group", type: select, proxies: [node]}
proxy-providers:
  pool: {type: inline, payload: [{name: member, type: direct}]}
rule-providers:
  sites: {type: file, path: ./missing.yaml, behavior: domain}
rules:
  - MATCH,unrelated
`)
	cmd.Action = "preview"
	cmd.Rules = []string{
		"DOMAIN,x,DIRECT", "DOMAIN,x,REJECT", "DOMAIN,x,REJECT-DROP",
		"DOMAIN,x,GLOBAL", "DOMAIN,x,PASS", "DOMAIN,x,PASS-RULE", "DOMAIN,x,COMPATIBLE",
		"DOMAIN,x,node", "DOMAIN,x,123", "DOMAIN,x,REJECT-IMG",
		"RULE-SET,sites,My Group,no-resolve", "GEOSITE,unloaded,DIRECT",
	}
	if result := run(cmd); result["error"] != nil || result["rules"] != len(cmd.Rules)+1 {
		t.Fatal("valid references rejected")
	}
	for _, bad := range []string{
		"DOMAIN,example.invalid,NONEXISTENT-GROUP", "DOMAIN,x,Node",
		"DOMAIN,x,pool", "DOMAIN,x,member", "DOMAIN,x,sites",
		"RULE-SET,pool,DIRECT", "RULE-SET,Sites,node", "RULE-SET,sites,missing,no-resolve",
		"DOMAIN-SUFFIX,+.example.test,REJECT", "DOMAIN,*.example.test,REJECT",
	} {
		cmd.Rules = []string{"DOMAIN,x,node", bad, "DOMAIN,x,other"}
		if !reflect.DeepEqual(run(cmd), response{"error": "extra_rule", "line": 2}) {
			t.Fatal("expected only error code and first failing position")
		}
	}
	cmd.Rules = nil
	if result := run(cmd); result["error"] != nil || result["rules"] != 1 {
		t.Fatal("clearing additions should ignore base rules")
	}
}

func TestPreviewExtraConcordReplies(t *testing.T) {
	cmd := concordInput(t, "mode: rule\n")
	cmd.Action = "preview"
	for _, name := range []string{"REJECT-NO-DROP", "REJECT-TINYGIF", "REJECT-IMG",
		"REJECT-DICT", "REJECT-ARRAY", "REJECT-200", "REJECT-VIDEO"} {
		cmd.Rules = []string{"DOMAIN,x,DIRECT", "DOMAIN,x," + name}
		if result := run(cmd); result["error"] != nil {
			t.Fatal("Concord builtin should be accepted")
		}
	}
	cmd.Rules = append(cmd.Rules, "DOMAIN,x,REJECT-200", "RULE-SET,missing,REJECT-IMG")
	if !reflect.DeepEqual(run(cmd), response{"error": "extra_rule", "line": 4}) {
		t.Fatal("incorrect first error position")
	}
}
