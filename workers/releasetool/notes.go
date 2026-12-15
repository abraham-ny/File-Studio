package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"
)

type change struct {
	Type string `json:"type"`
	Text string `json:"text"`
}
type version struct {
	Version string   `json:"version"`
	Date    string   `json:"date"`
	Title   string   `json:"title"`
	Changes []change `json:"changes"`
}

// cmdNotes writes the release notes from presets/changelog.json. A release whose version has no entry is refused:
// the application shows that entry to people after they update.
func cmdNotes(f map[string]string) error {
	if err := need(f, "changelog", "version", "out"); err != nil {
		return err
	}
	data, err := os.ReadFile(f["changelog"])
	if err != nil {
		return err
	}
	var doc struct {
		Versions []version `json:"versions"`
	}
	if err := json.Unmarshal(data, &doc); err != nil {
		return err
	}
	for _, v := range doc.Versions {
		if v.Version != f["version"] {
			continue
		}
		var b strings.Builder
		fmt.Fprintf(&b, "## %s\n\n", v.Title)
		for _, c := range v.Changes {
			fmt.Fprintf(&b, "- **%s**: %s\n", c.Type, c.Text)
		}
		fmt.Fprint(&b, installNotes)
		return os.WriteFile(f["out"], []byte(b.String()), 0o644)
	}
	return fmt.Errorf("presets/changelog.json has no entry for version %s", f["version"])
}

const installNotes = `
### Install

- **Windows**: run the ` + "`-setup.exe`" + `. It installs for your user account (no administrator needed) so updates can be applied.
- **macOS**: open the ` + "`.dmg`" + ` and drag FileStudio to Applications. The app is not signed or notarized, so macOS asks for confirmation the first time (right-click the app and choose Open).
- **Linux**: ` + "`.deb`" + ` (Debian, Ubuntu), ` + "`.rpm`" + ` (Fedora, openSUSE) or the ` + "`.tar.gz`" + ` (unpack anywhere and run ` + "`bin/FileStudio`" + `).

No Java is needed: a runtime is included. Files carry a SHA-256 in ` + "`SHA256SUMS`" + `; releases are not code-signed.
`

func cmdChecksums(f map[string]string) error {
	if err := need(f, "dir", "out"); err != nil {
		return err
	}
	entries, err := os.ReadDir(f["dir"])
	if err != nil {
		return err
	}
	var names []string
	for _, e := range entries {
		if e.Type().IsRegular() && e.Name() != filepath.Base(f["out"]) {
			names = append(names, e.Name())
		}
	}
	sort.Strings(names)
	var b strings.Builder
	for _, n := range names {
		fh, err := os.Open(filepath.Join(f["dir"], n))
		if err != nil {
			return err
		}
		h := sha256.New()
		_, err = io.Copy(h, fh)
		fh.Close()
		if err != nil {
			return err
		}
		fmt.Fprintf(&b, "%s  %s\n", hex.EncodeToString(h.Sum(nil)), n)
	}
	return os.WriteFile(f["out"], []byte(b.String()), 0o644)
}
