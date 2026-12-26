package main

import (
	"context"
	"errors"
	"fmt"
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

// Model ip-full -N output and nftables-json in memory. Even failure paths use
// this runner; the tests require neither privileges nor network namespaces.
type fakeLAN struct {
	t                         *testing.T
	journal                   string
	rule, route, owner, batch string
	extraRules, extraRoutes   string
	fail, changed             string
	mutations                 []string
}

func newFakeLAN(t *testing.T) *fakeLAN {
	return &fakeLAN{t: t, journal: filepath.Join(t.TempDir(), "network.json")}
}

func (f *fakeLAN) controller() lanNetwork {
	return lanNetwork{journal: f.journal, run: f.run}
}

const (
	testLANRoute = "ip -4 route add local default dev lo table 17893 proto 242 scope host metric 17893"
	testLANRule  = "ip -4 rule add pref 109 fwmark 0x4b000000/0xff000000 iif br-lan lookup 17893 protocol 242"
	testLANBatch = "nft -f -"
	testLANDrop  = "nft delete table ip handle 47"
)

func (f *fakeLAN) run(stdin, command string, args ...string) (string, error) {
	f.t.Helper()
	cmd := command + " " + strings.Join(args, " ")
	if cmd == f.fail {
		f.fail = ""
		return "", errors.New("injected command failure")
	}
	switch cmd {
	case "ip link show dev br-lan", "ip link show dev eth0.1":
		return "UP", nil
	case "ip -4 -N -o rule show":
		return "0:\tfrom all lookup 255\n32766:\tfrom all lookup 254\n" + f.rule + "\n" + f.extraRules, nil
	case "ip -4 -N -o route show table all":
		return "default dev eth0 proto 3\n2 127.0.0.1 dev lo table 255 proto 2 scope 254\n" +
			f.route + "\n" + f.extraRoutes, nil
	case "nft -j -n list tables ip":
		table := `{"metainfo":{"version":"1.1.3"}}`
		if f.owner != "" {
			table += `,{"table":{"name":"kakushi","family":"ip","handle":47}}`
		}
		return `{"nftables":[` + table + `]}`, nil
	case "nft -j -n list table ip kakushi":
		if f.owner == "" {
			return "", errors.New("no such table")
		}
		table := fmt.Sprintf(`{"table":{"name":"kakushi","family":"ip","handle":47,"comment":%q}}`, f.owner)
		for i := 0; i < 2; i++ {
			table += fmt.Sprintf(`,{"chain":{"family":"ip","handle":%d,"comment":%q}}`, i+1, f.owner)
		}
		for i := 0; i < strings.Count(f.batch, "add rule "); i++ {
			table += fmt.Sprintf(`,{"rule":{"family":"ip","handle":%d,"comment":%q,"expr":%q}}`, i+3, f.owner, f.changed)
		}
		return `{"nftables":[` + table + `]}`, nil
	}
	f.mutations = append(f.mutations, cmd)
	switch cmd {
	case testLANRoute:
		f.route = "2 default dev lo table 17893 proto 242 scope 254 metric 17893"
	case strings.Replace(testLANRoute, " add ", " del ", 1):
		f.route = ""
	case testLANRule, strings.Replace(testLANRule, "br-lan", "eth0.1", 1):
		f.rule = "109:\tfrom all fwmark 0x4b000000/0xff000000 iif " + args[8] + " lookup 17893 proto 242"
	case strings.Replace(testLANRule, " add ", " del ", 1),
		strings.NewReplacer(" add ", " del ", "br-lan", "eth0.1").Replace(testLANRule):
		f.rule = ""
	case testLANBatch:
		if f.owner != "" || f.rule == "" || f.route == "" {
			f.t.Fatal("unsafe nft install")
		}
		_, tail, ok := strings.Cut(stdin, `create table ip kakushi { comment "`)
		if !ok {
			f.t.Fatal("missing exclusive table creation")
		}
		f.owner, _, _ = strings.Cut(tail, `"`)
		f.batch = stdin
	case testLANDrop:
		f.owner, f.batch, f.changed = "", "", ""
	default:
		f.t.Fatalf("unexpected command: %s", cmd)
	}
	return "", nil
}

func (f *fakeLAN) assertOff() {
	f.t.Helper()
	s, err := f.controller().load()
	if err != nil || s.Owner != "" || f.rule != "" || f.route != "" || f.owner != "" {
		f.t.Fatalf("cleanup incomplete: %+v, %v, %q, %q, %q", s, err, f.rule, f.route, f.owner)
	}
}

func TestLANLifecycle(t *testing.T) {
	f := newFakeLAN(t)
	f.extraRules = "1000: from all fwmark 0x100/0xff00 lookup 100\n"
	n := f.controller()
	if err := n.on("br-lan"); err != nil {
		t.Fatal(err)
	}
	if !n.active("br-lan") || n.active("eth0.1") {
		t.Fatal("interface mismatch")
	}
	if strings.Count(f.batch, `comment "`+f.owner+`"`) != 9 {
		t.Fatal("missing nft object ownership comments")
	}
	for _, fragment := range []string{
		`iifname "br-lan" jump intercept`, "hook prerouting priority -149", "ct direction reply return",
		"fib daddr type { local, broadcast, multicast } return",
		"10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12",
		"192.168.0.0/16", "198.18.0.0/15", "224.0.0.0/4", "240.0.0.0/4",
		"meta l4proto tcp tproxy to :27893", "meta l4proto udp tproxy to :27893",
		"meta mark & 0xff000000 == 0", "meta mark set meta mark | 0x4b000000",
	} {
		if !strings.Contains(f.batch, fragment) {
			t.Errorf("missing %q", fragment)
		}
	}
	for _, fragment := range []string{"flush", "delete", "fw4", "hook output", "ip6"} {
		if strings.Contains(f.batch, fragment) {
			t.Errorf("unexpected %q", fragment)
		}
	}
	if err := f.controller().on("br-lan"); err != nil {
		t.Fatal(err)
	}
	if err := f.controller().off(); err != nil {
		t.Fatal(err)
	}
	if err := n.off(); err != nil {
		t.Fatal(err)
	}
	f.assertOff()
	want := []string{testLANRoute, testLANRule, testLANBatch, testLANDrop,
		strings.Replace(testLANRule, " add ", " del ", 1), strings.Replace(testLANRoute, " add ", " del ", 1)}
	if !slices.Equal(f.mutations, want) {
		t.Fatalf("unexpected changes: %v", f.mutations)
	}
}

func TestLANRejectsConflicts(t *testing.T) {
	for name, setup := range map[string]func(*fakeLAN){
		"unowned table": func(f *fakeLAN) { f.owner = "kakushi-other" },
		"priority":      func(f *fakeLAN) { f.extraRules = "109: from all lookup 4" },
		"lookup":        func(f *fakeLAN) { f.extraRules = "50: from all lookup 17893" },
		"mask":          func(f *fakeLAN) { f.extraRules = "50: from all fwmark 0x40000000/0xf0000000 lookup 5" },
		"exact mark":    func(f *fakeLAN) { f.extraRules = "50: from all fwmark 0x4b000042 lookup 5" },
		"inverse mark":  func(f *fakeLAN) { f.extraRules = "50: not from all fwmark 0/0xff000000 lookup 5" },
		"route":         func(f *fakeLAN) { f.extraRoutes = "default dev wg0 table 17893" },
		"identical":     func(f *fakeLAN) { f.route = "2 default dev lo table 17893 proto 242 scope 254 metric 17893" },
		"query failed":  func(f *fakeLAN) { f.fail = "ip -4 -N -o rule show" },
	} {
		t.Run(name, func(t *testing.T) {
			f := newFakeLAN(t)
			setup(f)
			n := f.controller()
			if n.on("br-lan") == nil || n.active("br-lan") || n.off() != nil || len(f.mutations) != 0 {
				t.Fatalf("unsafe conflict handling: %v", f.mutations)
			}
		})
	}
	f := newFakeLAN(t)
	for _, dev := range []string{"", "lo", "br-*", "-x", "br lan", "br\nlan", `br";`, "abcdefghijklmnop"} {
		if f.controller().on(dev) == nil {
			t.Fatalf("accepted invalid interface %q", dev)
		}
	}
}

func TestLANRollback(t *testing.T) {
	for _, fail := range []string{testLANRoute, testLANRule, testLANBatch, "nft -j -n list table ip kakushi"} {
		t.Run(fail, func(t *testing.T) {
			f := newFakeLAN(t)
			f.fail = fail
			if f.controller().on("br-lan") == nil {
				t.Fatal("expected install failure")
			}
			f.assertOff()
		})
	}
}

func TestLANAddRace(t *testing.T) {
	for _, action := range []string{testLANRoute, testLANRule, testLANBatch} {
		t.Run(action, func(t *testing.T) {
			f := newFakeLAN(t)
			n := f.controller()
			n.run = func(stdin, command string, args ...string) (string, error) {
				if command+" "+strings.Join(args, " ") == action {
					// Another process won the race with identical selectors.
					switch action {
					case testLANRoute:
						f.route = "2 default dev lo table 17893 proto 242 scope 254 metric 17893"
					case testLANRule:
						f.rule = "109: from all fwmark 0x4b000000/0xff000000 iif br-lan lookup 17893 proto 242"
					case testLANBatch:
						f.owner = "other"
					}
					return "", errors.New("file exists")
				}
				return f.run(stdin, command, args...)
			}
			if n.on("br-lan") == nil || n.off() != nil {
				t.Fatal("expected a cleanly rolled back collision")
			}
			if (f.route != "") != (action == testLANRoute) ||
				(f.rule != "") != (action == testLANRule) || (f.owner != "") != (action == testLANBatch) {
				t.Fatalf("incorrect rollback: %v", f.mutations)
			}
		})
	}
}

func TestLANLostAcknowledgement(t *testing.T) {
	f := newFakeLAN(t)
	n := f.controller()
	n.run = func(stdin, command string, args ...string) (string, error) {
		out, err := f.run(stdin, command, args...)
		if command+" "+strings.Join(args, " ") == testLANBatch {
			return "", context.DeadlineExceeded
		}
		return out, err
	}
	if !errors.Is(n.on("br-lan"), context.DeadlineExceeded) {
		t.Fatal("expected lost acknowledgement")
	}
	f.assertOff()
}

func TestLANRepair(t *testing.T) {
	for name, lose := range map[string]func(*fakeLAN){
		"rule":     func(f *fakeLAN) { f.rule = "" },
		"route":    func(f *fakeLAN) { f.route = "" },
		"table":    func(f *fakeLAN) { f.owner, f.batch = "", "" },
		"nft rule": func(f *fakeLAN) { f.batch = strings.Replace(f.batch, "add rule ", "", 1) },
		"modified": func(f *fakeLAN) { f.changed = "unexpected" },
		"detached": func(f *fakeLAN) { f.rule = strings.Replace(f.rule, " lookup ", " [detached] lookup ", 1) },
	} {
		t.Run(name, func(t *testing.T) {
			f := newFakeLAN(t)
			n := f.controller()
			if err := n.on("br-lan"); err != nil {
				t.Fatal(err)
			}
			lose(f)
			if n.active("br-lan") {
				t.Fatal("lost object reported active")
			}
			if err := f.controller().on("eth0.1"); err != nil || !n.active("eth0.1") {
				t.Fatalf("repair failed: %v", err)
			}
		})
	}
}

func TestLANInterruptedInstallAndStop(t *testing.T) {
	f := newFakeLAN(t)
	n := f.controller()
	if err := n.on("br-lan"); err != nil {
		t.Fatal(err)
	}
	// Crash after the nft commit but before the final journal rename.
	if err := n.save(lanState{Device: "br-lan", Owner: f.owner, Step: lanNFTStep}); err != nil {
		t.Fatal(err)
	}
	if f.controller().active("br-lan") {
		t.Fatal("unverified installation reported active")
	}
	f.fail = testLANDrop
	if f.controller().off() == nil || f.rule != "" || f.route != "" {
		t.Fatal("partial cleanup did not report failure or left policy routing")
	}
	if err := f.controller().off(); err != nil {
		t.Fatal(err)
	}
	f.assertOff()
}

func TestLANForeignReplacement(t *testing.T) {
	f := newFakeLAN(t)
	n := f.controller()
	if err := n.on("br-lan"); err != nil {
		t.Fatal(err)
	}
	f.owner = "other"
	f.rule = strings.Replace(f.rule, "proto 242", "proto 99", 1)
	f.route = strings.Replace(f.route, "metric 17893", "metric 1", 1)
	if n.active("br-lan") || n.off() == nil || len(f.mutations) != 3 {
		t.Fatalf("foreign replacement touched: %v", f.mutations)
	}
}

func TestLANPartialCleanupDoesNotReclaimPolicy(t *testing.T) {
	f := newFakeLAN(t)
	n := f.controller()
	if err := n.on("br-lan"); err != nil {
		t.Fatal(err)
	}
	rule, route := f.rule, f.route
	f.fail = testLANDrop
	if n.off() == nil || f.rule != "" || f.route != "" {
		t.Fatal("expected only nft cleanup to fail")
	}
	// A new owner has taken the freed slots before the next procd start.
	f.rule, f.route = rule, route
	if n.active("br-lan") || f.controller().off() != nil || f.rule != rule || f.route != route {
		t.Fatal("retry claimed an already released policy")
	}
}

func TestLANForeignObjectDuringCleanup(t *testing.T) {
	for _, obj := range []string{
		`{"rule":{"family":"ip","handle":11}}`,
		`{"chain":{"family":"ip","name":"other","handle":12}}`,
		`{"set":{"family":"ip","name":"other","handle":13}}`,
	} {
		f := newFakeLAN(t)
		n := f.controller()
		if err := n.on("br-lan"); err != nil {
			t.Fatal(err)
		}
		n.run = func(stdin, command string, args ...string) (string, error) {
			out, err := f.run(stdin, command, args...)
			if command+" "+strings.Join(args, " ") == "nft -j -n list table ip kakushi" {
				out = strings.TrimSuffix(out, "]}") + "," + obj + "]}"
			}
			return out, err
		}
		if n.active("br-lan") || n.off() == nil || f.owner == "" || f.rule != "" || f.route != "" {
			t.Fatalf("unsafe cleanup with %s", obj)
		}
		if err := f.controller().off(); err != nil {
			t.Fatal(err)
		}
		f.assertOff()
	}
}
