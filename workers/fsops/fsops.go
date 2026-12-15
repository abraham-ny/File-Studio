// Package fsops holds the file-system safety code shared by the workers that
// change files: moves that never replace, journals with undo, ignore patterns
// and a bounded walker.
package fsops

import (
	"context"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"syscall"
)

// ErrExists means the destination is already there; nothing was changed.
var ErrExists = errors.New("destination already exists")

// Move renames from to to without ever replacing an existing item. Across
// devices it copies, checks the size, and only then removes the source.
func Move(from, to string) error {
	if _, err := os.Lstat(to); err == nil {
		return ErrExists
	}
	info, err := os.Lstat(from)
	if err != nil {
		return err
	}
	if info.Mode().IsRegular() {
		// A hard link fails if the target exists, so this is atomic and never replaces.
		if err := os.Link(from, to); err == nil {
			if err := os.Remove(from); err != nil {
				_ = os.Remove(to)
				return err
			}
			return nil
		} else if errors.Is(err, fs.ErrExist) {
			return ErrExists
		}
	}
	err = os.Rename(from, to)
	if err == nil {
		return nil
	}
	if !isCrossDevice(err) || !info.Mode().IsRegular() {
		return err
	}
	if err := Copy(from, to); err != nil {
		return err
	}
	return os.Remove(from)
}

func isCrossDevice(err error) bool {
	var link *os.LinkError
	if errors.As(err, &link) {
		return errors.Is(link.Err, syscall.EXDEV) || strings.Contains(link.Err.Error(), "different disk drive")
	}
	return false
}

// Copy copies a regular file to a new name, never replacing, and verifies its size.
func Copy(from, to string) (err error) {
	in, err := os.Open(from)
	if err != nil {
		return err
	}
	defer in.Close()
	info, err := in.Stat()
	if err != nil {
		return err
	}
	out, err := os.OpenFile(to, os.O_WRONLY|os.O_CREATE|os.O_EXCL, info.Mode().Perm())
	if err != nil {
		if errors.Is(err, fs.ErrExist) {
			return ErrExists
		}
		return err
	}
	defer func() {
		if cerr := out.Close(); err == nil {
			err = cerr
		}
		if err != nil {
			_ = os.Remove(to)
		}
	}()
	n, err := io.Copy(out, in)
	if err != nil {
		return err
	}
	if n != info.Size() {
		return fmt.Errorf("copy of %s was incomplete", from)
	}
	if err := out.Sync(); err != nil {
		return err
	}
	_ = os.Chtimes(to, info.ModTime(), info.ModTime())
	return nil
}

// UniqueName returns name, or "stem (2).ext" and so on, that does not exist in dir
// and is not in taken (lower-cased names reserved by the current plan).
func UniqueName(dir, name string, taken map[string]bool) string {
	ext := filepath.Ext(name)
	stem := strings.TrimSuffix(name, ext)
	for i := 1; i < 100000; i++ {
		candidate := name
		if i > 1 {
			candidate = fmt.Sprintf("%s (%d)%s", stem, i, ext)
		}
		if taken[strings.ToLower(filepath.Join(dir, candidate))] {
			continue
		}
		if _, err := os.Lstat(filepath.Join(dir, candidate)); errors.Is(err, fs.ErrNotExist) {
			return candidate
		}
	}
	return name
}

// Common holds the fields the shell adds to every job.
type Common struct {
	Ignore     []string `json:"ignore"`
	JournalDir string   `json:"journal_dir"`
	Journal    string   `json:"journal"`
}

// Matcher decides whether a path is on the ignore list. A pattern with no
// separator is matched against each name; otherwise against the whole path
// (with / separators), and a pattern that is a folder path ignores everything below it.
type Matcher struct{ patterns []string }

func NewMatcher(patterns []string) (*Matcher, error) {
	m := &Matcher{}
	for _, p := range patterns {
		p = strings.TrimSpace(p)
		if p == "" {
			continue
		}
		// A malformed pattern ignores nothing; it must never stop a job.
		if _, err := filepath.Match(strings.ToLower(filepath.ToSlash(p)), "x"); err != nil {
			continue
		}
		m.patterns = append(m.patterns, strings.ToLower(filepath.ToSlash(p)))
	}
	return m, nil
}

func (m *Matcher) Ignored(path string) bool {
	if m == nil {
		return false
	}
	full := strings.ToLower(filepath.ToSlash(path))
	name := full[strings.LastIndex(full, "/")+1:]
	for _, p := range m.patterns {
		if !strings.Contains(p, "/") {
			if ok, _ := filepath.Match(p, name); ok {
				return true
			}
			continue
		}
		if ok, _ := filepath.Match(p, full); ok || full == strings.TrimSuffix(p, "/") ||
			strings.HasPrefix(full, strings.TrimSuffix(p, "/")+"/") {
			return true
		}
	}
	return false
}

// WalkOptions controls Walk.
type WalkOptions struct {
	Recursive     bool
	IncludeHidden bool
	Ignore        *Matcher
	// SkipDir, if set, prunes a directory.
	SkipDir func(path string) bool
	// OnError receives unreadable directories and entries; the walk carries on.
	OnError func(path string, err error)
}

const maxDepth = 900

// Walk calls fn for every regular file and directory below root (not root
// itself). Symbolic links are never followed or reported.
func Walk(ctx context.Context, root string, o WalkOptions, fn func(path string, info fs.FileInfo) error) error {
	return walk(ctx, root, o, fn, 0)
}

func walk(ctx context.Context, dir string, o WalkOptions, fn func(string, fs.FileInfo) error, depth int) error {
	if depth > maxDepth {
		return fmt.Errorf("folders are nested more than %d deep at %s", maxDepth, dir)
	}
	entries, err := os.ReadDir(dir)
	if err != nil && o.OnError != nil {
		o.OnError(dir, err)
	}
	for _, e := range entries {
		if err := ctx.Err(); err != nil {
			return err
		}
		path := filepath.Join(dir, e.Name())
		if !o.IncludeHidden && Hidden(path, e.Name()) || o.Ignore.Ignored(path) {
			continue
		}
		info, err := e.Info()
		if err != nil {
			if o.OnError != nil {
				o.OnError(path, err)
			}
			continue
		}
		switch {
		case info.Mode()&(fs.ModeSymlink|fs.ModeIrregular) != 0:
			continue
		case info.IsDir():
			if o.SkipDir != nil && o.SkipDir(path) {
				continue
			}
			if err := fn(path, info); err != nil {
				return err
			}
			if o.Recursive {
				if err := walk(ctx, path, o, fn, depth+1); err != nil {
					return err
				}
			}
		case info.Mode().IsRegular():
			if err := fn(path, info); err != nil {
				return err
			}
		}
	}
	return nil
}

// IsTemporary reports names of partial downloads and editor leftovers.
func IsTemporary(name string) bool {
	lower := strings.ToLower(name)
	for _, suffix := range []string{".tmp", ".part", ".crdownload", ".download", ".partial", "~"} {
		if strings.HasSuffix(lower, suffix) {
			return true
		}
	}
	return strings.HasPrefix(lower, "~$") || strings.HasPrefix(lower, ".filestudio-")
}
