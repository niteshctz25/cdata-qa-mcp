# ----------------------------------------------------------------------------
#  Phase-3: Root Cause Analysis
#  Builds the fat-jar (if needed) and launches the Root Cause Analysis popup
#  in a NEW PowerShell window so it never interferes with IntelliJ or other
#  running processes.
# ----------------------------------------------------------------------------

param(
    [switch] $SkipBuild    # Pass -SkipBuild to skip the Maven package step
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

# Run from repository root regardless of current shell directory
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
Set-Location $repoRoot

# -- Maven executable (IntelliJ bundled -> system fallback) ------------------
# Locate Maven via shared helper (see Find-Maven.ps1)
. (Join-Path $PSScriptRoot "Find-Maven.ps1")
$mvn = Find-Maven
if (-not $mvn) { Write-Error "Maven not found: no IntelliJ bundled mvn.cmd and no 'mvn' on PATH."; exit 1 }

# -- Build fat-jar -----------------------------------------------------------
if (-not $SkipBuild) {
    Write-Output "Building fat-jar..."
    & $mvn -q package
    if ($LASTEXITCODE -ne 0) {
        Write-Error "Maven build failed (exit code $LASTEXITCODE). Fix compile errors and retry."
    }
} else {
    Write-Output "Skipping build (using existing jar)."
}

# -- Launch Phase-3 in a NEW window so the popup is always visible -----------
$jarPath = Join-Path $repoRoot "target\build-test-failure-1.0.0-jar-with-dependencies.jar"
if (-not (Test-Path $jarPath)) {
    Write-Error "Jar not found: $jarPath -- run without -SkipBuild first."
}

Write-Output "Launching Root Cause Analysis popup..."

Start-Process -FilePath "powershell.exe" -ArgumentList @(
    "-NoExit",
    "-Command",
    "Set-Location '$repoRoot'; java -Xss4m -jar '$jarPath' 'Root Cause Analysis'"
) -WindowStyle Normal

Write-Output "Done. The Root Cause Analysis popup should appear shortly."
