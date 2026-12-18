// notification-host is a long-running service (protocol 1 background job). The shell starts one and sends it
// "notify" and "close" commands; it shows them through the operating system and reports "shown", "action",
// "closed" and "error" events back as items. One host serves the whole application, so workers never show
// desktop notifications themselves.
package main

import (
	"context"
	"encoding/json"
	"io"
	"strings"

	"github.com/abraham-ny/File-Studio/workers/sdk"
)

type params struct {
	AppName string `json:"app_name"`
	Adapter string `json:"adapter"`
}

func main() { sdk.Main("notification-host", "1.0.0", handle) }

func handle(ctx context.Context, report *sdk.Reporter, raw json.RawMessage) (map[string]any, error) {
	return serve(ctx, report, raw)
}

func serve(ctx context.Context, report *sdk.Reporter, raw json.RawMessage) (map[string]any, error) {
	var p params
	if len(raw) > 0 {
		_ = json.Unmarshal(raw, &p)
	}
	if strings.TrimSpace(p.AppName) == "" {
		p.AppName = "FileStudio"
	}
	a, err := newAdapter(p.Adapter, clean(p.AppName, 40))
	if err != nil {
		return nil, err
	}
	defer a.Shutdown()
	actions := a.SupportsActions()

	report.OnCommand(func(name string, data json.RawMessage) {
		switch name {
		case "notify":
			var n notice
			if err := json.Unmarshal(data, &n); err != nil {
				report.Item(event{Event: "error", Message: "the notification could not be read"})
				return
			}
			n, err := validate(n)
			if err != nil {
				report.Item(event{Event: "error", ID: n.ID, Message: err.Error()})
				return
			}
			if err := a.Notify(n); err != nil {
				report.Item(event{Event: "error", ID: n.ID, Message: err.Error()})
				return
			}
			report.Item(event{Event: "shown", ID: n.ID, ModuleID: n.ModuleID, JobID: n.JobID})
		case "close":
			var c struct {
				ID string `json:"id"`
			}
			if json.Unmarshal(data, &c) == nil && c.ID != "" {
				a.Close(c.ID)
			}
		}
	})
	// "ready" is sent only after the commands are handled: the shell sends its first notice the moment it sees "ready",
	// and a command that arrives before the handler exists would be lost.
	report.Item(event{Event: "ready", Adapter: a.Name(), Actions: &actions})
	for {
		select {
		case e := <-a.Events():
			report.Item(e)
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
}

func stringReader(s string) io.Reader { return strings.NewReader(s) }
