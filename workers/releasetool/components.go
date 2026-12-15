package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
)

var (
	idPattern  = regexp.MustCompile(`^[a-z0-9][a-z0-9-]{0,63}$`)
	verPattern = regexp.MustCompile(`^(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?$`)
	osNames    = []string{"windows", "linux", "macos"}
)

// CFile is a file of a component and the release asset it is published as. Release assets are a flat list, so the
// asset name carries the module id, version and platform; "/" in the path becomes "--".
type CFile struct {
	Path   string `json:"path"`
	Asset  string `json:"asset"`
	Size   int64  `json:"size"`
	SHA256 string `json:"sha256"`
}

type Component struct {
	ID                  string  `json:"id"`
	OS                  string  `json:"os"`
	Arch                string  `json:"arch"`
	Version             string  `json:"version"`
	MinimumShellVersion string  `json:"minimum_shell_version"`
	Changelog           string  `json:"changelog"`
	Files               []CFile `json:"files"`
}

type Fragment struct {
	Components []Component `json:"components"`
}

type moduleJSON struct {
	ID                  string   `json:"id"`
	Version             string   `json:"version"`
	Launcher            string   `json:"launcher"`
	Platforms           []string `json:"platforms"`
	MinimumShellVersion string   `json:"minimum_shell_version"`
	Changelog           string   `json:"changelog"`
}

func hashFile(p string) (string, int64, error) {
	f, err := os.Open(p)
	if err != nil {
		return "", 0, err
	}
	defer f.Close()
	h := sha256.New()
	n, err := io.Copy(h, f)
	return hex.EncodeToString(h.Sum(nil)), n, err
}

func copyFile(from, to string) error {
	in, err := os.Open(from)
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.Create(to)
	if err != nil {
		return err
	}
	if _, err := io.Copy(out, in); err != nil {
		out.Close()
		return err
	}
	return out.Close()
}

// cmdComponents turns every installed-layout module folder into release assets plus a fragment describing them.
// Go modules are built per platform; Java modules are one set of files for every operating system, so they are
// described once per system with arch "any" and only when --java true is given (one build job does that).
func cmdComponents(f map[string]string) error {
	if err := need(f, "dir", "os", "arch", "out"); err != nil {
		return err
	}
	osName, arch := f["os"], f["arch"]
	if !contains(osNames, osName) {
		return fmt.Errorf("unknown --os %q", osName)
	}
	if err := os.MkdirAll(f["out"], 0o755); err != nil {
		return err
	}
	entries, err := os.ReadDir(f["dir"])
	if err != nil {
		return err
	}
	var frag Fragment
	for _, e := range entries {
		dir := filepath.Join(f["dir"], e.Name())
		data, err := os.ReadFile(filepath.Join(dir, "module.json"))
		if err != nil {
			continue // not a module folder
		}
		var m moduleJSON
		if err := json.Unmarshal(data, &m); err != nil {
			return fmt.Errorf("%s: %w", e.Name(), err)
		}
		if m.ID != e.Name() || !idPattern.MatchString(m.ID) || !verPattern.MatchString(m.Version) {
			return fmt.Errorf("%s: module.json has a bad id or version", e.Name())
		}
		java := m.Launcher == "java-jar"
		if java && f["java"] != "true" {
			continue
		}
		systems := []string{osName}
		buildArch := arch
		if java {
			systems, buildArch = osNames, "any"
		}
		label := osName + "-" + arch // Windows and Linux builds of the same module must not share asset names
		if java {
			label = "any"
		}
		files, err := collect(dir, m, label, f["out"])
		if err != nil {
			return fmt.Errorf("%s: %w", m.ID, err)
		}
		min := m.MinimumShellVersion
		if min == "" {
			min = "3.0.0"
		}
		for _, s := range systems {
			if len(m.Platforms) > 0 && !contains(m.Platforms, s) {
				continue // for example the Windows-only disk tools
			}
			change := m.Changelog
			if change == "" {
				change = "Version " + m.Version + "."
			}
			frag.Components = append(frag.Components, Component{ID: m.ID, OS: s, Arch: buildArch, Version: m.Version,
				MinimumShellVersion: min, Changelog: change, Files: files})
		}
	}
	sort.Slice(frag.Components, func(i, j int) bool {
		a, b := frag.Components[i], frag.Components[j]
		return a.ID+a.OS < b.ID+b.OS
	})
	out, _ := json.MarshalIndent(frag, "", "  ")
	name := fmt.Sprintf("components-%s-%s.json", osName, arch)
	if f["java"] == "true" {
		name = "components-java.json"
	}
	return os.WriteFile(filepath.Join(f["out"], name+".fragment"), out, 0o644)
}

func collect(dir string, m moduleJSON, label, out string) ([]CFile, error) {
	var files []CFile
	err := filepath.Walk(dir, func(p string, info os.FileInfo, err error) error {
		if err != nil {
			return err
		}
		rel, _ := filepath.Rel(dir, p)
		rel = filepath.ToSlash(rel)
		if info.IsDir() {
			if rel == "versions" {
				return filepath.SkipDir // written by the updater on a person's computer, never part of a build
			}
			return nil
		}
		if rel == "current.json" || rel == ".seeded" || !info.Mode().IsRegular() {
			return nil
		}
		if strings.Count(rel, "/") > 2 {
			return fmt.Errorf("%s is nested too deeply (three levels at most)", rel)
		}
		sum, size, err := hashFile(p)
		if err != nil {
			return err
		}
		asset := fmt.Sprintf("%s__%s__%s__%s", m.ID, m.Version, label, strings.ReplaceAll(rel, "/", "--"))
		if err := copyFile(p, filepath.Join(out, asset)); err != nil {
			return err
		}
		files = append(files, CFile{Path: rel, Asset: asset, Size: size, SHA256: sum})
		return nil
	})
	if err != nil {
		return nil, err
	}
	if len(files) == 0 || len(files) > 200 {
		return nil, fmt.Errorf("%d files (1 to 200 allowed)", len(files))
	}
	hasModuleJSON := false
	for _, x := range files {
		hasModuleJSON = hasModuleJSON || x.Path == "module.json"
	}
	if !hasModuleJSON {
		return nil, fmt.Errorf("module.json is missing")
	}
	sort.Slice(files, func(i, j int) bool { return files[i].Path < files[j].Path })
	return files, nil
}

func contains(list []string, s string) bool {
	for _, x := range list {
		if x == s {
			return true
		}
	}
	return false
}
