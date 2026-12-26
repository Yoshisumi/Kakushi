package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/hex"
	"encoding/pem"
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"time"
)

var errPairWireIdentity = errors.New("配对设备身份无效")

func pairWirePin(leaf *x509.Certificate) (string, error) {
	now := time.Now()
	if _, ok := leaf.PublicKey.(*ecdsa.PublicKey); !ok ||
		!bytes.Equal(leaf.RawSubject, leaf.RawIssuer) ||
		now.Before(leaf.NotBefore) || now.After(leaf.NotAfter) ||
		leaf.CheckSignature(leaf.SignatureAlgorithm, leaf.RawTBSCertificate, leaf.Signature) != nil {
		return "", errPairWireIdentity
	}
	digest := sha256.Sum256(leaf.RawSubjectPublicKeyInfo)
	return hex.EncodeToString(digest[:]), nil
}

func pairWireLocal(cert tls.Certificate) (*x509.Certificate, string, error) {
	key, ok := cert.PrivateKey.(*ecdsa.PrivateKey)
	if !ok || key == nil || len(cert.Certificate) != 1 {
		return nil, "", errPairWireIdentity
	}
	leaf, err := x509.ParseCertificate(cert.Certificate[0])
	if err != nil || !key.PublicKey.Equal(leaf.PublicKey) {
		return nil, "", errPairWireIdentity
	}
	pin, err := pairWirePin(leaf)
	return leaf, pin, err
}

func pairWirePEM(der []byte, key *ecdsa.PrivateKey) ([]byte, error) {
	private, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		return nil, errPairWireIdentity
	}
	cert := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	return append(cert, pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: private})...), nil
}

// Publish the complete identity with no replacement, including when two
// processes observe a missing file at the same time. Both load the winner.
func pairWireCreate(path string) error {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return err
	}
	template := &x509.Certificate{
		Subject:   pkix.Name{CommonName: "Kakushi"},
		NotBefore: time.Unix(0, 0),
		NotAfter:  time.Now().AddDate(25, 0, 0),
		KeyUsage:  x509.KeyUsageDigitalSignature,
	}
	der, err := x509.CreateCertificate(rand.Reader, template, template, &key.PublicKey, key)
	if err != nil {
		return err
	}
	data, err := pairWirePEM(der, key)
	if err != nil {
		return err
	}
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	f, err := os.CreateTemp(dir, ".pair-*")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	if _, err = f.Write(data); err == nil {
		err = f.Sync()
	}
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	if err := os.Link(f.Name(), path); err != nil && !errors.Is(err, os.ErrExist) {
		return err
	}
	return nil
}

func pairIdentity(path string) (tls.Certificate, string, error) {
	const flags = os.O_RDONLY | syscall.O_NOFOLLOW | syscall.O_NONBLOCK
	f, err := os.OpenFile(path, flags, 0)
	if errors.Is(err, os.ErrNotExist) {
		if err = pairWireCreate(path); err != nil {
			return tls.Certificate{}, "", err
		}
		f, err = os.OpenFile(path, flags, 0)
	}
	if err != nil {
		return tls.Certificate{}, "", err
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil || st.Mode() != 0600 || st.Size() <= 0 || st.Size() > 16384 {
		return tls.Certificate{}, "", errPairWireIdentity
	}
	data, err := io.ReadAll(io.LimitReader(f, 16385))
	if err != nil || int64(len(data)) != st.Size() {
		return tls.Certificate{}, "", errPairWireIdentity
	}
	cert, err := tls.X509KeyPair(data, data)
	if err != nil {
		return tls.Certificate{}, "", errPairWireIdentity
	}
	leaf, pin, err := pairWireLocal(cert)
	if err != nil {
		return tls.Certificate{}, "", err
	}
	// X509KeyPair skips extraneous PEM blocks and trailing garbage.
	canonical, err := pairWirePEM(leaf.Raw, cert.PrivateKey.(*ecdsa.PrivateKey))
	if err != nil || !bytes.Equal(data, canonical) {
		return tls.Certificate{}, "", errPairWireIdentity
	}
	cert.Leaf = leaf
	return cert, pin, nil
}

// Fresh, non-resumable inner TLS. The trust decision applies to exactly
// one self-signed signing key; the HTTPS proxy uses ordinary Web PKI.
func pairWireTLS(wire net.Conn, cert tls.Certificate, server bool, allow func(string) bool) (net.Conn, string, error) {
	leaf, local, err := pairWireLocal(cert)
	if err != nil || allow == nil {
		return nil, "", errPairWireIdentity
	}
	cert.Leaf = leaf
	var peer string
	cfg := &tls.Config{
		MinVersion:             tls.VersionTLS12,
		MaxVersion:             tls.VersionTLS13,
		SessionTicketsDisabled: true,
		VerifyConnection: func(s tls.ConnectionState) error {
			if s.DidResume || len(s.PeerCertificates) != 1 {
				return errPairWireIdentity
			}
			pin, err := pairWirePin(s.PeerCertificates[0])
			if err != nil || pin == local || !allow(pin) {
				return errPairWireIdentity
			}
			peer = pin
			return nil
		},
	}
	var channel *tls.Conn
	sent := false
	if server {
		cfg.ClientAuth = tls.RequireAnyClientCert
		cfg.Certificates = []tls.Certificate{cert}
		channel = tls.Server(wire, cfg)
	} else {
		cfg.InsecureSkipVerify = true // VerifyConnection above authenticates the pinned peer.
		cfg.GetClientCertificate = func(req *tls.CertificateRequestInfo) (*tls.Certificate, error) {
			if err := req.SupportsCertificate(&cert); err != nil {
				return nil, err
			}
			sent = true
			return &cert, nil
		}
		channel = tls.Client(wire, cfg)
	}
	if err := channel.Handshake(); err != nil {
		return nil, "", err
	}
	if peer == "" || !server && !sent {
		return nil, "", errPairWireIdentity
	}
	return channel, peer, nil
}

// Keep a single buffered reader across sniffing, upgrade and TLS. During
// setup, cap idle reads as well as total time (including blocked writes).
type pairWireStream struct {
	net.Conn
	reader *bufio.Reader
	idle   time.Duration
	end    time.Time
}

func pairWireStart(raw net.Conn, idle time.Duration) (*pairWireStream, error) {
	s := &pairWireStream{Conn: raw, idle: idle, end: time.Now().Add(12 * time.Second)}
	s.reader = bufio.NewReaderSize(raw, 8192)
	return s, raw.SetDeadline(s.end)
}

func (s *pairWireStream) readLimit() error {
	if s.idle == 0 {
		return nil
	}
	when := time.Now().Add(s.idle)
	if when.After(s.end) {
		when = s.end
	}
	return s.SetReadDeadline(when)
}

func (s *pairWireStream) Read(p []byte) (int, error) {
	if err := s.readLimit(); err != nil {
		return 0, err
	}
	return s.reader.Read(p)
}

func (s *pairWireStream) finish(conn net.Conn, pin string, err error) (net.Conn, string, error) {
	s.idle = 0
	if reset := s.SetDeadline(time.Time{}); err == nil {
		err = reset
	}
	if err != nil {
		return nil, "", err
	}
	return conn, pin, nil
}

// The listener gates ordinary LAN-only sockets before calling pairAccept;
// a published TCP pass-through also uses direct TLS. In HTTPS mode only
// on-link clients may bypass the WebSocket upgrade.
func pairAccept(raw net.Conn, cert tls.Certificate, websocket, sameLAN bool, allow func(string) bool) (net.Conn, string, error) {
	s, err := pairWireStart(raw, 6*time.Second)
	if err != nil {
		return nil, "", err
	}
	var wire net.Conn = s
	if websocket {
		if err := s.readLimit(); err != nil {
			return s.finish(nil, "", err)
		}
		first, err := s.reader.Peek(1)
		if err != nil {
			return s.finish(nil, "", err)
		}
		if first[0] == 0x16 {
			if !sameLAN {
				return s.finish(nil, "", errPairWireIdentity)
			}
		} else {
			wire, err = pairWireUpgrade(s, false, "", "")
			if err != nil {
				return s.finish(nil, "", err)
			}
		}
	}
	return s.finish(pairWireTLS(wire, cert, true, allow))
}

func pairWireClient(ctx context.Context, raw net.Conn, dst pairWireTarget, pin string, cert tls.Certificate, roots *x509.CertPool) (conn net.Conn, peer string, err error) {
	// Cancellation must interrupt the HTTP upgrade too. Detach before the
	// connection is returned so cancelling the dial cannot close a live RPC.
	stop := context.AfterFunc(ctx, func() { raw.Close() })
	defer func() {
		stop()
		if ctx.Err() != nil {
			conn, peer, err = nil, "", ctx.Err()
		}
	}()
	s, err := pairWireStart(raw, 8*time.Second)
	if err != nil {
		return nil, "", err
	}
	var wire net.Conn = s
	if dst.scheme == "https" {
		outer := tls.Client(s, &tls.Config{
			ServerName: dst.host, RootCAs: roots,
			MinVersion: tls.VersionTLS12, MaxVersion: tls.VersionTLS13,
		})
		if err := outer.Handshake(); err != nil {
			return nil, "", err
		}
		wire, err = pairWireUpgrade(outer, true, dst.authority, dst.path)
		if err != nil {
			return nil, "", err
		}
	}
	return s.finish(pairWireTLS(wire, cert, false, func(full string) bool {
		return strings.HasPrefix(full, pin)
	}))
}
