package main

import (
	"bytes"
	"os"
	"path/filepath"
	"time"
	"unicode/utf8"

	"go.etcd.io/bbolt"
)

// Only profiles without the application's own selector file need the old
// cache.db. Do not create, upgrade or write any part of that database.
func cachedSelections(directory string) response {
	failure := response{"error": "selection"}
	if !filepath.IsAbs(directory) || filepath.Clean(directory) != directory {
		return failure
	}
	selected := map[string]string{}
	cache := filepath.Join(directory, "cache.db")
	info, err := os.Lstat(cache)
	if os.IsNotExist(err) {
		return response{"selections": selected}
	}
	if err != nil || !info.Mode().IsRegular() || info.Size() == 0 {
		return failure
	}
	if real, err := filepath.EvalSymlinks(cache); err != nil || real != cache {
		return failure
	}
	db, err := bbolt.Open(cache, 0600, &bbolt.Options{ReadOnly: true, Timeout: time.Second})
	if err != nil {
		return failure
	}
	defer db.Close()
	err = db.View(func(tx *bbolt.Tx) error {
		b := tx.Bucket([]byte("selected"))
		if b == nil {
			return nil
		}
		total := 0
		return b.ForEach(func(name, target []byte) error {
			total += len(name) + len(target)
			if total > 256<<10 || len(selected) >= 4096 || !utf8.Valid(name) || !utf8.Valid(target) ||
				len(name) == 0 || len(target) == 0 {
				return os.ErrInvalid
			}
			selected[string(name)] = string(target)
			return nil
		})
	})
	if err != nil {
		return failure
	}
	return response{"selections": selected}
}

func migrateSelections(r command) response {
	result := cachedSelections(r.Directory)
	choices, _ := result["selections"].(map[string]string)
	if len(choices) == 0 {
		return result
	}
	data, err := readProfileFile(filepath.Join(r.Directory, "config.yaml"))
	if err != nil {
		return response{"error": "read"}
	}
	if bytes.HasPrefix(data, []byte("-----BEGIN AGE ")) || bytes.HasPrefix(data, []byte("age-encryption.org/")) {
		return response{"error": "concord_encrypted"}
	}
	groups, err := profileGroupNames(data)
	if err != nil {
		return response{"error": "profile"}
	}
	live := map[string]bool{"GLOBAL": true}
	for _, name := range groups {
		live[name] = true
	}
	// Ignore only retired groups, not a missing member of a live group.
	// The latter must be checked after the actual providers have loaded.
	for group := range choices {
		if !live[group] {
			delete(choices, group)
		}
	}
	return result
}
