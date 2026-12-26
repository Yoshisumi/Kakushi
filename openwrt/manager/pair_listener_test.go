package main

import (
	"context"
	"encoding/json"
	"net"
	"net/netip"
	"os"
	"sync"
	"syscall"
	"testing"
	"time"
)

// Exercise the real accept loop without requiring a LAN interface or port.
type pairTestListener struct {
	net.Listener
	once   sync.Once
	closed chan struct{}
}

func (l *pairTestListener) Accept() (net.Conn, error) {
	<-l.closed
	return nil, net.ErrClosed
}

func (l *pairTestListener) Close() error {
	l.once.Do(func() { close(l.closed) })
	return nil
}

func pairListenerHost(t *testing.T, dir, runtime string) *pairHost {
	t.Helper()
	h, err := newPairHost(dir)
	if err != nil || h.restoreListener(runtime) != nil {
		t.Fatal("pair host setup")
	}
	h.listenTCP = func(_, _ string) (net.Listener, error) {
		return &pairTestListener{closed: make(chan struct{})}, nil
	}
	t.Cleanup(func() {
		h.mu.Lock()
		h.unbind()
		h.mu.Unlock()
		h.workers.Wait()
	})
	return h
}

func TestPairListenerRecovery(t *testing.T) {
	h := pairListenerHost(t, t.TempDir(), t.TempDir()+"/enabled")
	lan := netip.MustParsePrefix("192.168.1.1/24")
	next := netip.MustParsePrefix("192.168.5.1/24")
	peer := pairPeer{ID: "in:" + randomKey(), Name: "Phone"}
	h.mu.Lock()
	defer h.mu.Unlock()
	if !h.change(peer.ID, &peer) || h.listen(lan, 42571, "", false) != "" {
		t.Fatal("enable")
	}
	first := h.bind
	h.expire(time.Now().Add(30 * 24 * time.Hour))
	h.reconcile(lan)
	if h.bind != first || !h.enabled {
		t.Fatal("idle listener was replaced")
	}
	if h.listen(lan, 42571, "", true) != "" {
		t.Fatal("invite")
	}
	p := h.claim(peer, h.offer.code, h.offer.nonce, time.Now())
	h.reconcile(netip.Prefix{})
	if !h.enabled || h.bind != nil || first.ctx.Err() == nil || h.offer != nil || p == nil || len(p.decision) != 1 || <-p.decision {
		t.Fatal("LAN loss must cancel the old session and pending approval only")
	}
	for _, addr := range []string{"0.0.0.0/0", "127.0.0.1/8", "192.0.2.1/24", "10.0.0.1/32", "fd00::1/64"} {
		h.reconcile(netip.MustParsePrefix(addr))
		if h.bind != nil {
			t.Fatal("rebound outside the selected private IPv4 LAN")
		}
	}
	if h.listen(next, 42571, "tcp://example.org:42571", true) != "busy" ||
		h.listen(next, 42572, "", false) != "busy" {
		t.Fatal("changed exposure while waiting")
	}
	open := h.listenTCP
	h.listenTCP = func(proto, addr string) (net.Listener, error) {
		if proto != "tcp4" || addr != "192.168.5.1:42571" {
			t.Fatal("wrong listener address")
		}
		return nil, syscall.EADDRINUSE
	}
	h.reconcile(next)
	if !h.enabled || h.bind != nil {
		t.Fatal("busy port cleared enablement")
	}
	h.listenTCP = open
	h.reconcile(next)
	if h.bind == nil || h.bind.network != next || h.offer != nil || h.bind.public != "" {
		t.Fatal("listener did not recover")
	}
	old := h.bind
	if h.listen(next, 42571, "", true) != "" {
		t.Fatal("invite after recovery")
	}
	h.expire(h.offer.expires)
	if !h.enabled || h.bind != old || h.offer != nil {
		t.Fatal("expiring an invitation interrupted paired devices")
	}
	h.committing = &pairAttempt{peer: peer}
	h.reconcile(lan)
	if h.bind == nil || h.bind.network != lan || old.ctx.Err() != context.Canceled || h.committing != nil {
		t.Fatal("address change did not replace the binding")
	}
}

func TestPairAcceptFailureAndDisable(t *testing.T) {
	dir, runtime := t.TempDir(), t.TempDir()+"/enabled"
	h := pairListenerHost(t, dir, runtime)
	lan := netip.MustParsePrefix("10.0.0.1/24")
	peer := pairPeer{ID: "in:" + randomKey(), Name: "Phone"}
	const public = "https://example.org/pair"
	if !h.change(peer.ID, &peer) || h.listen(lan, 42570, public, false) != "" {
		t.Fatal("enable")
	}
	b := h.bind
	b.Close()
	h.workers.Wait()
	if !h.enabled || h.bind != nil || b.ctx.Err() == nil {
		t.Fatal("accept failure disabled control")
	}
	h.reconcile(lan)
	if h.bind == nil || h.bind.public != public {
		t.Fatal("accept loop did not restart with the same endpoint")
	}
	h.mu.Lock()
	h.reconcile(netip.Prefix{})
	h.mu.Unlock()
	h.workers.Wait()
	if h.rpc(pairQuery{"disable", "{}"})["ok"] != true {
		t.Fatal("disable while offline")
	}
	h.reconcile(lan)
	if h.enabled || h.bind != nil || pairListenerHost(t, dir, runtime).enabled {
		t.Fatal("manual disable was undone")
	}
}

func TestPairListenerRespawnAndRevocation(t *testing.T) {
	dir, runtime := t.TempDir(), t.TempDir()+"/enabled"
	lan := netip.MustParsePrefix("10.0.0.1/24")
	peer := pairPeer{ID: "in:" + randomKey(), Name: "Phone"}
	h := pairListenerHost(t, dir, runtime)
	if !h.change(peer.ID, &peer) || h.listen(lan, 42570, "", true) != "" {
		t.Fatal("invite")
	}
	h.mu.Lock()
	h.expire(h.offer.expires)
	h.mu.Unlock()
	h.workers.Wait()
	h.reconcile(lan)
	if h.bind != nil || h.enabled || h.offer != nil || pairListenerHost(t, dir, runtime).enabled {
		t.Fatal("a temporary invitation or saved peer enabled control")
	}
	if h.listen(lan, 42570, "", false) != "" || h.listen(lan, 42570, "", true) != "" {
		t.Fatal("enable and invite")
	}
	h.mu.Lock()
	h.unbind()
	h.mu.Unlock()
	h.workers.Wait()
	if pairListenerHost(t, dir, t.TempDir()+"/enabled").enabled {
		t.Fatal("recovered across reboot")
	}
	stamp, err := os.ReadFile(runtime)
	other := t.TempDir() + "/enabled"
	if err != nil || os.WriteFile(other, stamp, 0600) != nil {
		t.Fatal("runtime marker setup")
	}
	otherDir := t.TempDir()
	foreign := pairListenerHost(t, otherDir, t.TempDir()+"/enabled")
	if !foreign.change(peer.ID, &peer) || pairListenerHost(t, otherDir, other).enabled {
		t.Fatal("recovered with another identity")
	}
	r := pairListenerHost(t, dir, runtime)
	r.reconcile(lan)
	if !r.enabled || r.bind == nil || r.offer != nil || r.committing != nil {
		t.Fatal("respawn did not recover only the explicit grant")
	}
	r.mu.Lock()
	r.reconcile(netip.Prefix{})
	r.mu.Unlock()
	r.workers.Wait()
	data, _ := json.Marshal(pairArgs{ID: peer.ID})
	if r.rpc(pairQuery{"remove", string(data)})["ok"] != true {
		t.Fatal("remove")
	}
	r.reconcile(lan)
	if r.enabled || r.bind != nil || pairListenerHost(t, dir, runtime).enabled {
		t.Fatal("last revocation was undone")
	}
}
