package main

import (
	"os"
	"path/filepath"
	"testing"
)

func TestDatabaseImport(t *testing.T) {
	path := filepath.Join(t.TempDir(), "incoming")
	field := func(tag byte, s string) string { return string([]byte{tag, byte(len(s))}) + s }
	domain := "\x08\x02" + field(18, "example.test") + field(26, field(10, "attr")+"\x10\x01")
	site := func(code, item string) string { return field(10, field(10, code)+field(18, item)) }
	good := site("cn", domain)
	ip := site("CN", field(10, "\xc0\x00\x02\x00")+"\x10\x18")
	for _, data := range []string{good, good + site("TEST", domain), ip, "", good + good, site("US", domain),
		good[:len(good)-1], site("CN", "\x08\x04"+field(18, "invalid")), site("CN", field(18, "\xff")),
		good + "\x0a\xff\xff\xff\xff\x0f", good + site("XX", "\x12\x80"), field(10, field(18, domain)+field(10, "CN"))} {
		if err := os.WriteFile(path, []byte(data), 0600); err != nil {
			t.Fatal(err)
		}
		for _, kind := range []string{"GeoSite.dat", "geosite.dat", "GeoIP.dat", "ASN.mmdb", "Country.mmdb", "other"} {
			want := (data == good || data == good+site("TEST", domain)) && (kind == "GeoSite.dat" || kind == "geosite.dat")
			if (verifyGeo(path, kind)["error"] == nil) != want {
				t.Fatalf("unexpected detection for %s (%d bytes)", kind, len(data))
			}
		}
	}
}

// A single 24-bit search node with both children pointing at an empty
// map in the data section. No downloaded or personal database is needed.
func testMMDB(kind string) []byte {
	b := []byte{0, 0, 17, 0, 0, 17}
	b = append(b, make([]byte, 16)...)
	b = append(b, "\xe0\xab\xcd\xefMaxMind.com\xe5"...)
	text := func(s string) { b = append(b, 0x40+byte(len(s))); b = append(b, s...) }
	text("database_type")
	text(kind)
	text("node_count")
	b = append(b, 0xc1, 1)
	text("record_size")
	b = append(b, 0xa1, 24)
	text("binary_format_major_version")
	b = append(b, 0xa1, 2)
	text("ip_version")
	b = append(b, 0xa1, 4)
	return b
}

func TestGeoMMDB(t *testing.T) {
	path := filepath.Join(t.TempDir(), "incoming")
	for _, name := range []string{"GeoLite2-Country", "GeoLite2-ASN"} {
		b := testMMDB(name)
		if err := os.WriteFile(path, b, 0600); err != nil {
			t.Fatal(err)
		}
		for _, kind := range []string{"ASN.mmdb", "Country.mmdb", "GeoIP.mmdb", "geoip.metadb", "geoip.db"} {
			if (verifyGeo(path, kind)["error"] == nil) != ((kind == "ASN.mmdb") == (name == "GeoLite2-ASN")) {
				t.Fatal("MMDB kind mismatch", name, kind)
			}
		}
		if os.WriteFile(path, b[:len(b)-1], 0600) != nil || verifyGeo(path, "GeoIP.mmdb")["error"] == nil {
			t.Fatal("truncated database")
		}
	}
}

func TestAsnRequiresAnEngineSupportedDatabase(t *testing.T) {
	path := filepath.Join(t.TempDir(), "unrecognized.mmdb")
	if os.WriteFile(path, testMMDB("Other-ASN"), 0600) != nil || verifyGeo(path, "ASN.mmdb")["error"] == nil {
		t.Fatal("unsupported ASN layout must not replace a working database")
	}
}
