package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

// site serves files and records which paths were asked for.
type site struct {
	srv   *httptest.Server
	files map[string][]byte
	hits  []string
}

func newSite(t *testing.T) *site {
	s := &site{files: map[string][]byte{}}
	s.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		s.hits = append(s.hits, r.URL.Path)
		b, ok := s.files[r.URL.Path]
		if !ok {
			http.NotFound(w, r)
			return
		}
		w.Write(b)
	}))
	t.Cleanup(s.srv.Close)
	return s
}

func sum(b []byte) string { h := sha256.Sum256(b); return hex.EncodeToString(h[:]) }

// put serves content and returns the File entry for it.
func (s *site) put(path, name string, content []byte) File {
	s.files["/"+name+"-"+path] = content
	return File{Path: path, URL: s.srv.URL + "/" + name + "-" + path, Size: int64(len(content)), SHA256: sum(content)}
}

func moduleJSON(id, version string) []byte {
	return []byte(fmt.Sprintf(`{"id":%q,"version":%q,"executable":%q}`, id, version, id))
}

// build makes a complete, valid build of a module for one platform.
func (s *site) build(id, version, osName string) Build {
	tag := id + version + osName
	return Build{OS: osName, Arch: "any", Version: version, Files: []File{
		s.put("module.json", tag, moduleJSON(id, version)),
		s.put(id, tag, []byte("binary "+tag)),
	}}
}

type env struct {
	t    *testing.T
	site *site
	dir  string
	opt  options
}

func newEnv(t *testing.T, osName string) *env {
	dir := t.TempDir()
	e := &env{t: t, site: newSite(t), dir: dir}
	e.opt = options{layout: layout{Root: filepath.Join(dir, "data"), ModulesDir: filepath.Join(dir, "modules")},
		ShellVersion: "3.0.0", OS: osName, Arch: "amd64"}
	return e
}

func (e *env) publish(mods ...ModuleEntry) {
	data, _ := json.Marshal(ModulesDoc{SchemaVersion: 2, Modules: mods})
	path := filepath.Join(e.dir, "modules.json")
	if err := os.WriteFile(path, data, 0o644); err != nil {
		e.t.Fatal(err)
	}
	e.opt.ModulesSource = path
}

func (e *env) ship(id, version string) { // a module as the application installed it
	d := filepath.Join(e.opt.ModulesDir, id)
	os.MkdirAll(d, 0o755)
	os.WriteFile(filepath.Join(d, "module.json"), moduleJSON(id, version), 0o644)
	os.WriteFile(filepath.Join(d, id), []byte("shipped"), 0o755)
}

func (e *env) apply(only ...string) []Result {
	e.opt.Only = only
	s, err := openModules(context.Background(), e.opt)
	if err != nil {
		e.t.Fatal(err)
	}
	r, err := s.apply(context.Background())
	if err != nil {
		e.t.Fatal(err)
	}
	return r
}

func (e *env) check() Check {
	s, err := openModules(context.Background(), e.opt)
	if err != nil {
		e.t.Fatal(err)
	}
	return s.check()
}

func (e *env) version(id string) string { return installedVersion(filepath.Join(e.opt.ModulesDir, id)) }

func TestPlatformsAreVersionedIndependently(t *testing.T) {
	for _, tc := range []struct{ os, want string }{{"windows", "1.2.0"}, {"linux", "1.1.0"}} {
		e := newEnv(t, tc.os)
		e.ship("bulk", "1.0.0")
		e.publish(ModuleEntry{ID: "bulk", Platforms: []Build{
			e.site.build("bulk", "1.2.0", "windows"), e.site.build("bulk", "1.1.0", "linux")}})
		r := e.apply()
		if len(r) != 1 || r[0].Status != "installed" || e.version("bulk") != tc.want {
			t.Fatalf("%s: results %+v version %s", tc.os, r, e.version("bulk"))
		}
	}
}

func TestOtherPlatformsOnlyIsNotOffered(t *testing.T) {
	e := newEnv(t, "linux")
	e.ship("bulk", "1.0.0")
	e.publish(ModuleEntry{ID: "bulk", Platforms: []Build{e.site.build("bulk", "2.0.0", "windows")}})
	if c := e.check(); len(c.Items) != 0 {
		t.Fatalf("%+v", c)
	}
}

func TestInstallLayoutPointerAndPruning(t *testing.T) {
	e := newEnv(t, "linux")
	e.ship("bulk", "1.0.0")
	e.publish(ModuleEntry{ID: "bulk", Platforms: []Build{e.site.build("bulk", "1.1.0", "linux")}})
	e.apply()
	dir := filepath.Join(e.opt.ModulesDir, "bulk")
	if _, err := os.Stat(filepath.Join(dir, "versions", "1.1.0", "bulk")); err != nil {
		t.Fatal(err)
	}
	if info, _ := os.Stat(filepath.Join(dir, "versions", "1.1.0", "bulk")); runtime.GOOS != "windows" && info.Mode().Perm()&0o100 == 0 {
		t.Fatal("not executable")
	}
	e.publish(ModuleEntry{ID: "bulk", Platforms: []Build{e.site.build("bulk", "1.2.0", "linux")}})
	e.apply()
	entries, _ := os.ReadDir(filepath.Join(dir, "versions"))
	if len(entries) != 1 || entries[0].Name() != "1.2.0" || e.version("bulk") != "1.2.0" {
		t.Fatalf("%v %s", entries, e.version("bulk"))
	}
	if string(mustRead(t, filepath.Join(dir, "bulk"))) != "shipped" {
		t.Fatal("the shipped files must stay untouched")
	}
}

func mustRead(t *testing.T, p string) []byte {
	b, err := os.ReadFile(p)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func TestNoDowngradeAndNoRepeat(t *testing.T) {
	e := newEnv(t, "linux")
	e.ship("bulk", "2.0.0")
	e.publish(ModuleEntry{ID: "bulk", Platforms: []Build{e.site.build("bulk", "1.5.0", "linux")}})
	if c := e.check(); len(c.Items) != 0 || c.Current != 1 {
		t.Fatalf("%+v", c)
	}
	if r := e.apply("bulk"); len(r) != 0 {
		t.Fatalf("%+v", r)
	}
}

func TestHashAndSizeMismatchAreRejectedAndNothingInstalled(t *testing.T) {
	for _, mode := range []string{"hash", "size"} {
		e := newEnv(t, "linux")
		e.ship("bulk", "1.0.0")
		b := e.site.build("bulk", "1.1.0", "linux")
		e.site.files[strings.TrimPrefix(b.Files[1].URL, e.site.srv.URL)] = []byte("tampered!!!!!!!!!!!!")
		if mode == "size" {
			e.site.files[strings.TrimPrefix(b.Files[1].URL, e.site.srv.URL)] = []byte("x")
		}
		if mode == "size" {
			b.Files[1].SHA256 = sum([]byte("x"))
		}
		e.publish(ModuleEntry{ID: "bulk", Platforms: []Build{b}})
		r := e.apply()
		if len(r) != 1 || r[0].Status != "failed" || e.version("bulk") != "1.0.0" {
			t.Fatalf("%s: %+v", mode, r)
		}
		if _, err := os.Stat(filepath.Join(e.opt.ModulesDir, "bulk", "versions")); err == nil {
			t.Fatal("a failed update left files behind")
		}
		if h := readHistory(e.opt.Root, 10); len(h) != 1 || h[0].Action != "failed" {
			t.Fatalf("%+v", h)
		}
	}
}

func TestModuleJSONMustMatchWhatWasPromised(t *testing.T) {
	e := newEnv(t, "linux")
	e.ship("bulk", "1.0.0")
	b := e.site.build("bulk", "1.1.0", "linux")
	b.Files[0] = e.site.put("module.json", "wrong", moduleJSON("bulk", "9.9.9"))
	e.publish(ModuleEntry{ID: "bulk", Platforms: []Build{b}})
	if r := e.apply(); r[0].Status != "failed" || e.version("bulk") != "1.0.0" {
		t.Fatalf("%+v", r)
	}
}

func TestUnsafePathsAndBadDocumentsAreRefused(t *testing.T) {
	good := `{"schema_version":2,"modules":[{"id":"a","platforms":[{"os":"linux","arch":"any","version":"1.0.0","files":[` +
		`{"path":"module.json","url":"https://x/m","size":1,"sha256":"%s"},{"path":"%s","url":"https://x/a","size":1,"sha256":"%s"}]}]}]}`
	h := strings.Repeat("a", 64)
	if _, err := parseModules([]byte(fmt.Sprintf(good, h, "a", h))); err != nil {
		t.Fatal(err)
	}
	for _, bad := range []string{"../a", "/etc/passwd", "..\\a", "C:a", "a/../../b"} {
		if _, err := parseModules([]byte(fmt.Sprintf(good, h, bad, h))); err == nil {
			t.Fatalf("%q was accepted", bad)
		}
	}
	if _, err := parseModules([]byte(fmt.Sprintf(good, "XYZ", "a", h))); err == nil {
		t.Fatal("bad hash accepted")
	}
	if _, err := parseModules([]byte(`{"schema_version":1,"modules":[]}`)); err == nil {
		t.Fatal("old schema accepted")
	}
	if _, err := parseModules([]byte(`not json`)); err == nil {
		t.Fatal("garbage accepted")
	}
}

func TestMinimumShellVersionAndDependencies(t *testing.T) {
	e := newEnv(t, "linux")
	e.ship("base", "1.0.0")
	e.ship("top", "1.0.0")
	top := e.site.build("top", "1.1.0", "linux")
	top.Dependencies = []Dependency{{ID: "base", MinimumVersion: "1.1.0"}}
	base := e.site.build("base", "1.1.0", "linux")
	future := e.site.build("future", "1.0.0", "linux")
	future.MinimumShellVersion = "4.0.0"
	e.publish(ModuleEntry{ID: "top", Platforms: []Build{top}}, ModuleEntry{ID: "base", Platforms: []Build{base}},
		ModuleEntry{ID: "future", Platforms: []Build{future}})
	r := e.apply()
	if len(r) != 2 || r[0].ID != "base" || r[1].ID != "top" || e.version("top") != "1.1.0" || e.version("base") != "1.1.0" {
		t.Fatalf("%+v", r)
	}
	for _, it := range e.check().Items {
		if it.ID == "future" {
			t.Fatal("needs a newer shell yet is offered")
		}
	}
}

func TestMissingDependencySkipsTheModule(t *testing.T) {
	e := newEnv(t, "linux")
	e.ship("top", "1.0.0")
	top := e.site.build("top", "1.1.0", "linux")
	top.Dependencies = []Dependency{{ID: "ghost", MinimumVersion: "1.0.0"}}
	e.publish(ModuleEntry{ID: "top", Platforms: []Build{top}})
	if r := e.apply(); r[0].Status != "skipped" || e.version("top") != "1.0.0" {
		t.Fatalf("%+v", r)
	}
}

func TestNewModulesOnlyInstallWhenNamed(t *testing.T) {
	e := newEnv(t, "linux")
	e.publish(ModuleEntry{ID: "fresh", Platforms: []Build{e.site.build("fresh", "1.0.0", "linux")}})
	if r := e.apply(); len(r) != 0 {
		t.Fatalf("%+v", r)
	}
	if r := e.apply("fresh"); len(r) != 1 || r[0].Status != "installed" || e.version("fresh") != "1.0.0" {
		t.Fatalf("%+v", r)
	}
}

func TestFullAppUpdateSupersedesModuleUpdates(t *testing.T) {
	e := newEnv(t, "linux")
	e.ship("bulk", "1.0.0")
	e.publish(ModuleEntry{ID: "bulk", Platforms: []Build{e.site.build("bulk", "1.1.0", "linux")}})
	e.apply()
	e.ship("bulk", "1.3.0") // a new application release brought newer files
	if e.version("bulk") != "1.3.0" {
		t.Fatal(e.version("bulk"))
	}
	e.check() // tidy runs while checking
	if _, err := os.Stat(filepath.Join(e.opt.ModulesDir, "bulk", "versions")); err == nil {
		t.Fatal("obsolete update was kept")
	}
	if _, ok := readPointer(filepath.Join(e.opt.ModulesDir, "bulk")); ok {
		t.Fatal("obsolete pointer was kept")
	}
}

func TestGitHubSourcesResolve(t *testing.T) {
	u, err := resolveSource("someone/tracker", "modules.json")
	if err != nil || u != "https://github.com/someone/tracker/releases/latest/download/modules.json" {
		t.Fatal(u, err)
	}
	if u, _ := resolveSource("https://example.org/m.json", "modules.json"); u != "https://example.org/m.json" {
		t.Fatal(u)
	}
	if _, err := resolveSource("  ", "modules.json"); err == nil {
		t.Fatal("empty source accepted")
	}
}

func TestOverHTTP(t *testing.T) {
	e := newEnv(t, "linux")
	e.ship("bulk", "1.0.0")
	data, _ := json.Marshal(ModulesDoc{SchemaVersion: 2, Modules: []ModuleEntry{{ID: "bulk", Platforms: []Build{e.site.build("bulk", "1.1.0", "linux")}}}})
	e.site.files["/modules.json"] = data
	e.opt.ModulesSource = e.site.srv.URL + "/modules.json"
	if r := e.apply(); len(r) != 1 || r[0].Status != "installed" {
		t.Fatalf("%+v", r)
	}
}

func TestAppCheckAndDownload(t *testing.T) {
	e := newEnv(t, "windows")
	pkg := []byte("installer bytes")
	e.site.files["/setup.exe"] = pkg
	doc := AppDoc{SchemaVersion: 2, Version: "3.1.0", Changelog: "all new", Platforms: []AppBuild{
		{OS: "windows", Arch: "amd64", Name: "FileStudio-3.1.0-setup.exe", URL: e.site.srv.URL + "/setup.exe", Size: int64(len(pkg)), SHA256: sum(pkg)},
		{OS: "linux", Arch: "amd64", Name: "x.tar.gz", URL: e.site.srv.URL + "/none", Size: 1, SHA256: strings.Repeat("0", 64)}}}
	data, _ := json.Marshal(doc)
	path := filepath.Join(e.dir, "app.json")
	os.WriteFile(path, data, 0o644)
	e.opt.AppSource = path
	a, err := openApp(context.Background(), e.opt)
	if err != nil {
		t.Fatal(err)
	}
	c, err := a.check()
	if err != nil || !c.Update || c.Available != "3.1.0" || c.Size != int64(len(pkg)) {
		t.Fatalf("%+v %v", c, err)
	}
	r := a.download(context.Background())
	if r.Status != "staged" || string(mustRead(t, r.Path)) != string(pkg) {
		t.Fatalf("%+v", r)
	}
	if !strings.Contains(string(mustRead(t, filepath.Join(e.opt.Root, "pending.json"))), "3.1.0") {
		t.Fatal("not recorded")
	}
	// up to date
	e.opt.ShellVersion = "3.1.0"
	a, _ = openApp(context.Background(), e.opt)
	if c, _ := a.check(); c.Update {
		t.Fatal("same version offered")
	}
	if r := a.download(context.Background()); r.Status != "skipped" {
		t.Fatalf("%+v", r)
	}
	// no build for this system
	e.opt.OS, e.opt.ShellVersion = "macos", "3.0.0"
	a, _ = openApp(context.Background(), e.opt)
	if _, err := a.check(); err == nil {
		t.Fatal("expected no build for macos")
	}
}

func TestAppDownloadHashMismatch(t *testing.T) {
	e := newEnv(t, "linux")
	e.site.files["/pkg"] = []byte("changed")
	doc := AppDoc{SchemaVersion: 2, Version: "3.1.0", Platforms: []AppBuild{{OS: "linux", Arch: "amd64", Name: "p.bin",
		URL: e.site.srv.URL + "/pkg", Size: 7, SHA256: sum([]byte("origin!"))}}}
	data, _ := json.Marshal(doc)
	path := filepath.Join(e.dir, "app.json")
	os.WriteFile(path, data, 0o644)
	e.opt.AppSource = path
	a, _ := openApp(context.Background(), e.opt)
	if r := a.download(context.Background()); r.Status != "failed" {
		t.Fatalf("%+v", r)
	}
	if _, err := os.Stat(filepath.Join(e.opt.Root, "pending.json")); err == nil {
		t.Fatal("recorded a bad download")
	}
}

func TestCompareVersions(t *testing.T) {
	for _, c := range []struct {
		a, b string
		w    int
	}{{"1.0.0", "1.0.0", 0}, {"1.10.0", "1.9.0", 1}, {"1.0.0-beta", "1.0.0", -1}, {"3.0.0-phase6", "3.0.0", -1}, {"2.0.0", "10.0.0", -1}} {
		if g := compareVersions(c.a, c.b); g != c.w {
			t.Errorf("%s vs %s = %d", c.a, c.b, g)
		}
	}
}

func TestCommandLine(t *testing.T) {
	e := newEnv(t, "linux")
	e.ship("bulk", "1.0.0")
	e.publish(ModuleEntry{ID: "bulk", Platforms: []Build{e.site.build("bulk", "1.1.0", "linux")}})
	out := filepath.Join(e.dir, "out.txt")
	f, _ := os.Create(out)
	args := func(cmd string, extra ...string) []string {
		return append([]string{cmd, "--root", e.opt.Root, "--modules-dir", e.opt.ModulesDir, "--modules", e.opt.ModulesSource,
			"--shell-version", "3.0.0", "--os", "linux", "--arch", "amd64"}, extra...)
	}
	if code := run(args("check"), f, os.Stderr); code != 0 {
		t.Fatal(code)
	}
	if code := run(args("apply"), f, os.Stderr); code != 0 {
		t.Fatal(code)
	}
	if code := run(args("history"), f, os.Stderr); code != 0 {
		t.Fatal(code)
	}
	f.Close()
	text := string(mustRead(t, out))
	if !strings.Contains(text, `"action":"update"`) || !strings.Contains(text, `"installed"`) {
		t.Fatal(text)
	}
	if run([]string{"rollback", "--root", e.opt.Root}, f, os.Stderr) == 0 {
		t.Fatal("rollback must not exist")
	}
}
