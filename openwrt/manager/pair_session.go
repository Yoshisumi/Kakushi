package main

import (
	"context"
	"crypto/subtle"
	"crypto/tls"
	"encoding/binary"
	"encoding/json"
	"io"
	"net"
	"strings"
	"time"
	"unicode/utf8"
)

const (
	pairJoin       uint32 = 0x4b500101
	pairUse        uint32 = 0x4b500102
	pairAdmin      uint32 = 0x4b500103
	pairFrameLimit        = 256 << 10
)

func pairFrame(r io.Reader) json.RawMessage {
	var n uint32
	if binary.Read(r, binary.BigEndian, &n) != nil || n < 2 || n > pairFrameLimit {
		return nil
	}
	data := make([]byte, n)
	if _, err := io.ReadFull(r, data); err != nil || data[0] != '{' || data[n-1] != '}' || !utf8.Valid(data) || !json.Valid(data) {
		return nil
	}
	return data
}

func pairSend(w io.Writer, v any) bool {
	b, err := json.Marshal(v)
	if err != nil || len(b) > pairFrameLimit {
		return false
	}
	buf := binary.BigEndian.AppendUint32(nil, uint32(len(b)))
	n, err := w.Write(append(buf, b...))
	return err == nil && n == len(b)+4
}

func pairAck(r io.Reader) bool {
	var b [1]byte
	_, err := io.ReadFull(r, b[:])
	return err == nil && b[0] == 1
}

func (h *pairHost) claim(peer pairPeer, code, nonce string, now time.Time) *pairAttempt {
	h.expire(now)
	o := h.offer
	if o == nil || o.pending != nil {
		return nil
	}
	if !pairCodeRE.MatchString(code) || subtle.ConstantTimeCompare([]byte(code), []byte(o.code)) != 1 ||
		nonce != "" && subtle.ConstantTimeCompare([]byte(nonce), []byte(o.nonce)) != 1 {
		o.failures++
		if o.failures >= 5 {
			h.cancelOffer()
		}
		return nil
	}
	if len(h.db.Peers) >= pairLimit && h.index(peer.ID) < 0 {
		return nil
	}
	o.pending = &pairAttempt{randomKey(), peer, now.Add(time.Minute), make(chan bool, 1)}
	return o.pending
}

func (h *pairHost) receiveJoin(c net.Conn, b *pairBinding, pin string) {
	code, e1 := pairReadUTF(c)
	nonce, e2 := pairReadUTF(c)
	name, e3 := pairReadUTF(c)
	if e1 != nil || e2 != nil || e3 != nil {
		return
	}
	peer := pairPeer{ID: "in:" + pin, Name: pairDeviceName(name)}
	h.mu.Lock()
	if h.bind != b {
		h.mu.Unlock()
		return
	}
	p := h.claim(peer, code, nonce, time.Now())
	h.mu.Unlock()
	if p == nil {
		c.Write([]byte{0})
		return
	}
	var consent bool
	select {
	case consent = <-p.decision:
	case <-b.ctx.Done():
		return
	case <-time.After(time.Until(p.expires)):
		h.mu.Lock()
		if h.offer != nil && h.offer.pending == p {
			h.cancelOffer()
		}
		if h.committing == p {
			h.committing = nil
		}
		h.mu.Unlock()
	}
	c.SetDeadline(time.Now().Add(8 * time.Second))
	if !consent {
		c.Write([]byte{0})
		return
	}
	// An approval alone is not a grant. The same peer must first confirm
	// its outbound record on this exact authenticated connection.
	_, err := c.Write([]byte{1})
	ack := err == nil && pairWriteUTF(c, pairName) == nil && pairAck(c) && pairLAN() == b.network
	h.mu.Lock()
	granted := false
	if h.committing == p && h.bind == b {
		h.committing = nil
		if ack && h.change(peer.ID, &peer) {
			h.enabled = true
			granted = true
		}
		h.pairFailed = !granted
	}
	h.mu.Unlock()
	if granted {
		c.Write([]byte{1})
	} else if ack {
		c.Write([]byte{0})
	}
}

func (h *pairHost) accept(b *pairBinding) {
	for {
		c, err := b.Accept()
		if err != nil {
			h.mu.Lock()
			if h.bind == b {
				h.disable()
			}
			h.mu.Unlock()
			return
		}
		select {
		case h.slots <- struct{}{}:
			h.workers.Go(func() {
				defer func() { <-h.slots }()
				defer c.Close()
				stop := context.AfterFunc(b.ctx, func() { c.Close() })
				defer stop()
				h.serveDevice(c, b)
			})
		default:
			c.Close()
		}
	}
}

// Register under mu so that revocation also covers sockets in the middle
// of a handshake. Never wait for command completion while holding mu.
func (h *pairHost) operation(parent context.Context, id string) (context.Context, func()) {
	ctx, cancel := context.WithCancel(parent)
	op := &pairOperation{id, cancel}
	h.active[op] = true
	return ctx, func() {
		h.mu.Lock()
		delete(h.active, op)
		h.mu.Unlock()
		cancel()
	}
}

func (h *pairHost) serveDevice(raw net.Conn, b *pairBinding) {
	addr := raw.RemoteAddr().(*net.TCPAddr).AddrPort().Addr().Unmap()
	same := addr.IsPrivate() && b.network.Contains(addr) && addr != b.network.Addr() &&
		addr != b.network.Masked().Addr() && b.network.Contains(addr.Next())
	if b.public == "" && !same {
		return
	}
	var auth context.Context
	var finish func()
	deadline := time.Now().Add(12 * time.Second)
	c, pin, err := pairAccept(raw, h.cert, strings.HasPrefix(b.public, "https://"), same, func(pin string) bool {
		h.mu.Lock()
		defer h.mu.Unlock()
		h.expire(time.Now())
		if h.bind != b || b.ctx.Err() != nil {
			return false
		}
		if h.enabled && h.index("in:"+pin) >= 0 && auth == nil {
			auth, finish = h.operation(b.ctx, "in:"+pin)
		}
		return auth != nil || h.offer != nil
	})
	if finish != nil {
		defer finish()
	}
	if err != nil {
		return
	}
	c.SetDeadline(deadline)
	var op uint32
	if binary.Read(c, binary.BigEndian, &op) != nil {
		return
	}
	if op == pairJoin {
		h.receiveJoin(c, b, pin)
		return
	}
	if auth == nil || auth.Err() != nil {
		return
	}
	stop := context.AfterFunc(auth, func() { raw.Close() })
	defer stop()
	switch op {
	case pairUse:
		q := pairFrame(c)
		if q == nil {
			return
		}
		ctx, cancel := context.WithTimeout(auth, 11*time.Second)
		defer cancel()
		c.SetDeadline(time.Now().Add(12 * time.Second))
		request, valid := pcParse(q)
		if !valid {
			pairSend(c, pairResult("invalid"))
			return
		}
		locked := h.commands.TryLock()
		if locked {
			defer h.commands.Unlock()
		} else if request.op != "status" {
			pairSend(c, pairResult("busy"))
			return
		}
		if ctx.Err() != nil || pairLAN() != b.network {
			return
		}
		r := pairControl(ctx, q)
		if !locked && r["ok"] == true {
			r["busy"] = true
		}
		if ctx.Err() == nil {
			pairSend(c, r)
		}
	case pairAdmin:
		ctx, cancel := context.WithTimeout(auth, 10*time.Minute)
		defer cancel()
		end, _ := ctx.Deadline()
		c.SetDeadline(end)
		if !h.transfers.TryLock() {
			pairSend(c, map[string]string{"error": "busy"})
			return
		}
		defer h.transfers.Unlock()
		if ctx.Err() == nil && pairLAN() == b.network {
			pairManage(ctx, pairTimedConn{c, end}, &h.commands)
		}
	}
}

type pairTimedConn struct {
	net.Conn
	end time.Time
}

func (c pairTimedConn) deadline() time.Time {
	idle := time.Now().Add(20 * time.Second)
	if idle.Before(c.end) {
		return idle
	}
	return c.end
}

func (c pairTimedConn) Read(p []byte) (int, error) {
	if err := c.SetReadDeadline(c.deadline()); err != nil {
		return 0, err
	}
	return c.Conn.Read(p)
}

func (c pairTimedConn) Write(p []byte) (int, error) {
	if err := c.SetWriteDeadline(c.deadline()); err != nil {
		return 0, err
	}
	return c.Conn.Write(p)
}

type pairTarget struct {
	address, pin, nonce, code string
}

func pairParse(a pairArgs) (pairTarget, bool) {
	t := pairTarget{strings.TrimSpace(a.Address), strings.ToLower(strings.ReplaceAll(a.Pin, " ", "")), "", strings.TrimSpace(a.Code)}
	if a.Link != "" {
		s, ok := strings.CutPrefix(strings.TrimSpace(a.Link), pairPrefix)
		if !ok || len(s) > 540-len(pairPrefix) {
			return t, false
		}
		f := strings.Split(s, "!")
		if len(f) != 4 || !pairPinRE.MatchString(f[1]) || !pairNonceRE.MatchString(f[2]) {
			return t, false
		}
		t = pairTarget{f[0], f[1], f[2], f[3]}
	} else if !pairShortRE.MatchString(t.pin) {
		return t, false
	}
	return t, pairCodeRE.MatchString(t.code) && pairEndpoint(t.address) == nil
}

func (h *pairHost) startJoin(a pairArgs) string {
	if h.joining != nil {
		return "busy"
	}
	t, ok := pairParse(a)
	if !ok || strings.HasPrefix(h.db.Pin, t.pin) {
		return "invalid"
	}
	ctx, cancel := context.WithTimeout(context.Background(), 85*time.Second)
	h.joining = cancel
	h.join = "waiting"
	h.workers.Go(func() {
		defer cancel()
		result := h.requestJoin(ctx, t)
		h.mu.Lock()
		defer h.mu.Unlock()
		if ctx.Err() == nil || ctx.Err() == context.DeadlineExceeded {
			h.joining = nil
			h.join = result
		}
	})
	return ""
}

func (h *pairHost) requestJoin(ctx context.Context, t pairTarget) string {
	c, pin, err := pairDial(ctx, t.address, t.pin, h.cert)
	if err != nil {
		return "failed"
	}
	defer c.Close()
	stop := context.AfterFunc(ctx, func() { c.Close() })
	defer stop()
	deadline, _ := ctx.Deadline()
	c.SetDeadline(deadline)
	if binary.Write(c, binary.BigEndian, pairJoin) != nil || pairWriteUTF(c, t.code) != nil ||
		pairWriteUTF(c, t.nonce) != nil || pairWriteUTF(c, pairName) != nil || !pairAck(c) {
		return "failed"
	}
	name, err := pairReadUTF(c)
	if err != nil {
		return "failed"
	}
	p := pairPeer{"out:" + pin, pairDeviceName(name), t.address}
	h.mu.Lock()
	ok := ctx.Err() == nil && (h.index(p.ID) >= 0 || len(h.db.Peers) < pairLimit)
	h.mu.Unlock()
	if !ok {
		return "failed"
	}
	// Stage the outbound record before acknowledging. Never make it visible
	// to a caller until the receiver confirms the grant.
	stage, err := pairStage(h.file, p)
	if err != nil {
		return "failed"
	}
	defer stage()
	var receipt [1]byte
	if _, err := c.Write([]byte{1}); err != nil {
		return "unconfirmed"
	}
	if _, err := io.ReadFull(c, receipt[:]); err != nil {
		return "unconfirmed"
	}
	if receipt[0] != 1 {
		return "failed"
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if ctx.Err() != nil || !h.change(p.ID, &p) {
		return "unconfirmed"
	}
	return "success"
}

type pairJob struct {
	id      string
	expires time.Time
	reply   map[string]any
}

// rpcd's ucode plugin is synchronous. A remote network call must not
// block the router's other administration requests or be replayed on timeout.
func (h *pairHost) startControl(a pairArgs) map[string]any {
	if _, valid := pcParse(a.Request); !strings.HasPrefix(a.ID, "out:") || !valid {
		return pairResult("invalid")
	}
	i := h.index(a.ID)
	if i < 0 {
		return pairResult("denied")
	}
	if len(h.results) >= 8 {
		return pairResult("busy")
	}
	if h.results == nil {
		h.results = make(map[string]*pairJob)
	}
	ticket := randomKey()
	job := &pairJob{id: a.ID, expires: time.Now().Add(30 * time.Second)}
	h.results[ticket] = job
	p := h.db.Peers[i]
	auth, finish := h.operation(context.Background(), a.ID)
	h.workers.Go(func() {
		defer finish()
		reply := pairRemoteControl(auth, h.cert, p, a.Request)
		h.mu.Lock()
		defer h.mu.Unlock()
		job.reply = reply
	})
	return map[string]any{"ok": true, "ticket": ticket}
}

func pairRemoteControl(auth context.Context, cert tls.Certificate, p pairPeer, request json.RawMessage) map[string]any {
	ctx, cancel := context.WithTimeout(auth, 12*time.Second)
	defer cancel()
	c, _, err := pairDial(ctx, p.Endpoint, strings.TrimPrefix(p.ID, "out:"), cert)
	if err != nil {
		return pairResult("offline")
	}
	defer c.Close()
	stop := context.AfterFunc(ctx, func() { c.Close() })
	defer stop()
	deadline, _ := ctx.Deadline()
	c.SetDeadline(deadline)
	if ctx.Err() != nil || binary.Write(c, binary.BigEndian, pairUse) != nil || !pairSend(c, request) {
		return pairResult("failed")
	}
	var reply map[string]any
	if json.Unmarshal(pairFrame(c), &reply) != nil || ctx.Err() != nil {
		return pairResult("offline")
	}
	if _, ok := reply["ok"].(bool); !ok {
		return pairResult("failed")
	}
	delete(reply, "pending")
	delete(reply, "ticket")
	return reply
}
