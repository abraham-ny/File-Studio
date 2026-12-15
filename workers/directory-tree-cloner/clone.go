package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/abraham-ny/File-Studio/workers/sdk"
)

const (
	maxEntries      = 2_000_000
	maxDepth        = 900
	maxFileProblems = 200
)

type options struct {
	OutputDir         string   `json:"output_dir"`
	FileName          string   `json:"file_name"`
	IncludeSize       bool     `json:"include_size"`
	IncludeModified   bool     `json:"include_modified"`
	IncludeHidden     bool     `json:"include_hidden"`
	SkipTemporary     bool     `json:"skip_temporary"`
	SkipLinks         bool     `json:"skip_links"`
	FollowLinks       bool     `json:"follow_links"`
	ExcludeDirs       string   `json:"exclude_dirs"`
	ExcludeExtensions []string `json:"exclude_extensions"`
}

type request struct {
	Root    string  `json:"root"`
	Options options `json:"options"`

	excludedDirs []string
	excludedExt  map[string]bool
}

// parse validates everything; the shell's checks are not trusted.
func parse(raw json.RawMessage) (*request, error) {
	r := &request{}
	if err := json.Unmarshal(raw, r); err != nil {
		return nil, fmt.Errorf("invalid parameters: %w", err)
	}
	if !filepath.IsAbs(r.Root) {
		return nil, errors.New("the folder to scan must be an absolute path")
	}
	r.Root = filepath.Clean(r.Root)
	o := &r.Options
	if o.OutputDir == "" {
		home, err := os.UserHomeDir()
		if err != nil {
			return nil, fmt.Errorf("choose where to save the tree: %w", err)
		}
		o.OutputDir = home
	}
	if !filepath.IsAbs(o.OutputDir) {
		return nil, errors.New("the output folder must be an absolute path")
	}
	if o.FileName != "" && (strings.ContainsAny(o.FileName, `/\`+"\x00") || o.FileName == "." || o.FileName == "..") {
		return nil, errors.New("the file name must not contain path separators")
	}
	for _, pattern := range strings.Split(o.ExcludeDirs, ",") {
		pattern = strings.TrimSpace(pattern)
		if pattern == "" {
			continue
		}
		if _, err := filepath.Match(pattern, "x"); err != nil {
			return nil, fmt.Errorf("invalid folder pattern %q", pattern)
		}
		r.excludedDirs = append(r.excludedDirs, pattern)
	}
	r.excludedExt = map[string]bool{}
	for _, ext := range o.ExcludeExtensions {
		r.excludedExt[strings.ToLower(strings.TrimLeft(ext, "*."))] = true
	}
	return r, nil
}

type scanner struct {
	ctx    context.Context
	report *sdk.Reporter
	req    *request
	out    *bufio.Writer

	// The file being written must not list itself.
	outputDir os.FileInfo
	tempName  string

	entries, folders, files, links, skipped, problems, badNames int
	lastProgress                                                time.Time
}

func clone(ctx context.Context, report *sdk.Reporter, req *request) (map[string]any, error) {
	rootInfo, err := os.Stat(req.Root)
	if err != nil {
		return nil, fmt.Errorf("cannot read the folder: %w", err)
	}
	if !rootInfo.IsDir() {
		return nil, errors.New("the path to scan is not a folder")
	}
	outputInfo, err := os.Stat(req.Options.OutputDir)
	if err != nil || !outputInfo.IsDir() {
		return nil, fmt.Errorf("the output folder %s is not available", req.Options.OutputDir)
	}
	temp, err := os.CreateTemp(req.Options.OutputDir, ".filestudio-tree-*.tmp")
	if err != nil {
		return nil, fmt.Errorf("cannot write to the output folder: %w", err)
	}
	// After a successful publish the temporary name no longer matters.
	defer func() {
		_ = temp.Close()
		_ = os.Remove(temp.Name())
	}()

	s := &scanner{ctx: ctx, report: report, req: req, out: bufio.NewWriterSize(temp, 1<<16),
		outputDir: outputInfo, tempName: filepath.Base(temp.Name())}
	if err := s.directory(req.Root, rootName(req.Root), rootInfo, []os.FileInfo{rootInfo}, true); err != nil {
		return nil, err
	}
	if err := s.out.Flush(); err != nil {
		return nil, fmt.Errorf("writing the tree failed: %w", err)
	}
	if err := temp.Chmod(0o644); err != nil && !errors.Is(err, errors.ErrUnsupported) {
		report.Warning("could not set file permissions: " + err.Error())
	}
	if err := temp.Sync(); err != nil {
		return nil, fmt.Errorf("writing the tree failed: %w", err)
	}
	size, err := temp.Seek(0, io.SeekCurrent)
	if err != nil {
		return nil, err
	}
	if err := temp.Close(); err != nil {
		return nil, fmt.Errorf("writing the tree failed: %w", err)
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	final, err := publish(temp.Name(), req.Options.OutputDir, fileName(req, time.Now()))
	if err != nil {
		return nil, err
	}
	if s.badNames > 0 {
		report.Warning(fmt.Sprintf("%d names are not valid UTF-8 and were altered in the tree", s.badNames))
	}
	if s.problems > maxFileProblems {
		report.Warning(fmt.Sprintf("%d further unreadable items are not listed", s.problems-maxFileProblems))
	}
	return map[string]any{"output_file": final, "folders": s.folders, "files": s.files, "links": s.links,
		"excluded": s.skipped, "unreadable": s.problems, "tree_bytes": size}, nil
}

func (s *scanner) directory(path, name string, info os.FileInfo, ancestors []os.FileInfo, root bool) error {
	if len(ancestors) > maxDepth {
		return fmt.Errorf("folders are nested more than %d deep at %s", maxDepth, path)
	}
	entries, readErr := os.ReadDir(path)
	if root && readErr != nil && len(entries) == 0 {
		return fmt.Errorf("cannot read the folder: %w", readErr)
	}
	s.folders++
	s.open(name, "directory")
	if root {
		s.out.WriteString(`,"format_version":1`)
	}
	s.metadata(info, false)
	if readErr != nil {
		s.problem(path, readErr)
		s.field("error", reason(readErr))
	}
	s.out.WriteString(`,"children":[`)
	isOutput := os.SameFile(info, s.outputDir)
	first := true
	for _, entry := range entries {
		if err := s.ctx.Err(); err != nil {
			return err
		}
		child := entry.Name()
		if isOutput && child == s.tempName {
			continue
		}
		if err := s.entry(filepath.Join(path, child), child, entry, ancestors, &first); err != nil {
			return err
		}
	}
	// bufio keeps the first write error; stop early if the disk is full.
	_, err := s.out.WriteString("]}")
	return err
}

func (s *scanner) entry(path, name string, entry fs.DirEntry, ancestors []os.FileInfo, first *bool) error {
	o := &s.req.Options
	if !o.IncludeHidden && hidden(path, name) {
		s.skipped++
		return nil
	}
	info, err := entry.Info()
	if err != nil {
		s.problem(path, err)
		return nil
	}
	isLink := info.Mode()&(fs.ModeSymlink|fs.ModeIrregular) != 0 // irregular covers Windows junctions
	linkError := ""
	if isLink {
		if o.SkipLinks {
			s.skipped++
			return nil
		}
		if o.FollowLinks {
			target, err := os.Stat(path)
			switch {
			case err != nil:
				linkError = "broken link"
			case target.IsDir() && contains(ancestors, target):
				linkError = "link loops back to a parent folder"
			default:
				info, isLink = target, false
			}
		}
	}
	if !isLink && info.IsDir() {
		if s.excludedDir(name) {
			s.skipped++
			return nil
		}
	} else if s.excludedFile(name) {
		s.skipped++
		return nil
	}
	s.entries++
	if s.entries > maxEntries {
		return fmt.Errorf("more than %d entries; scan a smaller folder", maxEntries)
	}
	s.progress()
	if !utf8.ValidString(name) {
		s.badNames++
	}
	if !*first {
		s.out.WriteByte(',')
	}
	*first = false

	switch {
	case isLink:
		s.links++
		s.open(name, "symlink")
		if linkError != "" {
			s.field("error", linkError)
		}
		s.out.WriteByte('}')
	case info.IsDir():
		return s.directory(path, name, info, append(ancestors, info), false)
	default:
		kind := "file"
		if !info.Mode().IsRegular() {
			kind = "other"
		}
		s.files++
		s.open(name, kind)
		s.metadata(info, true)
		s.out.WriteByte('}')
	}
	return nil
}

func (s *scanner) open(name, kind string) {
	s.out.WriteString(`{"name":`)
	s.out.Write(quote(name))
	s.out.WriteString(`,"type":"` + kind + `"`)
}

func (s *scanner) field(key, value string) {
	s.out.WriteString(`,"` + key + `":`)
	s.out.Write(quote(value))
}

func (s *scanner) metadata(info os.FileInfo, withSize bool) {
	if withSize && s.req.Options.IncludeSize {
		s.out.WriteString(`,"size":` + strconv.FormatInt(info.Size(), 10))
	}
	if s.req.Options.IncludeModified && info.ModTime().Unix() >= 0 {
		s.out.WriteString(`,"modified":` + strconv.FormatInt(info.ModTime().Unix(), 10))
	}
}

func (s *scanner) excludedDir(name string) bool {
	for _, pattern := range s.req.excludedDirs {
		if ok, _ := filepath.Match(pattern, name); ok {
			return true
		}
	}
	return false
}

func (s *scanner) excludedFile(name string) bool {
	lower := strings.ToLower(name)
	if s.req.excludedExt[strings.TrimPrefix(filepath.Ext(lower), ".")] && filepath.Ext(lower) != "" {
		return true
	}
	if !s.req.Options.SkipTemporary {
		return false
	}
	return strings.HasPrefix(lower, "~$") || strings.HasSuffix(lower, "~") || strings.HasSuffix(lower, ".tmp") ||
		strings.HasSuffix(lower, ".part") || strings.HasSuffix(lower, ".crdownload")
}

func (s *scanner) problem(path string, err error) {
	s.problems++
	if s.problems <= maxFileProblems {
		s.report.FileError(path, "unreadable", reason(err))
	}
}

func (s *scanner) progress() {
	if time.Since(s.lastProgress) >= 200*time.Millisecond {
		s.lastProgress = time.Now()
		s.report.Progress(-1, fmt.Sprintf("%d entries scanned", s.entries))
	}
}

func reason(err error) string {
	switch {
	case errors.Is(err, fs.ErrPermission):
		return "permission denied"
	case errors.Is(err, fs.ErrNotExist):
		return "disappeared during the scan"
	default:
		return err.Error()
	}
}

func contains(list []os.FileInfo, info os.FileInfo) bool {
	for _, item := range list {
		if os.SameFile(item, info) {
			return true
		}
	}
	return false
}

func quote(text string) []byte {
	var buffer bytes.Buffer
	encoder := json.NewEncoder(&buffer)
	encoder.SetEscapeHTML(false)
	_ = encoder.Encode(text) // encoding a string cannot fail
	return bytes.TrimSuffix(buffer.Bytes(), []byte("\n"))
}

// rootName is the folder's own name, or the whole path for a drive or file system root.
func rootName(root string) string {
	name := filepath.Base(root)
	if name == string(filepath.Separator) || name == "." || name == filepath.VolumeName(root) {
		return root
	}
	return name
}

func fileName(req *request, now time.Time) string {
	name := strings.TrimSpace(req.Options.FileName)
	if name == "" {
		base := filepath.Base(req.Root)
		if base == string(filepath.Separator) || base == "." {
			base = "drive"
		}
		name = base + "-tree-" + now.Format("20060102-150405")
	}
	if !strings.EqualFold(filepath.Ext(name), ".json") {
		name += ".json"
	}
	return name
}

// publish gives the finished file its name without ever replacing another file.
func publish(temp, dir, name string) (string, error) {
	extension := filepath.Ext(name)
	stem := strings.TrimSuffix(name, extension)
	for i := 1; i <= 1000; i++ {
		candidate := name
		if i > 1 {
			candidate = fmt.Sprintf("%s (%d)%s", stem, i, extension)
		}
		target := filepath.Join(dir, candidate)
		err := os.Link(temp, target)
		if err == nil {
			return target, nil
		}
		if errors.Is(err, fs.ErrExist) {
			continue
		}
		// No hard links here (FAT, some network shares).
		if _, statErr := os.Lstat(target); statErr == nil {
			continue
		} else if !errors.Is(statErr, fs.ErrNotExist) {
			return "", statErr
		}
		if err := os.Rename(temp, target); err != nil {
			return "", fmt.Errorf("saving %s failed: %w", target, err)
		}
		return target, nil
	}
	return "", fmt.Errorf("too many files are already named %s", name)
}
