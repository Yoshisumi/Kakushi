package main

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"reflect"
	"testing"

	"go.etcd.io/bbolt"
)

func legacyCache(t *testing.T, entries map[string]string) string {
	t.Helper()
	dir := t.TempDir()
	db, err := bbolt.Open(filepath.Join(dir, "cache.db"), 0600, nil)
	if err != nil {
		t.Fatal("could not create legacy store")
	}
	err = db.Update(func(tx *bbolt.Tx) error {
		selected, err := tx.CreateBucket([]byte("selected"))
		if err != nil {
			return err
		}
		for k, v := range entries {
			if err := selected.Put([]byte(k), []byte(v)); err != nil {
				return err
			}
		}
		return nil
	})
	if db.Close() != nil || err != nil {
		t.Fatal("cannot stage legacy choices")
	}
	return dir
}

func TestLegacyMigrationReadOnly(t *testing.T) {
	dir := legacyCache(t, map[string]string{"GLOBAL": "Pick", "Pick": "retired", "gone": "retired", "001": "zero"})
	cache := filepath.Join(dir, "cache.db")
	before, err := os.ReadFile(cache)
	if err != nil {
		t.Fatal(err)
	}
	source := filepath.Join(dir, "config.yaml")
	if err := os.WriteFile(source, []byte(`base: &old {type: select, proxies: [DIRECT]}
groups: &groups [{<<: *old, name: Pick, hidden: true}, {<<: *old, name: 001}]
proxy-groups: *groups
rules: ['MATCH,Pick']
`), 0600); err != nil {
		t.Fatal(err)
	}
	got := run(command{Action: "cachedSelections", Directory: dir})
	want := map[string]string{"GLOBAL": "Pick", "Pick": "retired", "001": "zero"}
	if !reflect.DeepEqual(got["selections"], want) {
		t.Fatal("migration discarded an active choice or retained a deleted group")
	}
	after, err := os.ReadFile(cache)
	if err != nil || !bytes.Equal(before, after) {
		t.Fatal("legacy database changed")
	}
}

func TestLegacyMigrationRejectsAmbiguity(t *testing.T) {
	dir := legacyCache(t, map[string]string{"group": "old"})
	cmd := command{Action: "cachedSelections", Directory: dir}
	for _, tc := range []struct{ text, code string }{
		{"proxy-groups: [null]", "profile"},
		{"proxy-groups: [{name: group}, {name: group}]", "profile"},
		{"proxy-groups: []\n---\nrules: []", "profile"},
		{"-----BEGIN AGE ENCRYPTED FILE-----\n", "concord_encrypted"},
		{"age-encryption.org/v1\n", "concord_encrypted"},
	} {
		if err := os.WriteFile(filepath.Join(dir, "config.yaml"), []byte(tc.text), 0600); err != nil {
			t.Fatal(err)
		}
		if got := run(cmd); got["error"] != tc.code || got["selections"] != nil {
			t.Errorf("ambiguous or unreadable groups must not clear legacy choices (want %s)", tc.code)
		}
	}
}

func TestLegacyMigrationSkipsNewAndRefusesBrokenCaches(t *testing.T) {
	dir := t.TempDir()
	if !reflect.DeepEqual(cachedSelections(dir)["selections"], map[string]string{}) {
		t.Fatal("unexpected initial choices")
	}
	cache := filepath.Join(dir, "cache.db")
	if _, err := os.Stat(cache); !os.IsNotExist(err) {
		t.Fatal("created a database for a new profile")
	}
	if os.Symlink(filepath.Join(legacyCache(t, map[string]string{"example": "node"}), "cache.db"), cache) != nil ||
		cachedSelections(dir)["error"] != "selection" {
		t.Fatal("followed a foreign database link")
	}
	for _, e := range []map[string]string{{"g": ""}, {"g": "\xff"}, {"g": string(bytes.Repeat([]byte("a"), 256<<10))}} {
		if cachedSelections(legacyCache(t, e))["error"] != "selection" {
			t.Error("accepted corrupt or oversized legacy selection")
		}
	}
}

func TestOfflineBridgeDoesNotHandleEngineCommands(t *testing.T) {
	for _, action := range []string{"load", "attach", "startupDns", "identity", "network", "status", "select", "beginProbe", "inspect", ""} {
		payload, _ := json.Marshal(command{Action: action})
		if exchangeJSON(payload) != `{"error":"request"}` {
			t.Fatal("unexpected bridge command accepted")
		}
	}
	if exchangeJSON([]byte("{")) != `{"error":"request"}` {
		t.Fatal("non-JSON command accepted")
	}
}
