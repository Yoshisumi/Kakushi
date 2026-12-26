package main

import (
	"net/url"
	"strconv"
	"strings"
	"unicode/utf8"
)

type panelProbe struct {
	kind string // node, group, or provider
	name string
}

func probeName(raw string) string {
	name, err := url.PathUnescape(raw)
	if err != nil || !utf8.ValidString(name) || name == "." || name == ".." || strings.ContainsAny(name, "\x00\r\n") {
		return ""
	}
	return name
}

func parsePanelProbe(escaped string) panelProbe {
	p := strings.SplitN(escaped, "/", 7)
	if p[0] != "" {
		return panelProbe{}
	}
	switch {
	case len(p) == 4 && (p[1] == "group" || p[1] == "proxies") && p[3] == "delay":
		if name := probeName(p[2]); name != "" {
			if p[1] == "group" {
				return panelProbe{"group", name}
			}
			return panelProbe{"node", name}
		}
	case (len(p) == 5 || len(p) == 6) && p[1] == "providers" && p[2] == "proxies" &&
		p[len(p)-1] == "healthcheck" && probeName(p[3]) != "":
		if len(p) == 5 {
			return panelProbe{"provider", ""}
		}
		if name := probeName(p[4]); name != "" {
			return panelProbe{"node", name}
		}
	}
	return panelProbe{}
}

func (p panelProbe) query(raw string) (string, bool) {
	// Whole-provider checks use only the health check configured in Concord.
	if p.kind == "provider" {
		return "", raw == ""
	}
	q, err := url.ParseQuery(raw)
	if err != nil || len(q) != 2 || len(q["timeout"]) != 1 || len(q["url"]) != 1 {
		return "", false
	}
	ms, err := strconv.ParseUint(q.Get("timeout"), 10, 15) // Concord parses i16.
	if err != nil || ms == 0 {
		return "", false
	}
	// Match exact endpoints, not just hostnames. Do not let the dashboard
	// direct a router-side probe to arbitrary ports, paths or LAN services.
	target := q.Get("url")
	if !strings.HasPrefix(target, "https://") && !strings.HasPrefix(target, "http://") {
		return "", false
	}
	_, endpoint, _ := strings.Cut(target, "://")
	switch endpoint {
	case "www.gstatic.com/generate_204", "www.google.com/generate_204", "ipv6.google.com/generate_204",
		"connectivitycheck.gstatic.com/generate_204", "cp.cloudflare.com/generate_204",
		"www.cloudflare.com/favicon.ico", "www.msftconnecttest.com/connecttest.txt",
		"connect.rom.miui.com/generate_204", "connectivitycheck.platform.hicloud.com/generate_204":
		return q.Encode(), true
	}
	return "", false
}
