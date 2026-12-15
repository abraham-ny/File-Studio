// Disk tools: list drives, check them for errors, analyze fragmentation, optimize and
// set the volume label. Windows only; on other systems the module is not offered.
//
// Not included on purpose: format (destroys data), eject, and compress-drive. The
// version 2 menu ran "compact" by accident after "Scan for errors"; that is not repeated.
package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"strings"
	"sync"

	"github.com/abraham-ny/File-Studio/workers/sdk"
)

type request struct {
	Options struct {
		Action  string `json:"action"`
		Drive   string `json:"drive"`
		Label   string `json:"label"`
		Confirm bool   `json:"confirm"`
	} `json:"options"`
}

func run(ctx context.Context, report *sdk.Reporter, raw json.RawMessage) (map[string]any, error) {
	r := &request{}
	if err := json.Unmarshal(raw, r); err != nil {
		return nil, fmt.Errorf("invalid parameters: %w", err)
	}
	if !supported {
		return nil, errors.New("the disk tools are only available on Windows")
	}
	o := r.Options
	if o.Action == "list" || o.Action == "" {
		return listDrives(report)
	}
	drive, err := parseDrive(o.Drive)
	if err != nil {
		return nil, err
	}
	kind := driveKind(drive)
	if kind == kindNoRoot || kind == kindUnknown {
		return nil, errors.New(drive + " is not a drive on this computer")
	}
	if o.Action == "label" {
		if !o.Confirm {
			return nil, errors.New("tick the confirmation box: this action changes the disk")
		}
		label, err := validLabel(o.Label, kind)
		if err != nil {
			return nil, err
		}
		if kind != kindFixed && kind != kindRemovable {
			return nil, errors.New("only fixed and removable drives can be renamed")
		}
		if err := setLabel(drive, label); err != nil {
			return nil, fmt.Errorf("could not set the label: %w", err)
		}
		report.Item(map[string]any{"drive": drive, "status": "label set", "detail": label})
		return map[string]any{"drive": drive, "label": label}, nil
	}
	cmd, err := plan(o.Action, drive, kind, o.Confirm, systemFolder())
	if err != nil {
		return nil, err
	}
	return runCommand(ctx, report, drive, o.Action, cmd)
}

// runCommand runs one Windows tool, shows its output as it comes and stops it on cancel.
func runCommand(ctx context.Context, report *sdk.Reporter, drive, action string, c *command) (map[string]any, error) {
	if _, err := os.Stat(c.exe); err != nil {
		return nil, fmt.Errorf("%s was not found", c.exe)
	}
	cmd := exec.CommandContext(ctx, c.exe, c.args...)
	out, err := cmd.StdoutPipe()
	if err != nil {
		return nil, err
	}
	cmd.Stderr = cmd.Stdout
	if err := cmd.Start(); err != nil {
		return nil, fmt.Errorf("could not start %s: %w", c.exe, err)
	}
	var wg sync.WaitGroup
	lines := 0
	wg.Add(1)
	go func() {
		defer wg.Done()
		sc := bufio.NewScanner(io.LimitReader(out, 8<<20))
		for sc.Scan() {
			if line := clean(sc.Text()); line != "" {
				lines++
				report.Item(map[string]any{"drive": drive, "status": "output", "detail": line})
			}
		}
	}()
	wg.Wait()
	err = cmd.Wait()
	if ctx.Err() != nil {
		return nil, ctx.Err()
	}
	code := 0
	var ee *exec.ExitError
	if errors.As(err, &ee) {
		code = ee.ExitCode()
	} else if err != nil {
		return nil, err
	}
	if code != 0 {
		// chkdsk uses exit code 1 for "errors were found and fixed" and higher for problems.
		report.Warning(fmt.Sprintf("%s finished with exit code %d (see the output above)", strings.ToLower(action), code))
	}
	return map[string]any{"drive": drive, "action": action, "exit_code": code, "output_lines": lines}, nil
}

func main() { sdk.Main("disk-tools", "1.0.0", run) }
