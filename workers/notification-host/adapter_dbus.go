package main

import (
	"errors"
	"strings"
	"sync"
)

// Linux and other freedesktop desktops: org.freedesktop.Notifications on the session bus.

const (
	notifyDest  = "org.freedesktop.Notifications"
	notifyPath  = "/org/freedesktop/Notifications"
	notifyIface = "org.freedesktop.Notifications"
)

type dbusAdapter struct {
	c       *conn
	app     string
	actions bool
	events  chan event
	mu      sync.Mutex
	ids     map[uint32]notice // system id -> our notice
	byOurs  map[string]uint32
	stop    chan struct{}
}

func newDBusAdapter(app string) (adapter, error) {
	addr, err := busAddress()
	if err != nil {
		return nil, err
	}
	return newDBusAdapterAt(addr, app)
}

func newDBusAdapterAt(addr, app string) (*dbusAdapter, error) {
	c, err := newConn(addr)
	if err != nil {
		return nil, err
	}
	a := &dbusAdapter{c: c, app: app, events: make(chan event, 64), ids: map[uint32]notice{}, byOurs: map[string]uint32{}, stop: make(chan struct{})}
	caps, err := c.call(notifyDest, notifyPath, notifyIface, "GetCapabilities", "", nil)
	if err != nil {
		c.close()
		return nil, errors.New("no notification service is running on this desktop (" + err.Error() + ")")
	}
	if len(caps.body) > 0 {
		if list, ok := caps.body[0].([]any); ok {
			for _, v := range list {
				if s, _ := v.(string); s == "actions" {
					a.actions = true
				}
			}
		}
	}
	for _, member := range []string{"ActionInvoked", "NotificationClosed"} {
		rule := "type='signal',interface='" + notifyIface + "',member='" + member + "'"
		if _, err := c.call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "AddMatch", "s", []any{rule}); err != nil {
			c.close()
			return nil, err
		}
	}
	go a.signals()
	return a, nil
}

func (a *dbusAdapter) Name() string          { return "dbus" }
func (a *dbusAdapter) SupportsActions() bool { return a.actions }
func (a *dbusAdapter) Events() <-chan event  { return a.events }

func (a *dbusAdapter) Notify(n notice) error {
	urgency := byte(1)
	timeout := int32(n.TimeoutMs)
	if timeout == 0 {
		timeout = -1 // the notification service decides
	}
	switch n.Severity {
	case "critical":
		urgency = 2
		if n.TimeoutMs == 0 {
			timeout = 20_000 // not "never": a forgotten notification would sit there for good
		}
	case "info":
		urgency = 0
	}
	var acts []any
	if a.actions {
		for _, x := range n.Actions {
			acts = append(acts, x.ID, x.Label)
		}
	}
	hints := map[string]any{"urgency": variant{"y", urgency}, "desktop-entry": variant{"s", "filestudio"}}
	a.mu.Lock()
	replaces := a.byOurs[n.ID] // the same id updates the notification instead of stacking another
	a.mu.Unlock()
	reply, err := a.c.call(notifyDest, notifyPath, notifyIface, "Notify", "susssasa{sv}i",
		[]any{a.app, replaces, "", n.Title, n.Body, acts, hints, timeout})
	if err != nil {
		return err
	}
	if len(reply.body) == 0 {
		return errors.New("the notification service gave an unexpected answer")
	}
	id, ok := reply.body[0].(uint32)
	if !ok {
		return errors.New("the notification service gave an unexpected answer")
	}
	a.mu.Lock()
	a.ids[id] = n
	a.byOurs[n.ID] = id
	a.mu.Unlock()
	return nil
}

func (a *dbusAdapter) Close(id string) {
	a.mu.Lock()
	sys, ok := a.byOurs[id]
	a.mu.Unlock()
	if ok {
		_, _ = a.c.call(notifyDest, notifyPath, notifyIface, "CloseNotification", "u", []any{sys})
	}
}

func (a *dbusAdapter) signals() {
	for {
		select {
		case m := <-a.c.signals:
			a.handle(m)
		case <-a.c.closed:
			a.emit(event{Event: "error", Message: "the D-Bus connection was lost"})
			return
		case <-a.stop:
			return
		}
	}
}

func (a *dbusAdapter) handle(m *message) {
	if m.str(fieldInterface) != notifyIface || len(m.body) == 0 {
		return
	}
	sysID, _ := m.body[0].(uint32)
	a.mu.Lock()
	n, ok := a.ids[sysID]
	a.mu.Unlock()
	if !ok {
		return // somebody else's notification
	}
	switch m.str(fieldMember) {
	case "ActionInvoked":
		if len(m.body) > 1 {
			key, _ := m.body[1].(string)
			if strings.TrimSpace(key) != "" {
				for _, x := range n.Actions { // only an action we offered counts
					if x.ID == key {
						a.emit(event{Event: "action", ID: n.ID, Action: key, ModuleID: n.ModuleID, JobID: n.JobID})
					}
				}
			}
		}
	case "NotificationClosed":
		reason := "undefined"
		if len(m.body) > 1 {
			if r, _ := m.body[1].(uint32); r >= 1 && r <= 3 {
				reason = []string{"", "expired", "dismissed", "closed"}[r]
			}
		}
		a.mu.Lock()
		delete(a.ids, sysID)
		if a.byOurs[n.ID] == sysID {
			delete(a.byOurs, n.ID)
		}
		a.mu.Unlock()
		a.emit(event{Event: "closed", ID: n.ID, Reason: reason, ModuleID: n.ModuleID, JobID: n.JobID})
	}
}

func (a *dbusAdapter) emit(e event) {
	select {
	case a.events <- e:
	default: // the shell is not reading: drop rather than block the bus
	}
}

func (a *dbusAdapter) Shutdown() {
	select {
	case <-a.stop:
	default:
		close(a.stop)
	}
	a.c.close()
}
