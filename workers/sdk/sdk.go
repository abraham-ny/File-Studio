// Package sdk implements the worker side of FileStudio protocol v1 (see
// specifications/WORKER_PROTOCOL.md). stdout carries protocol messages only.
package sdk

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"sync"
	"time"
)

const (
	Protocol = 1
	maxLine  = 1 << 20
)

// Reporter sends events for the running job. It is safe for concurrent use.
type Reporter struct {
	mu   sync.Mutex
	out  io.Writer
	job  string
	done bool

	commands CommandHandler
}

func (r *Reporter) send(kind string, fields map[string]any) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.done {
		return
	}
	message := map[string]any{"protocol": Protocol, "type": kind}
	if r.job != "" {
		message["job_id"] = r.job
	}
	for k, v := range fields {
		message[k] = v
	}
	data, err := json.Marshal(message)
	if err != nil || len(data) >= maxLine {
		fmt.Fprintf(os.Stderr, "dropped %s message (error %v, %d bytes)\n", kind, err, len(data))
		return
	}
	// A write error means the shell is gone; stdin closing will cancel the job.
	_, _ = r.out.Write(append(data, '\n'))
}

func (r *Reporter) finish(kind string, fields map[string]any) {
	r.send(kind, fields)
	r.mu.Lock()
	r.done = true
	r.mu.Unlock()
}

// Progress reports progress; a negative percent means "unknown".
func (r *Reporter) Progress(percent float64, message string) {
	var value any
	if percent >= 0 {
		value = min(percent, 100)
	}
	r.send("progress", map[string]any{"percent": value, "message": message})
}

func (r *Reporter) Message(text string) { r.send("message", map[string]any{"message": text}) }
func (r *Reporter) Warning(text string) { r.send("warning", map[string]any{"message": text}) }
func (r *Reporter) Item(data any)       { r.send("item", map[string]any{"data": data}) }

// FileError reports a problem with one file; the job carries on.
func (r *Reporter) FileError(path, code, message string) {
	r.send("error", map[string]any{"path": path, "code": code, "message": message, "fatal": false})
}

// Handler does the work. It must return ctx.Err() when it stops because of a
// cancellation, and nil only when the work is fully done.
type Handler func(ctx context.Context, report *Reporter, params json.RawMessage) (map[string]any, error)

type command struct {
	Protocol int             `json:"protocol"`
	Type     string          `json:"type"`
	JobID    string          `json:"job_id"`
	Params   json.RawMessage `json:"params"`
	Name     string          `json:"name"`
	Data     json.RawMessage `json:"data"`
}

// CommandHandler receives a "command" message the shell sent to a running job (see WORKER_PROTOCOL.md,
// "Commands to a running worker"). It is called on its own goroutine, one command at a time, in order.
type CommandHandler func(name string, data json.RawMessage)

// OnCommand sets the handler for commands. Workers that never call it ignore every command.
func (r *Reporter) OnCommand(h CommandHandler) {
	r.mu.Lock()
	r.commands = h
	r.mu.Unlock()
}

func (r *Reporter) commandHandler() CommandHandler {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.commands
}

// Main runs one job over stdin/stdout and exits.
func Main(moduleID, version string, handler Handler) {
	os.Exit(Run(os.Stdin, os.Stdout, moduleID, version, 5*time.Second, handler))
}

// Run is Main with the streams injected. It returns the process exit code.
func Run(in io.Reader, out io.Writer, moduleID, version string, heartbeat time.Duration, handler Handler) int {
	report := &Reporter{out: out}
	report.send("ready", map[string]any{"module_id": moduleID, "version": version})

	lines := bufio.NewScanner(in)
	lines.Buffer(make([]byte, 64*1024), maxLine)
	if !lines.Scan() {
		return 2
	}
	var start command
	if err := json.Unmarshal(lines.Bytes(), &start); err != nil ||
		start.Type != "start" || start.Protocol != Protocol || start.JobID == "" {
		report.finish("error", map[string]any{"code": "bad-request", "message": "expected a protocol 1 start command", "fatal": true})
		return 2
	}
	report.job = start.JobID

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	queue := make(chan command, 64) // a full queue drops the newest command rather than blocking cancel
	go func() {
		defer cancel() // EOF: the shell closed the pipe or died.
		for lines.Scan() {
			var c command
			if json.Unmarshal(lines.Bytes(), &c) != nil || c.JobID != start.JobID {
				continue
			}
			switch c.Type {
			case "cancel":
				return
			case "command":
				if c.Protocol == Protocol && report.commandHandler() != nil && c.Name != "" {
					select {
					case queue <- c:
					default:
					}
				}
			}
		}
	}()
	go func() { // commands run in order on their own goroutine so a slow one cannot delay a cancel
		for {
			select {
			case c := <-queue:
				if h := report.commandHandler(); h != nil {
					func() {
						defer func() { _ = recover() }() // a bad command must not stop the worker
						h(c.Name, c.Data)
					}()
				}
			case <-ctx.Done():
				return
			}
		}
	}()

	report.send("started", nil)
	stopped := make(chan struct{})
	go func() {
		ticker := time.NewTicker(heartbeat)
		defer ticker.Stop()
		for {
			select {
			case <-ticker.C:
				report.send("heartbeat", nil)
			case <-stopped:
				return
			}
		}
	}()

	summary, err := call(ctx, handler, report, start.Params)
	close(stopped)
	switch {
	case err == nil:
		if summary == nil {
			summary = map[string]any{}
		}
		report.finish("completed", map[string]any{"summary": summary})
		return 0
	case errors.Is(err, context.Canceled):
		report.finish("cancelled", nil)
		return 0
	default:
		report.finish("error", map[string]any{"code": "failed", "message": err.Error(), "fatal": true})
		return 1
	}
}

func call(ctx context.Context, handler Handler, report *Reporter, params json.RawMessage) (summary map[string]any, err error) {
	defer func() {
		if p := recover(); p != nil {
			err = fmt.Errorf("worker crashed: %v", p)
		}
	}()
	return handler(ctx, report, params)
}
