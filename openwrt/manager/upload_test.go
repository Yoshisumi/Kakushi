package main

import (
	"bytes"
	"encoding/base64"
	"strings"
	"testing"
	"time"
)

func TestUpload(t *testing.T) {
	var u uploadBuffer
	now := time.Now()
	part := bytes.Repeat([]byte("x"), chunkLimit)
	q := request{ID: strings.Repeat("a", 32), Session: "first", Data: base64.StdEncoding.EncodeToString(part)}
	reject := func(r request) {
		t.Helper()
		if _, err := u.append(r, now); err == nil {
			t.Fatal("accepted invalid chunk")
		}
	}
	bad := q
	bad.Data = base64.StdEncoding.EncodeToString(append(part, 'x'))
	reject(bad)
	bad.Data = "*"
	reject(bad)
	for q.Offset < profileLimit {
		if raw, err := u.append(q, now); err != nil || raw != nil {
			t.Fatal("unexpected partial transfer")
		}
		reject(q)
		q.Offset += chunkLimit
		bad = q
		bad.Session = "second"
		reject(bad)
		bad = q
		bad.ID = strings.Repeat("b", 32)
		reject(bad)
	}
	reject(q)
	now = now.Add(time.Minute)
	u.expire(now)
	if u.data != nil {
		t.Fatal("expired transfer retained")
	}
	reject(q)
	q.Offset = 0
	q.Last = true
	if raw, err := u.append(q, now); err != nil || !bytes.Equal(raw, part) || u.data != nil {
		t.Fatal("invalid completed upload")
	}
}
