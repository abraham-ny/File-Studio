// A complete, minimal FileStudio module: counts the files directly inside a folder.
// Copy this folder to start your own module (see specifications/MODULE_SDK.md).
package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"

	"github.com/abraham-ny/File-Studio/workers/sdk"
)

// The scanner template sends "root"; "options" holds your controls from ui.json.
type request struct {
	Root    string `json:"root"`
	Options struct {
		Loud bool `json:"loud"`
	} `json:"options"`
}

func run(ctx context.Context, report *sdk.Reporter, raw json.RawMessage) (map[string]any, error) {
	var r request
	if err := json.Unmarshal(raw, &r); err != nil {
		return nil, fmt.Errorf("invalid parameters: %w", err)
	}
	// Never trust parameters: check them yourself.
	if !filepath.IsAbs(r.Root) {
		return nil, errors.New("the folder must be an absolute path")
	}
	entries, err := os.ReadDir(r.Root)
	if err != nil {
		return nil, fmt.Errorf("cannot read the folder: %w", err)
	}
	files := 0
	for i, e := range entries {
		// Stop promptly when the user cancels. Return ctx.Err(), never a success.
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		if e.IsDir() {
			continue
		}
		files++
		if r.Options.Loud {
			// Every item becomes a table row; keep the same keys in every item.
			report.Item(map[string]any{"name": e.Name(), "kind": "file"})
		}
		report.Progress(float64(i+1)*100/float64(len(entries)), "Counting")
	}
	// The summary is shown to the user and must describe finished work only.
	return map[string]any{"files": files, "folders": len(entries) - files}, nil
}

func main() { sdk.Main("hello-module", "1.0.0", run) }
