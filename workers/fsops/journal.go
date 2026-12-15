package fsops

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"time"

	"github.com/abraham-ny/File-Studio/workers/sdk"
)

// Op is one change that can be reversed.
type Op struct {
	Kind string `json:"kind"` // "move" or "copy"
	From string `json:"from"`
	To   string `json:"to"`
	Size int64  `json:"size"`
	// Group orders dependent changes (a folder renamed after its contents).
	Group int `json:"group,omitempty"`
}

type Journal struct {
	Version int       `json:"version"`
	Module  string    `json:"module"`
	Created time.Time `json:"created"`
	Ops     []Op      `json:"ops"`
}

// WriteJournal saves ops and returns the file name, or "" when there is nothing to undo.
func WriteJournal(dir, module string, ops []Op) (string, error) {
	if len(ops) == 0 || dir == "" {
		return "", nil
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return "", err
	}
	data, err := json.Marshal(Journal{Version: 1, Module: module, Created: time.Now().UTC(), Ops: ops})
	if err != nil {
		return "", err
	}
	name := filepath.Join(dir, fmt.Sprintf("%s-%s.json", module, time.Now().UTC().Format("20060102-150405.000")))
	tmp := name + ".tmp"
	if err := os.WriteFile(tmp, data, 0o600); err != nil {
		return "", err
	}
	return name, os.Rename(tmp, name)
}

// Undo reverses a journal in two phases, so swaps and chains of renames work:
// everything moves aside first, then into its original place. Items that changed
// since (size differs for a copy, original place taken) are left alone and reported.
func Undo(ctx context.Context, report *sdk.Reporter, path string) (map[string]any, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, fmt.Errorf("cannot read the undo record: %w", err)
	}
	var j Journal
	if err := json.Unmarshal(data, &j); err != nil || j.Version != 1 {
		return nil, errors.New("the undo record is not valid")
	}
	type aside struct {
		op  Op
		tmp string
	}
	restored, skipped := 0, 0
	skip := func(op Op, why string) {
		skipped++
		report.FileError(op.To, "undo-skipped", why)
	}
	// Operations of one group were done together (swaps work inside a group);
	// groups are undone last to first, so nested renames see valid paths.
	end := len(j.Ops)
	for end > 0 {
		start := end - 1
		for start > 0 && j.Ops[start-1].Group == j.Ops[end-1].Group {
			start--
		}
		run := j.Ops[start:end]
		end = start
		var moved []aside
		for ri := len(run) - 1; ri >= 0; ri-- {
			i := ri
			if err := ctx.Err(); err != nil {
				return nil, err
			}
			op := run[ri]
			info, err := os.Lstat(op.To)
			if err != nil {
				skip(op, "it is no longer there")
				continue
			}
			if op.Kind == "copy" {
				if info.Size() != op.Size {
					skip(op, "the copy was changed since")
					continue
				}
				if err := os.Remove(op.To); err != nil {
					skip(op, err.Error())
					continue
				}
				restored++
				continue
			}
			// A leftover name from an earlier, interrupted undo must never be replaced.
			tmp := filepath.Join(filepath.Dir(op.To), UniqueName(filepath.Dir(op.To), fmt.Sprintf(".filestudio-undo-%d", i), nil))
			if err := Move(op.To, tmp); err != nil {
				skip(op, err.Error())
				continue
			}
			moved = append(moved, aside{op, tmp})
		}
		for _, a := range moved {
			err := os.MkdirAll(filepath.Dir(a.op.From), 0o755)
			if err == nil {
				err = Move(a.tmp, a.op.From)
				if err == nil {
					restored++
					continue
				}
			}
			skipped++
			report.FileError(a.op.From, "undo-skipped", "the original place is taken or unavailable: "+err.Error())
			// Put it back where it was so nothing is lost.
			if err := Move(a.tmp, a.op.To); err != nil {
				report.FileError(a.tmp, "undo-failed", "could not put the file back; it is at "+a.tmp)
			}
		}
	}
	if _, err := os.Lstat(path); err == nil && skipped == 0 {
		_ = os.Rename(path, path+".undone")
	}
	return map[string]any{"restored": restored, "skipped": skipped}, nil
}

// TryUndo handles {"journal": "...", "options": {"action": "undo"}} for any worker.
func TryUndo(ctx context.Context, report *sdk.Reporter, raw json.RawMessage) (map[string]any, bool, error) {
	var p struct {
		Common
		Options struct {
			Action string `json:"action"`
		} `json:"options"`
	}
	if err := json.Unmarshal(raw, &p); err != nil || p.Options.Action != "undo" {
		return nil, false, nil
	}
	if p.Journal == "" {
		return nil, true, errors.New("no undo record was given")
	}
	summary, err := Undo(ctx, report, p.Journal)
	return summary, true, err
}

// ErrOrNotExist is a small helper for tests and callers.
func ErrOrNotExist(path string) bool {
	_, err := os.Lstat(path)
	return errors.Is(err, fs.ErrNotExist)
}
