package main

import (
	"context"
	"encoding/json"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"testing"
	"time"

	"github.com/abraham-ny/File-Studio/workers/sdk"
)

type result struct {
	summary map[string]any
	items   []map[string]any
	err     error
}

func runJob(t *testing.T, ctx context.Context, params map[string]any) result {
	t.Helper()
	raw, _ := json.Marshal(params)
	var res result
	in, w := io.Pipe()
	go func() { _, _ = io.WriteString(w, `{"protocol":1,"type":"start","job_id":"j","params":{}}`+"\n") }()
	var out strings.Builder
	sdk.Run(in, &out, "m", "1", time.Hour, func(c context.Context, r *sdk.Reporter, _ json.RawMessage) (map[string]any, error) {
		res.summary, res.err = run(ctx, r, raw)
		return res.summary, res.err
	})
	for _, line := range strings.Split(out.String(), "\n") {
		var m map[string]any
		if json.Unmarshal([]byte(line), &m) == nil && m["type"] == "item" {
			res.items = append(res.items, m["data"].(map[string]any))
		}
	}
	return res
}

func names(t *testing.T, dir string) string {
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	var n []string
	for _, e := range entries {
		n = append(n, e.Name())
	}
	sort.Strings(n)
	return strings.Join(n, ",")
}

func touch(t *testing.T, paths ...string) {
	for _, p := range paths {
		if err := os.WriteFile(p, []byte(filepath.Base(p)), 0o644); err != nil {
			t.Fatal(err)
		}
	}
}

func opts(extra map[string]any) map[string]any {
	o := map[string]any{"action": "preview", "mode": "replace", "find": "a", "replacement": "b"}
	for k, v := range extra {
		o[k] = v
	}
	return o
}

func TestPreviewChangesNothingAndApplyThenUndo(t *testing.T) {
	d, j := t.TempDir(), t.TempDir()
	touch(t, filepath.Join(d, "report a.txt"), filepath.Join(d, "other.txt"))
	p := map[string]any{"inputs": []string{d}, "journal_dir": j, "options": opts(map[string]any{"find": "report", "replacement": "R"})}
	res := runJob(t, context.Background(), p)
	if res.err != nil || names(t, d) != "other.txt,report a.txt" || res.summary["to_rename"] != 1 {
		t.Fatal(res.err, names(t, d), res.summary)
	}
	p["options"] = opts(map[string]any{"action": "apply", "find": "report", "replacement": "R"})
	res = runJob(t, context.Background(), p)
	if res.err != nil || names(t, d) != "R a.txt,other.txt" || res.summary["renamed"] != 1 {
		t.Fatal(res.err, names(t, d), res.summary)
	}
	undo := runJob(t, context.Background(), map[string]any{"journal": res.summary["undo_journal"], "options": map[string]any{"action": "undo"}})
	if undo.err != nil || names(t, d) != "other.txt,report a.txt" || undo.summary["restored"] != 1 {
		t.Fatal(undo.err, names(t, d), undo.summary)
	}
}

func TestConflictsAreNeverOverwritten(t *testing.T) {
	d := t.TempDir()
	touch(t, filepath.Join(d, "a1.txt"), filepath.Join(d, "b1.txt"), filepath.Join(d, "x.txt"), filepath.Join(d, "y.txt"))
	// a1 -> b1 exists and is not renamed; x and y both become z.
	for _, c := range []struct{ find, rep, want string }{
		{"a1", "b1", "conflict"}, {"x", "z", "will rename"},
	} {
		res := runJob(t, context.Background(), map[string]any{"inputs": []string{d}, "options": opts(map[string]any{"find": c.find, "replacement": c.rep})})
		got := ""
		for _, it := range res.items {
			if it["old_name"] == c.find+".txt" {
				got = it["status"].(string)
			}
		}
		if !strings.HasPrefix(got, c.want) {
			t.Errorf("%s: %q", c.find, got)
		}
	}
	res := runJob(t, context.Background(), map[string]any{"inputs": []string{d}, "options": opts(map[string]any{"action": "apply", "mode": "replace", "find": "[xy]", "use_regex": true, "replacement": "z"})})
	if res.summary["renamed"] != 1 || res.summary["conflicts"] != 1 || names(t, d) != "a1.txt,b1.txt,y.txt,z.txt" {
		t.Fatal(res.summary, names(t, d))
	}
}

func TestSwapAndCaseOnlyRename(t *testing.T) {
	d, j := t.TempDir(), t.TempDir()
	touch(t, filepath.Join(d, "1.txt"), filepath.Join(d, "2.txt"), filepath.Join(d, "Name.txt"))
	// Numbering in reverse via names: both 1 and 2 are in the plan, so 1->2 and 2->3 chain without a clash.
	res := runJob(t, context.Background(), map[string]any{"inputs": []string{d}, "journal_dir": j,
		"options": map[string]any{"action": "apply", "mode": "number", "number_start": 2, "number_pad": 1}})
	if res.err != nil || res.summary["failed"] != 0 {
		t.Fatal(res.err, res.summary, res.items)
	}
	if names(t, d) != "2.txt,3.txt,4.txt" {
		t.Fatal(names(t, d))
	}
	data, _ := os.ReadFile(filepath.Join(d, "3.txt"))
	if string(data) != "2.txt" {
		t.Error("contents moved to the wrong name:", string(data))
	}
	undo := runJob(t, context.Background(), map[string]any{"journal": res.summary["undo_journal"], "options": map[string]any{"action": "undo"}})
	if undo.err != nil || names(t, d) != "1.txt,2.txt,Name.txt" {
		t.Fatal(undo.err, names(t, d))
	}
	res = runJob(t, context.Background(), map[string]any{"inputs": []string{d}, "options": map[string]any{"action": "apply", "mode": "case", "letter_case": "upper"}})
	if names(t, d) != "1.TXT,2.TXT,NAME.TXT" && names(t, d) != "1.txt,2.txt,NAME.txt" {
		t.Fatal(names(t, d), res.summary)
	}
}

func TestInvalidNamesAndFilters(t *testing.T) {
	d := t.TempDir()
	touch(t, filepath.Join(d, "a.txt"), filepath.Join(d, "b.log"))
	if err := os.Mkdir(filepath.Join(d, "dir a"), 0o755); err != nil {
		t.Fatal(err)
	}
	res := runJob(t, context.Background(), map[string]any{"inputs": []string{d}, "options": opts(map[string]any{"find": "a", "replacement": "con", "only_types": []string{"txt"}})})
	if len(res.items) != 1 || !strings.Contains(res.items[0]["status"].(string), "reserved") {
		t.Fatal(res.items)
	}
	res = runJob(t, context.Background(), map[string]any{"inputs": []string{d}, "options": opts(map[string]any{"include_folders": true})})
	if len(res.items) != 3 {
		t.Fatal("folders should be included", res.items)
	}
	for name, o := range map[string]map[string]any{
		"bad regex": opts(map[string]any{"use_regex": true, "find": "("}),
		"no find":   opts(map[string]any{"find": ""}),
		"bad mode":  opts(map[string]any{"mode": "x"}),
		"no action": opts(map[string]any{"action": ""}),
	} {
		if r := runJob(t, context.Background(), map[string]any{"inputs": []string{d}, "options": o}); r.err == nil {
			t.Error("accepted", name)
		}
	}
	if r := runJob(t, context.Background(), map[string]any{"inputs": []string{"rel"}, "options": opts(nil)}); r.err == nil {
		t.Error("accepted relative path")
	}
}

func TestIgnoreListIsHonoured(t *testing.T) {
	d := t.TempDir()
	touch(t, filepath.Join(d, "keep.tmp"), filepath.Join(d, "a.txt"))
	res := runJob(t, context.Background(), map[string]any{"inputs": []string{d}, "ignore": []string{"*.tmp"}, "options": opts(map[string]any{"find": "e", "replacement": "E"})})
	for _, it := range res.items {
		if it["old_name"] == "keep.tmp" {
			t.Error("ignored file was listed")
		}
	}
}

func TestNaturalOrderAndCase(t *testing.T) {
	if !naturalLess("file2", "file10") || naturalLess("file10", "file2") {
		t.Error("natural order")
	}
	if changeCase("hello wORLD. next one", "sentence") != "Hello world. Next one" || changeCase("it's a test", "title") != "It's A Test" {
		t.Error("case", changeCase("it's a test", "title"))
	}
}

func TestNestedFoldersAreRenamedDeepestFirstAndUndone(t *testing.T) {
	d, j := t.TempDir(), t.TempDir()
	deep := filepath.Join(d, "a1", "a2")
	if err := os.MkdirAll(deep, 0o755); err != nil {
		t.Fatal(err)
	}
	touch(t, filepath.Join(deep, "a.txt"), filepath.Join(d, "a1", "a3.txt"))
	o := opts(map[string]any{"action": "apply", "find": "a", "replacement": "b", "include_folders": true, "recursive": true})
	p := map[string]any{"inputs": []string{d}, "journal_dir": j, "options": o}
	res := runJob(t, context.Background(), p)
	if res.err != nil || res.summary["failed"] != 0 {
		t.Fatal(res.err, res.summary, res.items)
	}
	if _, err := os.Stat(filepath.Join(d, "b1", "b2", "b.txt")); err != nil {
		t.Fatal("nested rename incomplete:", err, res.items)
	}
	undo := runJob(t, context.Background(), map[string]any{"journal": res.summary["undo_journal"], "options": map[string]any{"action": "undo"}})
	if undo.err != nil || undo.summary["skipped"] != 0 {
		t.Fatal(undo.err, undo.summary)
	}
	if _, err := os.Stat(filepath.Join(deep, "a.txt")); err != nil {
		t.Fatal("undo did not restore the tree:", err)
	}
}
