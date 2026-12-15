package main

import (
	"context"
	"errors"
	"os"
	"os/exec"
	"time"
)

// Windows and macOS adapters. They are written but NOT verified: no Windows or macOS machine was available.
// Neither can report which button was pressed (that needs a registered app identity / signed bundle), so
// they show plain notifications only and the shell keeps its own popup when buttons matter.

// A fixed script. The text of the notification is passed in environment variables, never put into the script,
// so nothing in a title or message can be run as code.
const toastScript = `
$ErrorActionPreference = 'Stop'
[Windows.UI.Notifications.ToastNotificationManager, Windows.UI.Notifications, ContentType = WindowsRuntime] | Out-Null
[Windows.Data.Xml.Dom.XmlDocument, Windows.Data.Xml.Dom.XmlDocument, ContentType = WindowsRuntime] | Out-Null
$xml = New-Object Windows.Data.Xml.Dom.XmlDocument
$xml.LoadXml('<toast><visual><binding template="ToastGeneric"><text id="1"></text><text id="2"></text></binding></visual></toast>')
$texts = $xml.GetElementsByTagName('text')
$texts.Item(0).InnerText = $env:FS_TITLE
$texts.Item(1).InnerText = $env:FS_BODY
$toast = New-Object Windows.UI.Notifications.ToastNotification $xml
$id = '{1AC14E77-02E7-4E5D-B744-2EB1AE5198B7}\WindowsPowerShell\v1.0\powershell.exe'
[Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier($id).Show($toast)
`

type commandAdapter struct {
	name   string
	app    string
	events chan event
	build  func(n notice) *exec.Cmd
}

func newWindowsAdapter(app string) (adapter, error) {
	path, err := exec.LookPath("powershell.exe")
	if err != nil {
		return nil, errors.New("Windows PowerShell was not found, so toast notifications are not available")
	}
	return &commandAdapter{name: "windows", app: app, events: make(chan event, 16), build: func(n notice) *exec.Cmd {
		cmd := exec.Command(path, "-NoProfile", "-NonInteractive", "-Command", "-")
		cmd.Stdin = stringReader(toastScript)
		cmd.Env = append(os.Environ(), "FS_TITLE="+n.Title, "FS_BODY="+n.Body)
		return cmd
	}}, nil
}

func newMacAdapter(app string) (adapter, error) {
	path, err := exec.LookPath("osascript")
	if err != nil {
		return nil, errors.New("osascript was not found, so macOS notifications are not available")
	}
	return &commandAdapter{name: "macos", app: app, events: make(chan event, 16), build: func(n notice) *exec.Cmd {
		// The title and body are arguments of a fixed script, not part of its text.
		return exec.Command(path, "-e", "on run argv", "-e", "display notification (item 2 of argv) with title (item 1 of argv)",
			"-e", "end run", "--", n.Title, n.Body)
	}}, nil
}

func (a *commandAdapter) Name() string          { return a.name }
func (a *commandAdapter) SupportsActions() bool { return false }
func (a *commandAdapter) Events() <-chan event  { return a.events }
func (a *commandAdapter) Close(string)          {}
func (a *commandAdapter) Shutdown()             {}

func (a *commandAdapter) Notify(n notice) error {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	cmd := a.build(n)
	cmdCtx := exec.CommandContext(ctx, cmd.Path, cmd.Args[1:]...)
	cmdCtx.Env, cmdCtx.Stdin = cmd.Env, cmd.Stdin
	if out, err := cmdCtx.CombinedOutput(); err != nil {
		msg := string(out)
		if len(msg) > 200 {
			msg = msg[:200]
		}
		return errors.New("the system notification failed: " + err.Error() + " " + msg)
	}
	return nil
}
