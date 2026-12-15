package main

import (
	"context"
	"os"
	"path/filepath"
	"testing"

	"github.com/abraham-ny/File-Studio/workers/testutil"
)

func write(t *testing.T, p, text string) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(p, []byte(text), 0o644); err != nil {
		t.Fatal(err)
	}
}

func gitRepo(t *testing.T, dir, branch, remote string) {
	write(t, filepath.Join(dir, ".git", "HEAD"), "ref: refs/heads/"+branch+"\n")
	cfg := "[core]\n\tbare = false\n"
	if remote != "" {
		cfg += "[remote \"origin\"]\n\turl = " + remote + "\n"
	}
	write(t, filepath.Join(dir, ".git", "config"), cfg)
	write(t, filepath.Join(dir, ".git", "logs", "HEAD"),
		"0000 1111 A <a@b.c> 1700000000 +0000\tcommit (initial): one\n1111 2222 A <a@b.c> 1700086400 +0000\tcommit: two\n")
}

func opts(extra map[string]any) map[string]any {
	o := map[string]any{"max_depth": 6}
	for k, v := range extra {
		o[k] = v
	}
	return o
}

func find(items []map[string]any, name string) map[string]any {
	for _, it := range items {
		if it["name"] == name {
			return it
		}
	}
	return nil
}

func TestFindsRepositoriesAndReadsTheirDetails(t *testing.T) {
	root := t.TempDir()
	gitRepo(t, filepath.Join(root, "work", "app"), "main", "https://user:secret-token@example.com/me/app.git")
	gitRepo(t, filepath.Join(root, "work", "tool"), "dev", "git@example.com:me/tool.git")
	gitRepo(t, filepath.Join(root, "scratch"), "main", "")
	write(t, filepath.Join(root, "work", "app", "src", "deep", "file.txt"), "x")
	write(t, filepath.Join(root, "node_modules", "dep", ".git", "HEAD"), "ref: refs/heads/x\n")
	write(t, filepath.Join(root, "plain", "readme.txt"), "x")
	write(t, filepath.Join(root, "old", ".hg", "store", "x"), "x")
	write(t, filepath.Join(root, "svn", ".svn", "wc.db"), "x")

	res := testutil.Run(t, context.Background(), run, map[string]any{"root": root, "options": opts(nil)})
	if res.Err != nil {
		t.Fatal(res.Err)
	}
	if res.Summary["repositories"] != 5 || res.Summary["local_only"] != 3 {
		t.Fatal(res.Summary, res.Items)
	}
	app := find(res.Items, "app")
	if app["branch"] != "main" || app["vcs"] != "git" || app["remote"] != "https://example.com/me/app.git" {
		t.Fatal("secrets must be removed from the remote:", app)
	}
	if app["last_activity"] != "2023-11-15T22:13:20Z" {
		t.Fatal(app["last_activity"])
	}
	if find(res.Items, "tool")["remote"] != "git@example.com:me/tool.git" || find(res.Items, "tool")["branch"] != "dev" {
		t.Fatal(find(res.Items, "tool"))
	}
	if find(res.Items, "dep") != nil {
		t.Fatal("node_modules must not be searched")
	}
	if find(res.Items, "old")["vcs"] != "mercurial" || find(res.Items, "svn")["vcs"] != "subversion" {
		t.Fatal(res.Items)
	}
}

func TestOptionsDepthLocalOnlyAndNesting(t *testing.T) {
	root := t.TempDir()
	gitRepo(t, filepath.Join(root, "a", "b", "c", "deep"), "main", "https://example.com/d.git")
	gitRepo(t, filepath.Join(root, "outer"), "main", "")
	gitRepo(t, filepath.Join(root, "outer", "vendor", "inner"), "main", "")
	res := testutil.Run(t, context.Background(), run, map[string]any{"root": root, "options": opts(map[string]any{"max_depth": 2})})
	if res.Summary["repositories"] != 1 {
		t.Fatal("depth limit and no nesting:", res.Summary, res.Items)
	}
	res = testutil.Run(t, context.Background(), run, map[string]any{"root": root, "options": opts(map[string]any{"nested": true})})
	if res.Summary["repositories"] != 3 {
		t.Fatal(res.Summary, res.Items)
	}
	res = testutil.Run(t, context.Background(), run, map[string]any{"root": root, "options": opts(map[string]any{"nested": true, "only_local": true})})
	if res.Summary["repositories"] != 2 {
		t.Fatal(res.Summary, res.Items)
	}
}

func TestLinkedWorktreeDetachedHeadStaleAndRoot(t *testing.T) {
	root := t.TempDir()
	main := filepath.Join(root, "main")
	gitRepo(t, main, "main", "https://example.com/m.git")
	wt := filepath.Join(root, "wt")
	write(t, filepath.Join(wt, ".git"), "gitdir: "+filepath.Join(main, ".git", "worktrees", "wt")+"\n")
	write(t, filepath.Join(main, ".git", "worktrees", "wt", "HEAD"), "0123456789abcdef0123456789abcdef01234567\n")
	write(t, filepath.Join(main, ".git", "worktrees", "wt", "commondir"), "../..\n")
	res := testutil.Run(t, context.Background(), run, map[string]any{"root": root, "options": opts(map[string]any{"stale_days": 30})})
	w := find(res.Items, "wt")
	if w == nil || w["vcs"] != "git (linked)" || w["branch"] != "(detached at 0123456)" || w["remote"] != "https://example.com/m.git" {
		t.Fatal(w, res.Items)
	}
	if n, _ := find(res.Items, "main")["note"].(string); n == "" {
		t.Fatal("an old repository should be flagged")
	}
	// The searched folder itself being a repository is found too.
	res = testutil.Run(t, context.Background(), run, map[string]any{"root": main, "options": opts(nil)})
	if res.Summary["repositories"] != 1 {
		t.Fatal(res.Summary)
	}
}

func TestBadInput(t *testing.T) {
	for name, p := range map[string]map[string]any{
		"relative": {"root": "x", "options": opts(nil)},
		"missing":  {"root": filepath.Join(t.TempDir(), "nope"), "options": opts(nil)},
		"depth":    {"root": t.TempDir(), "options": opts(map[string]any{"max_depth": 0})},
		"negative": {"root": t.TempDir(), "options": opts(map[string]any{"stale_days": -1})},
	} {
		if res := testutil.Run(t, context.Background(), run, p); res.Err == nil {
			t.Fatal(name, "should fail")
		}
	}
}
