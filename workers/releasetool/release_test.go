package main

import (
	"encoding/json"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

func write(t *testing.T, p, s string) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(p, []byte(s), 0o755); err != nil {
		t.Fatal(err)
	}
}

func mod(t *testing.T, root, id, version, binary string, extra string) {
	write(t, filepath.Join(root, id, "module.json"),
		`{"id":"`+id+`","version":"`+version+`","executable":"`+id+`","minimum_shell_version":"3.0.0"`+extra+`}`)
	write(t, filepath.Join(root, id, id), binary)
}

func readModules(t *testing.T, p string) modulesDoc {
	t.Helper()
	data, err := os.ReadFile(p)
	if err != nil {
		t.Fatal(err)
	}
	var d modulesDoc
	if err := json.Unmarshal(data, &d); err != nil {
		t.Fatal(err)
	}
	return d
}

func find(d modulesDoc, id, os string) *outBuild {
	for _, m := range d.Modules {
		if m.ID == id {
			for i := range m.Platforms {
				if m.Platforms[i].OS == os {
					return &m.Platforms[i]
				}
			}
		}
	}
	return nil
}

func TestComponentsAndModulesJSON(t *testing.T) {
	dir := t.TempDir()
	src := filepath.Join(dir, "modules")
	mod(t, src, "alpha", "1.1.0", "binary-a", "")
	mod(t, src, "beta", "2.0.0", "binary-b", "")
	mod(t, src, "windows-tool", "1.0.0", "w", `,"platforms":["windows"]`)
	write(t, filepath.Join(src, "jar-mod", "module.json"),
		`{"id":"jar-mod","version":"1.0.0","executable":"jar-mod.jar","launcher":"java-jar"}`)
	write(t, filepath.Join(src, "jar-mod", "jar-mod.jar"), "jar")
	write(t, filepath.Join(src, "jar-mod", "lib", "dep.jar"), "dep")
	write(t, filepath.Join(src, "alpha", "versions", "9.9.9", "module.json"), "{}") // never part of a build
	write(t, filepath.Join(src, "alpha", "current.json"), "{}")

	out1 := filepath.Join(dir, "c1")
	if err := cmdComponents(map[string]string{"dir": src, "os": "linux", "arch": "amd64", "out": out1}); err != nil {
		t.Fatal(err)
	}
	if err := cmdComponents(map[string]string{"dir": src, "os": "linux", "arch": "amd64", "out": out1, "java": "true"}); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(out1, "alpha__1.1.0__linux-amd64__alpha")); err != nil {
		t.Fatal("asset names carry id, version and arch:", err)
	}
	if _, err := os.Stat(filepath.Join(out1, "jar-mod__1.0.0__any__lib--dep.jar")); err != nil {
		t.Fatal("nested paths use --:", err)
	}
	for _, bad := range []string{"alpha__1.1.0__linux-amd64__versions--9.9.9--module.json", "alpha__1.1.0__linux-amd64__current.json"} {
		if _, err := os.Stat(filepath.Join(out1, bad)); err == nil {
			t.Fatal("the updater's own files must not be published:", bad)
		}
	}

	base1 := "https://github.com/me/app/releases/download/v1"
	m1 := filepath.Join(dir, "modules1.json")
	list1 := filepath.Join(dir, "assets1.txt")
	if err := cmdModulesJSON(map[string]string{"fragments": out1, "base-url": base1, "out": m1, "assets-out": list1}); err != nil {
		t.Fatal(err)
	}
	d1 := readModules(t, m1)
	if find(d1, "alpha", "linux") == nil || find(d1, "alpha", "windows") != nil {
		t.Fatal("a Go module is listed only for the platform that was built")
	}
	if find(d1, "windows-tool", "linux") != nil {
		t.Fatal("a Windows-only module is not offered for Linux")
	}
	for _, osName := range osNames {
		b := find(d1, "jar-mod", osName)
		if b == nil || b.Arch != "any" || len(b.Files) != 3 {
			t.Fatalf("a Java module is listed once per system with arch any: %+v", b)
		}
	}
	if u := find(d1, "alpha", "linux").Files[0].URL; !strings.HasPrefix(u, base1+"/alpha__1.1.0__linux-amd64__") {
		t.Fatal("url:", u)
	}

	// Second release: only alpha changes (new version). beta is rebuilt with identical content and jar-mod changes
	// without a version bump; both must keep their old entry and their old download addresses.
	mod(t, src, "alpha", "1.2.0", "binary-a2", "")
	write(t, filepath.Join(src, "jar-mod", "jar-mod.jar"), "jar-changed")
	out2 := filepath.Join(dir, "c2")
	_ = cmdComponents(map[string]string{"dir": src, "os": "linux", "arch": "amd64", "out": out2})
	_ = cmdComponents(map[string]string{"dir": src, "os": "linux", "arch": "amd64", "out": out2, "java": "true"})
	base2 := "https://github.com/me/app/releases/download/v2"
	m2 := filepath.Join(dir, "modules2.json")
	list2 := filepath.Join(dir, "assets2.txt")
	if err := cmdModulesJSON(map[string]string{"fragments": out2, "base-url": base2, "previous": m1, "out": m2, "assets-out": list2}); err != nil {
		t.Fatal(err)
	}
	d2 := readModules(t, m2)
	if v := find(d2, "alpha", "linux").Version; v != "1.2.0" {
		t.Fatal("alpha should be updated:", v)
	}
	if u := find(d2, "alpha", "linux").Files[0].URL; !strings.HasPrefix(u, base2+"/") {
		t.Fatal("the new build points at the new release:", u)
	}
	if u := find(d2, "beta", "linux").Files[0].URL; !strings.HasPrefix(u, base1+"/") {
		t.Fatal("an unchanged module keeps its old address:", u)
	}
	if u := find(d2, "jar-mod", "linux").Files[0].URL; !strings.HasPrefix(u, base1+"/") {
		t.Fatal("a changed build without a version bump is not published:", u)
	}
	if v := find(d2, "windows-tool", "windows"); v != nil {
		t.Fatal("not built on this run, and not in the previous file either")
	}
	assets, _ := os.ReadFile(list2)
	if strings.Contains(string(assets), "beta__") || strings.Contains(string(assets), "jar-mod__") || !strings.Contains(string(assets), "alpha__1.2.0__") {
		t.Fatalf("only the changed module is uploaded:\n%s", assets)
	}

	// Never a downgrade.
	mod(t, src, "alpha", "1.0.0", "old", "")
	out3 := filepath.Join(dir, "c3")
	_ = cmdComponents(map[string]string{"dir": src, "os": "linux", "arch": "amd64", "out": out3})
	m3 := filepath.Join(dir, "modules3.json")
	if err := cmdModulesJSON(map[string]string{"fragments": out3, "base-url": base2, "previous": m2, "out": m3}); err != nil {
		t.Fatal(err)
	}
	if v := find(readModules(t, m3), "alpha", "linux").Version; v != "1.2.0" {
		t.Fatal("downgrade published:", v)
	}

	if err := cmdModulesJSON(map[string]string{"fragments": out3, "base-url": "http://insecure.example", "out": m3}); err == nil {
		t.Fatal("plain http addresses are refused")
	}
}

// The real updater must accept the files, so a release cannot publish metadata that no installation can read.
func TestTheRealUpdaterReadsWhatWeWrite(t *testing.T) {
	if runtime.GOOS != "linux" || runtime.GOARCH != "amd64" {
		t.Skip("the fixture is built for linux/amd64")
	}
	dir := t.TempDir()
	bin := filepath.Join(dir, "updater")
	build := exec.Command("go", "build", "-o", bin, "./updater")
	build.Dir = ".."
	if out, err := build.CombinedOutput(); err != nil {
		t.Fatalf("building the updater: %v\n%s", err, out)
	}
	src := filepath.Join(dir, "src")
	mod(t, src, "alpha", "1.2.0", "binary", "")
	frag := filepath.Join(dir, "frag")
	if err := cmdComponents(map[string]string{"dir": src, "os": "linux", "arch": "amd64", "out": frag}); err != nil {
		t.Fatal(err)
	}
	modulesFile := filepath.Join(dir, "modules.json")
	if err := cmdModulesJSON(map[string]string{"fragments": frag, "base-url": "https://github.com/me/app/releases/download/v1", "out": modulesFile}); err != nil {
		t.Fatal(err)
	}
	installed := filepath.Join(dir, "installed")
	mod(t, installed, "alpha", "1.0.0", "old", "")
	out, err := exec.Command(bin, "check", "--modules", modulesFile, "--root", filepath.Join(dir, "root"),
		"--modules-dir", installed, "--shell-version", "3.0.0").CombinedOutput()
	if err != nil {
		t.Fatalf("check failed: %v\n%s", err, out)
	}
	if !strings.Contains(string(out), `"alpha"`) || !strings.Contains(string(out), "1.2.0") || strings.Contains(string(out), `"error"`) {
		t.Fatalf("the updater did not see the update:\n%s", out)
	}

	// app.json
	inst := filepath.Join(dir, "inst")
	for _, n := range []string{"FileStudio-3.5.0-windows-x64-setup.exe", "FileStudio-3.5.0-macos-arm64.dmg",
		"FileStudio-3.5.0-linux-amd64.deb", "FileStudio-3.5.0-linux-amd64.rpm", "FileStudio-3.5.0-linux-amd64.tar.gz", "FileStudio-3.4.0-linux-amd64.deb"} {
		write(t, filepath.Join(inst, n), "payload "+n)
	}
	appFile := filepath.Join(dir, "app.json")
	if err := cmdAppJSON(map[string]string{"dir": inst, "version": "3.5.0", "base-url": "https://github.com/me/app/releases/download/v3.5.0", "out": appFile}); err != nil {
		t.Fatal(err)
	}
	data, _ := os.ReadFile(appFile)
	var app appDoc
	_ = json.Unmarshal(data, &app)
	if len(app.Platforms) != 3 {
		t.Fatalf("one installer per system, only for this version: %+v", app.Platforms)
	}
	out, err = exec.Command(bin, "app-check", "--app", appFile, "--root", filepath.Join(dir, "root"), "--shell-version", "3.0.0").CombinedOutput()
	if err != nil || !strings.Contains(string(out), "3.5.0") || strings.Contains(string(out), `"error"`) {
		t.Fatalf("app-check: %v\n%s", err, out)
	}
	if err := cmdAppJSON(map[string]string{"dir": filepath.Join(dir, "src"), "version": "3.5.0", "base-url": "https://x.example/r", "out": appFile}); err == nil {
		t.Fatal("no installers must be an error")
	}
}

func TestNotesNeedAChangelogEntry(t *testing.T) {
	dir := t.TempDir()
	log := filepath.Join(dir, "changelog.json")
	write(t, log, `{"schema_version":1,"versions":[{"version":"3.0.0","date":"2026-12-14","title":"First release","changes":[{"type":"new","text":"Everything."}]}]}`)
	out := filepath.Join(dir, "notes.md")
	if err := cmdNotes(map[string]string{"changelog": log, "version": "3.0.0", "out": out}); err != nil {
		t.Fatal(err)
	}
	data, _ := os.ReadFile(out)
	if !strings.Contains(string(data), "First release") || !strings.Contains(string(data), "Everything.") || !strings.Contains(string(data), "not signed") {
		t.Fatalf("notes:\n%s", data)
	}
	if err := cmdNotes(map[string]string{"changelog": log, "version": "3.1.0", "out": out}); err == nil {
		t.Fatal("a version without a changelog entry must be refused")
	}
}

func TestChecksums(t *testing.T) {
	dir := t.TempDir()
	write(t, filepath.Join(dir, "a.txt"), "hello")
	out := filepath.Join(dir, "SHA256SUMS")
	if err := cmdChecksums(map[string]string{"dir": dir, "out": out}); err != nil {
		t.Fatal(err)
	}
	data, _ := os.ReadFile(out)
	if string(data) != "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824  a.txt\n" {
		t.Fatalf("%q", data)
	}
}
