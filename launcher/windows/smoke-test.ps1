# Starts the packaged app with a decoy glass.dll first on PATH (what a developer machine with another JavaFX on PATH looks like),
# waits, and checks that it is still running, wrote no JVM crash report and took its JavaFX libraries from its own runtime.
param([string]$AppDir = "out\package\FileStudio")
$ErrorActionPreference = "Stop"
$app = (Resolve-Path $AppDir).Path
$work = Join-Path ([System.IO.Path]::GetTempPath()) "filestudio-smoke"
Remove-Item $work -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Path $work, "$work\decoy" | Out-Null
[System.IO.File]::WriteAllText("$work\decoy\glass.dll", "this is not a library")
$env:PATH = "$work\decoy;$env:PATH"
$env:FILESTUDIO_HOME = "$work\data"
$p = Start-Process -FilePath "$app\FileStudio.exe" -WorkingDirectory $work -PassThru
# Poll for up to 120 s: a slow runner needs a while before the first window (and glass.dll) appears.
$pat = '^(glass|prism_.*|javafx_.*)\.dll$'
$ids = @($p.Id)
$libs = @()
for ($i = 0; $i -lt 60; $i++) {
  Start-Sleep -Seconds 2
  if ($p.HasExited) { break }
  # the launcher may start the JVM as a child process, so look at the whole process tree
  $ids = @($p.Id) + @(Get-CimInstance Win32_Process | Where-Object { $_.ParentProcessId -eq $p.Id } | ForEach-Object { $_.ProcessId })
  $libs = @(); foreach ($id in $ids) { try { $libs += (Get-Process -Id $id -ErrorAction Stop).Modules | Where-Object { $_.ModuleName -match $pat } } catch {} }
  if ($libs | Where-Object { $_.ModuleName -eq 'glass.dll' }) { break }
}
Start-Sleep -Seconds 5
$failed = $false
$crashes = @(Get-ChildItem -Path $work, $app -Filter "hs_err_pid*.log" -Recurse -ErrorAction SilentlyContinue)
if ($crashes.Count -gt 0) { Write-Host "JVM crash reports: $($crashes.FullName)"; $failed = $true }
if ($p.HasExited) { Write-Host "The app exited early, exit code $($p.ExitCode)"; $failed = $true }
else {
  foreach ($id in $ids) { try { $m = (Get-Process -Id $id -ErrorAction Stop); Write-Host "process $id $($m.ProcessName), $($m.Modules.Count) modules, main window '$($m.MainWindowTitle)'" } catch {} }
  $libs | ForEach-Object { Write-Host "$($_.ModuleName) <- $($_.FileName)" }
  if (-not ($libs | Where-Object { $_.ModuleName -eq 'glass.dll' })) { Write-Host "glass.dll was not loaded after 2 minutes"; $failed = $true }
  foreach ($l in $libs) { if (-not $l.FileName.StartsWith($app, [System.StringComparison]::OrdinalIgnoreCase)) { Write-Host "Loaded from outside the app: $($l.FileName)"; $failed = $true } }
  foreach ($id in $ids) { Stop-Process -Id $id -Force -ErrorAction SilentlyContinue }
}
if ($failed) { exit 1 }
Write-Host "The app started and used only its own JavaFX libraries."
