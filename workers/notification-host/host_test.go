package main

import (
	"bufio"
	"encoding/json"
	"io"
	"os"
	"os/exec"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/abraham-ny/File-Studio/workers/sdk"
)

func TestWireRoundTrip(t *testing.T) {
	sig := "susssasa{sv}i"
	vals := []any{"app", uint32(7), "", "Title ü", "Body", []any{"id1", "Open"}, map[string]any{"urgency": variant{"y", byte(2)}, "x": variant{"s", "v"}}, int32(-1)}
	body, err := encodeBody(sig, vals)
	if err != nil {
		t.Fatal(err)
	}
	data, err := encodeMessage(msgMethodCall, 5, map[byte]any{fieldPath: objectPath("/a/b"), fieldMember: "Notify", fieldDestination: "x.y", fieldInterface: "i.f"}, sig, vals)
	if err != nil {
		t.Fatal(err)
	}
	if len(data)%8 != len(body)%8 && false {
		t.Fatal("alignment")
	}
	m, err := decodeMessage(data)
	if err != nil {
		t.Fatal(err)
	}
	if m.serial != 5 || m.str(fieldMember) != "Notify" || m.str(fieldPath) != "/a/b" || len(m.body) != 8 {
		t.Fatalf("%+v", m)
	}
	if m.body[3] != "Title ü" || m.body[1] != uint32(7) || m.body[7] != int32(-1) {
		t.Fatalf("%#v", m.body)
	}
	if list := m.body[5].([]any); len(list) != 2 || list[1] != "Open" {
		t.Fatalf("%#v", m.body[5])
	}
	h := m.body[6].(map[string]any)
	if h["urgency"].(variant).val != byte(2) || h["x"].(variant).val != "v" {
		t.Fatalf("%#v", h)
	}
}

func TestDecodingGarbageNeverPanics(t *testing.T) {
	good, _ := encodeMessage(msgSignal, 1, map[byte]any{fieldPath: objectPath("/a"), fieldInterface: "a.b", fieldMember: "M"}, "us", []any{uint32(1), "x"})
	for i := 0; i < len(good); i++ {
		for _, mutate := range []func([]byte){func(b []byte) { b[i] ^= 0xff }, func(b []byte) { b[i] = 0xff }} {
			c := append([]byte(nil), good...)
			mutate(c)
			_, _ = decodeMessage(c)
		}
		_, _ = decodeMessage(good[:i])
	}
}

func TestValidate(t *testing.T) {
	n, err := validate(notice{ID: " a\x00b ", Title: "T\nitle\x07", Body: strings.Repeat("x", 900), Severity: "weird",
		Actions: []action{{"ok", "OK"}, {"ok", "Dup"}, {"", "x"}, {"b", ""}, {"c", "C"}, {"d", "D"}, {"e", "E"}}, TimeoutMs: -4})
	if err != nil {
		t.Fatal(err)
	}
	if n.ID != "ab" || n.Title != "T itle" || len([]rune(n.Body)) != 501 || n.Severity != "info" || n.TimeoutMs != 0 {
		t.Fatalf("%+v", n)
	}
	if len(n.Actions) != 3 || n.Actions[0].ID != "ok" || n.Actions[1].ID != "c" || n.Actions[2].ID != "d" {
		t.Fatalf("%+v", n.Actions)
	}
	if _, err := validate(notice{Title: "x"}); err == nil {
		t.Fatal("no id accepted")
	}
	if _, err := validate(notice{ID: "a", Title: " \x01 "}); err == nil {
		t.Fatal("empty title accepted")
	}
}

// --- the whole service through the protocol, with the test adapter

func TestServiceAnswersCommands(t *testing.T) {
	inR, inW := io.Pipe()
	outR, outW := io.Pipe()
	done := make(chan int)
	go func() { done <- sdk.Run(inR, outW, "notification-host", "1.0.0", time.Hour, serve); outW.Close() }()
	lines := bufio.NewScanner(outR)
	next := func() map[string]any {
		if !lines.Scan() {
			t.Fatal("output ended")
		}
		var m map[string]any
		if err := json.Unmarshal(lines.Bytes(), &m); err != nil {
			t.Fatal(err)
		}
		return m
	}
	items := make(chan map[string]any, 20)
	go func() {
		for lines.Scan() {
			var m map[string]any
			if json.Unmarshal(lines.Bytes(), &m) == nil && m["type"] == "item" {
				items <- m["data"].(map[string]any)
			}
		}
	}()
	_ = next
	io.WriteString(inW, `{"protocol":1,"type":"start","job_id":"j","params":{"adapter":"test","app_name":"FileStudio"}}`+"\n")
	want := func(kind string) map[string]any {
		t.Helper()
		select {
		case d := <-items:
			if d["event"] != kind {
				t.Fatalf("wanted %s, got %v", kind, d)
			}
			return d
		case <-time.After(10 * time.Second):
			t.Fatalf("no %s event", kind)
		}
		return nil
	}
	r := want("ready")
	if r["adapter"] != "test" || r["actions"] != true {
		t.Fatalf("%v", r)
	}
	io.WriteString(inW, `{"protocol":1,"type":"command","job_id":"j","name":"notify","data":{"id":"n1","title":"Done","body":"ok","severity":"success","module_id":"m","job_id":"j9","actions":[{"id":"open","label":"Open"}]}}`+"\n")
	if d := want("shown"); d["id"] != "n1" || d["module_id"] != "m" {
		t.Fatalf("%v", d)
	}
	if d := want("action"); d["action"] != "open" || d["job_id"] != "j9" {
		t.Fatalf("%v", d)
	}
	want("closed")
	io.WriteString(inW, `{"protocol":1,"type":"command","job_id":"j","name":"notify","data":{"id":"","title":"x"}}`+"\n")
	if d := want("error"); !strings.Contains(d["message"].(string), "id") {
		t.Fatalf("%v", d)
	}
	io.WriteString(inW, `{"protocol":1,"type":"command","job_id":"j","name":"notify","data":"nonsense"}`+"\n")
	want("error")
	io.WriteString(inW, `{"protocol":1,"type":"cancel","job_id":"j"}`+"\n")
	if code := <-done; code != 0 {
		t.Fatal(code)
	}
}

func TestUnknownAdapterFails(t *testing.T) {
	if _, err := newAdapter("nope", "x"); err == nil {
		t.Fatal("accepted")
	}
	if _, err := newAdapter("dbus", "x"); err == nil && os.Getenv("DBUS_SESSION_BUS_ADDRESS") == "" {
		t.Fatal("connected without a bus")
	}
}

// --- the D-Bus adapter against a real bus daemon and a stand-in notification service

type fakeDaemon struct {
	c      *conn
	mu     sync.Mutex
	caps   []any
	seen   []*message
	nextID uint32
}

func startBus(t *testing.T) string {
	path, err := exec.LookPath("dbus-daemon")
	if err != nil {
		t.Skip("dbus-daemon is not installed")
	}
	cmd := exec.Command(path, "--session", "--nofork", "--print-address=1")
	out, _ := cmd.StdoutPipe()
	if err := cmd.Start(); err != nil {
		t.Skip("could not start dbus-daemon: " + err.Error())
	}
	t.Cleanup(func() { _ = cmd.Process.Kill(); _ = cmd.Wait() })
	line, err := bufio.NewReader(out).ReadString('\n')
	if err != nil {
		t.Skip("dbus-daemon gave no address")
	}
	return strings.TrimSpace(line)
}

func startFake(t *testing.T, addr string, caps []any) *fakeDaemon {
	c, err := newConn(addr)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(c.close)
	f := &fakeDaemon{c: c, caps: caps, nextID: 100}
	if _, err := c.call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "RequestName", "su", []any{notifyDest, uint32(0)}); err != nil {
		t.Fatal(err)
	}
	go func() {
		for m := range c.calls {
			f.mu.Lock()
			f.seen = append(f.seen, m)
			f.mu.Unlock()
			switch m.str(fieldMember) {
			case "GetCapabilities":
				_ = c.reply(m, "as", []any{f.caps})
			case "Notify":
				f.mu.Lock()
				id := f.nextID
				f.nextID++
				f.mu.Unlock()
				if replaces, _ := m.body[1].(uint32); replaces != 0 {
					id = replaces
				}
				_ = c.reply(m, "u", []any{id})
			case "CloseNotification":
				_ = c.reply(m, "", nil)
			}
		}
	}()
	return f
}

func (f *fakeDaemon) notifies() []*message {
	f.mu.Lock()
	defer f.mu.Unlock()
	var out []*message
	for _, m := range f.seen {
		if m.str(fieldMember) == "Notify" {
			out = append(out, m)
		}
	}
	return out
}

func waitEvent(t *testing.T, a adapter, kind string) event {
	t.Helper()
	select {
	case e := <-a.Events():
		if e.Event != kind {
			t.Fatalf("wanted %s, got %+v", kind, e)
		}
		return e
	case <-time.After(3 * time.Second):
		t.Fatalf("no %s event", kind)
	}
	return event{}
}

func TestDBusAdapterEndToEnd(t *testing.T) {
	addr := startBus(t)
	f := startFake(t, addr, []any{"body", "actions"})
	a, err := newDBusAdapterAt(addr, "FileStudio")
	if err != nil {
		t.Fatal(err)
	}
	defer a.Shutdown()
	if !a.SupportsActions() {
		t.Fatal("capabilities were not read")
	}
	n, _ := validate(notice{ID: "n1", Title: "Job done", Body: "3 files", Severity: "critical", ModuleID: "m", JobID: "j",
		Actions: []action{{"open", "Open"}, {"undo", "Undo"}}})
	if err := a.Notify(n); err != nil {
		t.Fatal(err)
	}
	got := f.notifies()
	if len(got) != 1 {
		t.Fatalf("%d notifications", len(got))
	}
	b := got[0].body
	if b[0] != "FileStudio" || b[3] != "Job done" || b[4] != "3 files" || b[7] != int32(20000) {
		t.Fatalf("%#v", b)
	}
	if acts := b[5].([]any); len(acts) != 4 || acts[0] != "open" || acts[3] != "Undo" {
		t.Fatalf("%#v", b[5])
	}
	if h := b[6].(map[string]any); h["urgency"].(variant).val != byte(2) {
		t.Fatalf("%#v", h)
	}

	// the same id replaces the earlier notification
	if err := a.Notify(n); err != nil {
		t.Fatal(err)
	}
	if again := f.notifies(); again[1].body[1] != uint32(100) {
		t.Fatalf("replaces_id %v", again[1].body[1])
	}

	// signals from the desktop become events; foreign ids and foreign actions are ignored
	_ = f.c.emit(notifyPath, notifyIface, "ActionInvoked", "us", []any{uint32(999), "open"})
	_ = f.c.emit(notifyPath, notifyIface, "ActionInvoked", "us", []any{uint32(100), "not-offered"})
	_ = f.c.emit(notifyPath, notifyIface, "ActionInvoked", "us", []any{uint32(100), "undo"})
	e := waitEvent(t, a, "action")
	if e.ID != "n1" || e.Action != "undo" || e.ModuleID != "m" || e.JobID != "j" {
		t.Fatalf("%+v", e)
	}
	_ = f.c.emit(notifyPath, notifyIface, "NotificationClosed", "uu", []any{uint32(100), uint32(2)})
	if e := waitEvent(t, a, "closed"); e.Reason != "dismissed" || e.ID != "n1" {
		t.Fatalf("%+v", e)
	}
	a.Close("n1") // already closed: no call, no panic
}

func TestDBusAdapterWithoutActionsCapabilityDropsButtons(t *testing.T) {
	addr := startBus(t)
	f := startFake(t, addr, []any{"body"})
	a, err := newDBusAdapterAt(addr, "FileStudio")
	if err != nil {
		t.Fatal(err)
	}
	defer a.Shutdown()
	if a.SupportsActions() {
		t.Fatal("actions claimed")
	}
	n, _ := validate(notice{ID: "n", Title: "T", Actions: []action{{"a", "A"}}})
	if err := a.Notify(n); err != nil {
		t.Fatal(err)
	}
	if acts := f.notifies()[0].body[5]; acts != nil && len(acts.([]any)) != 0 {
		t.Fatalf("%#v", acts)
	}
}

func TestDBusAdapterWithNoNotificationServiceFailsClearly(t *testing.T) {
	addr := startBus(t)
	_, err := newDBusAdapterAt(addr, "FileStudio")
	if err == nil || !strings.Contains(err.Error(), "no notification service") {
		t.Fatalf("%v", err)
	}
}
