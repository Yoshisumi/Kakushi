package main

import (
	"context"
	"crypto/sha256"
	"errors"
	"fmt"
	"net/http"
	"os"
	"os/exec"
	"runtime"
	"strconv"
	"strings"
	"syscall"
	"time"
)

type engine struct {
	cmd                *exec.Cmd
	done               chan struct{}
	ip, device, secret string
	runtimeHash        [sha256.Size]byte
	panel              *http.Server
	url                string
}

func (e *engine) alive() bool {
	if e == nil {
		return false
	}
	select {
	case <-e.done:
		return false
	default:
		return true
	}
}

// Verify both transparent sockets belong to this exact child. Concord can
// continue running when a single port or only the UDP bind has failed.
func ownsSockets(pid int) bool {
	tproxy := fmt.Sprintf("00000000:%04X", tproxyPort)
	return ownsListeners(pid, map[string][]string{
		"tcp": {tproxy, controllerSocket},
		"udp": {tproxy},
	})
}

var controllerSocket = fmt.Sprintf("0100007F:%04X", controllerPort)

func ownsListeners(pid int, required map[string][]string) bool {
	dir := "/proc/" + strconv.Itoa(pid) + "/fd/"
	fds, err := os.ReadDir(dir)
	if err != nil {
		return false
	}
	owned := make(map[string]bool)
	for _, fd := range fds {
		link, _ := os.Readlink(dir + fd.Name())
		if strings.HasPrefix(link, "socket:[") {
			owned[link] = true
		}
	}
	for proto, ports := range required {
		b, err := os.ReadFile("/proc/net/" + proto)
		if err != nil {
			return false
		}
		found := map[string]bool{}
		for _, line := range strings.Split(string(b), "\n") {
			f := strings.Fields(line)
			if len(f) < 10 || !owned["socket:["+f[9]+"]"] {
				continue
			}
			if (proto == "tcp" && f[3] == "0A") || (proto == "udp" && f[3] == "07") {
				found[f[1]] = true
			}
		}
		for _, p := range ports {
			if !found[p] {
				return false
			}
		}
	}
	return true
}

func (e *engine) ready() bool {
	return e.alive() && ownsSockets(e.cmd.Process.Pid) && e.controllerReady()
}

// Never forward controller credentials or a profile to a redirect or proxy.
var controllerClient = http.Client{
	Transport:     &http.Transport{DisableKeepAlives: true, DisableCompression: true},
	CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
}

func (e *engine) controllerReady() bool {
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	req, _ := http.NewRequestWithContext(ctx, "GET", "http://"+controller+"/version", nil)
	req.Header.Set("Authorization", "Bearer "+e.secret)
	r, err := controllerClient.Do(req)
	if err != nil {
		return false
	}
	r.Body.Close()
	return r.StatusCode == 200 && e.alive()
}

func (e *engine) close() {
	if e == nil {
		return
	}
	if e.panel != nil {
		e.panel.Close()
	}
	if e.alive() {
		e.cmd.Process.Signal(syscall.SIGTERM)
		select {
		case <-e.done:
		case <-time.After(8 * time.Second):
			e.cmd.Process.Kill()
			<-e.done
		}
	}
	os.Remove(runDir + "/runtime.yaml")
	os.Remove(runDir + "/core/config.yaml")
}

// DNS policies can require GeoSite even when there are no GEOSITE rules.
// Concord may replace working copies; never link to another service.
func seedDatabases(data, home string) error {
	for _, name := range []string{"geoip.metadb", "GeoSite.dat", "ASN.mmdb"} {
		seed, working := data+"/"+name, home+"/"+name
		if _, err := os.Lstat(working); !errors.Is(err, os.ErrNotExist) {
			continue
		}
		st, err := os.Lstat(seed)
		if errors.Is(err, os.ErrNotExist) {
			continue
		}
		fail := fmt.Errorf("无法载入本地数据库 %s", name)
		if err != nil || !st.Mode().IsRegular() || st.Size() == 0 || st.Size() > 64<<20 {
			return fail
		}
		db, err := os.ReadFile(seed)
		if err != nil || atomicWrite(working, db) != nil {
			return fail
		}
	}
	return nil
}

func startEngine(ctx context.Context, device string, raw []byte) (*engine, error) {
	ip := lanIPv4(device)
	if ip == "" {
		return nil, errors.New("LAN 接口没有可用的私有 IPv4 地址")
	}
	e := &engine{device: device, ip: ip, secret: randomKey(), done: make(chan struct{})}
	config, err := renderProfile(raw, e.secret)
	if err != nil {
		return nil, err
	}
	if err := seedDatabases(dataDir, runDir+"/core"); err != nil {
		return nil, err
	}
	name := runDir + "/runtime.yaml"
	if atomicWrite(name, config) != nil {
		return nil, errors.New("无法写入运行配置")
	}
	e.runtimeHash = sha256.Sum256(config)
	e.cmd = exec.Command(executable, "run", "-d", runDir+"/core", "-c", name)
	e.cmd.SysProcAttr = &syscall.SysProcAttr{Pdeathsig: syscall.SIGKILL}
	// Linux ties PDEATHSIG to the launching thread, not just the process.
	started := make(chan error, 1)
	go func() {
		runtime.LockOSThread()
		defer runtime.UnlockOSThread()
		defer close(e.done)
		err := e.cmd.Start()
		started <- err
		if err == nil {
			e.cmd.Wait()
		}
	}()
	if <-started != nil {
		os.Remove(name)
		return nil, errors.New("无法启动 Concord")
	}
	ok := false
	defer func() {
		if !ok {
			e.close()
		}
	}()
	timeout := time.NewTimer(90 * time.Second)
	defer timeout.Stop()
	ticker := time.NewTicker(300 * time.Millisecond)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-e.done:
			return nil, errors.New("Concord 提前退出，请检查配置")
		case <-timeout.C:
			return nil, fmt.Errorf("Concord 未就绪，请检查 TCP/UDP %d 和控制端口", tproxyPort)
		case <-ticker.C:
			if !e.ready() {
				continue
			}
			e.panel, e.url, err = servePanel(device, ip, e.secret, func() int { return e.cmd.Process.Pid })
			if err != nil {
				return nil, err
			}
			ok = true
			return e, nil
		}
	}
}
