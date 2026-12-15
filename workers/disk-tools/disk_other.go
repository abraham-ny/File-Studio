//go:build !windows

package main

import (
	"errors"

	"github.com/abraham-ny/File-Studio/workers/sdk"
)

const supported = false

func systemFolder() string                             { return "" }
func driveKind(string) uint32                          { return kindUnknown }
func setLabel(string, string) error                    { return errors.New("not supported") }
func listDrives(*sdk.Reporter) (map[string]any, error) { return nil, errors.New("not supported") }
