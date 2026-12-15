// Captures a folder's structure (never file contents) as minified JSON.
package main

import (
	"context"
	"encoding/json"

	"github.com/abraham-ny/File-Studio/workers/sdk"
)

func run(ctx context.Context, report *sdk.Reporter, raw json.RawMessage) (map[string]any, error) {
	request, err := parse(raw)
	if err != nil {
		return nil, err
	}
	return clone(ctx, report, request)
}

func main() { sdk.Main("directory-tree-cloner", "1.0.0", run) }
