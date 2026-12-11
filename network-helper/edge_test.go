package main

import (
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"strings"
	"tailscale.com/feature"
	"testing"
	"time"
)

const testDomain = "java-remote-test.tail123.ts.net"

func testEdge(t *testing.T, fn func(*http.Request) (*http.Response, error)) *edge {
	t.Helper()
	b, err := parseBackend("http://127.0.0.1:17880")
	if err != nil {
		t.Fatal(err)
	}
	if fn == nil {
		fn = func(*http.Request) (*http.Response, error) {
			return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(strings.NewReader("ok"))}, nil
		}
	}
	return newEdge(b, testDomain, roundTripFunc(fn))
}
func request(method, path string) *http.Request {
	r := httptest.NewRequest(method, path, nil)
	r.Host = testDomain
	return r
}
func serve(e *edge, r *http.Request) *httptest.ResponseRecorder {
	w := httptest.NewRecorder()
	e.ServeHTTP(w, r)
	return w
}
func TestBackend(t *testing.T) {
	for _, s := range []string{"http://127.0.0.1:1024", "http://127.0.0.1:17880", "http://127.0.0.1:65535"} {
		if _, err := parseBackend(s); err != nil {
			t.Errorf("valid %s: %v", s, err)
		}
	}
	for _, s := range []string{"https://127.0.0.1:17880", "http://localhost:17880", "http://127.1:17880", "http://127.0.0.2:17880", "http://[::1]:17880", "http://8.8.8.8:17880", "http://127.0.0.1:80", "http://127.0.0.1:65536", "http://127.0.0.1:017880", "http://u:p@127.0.0.1:17880", "http://127.0.0.1:17880/", "http://127.0.0.1:17880?x", "http://127.0.0.1:17880?", "http://127.0.0.1:17880#x"} {
		if _, err := parseBackend(s); err == nil {
			t.Errorf("accepted %q", s)
		}
	}
}
func TestOfficialDNS(t *testing.T) {
	for _, s := range []string{testDomain, testDomain + "."} {
		if _, err := officialDNS(s); err != nil {
			t.Fatal(err)
		}
	}
	for _, s := range []string{"ts.net", "evilts.net", "a.ts.net", "evil.example.com", "https://" + testDomain, testDomain + ":443", testDomain + ".evil.com", "A.tail.ts.net"} {
		if _, err := officialDNS(s); err == nil {
			t.Errorf("accepted %q", s)
		}
	}
}
func TestHostOriginAndFetch(t *testing.T) {
	tests := []struct {
		host, origin, site string
		code               int
	}{{testDomain, "", "", 200}, {testDomain + ":443", "https://" + testDomain, "same-origin", 200}, {testDomain, "https://" + testDomain, "none", 200}, {"evil.com", "", "", 403}, {testDomain + ".evil.com", "", "", 403}, {testDomain + ":80", "", "", 403}, {testDomain, "https://evil.com", "", 403}, {testDomain, "http://" + testDomain, "", 403}, {testDomain, "https://" + testDomain + "/", "", 403}, {testDomain, "null", "", 403}, {testDomain, "", "cross-site", 403}, {testDomain, "", "same-site", 403}}
	for _, tc := range tests {
		r := request("GET", "/")
		r.Host = tc.host
		r.Header.Set("Origin", tc.origin)
		r.Header.Set("Sec-Fetch-Site", tc.site)
		if w := serve(testEdge(t, nil), r); w.Code != tc.code {
			t.Errorf("%+v: got %d", tc, w.Code)
		}
	}
	r := request("GET", "/")
	r.Header.Add("Origin", "https://"+testDomain)
	r.Header.Add("Origin", "https://"+testDomain)
	if serve(testEdge(t, nil), r).Code != 403 {
		t.Fatal("duplicate origin accepted")
	}
}
func TestRewriteJavaCompatibility(t *testing.T) {
	called := false
	e := testEdge(t, func(r *http.Request) (*http.Response, error) {
		called = true
		if r.Host != "127.0.0.1:17880" || r.URL.Host != "127.0.0.1:17880" || r.URL.Scheme != "http" {
			t.Errorf("backend authority mismatch")
		}
		// Exactly mirrors Java RemoteServer's strict equality checks (not a relaxed Java policy).
		if !strings.EqualFold(r.Host, "127.0.0.1:17880") || r.Header.Get("Origin") != "http://127.0.0.1:17880" {
			t.Error("Java Host/Origin check would reject")
		}
		if r.Header.Get("Authorization") != "Bearer java-secret" || r.Header.Get("X-Session-Id") != "session" {
			t.Error("Java credentials changed")
		}
		for k := range r.Header {
			l := strings.ToLower(k)
			if l == "forwarded" || strings.HasPrefix(l, "x-forwarded-") {
				t.Errorf("spoofed header %s survived", k)
			}
		}
		return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(strings.NewReader("ok"))}, nil
	})
	r := request("POST", "/api/input")
	r.Header.Set("Origin", "https://"+testDomain)
	r.Header.Set("Authorization", "Bearer java-secret")
	r.Header.Set("X-Session-Id", "session")
	r.Header.Set("Forwarded", "host=evil.com;proto=http")
	r.Header.Set("X-Forwarded-Host", "evil.com")
	r.Header.Set("X-Forwarded-Proto", "http")
	r.Header.Set("X-Forwarded-For", "1.2.3.4")
	r.Header.Set("X-Forwarded-Custom", "bad")
	r.Header.Set("Connection", "Authorization, X-Session-Id")
	if w := serve(e, r); w.Code != 200 || !called {
		t.Fatalf("got %d, called=%v", w.Code, called)
	}
	r = request("GET", "/")
	r.Host = "evil.com"
	r.Header.Set("X-Forwarded-Host", testDomain)
	if serve(e, r).Code != 403 {
		t.Fatal("trusted forwarded host")
	}
}
func TestBodyLimits(t *testing.T) {
	for _, size := range []int{maxBody, maxBody + 1} {
		for _, chunked := range []bool{false, true} {
			r := request("POST", "/api/input")
			r.Body = io.NopCloser(strings.NewReader(strings.Repeat("a", size)))
			r.ContentLength = int64(size)
			if chunked {
				r.ContentLength = -1
			}
			w := serve(testEdge(t, nil), r)
			want := 200
			if size > maxBody {
				want = 413
			}
			if w.Code != want {
				t.Errorf("size=%d chunked=%v got %d", size, chunked, w.Code)
			}
		}
	}
}
func TestRoutesAndQueries(t *testing.T) {
	for _, v := range []struct {
		method, path string
		ok           bool
	}{{"GET", "/", true}, {"GET", "/app.js", true}, {"GET", "/style.css", true}, {"GET", "/api/status", true}, {"GET", "/api/frame?after=123", true}, {"POST", "/api/connect", true}, {"POST", "/api/input", true}, {"POST", "/api/release", true}, {"POST", "/api/disconnect", true}, {"GET", "/api/connect", false}, {"PUT", "/api/input", false}, {"CONNECT", "/", false}, {"OPTIONS", "/", false}, {"GET", "/favicon.ico", false}, {"GET", "/api/frame?password=secret", false}, {"GET", "/?token=secret", false}, {"POST", "/api/connect?token=secret", false}, {"GET", "/api/frame?after=1&after=2", false}, {"GET", "/api/frame?after=-1", true}, {"GET", "/api/frame?after=-2", false}, {"GET", "/api/frame?after=1&x=2", false}, {"GET", "/%61pp.js", false}, {"GET", "//api/status", false}} {
		r := request(v.method, v.path)
		w := serve(testEdge(t, nil), r)
		if (w.Code == 200) != v.ok {
			t.Errorf("%s %s: %d", v.method, v.path, w.Code)
		}
	}
	r := request("GET", "/")
	r.Header.Set("Upgrade", "websocket")
	r.Header.Set("Connection", "Upgrade")
	if serve(testEdge(t, nil), r).Code == 200 {
		t.Fatal("upgrade accepted")
	}
}
func TestRateLimits(t *testing.T) {
	e := testEdge(t, nil)
	for i := 0; i < 12; i++ {
		if serve(e, request("GET", "/api/status")).Code != 200 {
			t.Fatal("early anonymous rejection")
		}
	}
	if serve(e, request("GET", "/api/status")).Code != 429 {
		t.Fatal("anonymous unlimited")
	}
	e = testEdge(t, nil)
	e.all = newBucket(2, 0)
	for i := 0; i < 3; i++ {
		r := request("GET", "/api/status")
		r.Header.Set("Authorization", "Bearer spoof")
		want := 200
		if i == 2 {
			want = 429
		}
		if serve(e, r).Code != want {
			t.Fatal("Authorization bypassed global limit")
		}
	}
	e = testEdge(t, func(*http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 401, Header: make(http.Header), Body: io.NopCloser(strings.NewReader("unauthorized"))}, nil
	})
	e.failures = newBucket(2, 0)
	for i := 0; i < 3; i++ {
		r := request("GET", "/api/status")
		r.Header.Set("Authorization", "Bearer guessed")
		want := 401
		if i == 2 {
			want = 429
		}
		if serve(e, r).Code != want {
			t.Fatal("failed guesses unlimited")
		}
	}
}
func TestRejectedRequestsAlsoRateLimited(t *testing.T) {
	e := testEdge(t, nil)
	e.all = newBucket(1, 0)
	r := request("GET", "/api/forbidden?token=secret")
	r.Host = "evil.com"
	if serve(e, r).Code != 403 {
		t.Fatal("initial host rejection")
	}
	if serve(e, request("CONNECT", "/")).Code != 429 {
		t.Fatal("rejected requests bypassed global budget")
	}
}

func TestBoundsAndSafeErrors(t *testing.T) {
	e := testEdge(t, nil)
	r := request("GET", "/")
	r.Header.Set("X-Bloat", strings.Repeat("a", maxHeaders))
	if serve(e, r).Code != 431 {
		t.Fatal("header limit")
	}
	for i := 0; i < cap(e.slots); i++ {
		e.slots <- struct{}{}
	}
	if serve(e, request("GET", "/")).Code != 503 {
		t.Fatal("concurrency limit")
	}
	e = testEdge(t, func(*http.Request) (*http.Response, error) { return nil, errors.New("http://bad/?token=TOPSECRET") })
	w := serve(e, request("GET", "/api/frame?after=1"))
	if w.Code != 502 || strings.Contains(w.Body.String(), "TOPSECRET") {
		t.Fatal("unsafe upstream error")
	}
	s := edgeServer(e)
	if s.MaxHeaderBytes != maxHeaders || s.ReadHeaderTimeout <= 0 || s.IdleTimeout <= 0 || s.WriteTimeout <= 0 {
		t.Fatal("server timeouts missing")
	}
	tr := backendTransport()
	if tr.Proxy != nil || tr.MaxConnsPerHost <= 0 || tr.ResponseHeaderTimeout <= 0 {
		t.Fatal("unsafe transport")
	}
}
func TestLargePNGResponse(t *testing.T) {
	size := 64 << 20
	e := testEdge(t, func(*http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 200, ContentLength: int64(size), Header: http.Header{"Content-Type": []string{"image/png"}}, Body: io.NopCloser(io.LimitReader(zeroReader{}, int64(size)))}, nil
	})
	w := &countWriter{header: make(http.Header)}
	r := request("GET", "/api/frame")
	r.Header.Set("Authorization", "Bearer test")
	e.ServeHTTP(w, r)
	if w.n != int64(size) || w.code != 200 {
		t.Fatalf("large frame truncated %d code %d", w.n, w.code)
	}
}

type zeroReader struct{}

func (zeroReader) Read(p []byte) (int, error) { clear(p); return len(p), nil }

type countWriter struct {
	header http.Header
	n      int64
	code   int
}

func (w *countWriter) Header() http.Header { return w.header }
func (w *countWriter) WriteHeader(c int)   { w.code = c }
func (w *countWriter) Write(p []byte) (int, error) {
	if w.code == 0 {
		w.code = 200
	}
	w.n += int64(len(p))
	return len(p), nil
}
func TestProxyPolicyOffline(t *testing.T) {
	oldSelector, oldAuth, oldConnect := feature.HookProxyFromEnvironment, feature.HookProxyGetAuthHeader, feature.HookProxySetTransportGetProxyConnectHeader
	defer func() {
		feature.HookProxyFromEnvironment = oldSelector
		feature.HookProxyGetAuthHeader = oldAuth
		feature.HookProxySetTransportGetProxyConnectHeader = oldConnect
	}()
	t.Setenv("HTTP_PROXY", "http://untrusted.invalid:9999")
	for _, mode := range []string{"direct", "http://127.0.0.1:7890"} {
		installProxyPolicy(mode)
		selector := feature.HookProxyFromEnvironment.GetOrNil()
		u, err := selector(httptest.NewRequest("GET", "https://controlplane.tailscale.com/", nil))
		if err != nil || (mode == "direct" && u != nil) || (mode != "direct" && (u == nil || u.String() != mode)) {
			t.Fatalf("explicit proxy policy failed: %s", mode)
		}
		proxyURL, _ := url.Parse("http://127.0.0.1:7890")
		auth, err := feature.HookProxyGetAuthHeader.GetOrNil()(proxyURL)
		if auth != "" || err != nil {
			t.Fatal("Windows proxy auth should be disabled")
		}
		tr := &http.Transport{ProxyConnectHeader: http.Header{"Proxy-Authorization": []string{"secret"}}}
		feature.HookProxySetTransportGetProxyConnectHeader.GetOrNil()(tr)
		if tr.ProxyConnectHeader != nil || tr.GetProxyConnectHeader != nil {
			t.Fatal("proxy auth handler remains")
		}
	}
	local := `C:\Users\test\AppData\Local`
	if err := validateState(filepath.Join(local, "JavaRemote", "tsnet"), local); err != nil {
		t.Fatal(err)
	}
}

func TestOfflineAndConfiguration(t *testing.T) {
	if err := offlineSelfTest(); err != nil {
		t.Fatal(err)
	}
	o, err := parseOptions(nil)
	if err != nil || o.public {
		t.Fatal("public default")
	}
	if err := entry(nil); err == nil {
		t.Fatal("no explicit opt in")
	}
	if _, err := parseOptions([]string{"--unknown=secret"}); err == nil || strings.Contains(err.Error(), "secret") {
		t.Fatal("flag error leaks")
	}
	for _, s := range []string{"java-remote-test", "java-remote-123"} {
		if !hostnamePattern.MatchString(s) {
			t.Fatal(s)
		}
	}
	if hostnamePattern.MatchString("java-remote-../bad") {
		t.Fatal("bad hostname")
	}
	if validateState("C:\\repo\\state", "C:\\Users\\tester\\AppData\\Local") == nil {
		t.Fatal("repo state accepted")
	}
	b := newBucket(1, 1000)
	if !b.take() || b.take() {
		t.Fatal("bucket")
	}
	b.mu.Lock()
	b.last = time.Now().Add(-time.Second)
	b.mu.Unlock()
	if !b.take() {
		t.Fatal("bucket did not refill")
	}
}
