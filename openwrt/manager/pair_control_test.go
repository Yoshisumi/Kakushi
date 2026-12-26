// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
)

func TestPCRequestShape(t *testing.T) {
	id := pcRef("test")
	for _, fields := range []string{
		`"op":"status"`,
		`"op":"start","view":"*"`,
		`"op":"stop","view":"*"`,
		`"op":"resume","view":"*"`,
		`"op":"mode","view":"*","mode":"global"`,
		`"op":"profile","view":"*","target":"*"`,
		`"op":"profiles","view":"*","offset":0`,
		`"op":"groups","view":"*","offset":64,"membership":"*"`,
		`"op":"nodes","view":"*","group":"*"`,
		`"op":"select","view":"*","group":"*","target":"*","membership":"*","offset":64`,
	} {
		input := strings.ReplaceAll("{"+fields, "*", id)
		if _, ok := pcParse([]byte(input + "}")); !ok {
			t.Errorf("rejected valid request %s", fields)
		}
		for _, extra := range []string{`,"action":true}`, `,"op":"status"}`, `,"unused":null}`, `} {}`} {
			if _, ok := pcParse([]byte(input + extra)); ok {
				t.Error("accepted a request with extra fields or trailing input")
			}
		}
	}
	for _, raw := range []string{
		`[]`, `null`, `{"Op":"status"}`, `{"op":"toggle","view":"*"}`, `{"op":"start"}`,
		`{"op":"stop","view":"*","offset":0}`, `{"op":"stop","view":null}`,
		`{"op":"mode","view":"*","mode":"DIRECT"}`, `{"op":"groups","view":"*","offset":1}`,
		`{"op":"groups","view":"*","offset":1.0,"membership":"*"}`, `{"op":"groups","view":"*","offset":null}`,
		`{"op":"groups","view":"*","offset":1073741825,"membership":"*"}`, `{"op":"nodes","view":"*","group":"../x"}`,
		`{"op":"profile","view":"*","target":"file:x.yaml"}`, `{"op":"select","view":"*","group":"*","target":"*"}`,
		`{"op":"status","o\u0070":"status"}`, `{"op":"groups","view":"*","offset":"0"}`,
	} {
		if _, ok := pcParse([]byte(strings.ReplaceAll(raw, "*", id))); ok {
			t.Errorf("accepted invalid request %s", raw)
		}
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if pairControl(ctx, []byte(`{"op":"status"}`))["error"] != "timeout" ||
		pairControl(ctx, []byte(`{"op":"unknown"}`))["error"] != "invalid" {
		t.Fatal("unexpected public error")
	}
}

func TestPCStatusAndRevision(t *testing.T) {
	s := pcState{phase: "idle", active: pcProfile{ID: pcRef("version"), Name: "https://example.invalid"}}
	reply := s.pcStatus(t.Context())
	if reply["management"] != true || reply["canStart"] != true || reply["profile"] != "[…]" ||
		!pcReference.MatchString(reply["view"].(string)) || !s.pcAccepts("profile") || s.pcAccepts("stop") {
		t.Fatal("unexpected idle view")
	}
	for _, change := range []func(*pcState){
		func(v *pcState) { v.active.ID = pcRef("next") },
		func(v *pcState) { v.config.revision = "switched" },
		func(v *pcState) { v.runtime.runningConfig = "intervening start" },
		func(v *pcState) { v.runtime.pidFile = "respawned" },
		func(v *pcState) { v.runtime.paused = "another pause" },
	} {
		next := s
		change(&next)
		if next.pcView() == s.pcView() {
			t.Error("stale view remained valid")
		}
	}
	s.phase = "starting"
	if !s.pcAccepts("stop") || s.pcAccepts("select") || s.pcAccepts("start") {
		t.Fatal("unexpected startup action")
	}
	s.phase = "running"
	if !s.pcAccepts("mode") || !s.pcAccepts("groups") || s.pcAccepts("profiles") || s.pcAccepts("resume") {
		t.Fatal("unexpected running action")
	}
	s.runtime.paused = "paused"
	if !s.pcAccepts("resume") || !s.pcAccepts("stop") {
		t.Fatal("cannot recover from pause")
	}
}

func TestPCCatalog(t *testing.T) {
	home := t.TempDir()
	dir := filepath.Join(home, "profiles")
	if err := os.Mkdir(dir, 0700); err != nil {
		t.Fatal(err)
	}
	write := func(name, data string) {
		t.Helper()
		if err := os.WriteFile(filepath.Join(dir, name), []byte(data), 0600); err != nil {
			t.Fatal(err)
		}
	}
	for _, name := range []string{"z.yaml", "a.yml", "ignored", ".dot.yaml", "a:b.yml", "line\nbreak.yaml"} {
		write(name, "rules: []")
	}
	if err := os.Symlink("a.yml", filepath.Join(dir, "link.yaml")); err != nil {
		t.Fatal(err)
	}
	cfg := pcConfig{Subscriptions: []string{"local_2", "../x", "bad:section"}}
	rows, err := pcCatalog(t.Context(), home, cfg)
	if err != nil || len(rows) != 3 || rows[0].Key != "file:a.yml" || rows[1].Key != "file:z.yaml" ||
		rows[2].Key != "subscription:local_2" || rows[2].Path != filepath.Join(home, "subscriptions/local_2.yaml") {
		t.Fatal("catalogue included an unsafe file or lost an uncached subscription")
	}
	write("a.yml", "rules: [MATCH,DIRECT]")
	next, err := pcCatalog(t.Context(), home, cfg)
	if err != nil || len(next) != len(rows) || next[0].ID == rows[0].ID || next[1].ID != rows[1].ID {
		t.Fatal("wrong profile revision")
	}
}

func TestPCLabelAndGroups(t *testing.T) {
	for _, name := range []string{" ", "demo@example.invalid", "secret", "token=some", "Bearer value", "x?y",
		"x\u202ey", "x\u2068y", "x\u0085y", "x\\y", "s%2Fy", strings.Repeat("a", 32), strings.Repeat("界", 129)} {
		if pcLabel(name) != "[…]" {
			t.Error("unsafe label escaped redaction")
		}
	}
	if pcLabel("日本 01 · 東京") != "日本 01 · 東京" || pcRef("A", "BC") == pcRef("AB", "C") {
		t.Fatal("unexpected redaction or ambiguous reference")
	}
	label := "https://example.invalid"
	proxies := map[string]pcProxy{
		"GLOBAL": {Name: "GLOBAL", Type: "Selector", All: []string{}, Hidden: true},
		"Z":      {Name: "Z", Type: "URLTest", All: []string{}, Now: &label},
		"A":      {Name: "A", Type: "Selector", All: []string{}},
		"H":      {Name: "H", Type: "Selector", All: []string{}, Hidden: true},
		"leaf":   {Name: "leaf", Type: "Direct"},
	}
	groups, err := pcGroups([]byte("proxy-groups: [{name: Z}, {name: H}, {name: A}]"), proxies)
	if err != nil || len(groups) != 3 || groups[0].Name != "Z" || groups[1].Name != "A" || groups[2].Name != "GLOBAL" {
		t.Fatal("group order/visibility")
	}
	page, err := pcGroupPage(pcRequest{}, groups)
	if err != nil || page["rows"].([]pcRow)[0].Enabled || page["rows"].([]pcRow)[0].Detail != "[…]" {
		t.Fatal("group state or label")
	}
	q := pcRequest{membership: page["membership"].(string)}
	groups[0].Now = nil
	if _, err := pcGroupPage(q, groups); err != nil {
		t.Fatal("group selection invalidated group walk")
	}
	slices.Reverse(groups)
	if _, err := pcGroupPage(q, groups); err != pcStale {
		t.Fatal("accepted reordered groups")
	}
	explicit, err := pcGroups([]byte("proxy-groups: [{name: GLOBAL}, {name: A}, {name: Z}]"), proxies)
	if err != nil || len(explicit) != 2 {
		t.Fatal("explicitly hidden GLOBAL was shown")
	}
}

func TestPCNodeWalk(t *testing.T) {
	g := pcProxy{Name: "pick", Type: "Selector", All: make([]string, 2*pcPageSize+1)}
	for i := range g.All {
		g.All[i] = fmt.Sprintf("n%d", i)
	}
	g.All[1] = g.All[0]
	g.Now = &g.All[len(g.All)-1]
	q := pcRequest{op: "nodes", group: g.pcID()}
	page, _, err := pcNodes(t.Context(), q, g, nil)
	if err != nil || page["total"] != len(g.All) {
		t.Fatal("node list")
	}
	rows := page["rows"].([]pcRow)
	if len(rows) != pcPageSize || rows[0].ID == rows[1].ID {
		t.Fatal("duplicate name or first page")
	}
	q.membership = page["membership"].(string)
	q.offset = pcPageSize
	q.op = "select"
	q.target = rows[0].ID
	if _, _, err := pcNodes(t.Context(), q, g, nil); err != pcStale {
		t.Fatal("accepted a different page's target")
	}
	q.offset = 0
	if _, chosen, err := pcNodes(t.Context(), q, g, nil); err != nil || chosen != g.All[0] {
		t.Fatal("lost valid target")
	}
	q.op, q.target = "nodes", ""
	for _, change := range []func(*pcProxy){
		func(p *pcProxy) { p.Now = nil },
		func(p *pcProxy) { p.Now = &g.All[pcPageSize] },
		func(p *pcProxy) { p.All = append(slices.Clone(g.All), "added") },
		func(p *pcProxy) { p.Type = "Fallback" },
	} {
		changed := g
		change(&changed)
		if _, _, err := pcNodes(t.Context(), q, changed, nil); err != pcStale {
			t.Error("accepted changed membership or selection")
		}
	}
	if _, _, err := pcNodes(t.Context(), q, g, map[string]pcProxy{g.All[0]: {Type: "Direct"}}); err != pcStale {
		t.Fatal("accepted a changed member type")
	}
	q.offset = len(g.All) - 1
	last, _, err := pcNodes(t.Context(), q, g, nil)
	if err != nil || len(last["rows"].([]pcRow)) != 1 || !last["rows"].([]pcRow)[0].Checked {
		t.Fatal("last page")
	}
	q.offset++
	if _, _, err := pcNodes(t.Context(), q, g, nil); err != pcStale {
		t.Fatal("accepted empty final page")
	}
}

func TestPCControllerReadback(t *testing.T) {
	var mode, choice atomic.Bool
	var changes atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.Method + " " + r.URL.EscapedPath() {
		case "GET /configs":
			if mode.Load() {
				fmt.Fprint(w, `{"mode":"global"}`)
			} else {
				fmt.Fprint(w, `{"mode":"rule"}`)
			}
		case "GET /traffic":
			fmt.Fprintln(w, `{"up":12,"down":-1,"upTotal":999}`)
			fmt.Fprintln(w, `{"up":90,"down":90}`)
		case "GET /proxies":
			fmt.Fprint(w, `{"proxies":{"a/b":{"name":"a/b","type":"Selector","all":["one","two"],"now":"one"}}}`)
		case "PATCH /configs", "PUT /proxies/a%2Fb":
			var fields map[string]string
			if json.NewDecoder(r.Body).Decode(&fields) != nil || len(fields) != 1 {
				t.Error("bad change payload")
			}
			if r.Method == "PATCH" {
				mode.Store(fields["mode"] == "global")
			} else {
				choice.Store(fields["name"] == "two")
			}
			changes.Add(1)
			w.WriteHeader(http.StatusNoContent)
		case "GET /proxies/a%2Fb":
			if choice.Load() && changes.Load() == 2 {
				fmt.Fprint(w, `{"name":"a/b","type":"Selector","all":["one","two"],"now":"two"}`)
			} else {
				fmt.Fprint(w, `{"name":"a/b","type":"Selector","all":["one","two"],"now":"one"}`)
			}
		default:
			t.Error("unexpected controller endpoint")
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer server.Close()
	c := pcController{panelGroupController{strings.TrimPrefix(server.URL, "http://"), randomKey(), server.Client()},
		[]byte("proxy-groups: [{name: a/b}]")}
	ctx := t.Context()
	if up, down := pcTraffic(ctx, c); up != 12 || down != 0 {
		t.Fatal("expected the first speed sample")
	}
	current := func() bool { return true }
	if _, err := c.pcExecute(ctx, pcRequest{op: "mode", mode: "global"}, current); err != nil || !mode.Load() {
		t.Fatal("mode change")
	}
	q := pcRequest{op: "nodes", group: pcRef("group", "a/b", "Selector")}
	page, err := c.pcExecute(ctx, q, current)
	if err != nil {
		t.Fatal("could not open selector")
	}
	q.op, q.target, q.membership = "select", page["rows"].([]pcRow)[1].ID, page["membership"].(string)
	if _, err := c.pcExecute(ctx, q, func() bool { return false }); err != pcStale || changes.Load() != 1 {
		t.Fatal("selection persisted after session changed")
	}
	if _, err := c.pcExecute(ctx, q, current); err != nil || !choice.Load() {
		t.Fatal("selection failed")
	}
	if _, err := c.pcExecute(ctx, q, current); err != pcStale || changes.Load() != 2 {
		t.Fatal("selection changed during catalogue inspection")
	}
	choice.Store(false)
	if _, err := c.pcExecute(ctx, q, current); err != pcStale || changes.Load() != 3 {
		t.Fatal("204 without a matching readback was accepted")
	}
}
