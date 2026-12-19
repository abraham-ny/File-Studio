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
Start-Sleep -Seconds 40
$failed = $false
$crashes = @(Get-ChildItem -Path $work, $app -Filter "hs_err_pid*.log" -Recurse -ErrorAction SilentlyContinue)
if ($crashes.Count -gt 0) { Write-Host "JVM crash reports: $($crashes.FullName)"; $failed = $true }
if ($p.HasExited) { Write-Host "The app exited after less than 40 seconds, exit code $($p.ExitCode)"; $failed = $true }
else {
  $libs = (Get-Process -Id $p.Id).Modules | Where-Object { $_.ModuleName -match '^(glass|prism_.*|javafx_.*)\.dll$' }
  $libs | ForEach-Object { Write-Host "$($_.ModuleName) <- $($_.FileName)" }
  if (-not ($libs | Where-Object { $_.ModuleName -eq 'glass.dll' })) { Write-Host "glass.dll was not loaded at all"; $failed = $true }
  foreach ($l in $libs) { if (-not $l.FileName.StartsWith($app, [System.StringComparison]::OrdinalIgnoreCase)) { Write-Host "Loaded from outside the app: $($l.FileName)"; $failed = $true } }
  Stop-Process -Id $p.Id -Force
}
if ($failed) { exit 1 }
Write-Host "The app started and used only its own JavaFX libraries."
