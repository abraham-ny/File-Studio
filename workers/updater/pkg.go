package main

import (
	"archive/zip"
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// Marketplace packages: a .zip with module.json and the executable at its top level. The marketplace listing
// supplies the address, SHA-256 and expected module id/version; nothing is unpacked unless the download matches.

const (
	maxPackageFiles = 200
	maxPackageBytes = 1 << 30
	maxPackageFile  = 512 << 20
)

type packageRequest struct {
	ID      string
	Version string
	URL     string
	SHA256  string
	Size    int64 // 0 when the listing does not say
}

// unzipSafe extracts a zip into dest. Directories, absolute or parent paths, backslashes, symlinks and anything
// past the size and count limits are refused, and nothing is written outside dest.
func unzipSafe(zipPath, dest string) error {
	zr, err := zip.OpenReader(zipPath)
	if err != nil {
		return errors.New("the package is not a valid zip file")
	}
	defer zr.Close()
	if len(zr.File) > maxPackageFiles {
		return errors.New("the package has too many files")
	}
	var total uint64
	for _, f := range zr.File {
		if f.FileInfo().IsDir() {
			continue
		}
		if err := safeRelPath(f.Name); err != nil {
			return fmt.Errorf("the package contains an unsafe path %q", f.Name)
		}
		if !f.Mode().IsRegular() {
			return fmt.Errorf("the package contains %q, which is not a plain file", f.Name)
		}
		total += f.UncompressedSize64
		if f.UncompressedSize64 > maxPackageFile || total > maxPackageBytes {
			return errors.New("the package is too large")
		}
		target := filepath.Join(dest, filepath.FromSlash(f.Name))
		if rel, err := filepath.Rel(dest, target); err != nil || strings.HasPrefix(rel, "..") {
			return fmt.Errorf("the package contains an unsafe path %q", f.Name)
		}
		if err := os.MkdirAll(filepath.Dir(target), 0o755); err != nil {
			return err
		}
		if err := copyZipEntry(f, target); err != nil {
			return err
		}
	}
	return nil
}

func copyZipEntry(f *zip.File, target string) error {
	in, err := f.Open()
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.OpenFile(target, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o644)
	if err != nil {
		return err
	}
	// The declared size is not trusted: stop at the limit while copying.
	n, err := io.Copy(out, io.LimitReader(in, maxPackageFile+1))
	if cerr := out.Close(); err == nil {
		err = cerr
	}
	if err == nil && n > maxPackageFile {
		err = errors.New("the package is too large")
	}
	return err
}

// installPackage downloads, verifies, unpacks and installs one marketplace module.
func installPackage(ctx context.Context, l layout, req packageRequest) Result {
	res := Result{ID: req.ID, To: req.Version}
	fail := func(err error) Result {
		res.Status, res.Detail = "failed", err.Error()
		appendHistory(l.Root, historyEntry{Action: "failed", ID: req.ID, To: req.Version, Detail: res.Detail})
		return res
	}
	if !idPattern.MatchString(req.ID) || !verPattern.MatchString(req.Version) {
		return fail(errors.New("the module id or version is not valid"))
	}
	if err := checkDownload(req.URL, 1, req.SHA256); err != nil {
		return fail(err)
	}
	unlock, err := lock(l.Root)
	if err != nil {
		return fail(err)
	}
	defer unlock()
	dir := l.moduleDir(req.ID)
	res.From = installedVersion(dir)
	if res.From != "" && compareVersions(req.Version, res.From) <= 0 {
		res.Status, res.Detail = "skipped", "this version or a newer one is already installed"
		return res
	}
	staging := filepath.Join(l.Root, "staging", fmt.Sprintf("pkg-%s-%d", req.ID, time.Now().UnixNano()))
	files := filepath.Join(staging, "files")
	if err := os.MkdirAll(files, 0o755); err != nil {
		return fail(err)
	}
	defer os.RemoveAll(staging)
	zipPath := filepath.Join(staging, "package.zip")
	size := req.Size
	if size <= 0 {
		size = -1 // unknown: the limit and the hash still apply
	}
	if err := download(ctx, req.URL, size, req.SHA256, zipPath); err != nil {
		return fail(err)
	}
	if err := unzipSafe(zipPath, files); err != nil {
		return fail(err)
	}
	exe, err := checkModuleFiles(files, req.ID, req.Version)
	if err != nil {
		return fail(err)
	}
	if err := os.Chmod(filepath.Join(files, exe), 0o755); err != nil {
		return fail(err)
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return fail(err)
	}
	if err := installVersion(dir, req.Version, files); err != nil {
		return fail(err)
	}
	res.Status = "installed"
	action := "install"
	if res.From != "" {
		action = "update"
	}
	appendHistory(l.Root, historyEntry{Action: action, ID: req.ID, From: res.From, To: req.Version, Detail: "marketplace"})
	return res
}

// removeModule deletes a module that was installed from the marketplace. Modules that came with the
// application (files directly in the module folder) are never removed.
func removeModule(l layout, id string) Result {
	res := Result{ID: id}
	dir := l.moduleDir(id)
	if !idPattern.MatchString(id) {
		res.Status, res.Detail = "failed", "the module id is not valid"
		return res
	}
	if _, err := os.Stat(filepath.Join(dir, "module.json")); err == nil {
		res.Status, res.Detail = "failed", "this module came with FileStudio and cannot be removed here"
		return res
	}
	if _, ok := readPointer(dir); !ok {
		res.Status, res.Detail = "skipped", "not installed"
		return res
	}
	unlock, err := lock(l.Root)
	if err != nil {
		res.Status, res.Detail = "failed", err.Error()
		return res
	}
	defer unlock()
	res.From = installedVersion(dir)
	if err := os.RemoveAll(dir); err != nil {
		res.Status, res.Detail = "failed", err.Error()
		return res
	}
	res.Status = "removed"
	appendHistory(l.Root, historyEntry{Action: "remove", ID: id, From: res.From})
	return res
}
