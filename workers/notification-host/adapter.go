package main

import (
	"errors"
	"fmt"
	"runtime"
	"strings"
	"unicode"
)

// A notice as the shell sends it with the "notify" command.
type notice struct {
	ID       string   `json:"id"`
	Title    string   `json:"title"`
	Body     string   `json:"body"`
	Severity string   `json:"severity"` // info, success, warning, critical
	Actions  []action `json:"actions"`
	ModuleID string   `json:"module_id"`
	JobID    string   `json:"job_id"`
	// TimeoutMs: 0 means the system default.
	TimeoutMs int `json:"timeout_ms"`
}

type action struct {
	ID    string `json:"id"`
	Label string `json:"label"`
}

// event is what the host reports back: ready, shown, action, closed or error.
type event struct {
	Event    string `json:"event"`
	ID       string `json:"id,omitempty"`
	Action   string `json:"action,omitempty"`
	Reason   string `json:"reason,omitempty"`
	Message  string `json:"message,omitempty"`
	Adapter  string `json:"adapter,omitempty"`
	Actions  *bool  `json:"actions,omitempty"` // ready: whether this adapter can offer buttons
	ModuleID string `json:"module_id,omitempty"`
	JobID    string `json:"job_id,omitempty"`
}

// adapter shows notifications on one platform.
type adapter interface {
	Name() string
	SupportsActions() bool
	// Notify shows the notice. Later events (action, closed) arrive on Events().
	Notify(n notice) error
	Close(id string)
	Events() <-chan event
	Shutdown()
}

func newAdapter(name, app string) (adapter, error) {
	if name == "" || name == "auto" {
		switch runtime.GOOS {
		case "linux", "freebsd", "openbsd", "netbsd":
			name = "dbus"
		case "windows":
			name = "windows"
		case "darwin":
			name = "macos"
		default:
			return nil, fmt.Errorf("system notifications are not supported on %s", runtime.GOOS)
		}
	}
	switch name {
	case "dbus":
		return newDBusAdapter(app)
	case "windows":
		return newWindowsAdapter(app)
	case "macos":
		return newMacAdapter(app)
	case "test":
		return newTestAdapter(), nil
	}
	return nil, fmt.Errorf("unknown adapter %q", name)
}

// clean removes control characters and cuts the text to n runes, so a notice cannot carry markup tricks or flood the screen.
func clean(s string, n int) string {
	var b strings.Builder
	count := 0
	for _, r := range s {
		if r == '\n' || r == '\t' {
			r = ' '
		}
		if unicode.IsControl(r) {
			continue
		}
		if count++; count > n {
			b.WriteString("…")
			break
		}
		b.WriteRune(r)
	}
	return strings.TrimSpace(b.String())
}

// validate returns a safe copy of the notice or an error.
func validate(n notice) (notice, error) {
	n.ID = clean(n.ID, 64)
	if n.ID == "" {
		return n, errors.New("a notification needs an id")
	}
	n.Title = clean(n.Title, 120)
	n.Body = clean(n.Body, 500)
	if n.Title == "" {
		return n, errors.New("a notification needs a title")
	}
	switch n.Severity {
	case "info", "success", "warning", "critical":
	default:
		n.Severity = "info"
	}
	seen := map[string]bool{}
	var actions []action
	for _, a := range n.Actions {
		a.ID, a.Label = clean(a.ID, 40), clean(a.Label, 30)
		if a.ID == "" || a.Label == "" || seen[a.ID] {
			continue
		}
		seen[a.ID] = true
		if len(actions) < 3 {
			actions = append(actions, a)
		}
	}
	n.Actions = actions
	if n.TimeoutMs < 0 || n.TimeoutMs > 120_000 {
		n.TimeoutMs = 0
	}
	n.ModuleID, n.JobID = clean(n.ModuleID, 64), clean(n.JobID, 64)
	return n, nil
}
