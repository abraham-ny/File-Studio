//go:build windows

package main

import (
	"os"
	"path/filepath"
	"syscall"
	"unsafe"

	"github.com/abraham-ny/File-Studio/workers/sdk"
)

const supported = true

var (
	kernel32            = syscall.NewLazyDLL("kernel32.dll")
	pGetLogicalDrives   = kernel32.NewProc("GetLogicalDrives")
	pGetDriveType       = kernel32.NewProc("GetDriveTypeW")
	pGetVolumeInfo      = kernel32.NewProc("GetVolumeInformationW")
	pGetDiskFreeSpaceEx = kernel32.NewProc("GetDiskFreeSpaceExW")
	pSetVolumeLabel     = kernel32.NewProc("SetVolumeLabelW")
)

func utf16(s string) *uint16 {
	p, _ := syscall.UTF16PtrFromString(s)
	return p
}

func systemFolder() string {
	root := os.Getenv("SystemRoot")
	if root == "" {
		root = `C:\Windows`
	}
	return filepath.Join(root, "System32")
}

func driveKind(drive string) uint32 {
	r, _, _ := pGetDriveType.Call(uintptr(unsafe.Pointer(utf16(drive + `\`))))
	return uint32(r)
}

func setLabel(drive, label string) error {
	r, _, err := pSetVolumeLabel.Call(uintptr(unsafe.Pointer(utf16(drive+`\`))), uintptr(unsafe.Pointer(utf16(label))))
	if r == 0 {
		return err
	}
	return nil
}

func listDrives(report *sdk.Reporter) (map[string]any, error) {
	mask, _, _ := pGetLogicalDrives.Call()
	count := 0
	for i := 0; i < 26; i++ {
		if mask&(1<<uint(i)) == 0 {
			continue
		}
		drive := string(rune('A'+i)) + ":"
		kind := driveKind(drive)
		item := map[string]any{"drive": drive, "kind": kindName(kind)}
		var label, fsName [261]uint16
		// Floppy and empty optical drives can be slow or fail; a failure only leaves the fields empty.
		if r, _, _ := pGetVolumeInfo.Call(uintptr(unsafe.Pointer(utf16(drive+`\`))), uintptr(unsafe.Pointer(&label[0])), 261,
			0, 0, 0, uintptr(unsafe.Pointer(&fsName[0])), 261); r != 0 {
			item["label"] = syscall.UTF16ToString(label[:])
			item["file_system"] = syscall.UTF16ToString(fsName[:])
		}
		var free, total, totalFree uint64
		if r, _, _ := pGetDiskFreeSpaceEx.Call(uintptr(unsafe.Pointer(utf16(drive+`\`))), uintptr(unsafe.Pointer(&free)),
			uintptr(unsafe.Pointer(&total)), uintptr(unsafe.Pointer(&totalFree))); r != 0 {
			item["total_bytes"], item["free_bytes"] = total, free
		}
		report.Item(item)
		count++
	}
	return map[string]any{"drives": count}, nil
}
