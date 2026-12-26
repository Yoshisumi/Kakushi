// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"io"
	"net"
	"regexp"
	"strings"
	"sync"
	"unicode/utf8"
)

const (
	pmFrameLimit  = 384 << 10
	pmEditorLimit = 512 << 10
	pmBackupLimit = 18 << 20
	pmPageSize    = 128
)

type pmJSON map[string]any

type pmRequest struct {
	op, view, id, name string
	size, offset       int
	ids                []string
}

var pmRef = regexp.MustCompile(`^[0-9a-f]{64}$`)

// Use exact field names throughout. In particular, do not let duplicate
// JSON keys, nulls or case-insensitive struct decoding change an operation.
func pmObject(b []byte) map[string]json.RawMessage {
	if len(b) < 2 || b[0] != '{' || b[len(b)-1] != '}' || !utf8.Valid(b) || !json.Valid(b) {
		return nil
	}
	d := json.NewDecoder(bytes.NewReader(b))
	_, _ = d.Token()
	obj := make(map[string]json.RawMessage)
	for d.More() {
		key, err := d.Token()
		k, ok := key.(string)
		var v json.RawMessage
		if err != nil || !ok || obj[k] != nil || len(obj) >= 4 || d.Decode(&v) != nil || v[0] == 'n' {
			return nil
		}
		obj[k] = v
	}
	return obj
}

func pmReadRequest(r io.Reader) (pmRequest, string) {
	var q pmRequest
	var n uint32
	if binary.Read(r, binary.BigEndian, &n) != nil || n < 2 || n > pmFrameLimit {
		return q, "invalid"
	}
	b := make([]byte, n)
	if _, err := io.ReadFull(r, b); err != nil {
		return q, "invalid"
	}
	obj := pmObject(b)
	a := pmObject(obj["args"])
	if len(obj) != 3 || a == nil || json.Unmarshal(obj["op"], &q.op) != nil ||
		len(q.op) == 0 || len(q.op) > 40 || json.Unmarshal(obj["bytes"], &q.size) != nil || q.size < 0 {
		return q, "invalid"
	}
	limit := 0
	var fields string
	switch q.op {
	case "profiles.list":
		if len(a) != 0 {
			fields = "view offset"
		}
	case "profiles.add":
		fields, limit = "name", fullLimit
	case "profiles.restore":
		fields, limit = "view", pmBackupLimit
	case "profiles.backup":
		fields = "view"
		if len(a) != 1 {
			fields = "view ids resources"
		}
	case "profiles.properties":
		fields = "view id name minutes"
	case "profiles.write":
		fields, limit = "view id", pmEditorLimit
	case "profiles.read", "profiles.select", "profiles.delete", "profiles.update":
		fields = "view id"
	case "tools.geo", "tools.overview", "tools.logs":
	default:
		// In particular never accept a database, settings or subscription
		// upload only to discover later that we cannot apply it safely.
		return q, "local"
	}
	if len(a) != len(strings.Fields(fields)) || q.size > limit || (q.size == 0) != (limit == 0) {
		return q, "invalid"
	}
	for _, key := range strings.Fields(fields) {
		v := a[key]
		switch key {
		case "name":
			if json.Unmarshal(v, &q.name) != nil || !pmValidName(q.name) {
				return q, "invalid"
			}
		case "view", "id":
			var ref string
			if json.Unmarshal(v, &ref) != nil || !pmRef.MatchString(ref) {
				return q, "invalid"
			}
			if key == "view" {
				q.view = ref
			} else {
				q.id = ref
			}
		case "minutes":
			var minutes int
			if json.Unmarshal(v, &minutes) != nil || minutes != 0 {
				return q, "invalid"
			}
		case "offset":
			if json.Unmarshal(v, &q.offset) != nil || q.offset <= 0 || q.offset%pmPageSize != 0 {
				return q, "invalid"
			}
		case "ids":
			if len(v) > 128*68+2 || json.Unmarshal(v, &q.ids) != nil || len(q.ids) < 1 || len(q.ids) > 128 {
				return q, "invalid"
			}
			seen := make(map[string]bool)
			for _, id := range q.ids {
				if !pmRef.MatchString(id) || seen[id] {
					return q, "invalid"
				}
				seen[id] = true
			}
		case "resources":
			var resources bool
			if json.Unmarshal(v, &resources) != nil {
				return q, "invalid"
			}
			// OpenWrt profiles are single files. Shared provider caches,
			// service configuration and the run directory are never exported.
		}
	}
	return q, ""
}

func pmFrame(w io.Writer, msg pmJSON) bool {
	b, err := json.Marshal(msg)
	if err != nil || len(b) > pmFrameLimit || binary.Write(w, binary.BigEndian, uint32(len(b))) != nil {
		return false
	}
	n, err := w.Write(b)
	return err == nil && n == len(b)
}

// The caller has already consumed MANAGE_DEVICE and owns the authenticated
// connection, cancellation, deadline and transfer lease. One action per socket.
func pairManage(ctx context.Context, conn net.Conn, commands *sync.Mutex) {
	pmStore{
		home: dataDir, list: pcProfiles, activate: pcActivate, idle: pmIdle,
		check: checkConcord, commands: commands,
	}.serve(ctx, conn)
}

func (s pmStore) serve(ctx context.Context, conn net.Conn) {
	fail := func(code string) {
		if ctx.Err() == nil {
			switch code {
			case "invalid", "busy", "local", "stale", "denied", "offline", "timeout", "failed":
				pmFrame(conn, pmJSON{"error": code})
			}
		}
	}
	q, code := pmReadRequest(conn)
	if code != "" || ctx.Err() != nil {
		fail(code)
		return
	}
	var data pmJSON
	var body []byte
	if strings.HasPrefix(q.op, "tools.") {
		data, code = pmTools(ctx, q.op)
	} else {
		data, body, code = s.profiles(ctx, conn, q)
	}
	if code != "" || ctx.Err() != nil {
		fail(code)
		return
	}
	// Never append an error frame to a partial response or binary stream.
	if data == nil {
		data = pmJSON{}
	}
	if !pmFrame(conn, pmJSON{"data": data, "bytes": len(body)}) {
		return
	}
	for len(body) != 0 && ctx.Err() == nil {
		n, err := conn.Write(body[:min(len(body), 32<<10)])
		if err != nil || n <= 0 {
			return
		}
		body = body[n:]
	}
}
