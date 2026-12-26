package main

import (
	"bufio"
	"bytes"
	"crypto/rand"
	"crypto/sha1"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/url"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"unicode"
	"unicode/utf8"
)

const (
	pairWSUpgrade = "Upgrade: websocket\r\nConnection: Upgrade\r\n"
	pairWSChunk   = 16 << 10
	pairWSMax     = 1 << 20
)

var (
	errPairWS   = errors.New("配对 WebSocket 协议错误")
	pairWSField = regexp.MustCompile(`^[a-z0-9-]+$`)
	pairWSPath  = regexp.MustCompile(`^/[A-Za-z0-9._~!$&'()*+,;=:@%/-]*$`)
)

// RFC 6455 section 4.2.2 echo only; peer authentication is in inner TLS.
func pairWSEcho(key string) string {
	sum := sha1.Sum([]byte(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))
	return base64.StdEncoding.EncodeToString(sum[:])
}

func pairWSValidTarget(authority, path string) bool {
	if _, _, ok := pairWireAuthority(authority); !ok || len(path) > 2048 ||
		!pairWSPath.MatchString(path) || strings.HasPrefix(path, "//") {
		return false
	}
	plain, err := url.PathUnescape(path)
	return err == nil && utf8.ValidString(plain) && !strings.Contains(plain, `\`) &&
		strings.IndexFunc(plain, unicode.IsControl) < 0
}

// Parse a strict HTTP/1.1 preface, without accepting a request body or
// consuming a coalesced first frame. Keep limits in sync with DeviceWebSocket.
func pairWSHeaders(r *bufio.Reader, client bool) (string, map[string]string, error) {
	budget := 16 << 10
	line := func() (string, error) {
		b, err := r.ReadSlice('\n')
		budget -= len(b)
		if err != nil || budget < 0 || len(b) > 4098 || !bytes.HasSuffix(b, []byte("\r\n")) {
			return "", errPairWS
		}
		b = b[:len(b)-2]
		for _, v := range b {
			if v != '\t' && (v < 32 || v > 126) {
				return "", errPairWS
			}
		}
		return string(b), nil
	}
	start, err := line()
	if err != nil {
		return "", nil, err
	}
	h := make(map[string]string)
	for {
		field, err := line()
		if err != nil {
			return "", nil, err
		}
		if field == "" {
			break
		}
		name, value, ok := strings.Cut(field, ":")
		name = strings.ToLower(name)
		if _, duplicate := h[name]; !ok || duplicate || len(h) >= 64 || !pairWSField.MatchString(name) {
			return "", nil, errPairWS
		}
		switch name {
		case "origin", "content-length", "transfer-encoding", "te", "trailer", "expect":
			return "", nil, errPairWS
		case "sec-websocket-key", "sec-websocket-version":
			if client {
				return "", nil, errPairWS
			}
		case "sec-websocket-accept":
			if !client {
				return "", nil, errPairWS
			}
		default:
			if strings.HasPrefix(name, "sec-websocket-") {
				return "", nil, errPairWS
			}
		}
		h[name] = strings.TrimSpace(value)
	}
	tokens := strings.SplitN(strings.ToLower(h["connection"]), ",", 3)
	for i := range tokens {
		tokens[i] = strings.TrimSpace(tokens[i])
	}
	switch strings.Join(tokens, ",") {
	case "upgrade", "keep-alive,upgrade", "upgrade,keep-alive":
	default:
		return "", nil, errPairWS
	}
	if !strings.EqualFold(h["upgrade"], "websocket") {
		return "", nil, errPairWS
	}
	return start, h, nil
}

func pairWireUpgrade(conn net.Conn, client bool, authority, path string) (*pairWSConn, error) {
	var key string
	if client {
		if !pairWSValidTarget(authority, path) {
			return nil, errPairWS
		}
		var nonce [16]byte
		if _, err := rand.Read(nonce[:]); err != nil {
			return nil, err
		}
		key = base64.StdEncoding.EncodeToString(nonce[:])
		request := "GET " + path + " HTTP/1.1\r\nHost: " + authority + "\r\n" + pairWSUpgrade +
			"Sec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n\r\n"
		if err := pairWireWrite(conn, []byte(request)); err != nil {
			return nil, err
		}
	}
	reader := bufio.NewReaderSize(conn, 8192)
	start, h, err := pairWSHeaders(reader, client)
	if err != nil {
		return nil, err
	}
	if client {
		if !strings.HasPrefix(start, "HTTP/1.1 101 ") || h["sec-websocket-accept"] != pairWSEcho(key) {
			return nil, errPairWS
		}
	} else {
		parts := strings.SplitN(start, " ", 4)
		if len(parts) != 3 || parts[0] != "GET" || parts[2] != "HTTP/1.1" ||
			h["sec-websocket-version"] != "13" || !pairWSValidTarget(h["host"], parts[1]) {
			return nil, errPairWS
		}
		key = h["sec-websocket-key"]
		nonce, err := base64.StdEncoding.Strict().DecodeString(key)
		if err != nil || len(key) != 24 || len(nonce) != 16 {
			return nil, errPairWS
		}
		response := "HTTP/1.1 101 Switching Protocols\r\n" + pairWSUpgrade +
			"Sec-WebSocket-Accept: " + pairWSEcho(key) + "\r\n\r\n"
		if err := pairWireWrite(conn, []byte(response)); err != nil {
			return nil, err
		}
	}
	return &pairWSConn{Conn: conn, r: reader, client: client}, nil
}

// TLS serializes reads and writes independently. A reader answering a ping
// must also serialize its frame with the writer. Any framing error is final.
type pairWSConn struct {
	net.Conn
	r         *bufio.Reader
	client    bool
	failed    atomic.Bool
	closed    atomic.Bool
	writeMu   sync.Mutex
	out       [pairWSChunk + 8]byte
	mask      [4]byte
	offset    int
	remaining int
	fragments int
	total     int
}

func pairWSMask(p, key []byte, start int) {
	for i := range p {
		p[i] ^= key[(start+i)&3]
	}
}

func (w *pairWSConn) send(op byte, p []byte) (err error) {
	w.writeMu.Lock()
	defer w.writeMu.Unlock()
	if w.failed.Load() || w.closed.Load() {
		return net.ErrClosed
	}
	defer func() {
		if err != nil {
			w.failed.Store(true)
		}
	}()
	b := w.out[:]
	b[0], b[1] = 0x80|op, byte(min(len(p), 126))
	n := 2
	if len(p) >= 126 {
		binary.BigEndian.PutUint16(b[2:4], uint16(len(p)))
		n += 2
	}
	if w.client {
		b[1] |= 0x80
		if _, err := rand.Read(b[n : n+4]); err != nil {
			return err
		}
		n += 4
	}
	copy(b[n:], p)
	if w.client {
		pairWSMask(b[n:n+len(p)], b[n-4:n], 0)
	}
	if op == 8 {
		w.closed.Store(true)
	}
	return pairWireWrite(w.Conn, b[:n+len(p)])
}

func (w *pairWSConn) Write(p []byte) (int, error) {
	sent := 0
	for len(p) > 0 {
		n := min(len(p), pairWSChunk)
		if err := w.send(2, p[:n]); err != nil {
			return sent, err
		}
		sent += n
		p = p[n:]
	}
	return sent, nil
}

func (w *pairWSConn) Read(p []byte) (n int, err error) {
	if len(p) == 0 {
		return 0, nil
	}
	if w.failed.Load() {
		return 0, net.ErrClosed
	}
	defer func() {
		if err != nil && !w.closed.Load() {
			w.failed.Store(true)
		}
	}()
	for frames := 0; w.remaining == 0; frames++ {
		if w.closed.Load() {
			return 0, io.EOF
		}
		if frames >= 64 {
			return 0, errPairWS
		}
		if err := w.next(); err != nil {
			return 0, err
		}
	}
	n, err = w.r.Read(p[:min(len(p), w.remaining)])
	if err == io.EOF {
		err = io.ErrUnexpectedEOF
	}
	if !w.client {
		pairWSMask(p[:n], w.mask[:], w.offset)
	}
	w.offset += n
	w.remaining -= n
	return n, err
}

func (w *pairWSConn) next() error {
	var header [2]byte
	if _, err := io.ReadFull(w.r, header[:]); err != nil {
		if err == io.EOF {
			return io.ErrUnexpectedEOF
		}
		return err
	}
	fin, op := header[0]&0x80 != 0, header[0]&15
	masked, size := header[1]&0x80 != 0, int(header[1]&127)
	if header[0]&0x70 != 0 || masked == w.client {
		return errPairWS
	}
	if op >= 8 {
		if !fin || op > 10 || size > 125 {
			return errPairWS
		}
	} else if w.fragments == 0 && op != 2 || w.fragments != 0 && op != 0 {
		return errPairWS
	}
	switch size {
	case 126:
		var length uint16
		if binary.Read(w.r, binary.BigEndian, &length) != nil || length < 126 {
			return errPairWS
		}
		size = int(length)
	case 127:
		var length uint64
		if binary.Read(w.r, binary.BigEndian, &length) != nil || length < 65536 || length > pairWSMax {
			return errPairWS
		}
		size = int(length)
	}
	if op < 8 && (w.fragments >= 1024 || w.total+size > pairWSMax) {
		return errPairWS
	}
	if masked {
		if _, err := io.ReadFull(w.r, w.mask[:]); err != nil {
			return io.ErrUnexpectedEOF
		}
	}
	if op < 8 {
		w.fragments++
		w.total += size
		if fin {
			w.fragments, w.total = 0, 0
		}
		w.offset, w.remaining = 0, size
		return nil
	}
	data := make([]byte, size)
	if _, err := io.ReadFull(w.r, data); err != nil {
		return io.ErrUnexpectedEOF
	}
	if masked {
		pairWSMask(data, w.mask[:], 0)
	}
	switch op {
	case 9:
		return w.send(10, data)
	case 8:
		if size == 1 {
			return errPairWS
		}
		if size >= 2 {
			code := binary.BigEndian.Uint16(data)
			if !(code >= 1000 && code <= 1003 || code >= 1007 && code <= 1014 ||
				code >= 3000 && code <= 4999) || !utf8.Valid(data[2:]) {
				return errPairWS
			}
		}
		return w.send(8, data)
	}
	return nil
}
