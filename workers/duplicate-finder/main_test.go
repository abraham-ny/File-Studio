package main

import (
	"context"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"testing"
	"time"

	"github.com/abraham-ny/File-Studio/workers/testutil"
)

func write(t *testing.T, path, text string, age time.Duration) {
	_ = os.MkdirAll(filepath.Dir(path), 0o755)
	if err := os.WriteFile(path, []byte(text), 0o644); err != nil {
		t.Fatal(err)
	}
	when := time.Now().Add(-age)
	_ = os.Chtimes(path, when, when)
}

func list(t *testing.T, root string) string {
	var all []string
	_ = filepath.WalkDir(root, func(p string, d os.DirEntry, _ error) error {
		if d != nil && !d.IsDir() {
			rel, _ := filepath.Rel(root, p)
			all = append(all, filepath.ToSlash(rel))
		}
		return nil
	})
	sort.Strings(all)
	return strings.Join(all, " ")
}

func fixture(t *testing.T) string {
	root := t.TempDir()
	big := strings.Repeat("0123456789", 20000) // larger than the head hash
	almost := big[:len(big)-1] + "X"           // same size, same head, different tail
	write(t, filepath.Join(root, "old/a.bin"), big, 48*time.Hour)
	write(t, filepath.Join(root, "new/a copy.bin"), big, time.Hour)
	write(t, filepath.Join(root, "other.bin"), almost, time.Hour)
	write(t, filepath.Join(root, "x/same size.txt"), "tiny", time.Hour)
	write(t, filepath.Join(root, "y/same size 2.txt"), "tiny", 2*time.Hour)
	write(t, filepath.Join(root, "z/unique.txt"), "unique!", time.Hour)
	write(t, filepath.Join(root, "empty1"), "", time.Hour)
	write(t, filepath.Join(root, "empty2"), "", time.Hour)
	return root
}

func TestReportFindsExactlyTheTrueDuplicates(t *testing.T) {
	root := fixture(t)
	before := list(t, root)
	res := testutil.Run(t, context.Background(), run, map[string]any{"root": root,
		"options": map[string]any{"action": "report", "keep": "oldest", "min_kb": 0, "recursive": true}})
	if res.Err != nil || res.Summary["groups"] != 2 || res.Summary["extra_copies"] != 2 {
		t.Fatal(res.Err, res.Summary)
	}
	keeps := map[string]string{}
	for _, it := range res.Items {
		if it["status"] == "keep" {
			keeps[filepath.Base(it["path"].(string))] = "keep"
		}
	}
	if keeps["a.bin"] != "keep" || keeps["same size 2.txt"] != "keep" || len(keeps) != 2 {
		t.Fatal("oldest copies should be kept:", keeps)
	}
	if list(t, root) != before {
		t.Fatal("report must not change files")
	}
}

func TestQuarantineKeepsOneCopyAndUndoRestores(t *testing.T) {
	root, q, j := fixture(t), t.TempDir(), t.TempDir()
	before := list(t, root)
	res := testutil.Run(t, context.Background(), run, map[string]any{"root": root, "quarantine_dir": q, "journal_dir": j,
		"options": map[string]any{"action": "quarantine", "keep": "newest", "min_kb": 0, "recursive": true}})
	if res.Err != nil || res.Summary["quarantined"] != 2 || res.Summary["failed"] != 0 {
		t.Fatal(res.Err, res.Summary)
	}
	after := list(t, root)
	if strings.Contains(after, "old/a.bin") || !strings.Contains(after, "new/a copy.bin") || !strings.Contains(after, "x/same size.txt") {
		t.Fatal("wrong copies kept:", after)
	}
	if len(list(t, q)) == 0 {
		t.Fatal("nothing in quarantine")
	}
	undo := testutil.Run(t, context.Background(), run, map[string]any{"journal": res.Summary["undo_journal"], "options": map[string]any{"action": "undo"}})
	if undo.Err != nil || list(t, root) != before {
		t.Fatal(undo.Err, undo.Summary, list(t, root))
	}
}

func TestHardLinksAreNotDuplicatesAndMinimumSize(t *testing.T) {
	root := t.TempDir()
	write(t, filepath.Join(root, "a"), strings.Repeat("x", 3000), time.Hour)
	if err := os.Link(filepath.Join(root, "a"), filepath.Join(root, "b")); err != nil {
		t.Skip("hard links unavailable")
	}
	res := testutil.Run(t, context.Background(), run, map[string]any{"root": root, "options": map[string]any{"action": "report", "keep": "first", "min_kb": 0, "recursive": true}})
	if res.Summary["groups"] != 0 {
		t.Error("hard links reported as duplicates")
	}
	write(t, filepath.Join(root, "c"), strings.Repeat("x", 3000), time.Hour)
	res = testutil.Run(t, context.Background(), run, map[string]any{"root": root, "options": map[string]any{"action": "report", "keep": "first", "min_kb": 10, "recursive": true}})
	if res.Summary["groups"] != 0 {
		t.Error("minimum size ignored")
	}
}

func TestCancelAndBadInput(t *testing.T) {
	root := fixture(t)
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if res := testutil.Run(t, ctx, run, map[string]any{"root": root, "options": map[string]any{"action": "report", "keep": "oldest", "recursive": true}}); res.Err == nil {
		t.Error("cancelled job reported success")
	}
	for _, o := range []map[string]any{{"action": "delete", "keep": "oldest"}, {"action": "report", "keep": "none"}} {
		if testutil.Run(t, context.Background(), run, map[string]any{"root": root, "options": o}).Err == nil {
			t.Error("accepted", o)
		}
	}
	if testutil.Run(t, context.Background(), run, map[string]any{"root": root, "options": map[string]any{"action": "quarantine", "keep": "oldest"}}).Err == nil {
		t.Error("quarantine without a folder")
	}
}
