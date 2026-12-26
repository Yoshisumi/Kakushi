package main

import (
	"bufio"
	"bytes"
	"encoding/binary"
	"io"
	"net"
	"strings"
	"testing"
)

// RFC 6455 section 1.3, with the browser Origin deliberately omitted.
const pairWSTestRequest = "GET /chat HTTP/1.1\r\nHost: server.example.com\r\nUpgrade: websocket\r\n" +
	"Connection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n"

const pairWSTestReply = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
	"Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n\r\n"

type pairWSBuffer struct {
	net.Conn
	in, out bytes.Buffer
	short   bool
}

func (b *pairWSBuffer) Read(p []byte) (int, error) { return b.in.Read(p) }

func (b *pairWSBuffer) Write(p []byte) (int, error) {
	if b.short {
		return b.out.Write(p[:1])
	}
	return b.out.Write(p)
}

func pairWSMasked(first byte, payload ...byte) []byte {
	b := []byte{first, 0x80 | byte(len(payload)), 0x37, 0xfa, 0x21, 0x3d}
	for i, v := range payload {
		b = append(b, v^b[2+i%4])
	}
	return b
}

func TestPairWireWSCoalescedFrames(t *testing.T) {
	b := &pairWSBuffer{}
	b.in.WriteString(strings.Replace(pairWSTestRequest, "Connection: Upgrade", "cONNECTION: keep-alive,\tUpGrAdE\r\nX-Forwarded-Proto: https", 1))
	for _, frame := range [][]byte{
		pairWSMasked(2, 255, 0, 1, 2, 3, 4), pairWSMasked(0x89, 33, 42), pairWSMasked(0),
		pairWSMasked(0x8a, 99), pairWSMasked(0x80, 5), pairWSMasked(0x82), pairWSMasked(0x82, 6),
		pairWSMasked(0x88, 3, 232, 65), pairWSMasked(0x82, 7),
	} {
		b.in.Write(frame)
	}
	ws, err := pairWireUpgrade(b, false, "", "")
	if err != nil || b.out.String() != pairWSTestReply {
		t.Fatal("RFC upgrade response")
	}
	b.out.Reset()
	var first [1]byte
	if _, err := io.ReadFull(ws, first[:]); err != nil || first[0] != 255 {
		t.Fatal("first frame byte lost")
	}
	rest, err := io.ReadAll(ws)
	if err != nil || !bytes.Equal(rest, []byte{0, 1, 2, 3, 4, 5, 6}) {
		t.Fatal("fragmentation or close handling")
	}
	if !bytes.Equal(b.out.Bytes(), []byte{0x8a, 2, 33, 42, 0x88, 3, 3, 232, 65}) {
		t.Fatal("invalid pong/close response")
	}
	if _, err := ws.Write([]byte{1}); err == nil {
		t.Fatal("data after close")
	}
}

func TestPairWireWSClientMask(t *testing.T) {
	b := &pairWSBuffer{}
	data := bytes.Repeat([]byte{1, 2, 3, 4}, 16384)
	b.in.Write([]byte{0x89, 1, 7, 0x82, 127})
	b.in.Write(binary.BigEndian.AppendUint64(nil, uint64(len(data))))
	b.in.Write(data)
	b.in.Write([]byte{0x88, 0})
	ws := &pairWSConn{Conn: b, r: bufio.NewReader(b), client: true}
	got, err := io.ReadAll(ws)
	if err != nil || !bytes.Equal(got, data) {
		t.Fatal("long frame failed")
	}
	ack := b.out.Bytes()
	if len(ack) != 13 || ack[0] != 0x8a || ack[1] != 0x81 || ack[2]^ack[6] != 7 || ack[7] != 0x88 || ack[8] != 0x80 {
		t.Fatal("unmasked control frame")
	}
}

func TestPairWireWSRejectUpgrade(t *testing.T) {
	var requests []string
	for _, header := range []string{
		"oRiGiN: null", "Origin:", "Host: duplicate", "cONNection: Upgrade", "Sec-WebSocket-Key: duplicate",
		"Sec-WebSocket-Extensions: permessage-deflate", "Sec-WebSocket-Protocol: test", "Sec-WebSocket-Accept: test",
		"Content-Length: 0", "Transfer-Encoding: chunked", "TE: trailers", "Trailer: X", "Expect: 100-continue",
		" Host: folded", "bad : name", "X: a\x00b", "X: a\nb", "X: a\rb", "X: " + strings.Repeat("a", 4096),
	} {
		requests = append(requests, strings.TrimSuffix(pairWSTestRequest, "\r\n")+header+"\r\n\r\n")
	}
	for _, change := range [][2]string{
		{"GET ", "POST "}, {"/chat", "/chat?a"}, {"HTTP/1.1", "HTTP/1.0"}, {"Host:", "Other:"},
		{"Upgrade: websocket", "Upgrade: h2c"}, {"Connection: Upgrade", "Connection: XUpgrade"},
		{"Connection: Upgrade", "Connection: close, Upgrade"}, {"13\r\n", "12\r\n"}, {"ZQ==", "ZQAA"},
		{"ZQ==", "Z!=="}, {"ZQ==", "ZR=="}, {"\r\n", "\n"},
	} {
		requests = append(requests, strings.ReplaceAll(pairWSTestRequest, change[0], change[1]))
	}
	for _, size := range []int{1, 3400} {
		extra := ""
		for i := range 65 {
			extra += "X-" + string(rune('a'+i/26)) + string(rune('a'+i%26)) + ": " + strings.Repeat("x", size) + "\r\n"
		}
		requests = append(requests, strings.TrimSuffix(pairWSTestRequest, "\r\n")+extra+"\r\n")
	}
	for i, request := range requests {
		b := &pairWSBuffer{}
		b.in.WriteString(request)
		if _, err := pairWireUpgrade(b, false, "", ""); err == nil || b.out.Len() != 0 {
			t.Errorf("upgraded invalid request %d", i)
		}
	}
	for _, target := range [][2]string{
		{"bad\r\nX: y", "/"}, {"a@host", "/"}, {"host:0", "/"}, {"host/path", "/"},
		{"host", "/x\r\nX: y"}, {"host", "/%0d%0a"}, {"host", "/%5c"}, {"host", "/a?x"},
		{"host", "/#x"}, {"host", "//other"}, {"host", "relative"}, {"host", "/x y"},
	} {
		b := &pairWSBuffer{}
		if _, err := pairWireUpgrade(b, true, target[0], target[1]); err == nil || b.out.Len() != 0 {
			t.Fatal("sent unsafe request")
		}
	}
	for _, reply := range []string{
		pairWSTestReply, strings.Replace(pairWSTestReply, "101 ", "200 ", 1),
		strings.Replace(pairWSTestReply, "Upgrade:", "Sec-WebSocket-Extensions: x\r\nUpgrade:", 1),
	} {
		b := &pairWSBuffer{}
		b.in.WriteString(reply)
		if _, err := pairWireUpgrade(b, true, "proxy.example:8443", "/controller"); err == nil {
			t.Fatal("ignored invalid upgrade response or wrong nonce")
		}
	}
}

func TestPairWireWSInvalidFrames(t *testing.T) {
	for i, bad := range [][]byte{
		{0x82, 1, 0}, pairWSMasked(0xc2), pairWSMasked(0x81), pairWSMasked(0x83), pairWSMasked(0x80),
		append(pairWSMasked(2), pairWSMasked(0x82)...), pairWSMasked(9), pairWSMasked(0x8b),
		{0x89, 0xfe}, {0x82, 0xfe, 0, 125}, {0x82, 0xff, 0, 0, 0, 0, 0, 0, 0, 0},
		{0x82, 0xff, 128, 0, 0, 0, 0, 0, 0, 0}, {0x82, 0xff, 0, 0, 0, 0, 0, 16, 0, 1},
		pairWSMasked(0x88, 0), pairWSMasked(0x88, 3, 237), pairWSMasked(0x88, 3, 247),
		pairWSMasked(0x88, 7, 208), pairWSMasked(0x88, 3, 232, 0xc0, 0x80),
	} {
		b := &pairWSBuffer{}
		b.in.Write(bad)
		b.in.Write(pairWSMasked(0x82, 42))
		ws := &pairWSConn{Conn: b, r: bufio.NewReader(b)}
		for range 2 {
			if _, err := ws.Read(make([]byte, 1)); err == nil {
				t.Errorf("invalid frame %d accepted or resumed", i)
			}
		}
		if _, err := ws.Write([]byte{1}); err == nil || b.out.Len() != 0 {
			t.Fatal("wrote after framing error")
		}
	}
	for _, cut := range [][]byte{nil, {0x82}, {0x82, 0xfe, 1}, {0x82, 0x81, 0}, {0x82, 0x81, 0, 0, 0, 0}, {0x89, 0x81, 0, 0, 0, 0}} {
		b := &pairWSBuffer{}
		b.in.Write(cut)
		ws := &pairWSConn{Conn: b, r: bufio.NewReader(b)}
		if _, err := io.ReadAll(ws); err == nil {
			t.Fatal("truncation treated as clean close")
		}
	}
}

func TestPairWireWSLimitsAndPartialWrite(t *testing.T) {
	for _, frames := range [][]byte{
		pairWSMasked(0x82, 42),
		bytes.Repeat([]byte{0x8a, 0}, 65),
		{2, 1, 42, 0x80, 127, 0, 0, 0, 0, 0, 16, 0, 0},
		append([]byte{2, 1, 42}, bytes.Repeat([]byte{0, 1, 42}, 1024)...),
	} {
		b := &pairWSBuffer{}
		b.in.Write(frames)
		b.in.Write([]byte{0x88, 0})
		ws := &pairWSConn{Conn: b, r: bufio.NewReader(b), client: true}
		if _, err := io.ReadAll(ws); err == nil {
			t.Fatal("ignored mask, idle, message or fragment limit")
		}
	}
	b := &pairWSBuffer{short: true}
	b.in.Write(pairWSMasked(0x82, 1))
	ws := &pairWSConn{Conn: b, r: bufio.NewReader(b)}
	if _, err := ws.Write([]byte{1}); err != io.ErrShortWrite {
		t.Fatal("short write ignored")
	}
	b.short = false
	if _, err := ws.Read(make([]byte, 1)); err == nil {
		t.Fatal("read after short write")
	}
	if _, err := ws.Write([]byte{1}); err == nil || b.out.Len() != 1 {
		t.Fatal("resumed partial frame")
	}
}
