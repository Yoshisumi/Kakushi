package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"errors"
	"io"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"
)

func pairWireTestID(t *testing.T) (tls.Certificate, string) {
	t.Helper()
	cert, pin, err := pairIdentity(filepath.Join(t.TempDir(), "device.pem"))
	if err != nil {
		t.Fatal(err)
	}
	return cert, pin
}

func TestPairWireIdentity(t *testing.T) {
	path := filepath.Join(t.TempDir(), "private", "device.pem")
	var wg sync.WaitGroup
	pins := make([]string, 8)
	for i := range pins {
		wg.Go(func() {
			cert, pin, err := pairIdentity(path)
			if err != nil || cert.Leaf == nil {
				t.Error("identity unavailable")
				return
			}
			digest := sha256.Sum256(cert.Leaf.RawSubjectPublicKeyInfo)
			if hex.EncodeToString(digest[:]) != pin {
				t.Error("wrong public key fingerprint")
			}
			pins[i] = pin
		})
	}
	wg.Wait()
	info, err := os.Lstat(path)
	if err != nil || info.Mode() != 0600 || len(slices.Compact(pins)) != 1 {
		t.Fatal("non-atomic identity creation or unsafe permissions")
	}
	entries, err := os.ReadDir(filepath.Dir(path))
	if err != nil || len(entries) != 1 {
		t.Fatal("unexpected identity sidecar")
	}
	if err := os.Symlink(path, path+".link"); err != nil {
		t.Fatal(err)
	}
	if _, _, err := pairIdentity(path + ".link"); err == nil {
		t.Fatal("followed symlink")
	}
	if err := os.Chmod(path, 0644); err != nil {
		t.Fatal(err)
	}
	if _, _, err := pairIdentity(path); err == nil {
		t.Fatal("accepted unsafe identity permissions")
	}
	if err := os.Chmod(path, 0600); err != nil {
		t.Fatal(err)
	}
	original, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	for _, data := range [][]byte{nil, []byte("bad"), original[:len(original)/2], append(original, '\n'), make([]byte, 16385)} {
		if err := os.WriteFile(path, data, 0600); err != nil {
			t.Fatal(err)
		}
		if _, _, err := pairIdentity(path); err == nil {
			t.Fatal("accepted damaged identity")
		}
		saved, err := os.ReadFile(path)
		if err != nil || !bytes.Equal(saved, data) {
			t.Fatal("damaged identity was overwritten")
		}
	}
}

func TestPairWireRejectInvalidCertificate(t *testing.T) {
	cert, _ := pairWireTestID(t)
	other, _ := pairWireTestID(t)
	for _, change := range []func(*x509.Certificate){
		func(c *x509.Certificate) { c.NotAfter = time.Now().Add(-time.Hour) },
		func(c *x509.Certificate) { c.NotBefore = time.Now().Add(time.Hour) },
		func(c *x509.Certificate) { c.RawIssuer = nil },
		func(c *x509.Certificate) { c.Signature = []byte{1} },
		func(c *x509.Certificate) { c.PublicKey = other.Leaf.PublicKey },
		func(c *x509.Certificate) { c.PublicKey = nil },
	} {
		leaf := *cert.Leaf
		change(&leaf)
		if _, err := pairWirePin(&leaf); err == nil {
			t.Fatal("invalid identity accepted")
		}
	}
	cert.PrivateKey = other.PrivateKey
	if _, _, err := pairWireLocal(cert); err == nil {
		t.Fatal("mismatched key accepted")
	}
}

func TestPairWireEndpoints(t *testing.T) {
	for _, endpoint := range []string{
		"10.0.0.2:1024", "172.31.255.254:65535", "192.168.7.40:42570",
		"https://proxy.example", "https://proxy.example:8443/kakushi/control_1.0-~/",
		"tcp://proxy.example:4010", "https://[2606:4700:4700::1111]/", "tcp://1.1.1.1:443",
	} {
		if err := pairEndpoint(endpoint); err != nil {
			t.Errorf("rejected %s", endpoint)
		}
	}
	for _, endpoint := range []string{
		"", "example.org:3000", "8.8.8.8:4000", "127.0.0.1:2048", "10.00.0.1:3000",
		"10.0.0.1:65536", "10.0.0.1:1023", "192.168.0.1:04000", "10.0.0.1:8000:1",
		"[fd00::1]:4000", "http://proxy.example/", "tcp://proxy.example", "https://u@proxy.example/",
		"https://proxy.example/a/../b", "https://proxy.example/a%2fb", "https://proxy.example/?key",
		"https://proxy.example/#fragment", "tcp://proxy.example:443/p", "https://proxy.example:\n8",
		"https://proxy.example:0", "https://proxy.example:65536", "https:///relative", "https://proxy.example:",
		"https://proxy.example:0443", "https://proxy.example//", "https://proxy.example/./a",
		"https://proxy.example?", "https://proxy.example#", "HTTPS://example.com", "tcp://foo:443/",
		"https://[example.org]", "https://foo_bar.example", "https://bad-.org", "https://-bad.org",
		"https://localhost", "https://a.LOCALHOST.", "https://127.1", "tcp://2130706433:443",
		"https://10.0.0.2:42570", "https://[::ffff:127.0.0.1]", "tcp://[fe80::1%eth0]:4000",
		"https://proxy.example/" + strings.Repeat("a", 400),
	} {
		if pairEndpoint(endpoint) == nil {
			t.Errorf("accepted %q", endpoint)
		}
	}
}

func TestPairWireOnLinkAndResolvedIPs(t *testing.T) {
	ip := netip.MustParseAddr
	n := pairWireNetwork{
		own: map[netip.Addr]bool{ip("192.168.88.2"): true, ip("192.168.88.3"): true, ip("9.9.9.9"): true},
		lan: []netip.Prefix{netip.MustParsePrefix("192.168.88.2/24")},
	}
	if src, err := n.source(ip("192.168.88.14")); err != nil || src != ip("192.168.88.2") {
		t.Fatal("wrong LAN source")
	}
	for _, host := range []string{"192.168.88.0", "192.168.88.2", "192.168.88.3", "192.168.88.255", "192.168.89.2", "127.0.0.1", "8.8.8.8"} {
		if _, err := n.source(ip(host)); err == nil {
			t.Errorf("invalid LAN target %s", host)
		}
	}
	var answers []netip.Addr
	for _, host := range []string{
		"0.0.0.0", "0.0.0.1", "127.1.1.1", "169.254.169.254", "10.0.0.1", "100.64.0.4",
		"172.16.0.1", "192.168.88.14", "198.18.0.4", "224.0.0.1", "255.255.255.255", "9.9.9.9",
		"::", "::1", "fe80::1", "ff02::1", "fd00::1", "::ffff:127.0.0.1", "::ffff:9.9.9.9",
		"64:ff9b::a00:1", "2002:7f00:1::", "2001:db8::1",
	} {
		answers = append(answers, ip(host))
	}
	if len(n.publicIPs(answers)) != 0 {
		t.Fatal("unsafe DNS answer accepted")
	}
	v6 := ip("2606:4700:4700::1111")
	answers = append(answers, v6, ip("1.1.1.1"), ip("8.8.8.8"), ip("8.8.4.4"), ip("2606:4700:4700::1001"))
	if !slices.Equal(n.publicIPs(answers), []netip.Addr{ip("1.1.1.1"), ip("8.8.8.8"), ip("8.8.4.4"), v6}) {
		t.Fatal("wrong destination order or count")
	}
}

func TestPairWireDialEarlyRejection(t *testing.T) {
	cert, own := pairWireTestID(t)
	for _, pin := range []string{"", own[:15], own[:17], own[:63], own, own[:16], strings.Repeat("A", 16), strings.Repeat("x", 64)} {
		if _, _, err := pairDial(t.Context(), "https://invalid.example/", pin, cert); !errors.Is(err, errPairWireIdentity) {
			t.Fatal("did not reject pin before DNS")
		}
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, _, err := pairDial(ctx, "https://invalid.example/", strings.Repeat("a", 64), cert); !errors.Is(err, context.Canceled) {
		t.Fatal("ignored cancelled context")
	}
}

func TestPairWireModifiedUTF(t *testing.T) {
	const text = "A\x00\u007f\u0080\u07ff\u0800\u4e2d\U0001d11e"
	want := []byte{0, 20, 65, 0xc0, 0x80, 0x7f, 0xc2, 0x80, 0xdf, 0xbf, 0xe0, 0xa0, 0x80,
		0xe4, 0xb8, 0xad, 0xed, 0xa0, 0xb4, 0xed, 0xb4, 0x9e}
	var b bytes.Buffer
	if err := pairWriteUTF(&b, text); err != nil || !bytes.Equal(b.Bytes(), want) {
		t.Fatal("not Java modified UTF")
	}
	large := strings.Repeat("a", 65535)
	if pairWriteUTF(&b, "") != nil || pairWriteUTF(&b, large) != nil {
		t.Fatal("failed boundary write")
	}
	for _, expected := range []string{text, "", large} {
		if got, err := pairReadUTF(&b); err != nil || got != expected {
			t.Fatal("UTF boundaries or decoding")
		}
	}
	for _, bad := range []string{large + "a", strings.Repeat("\x00", 32768), "\xff"} {
		if pairWriteUTF(&b, bad) == nil || b.Len() != 0 {
			t.Fatal("wrote invalid UTF")
		}
	}
	for _, bad := range [][]byte{
		{0}, {0, 1}, {0, 1, 0}, {0, 1, 0x80}, {0, 1, 0xc0}, {0, 2, 0xc0, 0x81},
		{0, 2, 0xc2, 1}, {0, 3, 0xe0, 0x80, 0x80}, {0, 3, 0xed, 0xa0, 0x80},
		{0, 3, 0xed, 0xb0, 0x80}, {0, 4, 0xed, 0xa0, 0x80, 65}, {0, 4, 0xf0, 0x9d, 0x84, 0x9e},
	} {
		if _, err := pairReadUTF(bytes.NewReader(bad)); err == nil {
			t.Fatal("accepted malformed UTF")
		}
	}
}

// Record deadlines and force short transport reads, including during the
// HTTPS handshake. Tests use only in-memory pipes and generated identities.
type pairWireTestConn struct {
	net.Conn
	read, write time.Time
}

func (c *pairWireTestConn) SetDeadline(when time.Time) error {
	c.read, c.write = when, when
	return c.Conn.SetDeadline(when)
}

func (c *pairWireTestConn) SetReadDeadline(when time.Time) error {
	c.read = when
	return c.Conn.SetReadDeadline(when)
}

func (c *pairWireTestConn) Read(p []byte) (int, error) {
	return c.Conn.Read(p[:min(len(p), 73)])
}

func pairWireProxyID(t *testing.T) (tls.Certificate, *x509.CertPool) {
	t.Helper()
	proxy, _ := pairWireTestID(t)
	leaf := *proxy.Leaf
	leaf.DNSNames = []string{"proxy.example"}
	key := proxy.PrivateKey.(*ecdsa.PrivateKey)
	der, err := x509.CreateCertificate(rand.Reader, &leaf, &leaf, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	proxy.Certificate = [][]byte{der}
	proxy.Leaf, err = x509.ParseCertificate(der)
	if err != nil {
		t.Fatal(err)
	}
	roots := x509.NewCertPool()
	roots.AddCert(proxy.Leaf)
	return proxy, roots
}

func TestPairWireTransports(t *testing.T) {
	server, serverPin := pairWireTestID(t)
	client, clientPin := pairWireTestID(t)
	proxy, roots := pairWireProxyID(t)
	for _, tc := range []struct {
		name, endpoint string
		web, local     bool
	}{
		{"lan", "192.168.2.2:42570", false, true},
		{"tcp", "tcp://proxy.example:443", false, false},
		{"lan-on-https-listener", "192.168.2.2:42570", true, true},
		{"https", "https://proxy.example:8443/controller", true, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			dst, err := pairWireParse(tc.endpoint)
			if err != nil {
				t.Fatal(err)
			}
			a, b := net.Pipe()
			defer a.Close()
			defer b.Close()
			left, right := &pairWireTestConn{Conn: a}, &pairWireTestConn{Conn: b}
			done := make(chan error, 1)
			payload := bytes.Repeat([]byte("abcdefgh"), 32769)
			go func() {
				defer a.Close()
				var raw net.Conn = left
				if dst.scheme == "https" {
					raw = tls.Server(left, &tls.Config{Certificates: []tls.Certificate{proxy}, SessionTicketsDisabled: true})
				}
				c, pin, err := pairAccept(raw, server, tc.web, tc.local, func(p string) bool { return p == clientPin })
				if err != nil {
					done <- err
					return
				}
				if pin != clientPin || !left.read.IsZero() || !left.write.IsZero() {
					done <- errors.New("server pin or deadline")
					return
				}
				c.SetDeadline(time.Now().Add(5 * time.Second))
				got := make([]byte, len(payload))
				if _, err := io.ReadFull(c, got); err != nil || !bytes.Equal(got, payload) {
					done <- errors.New("request mismatch")
					return
				}
				done <- pairWriteUTF(c, "回执\x00\U0001d11e")
			}()
			want := serverPin
			if tc.local {
				want = want[:16]
			}
			ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
			c, pin, err := pairWireClient(ctx, right, dst, want, client, roots)
			cancel()
			if err != nil || pin != serverPin || !right.read.IsZero() || !right.write.IsZero() {
				b.Close()
				t.Fatalf("client pin/deadline or handshake: %v; server: %v", err, <-done)
			}
			c.SetDeadline(time.Now().Add(5 * time.Second))
			if err := pairWireWrite(c, payload); err != nil {
				t.Fatal(err)
			}
			if got, err := pairReadUTF(c); err != nil || got != "回执\x00\U0001d11e" {
				t.Fatal("response mismatch")
			}
			if err := <-done; err != nil {
				t.Fatal(err)
			}
		})
	}
}

func TestPairWireRejectUnauthenticated(t *testing.T) {
	server, serverPin := pairWireTestID(t)
	client, _ := pairWireTestID(t)
	proxy, roots := pairWireProxyID(t)
	for _, mode := range []string{"wrong-pin", "same-key", "revoked", "nonlocal-direct", "no-client-request", "wrong-host", "untrusted-proxy"} {
		t.Run(mode, func(t *testing.T) {
			a, b := net.Pipe()
			defer a.Close()
			defer b.Close()
			a.SetDeadline(time.Now().Add(3 * time.Second))
			done := make(chan error, 1)
			go func() {
				defer a.Close()
				switch mode {
				case "no-client-request":
					done <- tls.Server(a, &tls.Config{Certificates: []tls.Certificate{server}, SessionTicketsDisabled: true}).Handshake()
				case "wrong-host", "untrusted-proxy":
					done <- tls.Server(a, &tls.Config{Certificates: []tls.Certificate{proxy}, SessionTicketsDisabled: true}).Handshake()
				default:
					_, _, err := pairAccept(a, server, mode == "nonlocal-direct", false, func(string) bool { return mode != "revoked" })
					done <- err
				}
			}()
			id, pin, pool := client, serverPin, roots
			var dst pairWireTarget
			switch mode {
			case "same-key":
				id = server
			case "wrong-pin":
				pin = strings.Repeat("0", 64)
			case "wrong-host":
				dst, _ = pairWireParse("https://another.example/")
			case "untrusted-proxy":
				dst, _ = pairWireParse("https://proxy.example/")
				pool = x509.NewCertPool()
			}
			ctx, cancel := context.WithTimeout(t.Context(), 3*time.Second)
			defer cancel()
			c, _, err := pairWireClient(ctx, b, dst, pin, id, pool)
			if c != nil {
				// TLS 1.3 client completion can precede the server's
				// rejection of the client certificate.
				b.SetDeadline(time.Now().Add(time.Second))
				c.Read(make([]byte, 1))
			}
			b.Close()
			serverErr := <-done
			if ctx.Err() != nil {
				t.Fatal("failure depended on timeout")
			}
			if mode == "revoked" {
				if !errors.Is(serverErr, errPairWireIdentity) {
					t.Fatal("server accepted revoked key")
				}
			} else if err == nil || c != nil {
				t.Fatal("client accepted unauthenticated connection")
			}
			if mode == "no-client-request" && (serverErr != nil || !errors.Is(err, errPairWireIdentity)) {
				t.Fatal("expected rejection after one-sided TLS")
			}
			if mode == "wrong-host" || mode == "untrusted-proxy" {
				var verify *tls.CertificateVerificationError
				if !errors.As(err, &verify) {
					t.Fatal("expected HTTPS verification failure")
				}
			}
		})
	}
}

func TestPairWireCancellation(t *testing.T) {
	client, _ := pairWireTestID(t)
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	done := make(chan error, 1)
	go func() {
		_, _, err := pairWireClient(ctx, b, pairWireTarget{}, strings.Repeat("0", 64), client, nil)
		done <- err
	}()
	a.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, err := a.Read(make([]byte, 1)); err != nil {
		t.Fatal(err)
	}
	cancel()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Fatal("wrong cancellation result")
		}
	case <-time.After(2 * time.Second):
		t.Fatal("blocked during handshake")
	}
}

func TestPairWireTLS12ClientAuth(t *testing.T) {
	server, _ := pairWireTestID(t)
	client, clientPin := pairWireTestID(t)
	for _, mode := range []string{"single", "absent", "chain"} {
		t.Run(mode, func(t *testing.T) {
			a, b := net.Pipe()
			defer a.Close()
			defer b.Close()
			b.SetDeadline(time.Now().Add(3 * time.Second))
			done := make(chan error, 1)
			go func() {
				defer a.Close()
				_, _, err := pairAccept(a, server, false, true, func(pin string) bool { return pin == clientPin })
				done <- err
			}()
			cfg := &tls.Config{
				MinVersion: tls.VersionTLS12, MaxVersion: tls.VersionTLS12,
				InsecureSkipVerify: true, // Test peer checks the exact ephemeral certificate below.
				VerifyConnection: func(state tls.ConnectionState) error {
					if len(state.PeerCertificates) != 1 || !state.PeerCertificates[0].Equal(server.Leaf) {
						return errPairWireIdentity
					}
					return nil
				},
			}
			if mode != "absent" {
				id := client
				if mode == "chain" {
					id.Certificate = [][]byte{client.Leaf.Raw, server.Leaf.Raw}
				}
				cfg.Certificates = []tls.Certificate{id}
			}
			err := tls.Client(b, cfg).Handshake()
			serverErr := <-done
			if mode == "single" {
				if err != nil || serverErr != nil {
					t.Fatalf("TLS 1.2 handshake: client=%v server=%v", err, serverErr)
				}
			} else if err == nil || serverErr == nil {
				t.Fatal("accepted missing or multiple client certificates")
			}
		})
	}
}
