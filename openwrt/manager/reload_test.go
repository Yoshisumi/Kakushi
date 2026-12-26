package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"testing"
)

func TestSupervisorReloadStopped(t *testing.T) {
	m := &manager{}
	if m.reload() == nil || m.engine != nil {
		t.Fatal("reload should not start a stopped child")
	}
}

func TestSupervisorReloadPublishFailure(t *testing.T) {
	path := t.TempDir() + "/config.yaml"
	old, next := []byte("mode: rule\n"), []byte("mode: global\n")
	if err := atomicWrite(path, old); err != nil {
		t.Fatal(err)
	}
	puts, publishes := 0, 0
	call := func(method, route string, body []byte) int {
		var source struct{ Payload string }
		if method != "PUT" || route != "/configs" || json.Unmarshal(body, &source) != nil {
			t.Fatal("unexpected replacement")
		}
		puts++
		if err := atomicWrite(path, []byte(source.Payload)); err != nil {
			t.Fatal(err)
		}
		return http.StatusNoContent
	}
	err := exchangeProfile(path, old, next, call, func() bool { return true }, func() error {
		publishes++
		if !workingMatches(path, next) {
			t.Fatal("published before commit")
		}
		return errors.New("simulated full filesystem")
	})
	if err == nil || errors.Is(err, errRollback) || puts != 2 || publishes != 1 || !workingMatches(path, old) {
		t.Fatal("did not restore previous runtime")
	}
}
