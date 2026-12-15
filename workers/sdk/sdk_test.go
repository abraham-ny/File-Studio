package sdk

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"strings"
	"testing"
	"time"
)

const start = `{"protocol":1,"type":"start","job_id":"j1","params":{}}` + "\n"

func types(t *testing.T, output string) []string {
	t.Helper()
	var result []string
	for _, line := range strings.Split(strings.TrimSpace(output), "\n") {
		var m map[string]any
		if err := json.Unmarshal([]byte(line), &m); err != nil {
			t.Fatalf("not JSON: %q", line)
		}
		result = append(result, m["type"].(string))
	}
	return result
}

func run(t *testing.T, input io.Reader, h Handler) (string, int) {
	t.Helper()
	var out strings.Builder
	code := Run(input, &out, "m", "1.0.0", time.Hour, h)
	return strings.Join(types(t, out.String()), " "), code
}

// hold keeps stdin open, as a live shell would.
func hold(text string) io.Reader {
	r, w := io.Pipe()
	go func() { _, _ = io.WriteString(w, text) }()
	return r
}

func TestOutcomes(t *testing.T) {
	waits := func(ctx context.Context, _ *Reporter, _ json.RawMessage) (map[string]any, error) {
		<-ctx.Done()
		return nil, ctx.Err()
	}
	cases := []struct {
		name  string
		input io.Reader
		h     Handler
		want  string
		code  int
	}{
		{"done", hold(start), func(context.Context, *Reporter, json.RawMessage) (map[string]any, error) { return nil, nil },
			"ready started completed", 0},
		{"fails", hold(start), func(context.Context, *Reporter, json.RawMessage) (map[string]any, error) {
			return nil, errors.New("no")
		},
			"ready started error", 1},
		{"panics", hold(start), func(context.Context, *Reporter, json.RawMessage) (map[string]any, error) { panic("boom") },
			"ready started error", 1},
		{"cancel", hold(start + `{"type":"cancel","job_id":"j1"}` + "\n"), waits, "ready started cancelled", 0},
		{"stdin closed", strings.NewReader(start), waits, "ready started cancelled", 0},
		{"bad start", strings.NewReader("{}\n"), waits, "ready error", 2},
	}
	for _, c := range cases {
		got, code := run(t, c.input, c.h)
		if got != c.want || code != c.code {
			t.Errorf("%s: got %q (%d), want %q (%d)", c.name, got, code, c.want, c.code)
		}
	}
}

func TestCommandsReachTheHandlerInOrderAndCancelStillWorks(t *testing.T) {
	r, w := io.Pipe()
	var got []string
	done := make(chan struct{})
	h := func(ctx context.Context, rep *Reporter, _ json.RawMessage) (map[string]any, error) {
		rep.OnCommand(func(name string, data json.RawMessage) {
			got = append(got, name+":"+string(data))
			if len(got) == 3 {
				close(done)
			}
		})
		<-ctx.Done()
		return nil, ctx.Err()
	}
	go func() {
		io.WriteString(w, start)
		time.Sleep(50 * time.Millisecond) // the handler registers itself first
		io.WriteString(w, `{"protocol":1,"type":"command","job_id":"j1","name":"a","data":{"n":1}}`+"\n")
		io.WriteString(w, `{"protocol":1,"type":"command","job_id":"other","name":"x","data":{}}`+"\n") // another job: ignored
		io.WriteString(w, `{"protocol":1,"type":"command","job_id":"j1","name":"b","data":{"n":2}}`+"\n")
		io.WriteString(w, `{"protocol":2,"type":"command","job_id":"j1","name":"y","data":{}}`+"\n") // another protocol: ignored
		io.WriteString(w, `{"protocol":1,"type":"command","job_id":"j1","name":"c","data":{"n":3}}`+"\n")
		<-done
		io.WriteString(w, `{"protocol":1,"type":"cancel","job_id":"j1"}`+"\n")
	}()
	out, code := run(t, r, h)
	if code != 0 || !strings.HasSuffix(out, "cancelled") {
		t.Fatal(out, code)
	}
	if strings.Join(got, ",") != `a:{"n":1},b:{"n":2},c:{"n":3}` {
		t.Fatal(got)
	}
}

func TestWorkersWithoutAHandlerIgnoreCommands(t *testing.T) {
	r, w := io.Pipe()
	h := func(ctx context.Context, _ *Reporter, _ json.RawMessage) (map[string]any, error) {
		<-ctx.Done()
		return nil, ctx.Err()
	}
	go func() {
		io.WriteString(w, start)
		io.WriteString(w, `{"protocol":1,"type":"command","job_id":"j1","name":"a","data":{}}`+"\n")
		io.WriteString(w, `{"protocol":1,"type":"cancel","job_id":"j1"}`+"\n")
	}()
	if out, code := run(t, r, h); code != 0 || !strings.HasSuffix(out, "cancelled") {
		t.Fatal(out, code)
	}
}
