package main

import (
	"bytes"
	"context"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

const maxBody = 32 << 10
const maxHeaders = 16 << 10

func parseBackend(raw string) (*url.URL, error) {
	u, err := url.Parse(raw)
	if err != nil || u.Scheme != "http" || u.User != nil || u.Hostname() != "127.0.0.1" || u.Path != "" || u.RawPath != "" || u.RawQuery != "" || u.ForceQuery || u.Fragment != "" || u.Opaque != "" {
		return nil, errors.New("backend must be a numeric IPv4 loopback HTTP authority")
	}
	p, err := strconv.Atoi(u.Port())
	if err != nil || p < 1024 || p > 65535 || u.Host != "127.0.0.1:"+strconv.Itoa(p) || raw != "http://"+u.Host {
		return nil, errors.New("invalid backend port")
	}
	return u, nil
}

var dnsLabel = regexp.MustCompile(`^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$`)

func officialDNS(raw string) (string, error) {
	name := strings.TrimSuffix(raw, ".")
	if name != strings.ToLower(name) || len(name) > 253 || !strings.HasSuffix(name, ".ts.net") {
		return "", errors.New("invalid official DNS name")
	}
	labels := strings.Split(name, ".")
	if len(labels) < 4 {
		return "", errors.New("invalid official DNS name")
	}
	for _, s := range labels {
		if !dnsLabel.MatchString(s) {
			return "", errors.New("invalid official DNS name")
		}
	}
	return name, nil
}

type bucket struct {
	mu                       sync.Mutex
	tokens, burst, perSecond float64
	last                     time.Time
}

func newBucket(burst, rate float64) *bucket {
	return &bucket{tokens: burst, burst: burst, perSecond: rate, last: time.Now()}
}
func (b *bucket) take() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	now := time.Now()
	b.tokens += now.Sub(b.last).Seconds() * b.perSecond
	b.last = now
	if b.tokens > b.burst {
		b.tokens = b.burst
	}
	if b.tokens < 1 {
		return false
	}
	b.tokens--
	return true
}
func (b *bucket) available() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.tokens+time.Since(b.last).Seconds()*b.perSecond >= 1
}

type edge struct {
	backend                  *url.URL
	domain                   string
	proxy                    *httputil.ReverseProxy
	slots                    chan struct{}
	all, anonymous, failures *bucket
}

func newEdge(backend *url.URL, domain string, transport http.RoundTripper) *edge {
	e := &edge{backend: backend, domain: domain, slots: make(chan struct{}, 16), all: newBucket(120, 60), anonymous: newBucket(12, 0.5), failures: newBucket(20, 0.2)}
	e.proxy = &httputil.ReverseProxy{Transport: transport, ErrorLog: log.New(io.Discard, "", 0),
		Rewrite: func(p *httputil.ProxyRequest) {
			p.SetURL(backend)
			p.Out.Host = backend.Host
			// Rewrite runs after net/http has removed all hop-by-hop headers.
			for k := range p.Out.Header {
				l := strings.ToLower(k)
				if l == "forwarded" || strings.HasPrefix(l, "x-forwarded-") || strings.HasPrefix(l, "proxy-") {
					delete(p.Out.Header, k)
				}
			}
			// These headers are Java's credentials, not helper credentials. Never log them.
			p.Out.Header.Set("Authorization", p.In.Header.Get("Authorization"))
			if v := p.In.Header.Get("X-Session-Id"); v != "" {
				p.Out.Header.Set("X-Session-Id", v)
			}
			if p.In.Header.Get("Origin") != "" {
				p.Out.Header.Set("Origin", "http://"+backend.Host)
			}
		},
		ModifyResponse: func(r *http.Response) error {
			if r.StatusCode >= 400 {
				e.failures.take()
			}
			if r.StatusCode == 101 {
				return errors.New("upgrade forbidden")
			}
			return nil
		},
		ErrorHandler: func(w http.ResponseWriter, r *http.Request, err error) {
			e.failures.take()
			deny(w, http.StatusBadGateway, "backend unavailable")
		},
	}
	return e
}
func deny(w http.ResponseWriter, code int, msg string) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.WriteHeader(code)
	io.WriteString(w, `{"error":"`+msg+`"}`+"\n")
}
func routeAllowed(r *http.Request) bool {
	switch r.URL.Path {
	case "/", "/app.js", "/style.css", "/api/frame", "/api/status":
		return r.Method == "GET"
	case "/api/connect", "/api/input", "/api/release", "/api/disconnect":
		return r.Method == "POST"
	}
	return false
}
func queryAllowed(r *http.Request) bool {
	if r.URL.RawQuery == "" {
		return !r.URL.ForceQuery
	}
	// Only Java frame long-poll cursor is accepted; secrets never belong in URLs.
	if r.Method != "GET" || r.URL.Path != "/api/frame" {
		return false
	}
	q, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil || len(q) != 1 || len(q["after"]) != 1 {
		return false
	}
	v := q.Get("after")
	// Java's first-frame request uses -1 as its explicit full-frame sentinel.
	if v == "-1" {
		return true
	}
	if len(v) == 0 || len(v) > 19 {
		return false
	}
	for _, c := range v {
		if c < '0' || c > '9' {
			return false
		}
	}
	_, err = strconv.ParseInt(v, 10, 64)
	return err == nil
}
func (e *edge) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	// Bound even malformed/forbidden requests before their rejection path.
	if !e.all.take() {
		w.Header().Set("Retry-After", "2")
		deny(w, 429, "request rate exceeded")
		return
	}
	size := len(r.Host) + len(r.RequestURI)
	for k, vs := range r.Header {
		for _, v := range vs {
			size += len(k) + len(v) + 4
		}
	}
	if size > maxHeaders {
		deny(w, 431, "headers too large")
		return
	}
	if r.Host != e.domain && r.Host != e.domain+":443" {
		deny(w, 403, "host rejected")
		return
	}
	if len(r.Header.Values("Origin")) > 1 || (r.Header.Get("Origin") != "" && r.Header.Get("Origin") != "https://"+e.domain) {
		deny(w, 403, "origin rejected")
		return
	}
	site := strings.ToLower(r.Header.Get("Sec-Fetch-Site"))
	if len(r.Header.Values("Sec-Fetch-Site")) > 1 || (site != "" && site != "same-origin" && site != "none") {
		deny(w, 403, "cross-site request rejected")
		return
	}
	if r.URL.IsAbs() || r.URL.RawPath != "" || strings.Contains(r.URL.Path, "%") || !routeAllowed(r) || !queryAllowed(r) || r.Header.Get("Upgrade") != "" || strings.Contains(strings.ToLower(r.Header.Get("Connection")), "upgrade") {
		deny(w, 400, "request not allowed")
		return
	}
	if strings.HasPrefix(r.URL.Path, "/api/") {
		if !e.failures.available() || (r.Header.Get("Authorization") == "" && !e.anonymous.take()) {
			w.Header().Set("Retry-After", "5")
			deny(w, 429, "request rate exceeded")
			return
		}
	}
	select {
	case e.slots <- struct{}{}:
		defer func() { <-e.slots }()
	default:
		deny(w, 503, "server busy")
		return
	}
	if r.ContentLength > maxBody {
		deny(w, 413, "body too large")
		return
	}
	if r.Body != nil {
		body, err := io.ReadAll(io.LimitReader(r.Body, maxBody+1))
		r.Body.Close()
		if err != nil {
			deny(w, 400, "invalid body")
			return
		}
		if len(body) > maxBody {
			deny(w, 413, "body too large")
			return
		}
		r.Body = io.NopCloser(bytes.NewReader(body))
		r.ContentLength = int64(len(body))
	}
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()
	e.proxy.ServeHTTP(w, r.WithContext(ctx))
}
func backendTransport() *http.Transport {
	return &http.Transport{Proxy: nil, DialContext: (&net.Dialer{Timeout: 3 * time.Second, KeepAlive: 30 * time.Second}).DialContext, MaxIdleConns: 16, MaxIdleConnsPerHost: 16, MaxConnsPerHost: 16, IdleConnTimeout: 60 * time.Second, ResponseHeaderTimeout: 20 * time.Second, MaxResponseHeaderBytes: maxHeaders, DisableCompression: true}
}
func edgeServer(h http.Handler) *http.Server {
	return &http.Server{Handler: h, ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 10 * time.Second, WriteTimeout: 35 * time.Second, IdleTimeout: 60 * time.Second, MaxHeaderBytes: maxHeaders, ErrorLog: log.New(io.Discard, "", 0)}
}
