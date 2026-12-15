package main

import (
	"errors"
	"fmt"
	"path/filepath"
	"regexp"
	"strings"
	"unicode/utf8"
)

// Everything in this file is plain logic with no Windows calls, so it is tested on every system.

var driveRe = regexp.MustCompile(`^([A-Za-z]):\\?$`)

// Drive kinds as reported by Windows (GetDriveType).
const (
	kindUnknown   = 0
	kindNoRoot    = 1
	kindRemovable = 2
	kindFixed     = 3
	kindNetwork   = 4
	kindCDROM     = 5
	kindRAMDisk   = 6
)

func kindName(k uint32) string {
	switch k {
	case kindRemovable:
		return "removable"
	case kindFixed:
		return "fixed"
	case kindNetwork:
		return "network"
	case kindCDROM:
		return "optical"
	case kindRAMDisk:
		return "ram disk"
	}
	return "unknown"
}

// parseDrive accepts "C", "C:" or "C:\" and returns "C:". Nothing else is accepted,
// so a drive can never carry extra arguments or a path into a command.
func parseDrive(s string) (string, error) {
	s = strings.TrimSpace(s)
	if len(s) == 1 && ((s[0] >= 'A' && s[0] <= 'Z') || (s[0] >= 'a' && s[0] <= 'z')) {
		s += ":"
	}
	m := driveRe.FindStringSubmatch(s)
	if m == nil {
		return "", errors.New("choose a drive letter such as C:")
	}
	return strings.ToUpper(m[1]) + ":", nil
}

// validLabel checks a volume label. NTFS allows 32 characters, FAT and exFAT 11 (exFAT 15);
// 11 is used for removable drives, which are most often FAT.
func validLabel(label string, kind uint32) (string, error) {
	label = strings.TrimSpace(label)
	max := 32
	if kind == kindRemovable {
		max = 11
	}
	if utf8.RuneCountInString(label) > max {
		return "", fmt.Errorf("a label for this drive can have at most %d characters", max)
	}
	for _, r := range label {
		if r < 0x20 || r == 0x7f || strings.ContainsRune(`"*/\:<>?|+=;,[]`, r) {
			return "", errors.New("the label contains a character Windows does not allow")
		}
	}
	return label, nil
}

type command struct {
	exe  string
	args []string
}

// Actions that change the disk or its contents. They need the user's confirmation.
var changing = map[string]bool{"repair": true, "optimize": true, "label": true}

// plan checks an action against the drive and returns the program to run, if any.
// The program is always an absolute path in the Windows system folder (never found
// through PATH) and the arguments are separate values, so no shell is involved.
func plan(action, drive string, kind uint32, confirmed bool, system32 string) (*command, error) {
	if changing[action] && !confirmed {
		return nil, errors.New("tick the confirmation box: this action changes the disk")
	}
	switch action {
	case "check", "repair", "analyze", "optimize":
		if kind != kindFixed && kind != kindRemovable {
			return nil, fmt.Errorf("%s is a %s drive; only fixed and removable drives can be checked or optimized", drive, kindName(kind))
		}
	}
	switch action {
	case "check": // chkdsk without /f only reads
		return &command{filepath.Join(system32, "chkdsk.exe"), []string{drive}}, nil
	case "repair":
		return &command{filepath.Join(system32, "chkdsk.exe"), []string{drive, "/f"}}, nil
	case "analyze":
		return &command{filepath.Join(system32, "defrag.exe"), []string{drive, "/A"}}, nil
	case "optimize": // Windows chooses defragmentation or trim to suit the drive
		return &command{filepath.Join(system32, "defrag.exe"), []string{drive, "/O"}}, nil
	}
	return nil, fmt.Errorf("unknown action %q", action)
}

// clean makes console output safe to show: Windows consoles use an OEM code page,
// so bytes that are not valid text are replaced instead of passed on.
func clean(line string) string {
	return strings.TrimSpace(strings.ToValidUTF8(strings.ReplaceAll(line, "\r", ""), "?"))
}
