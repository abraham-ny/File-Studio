//go:build windows

package main

import (
	"strings"
	"syscall"
)

func hidden(path, name string) bool {
	if strings.HasPrefix(name, ".") {
		return true
	}
	pointer, err := syscall.UTF16PtrFromString(path)
	if err != nil {
		return false
	}
	attributes, err := syscall.GetFileAttributes(pointer)
	return err == nil && attributes&syscall.FILE_ATTRIBUTE_HIDDEN != 0
}
