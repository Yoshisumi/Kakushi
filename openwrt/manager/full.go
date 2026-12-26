package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"time"
	"unicode/utf8"

	"gopkg.in/yaml.v3"
)

const (
	fullHome      = dataDir + "/run"
	fullConfig    = fullHome + "/config.yaml"
	fullCandidate = fullHome + "/candidate.yaml"
	dashboardFile = runDir + "/dashboard"
	fullLimit     = 10 << 20
)

var (
	errFullConfig = errors.New("运行配置不可用或控制器设置无效")
	errController = errors.New("Concord 控制器未就绪")
	errRollback   = errors.New("热重载失败，无法确认已回滚，请检查内核")
	errFullAPI    = errors.New("不支持的控制器请求")
)

// Only take credentials from an unambiguous top-level mapping. In particular,
// folded duplicates and YAML merges must not change which controller we trust.
func fullSecret(raw []byte) (string, error) {
	return readControllerSecret(raw, false)
}

// Only conversion may inherit a credential from the previous release.
// Runtime checks and authenticated calls require the current loopback address.
func readControllerSecret(raw []byte, migrating bool) (string, error) {
	var doc yaml.Node
	dec := yaml.NewDecoder(bytes.NewReader(raw))
	if !utf8.Valid(raw) || dec.Decode(&doc) != nil || dec.Decode(new(yaml.Node)) != io.EOF ||
		len(doc.Content) != 1 || doc.Content[0].Kind != yaml.MappingNode {
		return "", errFullConfig
	}
	fields := doc.Content[0].Content
	var addr, secret string
	for i := 0; i < len(fields); i += 2 {
		k, v := fields[i], fields[i+1]
		if k.Kind != yaml.ScalarNode || k.ShortTag() != "!!str" || k.Value == "<<" {
			return "", errFullConfig
		}
		switch profileKey(k.Value) {
		case "external-controller":
			if k.Value != "external-controller" || addr != "" || v.Kind != yaml.ScalarNode || v.ShortTag() != "!!str" ||
				(v.Value != controller && !(migrating && v.Value == "127.0.0.1:19090")) {
				return "", errFullConfig
			}
			addr = v.Value
		case "secret":
			if k.Value != "secret" || secret != "" || v.Kind != yaml.ScalarNode || v.ShortTag() != "!!str" ||
				controllerSecret(v.Value) == "" {
				return "", errFullConfig
			}
			secret = v.Value
		case "external-controller-tls", "external-controller-unix", "external-controller-pipe":
			if v.Kind != yaml.ScalarNode || v.Value != "" && v.ShortTag() != "!!null" {
				return "", errFullConfig
			}
		}
	}
	if addr == "" || secret == "" {
		return "", errFullConfig
	}
	return secret, nil
}

func readFullConfig(path string) ([]byte, string, error) {
	raw, err := readConversionSource(path, fullLimit)
	if err != nil {
		return nil, "", errFullConfig
	}
	secret, err := fullSecret(raw)
	return raw, secret, err
}

// procd owns the standalone process. Pin requests, including rollback, to the
// same executable and PID so another listener cannot collect a profile.
func controllerPID() int {
	b, err := readConversionSource(runDir+"/kakushi.pid", 32)
	if err != nil {
		return 0
	}
	pid, err := strconv.Atoi(strings.TrimSpace(string(b)))
	if err != nil || pid < 1 {
		return 0
	}
	bin, err := os.Stat(executable)
	if err != nil {
		return 0
	}
	proc, err := os.Stat("/proc/" + strconv.Itoa(pid) + "/exe")
	if err != nil || !os.SameFile(bin, proc) {
		return 0
	}
	return pid
}

func ownsController(pid int) bool {
	return pid > 0 && ownsListeners(pid, map[string][]string{"tcp": {controllerSocket}})
}

func runtimeReady() bool {
	raw, secret, err := readFullConfig(fullConfig)
	if err != nil {
		return false
	}
	bridge, err := readBridge(raw)
	if err != nil || bridge != nil && !bridge.ready() {
		return false
	}
	call := localController(context.Background(), controllerPID(), secret)
	return call(http.MethodGet, "/version", nil) == http.StatusOK
}

type controllerCall func(method, path string, body []byte) int

func localController(ctx context.Context, pid int, secret string) controllerCall {
	return func(method, path string, body []byte) int {
		if secret == "" || !ownsController(pid) {
			return 0
		}
		timeout := 3 * time.Second
		if method == http.MethodPut {
			timeout = 90 * time.Second
		}
		requestCtx, cancel := context.WithTimeout(ctx, timeout)
		defer cancel()
		req, err := http.NewRequestWithContext(requestCtx, method, "http://"+controller+path, bytes.NewReader(body))
		if err != nil {
			return 0
		}
		req.Header.Set("Authorization", "Bearer "+secret)
		req.Header.Set("Content-Type", "application/json")
		resp, err := controllerClient.Do(req)
		if err != nil {
			return 0
		}
		resp.Body.Close()
		return resp.StatusCode
	}
}

func putProfile(call controllerCall, raw []byte) int {
	body, err := json.Marshal(struct {
		Payload string `json:"payload"`
	}{string(raw)})
	// The controller bounds the complete JSON envelope to 64 MiB.
	if err != nil || len(body) > 64<<20 {
		return 0
	}
	return call(http.MethodPut, "/configs", body)
}

func workingMatches(path string, want []byte) bool {
	b, err := readConversionSource(path, fullLimit)
	return err == nil && bytes.Equal(b, want)
}

func reloadFull(path string, old, next []byte, before string, call controllerCall) error {
	after, err := fullSecret(next)
	if err != nil || before != after {
		return errors.New("热重载需保留控制器地址和密钥")
	}
	ready := func() bool { return call(http.MethodGet, "/version", nil) == http.StatusOK }
	return exchangeProfile(path, old, next, call, ready, nil)
}

// Concord saves the exact replacement bytes by atomic rename of the working
// config before replying 204. A lost reply can therefore be a committed PUT.
// Only the child supervisor has a separate -c file to publish after validation.
func exchangeProfile(path string, old, next []byte, call controllerCall, ready func() bool, publish func() error) error {
	if !ready() || !workingMatches(path, old) {
		return errController
	}
	status := putProfile(call, next)
	if status == http.StatusNoContent && ready() && workingMatches(path, next) && (publish == nil || publish() == nil) {
		return nil
	}
	if status == http.StatusBadRequest && workingMatches(path, old) && ready() {
		return errors.New("Concord 拒绝热重载，已保留原配置")
	}
	if putProfile(call, old) == http.StatusNoContent && ready() && workingMatches(path, old) {
		return errors.New("热重载失败，已回滚")
	}
	// Preserve the last known good startup file even if the child exited.
	if workingMatches(path, next) && !bytes.Equal(old, next) {
		if atomicWrite(path, old) != nil {
			return errors.New("热重载失败，无法恢复启动配置")
		}
	}
	return errRollback
}

func fullHotReload(ctx context.Context) error {
	dir, err := os.OpenFile(fullHome, os.O_RDONLY|syscall.O_DIRECTORY|syscall.O_NOFOLLOW, 0)
	if err != nil {
		return errFullConfig
	}
	defer dir.Close()
	if syscall.Flock(int(dir.Fd()), syscall.LOCK_EX|syscall.LOCK_NB) != nil {
		return errors.New("正在重载配置")
	}
	old, secret, err := readFullConfig(fullConfig)
	if err != nil {
		return err
	}
	next, err := readConversionSource(fullCandidate, fullLimit)
	if err != nil {
		return errFullConfig
	}
	before, err := readBridge(old)
	after, nextErr := readBridge(next)
	if err != nil || nextErr != nil || (before == nil) != (after == nil) || (before != nil && *before != *after) {
		return errors.New("更换 TLS 监听需要重启服务")
	}
	if ctx.Err() != nil {
		return ctx.Err()
	}
	// Concord's commit can outlive a disconnected client. Once started,
	// finish verification or rollback under the per-request deadlines.
	call := localController(context.WithoutCancel(ctx), controllerPID(), secret)
	return reloadFull(fullConfig, old, next, secret, call)
}

func fullPanel(ctx context.Context) error {
	bad := errors.New("无法初始化面板运行目录")
	if os.MkdirAll(runDir, 0700) != nil {
		return bad
	}
	dir, err := os.OpenFile(runDir, os.O_RDONLY|syscall.O_DIRECTORY|syscall.O_NOFOLLOW, 0)
	if err != nil {
		return bad
	}
	defer dir.Close()
	if syscall.Flock(int(dir.Fd()), syscall.LOCK_EX|syscall.LOCK_NB) != nil || dir.Chmod(0700) != nil {
		return bad
	}
	if err := os.Remove(dashboardFile); err != nil && !errors.Is(err, os.ErrNotExist) {
		return bad
	}
	_, secret, err := readFullConfig(fullConfig)
	if err != nil {
		return err
	}
	device := uciGet("device")
	if device == "" {
		device = "br-lan"
	}
	if !lanName.MatchString(device) {
		return errors.New("局域网接口无效")
	}
	initPanel()
	if currentPanel.Load() == nil {
		return panelError
	}
	panel, url, err := servePanel(device, lanIPv4(device), secret, controllerPID)
	if err != nil {
		return err
	}
	defer panel.Close()
	if atomicWrite(dashboardFile, []byte(url)) != nil {
		return bad
	}
	defer os.Remove(dashboardFile)
	<-ctx.Done()
	return nil
}

// Nikki's only callNikkiAPI invocation is updateDashboard. Concord explicitly
// returns 501 for /upgrade/*; use the independently verified panel installer.
func fullAPI(ctx context.Context, in io.Reader, out io.Writer, call controllerCall, update func(context.Context, string, string) error) error {
	var q struct{ Method, Path, Query, Body string }
	b, err := io.ReadAll(io.LimitReader(in, 4097))
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	if err != nil || len(b) > 4096 || dec.Decode(&q) != nil || dec.Decode(new(any)) != io.EOF ||
		q.Method != http.MethodPost || q.Path != "/upgrade/ui" || q.Body != "" || q.Query != "" {
		return errFullAPI
	}
	if call(q.Method, q.Path, nil) != http.StatusNotImplemented {
		return errController
	}
	if err := update(ctx, "", ""); err != nil {
		return err
	}
	return json.NewEncoder(out).Encode(map[string]bool{"success": true})
}

func fullCommand(args []string) error {
	if len(args) != 1 {
		return errFullAPI
	}
	ctx, cancel := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer cancel()
	switch args[0] {
	case "hot-reload":
		return fullHotReload(ctx)
	case "panel-serve":
		return fullPanel(ctx)
	case "update-panel":
		return updatePanel(ctx, "", "")
	case "api":
		_, secret, err := readFullConfig(fullConfig)
		if err != nil {
			return err
		}
		return fullAPI(ctx, os.Stdin, os.Stdout, localController(ctx, controllerPID(), secret), updatePanel)
	default:
		return errFullAPI
	}
}
