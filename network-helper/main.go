// network-helper is an explicit-opt-in, user-mode Tailscale Funnel edge.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/signal"
	"path/filepath"
	"regexp"
	"strings"
	"time"

	"golang.org/x/net/netutil"

	"tailscale.com/envknob"
	"tailscale.com/feature"
	"tailscale.com/logtail"
	"tailscale.com/tsnet"
)

type options struct {
	backend, state, hostname, proxy string
	public, selfTest, help          bool
}

const usage = `network-helper (Windows amd64, user-mode tsnet; no service/TUN)
Usage: network-helper --backend http://127.0.0.1:17880 --state-dir <LOCALAPPDATA>\JavaRemote\tsnet --hostname java-remote-<suffix> --proxy http://127.0.0.1:7890|direct --public
--public is mandatory for all network activity. Authorize Tailscale yourself using stderr.
--help       Offline help; never reads account state.
--self-test  Offline smoke test; never starts tsnet or reads account state.
State must be exactly the per-user LOCALAPPDATA\JavaRemote\tsnet directory.
No Java password/token is accepted by this helper. Keep Java strong-password authentication enabled.
`

func emit(v any) { _ = json.NewEncoder(os.Stdout).Encode(v) }
func main() {
	if err := entry(os.Args[1:]); err != nil {
		emit(map[string]string{"type": "error", "message": err.Error()})
		os.Exit(1)
	}
}
func parseOptions(args []string) (options, error) {
	var o options
	f := flag.NewFlagSet("network-helper", flag.ContinueOnError)
	f.SetOutput(io.Discard)
	f.StringVar(&o.backend, "backend", "http://127.0.0.1:17880", "")
	f.StringVar(&o.state, "state-dir", "", "")
	f.StringVar(&o.hostname, "hostname", "", "")
	f.StringVar(&o.proxy, "proxy", "direct", "")
	f.BoolVar(&o.public, "public", false, "")
	f.BoolVar(&o.selfTest, "self-test", false, "")
	f.BoolVar(&o.help, "help", false, "")
	f.BoolVar(&o.help, "h", false, "")
	if err := f.Parse(args); err != nil || f.NArg() != 0 {
		return o, errors.New("invalid arguments; use --help")
	}
	return o, nil
}

var hostnamePattern = regexp.MustCompile(`^java-remote-[a-z0-9](?:[a-z0-9-]{0,47}[a-z0-9])?$`)

func validateState(state, local string) error {
	if local == "" || !filepath.IsAbs(local) || !filepath.IsAbs(state) || !strings.EqualFold(filepath.Clean(state), filepath.Join(local, "JavaRemote", "tsnet")) {
		return errors.New("state-dir must be the per-user LOCALAPPDATA JavaRemote tsnet directory")
	}
	return nil
}
func entry(args []string) error {
	o, err := parseOptions(args)
	if err != nil {
		return err
	}
	if o.help {
		fmt.Fprint(os.Stdout, usage)
		return nil
	}
	if o.selfTest {
		if err := offlineSelfTest(); err != nil {
			return errors.New("offline self-test failed")
		}
		emit(map[string]any{"type": "self-test", "ok": true})
		return nil
	}
	if !o.public {
		return errors.New("public networking requires explicit --public; use --help")
	}
	backend, err := parseBackend(o.backend)
	if err != nil {
		return err
	}
	if !hostnamePattern.MatchString(o.hostname) {
		return errors.New("hostname must be java-remote- followed by a DNS-safe suffix")
	}
	if err := validateState(o.state, os.Getenv("LOCALAPPDATA")); err != nil {
		return err
	}
	if o.proxy != "direct" && o.proxy != "http://127.0.0.1:7890" {
		return errors.New("proxy must be direct or the approved loopback HTTP proxy")
	}
	// Process-local only. Never mutate Windows proxy, service, TUN, or environment settings.
	for _, k := range []string{"TS_AUTHKEY", "TS_CLIENT_SECRET", "TS_CLIENT_ID", "TS_ID_TOKEN", "TS_AUDIENCE", "TS_CONTROL_URL", "ALL_PROXY", "all_proxy", "HTTP_PROXY", "http_proxy", "HTTPS_PROXY", "https_proxy", "NO_PROXY", "no_proxy"} {
		_ = os.Unsetenv(k)
	}
	if o.proxy != "direct" {
		_ = os.Setenv("HTTP_PROXY", o.proxy)
		_ = os.Setenv("HTTPS_PROXY", o.proxy)
	}
	installProxyPolicy(o.proxy)
	// The pinned tsnet logtail transport becomes a no-op (see AUDIT.md).
	envknob.SetNoLogsNoSupport()
	logtail.Disable() // Pinned implementation drops entries before file buffer write, too.
	if err := os.MkdirAll(o.state, 0700); err != nil {
		return errors.New("cannot create private user state directory")
	}
	// Refuse junction/symlink redirection of the state directory or its parent.
	for _, p := range []string{o.state, filepath.Dir(o.state)} {
		st, err := os.Lstat(p)
		if err != nil || st.Mode()&os.ModeSymlink != 0 {
			return errors.New("state directory must not be redirected")
		}
	}
	logger := log.New(os.Stderr, "tsnet: ", log.LstdFlags)
	s := &tsnet.Server{Dir: o.state, Hostname: o.hostname, UserLogf: logger.Printf, Logf: logger.Printf, ControlURL: "https://controlplane.tailscale.com"}
	defer s.Close()
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt)
	defer stop()
	upCtx, cancel := context.WithTimeout(ctx, 3*time.Minute)
	defer cancel()
	st, err := s.Up(upCtx)
	if err != nil {
		return errors.New("Tailscale authorization or startup failed or timed out; see stderr")
	}
	if st.Self == nil {
		return errors.New("Tailscale did not return a node identity")
	}
	domain, err := officialDNS(st.Self.DNSName)
	if err != nil {
		return errors.New("Tailscale node has no valid official DNS name")
	}
	// ListenFunnel uses CertDomains[0] internally; verify that exact name, not
	// merely any certificate domain, matches the node identity we will publish.
	if len(st.CertDomains) == 0 || strings.TrimSuffix(st.CertDomains[0], ".") != domain {
		return errors.New("Tailscale HTTPS is not available for this node")
	}
	// API has no context argument, so bound startup from outside and close on timeout.
	type result struct {
		ln  net.Listener
		err error
	}
	ready := make(chan result)
	listenCtx, cancelListen := context.WithTimeout(ctx, 45*time.Second)
	defer cancelListen()
	go func() {
		ln, err := s.ListenFunnel("tcp", ":443", tsnet.FunnelOnly())
		select {
		case ready <- result{ln, err}:
		case <-listenCtx.Done():
			if ln != nil {
				ln.Close()
			}
		}
	}()
	var ln net.Listener
	select {
	case r := <-ready:
		if r.err != nil {
			return errors.New("Funnel unavailable; verify HTTPS, Funnel permission and policy in Tailscale")
		}
		ln = r.ln
	case <-listenCtx.Done():
		return errors.New("Funnel startup timed out or was canceled")
	}
	defer ln.Close()
	tr := backendTransport()
	defer tr.CloseIdleConnections()
	server := edgeServer(newEdge(backend, domain, tr))
	done := make(chan error, 1)
	go func() { done <- server.Serve(netutil.LimitListener(ln, 32)) }()
	emit(map[string]string{"type": "ready", "url": "https://" + domain, "mode": "funnel"})
	select {
	case err := <-done:
		if err != nil && !errors.Is(err, http.ErrServerClosed) {
			return errors.New("Funnel HTTP listener stopped")
		}
	case <-ctx.Done():
		shutdown, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = server.Shutdown(shutdown)
	}
	return nil
}

// Pin proxy resolution to the explicit CLI policy. The default Tailscale Windows
// resolver falls back to WinHTTP/WPAD even with empty HTTP_PROXY, so clearing
// environment variables alone does NOT implement direct. All bindings occur once,
// before Server construction/goroutines; no OS settings or other process change.
// These exported feature hooks were inspected in the pinned module (AUDIT.md).
func installProxyPolicy(mode string) {
	selector := func(*http.Request) (*url.URL, error) {
		if mode == "direct" {
			return nil, nil
		}
		return url.Parse("http://127.0.0.1:7890")
	}
	feature.HookProxyFromEnvironment = feature.Hook[func(*http.Request) (*url.URL, error)]{}
	feature.HookProxyFromEnvironment.Set(selector)
	// Never offer the current Windows user's SSPI credentials to a local proxy.
	feature.HookProxyGetAuthHeader = feature.Hook[func(*url.URL) (string, error)]{}
	feature.HookProxyGetAuthHeader.Set(func(*url.URL) (string, error) { return "", nil })
	feature.HookProxySetTransportGetProxyConnectHeader = feature.Hook[func(*http.Transport)]{}
	feature.HookProxySetTransportGetProxyConnectHeader.Set(func(tr *http.Transport) { tr.GetProxyConnectHeader = nil; tr.ProxyConnectHeader = nil })
}

type roundTripFunc func(*http.Request) (*http.Response, error)

func (f roundTripFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }
func offlineSelfTest() error {
	backend, err := parseBackend("http://127.0.0.1:17880")
	if err != nil {
		return err
	}
	e := newEdge(backend, "java-remote-test.example.ts.net", roundTripFunc(func(r *http.Request) (*http.Response, error) {
		if r.Host != backend.Host || r.Header.Get("Origin") != "http://"+backend.Host {
			return nil, errors.New("rewrite failed")
		}
		return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(strings.NewReader("ok"))}, nil
	}))
	r := httptest.NewRequest("GET", "/", nil)
	r.Host = "java-remote-test.example.ts.net"
	r.Header.Set("Origin", "https://java-remote-test.example.ts.net")
	w := httptest.NewRecorder()
	e.ServeHTTP(w, r)
	if w.Code != 200 {
		return errors.New("self-test rejected valid request")
	}
	return nil
}
