package main

import (
	"path/filepath"
	"sort"
)

// A category is a kind of leftover data in a fixed set of folders. The folders are
// decided here, from the system's own settings; the shell only chooses category ids,
// so no path can ever be passed in to be deleted.
type category struct {
	ID          string
	Name        string
	Description string
	Roots       []string
	// Unattended is true for categories that are safe to clean without asking each time:
	// only old temporary files that programs recreate on their own.
	Unattended bool
	// OwnOnly limits the cleanup to files owned by the current user (shared folders such as /tmp).
	OwnOnly bool
}

type environment struct {
	GOOS string
	Env  func(string) string
	Home string
	Temp string // the system's temporary folder
}

func join(base string, parts ...string) string {
	if base == "" {
		return ""
	}
	return filepath.Join(append([]string{base}, parts...)...)
}

// categoriesFor lists what can be cleaned on a system. Folders that do not exist are
// reported as "not found" at run time, not hidden, so a user sees why a category is empty.
func categoriesFor(e environment) []category {
	var list []category
	add := func(c category) {
		var roots []string
		seen := map[string]bool{}
		for _, r := range c.Roots {
			if r != "" && !seen[r] {
				seen[r] = true
				roots = append(roots, filepath.Clean(r))
			}
		}
		c.Roots = roots
		list = append(list, c)
	}
	switch e.GOOS {
	case "windows":
		local := e.Env("LOCALAPPDATA")
		add(category{ID: "temp", Name: "Temporary files", Unattended: true,
			Description: "Old files in your temporary folders (%TEMP% and the local Temp folder). Programs that still use a file keep it.",
			Roots:       []string{e.Temp, join(local, "Temp")}})
		add(category{ID: "crash-dumps", Name: "Crash dumps and error reports", Unattended: true,
			Description: "Memory dumps and reports left behind by crashed programs.",
			Roots:       []string{join(local, "CrashDumps"), join(local, "Microsoft", "Windows", "WER", "ReportArchive"), join(local, "Microsoft", "Windows", "WER", "ReportQueue")}})
		add(category{ID: "thumbnails", Name: "Thumbnail cache",
			Description: "Picture previews Windows rebuilds when needed. Files in use are skipped.",
			Roots:       []string{join(local, "Microsoft", "Windows", "Explorer")}})
		add(category{ID: "logs", Name: "Old log files",
			Description: "Log files in your local application data folder that are old.",
			Roots:       []string{join(local, "Logs")}})
	case "darwin":
		add(category{ID: "temp", Name: "Temporary files", Unattended: true, OwnOnly: true,
			Description: "Old files in your temporary folder.", Roots: []string{e.Temp}})
		add(category{ID: "crash-dumps", Name: "Crash reports", Unattended: true,
			Description: "Crash reports of programs you ran.", Roots: []string{join(e.Home, "Library", "Logs", "DiagnosticReports")}})
		add(category{ID: "logs", Name: "Old log files",
			Description: "Old log files in your Library.", Roots: []string{join(e.Home, "Library", "Logs")}})
		add(category{ID: "trash", Name: "Trash (old items)",
			Description: "Items that have been in the Trash for longer than the age you set. They cannot be recovered afterwards.",
			Roots:       []string{join(e.Home, ".Trash")}})
	default: // Linux and other Unix systems
		cache := e.Env("XDG_CACHE_HOME")
		if cache == "" {
			cache = join(e.Home, ".cache")
		}
		data := e.Env("XDG_DATA_HOME")
		if data == "" {
			data = join(e.Home, ".local", "share")
		}
		add(category{ID: "temp", Name: "Temporary files", Unattended: true, OwnOnly: true,
			Description: "Old files of yours in the temporary folder.", Roots: []string{e.Temp}})
		add(category{ID: "thumbnails", Name: "Thumbnail cache", Unattended: true,
			Description: "Picture previews your file manager rebuilds when needed.", Roots: []string{join(cache, "thumbnails")}})
		add(category{ID: "crash-dumps", Name: "Crash reports", Unattended: true,
			Description: "Core dumps and crash reports you own.", Roots: []string{join(data, "apport"), join(data, "abrt")}})
		add(category{ID: "trash", Name: "Trash (old items)",
			Description: "Items that have been in the Trash for longer than the age you set. They cannot be recovered afterwards.",
			Roots:       []string{join(data, "Trash", "files"), join(data, "Trash", "info")}})
	}
	sort.SliceStable(list, func(i, j int) bool { return list[i].Unattended && !list[j].Unattended })
	return list
}
