package main

import (
	"context"
	"crypto/tls"
	"encoding/hex"
	"errors"
	"net"
	"net/netip"
	"regexp"
	"strconv"
	"strings"
	"syscall"
	"time"
)

var (
	errPairWireTarget = errors.New("配对地址无效或不可达")
	pairWireLabel     = regexp.MustCompile(`^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$`)
	pairWirePath      = regexp.MustCompile(`^/[a-zA-Z0-9._~/-]*$`)
)

type pairWireTarget struct {
	scheme, authority, host, port, path string
}

func pairWireAuthority(authority string) (string, string, bool) {
	if authority == "" || len(authority) > 512 || strings.Contains(authority, "%") {
		return "", "", false
	}
	host, port, err := net.SplitHostPort(authority)
	if err != nil {
		host, port, err = net.SplitHostPort(authority + ":443")
		port = ""
	}
	if err != nil || len(host) == 0 || len(host) > 253 {
		return "", "", false
	}
	if port != "" {
		n, err := strconv.Atoi(port)
		if err != nil || n < 1 || n > 65535 || strconv.Itoa(n) != port {
			return "", "", false
		}
	} else if strings.HasSuffix(authority, ":") {
		return "", "", false
	}
	ip, err := netip.ParseAddr(host)
	if strings.HasPrefix(authority, "[") {
		return host, port, err == nil && ip.Is6() && !ip.Is4In6()
	}
	if err == nil {
		return host, port, ip.Is4()
	}
	labels := strings.Split(strings.TrimSuffix(host, "."), ".")
	for _, label := range labels {
		if !pairWireLabel.MatchString(label) {
			return "", "", false
		}
	}
	// Exclude ambiguous address spellings (octal, short and integer IPv4).
	last := labels[len(labels)-1]
	if last[0] >= '0' && last[0] <= '9' && (len(labels) > 1 || strings.Trim(last, "0123456789") == "" || strings.HasPrefix(strings.ToLower(last), "0x")) {
		return "", "", false
	}
	return host, port, true
}

func pairWireParse(raw string) (pairWireTarget, error) {
	var dst pairWireTarget
	if len(raw) < 9 || len(raw) > 400 {
		return dst, errPairWireTarget
	}
	for _, c := range raw {
		if c < '!' || c > '~' {
			return dst, errPairWireTarget
		}
	}
	scheme, rest, explicit := strings.Cut(raw, "://")
	if !explicit {
		addr, err := netip.ParseAddrPort(raw)
		if err != nil || addr.String() != raw || !addr.Addr().Is4() || !addr.Addr().IsPrivate() || addr.Port() < 1024 {
			return dst, errPairWireTarget
		}
		dst.host, dst.port = addr.Addr().String(), strconv.Itoa(int(addr.Port()))
		return dst, nil
	}
	authority, path, hasPath := strings.Cut(rest, "/")
	host, port, ok := pairWireAuthority(authority)
	if !ok || scheme != "https" && scheme != "tcp" || scheme == "tcp" && (hasPath || port == "") {
		return dst, errPairWireTarget
	}
	path = "/" + path
	if !pairWirePath.MatchString(path) || strings.Contains(path, "//") {
		return dst, errPairWireTarget
	}
	for _, part := range strings.Split(path, "/") {
		if part == "." || part == ".." {
			return dst, errPairWireTarget
		}
	}
	name := strings.TrimSuffix(strings.ToLower(host), ".")
	if name == "localhost" || strings.HasSuffix(name, ".localhost") {
		return dst, errPairWireTarget
	}
	if ip, err := netip.ParseAddr(host); err == nil && !pairWirePublic(ip) {
		return dst, errPairWireTarget
	}
	if port == "" {
		port = "443"
	}
	return pairWireTarget{scheme, authority, host, port, path}, nil
}

// Parsing a saved address or an invitation never performs DNS or dials.
func pairEndpoint(raw string) error {
	_, err := pairWireParse(raw)
	return err
}

// IsGlobalUnicast includes private, shared, documentation and reserved
// ranges. Also exclude translation and transition prefixes that can embed
// an otherwise forbidden IPv4 destination.
var pairWireReserved = []netip.Prefix{
	netip.MustParsePrefix("0.0.0.0/8"), netip.MustParsePrefix("100.64.0.0/10"),
	netip.MustParsePrefix("192.0.0.0/24"), netip.MustParsePrefix("192.0.2.0/24"),
	netip.MustParsePrefix("192.88.99.0/24"), netip.MustParsePrefix("198.18.0.0/15"),
	netip.MustParsePrefix("198.51.100.0/24"), netip.MustParsePrefix("203.0.113.0/24"),
	netip.MustParsePrefix("240.0.0.0/4"), netip.MustParsePrefix("2001::/32"),
	netip.MustParsePrefix("2001:2::/48"), netip.MustParsePrefix("2001:db8::/32"),
	netip.MustParsePrefix("2002::/16"), netip.MustParsePrefix("3fff::/20"),
}

func pairWirePublic(ip netip.Addr) bool {
	if !ip.IsGlobalUnicast() || ip.IsPrivate() || ip.Zone() != "" ||
		ip.Is6() && ip.As16()[0]&0xe0 != 0x20 {
		return false
	}
	for _, prefix := range pairWireReserved {
		if prefix.Contains(ip) {
			return false
		}
	}
	return true
}

type pairWireNetwork struct {
	own map[netip.Addr]bool
	lan []netip.Prefix
}

func pairWireInterfaces() (pairWireNetwork, error) {
	n := pairWireNetwork{own: make(map[netip.Addr]bool)}
	interfaces, err := net.Interfaces()
	if err != nil {
		return n, err
	}
	for _, iface := range interfaces {
		addrs, err := iface.Addrs()
		if err != nil {
			return n, err
		}
		for _, addr := range addrs {
			p, err := netip.ParsePrefix(addr.String())
			if err != nil {
				return n, errPairWireTarget
			}
			n.own[p.Addr().Unmap()] = true
			if iface.Flags&(net.FlagUp|net.FlagBroadcast|net.FlagLoopback|net.FlagPointToPoint) == net.FlagUp|net.FlagBroadcast &&
				p.Addr().Is4() && p.Addr().IsPrivate() && p.Bits() >= 8 && p.Bits() <= 30 {
				n.lan = append(n.lan, p)
			}
		}
	}
	return n, nil
}

func (n pairWireNetwork) source(remote netip.Addr) (netip.Addr, error) {
	if !remote.Is4() || !remote.IsPrivate() || n.own[remote] {
		return netip.Addr{}, errPairWireTarget
	}
	var best netip.Prefix
	for _, p := range n.lan {
		if p.Contains(remote) && p.Bits() > best.Bits() {
			best = p
		}
	}
	if !best.IsValid() || best.Masked().Addr() == remote || !best.Contains(remote.Next()) {
		return netip.Addr{}, errPairWireTarget
	}
	return best.Addr(), nil
}

func (n pairWireNetwork) publicIPs(answers []netip.Addr) []netip.Addr {
	var out []netip.Addr
	for _, ipv4 := range []bool{true, false} {
		for _, ip := range answers {
			ip = ip.Unmap()
			if ip.Is4() == ipv4 && !n.own[ip] && pairWirePublic(ip) {
				out = append(out, ip)
				if len(out) == 4 {
					return out
				}
			}
		}
	}
	return out
}

func pairWireOnLink(_, _ string, c syscall.RawConn) error {
	var optErr error
	if err := c.Control(func(fd uintptr) {
		optErr = syscall.SetsockoptInt(int(fd), syscall.SOL_SOCKET, syscall.SO_DONTROUTE, 1)
	}); err != nil {
		return err
	}
	return optErr
}

func pairDial(ctx context.Context, endpoint, pin string, cert tls.Certificate) (net.Conn, string, error) {
	dst, err := pairWireParse(endpoint)
	if err != nil {
		return nil, "", err
	}
	if len(pin) != 16 && len(pin) != 64 || strings.ToLower(pin) != pin {
		return nil, "", errPairWireIdentity
	}
	if _, err := hex.DecodeString(pin); err != nil {
		return nil, "", errPairWireIdentity
	}
	if _, own, err := pairWireLocal(cert); err != nil || strings.HasPrefix(own, pin) {
		return nil, "", errPairWireIdentity
	}
	ctx, cancel := context.WithTimeout(ctx, 12*time.Second)
	defer cancel()
	if err := ctx.Err(); err != nil {
		return nil, "", err
	}
	dialer := net.Dialer{Timeout: 4500 * time.Millisecond}
	var ips []netip.Addr
	if dst.scheme != "" {
		ips, err = net.DefaultResolver.LookupNetIP(ctx, "ip", dst.host)
		if err != nil {
			return nil, "", err
		}
	}
	network, err := pairWireInterfaces()
	if err != nil {
		return nil, "", err
	}
	if dst.scheme == "" {
		remote := netip.MustParseAddr(dst.host)
		local, err := network.source(remote)
		if err != nil {
			return nil, "", err
		}
		dialer.LocalAddr = &net.TCPAddr{IP: local.AsSlice()}
		dialer.Control = pairWireOnLink
		ips = []netip.Addr{remote}
	} else {
		ips = network.publicIPs(ips)
	}
	for _, ip := range ips {
		// No proxy, second lookup, redirect or replay after TCP connects.
		raw, err := dialer.DialContext(ctx, "tcp", net.JoinHostPort(ip.String(), dst.port))
		if err != nil {
			if ctx.Err() != nil {
				return nil, "", ctx.Err()
			}
			continue
		}
		conn, peer, err := pairWireClient(ctx, raw, dst, pin, cert, nil)
		if err != nil {
			raw.Close()
			return nil, "", err
		}
		return conn, peer, nil
	}
	return nil, "", errPairWireTarget
}
