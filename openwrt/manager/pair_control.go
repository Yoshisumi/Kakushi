// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"
)

const pcPageSize = 64

var (
	pcScope     = sync.OnceValue(randomKey)
	pcReference = regexp.MustCompile(`^[0-9a-f]{64}$`)
	pcSensitive = regexp.MustCompile(`(?i)%[0-9a-f]{2}|[a-z0-9_+/-]{32,}|\b(?:authorization|bearer|password|passwd|secret|token|uuid|api[-_ ]?key|private[-_ ]?key)\b`)
	pcStale     = errors.New("stale")
	pcBusy      = errors.New("busy")
	pcFailed    = errors.New("failed")
)

// References are local to this daemon lifetime. Never accept a peer's path,
// UCI section, group name or member name as an operation argument.
func pcRef(fields ...string) string {
	h := sha256.New()
	h.Write([]byte(pcScope()))
	var size [4]byte
	for _, field := range fields {
		binary.BigEndian.PutUint32(size[:], uint32(len(field)))
		h.Write(size[:])
		h.Write([]byte(field))
	}
	return hex.EncodeToString(h.Sum(nil))
}

func pcLabel(raw string) string {
	const hidden = "[…]"
	if len(raw) > 128*3 || !utf8.ValidString(raw) || strings.TrimSpace(raw) == "" ||
		strings.ContainsAny(raw, "@?#\\=&{}<>:/\u2028\u2029") || pcSensitive.MatchString(raw) {
		return hidden
	}
	units := 0
	for _, r := range raw {
		units++
		if r > 0xffff {
			units++
		}
		if units > 128 || unicode.IsControl(r) || r >= 0x202a && r <= 0x202e || r >= 0x2066 && r <= 0x2069 {
			return hidden
		}
	}
	return raw
}

type pcRequest struct {
	op, view, mode, group, target, membership string
	offset                                    int
}

func pcMode(mode string) bool {
	return mode == "rule" || mode == "global" || mode == "direct"
}

func pcParse(raw json.RawMessage) (q pcRequest, ok bool) {
	if len(raw) > 4096 || !utf8.Valid(raw) || !json.Valid(raw) {
		return q, false
	}
	d := json.NewDecoder(bytes.NewReader(raw))
	if start, _ := d.Token(); start != json.Delim('{') {
		return q, false
	}
	fields := make(map[string]json.RawMessage)
	for d.More() {
		key, _ := d.Token()
		k, valid := key.(string)
		var v json.RawMessage
		if !valid || fields[k] != nil || len(fields) >= 6 || d.Decode(&v) != nil || v[0] == 'n' {
			return q, false
		}
		fields[k] = v
	}
	pop := func(key string, dst any) bool {
		v := fields[key]
		delete(fields, key)
		return json.Unmarshal(v, dst) == nil
	}
	ref := func(key string, dst *string) bool { return pop(key, dst) && pcReference.MatchString(*dst) }
	if !pop("op", &q.op) {
		return q, false
	}
	if q.op == "status" {
		return q, len(fields) == 0
	}
	if !ref("view", &q.view) {
		return q, false
	}
	switch q.op {
	case "start", "stop", "resume":
	case "mode":
		if !pop("mode", &q.mode) || !pcMode(q.mode) {
			return q, false
		}
	case "profile":
		if !ref("target", &q.target) {
			return q, false
		}
	case "groups", "profiles", "nodes", "select":
		if fields["offset"] != nil && (!pop("offset", &q.offset) || q.offset < 0 || q.offset > 1<<30) {
			return q, false
		}
		if (q.op == "nodes" || q.op == "select") && !ref("group", &q.group) ||
			q.op == "select" && !ref("target", &q.target) ||
			(q.offset > 0 || q.op == "select" || fields["membership"] != nil) && !ref("membership", &q.membership) {
			return q, false
		}
	default:
		return q, false
	}
	return q, len(fields) == 0
}

type pcRow struct {
	ID      string `json:"id"`
	Name    string `json:"name"`
	Checked bool   `json:"checked"`
	Enabled bool   `json:"enabled"`
	Detail  string `json:"detail,omitempty"`
}

// Cover all pages, including the selected member even if it is off-screen.
// Group detail changes alone must not invalidate group pagination.
func pcPage(q pcRequest, rows []pcRow, scope ...string) (map[string]any, error) {
	if q.offset < 0 || q.offset > len(rows) || q.offset == len(rows) && q.offset != 0 {
		return nil, pcStale
	}
	var ids strings.Builder
	for _, row := range rows {
		ids.WriteString(row.ID)
	}
	stamp := pcRef(append(scope, ids.String())...)
	if q.membership != "" && q.membership != stamp {
		return nil, pcStale
	}
	page := make([]pcRow, 0, pcPageSize)
	for _, row := range rows[q.offset:min(q.offset+pcPageSize, len(rows))] {
		row.Name = pcLabel(row.Name)
		if row.Detail != "" {
			row.Detail = pcLabel(row.Detail)
		}
		page = append(page, row)
	}
	return map[string]any{"ok": true, "offset": q.offset, "total": len(rows), "rows": page, "membership": stamp}, nil
}

type pcState struct {
	runtime pcRuntime
	config  pcConfig
	rows    []pcProfile
	active  pcProfile
	phase   string
	busy    bool
}

func (s pcState) pcView() string {
	r := s.runtime
	return pcRef(s.phase, strconv.Itoa(r.pid), r.pidFile, r.started, r.paused, r.runningConfig,
		s.config.revision, s.config.Profile, s.active.ID, r.mixin)
}

func (s pcState) pcAccepts(op string) bool {
	switch op {
	case "start", "profiles", "profile":
		return s.phase == "idle"
	case "stop":
		return s.phase == "running" || s.phase == "starting"
	case "resume":
		return s.phase == "running" && s.runtime.paused != ""
	case "mode", "groups", "nodes", "select":
		return s.phase == "running"
	}
	return false
}

func (s pcState) pcStatus(ctx context.Context) map[string]any {
	r := map[string]any{
		"ok": true, "management": true, "view": s.pcView(), "phase": s.phase,
		"busy": s.busy, "paused": s.phase == "running" && s.runtime.paused != "",
		"canStart": s.phase == "idle" && s.active.ID != "", "up": 0, "down": 0,
	}
	if s.active.ID != "" && (s.phase == "running" || s.phase == "idle") {
		r["profile"] = pcLabel(s.active.Name)
	}
	if s.phase == "running" {
		// An unavailable metrics stream must never hide the stop control.
		if c, err := pcConnect(s.runtime); err == nil {
			defer c.client.CloseIdleConnections()
			if mode, err := pcReadMode(ctx, c); err == nil {
				r["mode"] = mode
				r["up"], r["down"] = pcTraffic(ctx, c)
			}
		}
	}
	return r
}

func pcDispatch(ctx context.Context, q pcRequest) (map[string]any, error) {
	lock, err := pcLock()
	if err != nil && (q.op != "status" || err != pcBusy) {
		return nil, err
	}
	if lock != nil {
		defer lock.Close()
	}
	s, err := pcSnapshot(ctx)
	if err != nil {
		return nil, err
	}
	s.busy = s.config.Pending || lock == nil
	if q.op == "status" {
		reply := s.pcStatus(ctx)
		if s.runtime != pcCurrent() {
			return nil, pcStale
		}
		return reply, nil
	}
	if !s.pcAccepts(q.op) || q.view != s.pcView() {
		return nil, pcStale
	}
	if s.busy {
		return nil, pcBusy
	}
	switch q.op {
	case "profiles":
		rows := make([]pcRow, 0, len(s.rows))
		for _, p := range s.rows {
			rows = append(rows, pcRow{ID: p.ID, Name: p.Name, Checked: p.Key == s.config.Profile, Enabled: true})
		}
		return pcPage(q, rows, "profiles")
	case "profile":
		for _, p := range s.rows {
			if p.ID == q.target {
				return nil, pcChoose(ctx, s, p)
			}
		}
		return nil, pcStale
	case "start", "stop", "resume":
		if q.op == "start" && s.active.ID == "" {
			return map[string]any{"ok": false, "error": "profile"}, nil
		}
		return nil, pcInit(ctx, lock, s, q.op)
	default:
		return pcCore(ctx, s.runtime, q)
	}
}

func pairControl(ctx context.Context, request json.RawMessage) map[string]any {
	fail := func(code string) map[string]any { return map[string]any{"ok": false, "error": code} }
	q, ok := pcParse(request)
	if !ok {
		return fail("invalid")
	}
	ctx, cancel := context.WithTimeout(ctx, 9*time.Second)
	defer cancel()
	if ctx.Err() != nil {
		return fail("timeout")
	}
	reply, err := pcDispatch(ctx, q)
	switch {
	case ctx.Err() != nil || errors.Is(err, context.DeadlineExceeded):
		return fail("timeout")
	case err == pcBusy:
		return fail("busy")
	case err == pcStale:
		return fail("stale")
	case err != nil:
		return fail("failed")
	case reply == nil:
		return map[string]any{"ok": true}
	default:
		return reply
	}
}
