//go:build !windows

package main

import (
	"io/fs"
	"os"
	"syscall"
)

// ownedByMe reports whether a file belongs to the current user.
func ownedByMe(info fs.FileInfo) bool {
	st, ok := info.Sys().(*syscall.Stat_t)
	return ok && int(st.Uid) == os.Getuid()
}
