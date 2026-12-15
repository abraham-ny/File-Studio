package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// Layout. The files a module shipped with sit directly in <modules>/<id>/. An update goes to
// <modules>/<id>/versions/<version>/ and current.json points at it, so the version that is running is never
// touched. Only the current version is kept: there is no way back to an older one.

type pointer struct {
	Version string `json:"version"`
	Updated string `json:"updated"`
}

type layout struct {
	Root       string // updater data: staging, staged app downloads, history, lock
	ModulesDir string
}

func (l layout) moduleDir(id string) string { return filepath.Join(l.ModulesDir, id) }

func readPointer(dir string) (pointer, bool) {
	var p pointer
	data, err := os.ReadFile(filepath.Join(dir, "current.json"))
	if err != nil || json.Unmarshal(data, &p) != nil {
		return pointer{}, false
	}
	return p, true
}

// writePointer replaces current.json atomically (write beside it, then rename over it).
func writePointer(dir string, p pointer) error {
	p.Updated = time.Now().UTC().Format(time.RFC3339)
	data, _ := json.MarshalIndent(p, "", "  ")
	tmp := filepath.Join(dir, "current.json.tmp")
	if err := os.WriteFile(tmp, data, 0o644); err != nil {
		return err
	}
	return os.Rename(tmp, filepath.Join(dir, "current.json"))
}

func shippedVersion(dir string) string {
	data, err := os.ReadFile(filepath.Join(dir, "module.json"))
	if err != nil {
		return ""
	}
	var m struct {
		Version string `json:"version"`
	}
	if json.Unmarshal(data, &m) != nil {
		return ""
	}
	return m.Version
}

// installedVersion is the version in use: the pointer's if that folder exists and is newer than the files the
// application shipped with, else the shipped files' version.
func installedVersion(dir string) string {
	shipped := shippedVersion(dir)
	if p, ok := readPointer(dir); ok && verPattern.MatchString(p.Version) {
		if _, err := os.Stat(filepath.Join(dir, "versions", p.Version, "module.json")); err == nil &&
			(shipped == "" || compareVersions(p.Version, shipped) > 0) {
			return p.Version
		}
	}
	return shipped
}

// tidy removes update leftovers: when a full application update shipped newer (or equal) module files, the
// pointer and the versions folder are obsolete. Only the current version is kept.
func tidy(dir string) {
	p, ok := readPointer(dir)
	if !ok {
		return
	}
	shipped := shippedVersion(dir)
	if shipped != "" && !(verPattern.MatchString(p.Version) && compareVersions(p.Version, shipped) > 0) {
		_ = os.Remove(filepath.Join(dir, "current.json"))
		_ = os.RemoveAll(filepath.Join(dir, "versions"))
		return
	}
	pruneExcept(dir, p.Version)
}

func pruneExcept(dir, keep string) {
	entries, err := os.ReadDir(filepath.Join(dir, "versions"))
	if err != nil {
		return
	}
	for _, e := range entries {
		if e.Name() != keep {
			_ = os.RemoveAll(filepath.Join(dir, "versions", e.Name())) // a folder still in use (Windows) is removed on a later run
		}
	}
}

// checkModuleFiles makes sure the downloaded module is the one that was promised.
func checkModuleFiles(dir, id, version string) (executable string, err error) {
	data, err := os.ReadFile(filepath.Join(dir, "module.json"))
	if err != nil {
		return "", errors.New("the build has no module.json")
	}
	var m struct {
		ID         string `json:"id"`
		Version    string `json:"version"`
		Executable string `json:"executable"`
	}
	if err := json.Unmarshal(data, &m); err != nil {
		return "", errors.New("module.json is not valid")
	}
	if m.ID != id || m.Version != version {
		return "", fmt.Errorf("the files are %s %s, not %s %s", m.ID, m.Version, id, version)
	}
	if m.Executable == "" || strings.ContainsAny(m.Executable, "/\\") {
		return "", errors.New("module.json names no usable executable")
	}
	for _, name := range []string{m.Executable, m.Executable + ".exe"} {
		if info, err := os.Stat(filepath.Join(dir, name)); err == nil && info.Mode().IsRegular() {
			return name, nil
		}
	}
	return "", errors.New("the build does not contain its executable")
}

// installVersion puts the files into versions/<version> and switches the pointer.
func installVersion(moduleDir, version, unpacked string) error {
	versions := filepath.Join(moduleDir, "versions")
	if err := os.MkdirAll(versions, 0o755); err != nil {
		return err
	}
	target := filepath.Join(versions, version)
	_ = os.RemoveAll(target) // a half-finished earlier attempt
	if err := os.Rename(unpacked, target); err != nil {
		return err
	}
	if err := writePointer(moduleDir, pointer{Version: version}); err != nil {
		_ = os.RemoveAll(target)
		return err
	}
	pruneExcept(moduleDir, version)
	return nil
}

type historyEntry struct {
	Time   string `json:"time"`
	Action string `json:"action"` // install, update, app-download, failed
	ID     string `json:"id"`
	From   string `json:"from,omitempty"`
	To     string `json:"to,omitempty"`
	Detail string `json:"detail,omitempty"`
}

func appendHistory(root string, e historyEntry) {
	e.Time = time.Now().UTC().Format(time.RFC3339)
	data, _ := json.Marshal(e)
	_ = os.MkdirAll(root, 0o755)
	f, err := os.OpenFile(filepath.Join(root, "update-history.jsonl"), os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o644)
	if err != nil {
		return
	}
	defer f.Close()
	_, _ = f.Write(append(data, '\n'))
}

func readHistory(root string, limit int) []historyEntry {
	data, err := os.ReadFile(filepath.Join(root, "update-history.jsonl"))
	if err != nil {
		return nil
	}
	var all []historyEntry
	for _, line := range strings.Split(strings.TrimSpace(string(data)), "\n") {
		var e historyEntry
		if json.Unmarshal([]byte(line), &e) == nil {
			all = append(all, e)
		}
	}
	if limit > 0 && len(all) > limit {
		all = all[len(all)-limit:]
	}
	return all
}

// lock keeps two updaters from working on the same folders. A lock older than two hours counts as left over.
func lock(root string) (func(), error) {
	if err := os.MkdirAll(root, 0o755); err != nil {
		return nil, err
	}
	p := filepath.Join(root, "updater.lock")
	if info, err := os.Stat(p); err == nil && time.Since(info.ModTime()) > 2*time.Hour {
		_ = os.Remove(p)
	}
	f, err := os.OpenFile(p, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o600)
	if err != nil {
		return nil, errors.New("another update is already running")
	}
	fmt.Fprintf(f, "%d", os.Getpid())
	f.Close()
	return func() { _ = os.Remove(p) }, nil
}
