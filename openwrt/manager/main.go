// Kakushi's procd supervisor and rpcd exec plugin. Only the supervisor owns
// Concord and changes the network; rpcd never builds a shell command.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"os/signal"
	"strings"
	"sync"
	"syscall"
	"time"
)

const socket = runDir + "/control.sock"
const pausedFile = runDir + "/paused"
const methods = `{"status":{},"save":{"device":"","enabled":true},"action":{"op":""},"import":{"yaml":"","url":""},"upload":{"id":"","offset":0,"data":"","last":true},"dashboard":{}}`

type request struct {
	Method, Op, Device, YAML, URL string
	Enabled                       bool
	File, Digest                  string
	ID, Data                      string
	Offset                        int
	Last                          bool
	Session                       string `json:"ubus_rpc_session,omitempty"`
	automatic                     bool
}

type status struct {
	Running      bool   `json:"running"`
	Active       bool   `json:"active"`
	Paused       bool   `json:"paused"`
	Enabled      bool   `json:"enabled"`
	Configured   bool   `json:"configured"`
	Busy         bool   `json:"busy"`
	Transferring bool   `json:"transferring"`
	Device       string `json:"device"`
	Panel        string `json:"panel"`
	Error        string `json:"error"`
}

type result struct {
	OK    bool   `json:"ok"`
	Error string `json:"error,omitempty"`
	URL   string `json:"url,omitempty"`
}

func fail(msg string) result { return result{Error: msg} }

type manager struct {
	// jobs serializes lifecycle transitions; status stays readable while a
	// subscription downloads or the core waits for provider initialization.
	jobs          sync.Mutex
	mu            sync.Mutex
	state         status
	engine        *engine
	panelURL      string
	ctx           context.Context
	waitingForLAN bool // accessed only under jobs
	upload        uploadBuffer
	transfers     sync.WaitGroup
	probeFailures int
}

func uciGet(k string) string {
	b, _ := exec.Command("uci", "-q", "get", "kakushi.main."+k).Output()
	return strings.TrimSpace(string(b))
}

func saveSettings(device string, enabled bool) error {
	if !lanName.MatchString(device) || lanIPv4(device) == "" {
		return errors.New("请选择有效的局域网接口")
	}
	flag := "0"
	if enabled {
		flag = "1"
	}
	cmd := exec.Command("uci", "batch")
	cmd.Stdin = strings.NewReader("set kakushi.main.device=" + device + "\nset kakushi.main.enabled=" + flag + "\ncommit kakushi\n")
	if cmd.Run() != nil || uciGet("device") != device || uciGet("enabled") != flag {
		return errors.New("无法保存 UCI 设置")
	}
	return nil
}

func (m *manager) snapshot() status {
	m.mu.Lock()
	defer m.mu.Unlock()
	s := m.state
	s.Busy = s.Busy || s.Transferring
	if p := currentPanel.Load(); p != nil {
		s.Panel = p.version
	}
	_, err := os.Stat(profilePath)
	s.Configured = err == nil
	return s
}

func (m *manager) setEngine(e *engine, active bool) {
	m.engine = e
	m.probeFailures = 0
	m.mu.Lock()
	defer m.mu.Unlock()
	m.panelURL = ""
	if e != nil {
		m.panelURL = e.url
	}
	m.state.Running = e.alive()
	m.state.Active = active
	m.state.Paused = m.state.Running && !active
}

func (m *manager) stop() error {
	if err := networkOff(); err != nil {
		return errors.New("无法完整撤销接管，请检查 nftables 与策略路由")
	}
	m.engine.close()
	m.setEngine(nil, false)
	return nil
}

// Pausing never sends a signal to Concord and never changes its profile.
func (m *manager) pause(manual bool) error {
	if !m.engine.alive() {
		return errors.New("内核尚未运行")
	}
	if err := networkOff(); err != nil {
		return errors.New("无法完整撤销接管，请检查网络规则")
	}
	m.setEngine(m.engine, false)
	// A procd respawn in the same boot must not silently resume capture.
	if manual && atomicWrite(pausedFile, []byte("1\n")) != nil {
		return errors.New("已暂停，但无法保存本次开机的暂停状态")
	}
	return nil
}

func (m *manager) resume() error {
	e := m.engine
	if !e.ready() || lanIPv4(e.device) != e.ip {
		return errors.New("内核或接口未就绪，请重启连接")
	}
	if err := networkOn(e.device); err != nil {
		m.setEngine(e, networkActive(e.device))
		return errors.New("接管失败，请检查策略路由冲突及 kmod-nft-tproxy")
	}
	m.setEngine(e, true)
	os.Remove(pausedFile)
	return nil
}

func (m *manager) perform(q request) error {
	s := m.snapshot()
	switch q.Method {
	case "save":
		if s.Running && s.Device != q.Device {
			return errors.New("请先停止内核再切换接口")
		}
		if err := saveSettings(q.Device, q.Enabled); err != nil {
			return err
		}
		if !q.Enabled {
			m.waitingForLAN = false
		}
		m.mu.Lock()
		m.state.Device = q.Device
		m.state.Enabled = q.Enabled
		m.mu.Unlock()
		return nil
	case "import":
		if len(q.URL) > 2048 {
			return errors.New("订阅地址过长")
		}
		return importProfile(m.ctx, q.YAML, q.URL)
	case "local-panel":
		return updatePanel(m.ctx, q.File, q.Digest)
	case "action":
		switch q.Op {
		case "update":
			return updatePanel(m.ctx, "", "")
		case "pause":
			return m.pause(true)
		case "resume":
			return m.resume()
		case "stop":
			m.waitingForLAN = false
			if err := m.stop(); err != nil {
				return err
			}
			os.Remove(pausedFile)
			return nil
		case "start", "start-paused", "restart":
			m.waitingForLAN = false
			if q.Op == "start-paused" && s.Running {
				return m.pause(true)
			}
			if q.Op == "start" && s.Running {
				return nil
			}
			if q.automatic && lanIPv4(s.Device) == "" {
				m.waitingForLAN = true
				return errors.New("等待 LAN 接口就绪")
			}
			raw, err := os.ReadFile(profilePath)
			if err != nil {
				return errors.New("请先导入配置")
			}
			if err = validate(m.ctx, raw, randomKey()); err != nil {
				return err
			}
			if err = m.stop(); err != nil {
				return err
			}
			e, err := startEngine(m.ctx, s.Device, raw)
			if err != nil {
				return err
			}
			m.setEngine(e, false)
			if q.Op == "start-paused" {
				return m.pause(true)
			}
			if s.Paused {
				return nil
			}
			if _, err := os.Stat(pausedFile); !errors.Is(err, os.ErrNotExist) {
				return nil
			}
			return m.resume()
		}
	}
	return errors.New("未知操作")
}

func (m *manager) handle(q request) any {
	if q.Method == "status" {
		return m.snapshot()
	}
	if q.Method == "dashboard" {
		m.mu.Lock()
		defer m.mu.Unlock()
		if m.panelURL == "" || currentPanel.Load() == nil {
			return fail("面板尚未就绪")
		}
		return result{OK: true, URL: m.panelURL}
	}
	if q.Method == "upload" {
		m.mu.Lock()
		raw, err := m.upload.append(q, time.Now())
		m.mu.Unlock()
		if err != nil {
			return fail(err.Error())
		}
		if !q.Last {
			return result{OK: true}
		}
		q = request{Method: "import", YAML: string(raw)}
		clear(raw)
	}
	if !m.jobs.TryLock() {
		return fail("正在处理其他操作")
	}
	if m.ctx.Err() != nil || (m.snapshot().Transferring && !(q.Method == "action" && (q.Op == "pause" || q.Op == "stop"))) {
		m.jobs.Unlock()
		return fail("正在处理其他操作")
	}
	transfer := q.Method == "import" || q.Method == "local-panel" || (q.Method == "action" && q.Op == "update")
	m.mu.Lock()
	if transfer {
		m.state.Transferring = true
	} else {
		m.state.Busy = true
	}
	m.state.Error = ""
	m.mu.Unlock()
	// Slow downloads and candidate validation must not block the watchdog,
	// pause or stop. No other job may replace the profile or start the core.
	if transfer {
		m.transfers.Add(1)
		m.jobs.Unlock()
	}
	job := func() result {
		if transfer {
			defer m.transfers.Done()
		} else {
			defer m.jobs.Unlock()
		}
		err := m.perform(q)
		m.mu.Lock()
		defer m.mu.Unlock()
		if transfer {
			m.state.Transferring = false
		} else {
			m.state.Busy = false
		}
		if err != nil {
			m.state.Error = err.Error()
			return fail(m.state.Error)
		}
		return result{OK: true}
	}
	if q.Method == "save" || q.Method == "local-panel" {
		return job()
	}
	go job()
	return result{OK: true}
}

func (m *manager) monitor() {
	m.mu.Lock()
	m.upload.expire(time.Now())
	m.mu.Unlock()
	if !m.jobs.TryLock() {
		return
	}
	if m.waitingForLAN && lanIPv4(m.snapshot().Device) != "" {
		m.jobs.Unlock()
		m.handle(request{Method: "action", Op: "start", automatic: true})
		return
	}
	defer m.jobs.Unlock()
	e := m.engine
	if e == nil {
		return
	}
	msg := ""
	if !e.alive() || e.ip != lanIPv4(e.device) {
		msg = "内核已退出或接口地址变化，请重新启动"
		if err := m.stop(); err != nil {
			msg = err.Error()
		}
	} else if m.snapshot().Active {
		if networkActive(e.device) && ownsSockets(e.cmd.Process.Pid) {
			if e.controllerReady() {
				m.probeFailures = 0
				return
			}
			m.probeFailures++
			if m.probeFailures < 3 {
				return
			}
		}
		msg = "接管规则或内核监听异常，已暂停"
		if err := m.pause(false); err != nil {
			msg = err.Error()
		}
	}
	if msg != "" {
		m.mu.Lock()
		m.state.Error = msg
		m.mu.Unlock()
	}
}

func serve() error {
	for _, dir := range []string{runDir, dataDir, runDir + "/core"} {
		if err := os.MkdirAll(dir, 0700); err != nil {
			return err
		}
		st, err := os.Lstat(dir)
		if err != nil || !st.IsDir() || os.Chmod(dir, 0700) != nil {
			return errors.New("目录不可用")
		}
	}
	lock, err := os.OpenFile(runDir+"/lock", os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return err
	}
	defer lock.Close()
	if err = syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		return err
	}
	ctx, cancel := signal.NotifyContext(context.Background(), syscall.SIGTERM, syscall.SIGINT)
	defer cancel()
	m := manager{ctx: ctx}
	m.state.Device = uciGet("device")
	if !lanName.MatchString(m.state.Device) {
		m.state.Device = "br-lan"
	}
	m.state.Enabled = uciGet("enabled") == "1"
	if networkOff() != nil {
		m.state.Error = "遗留规则未能清理，请检查网络"
	}
	initPanel()
	os.Remove(socket)
	l, err := net.Listen("unix", socket)
	if err != nil {
		return err
	}
	defer l.Close()
	if m.state.Enabled && m.state.Error == "" {
		m.handle(request{Method: "action", Op: "start", automatic: true})
	}
	go func() {
		for {
			c, err := l.Accept()
			if err != nil {
				return
			}
			go func() {
				defer c.Close()
				c.SetDeadline(time.Now().Add(15 * time.Second))
				var q request
				if json.NewDecoder(io.LimitReader(c, 4<<20)).Decode(&q) == nil && ctx.Err() == nil {
					json.NewEncoder(c).Encode(m.handle(q))
				}
			}()
		}
	}()
	tick := time.NewTicker(3 * time.Second)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			l.Close()
			m.jobs.Lock()
			defer m.jobs.Unlock()
			defer m.transfers.Wait()
			if err := m.stop(); err != nil {
				m.engine.close()
				return err
			}
			return nil
		case <-tick.C:
			m.monitor()
		}
	}
}

func call(q request) result {
	offline := fail("Kakushi 管理服务未运行")
	c, err := net.DialTimeout("unix", socket, time.Second)
	if err != nil {
		return offline
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(15 * time.Second))
	var raw json.RawMessage
	if json.NewEncoder(c).Encode(q) != nil || json.NewDecoder(c).Decode(&raw) != nil {
		return offline
	}
	if q.Method == "status" {
		fmt.Println(string(raw))
		return result{OK: true}
	}
	var r result
	if json.Unmarshal(raw, &r) != nil {
		return offline
	}
	return r
}

func main() {
	syscall.Umask(0077)
	os.Setenv("PATH", "/usr/sbin:/usr/bin:/sbin:/bin")
	args := os.Args[1:]
	switch {
	case len(args) == 1 && args[0] == "pair-rpc":
		json.NewEncoder(os.Stdout).Encode(pairRPC())
	case len(args) == 1 && args[0] == "pair-serve":
		if pairServe() != nil {
			os.Exit(1)
		}
	case len(args) == 1 && args[0] == "serve-tls":
		if serveBridge() != nil {
			os.Exit(1)
		}
	case len(args) == 3 && (args[0] == "convert" || args[0] == "convert-runtime"):
		fn := convertFile
		if args[0] == "convert-runtime" {
			fn = convertRuntime
		}
		if fn(context.Background(), args[1], args[2]) != nil {
			fmt.Fprintln(os.Stderr, "Concord 配置转换或校验失败")
			os.Exit(1)
		}
	case len(args) == 1 && (args[0] == "panel-serve" || args[0] == "api" || args[0] == "hot-reload" || args[0] == "update-panel"):
		if fullCommand(args) != nil {
			os.Exit(1)
		}
	case len(args) == 1 && args[0] == "ready":
		if !runtimeReady() {
			os.Exit(1)
		}
	case len(args) == 1 && args[0] == "list":
		fmt.Println(methods)
	case len(args) == 1 && args[0] == "serve":
		if serve() != nil {
			os.Exit(1)
		}
	case len(args) == 2 && args[0] == "call":
		var q request
		if json.NewDecoder(io.LimitReader(os.Stdin, 4<<20)).Decode(&q) != nil || args[1] == "local-panel" {
			json.NewEncoder(os.Stdout).Encode(fail("无效请求"))
			return
		}
		q.Method = args[1]
		r := call(q)
		if q.Method != "status" || !r.OK {
			json.NewEncoder(os.Stdout).Encode(r)
		}
	case len(args) == 3 && args[0] == "install-panel" && strings.HasPrefix(args[1], "/") && len(args[2]) == 64:
		if updatePanel(context.Background(), args[1], args[2]) != nil {
			fmt.Fprintln(os.Stderr, "面板校验或安装失败")
			os.Exit(1)
		}
	default:
		os.Exit(2)
	}
}
