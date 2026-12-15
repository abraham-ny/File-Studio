// updater checks for, downloads and installs FileStudio updates, independently of the shell.
//
//	updater check      --modules SOURCE --root DIR --modules-dir DIR --shell-version X
//	updater apply      (same) [--only id,id]
//	updater app-check  --app SOURCE --root DIR --shell-version X
//	updater app-download (same)
//	updater package-install --root DIR --modules-dir DIR --id ID --version X --url URL --sha256 HEX [--size N]
//	updater remove     --root DIR --modules-dir DIR --id ID   (marketplace-installed modules only)
//	updater history    --root DIR
//
// SOURCE is "owner/repo" (the latest release's modules.json or app.json), a URL, or a file path.
// Output is JSON on stdout. Exit status is 0 on success and 1 if anything failed.
package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

func main() { os.Exit(run(os.Args[1:], os.Stdout, os.Stderr)) }

func run(args []string, stdout, stderr *os.File) int {
	if len(args) == 0 {
		fmt.Fprintln(stderr, "usage: updater check|apply|app-check|app-download|history [flags]")
		return 2
	}
	fs := flag.NewFlagSet(args[0], flag.ContinueOnError)
	fs.SetOutput(stderr)
	var opt options
	var only, pkgID, pkgVersion, pkgURL, pkgSum string
	var pkgSize int64
	fs.StringVar(&opt.Root, "root", "", "folder for staging, downloads and history")
	fs.StringVar(&opt.ModulesDir, "modules-dir", "", "folder holding the modules")
	fs.StringVar(&opt.ModulesSource, "modules", "", "module list source")
	fs.StringVar(&opt.AppSource, "app", "", "application release source")
	fs.StringVar(&opt.ShellVersion, "shell-version", "0.0.0", "installed application version")
	fs.StringVar(&opt.OS, "os", runtime.GOOS, "system to select downloads for")
	fs.StringVar(&opt.Arch, "arch", runtime.GOARCH, "architecture to select downloads for")
	fs.StringVar(&only, "only", "", "comma separated module ids")
	fs.StringVar(&pkgID, "id", "", "module id (package-install, remove)")
	fs.StringVar(&pkgVersion, "version", "", "module version (package-install)")
	fs.StringVar(&pkgURL, "url", "", "package address (package-install)")
	fs.StringVar(&pkgSum, "sha256", "", "package SHA-256 (package-install)")
	fs.Int64Var(&pkgSize, "size", 0, "package size if known (package-install)")
	if err := fs.Parse(args[1:]); err != nil {
		return 2
	}
	if opt.Root == "" {
		fmt.Fprintln(stderr, "--root is required")
		return 2
	}
	if opt.ModulesDir == "" {
		opt.ModulesDir = filepath.Join(opt.Root, "modules")
	}
	if only != "" {
		opt.Only = strings.Split(only, ",")
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt)
	defer stop()
	ctx, cancel := context.WithTimeout(ctx, 2*time.Hour)
	defer cancel()
	out := json.NewEncoder(stdout)
	fail := func(err error) int {
		_ = out.Encode(map[string]any{"error": err.Error()})
		return 1
	}
	switch args[0] {
	case "check":
		s, err := openModules(ctx, opt)
		if err != nil {
			return fail(err)
		}
		_ = out.Encode(s.check())
	case "apply":
		s, err := openModules(ctx, opt)
		if err != nil {
			return fail(err)
		}
		results, err := s.apply(ctx)
		if err != nil {
			return fail(err)
		}
		_ = out.Encode(map[string]any{"results": results})
		for _, r := range results {
			if r.Status == "failed" {
				return 1
			}
		}
	case "app-check":
		a, err := openApp(ctx, opt)
		if err != nil {
			return fail(err)
		}
		c, err := a.check()
		if err != nil {
			return fail(err)
		}
		_ = out.Encode(c)
	case "app-download":
		a, err := openApp(ctx, opt)
		if err != nil {
			return fail(err)
		}
		r := a.download(ctx)
		_ = out.Encode(map[string]any{"results": []Result{r}})
		if r.Status == "failed" {
			return 1
		}
	case "package-install":
		r := installPackage(ctx, opt.layout, packageRequest{ID: pkgID, Version: pkgVersion, URL: pkgURL, SHA256: strings.ToLower(pkgSum), Size: pkgSize})
		_ = out.Encode(map[string]any{"results": []Result{r}})
		if r.Status == "failed" {
			return 1
		}
	case "remove":
		r := removeModule(opt.layout, pkgID)
		_ = out.Encode(map[string]any{"results": []Result{r}})
		if r.Status == "failed" {
			return 1
		}
	case "history":
		_ = out.Encode(map[string]any{"history": readHistory(opt.Root, 100)})
	default:
		fmt.Fprintln(stderr, "unknown command", args[0])
		return 2
	}
	return 0
}
