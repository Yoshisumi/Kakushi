package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"os"
	"strings"
	"testing"
	"time"
)

func TestPairAndroidInvite(t *testing.T) {
	for _, addr := range []string{"192.168.1.1:42570", "https://example.org/pair", "tcp://example.org:42570"} {
		pin, nonce := randomKey(), randomKey()[:32]
		link := pairPrefix + addr + "!" + pin + "!" + nonce + "!00123456"
		got, ok := pairParse(pairArgs{Link: link})
		if !ok || got != (pairTarget{addr, pin, nonce, "00123456"}) {
			t.Fatal("wrong Android link")
		}
		for _, bad := range []string{link + "!", link[1:], link[:len(link)-1], strings.Replace(link, nonce, "", 1), strings.Replace(link, pin, pin[:16], 1)} {
			if _, ok := pairParse(pairArgs{Link: bad}); ok {
				t.Fatal("accepted malformed invitation")
			}
		}
		manual, ok := pairParse(pairArgs{Address: addr, Pin: strings.ToUpper(pin[:4] + " " + pin[4:16]), Code: "00123456"})
		if !ok || manual.nonce != "" || manual.pin != pin[:16] {
			t.Fatal("manual fingerprint")
		}
	}
}

func TestPairApprovalSingleUse(t *testing.T) {
	now := time.Now()
	h := new(pairHost)
	peer := pairPeer{ID: "in:" + randomKey(), Name: "Phone"}
	issue := func() *pairOffer {
		h.cancelOffer()
		h.offer = &pairOffer{code: "12345678", nonce: randomKey()[:32], expires: now.Add(5 * time.Minute)}
		return h.offer
	}
	o := issue()
	for i := 1; i <= 5; i++ {
		if h.claim(peer, o.code, "wrong", now) != nil || (h.offer == nil) != (i == 5) {
			t.Fatal("wrong invitation attempt budget")
		}
	}
	o = issue()
	if h.claim(peer, o.code, "", o.expires) != nil {
		t.Fatal("expired")
	}
	o = issue()
	p := h.claim(peer, o.code, "", now)
	if p == nil || h.claim(peer, o.code, o.nonce, now) != nil {
		t.Fatal("two simultaneous requests")
	}
	h.expire(now.Add(time.Minute))
	if <-p.decision || h.offer != nil {
		t.Fatal("approval deadline")
	}
	decide := func(op string, p *pairAttempt) bool {
		data, _ := json.Marshal(pairArgs{ID: p.id})
		return h.rpc(pairQuery{op, string(data)})["ok"] == true
	}
	o = issue()
	next := h.claim(peer, o.code, o.nonce, now)
	if decide("approve", p) || !decide("reject", next) || <-next.decision || h.offer != nil {
		t.Fatal("stale approval or refusal")
	}
	o = issue()
	next = h.claim(peer, o.code, o.nonce, now)
	if !decide("approve", next) || !<-next.decision || h.committing != next || decide("approve", next) || h.hasInbound() {
		t.Fatal("grant before receipt or reused invitation")
	}
	h.cancelOffer()
	if h.committing != nil {
		t.Fatal("late receipt can still commit")
	}
}

func TestPairDirectionAndRevocation(t *testing.T) {
	dir := t.TempDir()
	h, err := newPairHost(dir)
	if err != nil {
		t.Fatal(err)
	}
	pin := randomKey()
	in := pairPeer{"in:" + pin, "Phone", ""}
	out := pairPeer{"out:" + pin, "Phone", "192.168.1.2:42570"}
	if !h.change(out.ID, &out) || h.hasInbound() || !h.change(in.ID, &in) {
		t.Fatal("direction confusion")
	}
	h.enabled = true
	one, done := h.operation(context.Background(), in.ID)
	defer done()
	other, finish := h.operation(context.Background(), out.ID)
	defer finish()
	data, _ := json.Marshal(pairArgs{ID: in.ID})
	if h.rpc(pairQuery{"remove", string(data)})["ok"] != true || one.Err() == nil || other.Err() != nil || h.enabled {
		t.Fatal("revocation did not cancel just the inbound operation")
	}
	reloaded, err := newPairHost(dir)
	if err != nil || reloaded.db.Pin != h.db.Pin || reloaded.enabled || reloaded.hasInbound() || reloaded.index(out.ID) < 0 {
		t.Fatal("persistence")
	}
	if os.WriteFile(h.file, []byte(`{}`), 0600) != nil {
		t.Fatal("test setup")
	}
	if _, err := newPairHost(dir); err == nil {
		t.Fatal("accepted invalid peer database")
	}
}

func TestPairFrameBounds(t *testing.T) {
	var b bytes.Buffer
	if !pairSend(&b, map[string]string{"op": "status"}) || string(pairFrame(&b)) != `{"op":"status"}` {
		t.Fatal("frame round trip")
	}
	for _, s := range []string{"{}", "[1]", "{\"a\":\"\xff\"}", `{"x":`} {
		b.Reset()
		binary.Write(&b, binary.BigEndian, uint32(len(s)))
		b.WriteString(s)
		if (pairFrame(&b) != nil) != (s == "{}") {
			t.Fatal("invalid JSON frame handling")
		}
	}
	for _, n := range []uint32{0, 1, 5, pairFrameLimit + 1, 0xffffffff} {
		b.Reset()
		binary.Write(&b, binary.BigEndian, n)
		b.WriteString(`{}`)
		if pairFrame(&b) != nil {
			t.Fatal("accepted invalid frame length")
		}
	}
}
