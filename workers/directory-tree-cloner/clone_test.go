package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"

	"github.com/abraham-ny/File-Studio/workers/sdk"
)

type node struct {
	Name     string  `json:"name"`
	Type     string  `json:"type"`
	Size     *int64  `json:"size"`
	Error    string  `json:"error"`
	Children []*node `json:"children"`
}

func write(t *testing.T, path, text string) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte(text), 0o644); err != nil {
		t.Fatal(err)
	}
}

// scan drives the handler exactly as the shell would.
func scan(t *testing.T, ctx context.Context, params map[string]any) (map[string]any, error) {
	t.Helper()
	raw, err := json.Marshal(params)
	if err != nil {
		t.Fatal(err)
	}
	var summary map[string]any
	var failure error
	in, input := io.Pipe()
	go func() {
		_, _ = io.WriteString(input, `{"protocol":1,"type":"start","job_id":"j","params":{}}`+"\n")
	}()
	sdk.Run(in, io.Discard, "m", "1", time.Hour, func(_ context.Context, r *sdk.Reporter, _ json.RawMessage) (map[string]any, error) {
		summary, failure = run(ctx, r, raw)
		return summary, failure
	})
	return summary, failure
}

func load(t *testing.T, summary map[string]any) (*node, string) {
	t.Helper()
	data, err := os.ReadFile(summary["output_file"].(string))
	if err != nil {
		t.Fatal(err)
	}
	var root node
	if err := json.Unmarshal(data, &root); err != nil {
		t.Fatal(err)
	}
	return &root, string(data)
}

// flat lists "path:type" for every node below the root.
func flat(n *node, prefix string) []string {
	var result []string
	for _, c := range n.Children {
		result = append(result, prefix+c.Name+":"+c.Type)
		result = append(result, flat(c, prefix+c.Name+"/")...)
	}
	return result
}

func joined(n *node) string { return strings.Join(flat(n, ""), " ") }

// oddName is a file name with accents and punctuation; Windows does not allow < > or " in names.
func oddName() string {
	if runtime.GOOS == "windows" {
		return "notes é &q.txt"
	}
	return "notes é <&> \"q\".txt"
}

func fixture(t *testing.T) string {
	root := filepath.Join(t.TempDir(), "Projects")
	write(t, filepath.Join(root, "App", "src", "Main.java"), "class")
	write(t, filepath.Join(root, "App", oddName()), "")
	write(t, filepath.Join(root, ".secret"), "")
	write(t, filepath.Join(root, "node_modules", "x.js"), "")
	write(t, filepath.Join(root, "download.part"), "")
	write(t, filepath.Join(root, "photo.JPG"), "")
	if err := os.Mkdir(filepath.Join(root, "empty"), 0o755); err != nil {
		t.Fatal(err)
	}
	return root
}

func TestTreeExclusionsAndMetadata(t *testing.T) {
	root := fixture(t)
	out := t.TempDir()
	summary, err := scan(t, context.Background(), map[string]any{"root": root, "options": map[string]any{
		"output_dir": out, "file_name": "t", "skip_temporary": true, "include_size": true,
		"exclude_dirs": "node_*", "exclude_extensions": []string{"jpg"}}})
	if err != nil {
		t.Fatal(err)
	}
	tree, text := load(t, summary)
	want := "App:directory App/" + oddName() + ":file App/src:directory App/src/Main.java:file empty:directory"
	if got := joined(tree); got != want {
		t.Errorf("got  %s\nwant %s", got, want)
	}
	if tree.Name != "Projects" || strings.Contains(text, "\n") || !strings.Contains(text, `"format_version":1`) {
		t.Errorf("unexpected document: %s", text)
	}
	if !strings.Contains(text, `{"name":"empty","type":"directory","children":[]}`) ||
		!strings.Contains(text, `{"name":"Main.java","type":"file","size":5}`) {
		t.Errorf("empty folder or size wrong: %s", text)
	}
	if summary["files"] != 2 || summary["folders"] != 4 {
		t.Errorf("counts: %v", summary)
	}
}

func TestNeverOverwritesAndNeverListsItsTemporaryFile(t *testing.T) {
	root := t.TempDir()
	write(t, filepath.Join(root, "a"), "")
	write(t, filepath.Join(root, "t.json"), "keep me")
	params := map[string]any{"root": root, "options": map[string]any{"output_dir": root, "file_name": "t.json", "include_hidden": true}}
	summary, err := scan(t, context.Background(), params)
	if err != nil {
		t.Fatal(err)
	}
	if filepath.Base(summary["output_file"].(string)) != "t (2).json" {
		t.Errorf("name: %v", summary["output_file"])
	}
	if data, _ := os.ReadFile(filepath.Join(root, "t.json")); string(data) != "keep me" {
		t.Error("existing file was changed")
	}
	tree, _ := load(t, summary)
	if got := joined(tree); got != "a:file t.json:file" {
		t.Error(got)
	}
	left, _ := filepath.Glob(filepath.Join(root, ".filestudio-tree-*"))
	if len(left) != 0 {
		t.Error("temporary file left behind", left)
	}
}

func TestSymbolicLinksAndLoops(t *testing.T) {
	root := t.TempDir()
	write(t, filepath.Join(root, "dir", "f"), "")
	if err := os.Symlink(root, filepath.Join(root, "dir", "back")); err != nil {
		t.Skip("symlinks unavailable:", err)
	}
	_ = os.Symlink(filepath.Join(root, "nowhere"), filepath.Join(root, "broken"))
	_ = os.Symlink(filepath.Join(root, "dir"), filepath.Join(root, "other"))
	cases := map[string]string{
		"list":   "broken:symlink dir:directory dir/back:symlink dir/f:file other:symlink",
		"skip":   "dir:directory dir/f:file",
		"follow": "broken:symlink dir:directory dir/back:symlink dir/f:file other:directory other/back:symlink other/f:file",
	}
	for choice, want := range cases {
		summary, err := scan(t, context.Background(), map[string]any{"root": root,
			"options": map[string]any{"output_dir": t.TempDir(), "skip_links": choice == "skip", "follow_links": choice == "follow"}})
		if err != nil {
			t.Fatal(err)
		}
		tree, _ := load(t, summary)
		if got := joined(tree); got != want {
			t.Errorf("%s:\ngot  %s\nwant %s", choice, got, want)
		}
	}
}

func TestUnreadableFolderIsRecorded(t *testing.T) {
	if runtime.GOOS == "windows" || os.Geteuid() == 0 {
		t.Skip("permissions cannot be taken away from this user")
	}
	root := t.TempDir()
	locked := filepath.Join(root, "locked")
	write(t, filepath.Join(locked, "f"), "")
	if err := os.Chmod(locked, 0); err != nil {
		t.Fatal(err)
	}
	defer os.Chmod(locked, 0o755)
	summary, err := scan(t, context.Background(), map[string]any{"root": root, "options": map[string]any{"output_dir": t.TempDir()}})
	if err != nil {
		t.Fatal(err)
	}
	tree, _ := load(t, summary)
	if tree.Children[0].Error != "permission denied" || summary["unreadable"] != 1 {
		t.Error(tree.Children[0].Error, summary)
	}
}

func TestCancelLeavesNoFiles(t *testing.T) {
	root := fixture(t)
	out := t.TempDir()
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	_, err := scan(t, ctx, map[string]any{"root": root, "options": map[string]any{"output_dir": out}})
	if !errors.Is(err, context.Canceled) {
		t.Fatal(err)
	}
	if left, _ := os.ReadDir(out); len(left) != 0 {
		t.Error("files left:", left)
	}
}

func TestBadRequests(t *testing.T) {
	root := t.TempDir()
	for name, params := range map[string]map[string]any{
		"relative root":  {"root": "x"},
		"missing root":   {"root": filepath.Join(root, "no")},
		"path in name":   {"root": root, "options": map[string]any{"output_dir": root, "file_name": "../x"}},
		"missing output": {"root": root, "options": map[string]any{"output_dir": filepath.Join(root, "no")}},
		"bad pattern":    {"root": root, "options": map[string]any{"output_dir": root, "exclude_dirs": "["}},
		"wrong type":     {"root": root, "options": map[string]any{"output_dir": root, "follow_links": "yes"}},
	} {
		if _, err := scan(t, context.Background(), params); err == nil {
			t.Error("accepted:", name)
		}
	}
}
