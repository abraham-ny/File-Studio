// Reports where the space in a folder goes. Read-only.
package main

import (
	"container/heap"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"sort"
	"strings"

	"github.com/abraham-ny/File-Studio/workers/fsops"
	"github.com/abraham-ny/File-Studio/workers/sdk"
)

type request struct {
	fsops.Common
	Root    string `json:"root"`
	Options struct {
		Top           int  `json:"top"`
		IncludeHidden bool `json:"include_hidden"`
		// Summary makes the job report only totals per file type, inside the summary and without
		// result rows. The dashboard uses it for the storage chart.
		Summary bool `json:"summary_only"`
	} `json:"options"`
}

type entry struct {
	path string
	size int64
}

// minHeap keeps the n largest entries.
type minHeap []entry

func (h minHeap) Len() int           { return len(h) }
func (h minHeap) Less(i, j int) bool { return h[i].size < h[j].size }
func (h minHeap) Swap(i, j int)      { h[i], h[j] = h[j], h[i] }
func (h *minHeap) Push(x any)        { *h = append(*h, x.(entry)) }
func (h *minHeap) Pop() any {
	old := *h
	x := old[len(old)-1]
	*h = old[:len(old)-1]
	return x
}

func top(h *minHeap, n int, e entry) {
	if h.Len() < n {
		heap.Push(h, e)
	} else if e.size > (*h)[0].size {
		(*h)[0] = e
		heap.Fix(h, 0)
	}
}

func sorted(h minHeap) []entry {
	out := append([]entry(nil), h...)
	sort.Slice(out, func(i, j int) bool {
		if out[i].size != out[j].size {
			return out[i].size > out[j].size
		}
		return out[i].path < out[j].path
	})
	return out
}

func run(ctx context.Context, report *sdk.Reporter, raw json.RawMessage) (map[string]any, error) {
	r := &request{}
	if err := json.Unmarshal(raw, r); err != nil {
		return nil, fmt.Errorf("invalid parameters: %w", err)
	}
	if !filepath.IsAbs(r.Root) {
		return nil, errors.New("the folder to scan must be an absolute path")
	}
	root := filepath.Clean(r.Root)
	if info, err := os.Stat(root); err != nil || !info.IsDir() {
		return nil, errors.New("the folder to scan is not available")
	}
	n := r.Options.Top
	if n < 1 || n > 500 {
		return nil, errors.New("entries per list must be between 1 and 500")
	}
	ignore, err := fsops.NewMatcher(r.Ignore)
	if err != nil {
		return nil, err
	}
	var files, folders int
	var total int64
	dirSize := map[string]int64{}
	type typeStat struct {
		count int
		size  int64
	}
	types := map[string]*typeStat{}
	var bigFiles minHeap
	err = fsops.Walk(ctx, root, fsops.WalkOptions{Recursive: true, IncludeHidden: r.Options.IncludeHidden, Ignore: ignore,
		OnError: func(p string, e error) { report.FileError(p, "unreadable", e.Error()) }},
		func(path string, info fs.FileInfo) error {
			if info.IsDir() {
				folders++
				return nil
			}
			files++
			total += info.Size()
			ext := strings.ToLower(strings.TrimPrefix(filepath.Ext(path), "."))
			if ext == "" {
				ext = "(none)"
			}
			if types[ext] == nil {
				types[ext] = &typeStat{}
			}
			types[ext].count++
			types[ext].size += info.Size()
			top(&bigFiles, n, entry{path, info.Size()})
			// Add to every ancestor folder up to and including the root.
			for d := filepath.Dir(path); ; d = filepath.Dir(d) {
				dirSize[d] += info.Size()
				if d == root || len(d) <= len(root) {
					break
				}
			}
			if files%1000 == 0 {
				report.Progress(-1, fmt.Sprintf("%d files measured", files))
			}
			return nil
		})
	if err != nil {
		return nil, err
	}
	if r.Options.Summary {
		// Sizes and counts per extension (the largest 500; the rest is left out and the caller can
		// work out the remainder from total_bytes).
		kinds := make([]entry, 0, len(types))
		for k, v := range types {
			kinds = append(kinds, entry{k, v.size})
		}
		sort.Slice(kinds, func(i, j int) bool {
			if kinds[i].size != kinds[j].size {
				return kinds[i].size > kinds[j].size
			}
			return kinds[i].path < kinds[j].path
		})
		if len(kinds) > 500 {
			kinds = kinds[:500]
		}
		byType := map[string]any{}
		for _, k := range kinds {
			byType[k.path] = map[string]any{"size": k.size, "count": types[k.path].count}
		}
		return map[string]any{"total_bytes": total, "files": files, "folders": folders, "by_type": byType}, nil
	}
	var bigDirs minHeap
	for d, s := range dirSize {
		if d != root {
			top(&bigDirs, n, entry{d, s})
		}
	}
	for _, e := range sorted(bigFiles) {
		report.Item(map[string]any{"kind": "file", "path": e.path, "size": e.size, "share": share(e.size, total)})
	}
	for _, e := range sorted(bigDirs) {
		report.Item(map[string]any{"kind": "folder", "path": e.path, "size": e.size, "share": share(e.size, total)})
	}
	var tl []entry
	counts := map[string]int{}
	for k, v := range types {
		tl = append(tl, entry{k, v.size})
		counts[k] = v.count
	}
	sort.Slice(tl, func(i, j int) bool {
		if tl[i].size != tl[j].size {
			return tl[i].size > tl[j].size
		}
		return tl[i].path < tl[j].path
	})
	if len(tl) > n {
		tl = tl[:n]
	}
	for _, e := range tl {
		report.Item(map[string]any{"kind": "type", "path": e.path, "size": e.size, "count": counts[e.path], "share": share(e.size, total)})
	}
	return map[string]any{"total_bytes": total, "files": files, "folders": folders}, nil
}

func share(part, total int64) float64 {
	if total == 0 {
		return 0
	}
	return float64(part) * 100 / float64(total)
}

func main() { sdk.Main("storage-analyzer", "1.0.0", run) }
