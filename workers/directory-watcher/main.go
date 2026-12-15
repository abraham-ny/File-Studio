// Watches folders by comparing snapshots. It is read-only and keeps running until it is cancelled.
//
// Polling is used on purpose: it behaves the same on every operating system, needs no
// native code and cannot overflow an event queue. The cost is that a file created and
// deleted between two scans is never seen, and that a rename shows up as one deletion
// plus one creation.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"sort"
	"strings"
	"time"

	"github.com/abraham-ny/File-Studio/workers/fsops"
	"github.com/abraham-ny/File-Studio/workers/sdk"
)

type watchEntry struct {
	ID        string `json:"id"`
	Path      string `json:"path"`
	Recursive bool   `json:"recursive"`
}

type request struct {
	fsops.Common
	Entries []watchEntry `json:"entries"`
	Options struct {
		IntervalSeconds float64  `json:"interval_seconds"`
		LargeMB         float64  `json:"large_mb"`
		BulkThreshold   int      `json:"bulk_threshold"`
		MaxEntries      int      `json:"max_entries"`
		Sensitive       []string `json:"sensitive"`
	} `json:"options"`
}

var defaultSensitive = []string{".env", ".env.*", "id_rsa*", "id_ed25519*", "id_ecdsa*", "*.pem", "*.key", "*.pfx", "*.p12", "*.kdbx",
	"wallet.dat", "*.keystore", "credentials*", "*password*", "*.ppk", "authorized_keys", "known_hosts"}

type snap struct {
	size int64
	mod  int64
	dir  bool
}

type event struct {
	Entry string
	Path  string
	Kind  string // created, modified, deleted
	Size  int64
	Dir   bool
}

type watcher struct {
	ctx        context.Context
	entry      watchEntry
	ignore     *fsops.Matcher
	maxEntries int
	last       map[string]snap
	missing    bool
	truncated  bool
	report     *sdk.Reporter
}

func (w *watcher) scan() (map[string]snap, error) {
	root := filepath.Clean(w.entry.Path)
	if info, err := os.Stat(root); err != nil || !info.IsDir() {
		return nil, errors.New("folder not available")
	}
	cur := map[string]snap{}
	var unreadable []string
	err := fsops.Walk(w.ctx, root, fsops.WalkOptions{Recursive: w.entry.Recursive, IncludeHidden: true, Ignore: w.ignore,
		OnError: func(p string, _ error) { unreadable = append(unreadable, p) }},
		func(p string, info fs.FileInfo) error {
			if fsops.IsTemporary(info.Name()) {
				return nil
			}
			if len(cur) >= w.maxEntries {
				if !w.truncated {
					w.truncated = true
					w.report.Warning(fmt.Sprintf("%s has more than %d items; the rest are not watched", w.entry.Path, w.maxEntries))
				}
				return nil
			}
			cur[p] = snap{info.Size(), info.ModTime().UnixNano(), info.IsDir()}
			return nil
		})
	// What could not be read this time is assumed unchanged, so a folder that is
	// briefly (or permanently) unreadable never looks like a mass deletion.
	for _, bad := range unreadable {
		prefix := bad + string(filepath.Separator)
		for p, v := range w.last {
			if _, seen := cur[p]; !seen && (p == bad || strings.HasPrefix(p, prefix)) {
				cur[p] = v
			}
		}
	}
	return cur, err
}

// diff lists what changed between two snapshots, in a stable order.
func diff(entry string, before, after map[string]snap) []event {
	var out []event
	for p, s := range after {
		old, ok := before[p]
		switch {
		case !ok:
			out = append(out, event{entry, p, "created", s.size, s.dir})
		case !s.dir && (old.size != s.size || old.mod != s.mod):
			out = append(out, event{entry, p, "modified", s.size, false})
		}
	}
	for p, s := range before {
		if _, ok := after[p]; !ok {
			out = append(out, event{entry, p, "deleted", s.size, s.dir})
		}
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].Path != out[j].Path {
			return out[i].Path < out[j].Path
		}
		return out[i].Kind < out[j].Kind
	})
	return out
}

func isSensitive(name string, patterns []string) bool {
	name = strings.ToLower(name)
	for _, p := range patterns {
		if ok, _ := path.Match(strings.ToLower(p), name); ok {
			return true
		}
	}
	return false
}

func flags(e event, largeBytes int64, patterns []string) []string {
	var f []string
	if !e.Dir && e.Kind != "deleted" && largeBytes > 0 && e.Size >= largeBytes {
		f = append(f, "large")
	}
	if !e.Dir && isSensitive(filepath.Base(e.Path), patterns) {
		f = append(f, "sensitive")
	}
	return f
}

func run(ctx context.Context, report *sdk.Reporter, raw json.RawMessage) (map[string]any, error) {
	r := &request{}
	if err := json.Unmarshal(raw, r); err != nil {
		return nil, fmt.Errorf("invalid parameters: %w", err)
	}
	o := &r.Options
	if o.IntervalSeconds <= 0 {
		o.IntervalSeconds = 5
	}
	if o.IntervalSeconds < 0.05 || o.IntervalSeconds > 3600 {
		return nil, errors.New("interval is out of range")
	}
	if o.BulkThreshold <= 0 {
		o.BulkThreshold = 50
	}
	if o.MaxEntries <= 0 {
		o.MaxEntries = 300000
	}
	if o.Sensitive == nil {
		o.Sensitive = defaultSensitive
	}
	for _, p := range o.Sensitive {
		if _, err := path.Match(p, "x"); err != nil {
			return nil, fmt.Errorf("bad sensitive pattern %q", p)
		}
	}
	ignore, err := fsops.NewMatcher(r.Ignore)
	if err != nil {
		return nil, err
	}
	var watchers []*watcher
	seen := map[string]bool{}
	for _, e := range r.Entries {
		if e.ID == "" || !filepath.IsAbs(e.Path) || seen[e.ID] {
			return nil, errors.New("every watched folder needs a unique id and an absolute path")
		}
		seen[e.ID] = true
		watchers = append(watchers, &watcher{ctx: ctx, entry: e, ignore: ignore, maxEntries: o.MaxEntries, report: report})
	}
	if len(watchers) == 0 {
		return nil, errors.New("nothing to watch")
	}
	largeBytes := int64(o.LargeMB * 1024 * 1024)
	total := 0

	cycle := func(first bool) {
		for _, w := range watchers {
			cur, err := w.scan()
			if ctx.Err() != nil {
				return
			}
			if err != nil {
				if !w.missing {
					w.missing = true
					report.Item(map[string]any{"entry": w.entry.ID, "path": w.entry.Path, "event": "folder_missing", "flags": []string{"sensitive"}})
					report.Warning(w.entry.Path + " is not available")
				}
				continue
			}
			if w.missing || first {
				if w.missing {
					report.Item(map[string]any{"entry": w.entry.ID, "path": w.entry.Path, "event": "folder_back", "flags": []string{}})
				}
				// First look, or the folder came back: take a new baseline instead of
				// announcing every file in it.
				w.missing, w.last = false, cur
				if first {
					report.Message(fmt.Sprintf("Watching %s (%d items)", w.entry.Path, len(cur)))
				}
				continue
			}
			events := diff(w.entry.ID, w.last, cur)
			w.last = cur
			bulk := len(events) > o.BulkThreshold
			for _, e := range events {
				f := flags(e, largeBytes, o.Sensitive)
				if bulk && len(f) == 0 {
					continue
				}
				total++
				if f == nil {
					f = []string{}
				}
				report.Item(map[string]any{"entry": e.Entry, "path": e.Path, "event": e.Kind, "size": e.Size, "folder": e.Dir, "flags": f})
			}
			if bulk {
				total++
				report.Item(map[string]any{"entry": w.entry.ID, "path": w.entry.Path, "event": "bulk", "count": len(events), "flags": []string{"bulk"}})
			}
		}
	}
	cycle(true)
	ticker := time.NewTicker(time.Duration(o.IntervalSeconds * float64(time.Second)))
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return map[string]any{"events": total}, ctx.Err()
		case <-ticker.C:
			cycle(false)
		}
	}
}

func main() { sdk.Main("directory-watcher", "1.0.0", run) }
