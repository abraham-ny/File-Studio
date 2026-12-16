package main

import (
	"archive/zip"
	"bytes"
	"context"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

func makeZip(t *testing.T, entries map[string]string) []byte {
	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	for name, body := range entries {
		w, err := zw.Create(name)
		if err != nil {
			t.Fatal(err)
		}
		w.Write([]byte(body))
	}
	zw.Close()
	return buf.Bytes()
}

func goodZip(t *testing.T, id, version string) []byte {
	return makeZip(t, map[string]string{"module.json": string(moduleJSON(id, version)), id: "binary"})
}

func (e *env) install(id, version string, data []byte) Result {
	e.site.files["/pkg-"+id+version] = data
	return installPackage(context.Background(), e.opt.layout, packageRequest{ID: id, Version: version,
		URL: e.site.srv.URL + "/pkg-" + id + version, SHA256: sum(data)})
}

func TestPackageInstallAndRemove(t *testing.T) {
	e := newEnv(t, "linux")
	r := e.install("market-tool", "1.0.0", goodZip(t, "market-tool", "1.0.0"))
	if r.Status != "installed" || e.version("market-tool") != "1.0.0" {
		t.Fatalf("%+v", r)
	}
	if info, _ := os.Stat(filepath.Join(e.opt.ModulesDir, "market-tool", "versions", "1.0.0", "market-tool")); info == nil || (runtime.GOOS != "windows" && info.Mode().Perm()&0o100 == 0) {
		t.Fatal("executable missing or not executable")
	}
	if r := e.install("market-tool", "1.0.0", goodZip(t, "market-tool", "1.0.0")); r.Status != "skipped" {
		t.Fatalf("%+v", r)
	}
	if r := e.install("market-tool", "1.1.0", goodZip(t, "market-tool", "1.1.0")); r.Status != "installed" || e.version("market-tool") != "1.1.0" {
		t.Fatalf("%+v", r)
	}
	if r := removeModule(e.opt.layout, "market-tool"); r.Status != "removed" {
		t.Fatalf("%+v", r)
	}
	if _, err := os.Stat(filepath.Join(e.opt.ModulesDir, "market-tool")); err == nil {
		t.Fatal("not removed")
	}
	h := readHistory(e.opt.Root, 10)
	if len(h) != 3 || h[2].Action != "remove" {
		t.Fatalf("%+v", h)
	}
}

func TestPackageRejections(t *testing.T) {
	e := newEnv(t, "linux")
	good := goodZip(t, "market-tool", "1.0.0")
	cases := map[string][]byte{
		"zip slip":      makeZip(t, map[string]string{"../evil": "x", "module.json": string(moduleJSON("market-tool", "1.0.0")), "market-tool": "b"}),
		"absolute":      makeZip(t, map[string]string{"/etc/evil": "x"}),
		"backslash":     makeZip(t, map[string]string{"a\\b": "x"}),
		"wrong id":      goodZip(t, "other-tool", "1.0.0"),
		"wrong version": goodZip(t, "market-tool", "2.0.0"),
		"no executable": makeZip(t, map[string]string{"module.json": string(moduleJSON("market-tool", "1.0.0"))}),
		"not a zip":     []byte("hello"),
	}
	for name, data := range cases {
		r := e.install("market-tool", "1.0.0", data)
		if r.Status != "failed" {
			t.Errorf("%s: %+v", name, r)
		}
		if e.version("market-tool") != "" {
			t.Fatalf("%s left an installed version", name)
		}
	}
	// hash mismatch
	e.site.files["/x"] = good
	r := installPackage(context.Background(), e.opt.layout, packageRequest{ID: "market-tool", Version: "1.0.0", URL: e.site.srv.URL + "/x", SHA256: strings.Repeat("0", 64)})
	if r.Status != "failed" || !strings.Contains(r.Detail, "SHA-256") {
		t.Fatalf("%+v", r)
	}
	// bad request fields
	for _, req := range []packageRequest{{ID: "../x", Version: "1.0.0", URL: "https://x/y", SHA256: sum(good)}, {ID: "market-tool", Version: "x", URL: "https://x/y", SHA256: sum(good)},
		{ID: "market-tool", Version: "1.0.0", URL: "ftp://x/y", SHA256: sum(good)}, {ID: "market-tool", Version: "1.0.0", URL: "https://x/y", SHA256: "nothex"}} {
		if r := installPackage(context.Background(), e.opt.layout, req); r.Status != "failed" {
			t.Errorf("%+v accepted: %+v", req, r)
		}
	}
	if entries, _ := os.ReadDir(filepath.Join(e.opt.Root, "staging")); len(entries) != 0 {
		t.Fatal("staging was not cleaned up")
	}
}

func TestShippedModulesCannotBeRemovedOrDowngradedByTheMarketplace(t *testing.T) {
	e := newEnv(t, "linux")
	e.ship("stock-tool", "2.0.0")
	if r := removeModule(e.opt.layout, "stock-tool"); r.Status != "failed" {
		t.Fatalf("%+v", r)
	}
	if r := e.install("stock-tool", "1.0.0", goodZip(t, "stock-tool", "1.0.0")); r.Status != "skipped" {
		t.Fatalf("%+v", r)
	}
	if r := removeModule(e.opt.layout, "never-installed"); r.Status != "skipped" {
		t.Fatalf("%+v", r)
	}
}

func TestCommandLinePackageInstall(t *testing.T) {
	e := newEnv(t, "linux")
	data := goodZip(t, "cli-tool", "1.0.0")
	e.site.files["/cli.zip"] = data
	f, _ := os.Create(filepath.Join(e.dir, "o.txt"))
	defer f.Close()
	args := []string{"package-install", "--root", e.opt.Root, "--modules-dir", e.opt.ModulesDir, "--id", "cli-tool", "--version", "1.0.0",
		"--url", e.site.srv.URL + "/cli.zip", "--sha256", strings.ToUpper(sum(data))}
	if code := run(args, f, os.Stderr); code != 0 || e.version("cli-tool") != "1.0.0" {
		t.Fatal(code, e.version("cli-tool"))
	}
	if code := run([]string{"remove", "--root", e.opt.Root, "--modules-dir", e.opt.ModulesDir, "--id", "cli-tool"}, f, os.Stderr); code != 0 {
		t.Fatal(code)
	}
}
