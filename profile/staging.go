package main

import (
	"os"
	"sync"
)

// One session owns this private process. Cancellation is final: once the
// cleanup sweep starts, no worker may create another staging name or publish
// config.yaml. Only directory operations run inside this fence, never file
// contents, parsing, hashing, provider downloads or config.apply.
type stagingFence struct {
	mu        sync.Mutex
	cancelled bool
}

var concordStaging stagingFence

func (s *stagingFence) cancel() {
	s.mu.Lock()
	s.cancelled = true
	s.mu.Unlock()
}

func (s *stagingFence) create(home string) (*os.File, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.cancelled {
		return nil, os.ErrClosed
	}
	return os.CreateTemp(home, ".staged-*")
}

func (s *stagingFence) publish(staged, target string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.cancelled {
		return os.ErrClosed
	}
	return os.Rename(staged, target)
}
