package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/abraham-ny/File-Studio/workers/fsops"
	"github.com/abraham-ny/File-Studio/workers/sdk"
)

type request struct {
	fsops.Common
	Inputs  []string `json:"inputs"`
	Options struct {
		Action         string   `json:"action"`
		Mode           string   `json:"mode"`
		Find           string   `json:"find"`
		Replacement    string   `json:"replacement"`
		UseRegex       bool     `json:"use_regex"`
		MatchCase      bool     `json:"match_case"`
		LetterCase     string   `json:"letter_case"`
		Prefix         string   `json:"prefix"`
		Suffix         string   `json:"suffix"`
		NumberStart    int      `json:"number_start"`
		NumberPad      int      `json:"number_pad"`
		NumberKeep     bool     `json:"number_keep"`
		RemoveChars    string   `json:"remove_chars"`
		NewExtension   string   `json:"new_extension"`
		IncludeFolders bool     `json:"include_folders"`
		Recursive      bool     `json:"recursive"`
		IncludeHidden  bool     `json:"include_hidden"`
		OnlyTypes      []string `json:"only_types"`
		MinMB          float64  `json:"min_mb"`
		ModifiedDays   int      `json:"modified_days"`
	} `json:"options"`

	re      *regexp.Regexp
	ignore  *fsops.Matcher
	typeSet map[string]bool
}

func parse(raw json.RawMessage) (*request, error) {
	r := &request{}
	if err := json.Unmarshal(raw, r); err != nil {
		return nil, fmt.Errorf("invalid parameters: %w", err)
	}
	o := &r.Options
	if len(r.Inputs) == 0 {
		return nil, errors.New("add at least one file or folder")
	}
	for _, in := range r.Inputs {
		if !filepath.IsAbs(in) {
			return nil, errors.New("paths must be absolute")
		}
	}
	if o.Action != "preview" && o.Action != "apply" {
		return nil, fmt.Errorf("unknown action %q", o.Action)
	}
	switch o.Mode {
	case "replace":
		if o.Find == "" {
			return nil, errors.New("enter the text to find")
		}
		pattern := o.Find
		if !o.UseRegex {
			pattern = regexp.QuoteMeta(pattern)
		}
		if !o.MatchCase {
			pattern = "(?i)" + pattern
		}
		re, err := regexp.Compile(pattern)
		if err != nil {
			return nil, fmt.Errorf("the regular expression is not valid: %w", err)
		}
		r.re = re
	case "case":
		if !map[string]bool{"lower": true, "upper": true, "title": true, "sentence": true}[o.LetterCase] {
			return nil, errors.New("unknown letter case")
		}
	case "affix":
		if o.Prefix == "" && o.Suffix == "" {
			return nil, errors.New("enter a prefix or a suffix")
		}
	case "number":
		if o.NumberPad < 1 || o.NumberPad > 10 || o.NumberStart < 0 {
			return nil, errors.New("numbering is out of range")
		}
	case "remove":
		if o.RemoveChars == "" {
			return nil, errors.New("enter the characters to remove")
		}
	case "extension":
		o.NewExtension = strings.TrimLeft(o.NewExtension, ".")
		if strings.ContainsAny(o.NewExtension, `/\`) {
			return nil, errors.New("the extension must not contain separators")
		}
	default:
		return nil, fmt.Errorf("unknown mode %q", o.Mode)
	}
	var err error
	if r.ignore, err = fsops.NewMatcher(r.Ignore); err != nil {
		return nil, err
	}
	r.typeSet = map[string]bool{}
	for _, t := range o.OnlyTypes {
		r.typeSet[strings.ToLower(strings.TrimLeft(t, "*."))] = true
	}
	return r, nil
}

type item struct {
	dir, old, new string
	isDir         bool
	problem       string
}

func (i *item) src() string { return filepath.Join(i.dir, i.old) }
func (i *item) dst() string { return filepath.Join(i.dir, i.new) }

// collect lists what the options select, in a stable order.
func collect(ctx context.Context, report *sdk.Reporter, r *request) ([]*item, error) {
	var items []*item
	seen := map[string]bool{}
	add := func(path string, info fs.FileInfo) {
		key := strings.ToLower(path)
		if seen[key] || !r.selected(path, info) {
			return
		}
		seen[key] = true
		items = append(items, &item{dir: filepath.Dir(path), old: info.Name(), isDir: info.IsDir()})
	}
	for _, input := range r.Inputs {
		input = filepath.Clean(input)
		info, err := os.Lstat(input)
		if err != nil {
			report.FileError(input, "unreadable", err.Error())
			continue
		}
		if !info.IsDir() {
			add(input, info)
			continue
		}
		err = fsops.Walk(ctx, input, fsops.WalkOptions{Recursive: r.Options.Recursive, IncludeHidden: r.Options.IncludeHidden,
			Ignore: r.ignore, OnError: func(p string, e error) { report.FileError(p, "unreadable", e.Error()) }},
			func(path string, info fs.FileInfo) error {
				add(path, info)
				return nil
			})
		if err != nil {
			return nil, err
		}
	}
	return items, nil
}

func (r *request) selected(path string, info fs.FileInfo) bool {
	o := &r.Options
	if info.IsDir() {
		return o.IncludeFolders
	}
	if !info.Mode().IsRegular() {
		return false
	}
	if len(r.typeSet) > 0 && !r.typeSet[strings.ToLower(strings.TrimPrefix(filepath.Ext(path), "."))] {
		return false
	}
	if o.MinMB > 0 && float64(info.Size()) < o.MinMB*1e6 {
		return false
	}
	if o.ModifiedDays > 0 && time.Since(info.ModTime()) > time.Duration(o.ModifiedDays)*24*time.Hour {
		return false
	}
	return true
}

// transform computes the new name. Files keep their extension unless it is the extension that changes.
func (r *request) transform(it *item, index int) string {
	o := &r.Options
	name := it.old
	ext := ""
	if !it.isDir {
		ext = filepath.Ext(name)
		if ext == name {
			ext = ""
		}
	}
	stem := strings.TrimSuffix(name, ext)
	switch o.Mode {
	case "replace":
		stem = r.re.ReplaceAllString(stem, o.Replacement)
	case "case":
		stem = changeCase(stem, o.LetterCase)
	case "affix":
		stem = o.Prefix + stem + o.Suffix
	case "number":
		number := fmt.Sprintf("%0*d", o.NumberPad, o.NumberStart+index)
		if o.NumberKeep {
			stem = number + " " + stem
		} else {
			stem = number
		}
	case "remove":
		stem = strings.Map(func(c rune) rune {
			if strings.ContainsRune(o.RemoveChars, c) {
				return -1
			}
			return c
		}, stem)
	case "extension":
		if it.isDir {
			return name
		}
		if o.NewExtension == "" {
			return stem
		}
		return stem + "." + o.NewExtension
	}
	return stem + ext
}

func changeCase(s, mode string) string {
	switch mode {
	case "lower":
		return strings.ToLower(s)
	case "upper":
		return strings.ToUpper(s)
	}
	runes := []rune(strings.ToLower(s))
	start := true
	for i, c := range runes {
		if unicode.IsLetter(c) && start {
			runes[i] = unicode.ToUpper(c)
			start = false
		} else if mode == "title" && !unicode.IsLetter(c) && !unicode.IsDigit(c) && c != '\'' {
			start = true
		} else if mode == "sentence" && (c == '.' || c == '!' || c == '?') {
			start = true
		}
	}
	return string(runes)
}

var reserved = regexp.MustCompile(`(?i)^(con|prn|aux|nul|com[1-9]|lpt[1-9])(\..*)?$`)

// check returns why a name cannot be used on any supported system, or "".
func check(name string) string {
	switch {
	case name == "" || name == "." || name == "..":
		return "the new name is empty"
	case !utf8.ValidString(name):
		return "the new name is not valid text"
	case len(name) > 255:
		return "the new name is too long"
	case strings.ContainsAny(name, "/\\\x00<>:\"|?*") || strings.IndexFunc(name, unicode.IsControl) >= 0:
		return "the new name has characters that are not allowed"
	case strings.HasSuffix(name, ".") || strings.HasSuffix(name, " "):
		return "the new name ends with a dot or space"
	case reserved.MatchString(name):
		return "the new name is reserved by Windows"
	}
	return ""
}

// plan assigns new names and marks conflicts.
func plan(items []*item, r *request) {
	for i, it := range items {
		it.new = r.transform(it, i)
		if it.new != it.old {
			it.problem = check(it.new)
		}
	}
	// A name is only free if its owner really moves away. Moves can fail on
	// conflicts, which keeps their owners in place, so repeat until stable.
	for pass := 0; pass < 20; pass++ {
		moving := map[string]bool{}
		for _, it := range items {
			if it.new != it.old && it.problem == "" {
				moving[strings.ToLower(it.src())] = true
			}
		}
		claimed := map[string]*item{}
		changed := false
		for _, it := range items {
			if it.new == it.old || it.problem != "" {
				continue
			}
			key := strings.ToLower(it.dst())
			if other, ok := claimed[key]; ok {
				it.problem, changed = "another item would get the same name ("+other.old+")", true
				continue
			}
			claimed[key] = it
			if _, err := os.Lstat(it.dst()); err == nil && !moving[key] {
				it.problem, changed = "an item with that name already exists", true
			}
		}
		if !changed {
			return
		}
	}
}

func execute(ctx context.Context, report *sdk.Reporter, r *request) (map[string]any, error) {
	items, err := collect(ctx, report, r)
	if err != nil {
		return nil, err
	}
	sortItems(items)
	plan(items, r)
	var changes []*item
	conflicts := 0
	for _, it := range items {
		switch {
		case it.problem != "":
			conflicts++
		case it.new != it.old:
			changes = append(changes, it)
		}
	}
	summary := map[string]any{"selected": len(items), "to_rename": len(changes), "conflicts": conflicts}
	if r.Options.Action == "preview" {
		for _, it := range items {
			status := "will rename"
			if it.problem != "" {
				status = "conflict: " + it.problem
			} else if it.new == it.old {
				status = "unchanged"
			}
			report.Item(map[string]any{"folder": it.dir, "old_name": it.old, "new_name": it.new, "status": status})
		}
		return summary, nil
	}
	return apply(ctx, report, r, items, changes, summary)
}

func sortItems(items []*item) {
	// Natural order inside each folder keeps numbering predictable.
	for i := 1; i < len(items); i++ {
		for j := i; j > 0 && less(items[j], items[j-1]); j-- {
			items[j], items[j-1] = items[j-1], items[j]
		}
	}
}

func less(a, b *item) bool {
	if a.dir != b.dir {
		return a.dir < b.dir
	}
	return naturalLess(strings.ToLower(a.old), strings.ToLower(b.old))
}

func naturalLess(a, b string) bool {
	for a != "" && b != "" {
		da, db := leadingDigits(a), leadingDigits(b)
		if da != "" && db != "" {
			na, _ := strconv.ParseUint(da, 10, 64)
			nb, _ := strconv.ParseUint(db, 10, 64)
			if na != nb {
				return na < nb
			}
			a, b = a[len(da):], b[len(db):]
			continue
		}
		if a[0] != b[0] {
			return a[0] < b[0]
		}
		a, b = a[1:], b[1:]
	}
	return len(a) < len(b)
}

func leadingDigits(s string) string {
	n := 0
	for n < len(s) && s[n] >= '0' && s[n] <= '9' && n < 18 {
		n++
	}
	return s[:n]
}

// apply renames level by level, deepest first, so a folder is only renamed
// after everything inside it. Inside one level it works in two phases so swaps
// and case-only changes work: every source moves to a temporary name, then to
// its final name (never replacing).
func apply(ctx context.Context, report *sdk.Reporter, r *request, all, changes []*item, summary map[string]any) (map[string]any, error) {
	depth := func(it *item) int { return strings.Count(filepath.ToSlash(filepath.Clean(it.dir)), "/") }
	sort.SliceStable(changes, func(a, b int) bool { return depth(changes[a]) > depth(changes[b]) })
	var levels [][]*item
	for _, it := range changes {
		if n := len(levels); n > 0 && depth(levels[n-1][0]) == depth(it) {
			levels[n-1] = append(levels[n-1], it)
		} else {
			levels = append(levels, []*item{it})
		}
	}
	var ops []fsops.Op
	done, failed, counter := 0, 0, 0
	fail := func(it *item, why string) {
		failed++
		report.Item(map[string]any{"folder": it.dir, "old_name": it.old, "new_name": it.new, "status": "failed: " + why})
	}
	saveJournal := func() string {
		j, jerr := fsops.WriteJournal(r.JournalDir, "bulk-renamer", ops)
		if jerr != nil {
			report.Warning("the undo record could not be saved: " + jerr.Error())
		}
		return j
	}
	type step struct {
		it  *item
		tmp string
	}
	for g, level := range levels {
		var staged []step
		for _, it := range level {
			if err := ctx.Err(); err != nil {
				var rest []rollbackItem
				for _, left := range staged {
					rest = append(rest, rollbackItem{left.tmp, left.it.src()})
				}
				rollback(rest, report)
				saveJournal()
				return nil, err
			}
			counter++
			tmp := filepath.Join(it.dir, fmt.Sprintf(".filestudio-rename-%d-%d", os.Getpid(), counter))
			if err := os.Rename(it.src(), tmp); err != nil {
				fail(it, err.Error())
				continue
			}
			staged = append(staged, step{it, tmp})
		}
		for n, s := range staged {
			if err := ctx.Err(); err != nil {
				// Put everything not yet finished back under its original name.
				var rest []rollbackItem
				for _, left := range staged[n:] {
					rest = append(rest, rollbackItem{left.tmp, left.it.src()})
				}
				rollback(rest, report)
				// What was already renamed stays renamed, so keep its undo record.
				saveJournal()
				return nil, err
			}
			if err := fsops.Move(s.tmp, s.it.dst()); err != nil {
				if rb := fsops.Move(s.tmp, s.it.src()); rb != nil {
					report.FileError(s.tmp, "stranded", "could not restore the original name; the item is now "+s.tmp)
				}
				fail(s.it, err.Error())
				continue
			}
			done++
			ops = append(ops, fsops.Op{Kind: "move", From: s.it.src(), To: s.it.dst(), Group: g + 1})
			report.Item(map[string]any{"folder": s.it.dir, "old_name": s.it.old, "new_name": s.it.new, "status": "renamed"})
		}
		report.Progress(float64(g+1)*100/float64(len(levels)), "Renaming")
	}
	for _, it := range all {
		if it.problem != "" {
			report.Item(map[string]any{"folder": it.dir, "old_name": it.old, "new_name": it.new, "status": "skipped: " + it.problem})
		}
	}
	journal := saveJournal()
	summary["renamed"] = done
	summary["failed"] = failed
	if journal != "" {
		summary["undo_journal"] = journal
	}
	return summary, nil
}

type rollbackItem struct{ from, to string }

func rollback(items []rollbackItem, report *sdk.Reporter) {
	for _, i := range items {
		if err := fsops.Move(i.from, i.to); err != nil {
			report.FileError(i.from, "stranded", "could not restore the original name; the item is now "+i.from)
		}
	}
}
