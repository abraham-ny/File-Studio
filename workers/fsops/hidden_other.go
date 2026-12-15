//go:build !windows

package fsops

import "strings"

func Hidden(_, name string) bool { return strings.HasPrefix(name, ".") }
