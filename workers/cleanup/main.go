// Cleanup: finds and removes old temporary files and other leftovers.
//
// Safety rules (see specifications/CLEANUP_SPECIFICATION.md):
//   - the folders come from this program, never from the request;
//   - only regular files older than the chosen age are removed, links are never followed;
//   - "scan" removes nothing; "clean" needs an explicit confirmation flag;
//   - nothing outside a category's folders is touched, and the folders themselves stay.
//
// Deleted files cannot be restored; there is no undo record.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"time"

	"github.com/abraham-ny/File-Studio/workers/fsops"
	"github.com/abraham-ny/File-Studio/workers/sdk"
)

type request struct {
	fsops.Common
	Options struct {
		Action     string   `json:"action"`
		Categories []string `json:"categories"`
		MinAgeDays int      `json:"min_age_days"`
		Confirm    bool     `json:"confirm"`
		// Unattended is set by the scheduler; only categories marked safe are allowed then.
		Unattended bool `json:"unattended"`
	} `json:"options"`
}

// resolve and now can be replaced by tests.
var (
	resolve = func() []category {
		home, _ := os.UserHomeDir()
		return categoriesFor(environment{GOOS: runtime.GOOS, Env: os.Getenv, Home: home, Temp: os.TempDir()})
	}
	now = time.Now
)

// Every id any system offers; the form lists them all, each system uses the ones it has.
var allIDs = map[string]bool{"temp": true, "crash-dumps": true, "thumbnails": true, "logs": true, "trash": true}

type tally struct {
	files, failed, inUse int
	bytes                int64
}

func run(ctx context.Context, report *sdk.Reporter, raw json.RawMessage) (map[string]any, error) {
	r := &request{}
	if err := json.Unmarshal(raw, r); err != nil {
		return nil, fmt.Errorf("invalid parameters: %w", err)
	}
	o := r.Options
	if o.Action == "" {
		o.Action = "scan"
	}
	if o.Action != "scan" && o.Action != "clean" {
		return nil, errors.New("the action must be scan or clean")
	}
	if o.Action == "clean" && !o.Confirm {
		return nil, errors.New("cleaning deletes files for good: confirm it first")
	}
	if o.MinAgeDays < 0 || o.MinAgeDays > 3650 {
		return nil, errors.New("the age must be between 0 and 3650 days")
	}
	if len(o.Categories) == 0 {
		return nil, errors.New("choose at least one kind of leftover to look for")
	}
	known := map[string]category{}
	for _, c := range resolve() {
		known[c.ID] = c
	}
	var chosen []category
	seen := map[string]bool{}
	for _, id := range o.Categories {
		c, ok := known[id]
		if !ok {
			if allIDs[id] {
				report.Message(id + " does not apply to this system and was skipped")
				continue
			}
			return nil, fmt.Errorf("%q is not a kind of leftover", id)
		}
		if o.Unattended && !c.Unattended {
			report.Message(c.Name + " is only cleaned when you ask for it, so it was skipped")
			continue
		}
		if !seen[id] {
			seen[id] = true
			chosen = append(chosen, c)
		}
	}
	if len(chosen) == 0 {
		return nil, errors.New("none of the chosen kinds of leftover apply to this system")
	}
	ignore, err := fsops.NewMatcher(r.Ignore)
	if err != nil {
		return nil, err
	}
	cutoff := now().Add(-time.Duration(o.MinAgeDays) * 24 * time.Hour)
	clean := o.Action == "clean"
	var total tally
	for i, c := range chosen {
		report.Progress(float64(i)*100/float64(len(chosen)), c.Name)
		t, err := process(ctx, report, c, cutoff, clean, ignore)
		if err != nil {
			return nil, err
		}
		total.files += t.files
		total.bytes += t.bytes
		total.failed += t.failed
		total.inUse += t.inUse
		status := "found"
		if clean {
			status = "removed"
		}
		if t.failed > 0 {
			status += fmt.Sprintf(", %d could not be removed", t.failed)
		}
		report.Item(map[string]any{"category": c.Name, "files": t.files, "size": t.bytes, "status": status, "location": strings.Join(c.Roots, "; ")})
	}
	summary := map[string]any{"categories": len(chosen)}
	if clean {
		summary["files_removed"] = total.files
		summary["bytes_freed"] = total.bytes
		summary["could_not_remove"] = total.failed
		summary["notice"] = fmt.Sprintf("Freed %s by removing %d files.", humanSize(total.bytes), total.files)
		if total.failed > 0 {
			summary["notice"] = fmt.Sprintf("Freed %s by removing %d files; %d were in use or protected and were left alone.", humanSize(total.bytes), total.files, total.failed)
		}
	} else {
		summary["files_found"] = total.files
		summary["bytes_found"] = total.bytes
		summary["notice"] = fmt.Sprintf("%s in %d files can be cleaned up.", humanSize(total.bytes), total.files)
	}
	return summary, nil
}

// process scans one category and, when clean is set, removes what it found.
func process(ctx context.Context, report *sdk.Reporter, c category, cutoff time.Time, clean bool, ignore *fsops.Matcher) (tally, error) {
	var t tally
	for _, root := range c.Roots {
		if err := usable(root); err != nil {
			if !errors.Is(err, fs.ErrNotExist) {
				report.Warning(fmt.Sprintf("%s skipped: %v", root, err))
			}
			continue
		}
		var dirs []string
		touched := map[string]bool{} // folders that held a file removed in this run
		err := fsops.Walk(ctx, root, fsops.WalkOptions{Recursive: true, IncludeHidden: true, Ignore: ignore,
			OnError: func(p string, e error) { report.FileError(p, "unreadable", e.Error()) }},
			func(path string, info fs.FileInfo) error {
				if info.IsDir() {
					dirs = append(dirs, path)
					return nil
				}
				if !info.Mode().IsRegular() || !info.ModTime().Before(cutoff) || (c.OwnOnly && !ownedByMe(info)) {
					return nil
				}
				if !clean {
					t.files++
					t.bytes += info.Size()
					return nil
				}
				if removeFile(path, info, cutoff) {
					t.files++
					t.bytes += info.Size()
					for d := filepath.Dir(path); len(d) > len(root); d = filepath.Dir(d) {
						touched[d] = true
					}
				} else {
					t.failed++
				}
				return nil
			})
		if err != nil {
			return t, err
		}
		if clean {
			// Remove folders this run emptied, deepest first. Folders that were empty before are left
			// alone (programs keep some on purpose). os.Remove never removes a folder that still holds
			// anything, and the category's own folder is kept.
			sort.Slice(dirs, func(i, j int) bool { return len(dirs[i]) > len(dirs[j]) })
			for _, d := range dirs {
				if !touched[d] {
					continue
				}
				if info, err := os.Lstat(d); err == nil && info.Mode().IsDir() && (!c.OwnOnly || ownedByMe(info)) {
					_ = os.Remove(d)
				}
			}
		}
	}
	return t, nil
}

// removeFile deletes one file after checking that it is still the file that was scanned.
func removeFile(path string, scanned fs.FileInfo, cutoff time.Time) bool {
	now, err := os.Lstat(path)
	if err != nil || !now.Mode().IsRegular() || now.Size() != scanned.Size() || !now.ModTime().Before(cutoff) {
		return false
	}
	return os.Remove(path) == nil
}

// usable refuses a root that is missing, is a link, is not a folder or is far too broad.
func usable(root string) error {
	if !filepath.IsAbs(root) {
		return errors.New("not an absolute path")
	}
	if filepath.Dir(root) == root {
		return errors.New("a drive or filesystem root is never cleaned")
	}
	if home, err := os.UserHomeDir(); err == nil && filepath.Clean(home) == root {
		return errors.New("the home folder itself is never cleaned")
	}
	info, err := os.Lstat(root)
	if err != nil {
		return err
	}
	if info.Mode()&fs.ModeSymlink != 0 || !info.IsDir() {
		return errors.New("not a plain folder")
	}
	return nil
}

func humanSize(n int64) string {
	units := []string{"B", "KB", "MB", "GB", "TB"}
	v := float64(n)
	i := 0
	for v >= 1024 && i < len(units)-1 {
		v /= 1024
		i++
	}
	if i == 0 {
		return fmt.Sprintf("%d B", n)
	}
	return fmt.Sprintf("%.1f %s", v, units[i])
}

func main() { sdk.Main("cleanup", "1.0.0", run) }
