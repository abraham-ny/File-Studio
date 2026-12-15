package main

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/abraham-ny/File-Studio/workers/testutil"
)

func put(t *testing.T, p string, n int) {
	_ = os.MkdirAll(filepath.Dir(p), 0o755)
	if err := os.WriteFile(p, []byte(strings.Repeat("x", n)), 0o644); err != nil {
		t.Fatal(err)
	}
}

func TestTotalsAndRankings(t *testing.T) {
	root := t.TempDir()
	put(t, filepath.Join(root, "a/big.mp4"), 5000)
	put(t, filepath.Join(root, "a/b/mid.mp4"), 3000)
	put(t, filepath.Join(root, "c/small.txt"), 100)
	put(t, filepath.Join(root, "noext"), 10)
	put(t, filepath.Join(root, ".hidden"), 7)
	res := testutil.Run(t, context.Background(), run, map[string]any{"root": root, "options": map[string]any{"top": 2}})
	if res.Err != nil || res.Summary["total_bytes"] != int64(8110) || res.Summary["files"] != 4 || res.Summary["folders"] != 3 {
		t.Fatal(res.Err, res.Summary)
	}
	var files, dirs, types []map[string]any
	for _, it := range res.Items {
		switch it["kind"] {
		case "file":
			files = append(files, it)
		case "folder":
			dirs = append(dirs, it)
		case "type":
			types = append(types, it)
		}
	}
	if len(files) != 2 || filepath.Base(files[0]["path"].(string)) != "big.mp4" {
		t.Error("files", files)
	}
	if len(dirs) != 2 || filepath.Base(dirs[0]["path"].(string)) != "a" || dirs[0]["size"] != float64(8000) {
		t.Error("folders", dirs)
	}
	if len(types) != 2 || types[0]["path"] != "mp4" || types[0]["count"] != float64(2) {
		t.Error("types", types)
	}
}

func TestBadInputAndCancel(t *testing.T) {
	root := t.TempDir()
	if testutil.Run(t, context.Background(), run, map[string]any{"root": root, "options": map[string]any{"top": 0}}).Err == nil {
		t.Error("top 0 accepted")
	}
	if testutil.Run(t, context.Background(), run, map[string]any{"root": "relative", "options": map[string]any{"top": 5}}).Err == nil {
		t.Error("relative root accepted")
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	put(t, filepath.Join(root, "f"), 1)
	if testutil.Run(t, ctx, run, map[string]any{"root": root, "options": map[string]any{"top": 5}}).Err == nil {
		t.Error("cancelled job succeeded")
	}
}

func TestSummaryOnlyReportsTypesWithoutRows(t *testing.T) {
	dir := t.TempDir()
	for name, size := range map[string]int{"a.MP4": 3000, "b.mp4": 1000, "c.txt": 10, "noext": 5} {
		if err := os.WriteFile(filepath.Join(dir, name), make([]byte, size), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	res := testutil.Run(t, context.Background(), run, map[string]any{"root": dir, "options": map[string]any{"top": 5, "summary_only": true}})
	if res.Err != nil || len(res.Items) != 0 {
		t.Fatal(res.Err, res.Items)
	}
	byType, ok := res.Summary["by_type"].(map[string]any)
	if !ok {
		t.Fatal(res.Summary)
	}
	mp4 := byType["mp4"].(map[string]any)
	if fmt.Sprint(mp4["size"]) != "4000" || fmt.Sprint(mp4["count"]) != "2" {
		t.Fatal("extensions are merged without regard to case:", mp4)
	}
	if byType["(none)"] == nil || fmt.Sprint(res.Summary["total_bytes"]) != "4015" {
		t.Fatal(res.Summary)
	}
}
