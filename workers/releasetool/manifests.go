package main

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
)

// Output types: the same shapes the updater reads (workers/updater/metadata.go).
type outFile struct {
	Path   string `json:"path"`
	URL    string `json:"url"`
	Size   int64  `json:"size"`
	SHA256 string `json:"sha256"`
}
type outBuild struct {
	OS                  string    `json:"os"`
	Arch                string    `json:"arch"`
	Version             string    `json:"version"`
	MinimumShellVersion string    `json:"minimum_shell_version"`
	Changelog           string    `json:"changelog"`
	Files               []outFile `json:"files"`
}
type outModule struct {
	ID        string     `json:"id"`
	Platforms []outBuild `json:"platforms"`
}
type modulesDoc struct {
	SchemaVersion int         `json:"schema_version"`
	Modules       []outModule `json:"modules"`
}

func compareVersions(a, b string) int {
	ma, mb := verPattern.FindStringSubmatch(a), verPattern.FindStringSubmatch(b)
	if ma == nil || mb == nil {
		return strings.Compare(a, b)
	}
	for i := 1; i <= 3; i++ {
		x, _ := strconv.Atoi(ma[i])
		y, _ := strconv.Atoi(mb[i])
		if x != y {
			if x < y {
				return -1
			}
			return 1
		}
	}
	switch {
	case ma[4] == mb[4]:
		return 0
	case ma[4] == "":
		return 1
	case mb[4] == "":
		return -1
	}
	return strings.Compare(ma[4], mb[4])
}

// cmdModulesJSON merges the new components into the previous modules.json. The updater reads only the latest
// release, so the file must list everything that is current: components that did not change keep their old entry
// (and their old download addresses), and only changed ones point at this release. A version that is not newer is
// never published again, and a changed build under the same version is reported, not published.
func cmdModulesJSON(f map[string]string) error {
	if err := need(f, "fragments", "base-url", "out"); err != nil {
		return err
	}
	base := strings.TrimRight(f["base-url"], "/")
	if !strings.HasPrefix(base, "https://") {
		return fmt.Errorf("--base-url must be https")
	}
	doc := modulesDoc{SchemaVersion: 2}
	if f["previous"] != "" {
		if data, err := os.ReadFile(f["previous"]); err == nil {
			if err := json.Unmarshal(data, &doc); err != nil {
				return fmt.Errorf("previous modules.json: %w", err)
			}
			doc.SchemaVersion = 2
		}
	}
	builds := map[string]map[string]outBuild{} // id -> "os/arch" -> build
	for _, m := range doc.Modules {
		builds[m.ID] = map[string]outBuild{}
		for _, b := range m.Platforms {
			builds[m.ID][b.OS+"/"+b.Arch] = b
		}
	}
	paths, _ := filepath.Glob(filepath.Join(f["fragments"], "*.fragment"))
	sort.Strings(paths)
	var assets []string
	seenAsset := map[string]bool{}
	for _, p := range paths {
		data, err := os.ReadFile(p)
		if err != nil {
			return err
		}
		var frag Fragment
		if err := json.Unmarshal(data, &frag); err != nil {
			return fmt.Errorf("%s: %w", p, err)
		}
		for _, c := range frag.Components {
			key := c.OS + "/" + c.Arch
			if builds[c.ID] == nil {
				builds[c.ID] = map[string]outBuild{}
			}
			if prev, ok := builds[c.ID][key]; ok {
				cmp := compareVersions(c.Version, prev.Version)
				if cmp < 0 {
					fmt.Fprintf(os.Stderr, "warning: %s %s is older than the published %s; not published\n", c.ID, c.Version, prev.Version)
					continue
				}
				if cmp == 0 {
					if !sameHashes(prev, c) {
						fmt.Fprintf(os.Stderr, "warning: %s %s on %s changed without a version bump; the published build is kept. Raise the version in module.json to publish it\n", c.ID, c.Version, key)
					}
					continue
				}
			}
			b := outBuild{OS: c.OS, Arch: c.Arch, Version: c.Version, MinimumShellVersion: c.MinimumShellVersion, Changelog: c.Changelog}
			for _, cf := range c.Files {
				b.Files = append(b.Files, outFile{Path: cf.Path, URL: base + "/" + cf.Asset, Size: cf.Size, SHA256: cf.SHA256})
				if !seenAsset[cf.Asset] {
					seenAsset[cf.Asset] = true
					assets = append(assets, cf.Asset)
				}
			}
			builds[c.ID][key] = b
		}
	}
	doc.Modules = nil
	for id, byKey := range builds {
		m := outModule{ID: id}
		for _, b := range byKey {
			m.Platforms = append(m.Platforms, b)
		}
		doc.Modules = append(doc.Modules, m)
	}
	sort.Slice(doc.Modules, func(i, j int) bool { return doc.Modules[i].ID < doc.Modules[j].ID })
	for i := range doc.Modules {
		ps := doc.Modules[i].Platforms
		sort.Slice(ps, func(a, b int) bool { return ps[a].OS+ps[a].Arch < ps[b].OS+ps[b].Arch })
	}
	out, _ := json.MarshalIndent(doc, "", "  ")
	if err := os.WriteFile(f["out"], append(out, '\n'), 0o644); err != nil {
		return err
	}
	if f["assets-out"] != "" {
		sort.Strings(assets)
		return os.WriteFile(f["assets-out"], []byte(strings.Join(assets, "\n")+"\n"), 0o644)
	}
	return nil
}

func sameHashes(prev outBuild, c Component) bool {
	if len(prev.Files) != len(c.Files) {
		return false
	}
	want := map[string]string{}
	for _, x := range prev.Files {
		want[x.Path] = x.SHA256
	}
	for _, x := range c.Files {
		if want[x.Path] != x.SHA256 {
			return false
		}
	}
	return true
}

// ---- app.json ---------------------------------------------------------------------------------------------------

type appBuild struct {
	OS     string `json:"os"`
	Arch   string `json:"arch"`
	Name   string `json:"name"`
	URL    string `json:"url"`
	Size   int64  `json:"size"`
	SHA256 string `json:"sha256"`
}
type appDoc struct {
	SchemaVersion int        `json:"schema_version"`
	Version       string     `json:"version"`
	Changelog     string     `json:"changelog"`
	Platforms     []appBuild `json:"platforms"`
}

// Installers are named FileStudio-<version>-<os>-<arch>[-setup].<ext>. One file per operating system and architecture
// goes into app.json (the setup program, the disk image, the .deb); the .rpm and the .tar.gz are separate downloads.
var installerName = regexp.MustCompile(`^FileStudio-(.+?)-(windows|macos|linux)-(x64|amd64|arm64)(?:-setup)?\.(exe|dmg|deb)$`)

func cmdAppJSON(f map[string]string) error {
	if err := need(f, "dir", "version", "base-url", "out"); err != nil {
		return err
	}
	if !verPattern.MatchString(f["version"]) {
		return fmt.Errorf("--version must look like 3.1.0")
	}
	base := strings.TrimRight(f["base-url"], "/")
	if !strings.HasPrefix(base, "https://") {
		return fmt.Errorf("--base-url must be https")
	}
	notes := ""
	if f["notes"] != "" {
		if data, err := os.ReadFile(f["notes"]); err == nil {
			notes = strings.TrimSpace(string(data))
		}
	}
	doc := appDoc{SchemaVersion: 2, Version: f["version"], Changelog: notes}
	entries, err := os.ReadDir(f["dir"])
	if err != nil {
		return err
	}
	for _, e := range entries {
		m := installerName.FindStringSubmatch(e.Name())
		if m == nil || m[1] != f["version"] {
			continue
		}
		sum, size, err := hashFile(filepath.Join(f["dir"], e.Name()))
		if err != nil {
			return err
		}
		arch := m[3]
		if arch == "x64" {
			arch = "amd64"
		}
		doc.Platforms = append(doc.Platforms, appBuild{OS: m[2], Arch: arch, Name: e.Name(), URL: base + "/" + e.Name(), Size: size, SHA256: sum})
	}
	if len(doc.Platforms) == 0 {
		return fmt.Errorf("no installers for version %s found in %s", f["version"], f["dir"])
	}
	sort.Slice(doc.Platforms, func(i, j int) bool {
		return doc.Platforms[i].OS+doc.Platforms[i].Arch < doc.Platforms[j].OS+doc.Platforms[j].Arch
	})
	out, _ := json.MarshalIndent(doc, "", "  ")
	return os.WriteFile(f["out"], append(out, '\n'), 0o644)
}
