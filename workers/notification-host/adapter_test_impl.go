package main

import "time"

// The "test" adapter shows nothing. It answers like a desktop would: when a notice has buttons it reports the first one
// as pressed after a moment, then reports the notice as dismissed. The shell's tests use it; it is selected only with
// the parameter adapter = "test".
type testAdapter struct {
	events chan event
	stop   chan struct{}
}

func newTestAdapter() adapter {
	return &testAdapter{events: make(chan event, 64), stop: make(chan struct{})}
}

func (t *testAdapter) Name() string          { return "test" }
func (t *testAdapter) SupportsActions() bool { return true }
func (t *testAdapter) Events() <-chan event  { return t.events }
func (t *testAdapter) Close(id string)       { t.events <- event{Event: "closed", ID: id, Reason: "closed"} }
func (t *testAdapter) Shutdown() {
	select {
	case <-t.stop:
	default:
		close(t.stop)
	}
}

func (t *testAdapter) Notify(n notice) error {
	go func() {
		time.Sleep(30 * time.Millisecond)
		if len(n.Actions) > 0 {
			t.events <- event{Event: "action", ID: n.ID, Action: n.Actions[0].ID, ModuleID: n.ModuleID, JobID: n.JobID}
		}
		t.events <- event{Event: "closed", ID: n.ID, Reason: "dismissed", ModuleID: n.ModuleID, JobID: n.JobID}
	}()
	return nil
}
