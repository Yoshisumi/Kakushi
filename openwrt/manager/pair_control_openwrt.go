// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"syscall"
	"time"
	"unicode"
	"unicode/utf8"
)

type pcProfile struct {
	ID, Name, Key, Path string
}

type pcConfig struct {
	Profile, Enabled string
	Subscriptions    []string
	Pending          bool
	revision         string
}

// Use a private cursor, with one in-memory change and no intermediate
// `uci set` delta. Never commit another client's outstanding changes or
// send subscription URLs, headers or the rest of the UCI package to Go.
const pcUCIScript = `
import { cursor } from 'uci';
import { stdin } from 'fs';
const c = cursor(), p = 'kakushi', s = 'config';
if (!c.load(p) || c.get(p, s) != 'config') exit(1);
const changes = c.changes(p);
if (changes == null) exit(1);
const pending = !!length(changes[p] ?? []);
const q = json(stdin.read('all'));
const profile = c.get(p, s, 'profile') ?? '';
const enabled = c.get(p, s, 'enabled') ?? '0';
if (q.field !== '') {
	if (pending || profile !== q.profile || enabled !== q.enabled) exit(2);
	if (q.field == 'profile') {
		if (q.value == '') {
			if (profile != '' && !c.delete(p, s, 'profile')) exit(1);
		} else if (!c.set(p, s, 'profile', q.value)) exit(1);
	} else if (q.field == 'enabled' && (q.value === '0' || q.value === '1')) {
		if (!c.set(p, s, 'enabled', q.value)) exit(1);
	} else exit(1);
	if (!c.commit(p) || !c.load(p)) exit(1);
}
const subscriptions = [];
c.foreach(p, 'subscription', function(section) { push(subscriptions, section['.name']); });
print(sprintf('%J', { profile: c.get(p, s, 'profile') ?? '', enabled: c.get(p, s, 'enabled') ?? '0',
                      pending: pending, subscriptions: subscriptions }));
`

func pcUCI(ctx context.Context, before pcConfig, field, value string) (pcConfig, error) {
	var cfg pcConfig
	ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	rev := pcRevision("/etc/config/kakushi")
	if rev == "" || field != "" && before.revision != rev {
		return cfg, pcStale
	}
	payload, err := json.Marshal(map[string]string{
		"field": field, "value": value, "profile": before.Profile, "enabled": before.Enabled,
	})
	if err != nil {
		return cfg, pcFailed
	}
	cmd := exec.CommandContext(ctx, "/usr/bin/ucode", "-e", pcUCIScript)
	cmd.Stdin = bytes.NewReader(payload)
	out, err := cmd.StdoutPipe()
	if err != nil || cmd.Start() != nil {
		return cfg, pcFailed
	}
	const limit = 1 << 20
	raw, readErr := io.ReadAll(io.LimitReader(out, limit+1))
	out.Close()
	err = cmd.Wait()
	if ctx.Err() != nil {
		return cfg, ctx.Err()
	}
	if cmd.ProcessState.ExitCode() == 2 {
		return cfg, pcStale
	}
	if err != nil || readErr != nil || len(raw) > limit || !utf8.Valid(raw) || json.Unmarshal(raw, &cfg) != nil ||
		cfg.Subscriptions == nil || cfg.Enabled != "0" && cfg.Enabled != "1" {
		return cfg, pcFailed
	}
	cfg.revision = pcRevision("/etc/config/kakushi")
	if cfg.revision == "" || field == "" && cfg.revision != rev ||
		field == "profile" && cfg.Profile != value || field == "enabled" && cfg.Enabled != value {
		return cfg, pcStale
	}
	return cfg, nil
}

func pcFileRevision(info os.FileInfo) string {
	st := info.Sys().(*syscall.Stat_t)
	return fmt.Sprintf("%d:%d:%d:%d:%d:%d", st.Dev, st.Ino, st.Size, st.Ctim.Sec, st.Ctim.Nsec, info.ModTime().UnixNano())
}

func pcRevision(path string) string {
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() {
		return ""
	}
	return pcFileRevision(info)
}

var pcSection = regexp.MustCompile(`^[A-Za-z0-9_]{1,250}$`)

func pcFileName(name string) bool {
	ext := strings.ToLower(filepath.Ext(name))
	return (ext == ".yaml" || ext == ".yml") && !strings.HasPrefix(name, ".") &&
		!strings.ContainsAny(name, "/:\\") && strings.IndexFunc(name, unicode.IsControl) < 0 && utf8.ValidString(name)
}

func pcProfileID(key, path, configRevision string) string {
	info, err := os.Lstat(path)
	sub := strings.HasPrefix(key, "subscription:")
	rev := ""
	switch {
	case err == nil && info.Mode().IsRegular() && info.Sys().(*syscall.Stat_t).Nlink == 1:
		if !sub && (info.Size() == 0 || info.Size() > fullLimit) {
			return ""
		}
		rev = pcFileRevision(info)
	case sub && errors.Is(err, os.ErrNotExist):
		// render_profile can fetch a subscription on first start.
	default:
		return ""
	}
	if sub {
		rev = pcRef(configRevision, rev)
	}
	return pcRef("profile", key, rev)
}

func pcCatalog(ctx context.Context, home string, cfg pcConfig) ([]pcProfile, error) {
	dir := filepath.Join(home, "profiles")
	cache := filepath.Join(home, "subscriptions")
	for _, path := range []string{home, dir, cache} {
		info, err := os.Lstat(path)
		if !errors.Is(err, os.ErrNotExist) && (err != nil || !info.IsDir()) {
			return nil, pcFailed
		}
	}
	files, err := os.ReadDir(dir)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return nil, pcFailed
	}
	var rows []pcProfile
	add := func(name, key, path string) {
		if id := pcProfileID(key, path, cfg.revision); id != "" {
			rows = append(rows, pcProfile{id, name, key, path})
		}
	}
	for _, f := range files {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		if pcFileName(f.Name()) {
			add(pmDisplayName(f.Name()), "file:"+f.Name(), filepath.Join(dir, f.Name()))
		}
	}
	for _, id := range cfg.Subscriptions {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		if pcSection.MatchString(id) {
			add(id, "subscription:"+id, filepath.Join(cache, id+".yaml"))
		}
	}
	return rows, nil
}

func pcProfiles(ctx context.Context) (rows []pcProfile, active string, err error) {
	cfg, err := pcUCI(ctx, pcConfig{}, "", "")
	if err != nil {
		return nil, "", err
	}
	rows, err = pcCatalog(ctx, dataDir, cfg)
	return rows, cfg.Profile, err
}

// Take the same lock as LuCI's init actions, without queuing a stale tap.
func pcLock() (*os.File, error) {
	f, err := os.OpenFile("/var/lock/procd_kakushi.lock", os.O_CREATE|os.O_WRONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0600)
	if err != nil {
		return nil, pcFailed
	}
	if err := syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		f.Close()
		if errors.Is(err, syscall.EWOULDBLOCK) {
			return nil, pcBusy
		}
		return nil, pcFailed
	}
	return f, nil
}

type pcRuntime struct {
	pid                                            int
	pidFile, started, paused, runningConfig, mixin string
}

func pcCurrent() pcRuntime {
	return pcRuntime{
		pid: controllerPID(), pidFile: pcRevision(runDir + "/kakushi.pid"),
		started: pcRevision(runDir + "/started.flag"), paused: pcRevision(runDir + "/paused"),
		runningConfig: pcRevision(fullConfig), mixin: pcRevision(dataDir + "/mixin.yaml"),
	}
}

func pcSnapshot(ctx context.Context) (pcState, error) {
	s := pcState{runtime: pcCurrent(), phase: "idle"}
	var err error
	s.config, err = pcUCI(ctx, pcConfig{}, "", "")
	if err != nil {
		return s, err
	}
	s.rows, err = pcCatalog(ctx, dataDir, s.config)
	if err != nil {
		return s, err
	}
	for _, p := range s.rows {
		if p.Key == s.config.Profile {
			s.active = p
			break
		}
	}
	r := s.runtime
	switch {
	case r.started != "" && ownsController(r.pid):
		s.phase = "running"
	case r.started != "":
		s.phase = "starting"
	case r.pid != 0:
		s.phase = "stopping"
	}
	if r != pcCurrent() || s.config.revision != pcRevision("/etc/config/kakushi") {
		return s, pcStale
	}
	return s, nil
}

func pcChoose(ctx context.Context, s pcState, chosen pcProfile) error {
	if s.config.Pending || s.phase != "idle" {
		return pcBusy
	}
	if chosen.Key == s.config.Profile {
		return nil
	}
	if s.runtime != pcCurrent() || chosen.Key != "" && chosen.ID != pcProfileID(chosen.Key, chosen.Path, s.config.revision) {
		return pcStale
	}
	_, err := pcUCI(ctx, s.config, "profile", chosen.Key)
	return err
}

func pcActivate(ctx context.Context, key string) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	lock, err := pcLock()
	if err != nil {
		return err
	}
	defer lock.Close()
	s, err := pcSnapshot(ctx)
	if err != nil {
		return err
	}
	if key == "" {
		return pcChoose(ctx, s, pcProfile{})
	}
	for _, p := range s.rows {
		if p.Key == key {
			return pcChoose(ctx, s, p)
		}
	}
	return pcStale
}

func pcInit(ctx context.Context, lock *os.File, s pcState, op string) error {
	cfg := s.config
	if pcCurrent() != s.runtime || cfg.revision != pcRevision("/etc/config/kakushi") || ctx.Err() != nil {
		return pcStale
	}
	var action string
	switch op {
	case "start":
		if s.active.ID == "" || s.active.ID != pcProfileID(s.active.Key, s.active.Path, cfg.revision) {
			return pcStale
		}
		action = "start"
	case "stop":
		action = "stop"
	case "resume":
		action = "resume"
	default:
		return pcFailed
	}
	if action != "resume" {
		want := "0"
		if action == "start" {
			want = "1"
		}
		if cfg.Enabled != want {
			var err error
			cfg, err = pcUCI(ctx, cfg, "enabled", want)
			if err != nil {
				return err
			}
		}
	}
	// Both supported procd versions use fd 1000. Hand off our open file
	// description to avoid unlocking between the view check and rc.common.
	// Only the three literals above can reach argv; the script is constant.
	run, cancel := context.WithTimeout(ctx, 7*time.Second)
	defer cancel()
	cmd := exec.CommandContext(run, "/bin/sh", "-c", `exec 1000>&3 3>&-; exec /etc/init.d/kakushi "$1"`, "kakushi", action)
	cmd.ExtraFiles = []*os.File{lock}
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.Cancel = func() error { return syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL) }
	err := cmd.Run()
	after := pcCurrent()
	switch action {
	case "start":
		if after.started == "" {
			// rc.common can return zero even after render_profile failed.
			if s.config.Enabled == "0" && ctx.Err() == nil {
				current, e := pcUCI(ctx, pcConfig{}, "", "")
				if e == nil && current.Profile == cfg.Profile && current.Enabled == "1" && !current.Pending {
					_, _ = pcUCI(ctx, current, "enabled", "0")
				}
			}
			err = pcFailed
		}
	case "stop":
		if after.started != "" || after.pid != 0 || pcRevision(runDir+"/hijacked.flag") != "" {
			err = pcFailed
		}
	case "resume":
		if after.paused != "" || after.pid != s.runtime.pid || after.pidFile != s.runtime.pidFile || !ownsController(after.pid) {
			return pcStale
		}
	}
	if run.Err() != nil {
		return run.Err()
	}
	return err
}
