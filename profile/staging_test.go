package main

import (
	"errors"
	"os"
	"path/filepath"
	"testing"
)

func TestCancellationFencesStagingAndLatePublication(t *testing.T) {
	home := t.TempDir()
	target := filepath.Join(home, "config.yaml")
	var fence stagingFence
	tmp, err := fence.create(home)
	if err != nil || tmp.Close() != nil {
		t.Fatal("staging failed")
	}
	if err := fence.publish(tmp.Name(), target); err != nil {
		t.Fatal(err)
	}
	late, err := fence.create(home)
	if err != nil || late.Close() != nil {
		t.Fatal("second stage failed")
	}
	resume := make(chan struct{})
	done := make(chan error, 1)
	go func() {
		<-resume
		done <- fence.publish(late.Name(), target)
	}()
	fence.cancel()
	if err := os.Remove(target); err != nil {
		t.Fatal(err)
	}
	close(resume)
	if err := <-done; !errors.Is(err, os.ErrClosed) {
		t.Fatal("a late rename must fail even when its source still exists")
	}
	if _, err := fence.create(home); !errors.Is(err, os.ErrClosed) {
		t.Fatal("a cancelled worker could leave another temp file")
	}
	if _, err := os.Lstat(target); !os.IsNotExist(err) {
		t.Fatal("config reappeared after the sweep")
	}
}
