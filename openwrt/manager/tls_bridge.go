package main

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"
)

// Concord 1a5fa60 rejects certificate + private-key on a mixed listener.
// Terminate TLS on the original LAN socket, not on a public plaintext port.
// Concord still owns the named mixed inbound, user auth and proxy selection.
const bridgePort = 19133
const bridgeKey = "x-kakushi-tls"

var errBridge = errors.New("TLS Mixed 监听配置不兼容或证书不可用")

type bridgeSpec struct {
	Address     string
	Certificate string
	Key         string
}

func bridgeFile(value any) (string, error) {
	path, ok := value.(string)
	if !ok {
		return "", errBridge
	}
	path = strings.TrimPrefix(strings.TrimPrefix(path, "/etc/nikki/run/"), fullHome+"/")
	if !filepath.IsLocal(path) || filepath.Clean(path) != path || strings.HasPrefix(path, ".") {
		return "", errBridge
	}
	return fullHome + "/" + path, nil
}
func adaptBridge(dst map[string]any) error {
	list, _ := dst["listeners"].([]any)
	for i, entry := range list {
		l, ok := profileFields(entry)
		if !ok {
			return errBridge
		}
		if l["type"] != "mixed" && l["type"] != "http" && l["type"] != "socks" {
			continue
		}
		if l["certificate"] == nil && l["private-key"] == nil {
			continue
		}
		if dst[bridgeKey] != nil || l["udp"] != false && l["type"] != "http" || l["users"] != nil || l["client-auth-type"] != nil || l["client-auth-cert"] != nil || l["ech-key"] != nil || l["reality-config"] != nil || dst["skip-auth-prefixes"] != nil || dst["lan-allowed-ips"] != nil || dst["lan-disallowed-ips"] != nil {
			return errBridge
		}
		auth, _ := dst["authentication"].([]any)
		if len(auth) == 0 {
			return errBridge
		}
		for _, a := range auth {
			v, _ := a.(string)
			u, p, _ := strings.Cut(v, ":")
			if u == "" || p == "" {
				return errBridge
			}
		}
		ip, _ := l["listen"].(string)
		addr := net.ParseIP(ip)
		port, ok := l["port"].(int)
		if !ok || port < 1 || port > 65535 || addr == nil || !addr.IsPrivate() || addr.To4() == nil {
			return errBridge
		}
		cert, err := bridgeFile(l["certificate"])
		if err != nil {
			return err
		}
		key, err := bridgeFile(l["private-key"])
		if err != nil {
			return err
		}
		dst[bridgeKey] = bridgeSpec{fmt.Sprintf("%s:%d", ip, port), cert, key}
		delete(l, "certificate")
		delete(l, "private-key")
		l["listen"] = "127.0.0.1"
		l["port"] = bridgePort
		list[i] = l
	}
	return nil
}
func readBridge(raw []byte) (*bridgeSpec, error) {
	var c struct {
		Spec *bridgeSpec `json:"x-kakushi-tls"`
	}
	if json.Unmarshal(raw, &c) != nil {
		return nil, errBridge
	}
	return c.Spec, nil
}
func (s bridgeSpec) load() (*tls.Certificate, error) {
	for _, path := range []string{s.Certificate, s.Key} {
		clean, err := bridgeFile(path)
		if err != nil || clean != path {
			return nil, errBridge
		}
		real, err := filepath.EvalSymlinks(path)
		if err != nil || real != path {
			return nil, errBridge
		}
		st, err := os.Stat(path)
		if err != nil || !st.Mode().IsRegular() || st.Size() > 1<<20 {
			return nil, errBridge
		}
	}
	c, err := tls.LoadX509KeyPair(s.Certificate, s.Key)
	if err != nil {
		return nil, errBridge
	}
	return &c, nil
}
func bridgeReady() bool {
	pid := controllerPID()
	return ownsListeners(pid, map[string][]string{"tcp": {fmt.Sprintf("0100007F:%04X", bridgePort)}})
}

// A healthy controller alone is not sufficient if the LAN TLS socket
// couldn't be bound. Check both halves against their procd owners.
func (s bridgeSpec) ready() bool {
	raw, err := readConversionSource(runDir+"/tls.pid", 32)
	if err != nil {
		return false
	}
	pid, err := strconv.Atoi(strings.TrimSpace(string(raw)))
	if err != nil || pid <= 0 {
		return false
	}
	addr, err := net.ResolveTCPAddr("tcp4", s.Address)
	if err != nil || addr.IP.To4() == nil {
		return false
	}
	ip := addr.IP.To4()
	socket := fmt.Sprintf("%02X%02X%02X%02X:%04X", ip[3], ip[2], ip[1], ip[0], addr.Port)
	return ownsListeners(pid, map[string][]string{"tcp": {socket}}) && bridgeReady()
}

func (s bridgeSpec) relay(client net.Conn) {
	defer client.Close()
	cert, err := s.load()
	if err != nil {
		return
	}
	secure := tls.Server(client, &tls.Config{MinVersion: tls.VersionTLS12, Certificates: []tls.Certificate{*cert}})
	client.SetDeadline(time.Now().Add(10 * time.Second))
	if secure.Handshake() != nil || !bridgeReady() {
		return
	}
	client.SetDeadline(time.Time{})
	up, err := net.DialTimeout("tcp4", fmt.Sprintf("127.0.0.1:%d", bridgePort), 3*time.Second)
	if err != nil {
		return
	}
	defer up.Close()
	done := make(chan struct{})
	go func() { io.Copy(up, secure); up.(*net.TCPConn).CloseWrite(); close(done) }()
	io.Copy(secure, up)
	secure.CloseWrite()
	client.Close()
	<-done
}
func serveBridge() error {
	raw, _, err := readFullConfig(fullConfig)
	if err != nil {
		return err
	}
	s, err := readBridge(raw)
	if err != nil || s == nil {
		return errBridge
	}
	if _, err = s.load(); err != nil {
		return err
	}
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	listener, err := net.Listen("tcp4", s.Address)
	if err != nil {
		return errBridge
	}
	defer listener.Close()
	go func() { <-ctx.Done(); listener.Close() }()
	slots := make(chan struct{}, 128)
	for {
		client, err := listener.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return nil
			}
			return errBridge
		}
		select {
		case slots <- struct{}{}:
			go func() { defer func() { <-slots }(); s.relay(client) }()
		default:
			client.Close()
		}
	}
}
