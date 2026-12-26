package main

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"syscall"
	"time"
)

// The caller serializes all three operations. Only this runtime journal survives
// a procd respawn; a reboot drops it together with the kernel objects.
type lanNetwork struct {
	journal string
	run     func(stdin, command string, args ...string) (string, error)
}

var lan = lanNetwork{filepath.Join(runDir, "network.json"), runNetworkCommand}

func networkOn(device string) error    { return lan.on(device) }
func networkOff() error                { return lan.off() }
func networkActive(device string) bool { return lan.active(device) }

func runNetworkCommand(stdin, command string, args ...string) (string, error) {
	// OpenWrt alternatives may still point /sbin/ip at BusyBox, which lacks
	// the numeric dumps and protocol selectors used for exact cleanup.
	if command == "ip" {
		const full = "/usr/libexec/ip-full"
		if _, err := os.Stat(full); err == nil {
			command = full
		} else if !errors.Is(err, os.ErrNotExist) {
			return "", err
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, command, args...)
	// Don't let an orphaned writer race the next procd instance's cleanup.
	cmd.SysProcAttr = &syscall.SysProcAttr{Pdeathsig: syscall.SIGKILL}
	cmd.Stdin = strings.NewReader(stdin)
	out, err := cmd.Output()
	if ctx.Err() != nil {
		err = ctx.Err()
	}
	if err != nil {
		// Never include command output (possibly other firewall rules) in logs.
		return "", fmt.Errorf("%s %s: %w", command, strings.Join(args, " "), err)
	}
	return string(out), nil
}

const (
	lanTable = "17893"
	lanPref  = "109"
	lanProto = "242"
	lanMark  = "0x4b000000"
	lanMask  = "0xff000000"
	lanNFT   = "kakushi"

	lanRouteStep = 1
	lanRuleStep  = 2
	lanNFTStep   = 3
)

var lanName = regexp.MustCompile(`^[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,14}$`)

type lanState struct {
	Device  string
	Owner   string
	Step    int    // last attempted operation, including a potentially lost ACK
	Digest  string // empty until the entire installation has been verified
	Cleared int    // completed removals; never claim those slots again on retry
}

func (n lanNetwork) load() (lanState, error) {
	var s lanState
	data, err := os.ReadFile(n.journal)
	if errors.Is(err, os.ErrNotExist) {
		return s, nil
	}
	if err != nil {
		return s, err
	}
	if json.Unmarshal(data, &s) != nil || s.Step < 0 || s.Step > lanNFTStep || s.Cleared & ^0b111 != 0 ||
		!lanName.MatchString(s.Device) || s.Device == "lo" ||
		!strings.HasPrefix(s.Owner, "kakushi-") || len(s.Owner) <= len("kakushi-") {
		return lanState{}, errors.New("invalid Kakushi network journal")
	}
	return s, nil
}

func (n lanNetwork) save(s lanState) error {
	data, err := json.Marshal(s)
	if err != nil {
		return err
	}
	tmp := n.journal + ".new"
	if err := os.WriteFile(tmp, data, 0600); err != nil {
		return err
	}
	return os.Rename(tmp, n.journal)
}

// Use a positive interface match so even losing the jump cannot widen capture.
// Mark only after a successful transparent socket lookup; leave other bits intact.
func (s lanState) script() string {
	return fmt.Sprintf(`create table ip %[1]s { comment "%[2]s"; }
add chain ip %[1]s intercept { comment "%[2]s"; }
add chain ip %[1]s ingress_lan { type filter hook prerouting priority -149; policy accept; comment "%[2]s"; }
add rule ip %[1]s ingress_lan iifname "%[3]s" jump intercept comment "%[2]s"
add rule ip %[1]s intercept ct direction reply return comment "%[2]s"
add rule ip %[1]s intercept fib daddr type { local, broadcast, multicast } return comment "%[2]s"
add rule ip %[1]s intercept ip daddr { 0.0.0.0/8, 10.0.0.0/8, 100.64.0.0/10, 127.0.0.0/8, 169.254.0.0/16, 172.16.0.0/12, 192.0.0.0/24, 192.0.2.0/24, 192.31.196.0/24, 192.52.193.0/24, 192.88.99.0/24, 192.168.0.0/16, 192.175.48.0/24, 198.18.0.0/15, 198.51.100.0/24, 203.0.113.0/24, 224.0.0.0/4, 240.0.0.0/4 } return comment "%[2]s"
add rule ip %[1]s intercept meta mark & %[4]s == 0 meta l4proto tcp tproxy to :%[6]d meta mark set meta mark | %[5]s accept comment "%[2]s"
add rule ip %[1]s intercept meta mark & %[4]s == 0 meta l4proto udp tproxy to :%[6]d meta mark set meta mark | %[5]s accept comment "%[2]s"
`, lanNFT, s.Owner, s.Device, lanMask, lanMark, tproxyPort)
}

// A failed single-table lookup does not distinguish absence from a failed
// dump. Use the table list only for presence, never to authorize deletion.
func (n lanNetwork) tablePresent() (bool, error) {
	out, err := n.run("", "nft", "-j", "-n", "list", "tables", "ip")
	if err != nil {
		return false, err
	}
	var dump struct {
		Nftables []struct {
			Table struct{ Name, Family string }
		}
	}
	if json.Unmarshal([]byte(out), &dump) != nil || dump.Nftables == nil {
		return false, errors.New("invalid nftables JSON")
	}
	for _, item := range dump.Nftables {
		if item.Table.Family == "ip" && item.Table.Name == lanNFT {
			return true, nil
		}
	}
	return false, nil
}

// fw4 depends on nftables-json. Even during interrupted installation, require
// our tag on every remaining object before deleting the table by kernel handle.
func (n lanNetwork) nft(s lanState, verify bool) (uint64, string, error) {
	out, err := n.run("", "nft", "-j", "-n", "list", "table", "ip", lanNFT)
	if err != nil {
		return 0, "", err
	}
	var dump struct {
		Nftables []map[string]struct {
			Name, Family, Comment string
			Handle                uint64
		}
	}
	if json.Unmarshal([]byte(out), &dump) != nil || dump.Nftables == nil {
		return 0, "", errors.New("invalid nftables JSON")
	}
	var handle uint64
	chains, rules := 0, 0
	conflict := errors.New("nft table ip kakushi ownership conflict")
	for _, item := range dump.Nftables {
		for kind, obj := range item {
			if kind == "metainfo" {
				continue
			}
			if s.Owner == "" || obj.Comment != s.Owner || obj.Family != "ip" || obj.Handle == 0 {
				return 0, "", conflict
			}
			switch kind {
			case "table":
				if obj.Name != lanNFT || handle != 0 {
					return 0, "", conflict
				}
				handle = obj.Handle
			case "chain":
				chains++
			case "rule":
				rules++
			default:
				return 0, "", conflict
			}
		}
	}
	if handle == 0 || chains > 2 || rules > 6 || (verify && (chains != 2 || rules != 6)) {
		return 0, "", errors.New("incomplete Kakushi nft table")
	}
	// No counters or timeouts in this table: the entire dump, including rule
	// handles, must remain identical to the one read back after installation.
	return handle, fmt.Sprintf("%x", sha256.Sum256([]byte(out))), nil
}

func (s lanState) rule() string {
	return "pref " + lanPref + " fwmark " + lanMark + "/" + lanMask + " iif " + s.Device +
		" lookup " + lanTable + " protocol " + lanProto
}

const lanRoute = "local default dev lo table " + lanTable + " proto " + lanProto + " scope host metric 17893"

func (n lanNetwork) change(kind, action, spec string) error {
	args := append([]string{"-4", kind, action}, strings.Fields(spec)...)
	_, err := n.run("", "ip", args...)
	return err
}

// ip-full -N avoids aliases from rt_tables, rt_scopes and rt_protos. Dump all
// tables because querying a non-existent FIB directly fails on a fresh boot.
func (n lanNetwork) policy(s lanState, kind string, cleanup bool) (bool, error) {
	args := []string{"-4", "-N", "-o", kind, "show"}
	want := lanPref + ": from all fwmark " + lanMark + "/" + lanMask +
		" iif " + s.Device + " lookup " + lanTable + " proto " + lanProto
	if kind == "route" {
		args = append(args, "table", "all")
		// Numeric RTN_LOCAL and RT_SCOPE_HOST.
		want = "2 default dev lo table " + lanTable + " proto " + lanProto + " scope 254 metric 17893"
	}
	out, err := n.run("", "ip", args...)
	if err != nil {
		return false, err
	}
	found := false
	candidates := 0
	for _, line := range strings.Split(out, "\n") {
		fields := strings.Fields(line)
		if len(fields) == 0 {
			continue
		}
		line = strings.Join(fields, " ")
		if (kind == "rule" && fields[0] == lanPref+":") ||
			(kind == "route" && strings.Contains(line+" ", " table "+lanTable+" ")) {
			candidates++
		}
		if cleanup && kind == "rule" {
			line = strings.Replace(line, " [detached] lookup ", " lookup ", 1)
		}
		if s.Owner != "" && line == want {
			if found {
				return false, fmt.Errorf("ambiguous Kakushi IPv4 %s", kind)
			}
			found = true
			continue
		}
		if cleanup {
			continue // only exact matches are eligible for deletion
		}
		if kind == "route" {
			if strings.Contains(line+" ", " table "+lanTable+" ") {
				return false, errors.New("IPv4 routing table 17893 occupied")
			}
			continue
		}
		if fields[0] == lanPref+":" || strings.Contains(line+" ", " lookup "+lanTable+" ") {
			return false, errors.New("IPv4 policy priority 109 or table 17893 occupied")
		}
		for i, field := range fields {
			if field == "fwmark" && (i+1 == len(fields) || lanMarkConflict(fields[i+1], fields[1] == "not")) {
				return false, errors.New("IPv4 policy fwmark conflict")
			}
		}
	}
	// Linux treats unspecified delete selectors as wildcards. A second entry
	// in the reserved slot could be more specific than the one we installed.
	if cleanup && found && candidates > 1 {
		return false, fmt.Errorf("conflicting Kakushi IPv4 %s during cleanup", kind)
	}
	return found, nil
}

func lanMarkConflict(spec string, negated bool) bool {
	value, mask, masked := strings.Cut(spec, "/")
	if !masked {
		mask = "0xffffffff"
	}
	v, errV := strconv.ParseUint(value, 0, 32)
	m, errM := strconv.ParseUint(mask, 0, 32)
	// Disjoint masks can coexist. Reject selectors that could also match a
	// packet carrying our reserved byte, including partial and full marks.
	// "not" inverts the whole selector (possibly including iif, src, ...).
	// A mismatched reserved byte can therefore make that rule match.
	return errV != nil || errM != nil || (m&0xff000000 != 0 && (negated || (v^0x4b000000)&m&0xff000000 == 0))
}

func (n lanNetwork) verify(s lanState) (string, error) {
	for _, kind := range []string{"rule", "route"} {
		found, err := n.policy(s, kind, false)
		if err != nil {
			return "", err
		}
		if !found {
			return "", fmt.Errorf("missing Kakushi IPv4 %s", kind)
		}
	}
	_, digest, err := n.nft(s, true)
	return digest, err
}

func (n lanNetwork) active(device string) bool {
	s, err := n.load()
	if err != nil || s.Device != device || s.Step != lanNFTStep || s.Digest == "" || s.Cleared != 0 {
		return false
	}
	digest, err := n.verify(s)
	return err == nil && digest == s.Digest
}

func (n lanNetwork) on(device string) (err error) {
	if !lanName.MatchString(device) || device == "lo" {
		return errors.New("invalid LAN interface")
	}
	if n.active(device) {
		return nil
	}
	if _, err = n.run("", "ip", "link", "show", "dev", device); err != nil {
		return err
	}
	if err = n.off(); err != nil {
		return err
	}
	if present, checkErr := n.tablePresent(); checkErr != nil {
		return checkErr
	} else if present {
		return errors.New("nft table ip kakushi occupied")
	}
	for _, kind := range []string{"rule", "route"} {
		if _, err = n.policy(lanState{}, kind, false); err != nil {
			return err
		}
	}
	s := lanState{Device: device, Owner: "kakushi-" + rand.Text()}
	// Journal intent before each mutation. Publish the nft hook last, in one
	// transaction. An interrupted installation is never "active".
	defer func() {
		if err != nil {
			err = errors.Join(err, n.cleanup(s))
		}
	}()
	for _, step := range []int{lanRouteStep, lanRuleStep, lanNFTStep} {
		s.Step = step
		if err = n.save(s); err != nil {
			s.Step--
			return err
		}
		switch step {
		case lanRouteStep:
			err = n.change("route", "add", lanRoute)
		case lanRuleStep:
			err = n.change("rule", "add", s.rule())
		case lanNFTStep:
			_, err = n.run(s.script(), "nft", "-f", "-")
		}
		if err != nil {
			// An explicit rejection (e.g. EEXIST after preflight) confers no
			// ownership. A lost ACK requires reconciliation like a crash.
			var exit *exec.ExitError
			if !errors.Is(err, context.DeadlineExceeded) && !(errors.As(err, &exit) && !exit.Exited()) {
				s.Step--
				err = errors.Join(err, n.save(s))
			}
			return err
		}
	}
	if s.Digest, err = n.verify(s); err != nil {
		return err
	}
	return n.save(s)
}

func (n lanNetwork) off() error {
	s, err := n.load()
	if err != nil || s.Owner == "" {
		return err
	}
	return n.cleanup(s)
}

func (n lanNetwork) cleanup(s lanState) error {
	var err error
	pending := func(step int) bool { return s.Step >= step && s.Cleared&(1<<(step-1)) == 0 }
	done := func(step int) { s.Cleared |= 1 << (step - 1) }
	if pending(lanNFTStep) {
		var present bool
		present, err = n.tablePresent()
		if err == nil && present {
			var handle uint64
			handle, _, err = n.nft(s, false)
			if err == nil {
				_, err = n.run("", "nft", "delete", "table", "ip", "handle", strconv.FormatUint(handle, 10))
			}
		}
		if err == nil {
			done(lanNFTStep)
		}
	}
	// Attempt both exact deletions even if a preceding operation failed.
	// Keep the journal on error so the next stop/start can finish cleanup.
	for _, obj := range []struct {
		step       int
		kind, spec string
	}{{lanRuleStep, "rule", s.rule()}, {lanRouteStep, "route", lanRoute}} {
		if !pending(obj.step) {
			continue
		}
		found, checkErr := n.policy(s, obj.kind, true)
		if checkErr == nil && found {
			checkErr = n.change(obj.kind, "del", obj.spec)
		}
		if checkErr == nil {
			done(obj.step)
		}
		err = errors.Join(err, checkErr)
	}
	if err != nil {
		return errors.Join(err, n.save(s))
	}
	if err = os.Remove(n.journal); errors.Is(err, os.ErrNotExist) {
		return nil
	}
	return err
}
