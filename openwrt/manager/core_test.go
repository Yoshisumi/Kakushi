package main

import (
	"os"
	"testing"
)

func TestSeedDatabases(t *testing.T) {
	data, home := t.TempDir(), t.TempDir()
	write := func(path, value string) {
		t.Helper()
		if err := os.WriteFile(path, []byte(value), 0600); err != nil {
			t.Fatal(err)
		}
	}
	if err := seedDatabases(data, home); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"geoip.metadb", "GeoSite.dat", "ASN.mmdb"} {
		write(data+"/"+name, name)
	}
	if err := seedDatabases(data, home); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"geoip.metadb", "GeoSite.dat", "ASN.mmdb"} {
		b, err := os.ReadFile(home + "/" + name)
		if err != nil || string(b) != name {
			t.Fatal("database not copied")
		}
		a, _ := os.Stat(data + "/" + name)
		w, _ := os.Stat(home + "/" + name)
		if os.SameFile(a, w) || w.Mode().Perm() != 0600 {
			t.Fatal("not a private working copy")
		}
	}
	write(home+"/GeoSite.dat", "newer")
	if err := seedDatabases(data, home); err != nil {
		t.Fatal(err)
	}
	if b, _ := os.ReadFile(home + "/GeoSite.dat"); string(b) != "newer" {
		t.Fatal("overwrote a newer database")
	}
	other := t.TempDir()
	if err := os.Symlink(data+"/GeoSite.dat", other+"/GeoSite.dat"); err != nil {
		t.Fatal(err)
	}
	if seedDatabases(other, t.TempDir()) == nil {
		t.Fatal("followed database symlink")
	}
}
