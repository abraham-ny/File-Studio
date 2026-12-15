package main

// A small D-Bus client: just enough of the wire protocol to talk to org.freedesktop.Notifications on the session
// bus (SASL EXTERNAL authentication, method calls, replies and signals). It has no dependencies and no cgo, and it
// does not use notify-send or any other command-line tool. Types supported: y b i u s o g v a ( ) { }.

import (
	"bufio"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	msgMethodCall   = 1
	msgMethodReturn = 2
	msgError        = 3
	msgSignal       = 4

	fieldPath        = 1
	fieldInterface   = 2
	fieldMember      = 3
	fieldErrorName   = 4
	fieldReplySerial = 5
	fieldDestination = 6
	fieldSender      = 7
	fieldSignature   = 8

	maxMessage = 1 << 20
)

type variant struct {
	sig string
	val any
}

type message struct {
	typ    byte
	serial uint32
	fields map[byte]any
	body   []any
}

func (m *message) str(code byte) string {
	s, _ := m.fields[code].(string)
	return s
}

// ---- encoding

type writer struct{ b []byte }

func (w *writer) align(n int) {
	for len(w.b)%n != 0 {
		w.b = append(w.b, 0)
	}
}

func (w *writer) u32(v uint32) {
	w.align(4)
	w.b = binary.LittleEndian.AppendUint32(w.b, v)
}

func (w *writer) str(s string) {
	w.u32(uint32(len(s)))
	w.b = append(w.b, s...)
	w.b = append(w.b, 0)
}

func (w *writer) sig(s string) {
	w.b = append(w.b, byte(len(s)))
	w.b = append(w.b, s...)
	w.b = append(w.b, 0)
}

// sigLen is the length of the first complete type in s.
func sigLen(s string) int {
	if s == "" {
		return 0
	}
	switch s[0] {
	case 'a':
		return 1 + sigLen(s[1:])
	case '(', '{':
		closer := byte(')')
		if s[0] == '{' {
			closer = '}'
		}
		n := 1
		for n < len(s) && s[n] != closer {
			n += sigLen(s[n:])
		}
		return n + 1
	}
	return 1
}

func alignOf(c byte) int {
	switch c {
	case 'y', 'g', 'v':
		return 1
	case 'n', 'q':
		return 2
	case 'b', 'i', 'u', 's', 'o', 'a':
		return 4
	}
	return 8
}

func (w *writer) value(sig string, v any) error {
	switch sig[0] {
	case 'y':
		b, ok := v.(byte)
		if !ok {
			return errors.New("dbus: expected byte")
		}
		w.b = append(w.b, b)
	case 'b':
		x, _ := v.(bool)
		if x {
			w.u32(1)
		} else {
			w.u32(0)
		}
	case 'i':
		x, ok := v.(int32)
		if !ok {
			return errors.New("dbus: expected int32")
		}
		w.u32(uint32(x))
	case 'u':
		x, ok := v.(uint32)
		if !ok {
			return errors.New("dbus: expected uint32")
		}
		w.u32(x)
	case 's', 'o':
		x, ok := v.(string)
		if !ok {
			return errors.New("dbus: expected string")
		}
		w.str(x)
	case 'g':
		x, ok := v.(string)
		if !ok {
			return errors.New("dbus: expected signature")
		}
		w.sig(x)
	case 'v':
		x, ok := v.(variant)
		if !ok {
			return errors.New("dbus: expected variant")
		}
		w.sig(x.sig)
		return w.value(x.sig, x.val)
	case 'a':
		elem := sig[1 : 1+sigLen(sig[1:])]
		w.align(4)
		lenAt := len(w.b)
		w.b = append(w.b, 0, 0, 0, 0)
		w.align(alignOf(elem[0]))
		start := len(w.b)
		switch items := v.(type) {
		case []any:
			for _, it := range items {
				if err := w.value(elem, it); err != nil {
					return err
				}
			}
		case map[string]any:
			if elem[0] != '{' {
				return errors.New("dbus: a map needs a dict entry type")
			}
			for k, val := range items {
				w.align(8)
				w.str(k)
				if err := w.value(elem[2:len(elem)-1], val); err != nil {
					return err
				}
			}
		default:
			return errors.New("dbus: expected array")
		}
		binary.LittleEndian.PutUint32(w.b[lenAt:], uint32(len(w.b)-start))
	case '(':
		w.align(8)
		items, ok := v.([]any)
		if !ok {
			return errors.New("dbus: expected struct")
		}
		rest := sig[1 : len(sig)-1]
		for i := 0; rest != ""; i++ {
			n := sigLen(rest)
			if i >= len(items) {
				return errors.New("dbus: struct too short")
			}
			if err := w.value(rest[:n], items[i]); err != nil {
				return err
			}
			rest = rest[n:]
		}
	default:
		return fmt.Errorf("dbus: unsupported type %q", sig[0])
	}
	return nil
}

func encodeBody(sig string, vals []any) ([]byte, error) {
	w := &writer{}
	for i := 0; sig != ""; i++ {
		n := sigLen(sig)
		if i >= len(vals) {
			return nil, errors.New("dbus: too few arguments")
		}
		if err := w.value(sig[:n], vals[i]); err != nil {
			return nil, err
		}
		sig = sig[n:]
	}
	return w.b, nil
}

func encodeMessage(typ byte, serial uint32, fields map[byte]any, sig string, vals []any) ([]byte, error) {
	body, err := encodeBody(sig, vals)
	if err != nil {
		return nil, err
	}
	if sig != "" {
		fields[fieldSignature] = sigString(sig)
	}
	h := &writer{b: []byte{'l', typ, 0, 1}}
	h.b = binary.LittleEndian.AppendUint32(h.b, uint32(len(body)))
	h.b = binary.LittleEndian.AppendUint32(h.b, serial)
	h.align(4)
	lenAt := len(h.b)
	h.b = append(h.b, 0, 0, 0, 0)
	h.align(8)
	start := len(h.b)
	for code, v := range fields {
		h.align(8)
		h.b = append(h.b, code)
		switch x := v.(type) {
		case objectPath:
			h.sig("o")
			h.str(string(x))
		case sigString:
			h.sig("g")
			h.sig(string(x))
		case uint32:
			h.sig("u")
			h.u32(x)
		default:
			h.sig("s")
			h.str(v.(string))
		}
	}
	binary.LittleEndian.PutUint32(h.b[lenAt:], uint32(len(h.b)-start))
	h.align(8)
	return append(h.b, body...), nil
}

type objectPath string
type sigString string

// ---- decoding

type reader struct {
	b   []byte
	p   int
	err error
}

func (r *reader) fail() {
	if r.err == nil {
		r.err = errors.New("dbus: truncated or malformed message")
	}
}

func (r *reader) align(n int) {
	for r.p%n != 0 {
		r.p++
	}
}

func (r *reader) u32() uint32 {
	r.align(4)
	if r.p+4 > len(r.b) {
		r.fail()
		return 0
	}
	v := binary.LittleEndian.Uint32(r.b[r.p:])
	r.p += 4
	return v
}

func (r *reader) bytes(n int) []byte {
	if n < 0 || r.p+n > len(r.b) {
		r.fail()
		return nil
	}
	out := r.b[r.p : r.p+n]
	r.p += n
	return out
}

func (r *reader) str() string {
	n := int(r.u32())
	s := string(r.bytes(n))
	r.bytes(1)
	return s
}

func (r *reader) sig() string {
	n := r.bytes(1)
	if n == nil {
		return ""
	}
	s := string(r.bytes(int(n[0])))
	r.bytes(1)
	return s
}

func (r *reader) value(sig string, depth int) any {
	if r.err != nil || depth > 16 || sig == "" {
		r.fail()
		return nil
	}
	switch sig[0] {
	case 'y':
		if b := r.bytes(1); b != nil {
			return b[0]
		}
	case 'b':
		return r.u32() != 0
	case 'i':
		return int32(r.u32())
	case 'u':
		return r.u32()
	case 's', 'o':
		return r.str()
	case 'g':
		return r.sig()
	case 'v':
		s := r.sig()
		return variant{s, r.value(s, depth+1)}
	case 'a':
		elem := sig[1 : 1+sigLen(sig[1:])]
		n := int(r.u32())
		r.align(alignOf(elem[0]))
		end := r.p + n
		if n < 0 || end > len(r.b) {
			r.fail()
			return nil
		}
		if elem[0] == '{' && elem[1] == 's' {
			m := map[string]any{}
			for r.p < end && r.err == nil {
				r.align(8)
				k := r.str()
				m[k] = r.value(elem[2:len(elem)-1], depth+1)
			}
			return m
		}
		var items []any
		for r.p < end && r.err == nil {
			items = append(items, r.value(elem, depth+1))
		}
		return items
	case '(', '{':
		r.align(8)
		var items []any
		rest := sig[1 : len(sig)-1]
		for rest != "" && r.err == nil {
			n := sigLen(rest)
			items = append(items, r.value(rest[:n], depth+1))
			rest = rest[n:]
		}
		return items
	default:
		r.fail()
	}
	return nil
}

func decodeMessage(data []byte) (*message, error) {
	if len(data) < 16 || data[0] != 'l' {
		return nil, errors.New("dbus: unsupported or short message")
	}
	bodyLen := binary.LittleEndian.Uint32(data[4:])
	m := &message{typ: data[1], serial: binary.LittleEndian.Uint32(data[8:]), fields: map[byte]any{}}
	r := &reader{b: data, p: 12}
	fieldsLen := int(r.u32())
	r.align(8)
	end := r.p + fieldsLen
	if fieldsLen < 0 || end > len(data) {
		return nil, errors.New("dbus: bad header")
	}
	for r.p < end && r.err == nil {
		r.align(8)
		code := r.bytes(1)
		if code == nil {
			break
		}
		s := r.sig()
		m.fields[code[0]] = r.value(s, 1)
	}
	if r.err != nil {
		return nil, r.err
	}
	r.p = end
	r.align(8)
	if sig := m.str(fieldSignature); sig != "" {
		body := &reader{b: data[:min(len(data), r.p+int(bodyLen))], p: r.p}
		for rest := sig; rest != "" && body.err == nil; {
			n := sigLen(rest)
			m.body = append(m.body, body.value(rest[:n], 0))
			rest = rest[n:]
		}
		if body.err != nil {
			return nil, body.err
		}
	}
	return m, nil
}

// ---- connection

type conn struct {
	c       net.Conn
	wmu     sync.Mutex
	mu      sync.Mutex
	serial  uint32
	pending map[uint32]chan *message
	signals chan *message
	calls   chan *message // method calls from other peers (used when acting as a service)
	closed  chan struct{}
}

// busAddress finds the session bus: the environment first, then the usual per-user socket.
func busAddress() (string, error) {
	if a := os.Getenv("DBUS_SESSION_BUS_ADDRESS"); a != "" {
		return a, nil
	}
	p := fmt.Sprintf("/run/user/%d/bus", os.Getuid())
	if _, err := os.Stat(p); err == nil {
		return "unix:path=" + p, nil
	}
	return "", errors.New("no D-Bus session bus was found (DBUS_SESSION_BUS_ADDRESS is not set)")
}

func dialAddress(addr string) (net.Conn, error) {
	for _, one := range strings.Split(addr, ";") {
		if !strings.HasPrefix(one, "unix:") {
			continue
		}
		var path, abstract string
		for _, kv := range strings.Split(one[5:], ",") {
			switch {
			case strings.HasPrefix(kv, "path="):
				path = kv[5:]
			case strings.HasPrefix(kv, "abstract="):
				abstract = "@" + kv[9:]
			}
		}
		target := path
		if target == "" {
			target = abstract
		}
		if target == "" {
			continue
		}
		if c, err := net.DialTimeout("unix", target, 3*time.Second); err == nil {
			return c, nil
		}
	}
	return nil, errors.New("could not connect to the D-Bus session bus")
}

func newConn(addr string) (*conn, error) {
	nc, err := dialAddress(addr)
	if err != nil {
		return nil, err
	}
	_ = nc.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := nc.Write([]byte{0}); err != nil {
		nc.Close()
		return nil, err
	}
	uid := hex.EncodeToString([]byte(strconv.Itoa(os.Getuid())))
	if _, err := fmt.Fprintf(nc, "AUTH EXTERNAL %s\r\n", uid); err != nil {
		nc.Close()
		return nil, err
	}
	br := bufio.NewReader(nc)
	line, err := br.ReadString('\n')
	if err != nil || !strings.HasPrefix(line, "OK") {
		nc.Close()
		return nil, errors.New("D-Bus authentication was refused")
	}
	if _, err := nc.Write([]byte("BEGIN\r\n")); err != nil {
		nc.Close()
		return nil, err
	}
	_ = nc.SetDeadline(time.Time{})
	c := &conn{c: nc, pending: map[uint32]chan *message{}, signals: make(chan *message, 64), calls: make(chan *message, 64), closed: make(chan struct{})}
	go c.readLoop(br)
	if _, err := c.call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "Hello", "", nil); err != nil {
		c.close()
		return nil, err
	}
	return c, nil
}

func (c *conn) close() { _ = c.c.Close() }

func (c *conn) readLoop(r io.Reader) {
	defer close(c.closed)
	for {
		head := make([]byte, 16)
		if _, err := io.ReadFull(r, head); err != nil {
			return
		}
		bodyLen := binary.LittleEndian.Uint32(head[4:])
		fieldsLen := binary.LittleEndian.Uint32(head[12:])
		total := 16 + (uint64(fieldsLen)+7)/8*8 + uint64(bodyLen)
		if head[0] != 'l' || total > maxMessage {
			if os.Getenv("FS_DBUS_DEBUG") != "" {
				fmt.Fprintf(os.Stderr, "dbus: dropping connection, head %v total %d\n", head, total)
			}
			return // not something this client understands: drop the connection
		}
		data := make([]byte, total)
		copy(data, head)
		if _, err := io.ReadFull(r, data[16:]); err != nil {
			return
		}
		m, err := decodeMessage(data)
		if err != nil {
			continue
		}
		switch m.typ {
		case msgMethodReturn, msgError:
			serial, _ := m.fields[fieldReplySerial].(uint32)
			c.mu.Lock()
			ch := c.pending[serial]
			delete(c.pending, serial)
			c.mu.Unlock()
			if ch != nil {
				ch <- m
			}
		case msgSignal:
			select {
			case c.signals <- m:
			default: // nobody is listening fast enough: drop rather than block the bus
			}
		case msgMethodCall:
			select {
			case c.calls <- m:
			default:
			}
		}
	}
}

func (c *conn) send(typ byte, fields map[byte]any, sig string, vals []any) (uint32, error) {
	c.mu.Lock()
	c.serial++
	serial := c.serial
	c.mu.Unlock()
	data, err := encodeMessage(typ, serial, fields, sig, vals)
	if err != nil {
		return 0, err
	}
	c.wmu.Lock()
	defer c.wmu.Unlock()
	_, err = c.c.Write(data)
	return serial, err
}

// call makes a method call and waits for the answer.
func (c *conn) call(dest, path, iface, member, sig string, vals []any) (*message, error) {
	fields := map[byte]any{fieldPath: objectPath(path), fieldMember: member, fieldDestination: dest}
	if iface != "" {
		fields[fieldInterface] = iface
	}
	ch := make(chan *message, 1)
	c.mu.Lock()
	next := c.serial + 1
	c.pending[next] = ch
	c.mu.Unlock()
	serial, err := c.send(msgMethodCall, fields, sig, vals)
	if err != nil {
		return nil, err
	}
	if serial != next { // another goroutine sent in between; re-key
		c.mu.Lock()
		delete(c.pending, next)
		c.pending[serial] = ch
		c.mu.Unlock()
	}
	select {
	case m := <-ch:
		if m.typ == msgError {
			text := m.str(fieldErrorName)
			if len(m.body) > 0 {
				if s, ok := m.body[0].(string); ok {
					text += ": " + s
				}
			}
			return nil, errors.New(text)
		}
		return m, nil
	case <-time.After(5 * time.Second):
		c.mu.Lock()
		delete(c.pending, serial)
		c.mu.Unlock()
		return nil, errors.New("D-Bus call timed out: " + member)
	case <-c.closed:
		return nil, errors.New("the D-Bus connection closed")
	}
}

// reply answers a method call (used by the test notification service).
func (c *conn) reply(to *message, sig string, vals []any) error {
	_, err := c.send(msgMethodReturn, map[byte]any{fieldReplySerial: to.serial, fieldDestination: to.str(fieldSender)}, sig, vals)
	return err
}

// emit sends a signal to whoever matched it.
func (c *conn) emit(path, iface, member, sig string, vals []any) error {
	_, err := c.send(msgSignal, map[byte]any{fieldPath: objectPath(path), fieldInterface: iface, fieldMember: member}, sig, vals)
	return err
}
