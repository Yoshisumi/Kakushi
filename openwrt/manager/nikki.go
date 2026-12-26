// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted from OpenWrt-nikki by Joseph Mory and contributors, GPL-3.0-or-later:
// https://github.com/nikkinikki-org/OpenWrt-nikki/tree/2f47af550bc2562f103b4966f494e456b0e0b931/nikki/files
// nikki.init (post-mixin TUN policy), ucode/mixin.uc and scripts/include.sh.
// Kakushi applies these settings after expansion and validates with Concord.
package main

import (
	"context"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"unicode"
)

func readConversionSource(path string, max int64) ([]byte, error) {
	fail := errors.New("配置文件不可用或超出大小限制")
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() || info.Size() <= 0 || info.Size() > max {
		return nil, fail
	}
	f, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return nil, fail
	}
	defer f.Close()
	current, err := f.Stat()
	if err != nil || !os.SameFile(info, current) {
		return nil, fail
	}
	data, err := io.ReadAll(io.LimitReader(f, info.Size()+1))
	if err != nil || int64(len(data)) != info.Size() {
		return nil, fail
	}
	return data, nil
}

func controllerSecret(value any) string {
	s, _ := value.(string)
	if s != strings.TrimSpace(s) || strings.IndexFunc(s, unicode.IsControl) >= 0 {
		return ""
	}
	return s
}

// Concord supports a single top-level TUN, not a named tun listener. The
// router owns the routes even if the input requests automatic installation.
func runtimeTun(src map[string]any) error {
	tun, ok := profileFields(src["tun"])
	if !ok {
		return errInvalidProfile
	}
	listeners, ok := src["listeners"].([]any)
	if !ok && src["listeners"] != nil {
		return errInvalidProfile
	}
	keep := listeners[:0]
	promoted := false
	for _, item := range listeners {
		listener, ok := profileFields(item)
		if !ok || item == nil {
			return errInvalidProfile
		}
		kind, _ := listener["type"].(string)
		if !strings.EqualFold(kind, "tun") {
			keep = append(keep, item)
			continue
		}
		if promoted || tun["enable"] == true || listener["proxy"] != nil && listener["proxy"] != "" ||
			listener["rule"] != nil && listener["rule"] != "" {
			return errors.New("Concord 仅支持一个使用主规则的 TUN")
		}
		promoted = true
		delete(listener, "name")
		delete(listener, "type")
		for k, v := range listener {
			tun[k] = v
		}
		tun["enable"] = true
	}
	if listeners != nil {
		src["listeners"] = keep
	}
	if src["tun"] != nil || promoted {
		tun["device"] = "kakushi"
		tun["auto-route"] = false
		tun["auto-redirect"] = false
		tun["auto-detect-interface"] = false
		tun["disable-icmp-forwarding"] = true
		delete(tun, "file-descriptor")
		src["tun"] = tun
	}
	return nil
}

// Keep relative provider resources in Concord's home. A migrated absolute
// Nikki path must never make the two services share a writable cache.
func runtimeProviders(src map[string]any) error {
	bad := errors.New("提供者路径必须位于运行目录内，且不能指向配置或数据库")
	for _, key := range []string{"proxy-providers", "rule-providers"} {
		providers, _ := src[key].(map[string]any)
		for _, item := range providers {
			p := item.(map[string]any)
			if p["path"] == nil || p["path"] == "" {
				continue
			}
			path, ok := p["path"].(string)
			if !ok || strings.ContainsAny(path, "\\\x00") {
				return bad
			}
			path = strings.TrimPrefix(strings.TrimPrefix(path, "/etc/nikki/run/"), fullHome+"/")
			if !filepath.IsLocal(path) {
				return bad
			}
			for _, part := range strings.Split(path, "/") {
				if part != "." && strings.HasPrefix(part, ".") {
					return bad
				}
			}
			switch strings.ToLower(filepath.Clean(path)) {
			case ".", "config.yaml", "candidate.yaml", "cache.db", "fake-ip.cache", "geoip.metadb",
				"country.mmdb", "geoip.db", "geosite.dat", "asn.mmdb":
				return bad
			}
			p["path"] = path
		}
	}
	return nil
}

// This entry point is exclusively for the administrator's post-mixin file.
// Downloads and the standalone converter must use renderFiltered instead.
func renderRuntime(raw []byte, previous string) ([]byte, error) {
	root, src, err := parseProfile(raw, fullLimit)
	if err != nil {
		return nil, err
	}
	if err := runtimeTun(src); err != nil {
		return nil, err
	}
	if err := runtimeProviders(src); err != nil {
		return nil, err
	}
	secret := controllerSecret(previous)
	if secret == "" {
		secret = controllerSecret(src["secret"])
	}
	if secret == "" {
		secret = randomKey()
	}
	dst := map[string]any{"external-controller": controller, "secret": secret}
	for _, k := range strings.Fields(`port socks-port mixed-port redir-port tproxy-port allow-lan bind-address
		lan-allowed-ips lan-disallowed-ips authentication skip-auth-prefixes listeners tunnels ss-config
		vmess-config tuic-server mode log-level ipv6 unified-delay tcp-concurrent disable-keep-alive
		keep-alive-idle keep-alive-interval find-process-mode interface-name routing-mark global-ua
		hosts dns sniffer tun profile proxies proxy-groups proxy-providers rule-providers rules sub-rules
		geo-auto-update geo-update-interval memory-watchdog memory-limit memory-safety-margin memory-report-only`) {
		if v, ok := src[k]; ok {
			dst[k] = v
		}
	}
	if src["geox-url"] != nil {
		geo, ok := profileFields(src["geox-url"])
		if !ok {
			return nil, errInvalidProfile
		}
		// Concord always reads an MMDB. A .dat URL is not an MMDB fallback.
		delete(geo, "geoip")
		dst["geox-url"] = geo
	}
	if err := adaptBridge(dst); err != nil {
		return nil, err
	}
	return marshalProfile(root, dst, fullLimit)
}

// Publish exactly the bytes checked by -t. Link creates a new standalone
// output atomically, including when the destination appeared during -t.
func publishConversion(ctx context.Context, dest string, data []byte, replace bool, check func(context.Context, string) error) error {
	fail := errors.New("无法写入转换结果，请检查路径、权限或目标文件是否已存在")
	if st, err := os.Lstat(dest); err == nil {
		if !replace || !st.Mode().IsRegular() {
			return fail
		}
	} else if !os.IsNotExist(err) {
		return fail
	}
	tmp, err := os.CreateTemp(filepath.Dir(dest), ".kakushi-*.yaml")
	if err != nil {
		return fail
	}
	path := tmp.Name()
	defer os.Remove(path)
	_, err = tmp.Write(data)
	if err == nil {
		err = tmp.Sync()
	}
	if closeErr := tmp.Close(); err != nil || closeErr != nil {
		return fail
	}
	if err := check(ctx, path); err != nil {
		return err
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	if replace {
		err = os.Rename(path, dest)
	} else {
		err = os.Link(path, dest)
	}
	if err != nil {
		return fail
	}
	return nil
}

func convertRuntime(ctx context.Context, src, dest string) error {
	if dir, err := filepath.EvalSymlinks(fullHome); dest != fullCandidate || err != nil || dir != fullHome {
		return errors.New("运行配置目标路径无效")
	}
	raw, err := readConversionSource(src, fullLimit)
	if err != nil {
		return err
	}
	var previous string
	if old, err := readConversionSource(fullConfig, fullLimit); err == nil {
		previous, _ = readControllerSecret(old, true)
	}
	data, err := renderRuntime(raw, previous)
	if err != nil {
		return err
	}
	bridge, err := readBridge(data)
	if err != nil {
		return err
	}
	if bridge != nil {
		if _, err := bridge.load(); err != nil {
			return err
		}
	}
	return publishConversion(ctx, dest, data, true, checkConcord)
}

func convertFile(ctx context.Context, src, dest string) error {
	raw, err := readConversionSource(src, profileLimit)
	if err != nil {
		return err
	}
	data, err := renderFiltered(raw, "")
	if err != nil {
		return err
	}
	return publishConversion(ctx, dest, data, false, checkConcord)
}
