// Package testutil drives a worker handler the way the shell does.
package testutil

import (
	"context"
	"encoding/json"
	"io"
	"strings"
	"testing"
	"time"

	"github.com/abraham-ny/File-Studio/workers/sdk"
)

type Result struct {
	Summary  map[string]any
	Items    []map[string]any
	Warnings []string
	Err      error
}

func Run(t *testing.T, ctx context.Context, handler sdk.Handler, params map[string]any) Result {
	t.Helper()
	raw, _ := json.Marshal(params)
	var res Result
	in, w := io.Pipe()
	go func() { _, _ = io.WriteString(w, `{"protocol":1,"type":"start","job_id":"j","params":{}}`+"\n") }()
	var out strings.Builder
	sdk.Run(in, &out, "m", "1", time.Hour, func(_ context.Context, r *sdk.Reporter, _ json.RawMessage) (map[string]any, error) {
		res.Summary, res.Err = handler(ctx, r, raw)
		return res.Summary, res.Err
	})
	for _, line := range strings.Split(out.String(), "\n") {
		var m map[string]any
		if json.Unmarshal([]byte(line), &m) != nil {
			continue
		}
		switch m["type"] {
		case "item":
			res.Items = append(res.Items, m["data"].(map[string]any))
		case "warning", "error":
			res.Warnings = append(res.Warnings, m["message"].(string))
		}
	}
	return res
}
