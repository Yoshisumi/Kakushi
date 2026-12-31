package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/netip"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"syscall"

	"gopkg.in/yaml.v3"
)

func concordFakeIPRoutes(root *yaml.Node) ([]string, error) {
	routes := make([]string, 0, 2)
	d := overrideChild(root, "dns")
	if fieldValue(d, "enhanced-mode") != "fake-ip" {
		return routes, nil
	}
	for i, key := range []string{"fake-ip-range", "fake-ip-range6"} {
		cidr := fieldValue(d, key)
		if cidr == "" || i == 1 && (!flag(root, "ipv6") || !flag(d, "ipv6")) {
			continue
		}
		prefix, err := netip.ParsePrefix(cidr)
		if err != nil || prefix.Addr().Is4() != (i == 0) || prefix.Addr().Is4In6() {
			return nil, errOverride
		}
		routes = append(routes, prefix.Masked().String())
	}
	if len(routes) == 0 {
		return nil, errOverride
	}
	return routes, nil
}

// Keep in sync with the config.general check. Do not hash passwords or
// include any part of the local account list in the public preview.
func authDigest(root *yaml.Node) string {
	policy := sha256.New()
	if users := overrideChild(root, "authentication"); users != nil {
		for _, v := range users.Content {
			name, _, _ := strings.Cut(v.Value, ":")
			io.WriteString(policy, name+"\x00")
		}
	}
	for _, key := range aclFields {
		policy.Write([]byte{0})
		if list := overrideChild(root, key); list != nil {
			for _, v := range list.Content {
				io.WriteString(policy, v.Value+"\x00")
			}
		}
	}
	return fmt.Sprintf("%x", policy.Sum(nil))
}

func prepareProfile(r command) response {
	root, fail := loadProfile(r, filepath.Join(r.Directory, "config.yaml"))
	if fail != nil {
		return fail
	}
	count := func(key string) int { return len(overrideChild(root, key).Content) }
	http, socks, mixed := portValue(root, "port"), portValue(root, "socks-port"), portValue(root, "mixed-port")
	summary := response{
		"mode": fieldValue(root, "mode"), "ipv6": flag(root, "ipv6"), "dns": fieldValue(overrideChild(root, "dns"), "enhanced-mode"),
		"sniff": flag(overrideChild(root, "sniffer"), "enable"), "tcp": flag(root, "tcp-concurrent"), "delay": flag(root, "unified-delay"),
		"process": fieldValue(root, "find-process-mode"), "encrypted": false,
		"port": http, "socks": socks, "mixed": mixed, "local": http > 0 || socks > 0 || mixed > 0,
		"nodes": count("proxies"), "groups": count("proxy-groups"), "rules": count("rules"),
		"providers": (count("proxy-providers") + count("rule-providers")) / 2,
	}
	if r.Action == "preview" {
		if fail := preflight(root, r); fail != nil {
			return fail
		}
		return summary
	}
	home := r.Runtime
	if r.Action != "concord" || !filepath.IsAbs(home) || filepath.Clean(home) != home || home == r.Directory ||
		filepath.Base(home) != filepath.Base(r.Directory) || filepath.Base(filepath.Dir(home)) != "concord" {
		return response{"error": "profile"}
	}
	for _, dir := range []string{home, r.Directory} {
		if real, err := filepath.EvalSymlinks(dir); err != nil || real != dir {
			return response{"error": "profile"}
		}
	}
	sources, err := concordSources(root, r.Directory)
	if err != nil {
		return response{"error": "concord_resource"}
	}
	if err := addGlobalGeo(sources, r.ResourceDirectory, home); err != nil {
		return response{"error": "concord_geo_file"}
	}
	external := 0
	for _, key := range []string{"proxy-providers", "rule-providers"} {
		items := overrideChild(root, key).Content
		for i := 1; i < len(items); i += 2 {
			if fieldValue(items[i], "type") != "inline" {
				external++
			}
		}
	}
	summary["externalProviders"] = external
	summary["builtinGlobal"] = true
	for _, g := range overrideChild(root, "proxy-groups").Content {
		if fieldValue(g, "name") == "GLOBAL" {
			summary["builtinGlobal"] = false
			break
		}
	}
	if summary["local"] == true {
		summary["authPolicy"] = authDigest(root)
	}
	routes, err := concordFakeIPRoutes(root)
	if err != nil {
		return response{"error": "profile"}
	}
	summary["fakeIpRoutes"] = routes
	// Only the trusted runtime request may add transparent listeners, never
	// user YAML, a subscription, a preview, or a generic override.
	if r.TransparentPort != 0 || r.ResolverPort != 0 {
		available := func(port int) bool {
			return port >= 1024 && port <= 65535 && port != http && port != socks && port != mixed
		}
		if !available(r.TransparentPort) || r.ResolverPort != 0 &&
			(!available(r.ResolverPort) || r.ResolverPort == r.TransparentPort) {
			return response{"error": "ports"}
		}
		setField(root, "tproxy-port", &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!int", Value: fmt.Sprint(r.TransparentPort)})
		if r.ResolverPort != 0 {
			setField(overrideChild(root, "dns"), "listen", scalar(fmt.Sprintf("127.0.0.1:%d", r.ResolverPort)))
		}
	}
	if r.GeoSource != "" {
		if err := androidGeoSource(root, r.GeoSource); err != nil {
			return response{"error": "profile"}
		}
	}
	out, err := yaml.Marshal(root)
	if err != nil || len(out) > 32<<20 {
		return response{"error": "profile"}
	}
	target := filepath.Join(home, "config.yaml")
	if _, err := concordRegular(target); err != nil {
		return response{"error": "read"}
	}
	if err := prepareConcordResources(sources, home); err != nil {
		switch err {
		case errProviderFile:
			return response{"error": "concord_provider_file"}
		case errGeoFile:
			return response{"error": "concord_geo_file"}
		default:
			return response{"error": "concord_snapshot"}
		}
	}
	staged, err := stageConcord(home, bytes.NewReader(out), int64(len(out)))
	if err != nil {
		return response{"error": "read"}
	}
	defer os.Remove(staged)
	if concordStaging.publish(staged, target) != nil {
		return response{"error": "read"}
	}
	return summary
}

func stageConcord(home string, input io.Reader, size int64) (string, error) {
	tmp, err := concordStaging.create(home)
	if err != nil {
		return "", err
	}
	n, err := io.Copy(tmp, io.LimitReader(input, size+1))
	closeErr := tmp.Close()
	if err != nil || closeErr != nil || n != size {
		os.Remove(tmp.Name())
		return "", errors.New("staging failed")
	}
	return tmp.Name(), nil
}

var errConcordResource = errors.New("unavailable local resource")
var errSourceRead = errors.New("cannot read snapshot source")
var errProviderFile = errors.New("unavailable provider file")
var errGeoFile = errors.New("unavailable geographic database")

func providerSources(root *yaml.Node) (map[string]string, error) {
	// HTTP caches are owned by Concord and keyed by URL, never by a path
	// supplied by a subscription. A file source gets a detached, read-only
	// snapshot and cannot refer to a sibling profile or the AGE key store.
	sources := make(map[string]string)
	for _, field := range []string{"proxy-providers", "rule-providers"} {
		entries := overrideChild(root, field).Content
		for i := 1; i < len(entries); i += 2 {
			p := entries[i]
			name := fieldValue(p, "path")
			removeField(p, "path")
			kind := fieldValue(p, "type")
			switch strings.ToLower(kind) {
			case "file":
				dest := fmt.Sprintf("local-%x", sha256.Sum256([]byte(name)))
				sources[dest] = name
				setField(p, "path", scalar(dest))
			case "http", "inline":
			default:
				return nil, errConcordResource
			}
		}
	}
	return sources, nil
}

type concordSource struct {
	dir, name string
	global    bool
}

func concordSources(root *yaml.Node, dir string) (map[string]concordSource, error) {
	providers, err := providerSources(root)
	if err != nil {
		return nil, err
	}
	sources := make(map[string]concordSource)
	for dest, name := range providers {
		sources[dest] = concordSource{dir: dir, name: name}
	}
	entries, err := os.ReadDir(dir)
	if err != nil {
		return nil, err
	}
	// ReadDir sorts by name. Match ProfileStore: first alias wins.
	for _, file := range entries {
		if file.IsDir() {
			continue
		}
		var dest string
		switch strings.ToLower(file.Name()) {
		case "country.mmdb", "geoip.mmdb", "geoip.metadb", "geoip.db":
			dest = "Country.mmdb"
		case "asn.mmdb":
			dest = "ASN.mmdb"
		case "geosite.dat":
			dest = "GeoSite.dat"
		default:
			continue
		}
		if _, exists := sources[dest]; !exists {
			sources[dest] = concordSource{dir: dir, name: file.Name()}
		}
	}
	return sources, nil
}

// Only the Android runtime request selects these endpoints. Never modify the
// stored subscription. Periodic updates belong to the connected Android job.
func androidGeoSource(root *yaml.Node, source string) error {
	base := ""
	switch source {
	case "github":
		base = "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/"
	case "mirror":
		base = "https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@release/"
	case "jsd-cf":
		base = "https://testingcf.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@release/"
	case "manual":
		// Empty URLs leave local files usable but cannot initiate an HTTP request.
	default:
		return errGeoFile
	}
	urls := mapping()
	for _, item := range [][2]string{{"geosite", "geosite.dat"}, {"mmdb", "geoip.metadb"}, {"asn", "GeoLite2-ASN.mmdb"}} {
		url := ""
		if base != "" {
			url = base + item[1]
		}
		setField(urls, item[0], scalar(url))
	}
	setField(root, "geox-url", urls)
	setField(root, "geo-auto-update", &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!bool", Value: "false"})
	return nil
}

var globalGeoPointer = regexp.MustCompile(`^[01]:(github|mirror|jsd-cf|manual)$`)

// ProfileStore.snapshot pins the selected slots until startup completes.
// A marker may select only one of two fixed basenames, never a provider path.
func addGlobalGeo(sources map[string]concordSource, dir, home string) error {
	if dir == "" {
		return nil
	}
	if dir != filepath.Join(filepath.Dir(filepath.Dir(home)), "global-geo") {
		return errGeoFile
	}
	info, err := os.Lstat(dir)
	if os.IsNotExist(err) {
		return nil
	}
	if err != nil || !info.IsDir() {
		return errGeoFile
	}
	for _, dest := range []string{"Country.mmdb", "ASN.mmdb", "GeoSite.dat"} {
		if _, manual := sources[dest]; manual {
			continue
		}
		path := filepath.Join(dir, dest+".current")
		marker, err := concordRegular(path)
		if err != nil {
			return errGeoFile
		}
		if marker == nil {
			continue
		}
		f, err := concordOpen(path, marker)
		if err != nil {
			return errGeoFile
		}
		data, err := io.ReadAll(io.LimitReader(f, 9))
		f.Close()
		if err != nil {
			return errGeoFile
		}
		// An incomplete regular slot is not installed. Match GlobalGeoStore
		// and let the core use its own cache until a fresh download commits.
		if !globalGeoPointer.Match(data) {
			continue
		}
		name := string(data[:1]) + "-" + dest
		slot, err := concordRegular(filepath.Join(dir, name))
		if err != nil {
			return errGeoFile
		}
		if slot == nil || slot.Size() == 0 || slot.Size() > 128<<20 {
			continue
		}
		sources[dest] = concordSource{dir: dir, name: name, global: true}
	}
	return nil
}

func concordRegular(path string) (os.FileInfo, error) {
	info, err := os.Lstat(path)
	if os.IsNotExist(err) {
		return nil, nil
	}
	if err != nil || !info.Mode().IsRegular() {
		return nil, errConcordResource
	}
	return info, nil
}

func concordOpen(path string, info os.FileInfo) (*os.File, error) {
	f, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return nil, errConcordResource
	}
	if current, err := f.Stat(); err != nil || !os.SameFile(info, current) {
		f.Close()
		return nil, errConcordResource
	}
	return f, nil
}

func validResourceName(name string) bool {
	if !filepath.IsLocal(name) || strings.ContainsAny(name, "\\\x00") {
		return false
	}
	for _, part := range strings.Split(name, "/") {
		if (part != "." && strings.HasPrefix(part, ".")) || part == "cache.db" || part == "config.yaml" {
			return false
		}
	}
	return true
}

func openLocalSource(dir, name string, remaining *int64) (*os.File, os.FileInfo, error) {
	if !filepath.IsAbs(dir) || filepath.Clean(dir) != dir || !validResourceName(name) {
		return nil, nil, errConcordResource
	}
	source := filepath.Join(dir, name)
	if real, err := filepath.EvalSymlinks(source); err != nil || real != source {
		return nil, nil, errConcordResource
	}
	info, err := concordRegular(source)
	if err != nil || info == nil || info.Size() <= 0 || info.Size() > *remaining {
		return nil, nil, errConcordResource
	}
	*remaining -= info.Size()
	f, err := concordOpen(source, info)
	return f, info, err
}

func stageConcordSource(dir, home, name, current string, remaining *int64) (string, string, error) {
	f, info, err := openLocalSource(dir, name, remaining)
	if err != nil {
		return "", "", errSourceRead
	}
	defer f.Close()
	hash := sha256.New()
	if current != "" {
		if n, err := io.Copy(hash, io.LimitReader(f, info.Size()+1)); err != nil || n != info.Size() {
			return "", "", errSourceRead
		}
		if strings.HasSuffix(current, fmt.Sprintf(":%x", hash.Sum(nil))) {
			return "", current, nil
		}
		if _, err := f.Seek(0, io.SeekStart); err != nil {
			return "", "", errSourceRead
		}
		hash.Reset()
	}
	tmp, err := stageConcord(home, io.TeeReader(f, hash), info.Size())
	if err != nil {
		return "", "", err
	}
	staged, err := concordRegular(tmp)
	if err != nil || staged == nil {
		os.Remove(tmp)
		return "", "", errConcordResource
	}
	return tmp, concordFingerprint(staged, hash.Sum(nil)), nil
}

// A write-ahead record covers both sides of an interrupted rename. Only
// generated basenames may be reconciled. Never infer ownership from a name
// alone: Concord may replace a database, even in place.
type concordRecord struct {
	Old, Next, Cache string
	PreviousCache    string `json:",omitempty"`
}

var concordDestination = regexp.MustCompile(`^(Country\.mmdb|GeoSite\.dat|ASN\.mmdb|local-[0-9a-f]{64})$`)

// Concord sorts raw filenames before matching ASCII aliases. An old cache
// such as GEOSITE.DAT can win over GeoSite.dat. Journal that exact target,
// including when an interrupted backup has temporarily moved it away.
func earlierGeoAlias(name string) string {
	for _, dest := range []string{"Country.mmdb", "GeoSite.dat", "ASN.mmdb"} {
		if name < dest && len(name) == len(dest) && strings.EqualFold(name, dest) {
			return dest
		}
	}
	return ""
}

func selectGeoTargets(home string, sources map[string]concordSource, records map[string]concordRecord) error {
	first := make(map[string]string)
	consider := func(name string) {
		if kind := earlierGeoAlias(name); kind != "" && (first[kind] == "" || name < first[kind]) {
			first[kind] = name
		}
	}
	for name := range records {
		consider(name)
	}
	entries, err := os.ReadDir(home)
	if err != nil {
		return errConcordResource
	}
	for _, entry := range entries {
		if !entry.IsDir() {
			consider(entry.Name())
		}
	}
	for kind, target := range first {
		if source, ok := sources[kind]; ok {
			delete(sources, kind)
			sources[target] = source
		}
	}
	return nil
}

func concordFingerprint(info os.FileInfo, digest []byte) string {
	return fmt.Sprintf("%d:%x", info.Sys().(*syscall.Stat_t).Ino, digest)
}

func concordDigest(path string, info os.FileInfo) (string, error) {
	if info == nil {
		return "", nil
	}
	f, err := concordOpen(path, info)
	if err != nil {
		return "", err
	}
	defer f.Close()
	hash := sha256.New()
	if n, err := io.Copy(hash, io.LimitReader(f, 512<<20+1)); err != nil || n != info.Size() || n > 512<<20 {
		return "", errConcordResource
	}
	return concordFingerprint(info, hash.Sum(nil)), nil
}

func prepareConcordResources(sources map[string]concordSource, home string) error {
	marker := filepath.Join(home, ".kakushi-snapshots-v1")
	records := make(map[string]concordRecord)
	const limit = 4 << 20
	info, err := concordRegular(marker)
	if err != nil {
		return err
	}
	if info != nil {
		f, err := concordOpen(marker, info)
		if err != nil {
			return err
		}
		data, err := io.ReadAll(io.LimitReader(f, limit+1))
		f.Close()
		if err != nil || len(data) > limit || json.Unmarshal(data, &records) != nil || records == nil {
			return errConcordResource
		}
	}
	if err := selectGeoTargets(home, sources, records); err != nil {
		return err
	}
	for dest := range sources {
		if _, ok := records[dest]; !ok {
			records[dest] = concordRecord{}
		}
	}
	remaining := int64(512 << 20)
	var changes []func() error
	// Stage both manifests before touching live resources. The first makes
	// interrupted publication recoverable; the second retires old identities
	// immediately, before Concord can reuse a removed inode for a download.
	final := make(map[string]concordRecord)
	for dest, record := range records {
		if !concordDestination.MatchString(dest) && earlierGeoAlias(dest) == "" {
			return errConcordResource
		}
		target := filepath.Join(home, dest)
		info, err := concordRegular(target)
		if err != nil {
			return err
		}
		digest, err := concordDigest(target, info)
		if err != nil {
			return err
		}
		owned := digest != "" && (digest == record.Old || digest == record.Next)
		cache := filepath.Join(home, ".kakushi-original-"+dest)
		saved, err := concordRegular(cache)
		if err != nil {
			return errConcordResource
		}
		original, err := concordDigest(cache, saved)
		if err != nil || saved != nil && original != record.Cache && original != record.PreviousCache {
			return errConcordResource
		}
		source, wanted := sources[dest]
		if !wanted {
			if owned || (info == nil && saved != nil) {
				if saved != nil {
					changes = append(changes, func() error { return os.Rename(cache, target) })
				} else {
					changes = append(changes, func() error { return os.Remove(target) })
				}
				records[dest] = concordRecord{Old: digest, Cache: original}
			} else if saved == nil {
				delete(records, dest)
			} else {
				final[dest] = concordRecord{Cache: original}
			}
			continue
		}
		entry := concordRecord{Cache: original}
		if owned {
			entry.Old = digest
		}
		budget := &remaining
		// Shared databases have their own per-file limit. They must not
		// consume a profile's existing budget for manual files/providers.
		if source.global {
			limit := int64(128 << 20)
			budget = &limit
		}
		tmp, next, err := stageConcordSource(source.dir, home, source.name, entry.Old, budget)
		if err == errSourceRead {
			if strings.HasPrefix(dest, "local-") {
				return errProviderFile
			}
			return errGeoFile
		}
		if err != nil {
			return err
		}
		if tmp != "" {
			defer os.Remove(tmp)
		}
		entry.Next = next
		if !owned && info != nil {
			// Android forbids hard links for ordinary apps. Move the download
			// within the same private directory, preserving its fingerprint.
			// The journal is published first: a missing target with a saved
			// original can resume installation or restore it on the next run.
			if saved == nil || !os.SameFile(saved, info) {
				// Concord may have refreshed a managed database itself. Keep
				// its latest download for restoration, accepting either side
				// of the backup rename until the final manifest is committed.
				if saved != nil {
					if strings.HasPrefix(dest, "local-") {
						return errConcordResource
					}
					entry.PreviousCache = original
				}
				changes = append(changes, func() error { return os.Rename(target, cache) })
			}
			entry.Cache = digest
		}
		records[dest] = entry
		final[dest] = concordRecord{Next: next, Cache: entry.Cache}
		if tmp != "" {
			changes = append(changes, func() error { return os.Rename(tmp, target) })
		}
	}
	if len(records) == 0 && info == nil {
		return nil
	}
	stageRecords := func(entries map[string]concordRecord) (string, error) {
		data, err := json.Marshal(entries)
		if err != nil || len(data) > limit {
			return "", errConcordResource
		}
		return stageConcord(home, bytes.NewReader(data), int64(len(data)))
	}
	committed, err := stageRecords(final)
	if err != nil {
		return err
	}
	defer os.Remove(committed)
	if len(changes) != 0 {
		tmp, err := stageRecords(records)
		if err != nil {
			return err
		}
		defer os.Remove(tmp)
		if os.Rename(tmp, marker) != nil {
			return errConcordResource
		}
		for _, change := range changes {
			if change() != nil {
				return errConcordResource
			}
		}
	}
	return os.Rename(committed, marker)
}
