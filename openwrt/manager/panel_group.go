package main

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	panelGroupConcurrency  = 10 // Concord's GROUP_DELAY_CONCURRENCY
	panelGroupMemberLimit  = 2048
	panelGroupBodyLimit    = 256 << 10
	panelProviderBodyLimit = 16 << 20
	panelProbeBodyLimit    = 4 << 10
)

type panelGroupController struct {
	backend, secret string
	client          *http.Client
}

func (c panelGroupController) get(ctx context.Context, path string, timeout time.Duration, limit int64, dst any) int {
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, "http://"+c.backend+path, nil)
	if err != nil || c.secret == "" {
		return http.StatusBadGateway
	}
	req.Header.Set("Authorization", "Bearer "+c.secret)
	resp, err := c.client.Do(req)
	if err != nil {
		if ctx.Err() != nil {
			return http.StatusGatewayTimeout
		}
		return http.StatusBadGateway
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusNotFound || resp.StatusCode == http.StatusGatewayTimeout {
		return resp.StatusCode
	}
	if resp.StatusCode != http.StatusOK || resp.ContentLength > limit {
		return http.StatusBadGateway
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, limit+1))
	if ctx.Err() != nil {
		return http.StatusGatewayTimeout
	}
	if err != nil || int64(len(body)) > limit || json.Unmarshal(body, dst) != nil {
		return http.StatusBadGateway
	}
	return http.StatusOK
}

func panelGroupSegment(name string) bool {
	return name != "" && len(name) <= 1024 && name != "." && name != ".." && !strings.ContainsAny(name, "\x00\r\n")
}

// The group lists names only. Never guess between providers sharing a name.
func (c panelGroupController) providers(ctx context.Context, members map[string]bool) map[string]string {
	var catalog struct {
		Providers map[string]struct {
			Proxies []struct{ Name string }
		}
	}
	if c.get(ctx, "/providers/proxies", 3*time.Second, panelProviderBodyLimit, &catalog) != http.StatusOK || catalog.Providers == nil {
		return nil
	}
	index := make(map[string]string)
	for provider, entry := range catalog.Providers {
		for _, node := range entry.Proxies {
			if !members[node.Name] {
				continue
			}
			if prev, ok := index[node.Name]; !panelGroupSegment(provider) || (ok && prev != provider) {
				index[node.Name] = ""
			} else {
				index[node.Name] = provider
			}
		}
	}
	return index
}

func (c panelGroupController) probe(ctx context.Context, node, provider, query string, timeout time.Duration) int {
	var result struct{ Delay int }
	escaped := url.PathEscape(node)
	path := "/proxies/" + escaped + "/delay?" + query
	if provider != "" && provider != "default" {
		path = "/providers/proxies/" + url.PathEscape(provider) + "/" + escaped + "/healthcheck?" + query
	}
	if c.get(ctx, path, timeout, panelProbeBodyLimit, &result) != http.StatusOK {
		return 0
	}
	return result.Delay
}

// Concord clears a group's fixed choice before a group delay test. Read the
// group once and probe its immediate members without writing any selection.
func (c panelGroupController) panelGroupDelay(w http.ResponseWriter, r *http.Request, name, query string) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	fail := func(status int, message string) {
		w.WriteHeader(status)
		json.NewEncoder(w).Encode(map[string]string{"message": message})
	}
	ctx := r.Context()
	var group struct{ All []string }
	status := c.get(ctx, "/group/"+url.PathEscape(name), 3*time.Second, panelGroupBodyLimit, &group)
	if status == http.StatusNotFound {
		fail(status, "Resource not found")
		return
	}
	if status == http.StatusGatewayTimeout {
		fail(status, "Timeout")
		return
	}
	if status != http.StatusOK || group.All == nil || len(group.All) > panelGroupMemberLimit {
		fail(http.StatusBadGateway, "Invalid group response")
		return
	}

	members := make(map[string]bool)
	for _, node := range group.All {
		if panelGroupSegment(node) {
			members[node] = true
		}
	}
	if len(members) == 0 {
		fail(http.StatusGatewayTimeout, "Empty group")
		return
	}
	// A global lookup can succeed on a different provider's namesake.
	// Resolve the catalogue first; never use a 404 as a disambiguator.
	providers := c.providers(ctx, members)
	if providers == nil {
		fail(http.StatusBadGateway, "Invalid provider response")
		return
	}
	jobs := make(chan string, len(members))
	for node := range members {
		if provider, exists := providers[node]; !exists || provider != "" {
			jobs <- node
		}
	}
	close(jobs)
	if len(jobs) == 0 {
		fail(http.StatusConflict, "Ambiguous provider members")
		return
	}

	params, _ := url.ParseQuery(query)
	ms, _ := strconv.Atoi(params.Get("timeout"))
	timeout := time.Duration(ms)*time.Millisecond + 2*time.Second
	delays := make(map[string]int)
	var mu sync.Mutex
	var wg sync.WaitGroup
	for range min(len(members), panelGroupConcurrency) {
		wg.Go(func() {
			for node := range jobs {
				if ctx.Err() != nil {
					return
				}
				if delay := c.probe(ctx, node, providers[node], query, timeout); delay > 0 {
					mu.Lock()
					delays[node] = delay
					mu.Unlock()
				}
			}
		})
	}
	wg.Wait()
	if len(delays) == 0 {
		fail(http.StatusGatewayTimeout, "get delay: all proxies timeout")
		return
	}
	json.NewEncoder(w).Encode(delays)
}
