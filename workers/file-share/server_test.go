package main

import (
	"context"
	"encoding/binary"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"

	"github.com/abraham-ny/File-Studio/workers/fsops"
	"github.com/abraham-ny/File-Studio/workers/testutil"
)

func write(t *testing.T, p, content string) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(p, []byte(content), 0o644); err != nil {
		t.Fatal(err)
	}
}

// fixture: a share called "docs" with files, plus a secret folder outside it.
func fixture(t *testing.T, key string) (*httptest.Server, string, string, *[]string) {
	t.Helper()
	base := t.TempDir()
	root := filepath.Join(base, "docs")
	outside := filepath.Join(base, "outside")
	write(t, filepath.Join(root, "a.txt"), "hello world")
	write(t, filepath.Join(root, "sub", "plain.txt"), "x") // keeps the folder on every system
	if runtime.GOOS != "windows" {                         // Windows does not allow < or > in file names
		write(t, filepath.Join(root, "sub", "<b>.txt"), "x")
	}
	write(t, filepath.Join(root, "page.html"), "<script>alert(1)</script>")
	write(t, filepath.Join(root, ".hidden"), "h")
	write(t, filepath.Join(root, ".env"), "SECRET=1")
	write(t, filepath.Join(root, "id_rsa"), "key")
	write(t, filepath.Join(root, "skip.tmp"), "ignored by rule")
	write(t, filepath.Join(outside, "secret.txt"), "outside")
	_ = os.Symlink(outside, filepath.Join(root, "leak"))
	_ = os.Symlink(filepath.Join(root, "a.txt"), filepath.Join(root, "inside-link.txt"))
	m, _ := fsops.NewMatcher([]string{"*.tmp"})
	var log []string
	root, _ = filepath.EvalSymlinks(root)
	s := newServer(config{Shares: []share{{Name: "docs", Root: root}}, Key: key, Ignore: m,
		OnAccess: func(c, method, p string, status int, n int64) { log = append(log, method+" "+p) }})
	ts := httptest.NewServer(s)
	t.Cleanup(ts.Close)
	return ts, root, outside, &log
}

func get(t *testing.T, c *http.Client, u string) (int, string, http.Header) {
	t.Helper()
	resp, err := c.Get(u)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, string(b), resp.Header
}

func noRedirect() *http.Client {
	return &http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
}

func TestListingDownloadAndHiding(t *testing.T) {
	ts, _, _, _ := fixture(t, "")
	c := http.DefaultClient
	code, body, _ := get(t, c, ts.URL+"/")
	if code != 200 || !strings.Contains(body, "docs") {
		t.Fatal(code, body)
	}
	code, body, h := get(t, c, ts.URL+"/docs/")
	if code != 200 || !strings.Contains(body, "a.txt") || !strings.Contains(body, "sub") || !strings.Contains(body, "inside-link.txt") {
		t.Fatal(code, body)
	}
	for _, hidden := range []string{".hidden", ".env", "id_rsa", "skip.tmp", "leak"} {
		if strings.Contains(body, ">"+hidden) || strings.Contains(body, ">&#128193; "+hidden) {
			t.Fatal(hidden, "must not be listed")
		}
		if code, _, _ := get(t, c, ts.URL+"/docs/"+hidden); code != 404 {
			t.Fatal(hidden, "must not be served", code)
		}
	}
	if !strings.Contains(h.Get("Content-Security-Policy"), "default-src 'none'") || h.Get("X-Content-Type-Options") != "nosniff" {
		t.Fatal(h)
	}
	code, body, _ = get(t, c, ts.URL+"/docs/sub/")
	if runtime.GOOS != "windows" && (!strings.Contains(body, "&lt;b&gt;.txt") || strings.Contains(body, "<b>.txt")) {
		t.Fatal("names must be escaped:", body)
	}
	code, body, _ = get(t, c, ts.URL+"/docs/a.txt")
	if code != 200 || body != "hello world" {
		t.Fatal(code, body)
	}
	if code, _, _ := get(t, c, ts.URL+"/docs/leak/secret.txt"); code != 404 {
		t.Fatal("a link out of the share must not work", code)
	}
}

func TestPageFilesAreDownloadsAndRangesWork(t *testing.T) {
	ts, _, _, _ := fixture(t, "")
	_, _, h := get(t, http.DefaultClient, ts.URL+"/docs/page.html")
	if !strings.HasPrefix(h.Get("Content-Disposition"), "attachment") || !strings.Contains(h.Get("Content-Security-Policy"), "sandbox") {
		t.Fatal(h)
	}
	req, _ := http.NewRequest("GET", ts.URL+"/docs/a.txt", nil)
	req.Header.Set("Range", "bytes=6-")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	b, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if resp.StatusCode != 206 || string(b) != "world" {
		t.Fatal(resp.StatusCode, string(b))
	}
}

func TestTraversalIsRefused(t *testing.T) {
	ts, _, _, _ := fixture(t, "")
	for _, p := range []string{"/docs/../outside/secret.txt", "/docs/%2e%2e/outside/secret.txt", "/docs/..%2foutside/secret.txt",
		"/docs/sub/../../outside/secret.txt", "/docs/%5c..%5coutside", "/docs/a.txt%00.png", "/nothing/", "/docs/C:"} {
		req, _ := http.NewRequest("GET", ts.URL, nil)
		req.URL = &url.URL{Scheme: "http", Host: req.URL.Host, Opaque: "//" + req.URL.Host + p}
		resp, err := http.DefaultTransport.RoundTrip(req)
		if err != nil {
			continue // refused by the HTTP stack itself
		}
		b, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		if strings.Contains(string(b), "outside") && resp.StatusCode == 200 {
			t.Fatal(p, "leaked", string(b))
		}
	}
}

func TestReadOnly(t *testing.T) {
	ts, root, _, _ := fixture(t, "")
	for _, m := range []string{"POST", "PUT", "DELETE", "PATCH"} {
		req, _ := http.NewRequest(m, ts.URL+"/docs/new.txt", strings.NewReader("x"))
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if resp.StatusCode != 405 {
			t.Fatal(m, resp.StatusCode)
		}
	}
	if _, err := os.Stat(filepath.Join(root, "new.txt")); err == nil {
		t.Fatal("nothing may be written")
	}
}

func TestAccessKey(t *testing.T) {
	ts, _, _, log := fixture(t, "s3cret")
	c := noRedirect()
	if code, body, _ := get(t, c, ts.URL+"/docs/a.txt"); code != 401 || strings.Contains(body, "hello") || !strings.Contains(body, "Access key") {
		t.Fatal(code, body)
	}
	if code, _, _ := get(t, c, ts.URL+"/docs/a.txt?k=wrong"); code != 401 {
		t.Fatal(code)
	}
	resp, err := c.Get(ts.URL + "/docs/?k=s3cret&x=1")
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != 303 || resp.Header.Get("Location") != "/docs/?x=1" {
		t.Fatal(resp.StatusCode, resp.Header.Get("Location"))
	}
	cookies := resp.Cookies()
	if len(cookies) != 1 || !cookies[0].HttpOnly {
		t.Fatal(cookies)
	}
	req, _ := http.NewRequest("GET", ts.URL+"/docs/a.txt", nil)
	req.AddCookie(cookies[0])
	r2, _ := c.Do(req)
	b, _ := io.ReadAll(r2.Body)
	r2.Body.Close()
	if r2.StatusCode != 200 || string(b) != "hello world" {
		t.Fatal(r2.StatusCode)
	}
	if len(*log) == 0 {
		t.Fatal("requests are logged")
	}
}

func TestWrongKeysAreRateLimited(t *testing.T) {
	ts, _, _, _ := fixture(t, "s3cret")
	c := noRedirect()
	var last int
	for i := 0; i < failureLimit+2; i++ {
		last, _, _ = get(t, c, ts.URL+"/?k=guess"+string(rune('a'+i)))
	}
	if last != 429 {
		t.Fatal("expected 429 after repeated wrong keys, got", last)
	}
	if code, _, _ := get(t, c, ts.URL+"/?k=s3cret"); code != 429 {
		t.Fatal("even the right key waits during the lockout", code)
	}
}

func TestOnlyLocalClientsAreServed(t *testing.T) {
	for host, want := range map[string]bool{"127.0.0.1": true, "::1": true, "192.168.1.5": true, "10.1.2.3": true, "172.20.0.9": true,
		"169.254.3.4": true, "8.8.8.8": false, "172.32.0.1": false, "2001:db8::1": false, "": false, "evil": false} {
		if allowedClient(host) != want {
			t.Fatal(host, want)
		}
	}
	s := newServer(config{Shares: []share{{Name: "x", Root: t.TempDir()}}})
	rec := httptest.NewRecorder()
	req := httptest.NewRequest("GET", "/", nil)
	req.RemoteAddr = "8.8.8.8:4444"
	s.ServeHTTP(rec, req)
	if rec.Code != 403 {
		t.Fatal(rec.Code)
	}
}

func TestSharesAreValidated(t *testing.T) {
	dir := t.TempDir()
	a := filepath.Join(dir, "a", "same")
	b := filepath.Join(dir, "b", "same")
	_ = os.MkdirAll(a, 0o755)
	_ = os.MkdirAll(b, 0o755)
	write(t, filepath.Join(dir, "file.txt"), "x")
	mk := func(paths ...string) *request {
		r := &request{}
		for _, p := range paths {
			r.Shares = append(r.Shares, struct {
				Path string `json:"path"`
				Name string `json:"name"`
			}{Path: p})
		}
		return r
	}
	got, err := buildShares(mk(a, b))
	if err != nil || got[0].Name != "same" || got[1].Name != "same (2)" {
		t.Fatal(got, err)
	}
	root := string(filepath.Separator)
	if filepath.VolumeName(dir) != "" {
		root = filepath.VolumeName(dir) + root
	}
	for _, bad := range [][]string{nil, {"relative"}, {root}, {filepath.Join(dir, "file.txt")}, {filepath.Join(dir, "missing")}} {
		if _, err := buildShares(mk(bad...)); err == nil {
			t.Fatal("must be refused:", bad)
		}
	}
}

func TestRunReportsAddressKeyAndQR(t *testing.T) {
	dir := t.TempDir()
	write(t, filepath.Join(dir, "a.txt"), "x")
	ctx, cancel := context.WithTimeout(context.Background(), 700*time.Millisecond)
	defer cancel()
	res := testutil.Run(t, ctx, run, map[string]any{"shares": []map[string]any{{"path": dir}}, "options": map[string]any{"port": 0}})
	if res.Err != nil {
		t.Fatal(res.Err)
	}
	var server map[string]any
	for _, it := range res.Items {
		if it["kind"] == "server" {
			server = it
		}
	}
	if server == nil || server["key"] == "" || server["port"].(float64) < 1 {
		t.Fatal(res.Items)
	}
	if urls, _ := server["urls"].([]any); len(urls) > 0 {
		if _, ok := server["qr"]; !ok {
			t.Fatal("a QR code is expected when there is an address")
		}
	}
	if res.Summary["reason"] != "stopped" {
		t.Fatal(res.Summary)
	}
	// Bad requests fail with a message instead of starting.
	if r := testutil.Run(t, context.Background(), run, map[string]any{"shares": []any{}}); r.Err == nil {
		t.Fatal("no folders must be refused")
	}
}

func TestLocalNames(t *testing.T) {
	for n, ok := range map[string]bool{"filestudio": true, "my-pc2": true, "": false, "-x": false, "a.b": false, "UP": false, "a b": false} {
		if validLocalName(n) != ok {
			t.Fatal(n)
		}
	}
}

func TestMDNSQueryAndAnswer(t *testing.T) {
	q := []byte{0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0}
	for _, l := range []string{"filestudio", "local"} {
		q = append(q, byte(len(l)))
		q = append(q, l...)
	}
	q = append(q, 0, 0, 1, 0, 1)
	if !mdnsQuestionMatches(q, "filestudio.local") || mdnsQuestionMatches(q, "other.local") {
		t.Fatal("name matching")
	}
	aaaa := append([]byte{}, q...)
	binary.BigEndian.PutUint16(aaaa[len(aaaa)-4:], 28)
	if mdnsQuestionMatches(aaaa, "filestudio.local") {
		t.Fatal("only A queries are answered")
	}
	if mdnsQuestionMatches(q[:5], "filestudio.local") || mdnsQuestionMatches(append([]byte{0, 0, 0x84, 0}, q[4:]...), "filestudio.local") {
		t.Fatal("short messages and responses are ignored")
	}
	a := mdnsAnswer("filestudio.local", []net.IP{net.ParseIP("192.168.1.9"), net.ParseIP("10.0.0.2")})
	if binary.BigEndian.Uint16(a[6:8]) != 2 || a[2] != 0x84 || string(a[len(a)-4:]) != string([]byte{10, 0, 0, 2}) {
		t.Fatal(a)
	}
}
