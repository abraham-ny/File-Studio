// Sorts files into category folders. Plans first, then moves without replacing.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"strings"

	"github.com/abraham-ny/File-Studio/workers/fsops"
	"github.com/abraham-ny/File-Studio/workers/sdk"
)

type category struct {
	Name       string   `json:"name"`
	Folder     string   `json:"folder"`
	Extensions []string `json:"extensions"`
}

type request struct {
	fsops.Common
	Source      string     `json:"source"`
	Destination string     `json:"destination"`
	Categories  []category `json:"categories"`
	Options     struct {
		Action        string `json:"action"`
		Mode          string `json:"mode"`
		Conflict      string `json:"conflict"`
		Recursive     bool   `json:"recursive"`
		IncludeHidden bool   `json:"include_hidden"`
	} `json:"options"`
	ignore *fsops.Matcher
	byExt  map[string]string
	other  string
}

func parse(raw json.RawMessage) (*request, error) {
	r := &request{}
	if err := json.Unmarshal(raw, r); err != nil {
		return nil, fmt.Errorf("invalid parameters: %w", err)
	}
	if !filepath.IsAbs(r.Source) || !filepath.IsAbs(r.Destination) {
		return nil, errors.New("the source and destination must be absolute paths")
	}
	r.Source, r.Destination = filepath.Clean(r.Source), filepath.Clean(r.Destination)
	for _, p := range []string{r.Source, r.Destination} {
		if info, err := os.Stat(p); err != nil || !info.IsDir() {
			return nil, fmt.Errorf("%s is not an available folder", p)
		}
	}
	o := &r.Options
	if o.Action != "preview" && o.Action != "apply" || o.Mode != "move" && o.Mode != "copy" || o.Conflict != "rename" && o.Conflict != "skip" {
		return nil, errors.New("unknown option value")
	}
	r.byExt = map[string]string{}
	for _, c := range r.Categories {
		if c.Folder == "" || c.Folder == "." || c.Folder == ".." || strings.ContainsAny(c.Folder, `/\`+"\x00:*?\"<>|") {
			return nil, fmt.Errorf("category %q needs a plain folder name", c.Name)
		}
		if len(c.Extensions) == 0 {
			r.other = c.Folder
		}
		for _, e := range c.Extensions {
			e = strings.ToLower(strings.TrimLeft(e, "*."))
			if prior, ok := r.byExt[e]; ok && prior != c.Folder {
				return nil, fmt.Errorf("extension .%s is in two categories", e)
			}
			r.byExt[e] = c.Folder
		}
	}
	if len(r.Categories) == 0 {
		return nil, errors.New("there are no categories")
	}
	var err error
	r.ignore, err = fsops.NewMatcher(r.Ignore)
	return r, err
}

type move struct{ from, to, folder string }

func (r *request) folderFor(name string) string {
	ext := strings.ToLower(strings.TrimPrefix(filepath.Ext(name), "."))
	if f, ok := r.byExt[ext]; ok && ext != "" {
		return f
	}
	return r.other
}

func run(ctx context.Context, report *sdk.Reporter, raw json.RawMessage) (map[string]any, error) {
	if summary, handled, err := fsops.TryUndo(ctx, report, raw); handled {
		return summary, err
	}
	r, err := parse(raw)
	if err != nil {
		return nil, err
	}
	categoryDirs := map[string]bool{}
	for _, c := range r.Categories {
		categoryDirs[strings.ToLower(filepath.Join(r.Destination, c.Folder))] = true
	}
	var plan []move
	taken := map[string]bool{}
	skipped := 0
	err = fsops.Walk(ctx, r.Source, fsops.WalkOptions{Recursive: r.Options.Recursive, IncludeHidden: r.Options.IncludeHidden, Ignore: r.ignore,
		// Files that are already sorted are not looked at again.
		SkipDir: func(p string) bool { return categoryDirs[strings.ToLower(p)] },
		OnError: func(p string, e error) { report.FileError(p, "unreadable", e.Error()) }},
		func(path string, info fs.FileInfo) error {
			if info.IsDir() || fsops.IsTemporary(info.Name()) {
				return nil
			}
			folder := r.folderFor(info.Name())
			if folder == "" {
				skipped++
				return nil
			}
			dir := filepath.Join(r.Destination, folder)
			name := info.Name()
			if filepath.Dir(path) == dir {
				return nil
			}
			if _, err := os.Lstat(filepath.Join(dir, name)); err == nil || taken[strings.ToLower(filepath.Join(dir, name))] {
				if r.Options.Conflict == "skip" {
					skipped++
					report.Item(map[string]any{"file": path, "category": folder, "status": "skipped: a file with that name exists"})
					return nil
				}
				name = fsops.UniqueName(dir, name, taken)
			}
			taken[strings.ToLower(filepath.Join(dir, name))] = true
			plan = append(plan, move{path, filepath.Join(dir, name), folder})
			return nil
		})
	if err != nil {
		return nil, err
	}
	summary := map[string]any{"matched": len(plan), "left_alone": skipped}
	if r.Options.Action == "preview" {
		for _, m := range plan {
			report.Item(map[string]any{"file": m.from, "category": m.folder, "status": "will " + r.Options.Mode + " to " + m.to})
		}
		return summary, nil
	}
	var ops []fsops.Op
	failed := 0
	for i, m := range plan {
		if err := ctx.Err(); err != nil {
			if _, jerr := fsops.WriteJournal(r.JournalDir, "file-organizer", ops); jerr != nil {
				report.Warning("the undo record could not be saved: " + jerr.Error())
			}
			return nil, err
		}
		status := "done"
		var err error
		if err = os.MkdirAll(filepath.Dir(m.to), 0o755); err == nil {
			info, _ := os.Lstat(m.from)
			if r.Options.Mode == "copy" {
				err = fsops.Copy(m.from, m.to)
				if err == nil {
					ops = append(ops, fsops.Op{Kind: "copy", From: m.from, To: m.to, Size: info.Size()})
				}
			} else {
				err = fsops.Move(m.from, m.to)
				if err == nil {
					ops = append(ops, fsops.Op{Kind: "move", From: m.from, To: m.to})
				}
			}
		}
		if err != nil {
			failed++
			status = "failed: " + err.Error()
		}
		report.Item(map[string]any{"file": m.from, "category": m.folder, "status": status})
		if i%25 == 0 {
			report.Progress(float64(i)*100/float64(len(plan)), fmt.Sprintf("%d of %d", i, len(plan)))
		}
	}
	journal, jerr := fsops.WriteJournal(r.JournalDir, "file-organizer", ops)
	if jerr != nil {
		report.Warning("the files were organized but the undo record could not be saved: " + jerr.Error())
	}
	summary["done"] = len(ops)
	summary["failed"] = failed
	if journal != "" {
		summary["undo_journal"] = journal
	}
	return summary, nil
}

func main() { sdk.Main("file-organizer", "1.0.0", run) }
