// Finds identical files by size, then a hash of the start, then a hash of everything.
package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"

	"github.com/abraham-ny/File-Studio/workers/fsops"
	"github.com/abraham-ny/File-Studio/workers/sdk"
)

type request struct {
	fsops.Common
	Root          string `json:"root"`
	QuarantineDir string `json:"quarantine_dir"`
	Options       struct {
		Action        string  `json:"action"`
		Keep          string  `json:"keep"`
		MinKB         float64 `json:"min_kb"`
		Recursive     bool    `json:"recursive"`
		IncludeHidden bool    `json:"include_hidden"`
	} `json:"options"`
}

type file struct {
	path string
	info fs.FileInfo
}

const headSize = 64 << 10

func run(ctx context.Context, report *sdk.Reporter, raw json.RawMessage) (map[string]any, error) {
	if summary, handled, err := fsops.TryUndo(ctx, report, raw); handled {
		return summary, err
	}
	r := &request{}
	if err := json.Unmarshal(raw, r); err != nil {
		return nil, fmt.Errorf("invalid parameters: %w", err)
	}
	o := &r.Options
	if !filepath.IsAbs(r.Root) {
		return nil, errors.New("the folder to scan must be an absolute path")
	}
	if info, err := os.Stat(r.Root); err != nil || !info.IsDir() {
		return nil, errors.New("the folder to scan is not available")
	}
	if o.Action != "report" && o.Action != "quarantine" || !map[string]bool{"oldest": true, "newest": true, "shortest": true, "first": true}[o.Keep] {
		return nil, errors.New("unknown option value")
	}
	if o.Action == "quarantine" && !filepath.IsAbs(r.QuarantineDir) {
		return nil, errors.New("no quarantine folder was provided")
	}
	ignore, err := fsops.NewMatcher(r.Ignore)
	if err != nil {
		return nil, err
	}

	minBytes := int64(o.MinKB * 1024)
	bySize := map[int64][]file{}
	scanned := 0
	err = fsops.Walk(ctx, filepath.Clean(r.Root), fsops.WalkOptions{Recursive: o.Recursive, IncludeHidden: o.IncludeHidden, Ignore: ignore,
		SkipDir: func(p string) bool {
			q := filepath.Clean(r.QuarantineDir)
			return o.Action == "quarantine" && (p == q || strings.HasPrefix(p, q+string(filepath.Separator)))
		},
		OnError: func(p string, e error) { report.FileError(p, "unreadable", e.Error()) }},
		func(path string, info fs.FileInfo) error {
			if info.IsDir() || info.Size() < minBytes || info.Size() == 0 {
				return nil
			}
			scanned++
			if scanned%500 == 0 {
				report.Progress(-1, fmt.Sprintf("%d files listed", scanned))
			}
			// The same file reached by two hard links is not a duplicate.
			for _, other := range bySize[info.Size()] {
				if os.SameFile(other.info, info) {
					return nil
				}
			}
			bySize[info.Size()] = append(bySize[info.Size()], file{path, info})
			return nil
		})
	if err != nil {
		return nil, err
	}

	var candidates []file
	for _, group := range bySize {
		if len(group) > 1 {
			candidates = append(candidates, group...)
		}
	}
	var total int64
	for _, c := range candidates {
		total += c.info.Size()
	}
	var groups [][]file
	var hashed int64
	progress := func(n int64) {
		hashed += n
	}
	for _, sizeGroup := range groupBySize(bySize) {
		heads, err := splitByHash(ctx, report, sizeGroup, headSize, progress, total)
		if err != nil {
			return nil, err
		}
		for _, head := range heads {
			full, err := splitByHash(ctx, report, head, -1, progress, total)
			if err != nil {
				return nil, err
			}
			groups = append(groups, full...)
		}
	}
	for _, g := range groups {
		sort.Slice(g, func(i, j int) bool { return g[i].path < g[j].path })
	}
	sort.Slice(groups, func(i, j int) bool {
		if si, sj := groups[i][0].info.Size(), groups[j][0].info.Size(); si != sj {
			return si > sj
		}
		return groups[i][0].path < groups[j][0].path
	})

	var reclaimable int64
	extra := 0
	var ops []fsops.Op
	moved, failed := 0, 0
	stamp := time.Now().UTC().Format("20060102-150405")
	for gi, g := range groups {
		keeper := chooseKeeper(g, o.Keep)
		for _, f := range g {
			status := "duplicate"
			if f.path == keeper.path {
				status = "keep"
			} else {
				extra++
				reclaimable += f.info.Size()
			}
			if status == "duplicate" && o.Action == "quarantine" {
				if err := ctx.Err(); err != nil {
					_, _ = fsops.WriteJournal(r.JournalDir, "duplicate-finder", ops)
					return nil, err
				}
				dest, err := quarantine(r.QuarantineDir, stamp, gi+1, f, keeper)
				if err != nil {
					failed++
					status = "failed: " + err.Error()
				} else {
					moved++
					ops = append(ops, fsops.Op{Kind: "move", From: f.path, To: dest})
					status = "quarantined"
				}
			}
			report.Item(map[string]any{"group": gi + 1, "path": f.path, "size": f.info.Size(), "status": status})
		}
	}
	summary := map[string]any{"files_checked": scanned, "groups": len(groups), "extra_copies": extra, "reclaimable_bytes": reclaimable}
	if o.Action == "quarantine" {
		summary["quarantined"], summary["failed"] = moved, failed
		journal, err := fsops.WriteJournal(r.JournalDir, "duplicate-finder", ops)
		if err != nil {
			report.Warning("files were quarantined but the undo record could not be saved: " + err.Error())
		}
		if journal != "" {
			summary["undo_journal"] = journal
		}
	}
	return summary, nil
}

func groupBySize(m map[int64][]file) [][]file {
	var out [][]file
	for _, g := range m {
		if len(g) > 1 {
			out = append(out, g)
		}
	}
	return out
}

func chooseKeeper(g []file, rule string) file {
	best := g[0]
	for _, f := range g[1:] {
		better := false
		switch rule {
		case "oldest":
			better = f.info.ModTime().Before(best.info.ModTime())
		case "newest":
			better = f.info.ModTime().After(best.info.ModTime())
		case "shortest":
			better = len(f.path) < len(best.path)
		case "first":
			better = f.path < best.path
		}
		// Ties are broken by path so the choice does not depend on scan order.
		if better || (!(best.info.ModTime().Before(f.info.ModTime()) || f.info.ModTime().Before(best.info.ModTime())) && rule != "shortest" && rule != "first" && f.path < best.path) {
			best = f
		}
	}
	return best
}

// splitByHash groups files whose first limit bytes (all bytes if limit < 0) match.
func splitByHash(ctx context.Context, report *sdk.Reporter, files []file, limit int64, progress func(int64), total int64) ([][]file, error) {
	buckets := map[string][]file{}
	for _, f := range files {
		sum, err := hashFile(ctx, f.path, limit, progress)
		if err != nil {
			if ctx.Err() != nil {
				return nil, ctx.Err()
			}
			report.FileError(f.path, "unreadable", err.Error())
			continue
		}
		buckets[sum] = append(buckets[sum], f)
	}
	var out [][]file
	for _, b := range buckets {
		if len(b) > 1 {
			out = append(out, b)
		}
	}
	return out, nil
}

func hashFile(ctx context.Context, path string, limit int64, progress func(int64)) (string, error) {
	f, err := os.Open(path)
	if err != nil {
		return "", err
	}
	defer f.Close()
	h := sha256.New()
	buf := make([]byte, 1<<20)
	var read int64
	for limit < 0 || read < limit {
		if err := ctx.Err(); err != nil {
			return "", err
		}
		want := int64(len(buf))
		if limit >= 0 && limit-read < want {
			want = limit - read
		}
		n, err := f.Read(buf[:want])
		h.Write(buf[:n])
		read += int64(n)
		progress(int64(n))
		if err == io.EOF {
			break
		}
		if err != nil {
			return "", err
		}
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}

// quarantine moves a duplicate aside, after checking that nothing changed and
// that the copy we keep is still in place.
func quarantine(dir, stamp string, group int, f, keeper file) (string, error) {
	now, err := os.Lstat(f.path)
	if err != nil || now.Size() != f.info.Size() || !now.ModTime().Equal(f.info.ModTime()) {
		return "", errors.New("the file changed during the scan")
	}
	if k, err := os.Lstat(keeper.path); err != nil || k.Size() != keeper.info.Size() || !k.ModTime().Equal(keeper.info.ModTime()) {
		return "", errors.New("the copy to keep is no longer available")
	}
	target := filepath.Join(dir, stamp, fmt.Sprintf("group-%d", group))
	if err := os.MkdirAll(target, 0o700); err != nil {
		return "", err
	}
	name := fsops.UniqueName(target, filepath.Base(f.path), nil)
	dest := filepath.Join(target, name)
	return dest, fsops.Move(f.path, dest)
}

func main() { sdk.Main("duplicate-finder", "1.0.0", run) }
