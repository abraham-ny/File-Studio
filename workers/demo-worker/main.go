// A development-only worker that exercises the protocol. It touches no files.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"time"

	"github.com/abraham-ny/File-Studio/workers/sdk"
)

type params struct {
	Options struct {
		Mode    string `json:"mode"`
		Steps   int    `json:"steps"`
		DelayMs int    `json:"delay_ms"`
		Verbose bool   `json:"verbose"`
		Label   string `json:"label"`
	} `json:"options"`
}

func work(ctx context.Context, report *sdk.Reporter, raw json.RawMessage) (map[string]any, error) {
	var p params
	p.Options.Steps = 1 // hidden controls are not sent, so the worker supplies defaults
	if err := json.Unmarshal(raw, &p); err != nil {
		return nil, fmt.Errorf("invalid parameters: %w", err)
	}
	o := p.Options
	if o.Steps < 1 || o.Steps > 100000 || o.DelayMs < 0 || o.DelayMs > 10000 || len(o.Label) > 200 {
		return nil, errors.New("steps, delay or label out of range")
	}
	switch o.Mode {
	case "count":
	case "fail":
		return nil, errors.New("failure requested")
	case "crash":
		fmt.Fprintln(os.Stderr, "crashing on request")
		os.Exit(7)
	case "ignore-cancel":
		report.Message("ignoring cancellation")
		time.Sleep(time.Hour)
	default:
		return nil, fmt.Errorf("unknown mode %q", o.Mode)
	}
	for i := 1; i <= o.Steps; i++ {
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-time.After(time.Duration(o.DelayMs) * time.Millisecond):
		}
		report.Progress(float64(i)*100/float64(o.Steps), fmt.Sprintf("step %d of %d", i, o.Steps))
		if o.Verbose {
			report.Item(map[string]any{"step": i, "label": o.Label})
		}
	}
	return map[string]any{"steps": o.Steps}, nil
}

func main() { sdk.Main("demo-worker", "1.0.0", work) }
