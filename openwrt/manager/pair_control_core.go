// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"slices"
	"strconv"
	"time"

	"gopkg.in/yaml.v3"
)

type pcController struct {
	panelGroupController
	raw []byte
}

func pcConnect(r pcRuntime) (pcController, error) {
	raw, secret, err := readFullConfig(fullConfig)
	if err != nil || r.pid <= 0 || pcCurrent() != r {
		return pcController{}, pcStale
	}
	// panelClient verifies the connected socket's listener before sending
	// authorization. Never reuse an idle connection across device requests.
	client := panelClient(func() int {
		if pcCurrent() != r {
			return 0
		}
		return r.pid
	})
	return pcController{panelGroupController{controller, secret, client}, raw}, nil
}

func (c pcController) pcGet(ctx context.Context, path string, limit int64, dst any) error {
	switch c.get(ctx, path, 3*time.Second, limit, dst) {
	case http.StatusOK:
		return nil
	case http.StatusNotFound:
		return pcStale
	case http.StatusGatewayTimeout:
		return context.DeadlineExceeded
	default:
		return pcFailed
	}
}

func (c pcController) pcCall(ctx context.Context, method, path string, payload []byte) (*http.Response, error) {
	req, err := http.NewRequestWithContext(ctx, method, "http://"+c.backend+path, bytes.NewReader(payload))
	if err != nil || c.secret == "" {
		return nil, pcFailed
	}
	req.Header.Set("Authorization", "Bearer "+c.secret)
	req.Header.Set("Content-Type", "application/json")
	return c.client.Do(req)
}

func (c pcController) pcChange(ctx context.Context, method, path string, fields map[string]string) error {
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	payload, err := json.Marshal(fields)
	if err != nil {
		return pcFailed
	}
	resp, err := c.pcCall(ctx, method, path, payload)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	switch resp.StatusCode {
	case http.StatusNoContent:
		return nil
	case http.StatusNotFound, http.StatusBadRequest:
		return pcStale
	default:
		return pcFailed
	}
}

func pcReadMode(ctx context.Context, c pcController) (string, error) {
	var config struct{ Mode string }
	if err := c.pcGet(ctx, "/configs", 1<<20, &config); err != nil {
		return "", err
	}
	if !pcMode(config.Mode) {
		return "", pcFailed
	}
	return config.Mode, nil
}

func pcTraffic(ctx context.Context, c pcController) (int64, int64) {
	// /traffic is a live NDJSON stream, with one speed sample per second.
	ctx, cancel := context.WithTimeout(ctx, 1800*time.Millisecond)
	defer cancel()
	resp, err := c.pcCall(ctx, http.MethodGet, "/traffic", nil)
	if err != nil {
		return 0, 0
	}
	defer resp.Body.Close()
	var sample struct{ Up, Down int64 }
	if resp.StatusCode != http.StatusOK || json.NewDecoder(io.LimitReader(resp.Body, 4096)).Decode(&sample) != nil {
		return 0, 0
	}
	return max(0, sample.Up), max(0, sample.Down)
}

type pcProxy struct {
	Name, Type string
	Now        *string
	All        []string
	Hidden     bool
}

func (p pcProxy) pcID() string { return pcRef("group", p.Name, p.Type) }

func (p pcProxy) pcSelectable() bool {
	return p.Type == "Selector" && panelGroupSegment(p.Name)
}

func (c pcController) pcVerifyChoice(ctx context.Context, path string, g pcProxy, expected *string) error {
	var live pcProxy
	if err := c.pcGet(ctx, path, panelProviderBodyLimit, &live); err != nil {
		return err
	}
	if live.Name != g.Name || live.Type != g.Type || live.Hidden != g.Hidden || !slices.Equal(live.All, g.All) ||
		(live.Now == nil) != (expected == nil) || expected != nil && *live.Now != *expected {
		return pcStale
	}
	return nil
}

// /proxies returns a map without the RPC order field. Restore declaration
// order from the exact generated runtime config, including explicit GLOBAL.
func pcGroups(raw []byte, proxies map[string]pcProxy) ([]pcProxy, error) {
	var profile struct {
		Groups []struct {
			Name string `yaml:"name"`
		} `yaml:"proxy-groups"`
	}
	if yaml.Unmarshal(raw, &profile) != nil {
		return nil, pcFailed
	}
	var groups []pcProxy
	declared := make(map[string]bool)
	for _, g := range profile.Groups {
		declared[g.Name] = true
		if p, ok := proxies[g.Name]; ok && p.All != nil && !p.Hidden {
			groups = append(groups, p)
		}
	}
	var others []string
	for name, p := range proxies {
		if p.Name != name || p.Type == "" {
			return nil, pcFailed
		}
		if p.All != nil && !p.Hidden && !declared[name] && name != "GLOBAL" {
			others = append(others, name)
		}
	}
	slices.Sort(others)
	for _, name := range others {
		groups = append(groups, proxies[name])
	}
	if g, ok := proxies["GLOBAL"]; ok && !declared["GLOBAL"] && g.All != nil {
		groups = append(groups, g)
	}
	return groups, nil
}

func pcGroupPage(q pcRequest, groups []pcProxy) (map[string]any, error) {
	rows := make([]pcRow, 0, len(groups))
	for _, p := range groups {
		row := pcRow{ID: p.pcID(), Name: p.Name, Enabled: p.pcSelectable()}
		if p.Now != nil {
			row.Detail = *p.Now
		}
		rows = append(rows, row)
	}
	return pcPage(q, rows, "groups")
}

func pcNodes(ctx context.Context, q pcRequest, g pcProxy, proxies map[string]pcProxy) (map[string]any, string, error) {
	if !g.pcSelectable() || g.pcID() != q.group || g.All == nil {
		return nil, "", pcStale
	}
	selection := "missing"
	if g.Now != nil {
		selection = "selected:" + *g.Now
	}
	rows := make([]pcRow, len(g.All))
	chosen := -1
	for i, name := range g.All {
		if err := ctx.Err(); err != nil {
			return nil, "", err
		}
		id := pcRef("node", g.Name, strconv.Itoa(i), name, proxies[name].Type)
		rows[i] = pcRow{ID: id, Name: name, Checked: g.Now != nil && *g.Now == name, Enabled: true}
		if q.target == id && i >= q.offset && i < q.offset+pcPageSize {
			chosen = i
		}
	}
	page, err := pcPage(q, rows, "members", g.pcID(), selection)
	if q.op == "nodes" || err != nil {
		return page, "", err
	}
	if chosen < 0 || q.membership == "" || q.op != "select" {
		return nil, "", pcStale
	}
	return nil, g.All[chosen], nil
}

func pcCore(ctx context.Context, r pcRuntime, q pcRequest) (map[string]any, error) {
	c, err := pcConnect(r)
	if err != nil {
		return nil, err
	}
	defer c.client.CloseIdleConnections()
	current := func() bool { return ctx.Err() == nil && pcCurrent() == r }
	reply, err := c.pcExecute(ctx, q, current)
	if !current() {
		return nil, pcStale
	}
	return reply, err
}

func (c pcController) pcExecute(ctx context.Context, q pcRequest, current func() bool) (map[string]any, error) {
	if q.op == "mode" {
		mode, err := pcReadMode(ctx, c)
		if err != nil || mode == q.mode {
			return nil, err
		}
		if !pcMode(q.mode) || !current() {
			return nil, pcStale
		}
		if err := c.pcChange(ctx, http.MethodPatch, "/configs", map[string]string{"mode": q.mode}); err != nil {
			return nil, err
		}
		mode, err = pcReadMode(ctx, c)
		if err == nil && mode != q.mode {
			err = pcStale
		}
		return nil, err
	}
	var catalog struct{ Proxies map[string]pcProxy }
	if err := c.pcGet(ctx, "/proxies", panelProviderBodyLimit, &catalog); err != nil {
		return nil, err
	}
	if catalog.Proxies == nil {
		return nil, pcFailed
	}
	groups, err := pcGroups(c.raw, catalog.Proxies)
	if err != nil {
		return nil, err
	}
	if q.op == "groups" {
		return pcGroupPage(q, groups)
	}
	for _, g := range groups {
		if g.pcID() != q.group {
			continue
		}
		page, name, err := pcNodes(ctx, q, g, catalog.Proxies)
		if err != nil || q.op == "nodes" || g.Now != nil && name == *g.Now {
			return page, err
		}
		// A panel action can race the larger catalogue read.
		path := "/proxies/" + url.PathEscape(g.Name)
		if err := c.pcVerifyChoice(ctx, path, g, g.Now); err != nil {
			return nil, err
		}
		if !current() {
			return nil, pcStale
		}
		if err := c.pcChange(ctx, http.MethodPut, path, map[string]string{"name": name}); err != nil {
			return nil, err
		}
		return nil, c.pcVerifyChoice(ctx, path, g, &name)
	}
	return nil, pcStale
}
