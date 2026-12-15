package main

import (
	"context"
	"os"
	"path/filepath"
	"testing"

	"github.com/abraham-ny/File-Studio/workers/testutil"
)

func TestCountsFiles(t *testing.T) {
	dir := t.TempDir()
	_ = os.WriteFile(filepath.Join(dir, "a.txt"), nil, 0o644)
	_ = os.Mkdir(filepath.Join(dir, "sub"), 0o755)
	res := testutil.Run(t, context.Background(), run, map[string]any{"root": dir, "options": map[string]any{"loud": true}})
	if res.Err != nil || res.Summary["files"] != 1 || res.Summary["folders"] != 1 || len(res.Items) != 1 {
		t.Fatal(res.Err, res.Summary, res.Items)
	}
}

func TestRefusesARelativePath(t *testing.T) {
	res := testutil.Run(t, context.Background(), run, map[string]any{"root": "relative", "options": map[string]any{}})
	if res.Err == nil {
		t.Fatal("a relative path must be refused")
	}
}
