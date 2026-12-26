// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

const pmExample = "mode: rule\nrules:\n  - MATCH,DIRECT\n"

func pmTestStore(t *testing.T) pmStore {
	t.Helper()
	home := t.TempDir()
	for _, name := range []string{"profiles", "subscriptions"} {
		if err := os.Mkdir(filepath.Join(home, name), 0700); err != nil {
			t.Fatal("fixture directory")
		}
	}
	active := ""
	return pmStore{
		home: home, commands: new(sync.Mutex),
		list: func(ctx context.Context) ([]pcProfile, string, error) {
			rows, err := pcCatalog(ctx, home, pcConfig{})
			return rows, active, err
		},
		activate: func(ctx context.Context, key string) error {
			active = key
			return nil
		},
		idle: func() bool { return true },
		check: func(ctx context.Context, name string) error {
			info, err := os.Lstat(name)
			if err != nil || info.Mode() != 0600 || filepath.Dir(name) != home+"/profiles" {
				return errors.New("bad staging file")
			}
			return nil
		},
	}
}

func pmTestFrame(t *testing.T, c net.Conn) pmJSON {
	t.Helper()
	var size uint32
	if binary.Read(c, binary.BigEndian, &size) != nil || size < 2 || size > pmFrameLimit {
		t.Fatal("bad frame length")
	}
	b := make([]byte, size)
	var obj pmJSON
	if _, err := io.ReadFull(c, b); err != nil || json.Unmarshal(b, &obj) != nil {
		t.Fatal("bad frame")
	}
	return obj
}

func pmTestCall(t *testing.T, s pmStore, op string, args pmJSON, upload []byte, ack byte) (pmJSON, []byte) {
	t.Helper()
	client, server := net.Pipe()
	defer client.Close()
	client.SetDeadline(time.Now().Add(4 * time.Second))
	done := make(chan struct{})
	go func() {
		defer close(done)
		defer server.Close()
		s.serve(context.Background(), server)
	}()
	if !pmFrame(client, pmJSON{"op": op, "args": args, "bytes": len(upload)}) {
		t.Fatal("request failed")
	}
	reply := pmTestFrame(t, client)
	if reply["ready"] == true {
		if !s.commands.TryLock() {
			t.Fatal("commands held while waiting for upload")
		}
		s.commands.Unlock()
		if len(reply) != 1 || len(upload) == 0 {
			t.Fatal("unexpected upload invitation")
		}
		if _, err := client.Write(upload); err != nil {
			t.Fatal("upload failed")
		}
		reply = pmTestFrame(t, client)
		if reply["validated"] == true {
			if !s.commands.TryLock() {
				t.Fatal("commands held while waiting for confirmation")
			}
			s.commands.Unlock()
			if len(reply) != 1 || op != "profiles.restore" {
				t.Fatal("unexpected commit challenge")
			}
			entries, err := os.ReadDir(s.home + "/profiles")
			if err != nil {
				t.Fatal("staging directory")
			}
			for _, entry := range entries {
				if !strings.HasPrefix(entry.Name(), ".pm-") {
					t.Fatal("published before confirmation")
				}
			}
			if _, err := client.Write([]byte{ack}); err != nil {
				t.Fatal("commit acknowledgement")
			}
			reply = pmTestFrame(t, client)
		}
	}
	if reply["error"] != nil {
		if len(reply) != 1 {
			t.Fatal("error disclosed extra fields")
		}
		<-done
		return reply, nil
	}
	data, ok := reply["data"].(map[string]any)
	n, number := reply["bytes"].(float64)
	if !number || !ok || n < 0 || n > pmBackupLimit || len(reply) != 2 {
		t.Fatal("bad receipt")
	}
	body := make([]byte, int(n))
	if _, err := io.ReadFull(client, body); err != nil {
		t.Fatal("incomplete download")
	}
	<-done
	return data, body
}

func TestPairManageCommandLease(t *testing.T) {
	s := pmTestStore(t)
	client, server := net.Pipe()
	defer client.Close()
	client.SetDeadline(time.Now().Add(4 * time.Second))
	done := make(chan struct{})
	// Deliberately hold commands across header, payload and validation. Only
	// the final commit may see contention, and it must fail without waiting.
	s.commands.Lock()
	defer s.commands.Unlock()
	go func() {
		defer close(done)
		defer server.Close()
		s.serve(context.Background(), server)
	}()
	if !pmFrame(client, pmJSON{"op": "profiles.add", "args": pmJSON{"name": "test"}, "bytes": len(pmExample)}) ||
		pmTestFrame(t, client)["ready"] != true {
		t.Fatal("header waited on command lease")
	}
	if _, err := client.Write([]byte(pmExample)); err != nil || pmTestFrame(t, client)["error"] != "busy" {
		t.Fatal("busy commit neither rejected nor serialized")
	}
	<-done
	if entries, err := os.ReadDir(s.home + "/profiles"); err != nil || len(entries) != 0 {
		t.Fatal("busy commit left a file")
	}
}

func TestPairManageRecheckAfterValidation(t *testing.T) {
	s := pmTestStore(t)
	path := s.home + "/profiles/old.yaml"
	if os.WriteFile(path, []byte(pmExample), 0600) != nil {
		t.Fatal("fixture")
	}
	c, code := s.catalog(context.Background())
	if code != "" || len(c.rows) != 1 {
		t.Fatal("initial catalogue")
	}
	s.check = func(_ context.Context, _ string) error {
		if !s.commands.TryLock() {
			return errors.New("locked during validation")
		}
		defer s.commands.Unlock()
		return atomicWrite(path, []byte(pmExample+"# local edit\n"))
	}
	data, _ := pmTestCall(t, s, "profiles.write", pmJSON{"view": c.view, "id": c.rows[0].ID}, []byte(pmExample), 0)
	body, err := os.ReadFile(path)
	if err != nil || data["error"] != "stale" || string(body) != pmExample+"# local edit\n" {
		t.Fatal("local edit lost")
	}
}

func TestPairManageProfiles(t *testing.T) {
	s := pmTestStore(t)
	call := func(op string, args pmJSON, b []byte) (pmJSON, []byte) {
		t.Helper()
		data, body := pmTestCall(t, s, "profiles."+op, args, b, 0)
		if data["error"] != nil {
			t.Fatalf("unexpected failure: %s", op)
		}
		return data, body
	}
	target := func(name string, active bool) pmJSON {
		t.Helper()
		data, _ := call("list", pmJSON{}, nil)
		rows := data["rows"].([]any)
		if len(data) != 4 || data["idle"] != true || data["total"] != float64(1) || len(rows) != 1 {
			t.Fatal("bad page")
		}
		row := rows[0].(map[string]any)
		if len(row) != 9 || row["name"] != name || row["active"] != active || row["subscription"] != false {
			t.Fatal("bad profile row")
		}
		return pmJSON{"view": data["view"], "id": row["id"]}
	}
	s.idle = func() bool { return false }
	call("add", pmJSON{"name": "家庭代理"}, []byte(pmExample))
	entries, err := os.ReadDir(s.home + "/profiles")
	if err != nil || len(entries) != 1 || entries[0].Name() != pmFilename("家庭代理") ||
		strings.IndexFunc(entries[0].Name(), func(r rune) bool { return r > 127 }) >= 0 {
		t.Fatal("non-ASCII or extra files")
	}
	s.idle = func() bool { return true }
	p := target("家庭代理", false)
	_, b := call("read", p, nil)
	if string(b) != pmExample {
		t.Fatal("lost original YAML")
	}
	call("write", p, []byte(pmExample+"# revision\n"))
	if stale, _ := pmTestCall(t, s, "profiles.delete", p, nil, 0); stale["error"] != "stale" {
		t.Fatal("stale mutation")
	}
	p = target("家庭代理", false)
	p["name"], p["minutes"] = "配置二", 0
	call("properties", p, nil)
	p = target("配置二", false)
	call("select", p, nil)
	p = target("配置二", true)
	if denied, _ := pmTestCall(t, s, "profiles.delete", p, nil, 0); denied["error"] != "local" {
		t.Fatal("deleted selected profile")
	}
	if s.activate(context.Background(), "") != nil {
		t.Fatal("deselect")
	}
	call("delete", target("配置二", false), nil)
	page, _ := call("list", pmJSON{}, nil)
	if page["total"] != float64(0) || page["rows"] == nil {
		t.Fatal("empty page must contain an array")
	}
}

func TestPairManageRestoreConfirmation(t *testing.T) {
	src, dst := pmTestStore(t), pmTestStore(t)
	for range 2 {
		if data, _ := pmTestCall(t, src, "profiles.add", pmJSON{"name": "示例"}, []byte(pmExample), 0); data["error"] != nil {
			t.Fatal("add with collision")
		}
	}
	c, code := src.catalog(context.Background())
	if code != "" || len(c.rows) != 2 {
		t.Fatal("lost duplicate")
	}
	_, archive := pmTestCall(t, src, "profiles.backup", pmJSON{
		"view": c.view, "ids": []string{c.rows[1].ID, c.rows[0].ID}, "resources": true,
	}, nil, 0)
	items, code := pmRestore(archive)
	if code != "" || len(items) != 2 || items[0].name != c.rows[1].label() || string(items[1].raw) != pmExample {
		t.Fatal("archive order or encoding")
	}
	if _, code := pmRestore(append(archive, 0)); code == "" {
		t.Fatal("accepted trailing bytes")
	}
	empty, _ := dst.catalog(context.Background())
	args := pmJSON{"view": empty.view}
	rejected, _ := pmTestCall(t, dst, "profiles.restore", args, archive, 0)
	files, err := os.ReadDir(dst.home + "/profiles")
	if rejected["error"] != "denied" || err != nil || len(files) != 0 {
		t.Fatal("unconfirmed restore left files")
	}
	accepted, _ := pmTestCall(t, dst, "profiles.restore", args, archive, 1)
	files, err = os.ReadDir(dst.home + "/profiles")
	if accepted["count"] != float64(2) || len(accepted) != 1 || err != nil || len(files) != 2 {
		t.Fatal("missing commit receipt")
	}
}

func TestPairManageRejectInputs(t *testing.T) {
	for _, text := range []string{
		`{"op":"profiles.add","args":{"name":"../a"},"bytes":1}`,
		`{"op":"profiles.add","args":{"name":"a","name":"b"},"bytes":1}`,
		`{"op":"profiles.list","args":{},"bytes":null}`,
		`{"op":"profiles.list","args":{"id":1},"bytes":0}`,
		`{"op":"profiles.add","args":{"name":"a"},"bytes":10485761}`,
		`{"op":"profiles.add","args":{"name":"a"},"bytes":1.5}`,
		`{"op":"profiles.add","args":{"name":"a"},"bytes":1,"bytes":1}`,
		`{"op":"profiles.add","args":{"name":"a"},"bytes":1,"exec":"x"}`,
		`{"op":"settings.install","args":{},"bytes":6}`,
		`{"op":"profiles.subscribe","args":{},"bytes":6}`,
	} {
		var b bytes.Buffer
		binary.Write(&b, binary.BigEndian, uint32(len(text)))
		b.WriteString(text)
		if _, code := pmReadRequest(&b); code == "" {
			t.Fatal("accepted invalid or unsupported request")
		}
	}
	for i, fragment := range []string{
		"---\nmode: rule", "rules: []", "script: {code: x}", "listeners: []",
		"proxy-providers: {a: {type: file, path: /etc/kakushi/devices/example}}",
		"proxy-providers: {ws-opts: {type: http, url: https://example.org, path: /other}}",
		"rule-providers: {a: {type: http, url: https://example.org, path: ../devices/example}}",
		"proxies: [{name: a, type: http, client_certificate: /etc/kakushi/devices/example}]",
		"proxies: [{name: a, type: ss, plugin: example}]",
		"proxies: [{name: a, type: exec, command: x}]", "hosts: {a: !unsafe value}",
		"hosts: {a: &a x, b: *a}", "external-controller: 0.0.0.0:1", "dns: {listen: ':53'}",
		"proxies: [{name: a, type: ssh, private-key: relative}]",
	} {
		if pmYAML([]byte(pmExample + fragment + "\n")) {
			t.Fatalf("accepted unsafe YAML case %d", i)
		}
	}
	if !pmYAML([]byte("proxies: [{name: A, type: http, server: example.org, port: 443}]\n"+pmExample)) ||
		pmEditorText(bytes.Repeat([]byte("\r\n"), 32768)) {
		t.Fatal("YAML or editor boundaries")
	}
}

func TestPairManagePathBoundary(t *testing.T) {
	s := pmTestStore(t)
	outside := filepath.Join(s.home, "outside")
	if os.WriteFile(outside, []byte(pmExample), 0600) != nil ||
		os.Symlink(outside, s.home+"/profiles/link.yaml") != nil ||
		os.Link(outside, s.home+"/profiles/hard.yaml") != nil {
		t.Fatal("fixture links")
	}
	c, code := s.catalog(context.Background())
	if code != "" || len(c.rows) != 0 {
		t.Fatal("link exposed")
	}
	s.check = func(context.Context, string) error { return errors.New("private diagnostic") }
	data, _ := pmTestCall(t, s, "profiles.add", pmJSON{"name": "link"}, []byte(pmExample), 0)
	entries, err := os.ReadDir(s.home + "/profiles")
	if data["error"] != "invalid" || len(data) != 1 || err != nil || len(entries) != 2 {
		t.Fatal("failed validation exposed diagnostic or retained files")
	}
}
