package main

import (
	"context"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/abraham-ny/File-Studio/workers/testutil"
)

func put(t *testing.T, p string, size int, age time.Duration) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(p, make([]byte, size), 0o644); err != nil {
		t.Fatal(err)
	}
	when := time.Now().Add(-age)
	if err := os.Chtimes(p, when, when); err != nil {
		t.Fatal(err)
	}
}

const day = 24 * time.Hour

// useCategories points the worker at test folders.
func useCategories(t *testing.T, cats ...category) {
	old := resolve
	resolve = func() []category { return cats }
	t.Cleanup(func() { resolve = old })
}

func job(action string, ids []string, extra map[string]any) map[string]any {
	o := map[string]any{"action": action, "categories": ids, "min_age_days": 7}
	for k, v := range extra {
		o[k] = v
	}
	return map[string]any{"options": o}
}

func TestScanRemovesNothingAndCleanRemovesOnlyOldFiles(t *testing.T) {
	root := t.TempDir()
	put(t, filepath.Join(root, "old.tmp"), 1000, 30*day)
	put(t, filepath.Join(root, "sub", "deep", "older.dmp"), 2000, 60*day)
	put(t, filepath.Join(root, "recent.tmp"), 500, 1*day)
	put(t, filepath.Join(root, "keep", "recent2.tmp"), 100, 2*day)
	if err := os.MkdirAll(filepath.Join(root, "was-empty"), 0o755); err != nil {
		t.Fatal(err)
	}
	old := time.Now().Add(-90 * day)
	_ = os.Chtimes(filepath.Join(root, "was-empty"), old, old)
	useCategories(t, category{ID: "temp", Name: "Temporary files", Roots: []string{root}, Unattended: true})

	res := testutil.Run(t, context.Background(), run, job("scan", []string{"temp"}, nil))
	if res.Err != nil || res.Summary["files_found"] != 2 || res.Summary["bytes_found"] != int64(3000) {
		t.Fatal(res.Err, res.Summary)
	}
	if _, err := os.Stat(filepath.Join(root, "old.tmp")); err != nil {
		t.Fatal("scan must not delete")
	}

	res = testutil.Run(t, context.Background(), run, job("clean", []string{"temp"}, map[string]any{"confirm": true}))
	if res.Err != nil || res.Summary["files_removed"] != 2 || res.Summary["bytes_freed"] != int64(3000) || res.Summary["could_not_remove"] != 0 {
		t.Fatal(res.Err, res.Summary)
	}
	for _, gone := range []string{"old.tmp", filepath.Join("sub", "deep", "older.dmp"), filepath.Join("sub", "deep"), "sub"} {
		if _, err := os.Lstat(filepath.Join(root, gone)); err == nil {
			t.Fatal(gone, "should have been removed")
		}
	}
	for _, kept := range []string{"recent.tmp", filepath.Join("keep", "recent2.tmp"), "was-empty"} {
		if _, err := os.Lstat(filepath.Join(root, kept)); err != nil {
			t.Fatal(kept, "must stay:", err)
		}
	}
	if _, err := os.Stat(root); err != nil {
		t.Fatal("the category folder itself must stay")
	}
	if n, _ := res.Summary["notice"].(string); n == "" {
		t.Fatal("a notice for the user is expected")
	}
}

func TestCleaningNeedsConfirmationAndValidInput(t *testing.T) {
	root := t.TempDir()
	put(t, filepath.Join(root, "old"), 10, 30*day)
	useCategories(t, category{ID: "temp", Name: "Temp", Roots: []string{root}, Unattended: true},
		category{ID: "trash", Name: "Trash", Roots: []string{root}})
	cases := map[string]map[string]any{
		"unconfirmed":      job("clean", []string{"temp"}, nil),
		"no category":      job("scan", nil, nil),
		"unknown id":       job("scan", []string{"../etc"}, nil),
		"bad action":       job("wipe", []string{"temp"}, nil),
		"bad age":          job("scan", []string{"temp"}, map[string]any{"min_age_days": -1}),
		"unattended trash": job("clean", []string{"trash"}, map[string]any{"confirm": true, "unattended": true}),
	}
	for name, p := range cases {
		if res := testutil.Run(t, context.Background(), run, p); res.Err == nil {
			t.Fatal(name, "must be refused")
		}
	}
	if _, err := os.Stat(filepath.Join(root, "old")); err != nil {
		t.Fatal("nothing may be deleted by refused requests")
	}
	// Unattended runs clean only the safe categories and skip the others.
	res := testutil.Run(t, context.Background(), run, job("clean", []string{"temp", "trash"}, map[string]any{"confirm": true, "unattended": true}))
	if res.Err != nil || res.Summary["categories"] != 1 || res.Summary["files_removed"] != 1 {
		t.Fatal(res.Err, res.Summary)
	}
}

func TestSystemSpecificCategoryIsSkippedNotAnError(t *testing.T) {
	root := t.TempDir()
	useCategories(t, category{ID: "temp", Name: "Temp", Roots: []string{root}})
	res := testutil.Run(t, context.Background(), run, job("scan", []string{"temp", "logs"}, nil))
	if res.Err != nil || res.Summary["categories"] != 1 {
		t.Fatal(res.Err, res.Summary)
	}
	res = testutil.Run(t, context.Background(), run, job("scan", []string{"logs"}, nil))
	if res.Err == nil {
		t.Fatal("nothing applicable must be reported")
	}
}

func TestLinksAreNeverFollowedAndUnsafeRootsAreRefused(t *testing.T) {
	outside := t.TempDir()
	put(t, filepath.Join(outside, "precious.txt"), 10, 90*day)
	root := t.TempDir()
	if err := os.Symlink(outside, filepath.Join(root, "link")); err != nil {
		t.Skip("symbolic links are not available:", err)
	}
	put(t, filepath.Join(root, "old"), 10, 90*day)
	linkRoot := filepath.Join(t.TempDir(), "rootlink")
	_ = os.Symlink(outside, linkRoot)
	useCategories(t, category{ID: "temp", Name: "Temp", Roots: []string{root, linkRoot, string(filepath.Separator), "relative"}})
	res := testutil.Run(t, context.Background(), run, job("clean", []string{"temp"}, map[string]any{"confirm": true}))
	if res.Err != nil || res.Summary["files_removed"] != 1 {
		t.Fatal(res.Err, res.Summary)
	}
	if _, err := os.Stat(filepath.Join(outside, "precious.txt")); err != nil {
		t.Fatal("a file behind a link was deleted:", err)
	}
}

func TestIgnoreListAndCancel(t *testing.T) {
	root := t.TempDir()
	put(t, filepath.Join(root, "a.keep"), 10, 90*day)
	put(t, filepath.Join(root, "b.tmp"), 10, 90*day)
	useCategories(t, category{ID: "temp", Name: "Temp", Roots: []string{root}})
	p := job("clean", []string{"temp"}, map[string]any{"confirm": true})
	p["ignore"] = []string{"*.keep"}
	res := testutil.Run(t, context.Background(), run, p)
	if res.Err != nil || res.Summary["files_removed"] != 1 {
		t.Fatal(res.Err, res.Summary)
	}
	if _, err := os.Stat(filepath.Join(root, "a.keep")); err != nil {
		t.Fatal("ignored files must stay")
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	put(t, filepath.Join(root, "c.tmp"), 10, 90*day)
	if res := testutil.Run(t, ctx, run, p); res.Err == nil {
		t.Fatal("a cancelled job must not report success")
	}
}

func TestPerSystemCategories(t *testing.T) {
	env := func(k string) string { return map[string]string{"LOCALAPPDATA": `C:\Users\a\AppData\Local`}[k] }
	win := categoriesFor(environment{GOOS: "windows", Env: env, Home: `C:\Users\a`, Temp: filepath.Join(`C:\Users\a\AppData\Local`, "Temp")})
	if len(win) == 0 || win[0].ID != "temp" || len(win[0].Roots) != 1 {
		t.Fatal("duplicate roots must be merged:", win)
	}
	lin := categoriesFor(environment{GOOS: "linux", Env: func(string) string { return "" }, Home: "/home/a", Temp: "/tmp"})
	var haveTrash bool
	for _, c := range lin {
		if c.ID == "trash" {
			haveTrash = true
			if c.Unattended {
				t.Fatal("the trash must never be cleaned unattended")
			}
		}
		if c.ID == "temp" && !c.OwnOnly {
			t.Fatal("the shared temporary folder must be limited to the user's own files")
		}
	}
	if !haveTrash || lin[0].Unattended == false {
		t.Fatal(lin)
	}
}
