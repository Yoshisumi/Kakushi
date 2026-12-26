package main

import (
	"context"
	"crypto/sha256"
	"errors"
)

// The supervisor holds jobs for this transition. Leave the panel, capture
// rules and manual pause marker untouched while the same child applies a PUT.
func (m *manager) reload() error {
	e := m.engine
	if !e.alive() || e.secret == "" {
		return errors.New("内核尚未运行")
	}
	raw, err := readConversionSource(profilePath, profileLimit)
	if err != nil {
		return errors.New("请先导入配置")
	}
	if err := validate(m.ctx, raw, e.secret); err != nil {
		return err
	}
	next, err := renderProfile(raw, e.secret)
	if err != nil {
		return err
	}
	const startup = runDir + "/runtime.yaml"
	old, err := readConversionSource(startup, renderLimit)
	if err != nil || sha256.Sum256(old) != e.runtimeHash {
		return errors.New("原运行配置已变化，请重新启动")
	}
	if err := seedDatabases(dataDir, runDir+"/core"); err != nil {
		return err
	}
	active := m.snapshot().Active
	ready := func() bool {
		return e.ready() && e.ip == lanIPv4(e.device) && (!active || networkActive(e.device))
	}
	ctx, cancel := context.WithCancel(m.ctx)
	defer cancel()
	go func() {
		select {
		case <-e.done:
			cancel()
		case <-ctx.Done():
		}
	}()
	call := localController(ctx, e.cmd.Process.Pid, e.secret)
	err = exchangeProfile(runDir+"/core/config.yaml", old, next, call, ready, func() error {
		return atomicWrite(startup, next)
	})
	if err == nil {
		e.runtimeHash = sha256.Sum256(next)
		m.probeFailures = 0
		return nil
	}
	if !e.alive() || e.ip != lanIPv4(e.device) {
		return errors.Join(err, m.stop())
	}
	if active && (errors.Is(err, errRollback) || !ready()) {
		return errors.Join(err, m.pause(false))
	}
	return err
}
