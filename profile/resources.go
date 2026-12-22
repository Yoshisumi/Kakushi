package main

import (
	"bufio"
	"encoding/binary"
	"io"
	"net"
	"os"
	"strings"
	"unicode/utf8"

	"github.com/oschwald/maxminddb-golang"
)

func verifyGeo(path, kind string) response {
	fail := response{"error": "geo"}
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() || info.Size() <= 0 || info.Size() > 128<<20 {
		return fail
	}
	switch strings.ToLower(kind) {
	case "geosite.dat":
		f, err := os.Open(path)
		if err != nil {
			return fail
		}
		defer f.Close()
		if !verifySiteList(bufio.NewReader(f)) {
			return fail
		}
	case "country.mmdb", "geoip.mmdb", "geoip.metadb", "geoip.db", "asn.mmdb":
		if !verifyMMDB(path, strings.EqualFold(kind, "ASN.mmdb"), info.Size()) {
			return fail
		}
	default:
		return fail
	}
	return response{}
}

// Probe bounded tree paths. A full traversal can require a large auxiliary
// index, and database_type is not standardized across third-party builders.
func verifyMMDB(path string, asn bool, size int64) (ok bool) {
	defer func() {
		if recover() != nil {
			ok = false
		}
	}()
	db, err := maxminddb.Open(path)
	if err != nil {
		return false
	}
	defer db.Close()
	m := db.Metadata
	if m.BinaryFormatMajorVersion != 2 || m.NodeCount == 0 || (m.IPVersion != 4 && m.IPVersion != 6) ||
		uint64(m.NodeCount)*uint64(m.RecordSize)/4+16 >= uint64(size) || m.DatabaseType == "" {
		return false
	}
	// The engine returns no ASN records for all other database layouts.
	// Country uses a separate MaxMind-compatible decoder.
	switch m.DatabaseType {
	case "GeoLite2-ASN", "DBIP-ASN-Lite (compat=GeoLite2-ASN)", "ipinfo generic_asn_free.mmdb":
		if !asn {
			return false
		}
	default:
		if asn || strings.Contains(strings.ToLower(m.DatabaseType), "asn") {
			return false
		}
	}
	if m.RecordSize != 24 && m.RecordSize != 28 && m.RecordSize != 32 {
		return false
	}
	for _, addr := range []net.IP{{1, 1, 1, 1}, {8, 8, 8, 8}, {223, 5, 5, 5}} {
		if _, err := db.LookupOffset(addr); err != nil {
			return false
		}
	}
	return true
}

// GeoSiteList.entry is a repeated length-delimited message. Keep only one
// bounded entry in memory; never allocate directly from a varint length.
func verifySiteList(r *bufio.Reader) bool {
	var buf []byte
	found := false
	for {
		tag, err := r.ReadByte()
		if err == io.EOF {
			return found
		}
		if err != nil || tag != 10 {
			return false
		}
		n, err := binary.ReadUvarint(r)
		if err != nil || n < 2 || n > 32<<20 {
			return false
		}
		if uint64(cap(buf)) < n {
			buf = make([]byte, n)
		}
		entry := buf[:n]
		// Concord indexes each category by the first field, not by searching
		// the entire protobuf message for an arbitrary code field.
		if _, err = io.ReadFull(r, entry); err != nil || entry[0] != 10 {
			return false
		}
		code, domains := false, 0
		cn := false
		for len(entry) > 0 {
			field, data, rest := siteBytes(entry)
			switch field {
			case 1:
				if code || len(data) == 0 || !utf8.Valid(data) {
					return false
				}
				code = true
				cn = strings.EqualFold(string(data), "CN")
			case 2:
				if !siteDomain(data) {
					return false
				}
				domains++
			case 3, 4, 68000:
				// Optional resource hash, code or path. Never resolve paths.
			default:
				return false
			}
			entry = rest
		}
		if !code || cn && (found || domains == 0) {
			return false
		}
		found = found || cn
	}
}

func siteBytes(b []byte) (uint64, []byte, []byte) {
	tag, n := binary.Uvarint(b)
	if n <= 0 || tag&7 != 2 {
		return 0, nil, nil
	}
	b = b[n:]
	size, n := binary.Uvarint(b)
	if n <= 0 || size > uint64(len(b)-n) {
		return 0, nil, nil
	}
	b = b[n:]
	return tag >> 3, b[:size], b[size:]
}

// Domain.type is an enum, Domain.value a string. GeoIP CIDRs use the
// opposite wire types. Attributes are embedded key + bool/int messages.
func siteDomain(b []byte) bool {
	value := false
	for len(b) > 0 {
		if b[0] == 8 {
			t, n := binary.Uvarint(b[1:])
			if n <= 0 || t > 3 {
				return false
			}
			b = b[n+1:]
			continue
		}
		field, data, rest := siteBytes(b)
		switch field {
		case 2:
			if value || len(data) == 0 || !utf8.Valid(data) {
				return false
			}
			value = true
		case 3:
			for len(data) > 0 {
				switch data[0] {
				case 10:
					k, key, next := siteBytes(data)
					if k != 1 || !utf8.Valid(key) {
						return false
					}
					data = next
				case 16, 24:
					_, n := binary.Uvarint(data[1:])
					if n <= 0 {
						return false
					}
					data = data[n+1:]
				default:
					return false
				}
			}
		default:
			return false
		}
		b = rest
	}
	return value
}
