package tsnet_bridge

import (
	"os"
	"path/filepath"
	"testing"
)

func TestConfigureLogStorageUsesWritablePrivateDirectory(t *testing.T) {
	root := t.TempDir()
	stateDir := filepath.Join(root, "tsnet-state")
	for _, key := range []string{"HOME", "XDG_CACHE_HOME", "TMPDIR"} {
		t.Setenv(key, "")
	}
	if err := configureLogStorage(stateDir); err != nil {
		t.Fatalf("configureLogStorage() error = %v", err)
	}
	wantState, err := filepath.Abs(stateDir)
	if err != nil {
		t.Fatal(err)
	}
	wantLogs := filepath.Join(wantState, "logs")
	if got := os.Getenv("HOME"); got != wantState {
		t.Errorf("HOME = %q, want %q", got, wantState)
	}
	if got := os.Getenv("XDG_CACHE_HOME"); got != wantLogs {
		t.Errorf("XDG_CACHE_HOME = %q, want %q", got, wantLogs)
	}
	if got := os.Getenv("TMPDIR"); got != wantLogs {
		t.Errorf("TMPDIR = %q, want %q", got, wantLogs)
	}
	probe, err := os.CreateTemp(os.Getenv("TMPDIR"), "tsnet-test-*")
	if err != nil {
		t.Fatalf("temporary-file fallback is not writable: %v", err)
	}
	name := probe.Name()
	if err := probe.Close(); err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(name); err != nil {
		t.Fatal(err)
	}
}

func TestConfigureLogStorageRejectsEmptyDirectory(t *testing.T) {
	if err := configureLogStorage(""); err != nil {
		t.Fatalf("empty path should resolve to current directory: %v", err)
	}
}
