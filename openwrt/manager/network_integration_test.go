//go:build linux

package main

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"
)

// KAKUSHI_NETNS_TEST=1 go test -count=1 -run '^TestLANIntegration$' -v .
// Run the entire child test process in new user and network namespaces. Never
// unshare a single Go thread or fall back to the caller's network on failure.
func TestLANIntegration(t *testing.T) {
	if os.Getenv("KAKUSHI_NETNS_TEST") != "1" {
		t.Skip("set KAKUSHI_NETNS_TEST=1 to run isolated Linux integration tests")
	}
	ns := func(name string) string {
		id, err := os.Readlink("/proc/self/ns/" + name)
		if err != nil {
			t.Fatal(err)
		}
		return id
	}
	if os.Getenv("KAKUSHI_NETNS_PARENT") == "" {
		cmd := exec.Command("unshare", "-Urn", "--", os.Args[0], "-test.run=^TestLANIntegration$", "-test.v")
		cmd.Env = append(os.Environ(), "KAKUSHI_NETNS_PARENT="+ns("user")+","+ns("net"))
		if out, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("unshare: %v\n%s", err, out)
		} else {
			t.Logf("%s", out)
		}
		return
	}
	u, n, ok := strings.Cut(os.Getenv("KAKUSHI_NETNS_PARENT"), ",")
	links, err := net.Interfaces()
	if !ok || u == ns("user") || n == ns("net") || os.Geteuid() != 0 || err != nil ||
		len(links) != 1 || links[0].Name != "lo" || links[0].Flags&net.FlagUp != 0 {
		t.Fatal("refusing to run outside a fresh user and network namespace")
	}
	t.Logf("isolated: %s %s, only loopback (down)", ns("user"), ns("net"))
	t.Setenv("PATH", "/usr/sbin:/usr/bin:/bin")
	network := lanNetwork{filepath.Join(t.TempDir(), "network.json"), runNetworkCommand}
	run := func(command string, args ...string) string {
		t.Helper()
		out, err := runNetworkCommand("", "/usr/sbin/"+command, args...)
		if err != nil {
			t.Fatal(err)
		}
		return out
	}
	ip := func(args string) string { return run("ip", strings.Fields(args)...) }
	nft := func(cmd string) string { return run("nft", cmd) }
	must := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	ip("link set lo up")
	for _, name := range []string{"lan", "other"} {
		ip("link add br-" + name + " type veth peer name peer-" + name)
		ip("link set br-" + name + " up")
		ip("link set peer-" + name + " up")
	}
	ip("addr add 192.168.1.1/24 dev br-lan")
	ip("addr add 192.168.2.1/24 dev br-other")
	ip("addr add 8.8.4.4/32 dev lo")
	ip("-4 rule add pref 120 fwmark 0x100/0xff00 lookup 100")
	nft(`add table inet fw4
add chain inet fw4 before { type filter hook prerouting priority -150; policy accept; }
add rule inet fw4 before meta mark set 0x1234
add rule inet fw4 before ip daddr 9.9.9.9 meta mark set 0x55001234
add chain inet fw4 after { type filter hook prerouting priority -148; policy accept; }
add counter inet fw4 seen
add counter inet fw4 proxied
add rule inet fw4 after meta mark 0x4b001234 counter name proxied
add rule inet fw4 after meta nfproto ipv4 counter name seen`)
	rules := ip("-4 -N -o rule show")
	routes := ip("-4 -N -o route show table all")
	checkOff := func() {
		t.Helper()
		if network.active("br-lan") || strings.Contains(nft("list tables ip"), "kakushi") ||
			ip("-4 -N -o rule show") != rules || ip("-4 -N -o route show table all") != routes {
			t.Fatal("unexpected objects after cleanup")
		}
		if _, err := os.Stat(network.journal); !os.IsNotExist(err) {
			t.Fatal("journal left behind")
		}
	}
	must(network.on("br-lan"))
	must(network.on("br-lan"))
	if !network.active("br-lan") || network.active("br-other") {
		t.Fatal("active interface mismatch")
	}
	if !strings.Contains(ip("-4 route get 8.8.8.8 from 192.168.1.2 iif br-lan mark 0x4b001234"), "dev lo table 17893") {
		t.Fatal("marked LAN traffic not routed locally")
	}
	testLANPackets(t, run, network)
	must(network.off())
	checkOff()
	must(network.on("br-lan"))
	ip("link del br-lan")
	must(network.off()) // ip rule reports iif br-lan [detached]
	if ip("-4 -N -o rule show") != rules || strings.Contains(ip("-4 -N -o route show table all"), "table 17893") {
		t.Fatal("policy remained after interface removal")
	}
	t.Run("foreign table", func(t *testing.T) {
		nft("add table ip kakushi")
		before := nft("list table ip kakushi")
		if network.on("br-other") == nil || network.off() != nil || before != nft("list table ip kakushi") {
			t.Fatal("foreign table conflict")
		}
		nft("delete table ip kakushi")
	})
	t.Run("inverse mark", func(t *testing.T) {
		ip("-4 rule add pref 100 not fwmark 0/0xff000000 lookup 100")
		before := ip("-4 -N -o rule show")
		err := network.on("br-other")
		must(network.off())
		if err == nil || before != ip("-4 -N -o rule show") {
			t.Error("negated mark conflict")
		}
		ip("-4 rule del pref 100 not fwmark 0/0xff000000 lookup 100")
	})
	t.Run("foreign rule", func(t *testing.T) {
		must(network.on("br-other"))
		nft("add rule ip kakushi intercept ip protocol icmp accept")
		before := nft("list table ip kakushi")
		if network.active("br-other") || network.off() == nil || before != nft("list table ip kakushi") {
			t.Fatal("foreign rule conflict")
		}
	})
}

// Send IPv4 packets directly through a veth pair. No default route, name
// resolution, forwarding, physical interfaces or sysctl changes are needed.
func testLANPackets(t *testing.T, run func(string, ...string) string, network lanNetwork) {
	t.Helper()
	lc := net.ListenConfig{Control: func(_, _ string, c syscall.RawConn) error {
		var sockErr error
		if err := c.Control(func(fd uintptr) {
			sockErr = syscall.SetsockoptInt(int(fd), syscall.IPPROTO_IP, syscall.IP_TRANSPARENT, 1)
		}); err != nil {
			return err
		}
		return sockErr
	}}
	tcp, err := lc.Listen(context.Background(), "tcp4", "0.0.0.0:27893")
	if err != nil {
		t.Fatal(err)
	}
	defer tcp.Close()
	udp, err := lc.ListenPacket(context.Background(), "udp4", "0.0.0.0:27893")
	if err != nil {
		t.Fatal(err)
	}
	defer udp.Close()
	fd, err := syscall.Socket(syscall.AF_PACKET, syscall.SOCK_DGRAM, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer syscall.Close(fd)
	counter := func(name string) int {
		var j struct {
			Nftables []struct{ Counter struct{ Packets int } }
		}
		out := run("nft", "-j", "list", "counter", "inet", "fw4", name)
		if json.Unmarshal([]byte(out), &j) != nil || len(j.Nftables) != 2 {
			t.Fatal("missing fw4 test counter")
		}
		return j.Nftables[1].Counter.Packets
	}
	probe := func(link, dst string, proto byte, intercepted bool) {
		t.Helper()
		peer, err := net.InterfaceByName("peer-" + link)
		if err != nil {
			t.Fatal(err)
		}
		dev, err := net.InterfaceByName("br-" + link)
		if err != nil {
			t.Fatal(err)
		}
		to := syscall.SockaddrLinklayer{Ifindex: peer.Index, Halen: 6}
		to.Protocol = binary.NativeEndian.Uint16([]byte{0x08, 0x00})
		copy(to.Addr[:], dev.HardwareAddr)
		p := make([]byte, 40)
		p[0], p[3], p[8], p[9] = 0x45, 40, 64, proto
		copy(p[12:16], []byte{192, 168, 1, 2})
		copy(p[16:20], net.ParseIP(dst).To4())
		binary.BigEndian.PutUint16(p[20:], 31415)
		binary.BigEndian.PutUint16(p[22:], 443)
		switch proto {
		case syscall.IPPROTO_TCP:
			p[32], p[33] = 0x50, 0x02 // SYN
			binary.BigEndian.PutUint16(p[36:], lanChecksum(p[12:], uint32(proto)+20))
		case syscall.IPPROTO_UDP:
			p[25] = 20 // UDP length; checksum optional for IPv4
		case syscall.IPPROTO_ICMP:
			p[20], p[21], p[22], p[23] = 8, 0, 0, 0 // echo request
			binary.BigEndian.PutUint16(p[22:], lanChecksum(p[20:], 0))
		}
		binary.BigEndian.PutUint16(p[10:], lanChecksum(p[:20], 0))
		seen, marked := counter("seen"), counter("proxied")
		if err := syscall.Sendto(fd, p, 0, &to); err != nil {
			t.Fatal(err)
		}
		deadline := time.Now().Add(time.Second)
		for counter("seen") == seen {
			if time.Now().After(deadline) {
				t.Fatal("veth packet missing at prerouting")
			}
			time.Sleep(time.Millisecond)
		}
		if got := counter("proxied") == marked+1; got != intercepted {
			t.Fatalf("%s to %s proto %d: intercepted=%t", link, dst, proto, got)
		}
	}
	probe("lan", "8.8.8.8", syscall.IPPROTO_UDP, true)
	udp.SetReadDeadline(time.Now().Add(time.Second))
	if _, _, err := udp.ReadFrom(make([]byte, 64)); err != nil {
		t.Fatalf("UDP not delivered to transparent socket: %v", err)
	}
	probe("lan", "8.8.8.8", syscall.IPPROTO_TCP, true)
	probe("lan", "8.8.8.8", syscall.IPPROTO_ICMP, false)
	probe("lan", "9.9.9.9", syscall.IPPROTO_UDP, false)
	probe("lan", "8.8.4.4", syscall.IPPROTO_UDP, false)
	probe("lan", "10.0.0.1", syscall.IPPROTO_TCP, false)
	probe("other", "8.8.8.8", syscall.IPPROTO_UDP, false)
	if err := tcp.Close(); err != nil {
		t.Fatal(err)
	}
	probe("lan", "1.1.1.1", syscall.IPPROTO_TCP, false)
	if err := network.off(); err != nil {
		t.Fatal(err)
	}
	probe("lan", "8.8.8.8", syscall.IPPROTO_UDP, false)
}

func lanChecksum(b []byte, sum uint32) uint16 {
	for len(b) >= 2 {
		sum += uint32(binary.BigEndian.Uint16(b))
		b = b[2:]
	}
	for sum > 0xffff {
		sum = sum>>16 + sum&0xffff
	}
	return ^uint16(sum)
}
