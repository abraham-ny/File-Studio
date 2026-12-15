// Finds source-code repositories (Git, Mercurial, Subversion) below a folder
// and reports where they are, which branch they are on, where they came from
// and when they were last touched. Read-only: it reads a few small files in
// each repository and never runs git or any other program.
package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"

	"github.com/abraham-ny/File-Studio/workers/fsops"
	"github.com/abraham-ny/File-Studio/workers/sdk"
)

type request struct {
	fsops.Common
	Root    string `json:"root"`
	Options struct {
		MaxDepth       int  `json:"max_depth"`
		Nested         bool `json:"nested"`
		OnlyLocal      bool `json:"only_local"`
		IncludeHidden  bool `json:"include_hidden"`
		StaleAfterDays int  `json:"stale_days"`
	} `json:"options"`
}

// Folders that hold other people's code and only slow the search down.
var skipNames = map[string]bool{"node_modules": true, ".cache": true, "__pycache__": true, ".gradle": true, ".m2": true}

type repo struct {
	Path     string
	VCS      string
	Branch   string
	Remote   string
	Activity time.Time
	Note     string
}

func run(ctx context.Context, report *sdk.Reporter, raw json.RawMessage) (map[string]any, error) {
	r := &request{}
	if err := json.Unmarshal(raw, r); err != nil {
		return nil, fmt.Errorf("invalid parameters: %w", err)
	}
	if !filepath.IsAbs(r.Root) {
		return nil, errors.New("the folder to search must be an absolute path")
	}
	root := filepath.Clean(r.Root)
	if info, err := os.Stat(root); err != nil || !info.IsDir() {
		return nil, errors.New("the folder to search is not available")
	}
	o := r.Options
	if o.MaxDepth < 1 || o.MaxDepth > 30 {
		return nil, errors.New("depth must be between 1 and 30")
	}
	if o.StaleAfterDays < 0 {
		return nil, errors.New("the days without activity cannot be negative")
	}
	ignore, err := fsops.NewMatcher(r.Ignore)
	if err != nil {
		return nil, err
	}

	var found []repo
	folders := 0
	record := func(dir string) bool {
		rp, ok := inspect(dir)
		if !ok {
			return false
		}
		if o.StaleAfterDays > 0 && !rp.Activity.IsZero() && time.Since(rp.Activity) > time.Duration(o.StaleAfterDays)*24*time.Hour {
			rp.Note = fmt.Sprintf("no activity for %d days", int(time.Since(rp.Activity).Hours()/24))
		}
		if rp.Remote == "" {
			if rp.Note != "" {
				rp.Note += "; "
			}
			rp.Note += "no remote (exists only on this computer)"
		}
		if o.OnlyLocal && rp.Remote != "" {
			return true
		}
		found = append(found, rp)
		return true
	}
	rootIsRepo := record(root)
	if !rootIsRepo || o.Nested {
		err := fsops.Walk(ctx, root, fsops.WalkOptions{Recursive: true, IncludeHidden: o.IncludeHidden, Ignore: ignore,
			OnError: func(p string, e error) { report.FileError(p, "unreadable", e.Error()) },
			SkipDir: func(p string) bool {
				name := filepath.Base(p)
				if skipNames[name] || name == ".git" || name == ".hg" || name == ".svn" {
					return true
				}
				rel, _ := filepath.Rel(root, p)
				if strings.Count(filepath.ToSlash(rel), "/")+1 > o.MaxDepth {
					return true
				}
				folders++
				if folders%500 == 0 {
					report.Progress(-1, fmt.Sprintf("%d folders searched", folders))
				}
				// A repository is reported and, unless nested ones are wanted, not searched further.
				return record(p) && !o.Nested
			}},
			func(string, fs.FileInfo) error { return nil })
		if err != nil {
			return nil, err
		}
	}
	sort.Slice(found, func(i, j int) bool { return found[i].Path < found[j].Path })
	local := 0
	for _, rp := range found {
		if rp.Remote == "" {
			local++
		}
		act := ""
		if !rp.Activity.IsZero() {
			act = rp.Activity.UTC().Format(time.RFC3339)
		}
		report.Item(map[string]any{"path": rp.Path, "name": filepath.Base(rp.Path), "vcs": rp.VCS, "branch": rp.Branch,
			"remote": rp.Remote, "last_activity": act, "note": rp.Note})
	}
	return map[string]any{"repositories": len(found), "local_only": local, "folders_searched": folders}, nil
}

// inspect recognises a repository root by its marker folder or file.
func inspect(dir string) (repo, bool) {
	if g := filepath.Join(dir, ".git"); exists(g) {
		return inspectGit(dir, g), true
	}
	if exists(filepath.Join(dir, ".hg")) {
		return repo{Path: dir, VCS: "mercurial", Activity: mtime(filepath.Join(dir, ".hg", "store"))}, true
	}
	if exists(filepath.Join(dir, ".svn")) {
		return repo{Path: dir, VCS: "subversion", Activity: mtime(filepath.Join(dir, ".svn", "wc.db"))}, true
	}
	return repo{}, false
}

func exists(p string) bool {
	_, err := os.Lstat(p)
	return err == nil
}

func mtime(p string) time.Time {
	if info, err := os.Stat(p); err == nil {
		return info.ModTime()
	}
	return time.Time{}
}

func inspectGit(dir, marker string) repo {
	rp := repo{Path: dir, VCS: "git"}
	gitDir := marker
	if info, err := os.Lstat(marker); err == nil && !info.IsDir() {
		// A worktree or submodule: ".git" is a small file pointing at the real folder.
		rp.VCS = "git (linked)"
		if b, err := os.ReadFile(marker); err == nil && len(b) < 4096 {
			if p, ok := strings.CutPrefix(strings.TrimSpace(string(b)), "gitdir:"); ok {
				gitDir = strings.TrimSpace(p)
				if !filepath.IsAbs(gitDir) {
					gitDir = filepath.Join(dir, gitDir)
				}
			}
		}
	}
	rp.Branch = branchOf(filepath.Join(gitDir, "HEAD"))
	rp.Remote = remoteOf(configFile(gitDir))
	rp.Activity = lastReflog(filepath.Join(gitDir, "logs", "HEAD"))
	if rp.Activity.IsZero() {
		rp.Activity = mtime(filepath.Join(gitDir, "HEAD"))
	}
	return rp
}

// configFile finds the shared config; linked worktrees keep it in the main repository.
func configFile(gitDir string) string {
	if b, err := os.ReadFile(filepath.Join(gitDir, "commondir")); err == nil && len(b) < 4096 {
		common := strings.TrimSpace(string(b))
		if !filepath.IsAbs(common) {
			common = filepath.Join(gitDir, common)
		}
		return filepath.Join(common, "config")
	}
	return filepath.Join(gitDir, "config")
}

func readSmall(p string) string {
	f, err := os.Open(p)
	if err != nil {
		return ""
	}
	defer f.Close()
	buf := make([]byte, 4096)
	n, _ := f.Read(buf)
	return string(buf[:n])
}

func branchOf(head string) string {
	text := strings.TrimSpace(readSmall(head))
	if ref, ok := strings.CutPrefix(text, "ref:"); ok {
		return strings.TrimPrefix(strings.TrimSpace(ref), "refs/heads/")
	}
	if len(text) >= 7 {
		return "(detached at " + text[:7] + ")"
	}
	return ""
}

// remoteOf returns the address of "origin" (or the first remote), without any
// user name or password that may be embedded in it.
func remoteOf(config string) string {
	f, err := os.Open(config)
	if err != nil {
		return ""
	}
	defer f.Close()
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 64*1024), 1<<20)
	section, first, origin := "", "", ""
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if strings.HasPrefix(line, "[") {
			section = line
			continue
		}
		if !strings.HasPrefix(section, "[remote ") {
			continue
		}
		if key, val, ok := strings.Cut(line, "="); ok && strings.TrimSpace(key) == "url" {
			val = strings.Trim(strings.TrimSpace(val), `"`)
			if first == "" {
				first = val
			}
			if section == `[remote "origin"]` && origin == "" {
				origin = val
			}
		}
	}
	if origin == "" {
		origin = first
	}
	return stripSecrets(origin)
}

func stripSecrets(addr string) string {
	if strings.Contains(addr, "://") {
		if u, err := url.Parse(addr); err == nil {
			u.User = nil
			return u.String()
		}
		return "(address hidden)"
	}
	return addr // scp-style git@host:path carries no secret
}

// lastReflog reads the time of the newest entry in the HEAD log.
func lastReflog(path string) time.Time {
	f, err := os.Open(path)
	if err != nil {
		return time.Time{}
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || info.Size() == 0 {
		return time.Time{}
	}
	size := int64(8192)
	if info.Size() < size {
		size = info.Size()
	}
	buf := make([]byte, size)
	if _, err := f.ReadAt(buf, info.Size()-size); err != nil {
		return time.Time{}
	}
	lines := strings.Split(strings.TrimRight(string(buf), "\n"), "\n")
	line := lines[len(lines)-1]
	head, _, _ := strings.Cut(line, "\t")
	fields := strings.Fields(head)
	// ... <email> <unix time> <zone>
	if len(fields) < 2 {
		return time.Time{}
	}
	secs, err := strconv.ParseInt(fields[len(fields)-2], 10, 64)
	if err != nil || secs <= 0 {
		return time.Time{}
	}
	return time.Unix(secs, 0)
}

func main() { sdk.Main("repo-finder", "1.0.0", run) }
