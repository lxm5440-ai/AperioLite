package tsnet_bridge

import (
	"os"
	"path/filepath"
	"testing"
)

func TestPrepareLogStorageCreatesWritablePrivateDirectory(t *testing.T) {
	stateDir := filepath.Join(t.TempDir(), "tsnet-state")
	logDir, err := prepareLogStorage(stateDir)
	if err != nil {
		t.Fatalf("prepareLogStorage() error = %v", err)
	}
	want, err := filepath.Abs(filepath.Join(stateDir, "logs"))
	if err != nil {
		t.Fatal(err)
	}
	if logDir != want {
		t.Fatalf("logDir = %q, want %q", logDir, want)
	}
	probe, err := os.CreateTemp(logDir, "test-*")
	if err != nil {
		t.Fatalf("log directory is not writable: %v", err)
	}
	name := probe.Name()
	if err := probe.Close(); err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(name); err != nil {
		t.Fatal(err)
	}
}

func TestWithLogStorageEnvRestoresProcessEnvironment(t *testing.T) {
	// Allocate temp paths before changing TMPDIR: testing.T.TempDir uses
	// the current TMPDIR and would otherwise try to create under a fake path.
	originalTempRoot := t.TempDir()
	stateDir := filepath.Join(originalTempRoot, "state")
	originalValues := map[string]string{
		"HOME": "original-HOME",
		"XDG_CACHE_HOME": "original-XDG_CACHE_HOME",
		"TMPDIR": originalTempRoot,
	}
	for key, value := range originalValues {
		t.Setenv(key, value)
	}
	logDir := filepath.Join(stateDir, "logs")
	called := false
	err := withLogStorageEnv(stateDir, logDir, func() error {
		called = true
		if got := os.Getenv("HOME"); got != stateDir {
			t.Errorf("HOME = %q, want %q", got, stateDir)
		}
		if got := os.Getenv("XDG_CACHE_HOME"); got != logDir {
			t.Errorf("XDG_CACHE_HOME = %q, want %q", got, logDir)
		}
		if got := os.Getenv("TMPDIR"); got != logDir {
			t.Errorf("TMPDIR = %q, want %q", got, logDir)
		}
		return nil
	})
	if err != nil {
		t.Fatalf("withLogStorageEnv() error = %v", err)
	}
	if !called {
		t.Fatal("startup callback was not called")
	}
	for key, want := range originalValues {
		if got := os.Getenv(key); got != want {
			t.Errorf("%s after callback = %q, want %q", key, got, want)
		}
	}
}
