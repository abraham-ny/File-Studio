package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"path"
	"regexp"
	"strconv"
	"strings"
)

// Module update metadata (modules.json, published in the latest release of the tracking repository) and app
// metadata (app.json, published in the latest release of the app repository). See UPDATE_SPECIFICATION.md.
//
// Integrity only: every file has a size and SHA-256 that must match. Nothing here proves who published a file;
// that rests on the release repositories and HTTPS.

type File struct {
	Path   string `json:"path"` // relative path inside the module folder, e.g. "bulk-renamer.exe" or "lib/gson.jar"
	URL    string `json:"url"`
	Size   int64  `json:"size"`
	SHA256 string `json:"sha256"`
}

type Dependency struct {
	ID             string `json:"id"`
	MinimumVersion string `json:"minimum_version"`
}

// Build is one module on one platform. Platforms are versioned independently, so a fix can ship for Windows
// while Linux stays on its older build.
type Build struct {
	OS                  string       `json:"os"`   // windows, linux, macos
	Arch                string       `json:"arch"` // amd64, arm64, or any
	Version             string       `json:"version"`
	MinimumShellVersion string       `json:"minimum_shell_version"`
	Changelog           string       `json:"changelog"`
	Dependencies        []Dependency `json:"dependencies"`
	Files               []File       `json:"files"`
}

type ModuleEntry struct {
	ID        string  `json:"id"`
	Platforms []Build `json:"platforms"`
}

type ModulesDoc struct {
	SchemaVersion int           `json:"schema_version"`
	Modules       []ModuleEntry `json:"modules"`
}

// AppBuild is the full application for one platform.
type AppBuild struct {
	OS        string `json:"os"`
	Arch      string `json:"arch"`
	Name      string `json:"name"` // file name to save as, e.g. FileStudio-3.1.0-setup.exe
	URL       string `json:"url"`
	Size      int64  `json:"size"`
	SHA256    string `json:"sha256"`
	Changelog string `json:"changelog"`
}

type AppDoc struct {
	SchemaVersion int        `json:"schema_version"`
	Version       string     `json:"version"`
	Changelog     string     `json:"changelog"`
	Platforms     []AppBuild `json:"platforms"`
}

const (
	maxFileSize  = 512 << 20
	maxModuleSum = 1 << 30
	maxFiles     = 200
	schema       = 2
)

var (
	idPattern   = regexp.MustCompile(`^[a-z0-9][a-z0-9-]{0,63}$`)
	verPattern  = regexp.MustCompile(`^(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?$`)
	hashPattern = regexp.MustCompile(`^[0-9a-f]{64}$`)
	osNames     = map[string]bool{"windows": true, "linux": true, "macos": true}
	// "darwin" is accepted as another name for macos so a publisher can use Go's GOOS values.
)

func normOS(s string) string {
	if s == "darwin" {
		return "macos"
	}
	return s
}

func decodeStrict(data []byte, v any) error {
	if err := json.Unmarshal(data, v); err != nil {
		return fmt.Errorf("the metadata is not valid JSON: %w", err)
	}
	return nil
}

func parseModules(data []byte) (*ModulesDoc, error) {
	var d ModulesDoc
	if err := decodeStrict(data, &d); err != nil {
		return nil, err
	}
	if d.SchemaVersion != schema {
		return nil, fmt.Errorf("unsupported metadata schema %d", d.SchemaVersion)
	}
	if len(d.Modules) > 500 {
		return nil, errors.New("too many modules listed")
	}
	seen := map[string]bool{}
	for i := range d.Modules {
		m := &d.Modules[i]
		if !idPattern.MatchString(m.ID) {
			return nil, fmt.Errorf("module %d: invalid id", i)
		}
		if seen[m.ID] {
			return nil, fmt.Errorf("module %s is listed twice", m.ID)
		}
		seen[m.ID] = true
		plat := map[string]bool{}
		for j := range m.Platforms {
			b := &m.Platforms[j]
			b.OS = normOS(b.OS)
			if err := b.validate(); err != nil {
				return nil, fmt.Errorf("module %s, build %d: %w", m.ID, j, err)
			}
			key := b.OS + "/" + b.Arch
			if plat[key] {
				return nil, fmt.Errorf("module %s lists %s twice", m.ID, key)
			}
			plat[key] = true
		}
	}
	return &d, nil
}

func (b *Build) validate() error {
	if !osNames[b.OS] {
		return errors.New("unknown os " + b.OS)
	}
	if b.Arch == "" {
		return errors.New("arch is required (use any if it does not matter)")
	}
	if !verPattern.MatchString(b.Version) || strings.Contains(b.Version, "-") {
		return errors.New("version must be x.y.z")
	}
	if b.MinimumShellVersion != "" && !verPattern.MatchString(b.MinimumShellVersion) {
		return errors.New("invalid minimum_shell_version")
	}
	for _, d := range b.Dependencies {
		if !idPattern.MatchString(d.ID) || (d.MinimumVersion != "" && !verPattern.MatchString(d.MinimumVersion)) {
			return errors.New("invalid dependency")
		}
	}
	if len(b.Files) == 0 || len(b.Files) > maxFiles {
		return errors.New("a build needs between 1 and 200 files")
	}
	var total int64
	names := map[string]bool{}
	hasDescriptor := false
	for _, f := range b.Files {
		if err := f.validate(); err != nil {
			return fmt.Errorf("file %q: %w", f.Path, err)
		}
		key := strings.ToLower(f.Path)
		if names[key] {
			return fmt.Errorf("file %q is listed twice", f.Path)
		}
		names[key] = true
		hasDescriptor = hasDescriptor || f.Path == "module.json"
		total += f.Size
	}
	if !hasDescriptor {
		return errors.New("module.json must be one of the files")
	}
	if total > maxModuleSum {
		return errors.New("the build is larger than 1 GB")
	}
	return nil
}

func (f *File) validate() error {
	if err := safeRelPath(f.Path); err != nil {
		return err
	}
	return checkDownload(f.URL, f.Size, f.SHA256)
}

// safeRelPath allows "name" and "dir/name": no absolute paths, "..", backslashes, drive letters or control characters.
func safeRelPath(p string) error {
	if p == "" || len(p) > 200 || path.Clean(p) != p || strings.HasPrefix(p, "/") || strings.ContainsAny(p, "\\:\x00") {
		return errors.New("unsafe path")
	}
	parts := strings.Split(p, "/")
	if len(parts) > 3 {
		return errors.New("path is nested too deeply")
	}
	for _, s := range parts {
		if s == "" || s == "." || s == ".." {
			return errors.New("unsafe path")
		}
		for _, c := range s {
			if c < 0x20 || c == 0x7f {
				return errors.New("unsafe path")
			}
		}
	}
	return nil
}

func checkDownload(rawURL string, size int64, sum string) error {
	u, err := url.Parse(rawURL)
	if err != nil || (u.Scheme != "https" && u.Scheme != "http" && u.Scheme != "file") {
		return errors.New("the download URL must be https")
	}
	if size <= 0 || size > maxFileSize {
		return errors.New("invalid size")
	}
	if !hashPattern.MatchString(sum) {
		return errors.New("sha256 must be 64 lowercase hex digits")
	}
	return nil
}

func parseApp(data []byte) (*AppDoc, error) {
	var d AppDoc
	if err := decodeStrict(data, &d); err != nil {
		return nil, err
	}
	if d.SchemaVersion != schema {
		return nil, fmt.Errorf("unsupported metadata schema %d", d.SchemaVersion)
	}
	if !verPattern.MatchString(d.Version) {
		return nil, errors.New("invalid app version")
	}
	seen := map[string]bool{}
	for i := range d.Platforms {
		b := &d.Platforms[i]
		b.OS = normOS(b.OS)
		if !osNames[b.OS] || b.Arch == "" {
			return nil, fmt.Errorf("platform %d: unknown os or missing arch", i)
		}
		if err := checkDownload(b.URL, b.Size, b.SHA256); err != nil {
			return nil, fmt.Errorf("platform %d: %w", i, err)
		}
		if b.Name != "" {
			if err := safeRelPath(b.Name); err != nil || strings.Contains(b.Name, "/") {
				return nil, fmt.Errorf("platform %d: the file name is not safe", i)
			}
		}
		key := b.OS + "/" + b.Arch
		if seen[key] {
			return nil, fmt.Errorf("%s is listed twice", key)
		}
		seen[key] = true
	}
	return &d, nil
}

// compareVersions orders x.y.z[-pre]: a release is newer than its own pre-releases.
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

// coreVersion drops any pre-release part, so "3.0.0-phase6" counts as 3.0.0 for minimum-version checks.
func coreVersion(v string) string {
	if m := verPattern.FindStringSubmatch(v); m != nil {
		return m[1] + "." + m[2] + "." + m[3]
	}
	return v
}

func (b *Build) matches(goos, arch string) bool {
	return b.OS == normOS(goos) && (b.Arch == arch || b.Arch == "any")
}
