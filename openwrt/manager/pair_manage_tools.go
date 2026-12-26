// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"context"
	"encoding/json"
	"io"
	"os"
	"regexp"
	"strings"
	"syscall"
	"time"
)

func pmTools(ctx context.Context, op string) (pmJSON, string) {
	if op == "tools.geo" {
		rows := []pmJSON{}
		for _, name := range []string{"GeoSite.dat", "Country.mmdb", "ASN.mmdb"} {
			item := pmJSON{"name": name}
			path := fullHome + "/" + name
			if name == "Country.mmdb" && pmDirect(fullHome+"/geoip.metadb") {
				path = fullHome + "/geoip.metadb"
			}
			if info, err := os.Lstat(path); err == nil && pmRegular(info) && pmDirect(path) {
				item["bytes"], item["modified"] = info.Size(), info.ModTime().UnixMilli()
				item["cached"], item["global"] = true, true
			}
			rows = append(rows, item)
		}
		return pmJSON{"rows": rows}, ""
	}
	r := pcCurrent()
	if r.pid == 0 && r.started == "" {
		if op == "tools.overview" {
			return pmJSON{"running": false}, ""
		}
		return nil, "offline"
	}
	if r.started == "" || !ownsController(r.pid) {
		return nil, "busy"
	}
	data := pmJSON{"view": pcRef("tools", r.started, r.pidFile, r.runningConfig)}
	switch op {
	case "tools.logs":
		data["rows"] = pmLogs()
	case "tools.overview":
		c, err := pcConnect(r)
		if err != nil {
			return nil, "stale"
		}
		defer c.client.CloseIdleConnections()
		data["running"] = true
		if st, err := os.Lstat(runDir + "/started.flag"); err == nil {
			data["uptime"] = max(0, time.Since(st.ModTime()).Milliseconds())
		}
		var totals struct {
			UploadTotal, DownloadTotal, Memory int64
			Connections                        []struct{}
		}
		if c.pcGet(ctx, "/connections", 4<<20, &totals) == nil {
			data["up"], data["down"] = max(0, totals.UploadTotal), max(0, totals.DownloadTotal)
			data["connections"] = len(totals.Connections)
			if totals.Memory > 0 {
				data["rss"] = totals.Memory
			}
		}
		// renderRuntime writes a JSON subset of YAML. Only counts leave
		// this process, never connection metadata or provider identifiers.
		var config struct {
			Rules []string
			Proxy map[string]struct{} `json:"proxy-providers"`
			Rule  map[string]struct{} `json:"rule-providers"`
		}
		if json.Unmarshal(c.raw, &config) == nil {
			data["rules"], data["providers"] = len(config.Rules), len(config.Proxy)+len(config.Rule)
		}
		data["upRate"], data["downRate"] = pcTraffic(ctx, c)
	default:
		return nil, "local"
	}
	if pcCurrent() != r {
		return nil, "stale"
	}
	return data, ""
}

// core.sh writes a fixed vocabulary. Reject every other line, including
// partially written entries, even if a local administrator changed logging.
var pmLogLine = regexp.MustCompile(`^\[([0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2})\] (core|DNS|TUN|listener|provider|geo data) (warning|timeout|refused|address in use|unreachable|failed)$`)

func pmLogs() []pmJSON {
	const path = "/var/log/kakushi/core.log"
	const limit = 64 << 10
	rows := []pmJSON{}
	f, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return rows
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil || !pmRegular(st) {
		return rows
	}
	b, err := io.ReadAll(io.NewSectionReader(f, max(0, st.Size()-limit), limit))
	if err != nil {
		return rows
	}
	lines := strings.Split(string(b), "\n")
	for i := len(lines) - 2; i >= 0 && len(rows) < 512; i-- {
		m := pmLogLine.FindStringSubmatch(lines[i])
		if m == nil {
			continue
		}
		if stamp, err := time.ParseInLocation(time.DateTime, m[1], time.Local); err == nil {
			rows = append(rows, pmJSON{"time": stamp.UnixMilli(), "level": "warning", "text": m[2] + ": " + m[3]})
		}
	}
	return rows
}
