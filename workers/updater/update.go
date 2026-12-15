package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"
)

type options struct {
	layout
	ModulesSource string // "owner/repo" (its latest release's modules.json), a URL, or a file
	AppSource     string // "owner/repo" (its latest release's app.json), a URL, or a file
	ShellVersion  string
	OS, Arch      string
	Only          []string
}

var repoPattern = regexp.MustCompile(`^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$`)

// resolveSource turns "owner/repo" into the address GitHub serves for the latest release's asset.
func resolveSource(src, asset string) (string, error) {
	src = strings.TrimSpace(src)
	if src == "" {
		return "", errors.New("no update source is configured")
	}
	if repoPattern.MatchString(src) && !strings.HasPrefix(src, "./") {
		if _, err := os.Stat(src); err != nil {
			return "https://github.com/" + src + "/releases/latest/download/" + asset, nil
		}
	}
	return src, nil
}

// Item is one line of a module check.
type Item struct {
	ID        string `json:"id"`
	Installed string `json:"installed"`
	Available string `json:"available"`
	Action    string `json:"action"` // update, install
	Size      int64  `json:"size"`
	Changelog string `json:"changelog,omitempty"`
	build     *Build
}

type Check struct {
	Items   []Item `json:"items"`
	Current int    `json:"up_to_date"`
}

type session struct {
	opt  options
	mods *ModulesDoc
}

func openModules(ctx context.Context, opt options) (*session, error) {
	u, err := resolveSource(opt.ModulesSource, "modules.json")
	if err != nil {
		return nil, err
	}
	raw, err := fetchSmall(ctx, u, 4<<20)
	if err != nil {
		return nil, fmt.Errorf("could not get the module list: %w", err)
	}
	d, err := parseModules(raw)
	if err != nil {
		return nil, err
	}
	return &session{opt: opt, mods: d}, nil
}

// build is this module's entry for this system, if it has one that this shell can run.
func (s *session) build(id string) *Build {
	for i := range s.mods.Modules {
		if s.mods.Modules[i].ID != id {
			continue
		}
		for j := range s.mods.Modules[i].Platforms {
			b := &s.mods.Modules[i].Platforms[j]
			if !b.matches(s.opt.OS, s.opt.Arch) {
				continue
			}
			if b.MinimumShellVersion != "" && compareVersions(coreVersion(b.MinimumShellVersion), coreVersion(s.opt.ShellVersion)) > 0 {
				continue
			}
			return b
		}
	}
	return nil
}

func (s *session) check() Check {
	out := Check{}
	for _, m := range s.mods.Modules {
		dir := s.opt.moduleDir(m.ID)
		tidy(dir)
		b := s.build(m.ID)
		if b == nil {
			continue
		}
		have := installedVersion(dir)
		item := Item{ID: m.ID, Installed: have, Available: b.Version, Changelog: b.Changelog, build: b}
		for _, f := range b.Files {
			item.Size += f.Size
		}
		switch {
		case have == "":
			item.Action = "install"
		case compareVersions(b.Version, have) > 0:
			item.Action = "update"
		default:
			out.Current++ // the same or older: never a downgrade
			continue
		}
		out.Items = append(out.Items, item)
	}
	return out
}

type Result struct {
	ID     string `json:"id"`
	From   string `json:"from"`
	To     string `json:"to"`
	Status string `json:"status"` // installed, staged, failed, skipped
	Detail string `json:"detail,omitempty"`
	Path   string `json:"path,omitempty"`
}

// apply installs updates of installed modules, plus any module named in Only (new installs).
func (s *session) apply(ctx context.Context) ([]Result, error) {
	unlock, err := lock(s.opt.Root)
	if err != nil {
		return nil, err
	}
	defer unlock()
	only := map[string]bool{}
	for _, id := range s.opt.Only {
		only[id] = true
	}
	var results []Result
	done := map[string]bool{}
	for _, it := range s.check().Items {
		if len(only) > 0 && !only[it.ID] || len(only) == 0 && it.Action != "update" {
			continue
		}
		results = append(results, s.ensure(ctx, it.ID, it.build, map[string]bool{}, done)...)
	}
	return results, nil
}

// ensure installs a module after the modules it depends on. stack guards against loops.
func (s *session) ensure(ctx context.Context, id string, b *Build, stack, done map[string]bool) []Result {
	var results []Result
	if done[id] {
		return nil
	}
	if stack[id] || len(stack) > 8 {
		return []Result{{ID: id, To: b.Version, Status: "failed", Detail: "the dependencies form a loop"}}
	}
	stack[id] = true
	defer delete(stack, id)
	for _, d := range b.Dependencies {
		have := installedVersion(s.opt.moduleDir(d.ID))
		if have != "" && (d.MinimumVersion == "" || compareVersions(have, d.MinimumVersion) >= 0) {
			continue
		}
		dep := s.build(d.ID)
		if dep == nil || (d.MinimumVersion != "" && compareVersions(dep.Version, d.MinimumVersion) < 0) {
			r := Result{ID: id, To: b.Version, Status: "skipped", Detail: "needs " + d.ID + " " + d.MinimumVersion + ", which is not available for this system"}
			appendHistory(s.opt.Root, historyEntry{Action: "failed", ID: id, To: b.Version, Detail: r.Detail})
			return append(results, r)
		}
		sub := s.ensure(ctx, d.ID, dep, stack, done)
		results = append(results, sub...)
		for _, r := range sub {
			if r.Status == "failed" || r.Status == "skipped" {
				return append(results, Result{ID: id, To: b.Version, Status: "skipped", Detail: "its dependency " + d.ID + " could not be installed"})
			}
		}
	}
	r := s.installOne(ctx, id, b)
	done[id] = true
	return append(results, r)
}

func (s *session) installOne(ctx context.Context, id string, b *Build) Result {
	dir := s.opt.moduleDir(id)
	from := installedVersion(dir)
	res := Result{ID: id, From: from, To: b.Version}
	fail := func(err error) Result {
		res.Status, res.Detail = "failed", err.Error()
		appendHistory(s.opt.Root, historyEntry{Action: "failed", ID: id, From: from, To: b.Version, Detail: res.Detail})
		return res
	}
	if from != "" && compareVersions(b.Version, from) <= 0 {
		res.Status, res.Detail = "skipped", "not newer than what is installed"
		return res
	}
	staging := filepath.Join(s.opt.Root, "staging", fmt.Sprintf("%s-%s-%d", id, b.Version, time.Now().UnixNano()))
	files := filepath.Join(staging, "files")
	if err := os.MkdirAll(files, 0o755); err != nil {
		return fail(err)
	}
	defer os.RemoveAll(staging)
	for _, f := range b.Files {
		if err := download(ctx, f.URL, f.Size, f.SHA256, filepath.Join(files, filepath.FromSlash(f.Path))); err != nil {
			return fail(fmt.Errorf("%s: %w", f.Path, err))
		}
	}
	exe, err := checkModuleFiles(files, id, b.Version)
	if err != nil {
		return fail(err)
	}
	if err := os.Chmod(filepath.Join(files, exe), 0o755); err != nil {
		return fail(err)
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return fail(err)
	}
	if err := installVersion(dir, b.Version, files); err != nil {
		return fail(err)
	}
	res.Status = "installed"
	action := "update"
	if from == "" {
		action = "install"
	}
	appendHistory(s.opt.Root, historyEntry{Action: action, ID: id, From: from, To: b.Version})
	return res
}

// ---- the application itself ----

type AppCheck struct {
	Installed string `json:"installed"`
	Available string `json:"available"`
	Update    bool   `json:"update"`
	Changelog string `json:"changelog,omitempty"`
	Size      int64  `json:"size"`
	Name      string `json:"name,omitempty"`
}

type appSession struct {
	opt   options
	doc   *AppDoc
	build *AppBuild
}

func openApp(ctx context.Context, opt options) (*appSession, error) {
	u, err := resolveSource(opt.AppSource, "app.json")
	if err != nil {
		return nil, err
	}
	raw, err := fetchSmall(ctx, u, 1<<20)
	if err != nil {
		return nil, fmt.Errorf("could not get the application release information: %w", err)
	}
	d, err := parseApp(raw)
	if err != nil {
		return nil, err
	}
	a := &appSession{opt: opt, doc: d}
	for i := range d.Platforms {
		if p := &d.Platforms[i]; p.OS == normOS(opt.OS) && (p.Arch == opt.Arch || p.Arch == "any") {
			a.build = p
		}
	}
	return a, nil
}

func (a *appSession) check() (AppCheck, error) {
	c := AppCheck{Installed: a.opt.ShellVersion, Available: a.doc.Version}
	c.Changelog = a.doc.Changelog
	if a.build == nil {
		return c, errors.New("this release has no download for this system")
	}
	if a.build.Changelog != "" {
		c.Changelog = a.build.Changelog
	}
	c.Size, c.Name = a.build.Size, a.build.Name
	c.Update = compareVersions(a.doc.Version, a.opt.ShellVersion) > 0
	return c, nil
}

// download fetches the full application package for this system into <root>/staged/app/<version>/ and records
// it in pending.json. Running it replaces the installed application (the launcher or installer does that).
func (a *appSession) download(ctx context.Context) Result {
	res := Result{ID: "app", From: a.opt.ShellVersion, To: a.doc.Version}
	fail := func(err error) Result {
		res.Status, res.Detail = "failed", err.Error()
		appendHistory(a.opt.Root, historyEntry{Action: "failed", ID: "app", From: res.From, To: res.To, Detail: res.Detail})
		return res
	}
	c, err := a.check()
	if err != nil {
		return fail(err)
	}
	if !c.Update {
		res.Status, res.Detail = "skipped", "already up to date"
		return res
	}
	unlock, err := lock(a.opt.Root)
	if err != nil {
		return fail(err)
	}
	defer unlock()
	name := a.build.Name
	if name == "" {
		name = filepath.Base(strings.TrimRight(strings.SplitN(a.build.URL, "?", 2)[0], "/"))
	}
	if err := safeRelPath(name); err != nil || strings.Contains(name, "/") {
		return fail(errors.New("the package file name is not safe"))
	}
	dest := filepath.Join(a.opt.Root, "staged", "app", a.doc.Version)
	_ = os.RemoveAll(dest)
	target := filepath.Join(dest, name)
	if err := download(ctx, a.build.URL, a.build.Size, a.build.SHA256, target); err != nil {
		_ = os.RemoveAll(dest)
		return fail(err)
	}
	if err := writePending(a.opt.Root, pending{Type: "app", Version: a.doc.Version, Path: target}); err != nil {
		return fail(err)
	}
	appendHistory(a.opt.Root, historyEntry{Action: "app-download", ID: "app", From: res.From, To: res.To})
	res.Status, res.Path = "staged", target
	res.Detail = "downloaded; close FileStudio and run it to install"
	return res
}

type pending struct {
	Type    string `json:"type"`
	Version string `json:"version"`
	Path    string `json:"path"`
}

func writePending(root string, p pending) error {
	data, _ := json.MarshalIndent([]pending{p}, "", "  ") // only the newest downloaded package matters
	file := filepath.Join(root, "pending.json")
	tmp := file + ".tmp"
	if err := os.WriteFile(tmp, data, 0o644); err != nil {
		return err
	}
	return os.Rename(tmp, file)
}
