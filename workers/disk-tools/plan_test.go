package main

import (
	"context"
	"path/filepath"
	"strings"
	"testing"

	"github.com/abraham-ny/File-Studio/workers/testutil"
)

func TestParseDriveAcceptsOnlyALetter(t *testing.T) {
	for in, want := range map[string]string{"c": "C:", "D:": "D:", " e:\\ ": "E:"} {
		if got, err := parseDrive(in); err != nil || got != want {
			t.Fatal(in, got, err)
		}
	}
	for _, bad := range []string{"", "C:\\Windows", "CD:", "1:", "C: /f", "C:&calc", `\\server\share`, "C:\\..", "*:"} {
		if _, err := parseDrive(bad); err == nil {
			t.Fatalf("%q must be refused", bad)
		}
	}
}

func TestLabelRules(t *testing.T) {
	if l, err := validLabel("  Backup 2024 ", kindFixed); err != nil || l != "Backup 2024" {
		t.Fatal(l, err)
	}
	for _, bad := range []string{"a:b", "x|y", "a\nb", "q?", `a"b`, strings.Repeat("x", 33)} {
		if _, err := validLabel(bad, kindFixed); err == nil {
			t.Fatalf("%q must be refused", bad)
		}
	}
	if _, err := validLabel("123456789012", kindRemovable); err == nil {
		t.Fatal("removable drives allow 11 characters")
	}
	if _, err := validLabel("12345678901", kindRemovable); err != nil {
		t.Fatal(err)
	}
}

func TestPlanBuildsFixedCommandsWithoutAShell(t *testing.T) {
	sys := filepath.Join("C:", "Windows", "System32")
	c, err := plan("check", "D:", kindFixed, false, sys)
	if err != nil || c.exe != filepath.Join(sys, "chkdsk.exe") || len(c.args) != 1 || c.args[0] != "D:" {
		t.Fatal(c, err)
	}
	if c, _ := plan("repair", "D:", kindFixed, true, sys); len(c.args) != 2 || c.args[1] != "/f" {
		t.Fatal(c)
	}
	if c, _ := plan("analyze", "D:", kindRemovable, false, sys); c.args[1] != "/A" || !strings.HasSuffix(c.exe, "defrag.exe") {
		t.Fatal(c)
	}
	if c, _ := plan("optimize", "D:", kindFixed, true, sys); c.args[1] != "/O" {
		t.Fatal(c)
	}
}

func TestChangingActionsNeedConfirmationAndSuitableDrives(t *testing.T) {
	sys := "x"
	for _, a := range []string{"repair", "optimize", "label"} {
		if _, err := plan(a, "D:", kindFixed, false, sys); err == nil {
			t.Fatal(a, "needs confirmation")
		}
	}
	for _, k := range []uint32{kindNetwork, kindCDROM, kindRAMDisk, kindUnknown} {
		if _, err := plan("check", "D:", k, true, sys); err == nil {
			t.Fatal("kind", k, "must be refused")
		}
	}
	for _, bad := range []string{"format", "compact", "eject", "", "check; del"} {
		if _, err := plan(bad, "D:", kindFixed, true, sys); err == nil {
			t.Fatalf("%q must not be an action", bad)
		}
	}
}

func TestConsoleOutputIsMadeSafe(t *testing.T) {
	if got := clean("  Volume\r " + string([]byte{0x82, 'x'}) + " \r"); got != "Volume ?x" {
		t.Fatalf("%q", got)
	}
}

func TestOtherSystemsGetAClearMessage(t *testing.T) {
	if supported {
		t.Skip("the Windows behaviour is not tested here")
	}
	res := testutil.Run(t, context.Background(), run, map[string]any{"options": map[string]any{"action": "list"}})
	if res.Err == nil || !strings.Contains(res.Err.Error(), "Windows") {
		t.Fatal(res.Err)
	}
}
