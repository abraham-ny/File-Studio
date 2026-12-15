//go:build !windows

package main

import "strings"

func hidden(_, name string) bool { return strings.HasPrefix(name, ".") }
