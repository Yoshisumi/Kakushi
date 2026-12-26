package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"maps"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

const groupTestQuery = "timeout=5000&url=https%3A%2F%2Fwww.gstatic.com%2Fgenerate_204"

func requestGroupDelay(ctx context.Context, upstream *httptest.Server, secret, group string) *httptest.ResponseRecorder {
	key := randomKey()
	h := panelHandler(testPanelHost, key, secret, upstream.Listener.Addr().String())
	r := panelRequest("GET", "/group/"+url.PathEscape(group)+"/delay?"+groupTestQuery, key)
	r.Header.Set("Cookie", "client=1")
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r.WithContext(ctx))
	return w
}

func TestPanelGroupDelayKeepsSelection(t *testing.T) {
	const group, node = "组 A/测试", "节点 B/#?%2F"
	secret := randomKey()
	var calls atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "GET" || r.Header.Get("Authorization") != "Bearer "+secret ||
			r.Header.Get("Origin") != "" || r.Header.Get("Cookie") != "" {
			t.Error("invalid controller request or forwarded client headers")
		}
		switch r.URL.RequestURI() {
		case "/providers/proxies":
			io.WriteString(w, `{"providers":{"default":{"proxies":[{"name":"子组"}]}}}`)
		case "/group/" + url.PathEscape(group):
			io.WriteString(w, `{"fixed":"子组","now":"子组","all":["节点 B/#?%2F","子组","失败","节点 B/#?%2F"]}`)
		case "/proxies/" + url.PathEscape(node) + "/delay?" + groupTestQuery:
			calls.Add(1)
			io.WriteString(w, `{"delay":12}`)
		case "/proxies/" + url.PathEscape("子组") + "/delay?" + groupTestQuery:
			io.WriteString(w, `{"delay":34}`)
		case "/proxies/" + url.PathEscape("失败") + "/delay?" + groupTestQuery:
			http.Error(w, "unavailable", 503)
		default:
			t.Error("unexpected route: group delay, selection changes and retries are forbidden")
			w.WriteHeader(500)
		}
	}))
	defer upstream.Close()
	w := requestGroupDelay(t.Context(), upstream, secret, group)
	var got map[string]int
	if w.Code != 200 || !strings.HasPrefix(w.Header().Get("Content-Type"), "application/json") ||
		json.Unmarshal(w.Body.Bytes(), &got) != nil || !maps.Equal(got, map[string]int{node: 12, "子组": 34}) || calls.Load() != 1 {
		t.Errorf("unexpected result: status %d, delays %v, calls %d", w.Code, got, calls.Load())
	}
}

func TestPanelGroupDelayProviderMembers(t *testing.T) {
	secret := randomKey()
	var catalogs atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "GET" || r.Header.Get("Authorization") != "Bearer "+secret {
			t.Error("unauthenticated or non-GET request")
		}
		switch r.URL.RequestURI() {
		case "/group/g":
			io.WriteString(w, `{"all":["a/b","b","shared","stale"]}`)
		case "/proxies/stale/delay?" + groupTestQuery:
			w.WriteHeader(404)
		case "/providers/proxies":
			catalogs.Add(1)
			io.WriteString(w, `{"providers":{
				"default":{"proxies":[{"name":"stale"}]},
				"p/q":{"proxies":[{"name":"a/b"},{"name":"shared"},{"name":"outside"}]},
				"other":{"proxies":[{"name":"b"},{"name":"shared"}]}
			}}`)
		case "/providers/proxies/p%2Fq/a%2Fb/healthcheck?" + groupTestQuery,
			"/providers/proxies/other/b/healthcheck?" + groupTestQuery:
			io.WriteString(w, `{"delay":15}`)
		default:
			t.Error("unexpected request, ambiguous member or provider-wide check")
			w.WriteHeader(500)
		}
	}))
	defer upstream.Close()
	w := requestGroupDelay(t.Context(), upstream, secret, "g")
	var got map[string]int
	if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &got) != nil ||
		!maps.Equal(got, map[string]int{"a/b": 15, "b": 15}) || catalogs.Load() != 1 {
		t.Errorf("status %d, delays %v, provider listings %d", w.Code, got, catalogs.Load())
	}
}

func TestPanelGroupDelayErrors(t *testing.T) {
	const one = `{"all":["n"]}`
	for _, tc := range []struct {
		name         string
		status       int
		group, probe string
		want         int
	}{
		{"unknown", 404, "private", "", 404},
		{"auth", 401, "private", "", 502},
		{"redirect", 302, one, "", 502},
		{"malformed", 200, `{"all":null}`, "", 502},
		{"oversized", 200, one + strings.Repeat(" ", panelGroupBodyLimit), "", 502},
		{"too many", 200, `{"all":[` + strings.Repeat(`"n",`, panelGroupMemberLimit) + `"n"]}`, "", 502},
		{"empty", 200, `{"all":[]}`, "", 504},
		{"invalid names", 200, `{"all":["",".","..","\n"]}`, "", 504},
		{"nonpositive", 200, one, `{"delay":-1}`, 504},
		{"zero", 200, one, `{"delay":0}`, 504},
		{"trailing data", 200, one, `{"delay":7}{}`, 504},
		{"oversized probe", 200, one, `{"delay":7}` + strings.Repeat(" ", panelProbeBodyLimit), 504},
	} {
		t.Run(tc.name, func(t *testing.T) {
			upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				switch r.URL.Path {
				case "/providers/proxies":
					io.WriteString(w, `{"providers":{}}`)
				case "/group/g":
					w.Header().Set("Location", "/forbidden")
					w.WriteHeader(tc.status)
					io.WriteString(w, tc.group)
				case "/proxies/n/delay":
					if tc.probe == "" {
						t.Error("invalid group triggered a probe")
					}
					io.WriteString(w, tc.probe)
				default:
					t.Error("unexpected request or followed redirect")
					w.WriteHeader(500)
				}
			}))
			defer upstream.Close()
			w := requestGroupDelay(t.Context(), upstream, randomKey(), "g")
			var result struct{ Message string }
			if w.Code != tc.want || json.Unmarshal(w.Body.Bytes(), &result) != nil ||
				result.Message == "" || strings.Contains(w.Body.String(), "private") {
				t.Errorf("unexpected error response, got status %d, want %d", w.Code, tc.want)
			}
		})
	}
}

func TestPanelGroupDelayCancellation(t *testing.T) {
	var members []string
	for i := range 3 * panelGroupConcurrency {
		members = append(members, fmt.Sprintf("n%d", i))
	}
	started := make(chan struct{}, len(members))
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/providers/proxies" {
			io.WriteString(w, `{"providers":{}}`)
			return
		}
		if r.URL.Path == "/group/g" {
			json.NewEncoder(w).Encode(map[string][]string{"all": members})
			return
		}
		started <- struct{}{}
		select {
		case <-r.Context().Done():
		case <-time.After(5 * time.Second):
			t.Error("probe was not canceled")
		}
	}))
	defer func() {
		upstream.Close()
		if len(started) != 0 {
			t.Error("extra probes started while workers were blocked or after cancellation")
		}
	}()
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	done := make(chan struct{})
	go func() {
		defer close(done)
		requestGroupDelay(ctx, upstream, randomKey(), "g")
	}()
	deadline := time.After(3 * time.Second)
	for range panelGroupConcurrency {
		select {
		case <-started:
		case <-deadline:
			t.Fatal("workers did not start")
		}
	}
	cancel()
	select {
	case <-done:
	case <-deadline:
		t.Fatal("handler did not stop after cancellation")
	}
}
