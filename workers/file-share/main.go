// Shares folders read-only with other devices on the local network, through a small web page.
// Only this computer and private network addresses are served, folders are chosen by the person,
// and a secret access key is required unless the person turned that off.
package main

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync/atomic"
	"time"

	"github.com/abraham-ny/File-Studio/workers/fsops"
	"github.com/abraham-ny/File-Studio/workers/sdk"
)

type request struct {
	fsops.Common
	Shares []struct {
		Path string `json:"path"`
		Name string `json:"name"`
	} `json:"shares"`
	Options struct {
		Port            int    `json:"port"`
		RequireKey      *bool  `json:"require_key"`
		AutoStopMinutes int    `json:"auto_stop_minutes"`
		IncludeHidden   bool   `json:"include_hidden"`
		LocalName       string `json:"local_name"`
	} `json:"options"`
}

func main() { sdk.Main("file-share", "1.0.0", run) }

func newKey() (string, error) {
	b := make([]byte, 12)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	return base64.RawURLEncoding.EncodeToString(b), nil
}

// lanAddresses lists this computer's private IPv4 addresses, home networks first.
func lanAddresses() []net.IP {
	var out []net.IP
	ifaces, _ := net.Interfaces()
	for _, ifc := range ifaces {
		if ifc.Flags&net.FlagUp == 0 || ifc.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, _ := ifc.Addrs()
		for _, a := range addrs {
			if n, ok := a.(*net.IPNet); ok {
				if v4 := n.IP.To4(); v4 != nil && v4.IsPrivate() {
					out = append(out, v4)
				}
			}
		}
	}
	rank := func(ip net.IP) int {
		switch {
		case ip[0] == 192:
			return 0
		case ip[0] == 10:
			return 1
		}
		return 2
	}
	sort.SliceStable(out, func(i, j int) bool { return rank(out[i]) < rank(out[j]) })
	return out
}

func buildShares(r *request) ([]share, error) {
	if len(r.Shares) == 0 {
		return nil, errors.New("choose at least one folder to share")
	}
	if len(r.Shares) > 50 {
		return nil, errors.New("at most 50 folders can be shared at once")
	}
	var out []share
	used := map[string]bool{}
	for _, s := range r.Shares {
		if !filepath.IsAbs(s.Path) {
			return nil, fmt.Errorf("%q is not an absolute folder path", s.Path)
		}
		root, err := filepath.EvalSymlinks(filepath.Clean(s.Path))
		if err != nil {
			return nil, fmt.Errorf("%s is not available", s.Path)
		}
		if info, err := os.Stat(root); err != nil || !info.IsDir() {
			return nil, fmt.Errorf("%s is not a folder", s.Path)
		}
		if filepath.Dir(root) == root {
			return nil, fmt.Errorf("%s is a whole drive. Share a folder inside it instead", s.Path)
		}
		name := strings.TrimSpace(s.Name)
		if name == "" {
			name = filepath.Base(root)
		}
		name = strings.Map(func(c rune) rune {
			if c < 0x20 || strings.ContainsRune(`/\:*?"<>|`, c) {
				return '_'
			}
			return c
		}, name)
		unique := name
		for i := 2; used[strings.ToLower(unique)]; i++ {
			unique = name + " (" + strconv.Itoa(i) + ")"
		}
		used[strings.ToLower(unique)] = true
		out = append(out, share{Name: unique, Root: root})
	}
	return out, nil
}

func run(ctx context.Context, report *sdk.Reporter, params json.RawMessage) (map[string]any, error) {
	var r request
	if err := json.Unmarshal(params, &r); err != nil {
		return nil, err
	}
	shares, err := buildShares(&r)
	if err != nil {
		return nil, err
	}
	ignore, _ := fsops.NewMatcher(r.Ignore)
	key := ""
	if r.Options.RequireKey == nil || *r.Options.RequireKey {
		if key, err = newKey(); err != nil {
			return nil, err
		}
	}
	var requests, sent atomic.Int64
	srv := newServer(config{Shares: shares, Key: key, IncludeHidden: r.Options.IncludeHidden, Ignore: ignore,
		OnAccess: func(client, method, p string, status int, n int64) {
			requests.Add(1)
			sent.Add(n)
			report.Item(map[string]any{"kind": "access", "time": time.Now().UnixMilli(), "client": client, "method": method,
				"path": p, "status": status, "bytes": n})
		}})
	httpServer := &http.Server{Handler: srv, ReadHeaderTimeout: 10 * time.Second, IdleTimeout: time.Minute, MaxHeaderBytes: 16 << 10}

	port := r.Options.Port
	if port < 0 || port > 65535 {
		return nil, errors.New("the port must be between 0 and 65535")
	}
	var ln net.Listener
	for try := 0; try < 20; try++ {
		p := port
		if port != 0 {
			p = port + try
		}
		if p > 65535 {
			break
		}
		if ln, err = net.Listen("tcp4", ":"+strconv.Itoa(p)); err == nil {
			break
		}
	}
	if ln == nil {
		return nil, fmt.Errorf("could not open a port: %v", err)
	}
	actual := ln.Addr().(*net.TCPAddr).Port
	if port != 0 && actual != port {
		report.Warning(fmt.Sprintf("Port %d was in use, so port %d is used instead.", port, actual))
	}
	go func() { _ = httpServer.Serve(ln) }()

	query := ""
	if key != "" {
		query = "/?k=" + key
	}
	var urls []map[string]any
	for _, ip := range lanAddresses() {
		urls = append(urls, map[string]any{"label": "Address", "url": fmt.Sprintf("http://%s:%d%s", ip, actual, query)})
	}
	item := map[string]any{"kind": "server", "port": actual, "key": key, "urls": urls, "shares": shareNames(shares)}
	if len(urls) > 0 {
		qr, err := qrEncode(urls[0]["url"].(string))
		if err != nil {
			report.Warning("No QR code: " + err.Error())
		} else {
			item["qr"] = qrRows(qr)
		}
	} else {
		report.Warning("No local network address was found. Connect to Wi-Fi or a network cable; only this computer can open the share for now.")
	}
	if name := strings.ToLower(strings.TrimSpace(r.Options.LocalName)); name != "" {
		if !validLocalName(name) {
			report.Warning("The local name must be letters, digits and hyphens; it was not used.")
		} else if err := serveMDNS(ctx, name+".local", lanAddresses); err != nil {
			report.Warning("The name " + name + ".local is not available (" + err.Error() + "). Use the address instead.")
		} else {
			item["local_url"] = fmt.Sprintf("http://%s.local:%d%s", name, actual, query)
		}
	}
	report.Item(item)
	report.Message(fmt.Sprintf("Sharing %d folder(s) on port %d", len(shares), actual))

	var limit <-chan time.Time
	if r.Options.AutoStopMinutes > 0 {
		t := time.NewTimer(time.Duration(r.Options.AutoStopMinutes) * time.Minute)
		defer t.Stop()
		limit = t.C
	}
	reason := "stopped"
	select {
	case <-ctx.Done():
	case <-limit:
		reason = "the time limit ended"
	}
	shutdown, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	if httpServer.Shutdown(shutdown) != nil {
		_ = httpServer.Close()
	}
	return map[string]any{"requests": requests.Load(), "bytes_sent": sent.Load(), "reason": reason,
		"notice": fmt.Sprintf("Sharing %s: %d requests served.", reason, requests.Load())}, nil
}

func shareNames(s []share) []string {
	out := make([]string, len(s))
	for i, x := range s {
		out[i] = x.Name
	}
	return out
}

func validLocalName(n string) bool {
	if n == "" || len(n) > 40 || strings.HasPrefix(n, "-") || strings.HasSuffix(n, "-") {
		return false
	}
	for _, c := range n {
		if !(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-') {
			return false
		}
	}
	return true
}
