package main

import (
	"encoding/json"
	"testing"
)

func TestTLSMixedTermination(t *testing.T) {
	for _, bad := range []string{"", "udp", "client-auth-type", "private-key", "listen", "users"} {
		l := map[string]any{"type": "mixed", "listen": "192.168.1.1", "port": 12345, "udp": false, "certificate": "/etc/nikki/run/tls/cert.pem", "private-key": "/etc/nikki/run/tls/key.pem"}
		if bad != "" {
			l[bad] = "../unsafe"
		}
		cfg := map[string]any{"listeners": []any{l}, "authentication": []any{"demo:" + randomKey()}}
		if err := adaptBridge(cfg); bad != "" {
			if err == nil {
				t.Fatal(bad)
			}
			continue
		} else if err != nil {
			t.Fatal(err)
		}
		raw, _ := json.Marshal(cfg)
		s, err := readBridge(raw)
		if err != nil || s == nil || s.Address != "192.168.1.1:12345" || s.Key != fullHome+"/tls/key.pem" {
			t.Fatal("mapping")
		}
		in := cfg["listeners"].([]any)[0].(map[string]any)
		if in["listen"] != "127.0.0.1" || in["port"] != bridgePort || in["certificate"] != nil || in["private-key"] != nil {
			t.Fatal("plaintext exposure")
		}
	}
}
