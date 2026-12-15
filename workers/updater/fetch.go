package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"time"
)

func localFile(u *url.URL) string {
	p := u.Path
	if runtime.GOOS == "windows" && len(p) > 2 && p[0] == '/' && p[2] == ':' {
		p = p[1:]
	}
	return filepath.FromSlash(p)
}

// allowedSource: https anywhere, plain http only to this computer (tests, local mirrors), or a local file.
func allowedSource(u *url.URL) error {
	switch u.Scheme {
	case "https", "file":
		return nil
	case "http":
		if ip := net.ParseIP(u.Hostname()); ip != nil && ip.IsLoopback() || u.Hostname() == "localhost" {
			return nil
		}
	}
	return fmt.Errorf("%s is not allowed: use https", u.Redacted())
}

func client() *http.Client {
	return &http.Client{
		Transport: &http.Transport{ResponseHeaderTimeout: 30 * time.Second, Proxy: http.ProxyFromEnvironment},
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			if len(via) >= 5 {
				return errors.New("too many redirects")
			}
			return allowedSource(req.URL)
		},
	}
}

// open returns a reader for a source and its advertised length (or -1).
func open(ctx context.Context, raw string) (io.ReadCloser, error) {
	if filepath.IsAbs(raw) {
		return os.Open(raw) // a plain file path
	}
	u, err := url.Parse(raw)
	if err != nil {
		return nil, err
	}
	if err := allowedSource(u); err != nil {
		return nil, err
	}
	if u.Scheme == "file" {
		return os.Open(localFile(u))
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, raw, nil)
	if err != nil {
		return nil, err
	}
	resp, err := client().Do(req)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode != http.StatusOK {
		resp.Body.Close()
		return nil, fmt.Errorf("the server answered %s", resp.Status)
	}
	return resp.Body, nil
}

// fetchSmall reads a small document (manifest, signature) with a size cap.
func fetchSmall(ctx context.Context, raw string, limit int64) ([]byte, error) {
	r, err := open(ctx, raw)
	if err != nil {
		return nil, err
	}
	defer r.Close()
	data, err := io.ReadAll(io.LimitReader(r, limit+1))
	if err != nil {
		return nil, err
	}
	if int64(len(data)) > limit {
		return nil, errors.New("the document is larger than expected")
	}
	return data, nil
}

// download streams a file to path, hashing as it goes and never taking more than the expected size.
func download(ctx context.Context, rawURL string, size int64, wantSum, path string) error {
	r, err := open(ctx, rawURL)
	if err != nil {
		return err
	}
	defer r.Close()
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	out, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return err
	}
	h := sha256.New()
	limit := size + 1
	if size < 0 { // size not published (marketplace packages): the hash and the overall limit still apply
		limit = maxPackageBytes + 1
	}
	n, err := io.Copy(io.MultiWriter(out, h), io.LimitReader(r, limit))
	if cerr := out.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		return err
	}
	if size < 0 && n > maxPackageBytes {
		return errors.New("the download is too large")
	}
	if size >= 0 && n != size {
		return fmt.Errorf("the download is %d bytes, expected %d", n, size)
	}
	if hex.EncodeToString(h.Sum(nil)) != wantSum {
		return errors.New("the download does not match its SHA-256 hash")
	}
	return nil
}
