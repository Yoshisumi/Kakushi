package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"os"
	"strings"
	"testing"
)

func TestFullControllerBoundary(t *testing.T) {
	key := randomKey()
	valid := "external-controller: " + controller + "\nsecret: \"" + key + "\"\n"
	if got, err := fullSecret([]byte(valid)); err != nil || got != key {
		t.Fatal("refused fixed private controller")
	}
	legacy := []byte(strings.Replace(valid, controller, "127.0.0.1:19090", 1))
	if got, err := readControllerSecret(legacy, true); err != nil || got != key {
		t.Fatal("failed to inherit previous controller credential")
	}
	if _, err := fullSecret(legacy); err == nil {
		t.Fatal("accepted old controller for live requests")
	}
	for _, text := range []string{
		"", "secret: " + key, "external-controller: " + controller,
		strings.Replace(valid, controller, "0.0.0.0:9090", 1),
		strings.Replace(valid, controller, "0.0.0.0:19090", 1),
		strings.Replace(valid, key, "", 1),
		strings.Replace(valid, key, `line\nbreak`, 1),
		valid + "Secret: null\n",
		valid + "external_controller: ':9090'\n",
		valid + "external-controller-tls: ':443'\n",
		valid + "external-controller-pipe: pipe\n",
		valid + "<<: {secret: null}\n",
		valid + "---\nmode: direct\n",
	} {
		if _, err := fullSecret([]byte(text)); err == nil || strings.Contains(err.Error(), key) {
			t.Fatal("accepted ambiguous controller or exposed configuration")
		}
		if _, err := readControllerSecret([]byte(text), true); err == nil {
			t.Fatal("accepted ambiguous controller during migration")
		}
	}
	dir := t.TempDir()
	if atomicWrite(dir+"/config.yaml", []byte(valid)) != nil || os.Symlink(dir+"/config.yaml", dir+"/link") != nil {
		t.Fatal("cannot create fixture")
	}
	if _, _, err := readFullConfig(dir + "/link"); err == nil {
		t.Fatal("followed config symlink")
	}
}

func TestFullHotReload(t *testing.T) {
	key := randomKey()
	header := "external-controller: " + controller + "\nsecret: \"" + key + "\"\n"
	old := []byte(header + "mode: rule\n")
	next := []byte(header + "mode: global\n")
	for _, tc := range []struct {
		name string
		puts int
	}{
		{"commit", 1}, {"reject", 1}, {"changed-secret", 0}, {"wrong-controller", 0},
		{"lost-ack", 2}, {"probe-failure", 2}, {"lost-child", 2}, {"missing-write", 2},
	} {
		t.Run(tc.name, func(t *testing.T) {
			path := t.TempDir() + "/config.yaml"
			if err := atomicWrite(path, old); err != nil {
				t.Fatal(err)
			}
			candidate := next
			switch tc.name {
			case "changed-secret":
				candidate = bytes.Replace(next, []byte(key), []byte(randomKey()), 1)
			case "wrong-controller":
				candidate = bytes.Replace(next, []byte(controller), []byte("0.0.0.0:9090"), 1)
			}
			puts := 0
			call := func(method, route string, body []byte) int {
				if tc.puts == 0 {
					t.Fatal("contacted controller before validating candidate")
				}
				if method == "GET" && route == "/version" {
					if tc.name == "probe-failure" && puts == 1 {
						return 0
					}
					return http.StatusOK
				}
				puts++
				want := next
				if puts == 2 {
					want = old
				}
				var src map[string]string
				if method != "PUT" || route != "/configs" || json.Unmarshal(body, &src) != nil ||
					len(src) != 1 || src["payload"] != string(want) {
					t.Fatal("unexpected Concord replacement request")
				}
				if tc.name == "reject" {
					return http.StatusBadRequest
				}
				if tc.name == "lost-child" && puts == 2 {
					return 0
				}
				if tc.name != "missing-write" {
					if err := atomicWrite(path, want); err != nil {
						t.Fatal(err)
					}
				}
				if (tc.name == "lost-ack" || tc.name == "lost-child") && puts == 1 {
					return 0
				}
				return http.StatusNoContent
			}
			err := reloadFull(path, old, candidate, key, call)
			if (err == nil) != (tc.name == "commit") || errors.Is(err, errRollback) != (tc.name == "lost-child") ||
				puts != tc.puts || err != nil && strings.Contains(err.Error(), key) {
				t.Fatal("incorrect reload result")
			}
			want := old
			if err == nil {
				want = next
			}
			if st, err := os.Stat(path); err != nil || st.Mode().Perm() != 0600 || !workingMatches(path, want) {
				t.Fatal("incorrect startup profile or permissions")
			}
		})
	}
}

func TestFullAPIBoundary(t *testing.T) {
	const valid = `{"method":"POST","path":"/upgrade/ui","query":"","body":""}`
	var out bytes.Buffer
	calls, updates := 0, 0
	status := http.StatusUnauthorized
	call := func(method, path string, body []byte) int {
		calls++
		if method != "POST" || path != "/upgrade/ui" || len(body) != 0 {
			t.Fatal("unexpected API request")
		}
		return status
	}
	update := func(_ context.Context, file, digest string) error {
		updates++
		if file != "" || digest != "" {
			t.Fatal("untrusted installer arguments")
		}
		return nil
	}
	run := func(s string) error {
		return fullAPI(context.Background(), strings.NewReader(s), &out, call, update)
	}
	for _, input := range []string{
		`{"method":"PUT","path":"/configs"}`, `{"method":"GET","path":"/version"}`,
		`{"method":"POST","path":"/upgrade/ui?token="}`, `{"method":"POST","path":"//other"}`,
		`{"method":"POST","path":"/upgrade/ui","body":"{}"}`,
		`{"method":"POST","path":"/upgrade/ui","query":"a=1"}`,
		valid + `{}`, valid + strings.Repeat(" ", 4096),
	} {
		if run(input) == nil || calls != 0 {
			t.Fatal("accepted arbitrary controller request")
		}
	}
	if run(valid) == nil || updates != 0 || out.Len() != 0 {
		t.Fatal("unverified controller triggered update")
	}
	status = http.StatusNotImplemented
	if run(valid) != nil || calls != 2 || updates != 1 || out.String() != "{\"success\":true}\n" {
		t.Fatal("dashboard update did not use local installer")
	}
}
