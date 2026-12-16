package main

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/abraham-ny/File-Studio/workers/testutil"
)

func TestDiff(t *testing.T) {
	before := map[string]snap{"/a": {1, 1, false}, "/b": {1, 1, false}, "/d": {0, 1, true}}
	after := map[string]snap{"/a": {1, 1, false}, "/b": {2, 1, false}, "/c": {5, 9, false}}
	got := diff("e", before, after)
	var s []string
	for _, e := range got {
		s = append(s, e.Kind+":"+e.Path)
	}
	want := "modified:/b created:/c deleted:/d"
	if strings.Join(s, " ") != want {
		t.Fatalf("got %v want %s", s, want)
	}
	if len(diff("e", after, after)) != 0 {
		t.Error("identical snapshots produced events")
	}
}

func TestSensitiveAndFlags(t *testing.T) {
	for name, want := range map[string]bool{".env": true, ".ENV.local": true, "ID_RSA": true, "id_rsa.pub": true, "my-passwords.txt": true,
		"notes.txt": false, "environment.txt": false, "server.pem": true, "wallet.dat": true} {
		if isSensitive(name, defaultSensitive) != want {
			t.Errorf("%s expected %v", name, want)
		}
	}
	f := flags(event{Path: "/x/a.iso", Kind: "created", Size: 600 << 20}, 500<<20, defaultSensitive)
	if len(f) != 1 || f[0] != "large" {
		t.Error(f)
	}
	if len(flags(event{Path: "/x/a.iso", Kind: "deleted", Size: 600 << 20}, 500<<20, defaultSensitive)) != 0 {
		t.Error("deleted files are not large")
	}
}

// watch runs the watcher for a fixed time while mutate changes the folder from
// another goroutine, and returns every item the watcher reported.
func watch(t *testing.T, params map[string]any, d time.Duration, mutate func()) []map[string]any {
	ctx, cancel := context.WithTimeout(context.Background(), d)
	defer cancel()
	go func() { time.Sleep(400 * time.Millisecond); mutate() }()
	res := testutil.Run(t, ctx, run, params)
	if res.Err == nil {
		t.Error("a cancelled watcher must not report success")
	}
	return res.Items
}

func find(items []map[string]any, match func(map[string]any) bool) map[string]any {
	for _, it := range items {
		if match(it) {
			return it
		}
	}
	return nil
}

func flagList(it map[string]any) []any { l, _ := it["flags"].([]any); return l }

func TestWatchesRealFolder(t *testing.T) {
	root := t.TempDir()
	_ = os.WriteFile(filepath.Join(root, "existing.txt"), []byte("x"), 0o644)
	items := watch(t, map[string]any{"entries": []map[string]any{{"id": "w1", "path": root, "recursive": true}},
		"options": map[string]any{"interval_seconds": 0.1, "large_mb": 1}}, 4*time.Second, func() {
		_ = os.WriteFile(filepath.Join(root, ".env"), []byte("SECRET=1"), 0o644)
		_ = os.WriteFile(filepath.Join(root, "big.bin"), make([]byte, 2<<20), 0o644)
		_ = os.WriteFile(filepath.Join(root, "download.part"), []byte("x"), 0o644)
		time.Sleep(300 * time.Millisecond)
		_ = os.Remove(filepath.Join(root, "existing.txt"))
	})
	env := find(items, func(m map[string]any) bool { return strings.HasSuffix(m["path"].(string), ".env") })
	if env == nil || env["event"] != "created" || len(flagList(env)) != 1 || flagList(env)[0] != "sensitive" {
		t.Error(".env", env)
	}
	// Windows can report the new file while it is still empty (size 0) and the large size one poll later as "modified",
	// so any report of the file that carries the flag counts.
	big := find(items, func(m map[string]any) bool {
		return strings.HasSuffix(m["path"].(string), "big.bin") && len(flagList(m)) == 1 && flagList(m)[0] == "large"
	})
	if big == nil {
		t.Error("no large-flag report for big.bin in", items)
	}
	if find(items, func(m map[string]any) bool { return m["event"] == "deleted" }) == nil {
		t.Error("deletion not seen")
	}
	if find(items, func(m map[string]any) bool { return strings.HasSuffix(m["path"].(string), ".part") }) != nil {
		t.Error("temporary file reported")
	}
	if find(items, func(m map[string]any) bool {
		return strings.HasSuffix(m["path"].(string), "existing.txt") && m["event"] == "created"
	}) != nil {
		t.Error("baseline reported as new")
	}
}

func TestMissingFolderAndBulk(t *testing.T) {
	root := filepath.Join(t.TempDir(), "w")
	_ = os.Mkdir(root, 0o755)
	items := watch(t, map[string]any{"entries": []map[string]any{{"id": "w1", "path": root}},
		"options": map[string]any{"interval_seconds": 0.1, "bulk_threshold": 3}}, 2500*time.Millisecond, func() {
		for i := 0; i < 10; i++ {
			_ = os.WriteFile(filepath.Join(root, strings.Repeat("a", i+1)+".txt"), []byte("x"), 0o644)
		}
		time.Sleep(500 * time.Millisecond)
		_ = os.RemoveAll(root)
		time.Sleep(500 * time.Millisecond)
		_ = os.Mkdir(root, 0o755)
	})
	b := find(items, func(m map[string]any) bool { return m["event"] == "bulk" })
	if b == nil || b["count"].(float64) < 4 || b["count"].(float64) > 10 {
		t.Error("bulk", b)
	}
	for _, name := range []string{"folder_missing", "folder_back"} {
		if find(items, func(m map[string]any) bool { return m["event"] == name }) == nil {
			t.Error(name, "not seen")
		}
	}
}

func TestBadRequests(t *testing.T) {
	for _, p := range []string{`{"entries":[]}`, `{"entries":[{"id":"a","path":"rel"}]}`,
		`{"entries":[{"id":"a","path":"/tmp"},{"id":"a","path":"/tmp"}]}`,
		`{"entries":[{"id":"a","path":"/tmp"}],"options":{"sensitive":["[bad"]}}`} {
		if _, err := run(context.Background(), nil, json.RawMessage(p)); err == nil {
			t.Error("accepted", p)
		}
	}
}
