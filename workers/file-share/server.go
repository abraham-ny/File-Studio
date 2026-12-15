package main

import (
	"crypto/subtle"
	"html/template"
	"net"
	"net/http"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/abraham-ny/File-Studio/workers/fsops"
)

// share is one shared folder.
type share struct {
	Name string // shown to visitors
	Root string // absolute path, symlinks resolved
}

type config struct {
	Shares        []share
	Key           string // empty means no key is required
	IncludeHidden bool
	Ignore        *fsops.Matcher
	OnAccess      func(client, method, p string, status int, bytes int64)
}

// Files that are never shared, whatever the settings: keys, passwords, wallets.
var neverShared = []string{".env", ".env.*", "id_rsa*", "id_ed25519*", "id_ecdsa*", "*.pem", "*.key", "*.pfx", "*.p12",
	"*.kdbx", "wallet.dat", "*.keystore", "credentials*", "*password*", "*.ppk", "authorized_keys", "known_hosts"}

func isNeverShared(name string) bool {
	name = strings.ToLower(name)
	for _, p := range neverShared {
		if ok, _ := path.Match(p, name); ok {
			return true
		}
	}
	return false
}

type server struct {
	cfg      config
	slots    chan struct{}
	mu       sync.Mutex
	failures map[string][]time.Time
	now      func() time.Time
}

func newServer(cfg config) *server {
	return &server{cfg: cfg, slots: make(chan struct{}, 64), failures: map[string][]time.Time{}, now: time.Now}
}

// allowedClient says whether a connection comes from this computer or a private network.
// A share must never be reachable from the internet, even if a router forwards the port.
func allowedClient(host string) bool {
	ip := net.ParseIP(host)
	if ip == nil {
		return false
	}
	return ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast()
}

const (
	failureLimit  = 10
	failureWindow = time.Minute
)

func (s *server) blocked(client string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	cutoff := s.now().Add(-failureWindow)
	kept := s.failures[client][:0]
	for _, t := range s.failures[client] {
		if t.After(cutoff) {
			kept = append(kept, t)
		}
	}
	s.failures[client] = kept
	return len(kept) >= failureLimit
}

func (s *server) fail(client string) {
	s.mu.Lock()
	s.failures[client] = append(s.failures[client], s.now())
	s.mu.Unlock()
}

type statusWriter struct {
	http.ResponseWriter
	status int
	bytes  int64
}

func (w *statusWriter) WriteHeader(code int) {
	w.status = code
	w.ResponseWriter.WriteHeader(code)
}

func (w *statusWriter) Write(b []byte) (int, error) {
	if w.status == 0 {
		w.status = http.StatusOK
	}
	n, err := w.ResponseWriter.Write(b)
	w.bytes += int64(n)
	return n, err
}

const cookieName = "fs_key"

func (s *server) ServeHTTP(rw http.ResponseWriter, r *http.Request) {
	w := &statusWriter{ResponseWriter: rw}
	client, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		client = r.RemoteAddr
	}
	defer func() {
		if s.cfg.OnAccess != nil && r.URL.Path != "/favicon.ico" {
			status := w.status
			if status == 0 {
				status = http.StatusOK
			}
			s.cfg.OnAccess(client, r.Method, r.URL.Path, status, w.bytes)
		}
	}()
	h := w.Header()
	h.Set("X-Content-Type-Options", "nosniff")
	h.Set("Referrer-Policy", "no-referrer")
	h.Set("Cache-Control", "no-store")
	if !allowedClient(client) {
		http.Error(w, "This share is only available on the local network.", http.StatusForbidden)
		return
	}
	select {
	case s.slots <- struct{}{}:
		defer func() { <-s.slots }()
	default:
		http.Error(w, "Too many connections, try again in a moment.", http.StatusServiceUnavailable)
		return
	}
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		h.Set("Allow", "GET, HEAD")
		http.Error(w, "Read-only share.", http.StatusMethodNotAllowed)
		return
	}
	if s.cfg.Key != "" && !s.authorised(w, r, client) {
		return
	}
	if r.URL.Path == "/favicon.ico" {
		http.NotFound(w, r)
		return
	}
	s.serve(w, r)
}

// authorised checks the access key. A key in the address (?k=) sets a cookie and redirects to the clean address.
func (s *server) authorised(w *statusWriter, r *http.Request, client string) bool {
	if s.blocked(client) {
		w.Header().Set("Retry-After", "60")
		http.Error(w, "Too many wrong keys. Wait a minute.", http.StatusTooManyRequests)
		return false
	}
	if c, err := r.Cookie(cookieName); err == nil && subtle.ConstantTimeCompare([]byte(c.Value), []byte(s.cfg.Key)) == 1 {
		return true
	}
	if k := r.URL.Query().Get("k"); k != "" {
		if subtle.ConstantTimeCompare([]byte(k), []byte(s.cfg.Key)) == 1 {
			http.SetCookie(w, &http.Cookie{Name: cookieName, Value: s.cfg.Key, Path: "/", HttpOnly: true, SameSite: http.SameSiteStrictMode})
			q := r.URL.Query()
			q.Del("k")
			target := r.URL.Path
			if len(q) > 0 {
				target += "?" + q.Encode()
			}
			http.Redirect(w, r, target, http.StatusSeeOther)
			return false
		}
		s.fail(client)
	}
	w.Header().Set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'")
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.WriteHeader(http.StatusUnauthorized)
	_ = loginPage.Execute(w, nil)
	return false
}

// resolve maps a request path to a real path inside one share, or says no.
func (s *server) resolve(urlPath string) (sh *share, rel string, full string, ok bool) {
	clean := path.Clean("/" + urlPath)
	parts := strings.Split(strings.TrimPrefix(clean, "/"), "/")
	if clean == "/" {
		return nil, "", "", true
	}
	for i := range s.cfg.Shares {
		if s.cfg.Shares[i].Name == parts[0] {
			sh = &s.cfg.Shares[i]
			rel = strings.Join(parts[1:], "/")
			break
		}
	}
	if sh == nil {
		return nil, "", "", false
	}
	for _, p := range parts[1:] {
		if p == "" || p == "." || p == ".." || strings.ContainsAny(p, "\\\x00") || (len(p) == 2 && p[1] == ':') {
			return nil, "", "", false
		}
		if !s.visible(p) {
			return nil, "", "", false
		}
	}
	full = filepath.Join(sh.Root, filepath.FromSlash(rel))
	// Symbolic links may not lead out of the share.
	real, err := filepath.EvalSymlinks(full)
	if err != nil || !within(sh.Root, real) {
		return nil, "", "", false
	}
	if s.cfg.Ignore != nil && s.cfg.Ignore.Ignored(real) {
		return nil, "", "", false
	}
	return sh, rel, real, true
}

func within(root, p string) bool {
	r, err := filepath.Rel(root, p)
	return err == nil && r != ".." && !strings.HasPrefix(r, ".."+string(filepath.Separator)) && !filepath.IsAbs(r)
}

func (s *server) visible(name string) bool {
	if isNeverShared(name) || fsops.IsTemporary(name) {
		return false
	}
	return s.cfg.IncludeHidden || !fsops.Hidden("", name)
}

type entry struct {
	Name, Href, Size, Modified string
	Dir                        bool
	sortSize                   int64
}

type crumb struct{ Name, Href string }

type listing struct {
	Title   string
	Crumbs  []crumb
	Entries []entry
	Empty   bool
}

func (s *server) serve(w *statusWriter, r *http.Request) {
	sh, rel, full, ok := s.resolve(r.URL.Path)
	if !ok {
		http.NotFound(w, r)
		return
	}
	if sh == nil { // the top level: the list of shares
		var entries []entry
		for _, x := range s.cfg.Shares {
			entries = append(entries, entry{Name: x.Name, Href: "/" + url.PathEscape(x.Name) + "/", Dir: true})
		}
		s.page(w, r, listing{Title: "Shared folders", Entries: entries, Empty: len(entries) == 0})
		return
	}
	info, err := os.Stat(full)
	if err != nil {
		http.NotFound(w, r)
		return
	}
	if info.IsDir() {
		if !strings.HasSuffix(r.URL.Path, "/") {
			http.Redirect(w, r, r.URL.Path+"/", http.StatusMovedPermanently)
			return
		}
		s.directory(w, r, sh, rel, full)
		return
	}
	f, err := os.Open(full)
	if err != nil {
		http.NotFound(w, r)
		return
	}
	defer f.Close()
	h := w.Header()
	h.Set("Content-Security-Policy", "sandbox; default-src 'none'")
	if r.URL.Query().Get("dl") == "1" || forceDownload(info.Name()) {
		h.Set("Content-Disposition", "attachment; filename*=UTF-8''"+url.PathEscape(info.Name()))
	}
	http.ServeContent(w, r, info.Name(), info.ModTime(), f)
}

// Pages that can run scripts are downloaded, not shown, so a shared page cannot act inside the visitor's browser.
func forceDownload(name string) bool {
	switch strings.ToLower(filepath.Ext(name)) {
	case ".html", ".htm", ".xhtml", ".svg", ".xml", ".js", ".mjs", ".hta":
		return true
	}
	return false
}

func (s *server) directory(w *statusWriter, r *http.Request, sh *share, rel, full string) {
	items, err := os.ReadDir(full)
	if err != nil {
		http.Error(w, "This folder cannot be read.", http.StatusForbidden)
		return
	}
	base := "/" + url.PathEscape(sh.Name) + "/"
	if rel != "" {
		for _, p := range strings.Split(rel, "/") {
			base += url.PathEscape(p) + "/"
		}
	}
	var entries []entry
	for _, it := range items {
		if !s.visible(it.Name()) {
			continue
		}
		child := filepath.Join(full, it.Name())
		real, err := filepath.EvalSymlinks(child)
		if err != nil || !within(sh.Root, real) || (s.cfg.Ignore != nil && s.cfg.Ignore.Ignored(real)) {
			continue
		}
		info, err := os.Stat(real)
		if err != nil {
			continue
		}
		e := entry{Name: it.Name(), Href: base + url.PathEscape(it.Name()), Dir: info.IsDir(),
			Modified: info.ModTime().Format("2006-01-02 15:04"), sortSize: info.Size()}
		if e.Dir {
			e.Href += "/"
		} else {
			e.Size = humanSize(info.Size())
		}
		entries = append(entries, e)
	}
	sort.Slice(entries, func(i, j int) bool {
		if entries[i].Dir != entries[j].Dir {
			return entries[i].Dir
		}
		return strings.ToLower(entries[i].Name) < strings.ToLower(entries[j].Name)
	})
	crumbs := []crumb{{"Shared folders", "/"}, {sh.Name, "/" + url.PathEscape(sh.Name) + "/"}}
	href := "/" + url.PathEscape(sh.Name) + "/"
	if rel != "" {
		for _, p := range strings.Split(rel, "/") {
			href += url.PathEscape(p) + "/"
			crumbs = append(crumbs, crumb{p, href})
		}
	}
	title := sh.Name
	if rel != "" {
		title = rel
	}
	s.page(w, r, listing{Title: title, Crumbs: crumbs, Entries: entries, Empty: len(entries) == 0})
}

func (s *server) page(w *statusWriter, r *http.Request, l listing) {
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'none'")
	_ = listPage.Execute(w, l)
}

func humanSize(n int64) string {
	units := []string{"B", "KB", "MB", "GB", "TB"}
	v := float64(n)
	i := 0
	for v >= 1000 && i < len(units)-1 {
		v /= 1000
		i++
	}
	if i == 0 {
		return strconv.FormatInt(n, 10) + " B"
	}
	return strconv.FormatFloat(v, 'f', 1, 64) + " " + units[i]
}

const style = `body{font:16px system-ui,sans-serif;margin:0;background:#f6f7f9;color:#1d2330}
@media(prefers-color-scheme:dark){body{background:#14171c;color:#e6e9ef}a{color:#7db4ff}tr:hover{background:#1d222b}}
main{max-width:900px;margin:0 auto;padding:16px}h1{font-size:20px;margin:8px 0 16px}
nav{margin-bottom:12px;font-size:14px}table{width:100%;border-collapse:collapse}
td,th{padding:10px 8px;border-bottom:1px solid #8884;text-align:left}th{font-size:13px;opacity:.7}
td.n{text-align:right;white-space:nowrap}a{color:#1a5fd0;text-decoration:none}tr:hover{background:#0001}
.muted{opacity:.7;font-size:14px}input{font:inherit;padding:8px;width:70%}button{font:inherit;padding:8px 14px}`

var listPage = template.Must(template.New("list").Parse(`<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>{{.Title}} - FileStudio Share</title><style>` + style + `</style></head><body><main>
<h1>{{.Title}}</h1>{{if .Crumbs}}<nav>{{range $i, $c := .Crumbs}}{{if $i}} / {{end}}<a href="{{$c.Href}}">{{$c.Name}}</a>{{end}}</nav>{{end}}
{{if .Empty}}<p class="muted">Nothing to show here.</p>{{else}}<table><tr><th>Name</th><th class="n">Size</th><th class="n">Modified</th></tr>
{{range .Entries}}<tr><td><a href="{{.Href}}">{{if .Dir}}&#128193; {{end}}{{.Name}}</a></td><td class="n">{{.Size}}</td><td class="n">{{.Modified}}</td></tr>
{{end}}</table>{{end}}<p class="muted">Shared with FileStudio. Read-only.</p></main></body></html>`))

var loginPage = template.Must(template.New("login").Parse(`<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>FileStudio Share</title><style>` + style + `</style></head><body><main>
<h1>Access key needed</h1><p class="muted">Scan the QR code shown in FileStudio, or type the access key shown there.</p>
<form method="get" action="/"><input name="k" autocomplete="off" autofocus> <button>Open</button></form></main></body></html>`))
