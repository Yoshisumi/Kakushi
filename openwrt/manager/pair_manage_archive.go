// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"unicode/utf8"
)

// BackupArchive.kt sends its private, *decrypted* record stream inside the
// authenticated channel. Encryption and the password stay on the phone.
const pmPayloadV2 = 0x4b425002

func (c pmCatalog) backup(ctx context.Context, ids []string) ([]byte, string) {
	if ids == nil {
		for _, r := range c.rows {
			ids = append(ids, r.ID)
		}
	}
	if len(ids) < 1 || len(ids) > 128 {
		return nil, "invalid"
	}
	var out bytes.Buffer
	binary.Write(&out, binary.BigEndian, int32(pmPayloadV2))
	binary.Write(&out, binary.BigEndian, int32(-1))
	binary.Write(&out, binary.BigEndian, int32(len(ids)))
	for _, id := range ids {
		i, ok := c.index[id]
		if !ok || ctx.Err() != nil {
			return nil, "stale"
		}
		r := c.rows[i]
		pairWriteUTF(&out, r.label())
		binary.Write(&out, binary.BigEndian, int32(0)) // no Android extra rules
		pairWriteUTF(&out, "config.yaml")
		binary.Write(&out, binary.BigEndian, int32(r.size()))
		if int64(out.Len())+r.size() > pmBackupLimit-64 {
			return nil, "local"
		}
		b, code := r.read(16 << 20)
		if code != "" {
			return nil, code
		}
		if !utf8.Valid(b) || bytes.IndexByte(b, 0) >= 0 {
			return nil, "local"
		}
		out.Write(b)
		pairWriteUTF(&out, "")
	}
	return out.Bytes(), ""
}

func pmRestore(b []byte) ([]pmUpload, string) {
	src := bytes.NewBuffer(b)
	var flags, count int32
	if binary.Read(src, binary.BigEndian, &flags) != nil {
		return nil, "invalid"
	}
	v2 := flags == pmPayloadV2
	if v2 && binary.Read(src, binary.BigEndian, &flags) != nil ||
		flags != -1 && (flags < 0 || flags > 14 || flags&3 == 3) ||
		binary.Read(src, binary.BigEndian, &count) != nil || count < 1 || count > 128 {
		return nil, "invalid"
	}
	var entries []pmUpload
	for range count {
		name, err := pairReadUTF(src)
		if err != nil || !pmValidName(name) {
			return nil, "invalid"
		}
		var size int32
		if v2 {
			if binary.Read(src, binary.BigEndian, &size) != nil {
				return nil, "invalid"
			}
			if size != 0 {
				return nil, "local"
			}
		}
		leaf, err := pairReadUTF(src)
		if err != nil || leaf != "config.yaml" || binary.Read(src, binary.BigEndian, &size) != nil ||
			size <= 0 || size > fullLimit || int(size) > src.Len() {
			return nil, "invalid"
		}
		entries = append(entries, pmUpload{name: name, raw: src.Next(int(size))})
		// No mapping exists for profile-private Android resource directories.
		// Reject the whole archive before acknowledging validation.
		if end, err := pairReadUTF(src); err != nil || end != "" {
			return nil, "local"
		}
	}
	if src.Len() != 0 {
		return nil, "invalid"
	}
	return entries, ""
}
