// Device pairing is independent of Concord. Only local, write-authorized
// RPCs can create invitations, approve them, enable control or change trust.
package main

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/netip"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
	"unicode"

	qrcode "github.com/skip2/go-qrcode"
)

const (
	pairDir    = dataDir + "/devices"
	pairRun    = "/var/run/kakushi-pair"
	pairSock   = pairRun + "/rpc"
	pairPrefix = "kakushi://pair/#"
	pairName   = "Kakushi for OpenWrt"
	pairLimit  = 32
)

var (
	pairPinRE   = regexp.MustCompile(`^[0-9a-f]{64}$`)
	pairShortRE = regexp.MustCompile(`^[0-9a-f]{16}$`)
	pairNonceRE = regexp.MustCompile(`^[0-9a-f]{32}$`)
	pairCodeRE  = regexp.MustCompile(`^[0-9]{8}$`)
	errPair     = errors.New("device operation failed")
)

type pairPeer struct {
	ID       string `json:"id"`
	Name     string `json:"name"`
	Endpoint string `json:"endpoint"`
}

// Only the identity, trusted peers and endpoint preferences survive reboot.
// A saved peer never implicitly starts listening.
type pairRecords struct {
	Pin    string     `json:"pin"`
	Port   int        `json:"port"`
	Public string     `json:"public"`
	Peers  []pairPeer `json:"peers"`
}

type pairOffer struct {
	code, nonce, link, qr string
	expires               time.Time
	failures              int
	pending               *pairAttempt
}

type pairAttempt struct {
	id       string
	peer     pairPeer
	expires  time.Time
	decision chan bool
}

type pairBinding struct {
	net.Listener
	network netip.Prefix
	public  string
	ctx     context.Context
	cancel  context.CancelFunc
}

type pairHost struct {
	mu         sync.Mutex
	workers    sync.WaitGroup
	closing    bool
	results    map[string]*pairJob
	pairFailed bool
	commands   sync.Mutex
	transfers  sync.Mutex
	cert       tls.Certificate
	file       string
	db         pairRecords
	listenTCP  func(string, string) (net.Listener, error)
	bind       *pairBinding
	enabled    bool // explicit control permission, even while the LAN is down
	resumeFile string
	offer      *pairOffer
	committing *pairAttempt
	join       string
	joining    context.CancelFunc
	active     map[*pairOperation]bool
	slots      chan struct{}
}

type pairOperation struct {
	id     string
	cancel context.CancelFunc
}

func pairDeviceName(s string) string {
	var b strings.Builder
	units := 0
	for _, r := range s {
		if !unicode.IsLetter(r) && !unicode.IsDigit(r) && !strings.ContainsRune(" ._()-", r) {
			continue
		}
		units++
		if r > 0xffff {
			units++
		}
		if units > 48 {
			break
		}
		b.WriteRune(r)
	}
	if name := strings.TrimSpace(b.String()); name != "" {
		return name
	}
	return "Kakushi"
}

func pairPrefs(port int, public string) bool {
	return port >= 1024 && port <= 65535 && (public == "" ||
		(strings.HasPrefix(public, "https://") || strings.HasPrefix(public, "tcp://")) && pairEndpoint(public) == nil)
}

func (db pairRecords) valid(pin string) bool {
	if db.Pin != pin || !pairPinRE.MatchString(pin) || !pairPrefs(db.Port, db.Public) || len(db.Peers) > pairLimit {
		return false
	}
	seen := map[string]bool{}
	for _, p := range db.Peers {
		prefix := "in:"
		if p.Endpoint != "" {
			if pairEndpoint(p.Endpoint) != nil {
				return false
			}
			prefix = "out:"
		}
		key, ok := strings.CutPrefix(p.ID, prefix)
		if !ok || seen[p.ID] || !pairPinRE.MatchString(key) || key == pin || p.Name != pairDeviceName(p.Name) {
			return false
		}
		seen[p.ID] = true
	}
	return true
}

func newPairHost(dir string) (*pairHost, error) {
	cert, pin, err := pairIdentity(dir + "/identity")
	if err != nil {
		return nil, errPair
	}
	h := &pairHost{
		cert: cert, file: dir + "/peers.json", listenTCP: net.Listen,
		active: make(map[*pairOperation]bool), slots: make(chan struct{}, 6),
	}
	h.db = pairRecords{Pin: pin, Port: 42570, Peers: []pairPeer{}}
	if s, err := os.Lstat(h.file); err == nil {
		if !s.Mode().IsRegular() || s.Mode().Perm()&0077 != 0 || s.Size() > 65536 {
			return nil, errPair
		}
		b, err := os.ReadFile(h.file)
		var db pairRecords
		if err != nil || json.Unmarshal(b, &db) != nil || !db.valid(pin) {
			return nil, errPair
		}
		h.db = db
	} else if !os.IsNotExist(err) {
		return nil, errPair
	}
	return h, nil
}

// Callers hold mu through the atomic rename. Never publish a grant before
// its durable copy, and never let a stale operation outlive a replacement.
func (h *pairHost) save(db pairRecords) bool {
	if !db.valid(h.db.Pin) {
		return false
	}
	b, err := json.Marshal(db)
	if err != nil || atomicWrite(h.file, b) != nil {
		return false
	}
	h.db = db
	if h.enabled && h.hasInbound() {
		h.rememberListener()
	}
	return true
}

func (h *pairHost) index(id string) int {
	return slices.IndexFunc(h.db.Peers, func(p pairPeer) bool { return p.ID == id })
}

func pairStage(path string, p pairPeer) (func(), error) {
	f, err := os.CreateTemp(filepath.Dir(path), ".outbound-")
	if err != nil {
		return nil, err
	}
	// No persistent staging record after a crash.
	if os.Remove(f.Name()) != nil || json.NewEncoder(f).Encode(p) != nil || f.Sync() != nil {
		f.Close()
		return nil, errPair
	}
	return func() { f.Close() }, nil
}

func (h *pairHost) change(id string, p *pairPeer) bool {
	db := h.db
	db.Peers = slices.Clone(db.Peers)
	i := h.index(id)
	switch {
	case p == nil && i < 0:
		return false
	case p == nil:
		db.Peers = slices.Delete(db.Peers, i, i+1)
	case i < 0:
		db.Peers = append(db.Peers, *p)
	default:
		db.Peers[i] = *p
	}
	if !h.save(db) {
		return false
	}
	for op := range h.active {
		if op.id == id {
			op.cancel()
		}
	}
	for ticket, job := range h.results {
		if job.id == id {
			delete(h.results, ticket)
		}
	}
	return true
}

func (h *pairHost) cancelOffer() {
	if h.offer != nil && h.offer.pending != nil {
		h.offer.pending.decision <- false
	}
	h.offer = nil
	h.committing = nil
}

// A procd respawn may resume control only in this boot, with exactly the
// same identity, grants and endpoint. The marker lives in the locked 0700
// runtime directory, never in the persistent peer database or a backup.
func (h *pairHost) listenerStamp() [sha256.Size]byte {
	b, _ := json.Marshal(h.db)
	return sha256.Sum256(b)
}

func (h *pairHost) restoreListener(path string) error {
	h.resumeFile = path
	if st, err := os.Lstat(path); err == nil && st.Mode() == 0600 && st.Size() == sha256.Size && h.hasInbound() {
		stamp := h.listenerStamp()
		if data, err := os.ReadFile(path); err == nil && string(data) == string(stamp[:]) {
			h.enabled = true
			return nil
		}
	}
	return h.forgetListener()
}

func (h *pairHost) rememberListener() {
	if h.resumeFile != "" {
		stamp := h.listenerStamp()
		// Recovery is best effort. A failed runtime write must not undo
		// an already committed approval or authorize a different database.
		if atomicWrite(h.resumeFile, stamp[:]) != nil {
			h.forgetListener()
		}
	}
}

func (h *pairHost) forgetListener() error {
	if h.resumeFile != "" {
		if err := os.Remove(h.resumeFile); err != nil && !os.IsNotExist(err) {
			return err
		}
	}
	return nil
}

func (h *pairHost) enable() {
	if !h.enabled {
		h.enabled = true
		h.rememberListener()
	}
}

func (h *pairHost) disable() error {
	h.enabled = false
	err := h.forgetListener()
	h.unbind()
	return err
}

// Invitations, approvals and authenticated sockets belong to one binding.
// Losing it never creates a new invitation or changes control permission.
func (h *pairHost) unbind() {
	h.cancelOffer()
	if h.bind != nil {
		h.bind.cancel()
		h.bind.Close()
		h.bind = nil
	}
}

func (h *pairHost) expire(now time.Time) {
	for id, job := range h.results {
		if !now.Before(job.expires) {
			delete(h.results, id)
		}
	}
	if o := h.offer; o != nil && (!now.Before(o.expires) || o.pending != nil && !now.Before(o.pending.expires)) {
		h.cancelOffer()
	}
	if h.bind != nil && h.offer == nil && h.committing == nil && !h.enabled {
		h.unbind()
	}
}

func (h *pairHost) hasInbound() bool {
	return slices.ContainsFunc(h.db.Peers, func(p pairPeer) bool { return p.Endpoint == "" })
}

func pairLAN() netip.Prefix {
	// A transient UCI failure must not move an enabled listener onto
	// br-lan when the administrator selected another interface.
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	raw, err := exec.CommandContext(ctx, "uci", "-q", "get", "kakushi.main.device").Output()
	if err != nil {
		return netip.Prefix{}
	}
	device := strings.TrimSpace(string(raw))
	if device == "" {
		device = "br-lan"
	}
	if !lanName.MatchString(device) {
		return netip.Prefix{}
	}
	ifc, err := net.InterfaceByName(device)
	if err != nil || ifc.Flags&net.FlagUp == 0 || ifc.Flags&net.FlagLoopback != 0 {
		return netip.Prefix{}
	}
	addrs, err := ifc.Addrs()
	if err != nil {
		return netip.Prefix{}
	}
	for _, a := range addrs {
		p, e := netip.ParsePrefix(a.String())
		if e == nil && pairPrivateLAN(p) {
			return p
		}
	}
	return netip.Prefix{}
}

func pairPrivateLAN(p netip.Prefix) bool {
	return p.IsValid() && p.Addr().Is4() && p.Addr().IsPrivate() && p.Bits() >= 8 && p.Bits() <= 30
}

// Called under mu at most once per tick. Retry only an already enabled
// endpoint; neither a failed first enable nor a saved peer starts a listener.
func (h *pairHost) reconcile(network netip.Prefix) {
	if h.closing {
		return
	}
	if h.bind != nil && h.bind.network != network {
		h.unbind()
	}
	if h.bind == nil && h.enabled && h.hasInbound() && pairPrivateLAN(network) {
		h.listen(network, h.db.Port, h.db.Public, false)
	}
}

func (h *pairHost) listen(network netip.Prefix, port int, public string, invite bool) string {
	if h.committing != nil {
		return "busy"
	}
	if !pairPrivateLAN(network) || !pairPrefs(port, public) {
		return "invalid"
	}
	if !invite && !h.hasInbound() {
		return "denied"
	}
	if h.bind != nil && h.bind.network != network ||
		(h.bind != nil || h.enabled) && (h.db.Port != port || h.db.Public != public) {
		return "busy" // Never change exposure while enabled, even between bindings.
	}
	local := net.JoinHostPort(network.Addr().String(), strconv.Itoa(port))
	var offer *pairOffer
	if invite {
		n, err := rand.Int(rand.Reader, big.NewInt(100000000))
		if err != nil {
			return "failed"
		}
		offer = &pairOffer{code: fmt.Sprintf("%08d", n), nonce: randomKey()[:32], expires: time.Now().Add(5 * time.Minute)}
		endpoint := public
		if endpoint == "" {
			endpoint = local
		}
		offer.link = strings.Join([]string{pairPrefix + endpoint, h.db.Pin, offer.nonce, offer.code}, "!")
		png, err := qrcode.Encode(offer.link, qrcode.Medium, -4)
		if err != nil {
			return "failed"
		}
		offer.qr = base64.StdEncoding.EncodeToString(png)
	}
	if h.bind == nil {
		l, err := h.listenTCP("tcp4", local)
		if err != nil {
			return "busy"
		}
		if h.db.Port != port || h.db.Public != public {
			db := h.db
			db.Port, db.Public = port, public
			if !h.save(db) {
				l.Close()
				return "failed"
			}
		}
		ctx, cancel := context.WithCancel(context.Background())
		h.bind = &pairBinding{l, network, public, ctx, cancel}
		b := h.bind
		h.workers.Go(func() { h.accept(b) })
	}
	if invite {
		h.cancelOffer()
		h.pairFailed = false
		h.offer = offer
	} else {
		h.enable()
	}
	return ""
}

type pairQuery struct {
	Op   string `json:"op"`
	Data string `json:"data"`
}

type pairArgs struct {
	ID, Name, Public, Link, Address, Pin, Code string
	Port                                       int
	Request                                    json.RawMessage
}

func pairResult(code string) map[string]any {
	if code != "" {
		return map[string]any{"ok": false, "error": code}
	}
	return map[string]any{"ok": true}
}

func (h *pairHost) rpc(q pairQuery) map[string]any {
	var a pairArgs
	if len(q.Data) > 8192 || json.Unmarshal([]byte(q.Data), &a) != nil {
		return pairResult("invalid")
	}
	var network netip.Prefix
	if q.Op == "status" || q.Op == "enable" || q.Op == "invite" {
		network = pairLAN()
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.closing {
		return pairResult("offline")
	}
	now := time.Now()
	h.expire(now)
	defer func() { h.expire(time.Now()) }()
	switch q.Op {
	case "control":
		return h.startControl(a)
	case "result":
		job := h.results[a.ID]
		if job == nil {
			return pairResult("expired")
		}
		if job.reply == nil {
			return map[string]any{"ok": true, "pending": true}
		}
		delete(h.results, a.ID)
		return job.reply
	case "status":
		local := ""
		// While disabled, preview the intended address. Once enabled, never
		// advertise a socket that is still waiting for the address or port.
		if network.IsValid() && (!h.enabled || h.bind != nil && h.bind.network == network) {
			local = net.JoinHostPort(network.Addr().String(), strconv.Itoa(h.db.Port))
		}
		r := map[string]any{"ok": true, "name": pairName, "pin": h.db.Pin, "local": local, "port": h.db.Port,
			"public": h.db.Public, "peers": h.db.Peers, "enabled": h.enabled, "join": h.join,
			"pairFailed": h.pairFailed, "committing": h.committing != nil}
		if o := h.offer; o != nil {
			r["invite"] = map[string]any{"link": o.link, "code": o.code, "qr": o.qr, "seconds": int(o.expires.Sub(now).Seconds()) + 1}
			if p := o.pending; p != nil {
				r["pending"] = map[string]any{"id": p.id, "name": p.peer.Name, "pin": strings.TrimPrefix(p.peer.ID, "in:")}
			}
		}
		return r
	case "enable", "invite":
		return pairResult(h.listen(network, a.Port, a.Public, q.Op == "invite"))
	case "cancel":
		h.cancelOffer()
	case "disable":
		if h.disable() != nil {
			return pairResult("failed")
		}
	case "approve", "reject":
		if h.offer == nil || h.offer.pending == nil || h.offer.pending.id != a.ID {
			return pairResult("expired")
		}
		p := h.offer.pending
		h.offer = nil
		if q.Op == "approve" {
			h.committing = p
		}
		p.decision <- q.Op == "approve"
	case "edit":
		i := h.index(a.ID)
		if i < 0 {
			return pairResult("stale")
		}
		p := h.db.Peers[i]
		if strings.TrimSpace(a.Name) == "" || (p.Endpoint == "") != (a.Address == "") ||
			a.Address != "" && pairEndpoint(a.Address) != nil {
			return pairResult("invalid")
		}
		if h.joining != nil || h.committing != nil || h.offer != nil && h.offer.pending != nil {
			return pairResult("busy")
		}
		p.Name, p.Endpoint = pairDeviceName(a.Name), a.Address
		if !h.change(p.ID, &p) {
			return pairResult("failed")
		}
	case "remove":
		if h.index(a.ID) < 0 {
			return pairResult("stale")
		}
		if !h.change(a.ID, nil) {
			return pairResult("failed")
		}
		if h.committing != nil && h.committing.peer.ID == a.ID ||
			h.offer != nil && h.offer.pending != nil && h.offer.pending.peer.ID == a.ID {
			h.cancelOffer()
		}
		if h.joining != nil && strings.HasPrefix(a.ID, "out:") {
			h.joining()
			h.joining = nil
			h.join = "failed"
		}
		if !h.hasInbound() {
			h.enabled = false
			if h.forgetListener() != nil {
				return pairResult("failed")
			}
		}
	case "join":
		return pairResult(h.startJoin(a))
	default:
		return pairResult("invalid")
	}
	return pairResult("")
}

func pairLocal() (net.Conn, error) {
	s, err := os.Lstat(pairRun)
	if err != nil || !s.IsDir() || s.Mode().Perm() != 0700 || s.Sys().(*syscall.Stat_t).Uid != 0 {
		return nil, errPair
	}
	return net.DialTimeout("unix", pairSock, time.Second)
}

func pairRPC() any {
	var q pairQuery
	if json.NewDecoder(io.LimitReader(os.Stdin, 32<<10)).Decode(&q) != nil || len(q.Data) > 8192 {
		return pairResult("invalid")
	}
	c, err := pairLocal()
	if err != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		if exec.CommandContext(ctx, "/etc/init.d/kakushi-pair", "start").Run() != nil {
			return pairResult("offline")
		}
		for ctx.Err() == nil {
			c, err = pairLocal()
			if err == nil {
				break
			}
			time.Sleep(50 * time.Millisecond)
		}
		if err != nil {
			return pairResult("offline")
		}
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(3 * time.Second))
	var reply json.RawMessage
	if json.NewEncoder(c).Encode(q) != nil || json.NewDecoder(io.LimitReader(c, 512<<10)).Decode(&reply) != nil {
		return pairResult("offline")
	}
	return reply
}

func pairServe() error {
	for _, p := range []string{pairRun, pairDir} {
		if err := os.Mkdir(p, 0700); err != nil && !os.IsExist(err) {
			return errPair
		}
		s, err := os.Lstat(p)
		if err != nil || !s.IsDir() || s.Mode().Perm() != 0700 || s.Sys().(*syscall.Stat_t).Uid != 0 {
			return errPair
		}
	}
	lock, err := os.Open(pairRun)
	if err != nil {
		return errPair
	}
	defer lock.Close()
	if syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB) != nil {
		return errPair
	}
	h, err := newPairHost(pairDir)
	if err != nil {
		return err
	}
	if h.restoreListener(pairRun+"/enabled") != nil {
		return errPair
	}
	os.Remove(pairSock)
	l, err := net.Listen("unix", pairSock)
	if err != nil {
		return errPair
	}
	defer l.Close()
	ctx, cancel := signal.NotifyContext(context.Background(), syscall.SIGTERM, syscall.SIGINT)
	defer cancel()
	h.workers.Go(func() {
		t := time.NewTicker(time.Second)
		defer t.Stop()
		for {
			select {
			case <-ctx.Done():
				l.Close()
				return
			case <-t.C:
				h.mu.Lock()
				h.expire(time.Now())
				b := h.bind
				check := b != nil || h.enabled
				h.mu.Unlock()
				if check {
					network := pairLAN()
					h.mu.Lock()
					if h.bind == b {
						h.reconcile(network)
					}
					h.mu.Unlock()
				}
			}
		}
	})
	defer func() {
		stopping := ctx.Err() != nil
		cancel()
		h.mu.Lock()
		h.closing = true
		if stopping {
			h.disable()
		} else {
			h.unbind() // Unexpected local RPC failure: let procd recover.
		}
		if h.joining != nil {
			h.joining()
		}
		for op := range h.active {
			op.cancel()
		}
		h.mu.Unlock()
		done := make(chan struct{})
		go func() { h.workers.Wait(); close(done) }()
		select {
		case <-done:
		case <-time.After(5 * time.Second):
		}
	}()
	for {
		c, err := l.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return nil
			}
			return err
		}
		h.workers.Go(func() {
			defer c.Close()
			c.SetDeadline(time.Now().Add(3 * time.Second))
			var q pairQuery
			if json.NewDecoder(io.LimitReader(c, 32<<10)).Decode(&q) == nil {
				json.NewEncoder(c).Encode(h.rpc(q))
			}
		})
	}
}
