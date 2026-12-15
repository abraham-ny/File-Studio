//go:build windows

package main

import "io/fs"

// Windows keeps per-user temporary folders separate, so every file in them is the user's.
func ownedByMe(fs.FileInfo) bool { return true }
