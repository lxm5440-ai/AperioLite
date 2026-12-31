package tsnet_bridge

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"tailscale.com/tsnet"
	_ "tailscale.com/feature/acme"
	_ "tailscale.com/feature/androidbin"
)

const forbiddenNodeServerPort = 8765
// StartResult JSON payload returned to Kotlin (ApTsnetBackend).
type StartResult struct {
	Ok            bool   `json:"ok"`
	PublicBaseURL string `json:"publicBaseUrl"`
	AuthURL       string `json:"authUrl"`
	Error         string `json:"error"`
}

var (
	mu       sync.Mutex
	srv      *tsnet.Server
	httpSrv  *http.Server
	listener net.Listener
	logEnvMu sync.Mutex
)

// Start boots an embedded Tailscale node and exposes a public HTTPS Funnel endpoint
// that reverse-proxies strictly to 127.0.0.1:<localPort>. Port 8765 is refused.
// Returns a JSON-encoded StartResult so gomobile exports a simple String signature.
func Start(localPort int, hostname string, stateDir string) string {
	res := startInternal(localPort, hostname, stateDir)
	b, _ := json.Marshal(res)
	return string(b)
}

func startInternal(localPort int, hostname string, stateDir string) StartResult {
	if localPort <= 0 || localPort > 65535 {
		return StartResult{Ok: false, Error: fmt.Sprintf("invalid local port: %d", localPort)}
	}
	if localPort == forbiddenNodeServerPort {
		return StartResult{Ok: false, Error: "refusing to expose NodeServer port 8765 via Funnel"}
	}
	if strings.TrimSpace(hostname) == "" {
		hostname = "aperio-mcp"
	}
	stateDir = strings.TrimSpace(stateDir)
	if stateDir == "" {
		return StartResult{Ok: false, Error: "stateDir is required"}
	}

	// Ensure any previous instance is torn down cleanly before starting a new one.
	Stop()

	mu.Lock()
	s := &tsnet.Server{
		Hostname: hostname,
		Dir:      stateDir,
	}
	srv = s
	mu.Unlock()

	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()

	if err := startTsnetWithLogStorage(s, stateDir); err != nil {
		Stop()
		return StartResult{Ok: false, Error: fmt.Sprintf("tsnet Start failed: %v", err)}
	}
	lc, err := s.LocalClient()
	if err != nil {
		Stop()
		return StartResult{Ok: false, Error: fmt.Sprintf("tsnet LocalClient failed: %v", err)}
	}

	// Do not use Server.Up here: Up waits for ipn.Running and, on NeedsLogin,
	// blocks until the context expires without returning the login URL. Start
	// the node and poll LocalAPI so the app can display AuthURL immediately.
	for {
		st, statusErr := lc.Status(ctx)
		if statusErr != nil {
			Stop()
			return StartResult{Ok: false, Error: fmt.Sprintf("tsnet status failed: %v", statusErr)}
		}
		if strings.TrimSpace(st.AuthURL) != "" && st.BackendState != "Running" {
			return StartResult{
				Ok:      false,
				AuthURL: strings.TrimSpace(st.AuthURL),
				Error:   "Tailscale login required",
			}
		}
		if st.BackendState == "Running" && len(st.TailscaleIPs) > 0 {
			break
		}
		select {
		case <-ctx.Done():
			reason := fmt.Sprintf("timed out waiting for Tailscale login/readiness (state=%s)", st.BackendState)
			if len(st.Health) > 0 {
				reason += ": " + strings.Join(st.Health, "; ")
			}
			Stop()
			return StartResult{Ok: false, Error: reason}
		case <-time.After(750 * time.Millisecond):
		}
	}
	status, err := lc.Status(ctx)
	if err != nil {
		Stop()
		return StartResult{Ok: false, Error: fmt.Sprintf("tsnet final status failed: %v", err)}
	}

	dnsName := ""
	if status != nil && status.Self != nil {
		dnsName = strings.TrimSuffix(strings.TrimSpace(status.Self.DNSName), ".")
	}
	if dnsName == "" {
		lc, lcErr := s.LocalClient()
		if lcErr == nil {
			if st, stErr := lc.Status(ctx); stErr == nil && st != nil && st.Self != nil {
				dnsName = strings.TrimSuffix(strings.TrimSpace(st.Self.DNSName), ".")
			}
		}
	}
	if dnsName == "" {
		Stop()
		return StartResult{Ok: false, Error: "could not determine ts.net DNS name"}
	}

	ln, err := s.ListenFunnel("tcp", ":443")
	if err != nil {
		Stop()
		return StartResult{Ok: false, Error: fmt.Sprintf("ListenFunnel failed: %v", err)}
	}

	target, err := url.Parse(fmt.Sprintf("http://127.0.0.1:%d", localPort))
	if err != nil {
		_ = ln.Close()
		Stop()
		return StartResult{Ok: false, Error: fmt.Sprintf("invalid loopback target: %v", err)}
	}

	proxy := httputil.NewSingleHostReverseProxy(target)
	h := &http.Server{
		Handler:           proxy,
		ReadHeaderTimeout: 15 * time.Second,
	}

	mu.Lock()
	if srv != s {
		mu.Unlock()
		_ = ln.Close()
		_ = s.Close()
		return StartResult{Ok: false, Error: "tsnet start cancelled"}
	}
	listener = ln
	httpSrv = h
	mu.Unlock()

	go func() {
		if serveErr := h.Serve(ln); serveErr != nil && !errors.Is(serveErr, http.ErrServerClosed) {
			// Best effort cleanup on unexpected listener exit.
			Stop()
		}
	}()

	return StartResult{
		Ok:            true,
		PublicBaseURL: "https://" + dnsName,
	}
}

// Stop closes the Funnel listener, HTTP proxy, and embedded tsnet node immediately.
func Stop() {
	mu.Lock()
	h := httpSrv
	ln := listener
	s := srv
	httpSrv = nil
	listener = nil
	srv = nil
	mu.Unlock()

	if h != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		_ = h.Shutdown(ctx)
		cancel()
	}
	if ln != nil {
		_ = ln.Close()
	}
	if s != nil {
		_ = s.Close()
	}
}


// startTsnetWithLogStorage supplies app-private HOME/cache/temp paths only while
// tsnet initializes logpolicy. Restoring the process environment immediately
// afterwards avoids leaking Go-specific path overrides into the Android app.
func startTsnetWithLogStorage(s *tsnet.Server, stateDir string) error {
	logDir, err := prepareLogStorage(stateDir)
	if err != nil {
		return err
	}
	return withLogStorageEnv(filepath.Dir(logDir), logDir, s.Start)
}

func prepareLogStorage(stateDir string) (string, error) {
	absStateDir, err := filepath.Abs(stateDir)
	if err != nil {
		return "", fmt.Errorf("resolve state directory: %w", err)
	}
	logDir := filepath.Join(absStateDir, "logs")
	if err := os.MkdirAll(logDir, 0700); err != nil {
		return "", fmt.Errorf("create log directory %q: %w", logDir, err)
	}
	if err := os.Chmod(logDir, 0700); err != nil {
		return "", fmt.Errorf("secure log directory %q: %w", logDir, err)
	}
	probe, err := os.CreateTemp(logDir, ".write-check-*")
	if err != nil {
		return "", fmt.Errorf("log directory is not writable: %w", err)
	}
	probeName := probe.Name()
	if _, err := probe.Write([]byte("ok")); err != nil {
		_ = probe.Close()
		_ = os.Remove(probeName)
		return "", fmt.Errorf("write log directory probe: %w", err)
	}
	if err := probe.Close(); err != nil {
		_ = os.Remove(probeName)
		return "", fmt.Errorf("close log directory probe: %w", err)
	}
	if err := os.Remove(probeName); err != nil {
		return "", fmt.Errorf("remove log directory probe: %w", err)
	}
	return logDir, nil
}

func withLogStorageEnv(stateDir, logDir string, start func() error) error {
	logEnvMu.Lock()
	defer logEnvMu.Unlock()
	keys := []string{"HOME", "XDG_CACHE_HOME", "TMPDIR"}
	previous := make(map[string]string, len(keys))
	present := make(map[string]bool, len(keys))
	for _, key := range keys {
		previous[key], present[key] = os.LookupEnv(key)
	}
	restore := func() {
		for _, key := range keys {
			if present[key] {
				_ = os.Setenv(key, previous[key])
			} else {
				_ = os.Unsetenv(key)
			}
		}
	}
	for key, value := range map[string]string{
		"HOME": stateDir,
		"XDG_CACHE_HOME": logDir,
		"TMPDIR": logDir,
	} {
		if err := os.Setenv(key, value); err != nil {
			restore()
			return fmt.Errorf("set %s: %w", key, err)
		}
	}
	defer restore()
	return start()
}
