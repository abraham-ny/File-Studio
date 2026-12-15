package main

import (
	"context"
	"encoding/json"

	"github.com/abraham-ny/File-Studio/workers/fsops"
	"github.com/abraham-ny/File-Studio/workers/sdk"
)

func run(ctx context.Context, report *sdk.Reporter, raw json.RawMessage) (map[string]any, error) {
	if summary, handled, err := fsops.TryUndo(ctx, report, raw); handled {
		return summary, err
	}
	req, err := parse(raw)
	if err != nil {
		return nil, err
	}
	return execute(ctx, report, req)
}

func main() { sdk.Main("bulk-renamer", "1.0.0", run) }
