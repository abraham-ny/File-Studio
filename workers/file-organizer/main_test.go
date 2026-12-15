package main

import (
	"context"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"testing"

	"github.com/abraham-ny/File-Studio/workers/testutil"
)

var cats = []map[string]any{
	{"name": "Images", "folder": "Images", "extensions": []string{"jpg", "png"}},
	{"name": "Docs", "folder": "Docs", "extensions": []string{"pdf", "txt"}},
	{"name": "Other", "folder": "Other", "extensions": []string{}},
}

func tree(t *testing.T, root string) string {
	var all []string
	_ = filepath.WalkDir(root, func(p string, d os.DirEntry, err error) error {
		if err == nil && !d.IsDir() {
			rel, _ := filepath.Rel(root, p)
			all = append(all, filepath.ToSlash(rel))
		}
		return nil
	})
	sort.Strings(all)
	return strings.Join(all, " ")
}

func put(t *testing.T, root string, files ...string) {
	for _, f := range files {
		p := filepath.Join(root, f)
		_ = os.MkdirAll(filepath.Dir(p), 0o755)
		if err := os.WriteFile(p, []byte(f), 0o644); err != nil {
			t.Fatal(err)
		}
	}
}

func params(src, dst, journal string, o map[string]any) map[string]any {
	opts := map[string]any{"action": "apply", "mode": "move", "conflict": "rename"}
	for k, v := range o {
		opts[k] = v
	}
	return map[string]any{"source": src, "destination": dst, "categories": cats, "journal_dir": journal, "options": opts}
}

func TestOrganizeConflictsUndoAndPreview(t *testing.T) {
	src, dst, j := t.TempDir(), t.TempDir(), t.TempDir()
	put(t, src, "a.JPG", "b.pdf", "c.xyz", "d.part", "noext")
	put(t, dst, "Images/a.JPG")
	pre := testutil.Run(t, context.Background(), run, params(src, dst, j, map[string]any{"action": "preview"}))
	if pre.Err != nil || len(pre.Items) != 4 || tree(t, src) != "a.JPG b.pdf c.xyz d.part noext" {
		t.Fatal(pre.Err, pre.Items, tree(t, src))
	}
	res := testutil.Run(t, context.Background(), run, params(src, dst, j, nil))
	if res.Err != nil || res.Summary["done"] != 4 {
		t.Fatal(res.Err, res.Summary)
	}
	if got := tree(t, dst); got != "Docs/b.pdf Images/a (2).JPG Images/a.JPG Other/c.xyz Other/noext" {
		t.Fatal(got)
	}
	if tree(t, src) != "d.part" {
		t.Fatal("unexpected leftovers:", tree(t, src))
	}
	undo := testutil.Run(t, context.Background(), run, map[string]any{"journal": res.Summary["undo_journal"], "options": map[string]any{"action": "undo"}})
	if undo.Err != nil || undo.Summary["restored"] != 4 || tree(t, src) != "a.JPG b.pdf c.xyz d.part noext" || tree(t, dst) != "Images/a.JPG" {
		t.Fatal(undo.Err, undo.Summary, tree(t, src), tree(t, dst))
	}
}

func TestSkipPolicyCopyAndNestedDestination(t *testing.T) {
	src := t.TempDir()
	dst := filepath.Join(src, "Sorted")
	put(t, src, "a.png", "sub/b.png", "Sorted/Images/old.png")
	if err := os.MkdirAll(dst, 0o755); err != nil {
		t.Fatal(err)
	}
	res := testutil.Run(t, context.Background(), run, params(src, dst, "", map[string]any{"recursive": true, "mode": "copy"}))
	if res.Err != nil || res.Summary["done"] != 2 || tree(t, src) != "Sorted/Images/a.png Sorted/Images/b.png Sorted/Images/old.png a.png sub/b.png" {
		t.Fatal(res.Err, res.Summary, tree(t, src))
	}
	again := testutil.Run(t, context.Background(), run, params(src, dst, "", map[string]any{"recursive": true, "conflict": "skip"}))
	if again.Summary["matched"] != 0 || again.Summary["left_alone"] != 2 {
		t.Fatal("skip policy:", again.Summary)
	}
}

func TestBadRequests(t *testing.T) {
	d := t.TempDir()
	bad := cats[:0:0]
	bad = append(bad, map[string]any{"name": "x", "folder": "../up", "extensions": []string{"a"}})
	p := params(d, d, "", nil)
	p["categories"] = bad
	if testutil.Run(t, context.Background(), run, p).Err == nil {
		t.Error("accepted a category folder that escapes")
	}
	p = params(d, filepath.Join(d, "missing"), "", nil)
	if testutil.Run(t, context.Background(), run, p).Err == nil {
		t.Error("accepted a missing destination")
	}
	p = params(d, d, "", map[string]any{"conflict": "overwrite"})
	if testutil.Run(t, context.Background(), run, p).Err == nil {
		t.Error("accepted overwrite")
	}
}
