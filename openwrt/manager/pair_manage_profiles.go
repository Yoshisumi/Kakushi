// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"context"
	"encoding/base64"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"unicode"
	"unicode/utf16"
	"unicode/utf8"
)

type pmStore struct {
	home     string
	list     func(context.Context) ([]pcProfile, string, error)
	activate func(context.Context, string) error
	idle     func() bool
	check    func(context.Context, string) error
	commands *sync.Mutex
}

func pmIdle() bool {
	// Pausing packet interception leaves the core running.
	_, err := os.Lstat(runDir + "/started.flag")
	return os.IsNotExist(err) && controllerPID() == 0
}

func pmValidName(name string) bool {
	if name == "" || len(name) > 180 || name != strings.TrimSpace(name) ||
		name == "[…]" || strings.HasPrefix(name, ".") || strings.HasPrefix(name, "-") ||
		pcLabel(name) != name || len(utf16.Encode([]rune(name))) > 100 {
		return false
	}
	for _, r := range name {
		if !(unicode.IsLetter(r) || unicode.IsNumber(r) || unicode.IsMark(r) || unicode.Is(unicode.So, r) ||
			strings.ContainsRune(" ._+-()[]（）【】", r)) || r == utf8.RuneError {
			return false
		}
	}
	return true
}

// Preserve the display name without a sidecar or any non-ASCII filesystem
// component. Reserve this prefix even for a literal ASCII name.
const pmPrefix = "kpm1-"

func pmFilename(name string) string {
	if strings.HasPrefix(name, pmPrefix) || strings.IndexFunc(name, func(r rune) bool { return r > 127 }) >= 0 {
		return pmPrefix + base64.RawURLEncoding.EncodeToString([]byte(name)) + ".yaml"
	}
	ext := filepath.Ext(name)
	switch strings.ToLower(ext) {
	case ".yaml", ".yml":
		return strings.TrimSuffix(name, ext) + strings.ToLower(ext)
	}
	return name + ".yaml"
}

func pmDisplayName(name string) string {
	if strings.HasPrefix(name, pmPrefix) && strings.HasSuffix(name, ".yaml") && len(name) <= 255 {
		encoded := strings.TrimSuffix(strings.TrimPrefix(name, pmPrefix), ".yaml")
		raw, err := base64.RawURLEncoding.DecodeString(encoded)
		if err == nil && pmValidName(string(raw)) && pmFilename(string(raw)) == name {
			return string(raw)
		}
	}
	return name
}

type pmRow struct {
	pcProfile
	sub  bool
	info os.FileInfo
}

type pmCatalog struct {
	rows         []pmRow
	index        map[string]int
	view, active string
	idle         bool
}

func pmDirect(path string) bool {
	actual, err := filepath.EvalSymlinks(path)
	return err == nil && actual == path
}

func pmRegular(info os.FileInfo) bool {
	return info != nil && info.Mode().IsRegular() && info.Sys().(*syscall.Stat_t).Nlink == 1
}

// Reconstruct the complete expected path from the *local* UCI key and
// require equality even for read-only requests. No peer-supplied paths.
func (s pmStore) row(p pcProfile) (pmRow, bool) {
	r := pmRow{pcProfile: p}
	kind, name, ok := strings.Cut(p.Key, ":")
	if !ok || !pmRef.MatchString(p.ID) {
		return r, false
	}
	switch kind {
	case "file":
		if !pcFileName(name) || p.Path != s.home+"/profiles/"+name {
			return r, false
		}
		r.Name = pmDisplayName(name)
	case "subscription":
		if !pcSection.MatchString(name) || p.Path != s.home+"/subscriptions/"+name+".yaml" {
			return r, false
		}
		r.sub = true
	default:
		return r, false
	}
	if !pmDirect(filepath.Dir(p.Path)) {
		return r, false
	}
	info, err := os.Lstat(p.Path)
	if r.sub && os.IsNotExist(err) {
		return r, true // A locally configured subscription with no cache yet.
	}
	if err != nil || !pmRegular(info) {
		return r, false
	}
	r.info = info
	return r, true
}

func (s pmStore) catalog(ctx context.Context) (pmCatalog, string) {
	rows, active, err := s.list(ctx)
	c := pmCatalog{active: active, idle: s.idle(), index: make(map[string]int)}
	if err == pcBusy {
		return c, "busy"
	}
	if err == pcStale {
		return c, "stale"
	}
	if err != nil || ctx.Err() != nil {
		return c, "failed"
	}
	fields := []string{"profiles", fmt.Sprint(c.idle), active, pcRevision(s.home + "/run/config.yaml")}
	if s.home == dataDir {
		fields = append(fields, pcRevision("/etc/config/kakushi"))
	}
	for _, p := range rows {
		r, ok := s.row(p)
		if !ok {
			continue
		}
		if _, duplicate := c.index[p.ID]; duplicate {
			return c, "failed"
		}
		c.index[p.ID] = len(c.rows)
		c.rows = append(c.rows, r)
		fields = append(fields, p.ID, p.Key, p.Name)
		if r.info != nil {
			fields = append(fields, pcFileRevision(r.info))
		}
	}
	c.view = pcRef(fields...)
	return c, ""
}

func (r pmRow) label() string {
	if pmValidName(r.Name) {
		return r.Name
	}
	return "Profile-" + r.ID[:8]
}

func (r pmRow) size() int64 {
	if r.info == nil {
		return 0
	}
	return r.info.Size()
}

func (c pmCatalog) page(offset int) pmJSON {
	rows := make([]pmJSON, 0, pmPageSize)
	for _, r := range c.rows[offset:min(offset+pmPageSize, len(c.rows))] {
		rows = append(rows, pmJSON{"id": r.ID, "name": r.label(), "active": r.Key == c.active,
			"subscription": r.sub, "encrypted": false, "composite": false,
			"edited": false, "minutes": 0, "bytes": r.size()})
	}
	return pmJSON{"view": c.view, "total": len(c.rows), "idle": c.idle, "rows": rows}
}

func (c pmCatalog) resolve(q pmRequest) (pmRow, string) {
	var r pmRow
	if !c.idle && q.op != "profiles.add" && q.op != "profiles.list" {
		return r, "busy"
	}
	if q.view != "" && q.view != c.view {
		return r, "stale"
	}
	if q.offset != 0 && q.offset >= len(c.rows) {
		return r, "invalid"
	}
	if q.id == "" {
		return r, ""
	}
	i, ok := c.index[q.id]
	if !ok {
		return r, "stale"
	}
	r = c.rows[i]
	if (q.op == "profiles.write" || q.op == "profiles.delete" || q.op == "profiles.properties") &&
		strings.IndexFunc(filepath.Base(r.Path), func(ch rune) bool { return ch > 127 }) >= 0 {
		return r, "local"
	}
	switch q.op {
	case "profiles.read", "profiles.write":
		if r.size() < 1 || r.size() > pmEditorLimit || r.sub && q.op == "profiles.write" {
			return r, "local"
		}
	case "profiles.properties", "profiles.delete":
		// A selected file is referenced by kakushi.config.profile. Never
		// leave that reference dangling or unlink a subscription cache.
		if r.sub || r.Key == c.active {
			return r, "local"
		}
	case "profiles.update":
		if !r.sub {
			return r, "invalid"
		}
	}
	return r, ""
}

func (r pmRow) matches(info os.FileInfo) bool {
	return pmRegular(info) && r.info != nil && pcFileRevision(info) == pcFileRevision(r.info)
}

func (r pmRow) read(limit int) ([]byte, string) {
	if r.size() < 1 || r.size() > int64(limit) || !pmDirect(r.Path) {
		return nil, "local"
	}
	f, err := os.OpenFile(r.Path, os.O_RDONLY|syscall.O_NONBLOCK|syscall.O_NOFOLLOW, 0)
	if err != nil {
		return nil, "failed"
	}
	defer f.Close()
	if info, err := f.Stat(); err != nil || !r.matches(info) {
		return nil, "stale"
	}
	raw := make([]byte, r.size())
	if _, err := io.ReadFull(f, raw); err != nil {
		return nil, "failed"
	}
	if info, err := f.Stat(); err != nil || !r.matches(info) {
		return nil, "stale"
	}
	return raw, ""
}

// Only called immediately before mutations. The procd lock serializes file
// publication with local init actions. pcActivate takes that lock itself.
func (s pmStore) begin(ctx context.Context, op string) (func(), string) {
	if ctx.Err() != nil {
		return nil, "abort"
	}
	unlock := func() {}
	if s.commands != nil {
		if !s.commands.TryLock() {
			return nil, "busy"
		}
		unlock = s.commands.Unlock
	}
	if s.home != dataDir || op == "profiles.select" || op == "profiles.update" {
		return unlock, ""
	}
	lock, err := pcLock()
	if err != nil {
		unlock()
		return nil, "busy"
	}
	release := func() {
		lock.Close()
		unlock()
	}
	cfg, err := pcUCI(ctx, pcConfig{}, "", "")
	if err != nil || cfg.Pending {
		release()
		return nil, "busy"
	}
	return release, ""
}

func (s pmStore) profiles(ctx context.Context, conn net.Conn, q pmRequest) (pmJSON, []byte, string) {
	// Only immediate mutations acquire the command lease here. For uploads
	// the initial resolution is advisory; publish reacquires a fresh view.
	switch q.op {
	case "profiles.select", "profiles.update", "profiles.properties", "profiles.delete":
		release, code := s.begin(ctx, q.op)
		if code != "" {
			return nil, nil, code
		}
		defer release()
	}
	c, code := s.catalog(ctx)
	if code != "" {
		return nil, nil, code
	}
	r, code := c.resolve(q)
	if code != "" {
		return nil, nil, code
	}
	switch q.op {
	case "profiles.list":
		return c.page(q.offset), nil, ""
	case "profiles.read":
		b, code := r.read(pmEditorLimit)
		if code == "" && !pmEditorText(b) {
			code = "local"
		}
		return nil, b, code
	case "profiles.backup":
		b, code := c.backup(ctx, q.ids)
		return nil, b, code
	case "profiles.add", "profiles.write", "profiles.restore":
		if ctx.Err() != nil || !pmFrame(conn, pmJSON{"ready": true}) {
			return nil, nil, "abort"
		}
		b := make([]byte, q.size)
		if _, err := io.ReadFull(conn, b); err != nil || ctx.Err() != nil {
			return nil, nil, "failed"
		}
		uploads := []pmUpload{{name: q.name, raw: b}}
		if q.op == "profiles.restore" {
			uploads, code = pmRestore(b)
			if code != "" {
				return nil, nil, code
			}
		}
		code = s.publish(ctx, conn, q, r, uploads)
		if q.op == "profiles.restore" && code == "" {
			return pmJSON{"count": len(uploads)}, nil, ""
		}
		return nil, nil, code
	case "profiles.select":
		if ctx.Err() != nil {
			return nil, nil, "abort"
		}
		switch s.activate(ctx, r.Key) {
		case nil:
		case pcBusy:
			return nil, nil, "busy"
		case pcStale:
			return nil, nil, "stale"
		default:
			return nil, nil, "failed"
		}
	case "profiles.update":
		// The section is resolved above, from the local catalogue only.
		id := strings.TrimPrefix(r.Key, "subscription:")
		if ctx.Err() != nil || !pcSection.MatchString(id) || s.home != dataDir {
			return nil, nil, "local"
		}
		cfg, err := pcUCI(ctx, pcConfig{}, "", "")
		if err != nil || cfg.Pending {
			return nil, nil, "busy"
		}
		cmd := exec.CommandContext(ctx, "/etc/init.d/kakushi", "update_subscription", id)
		cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
		cmd.Cancel = func() error { return syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL) }
		if cmd.Run() != nil {
			return nil, nil, "failed"
		}
	case "profiles.properties", "profiles.delete":
		return nil, nil, s.changeFile(ctx, c, q, r)
	default:
		return nil, nil, "local"
	}
	return nil, nil, ""
}

func (s pmStore) changeFile(ctx context.Context, c pmCatalog, q pmRequest, r pmRow) string {
	dir, err := os.OpenRoot(s.home + "/profiles")
	if err != nil {
		return "failed"
	}
	defer dir.Close()
	old := filepath.Base(r.Path)
	if info, err := dir.Lstat(old); err != nil || !r.matches(info) || ctx.Err() != nil {
		return "stale"
	}
	if q.op == "profiles.delete" {
		if dir.Remove(old) != nil {
			return "failed"
		}
		return ""
	}
	next := pmFilename(q.name)
	if old == next {
		return ""
	}
	if "file:"+next == c.active || dir.Link(old, next) != nil {
		return "local"
	}
	if info, err := dir.Lstat(next); err != nil || !os.SameFile(info, r.info) ||
		ctx.Err() != nil || dir.Remove(old) != nil {
		dir.Remove(next)
		return "failed"
	}
	return ""
}
