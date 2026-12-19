param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]] $RunFixArgs
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

# Run from repository root regardless of current shell directory
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot ".." )).Path
Set-Location $repoRoot

# Build the fat-jar (quiet mode)
# Locate Maven via shared helper (see Find-Maven.ps1)
. (Join-Path $PSScriptRoot "Find-Maven.ps1")
$mvn = Find-Maven
if (-not $mvn) { Write-Error "Maven not found: no IntelliJ bundled mvn.cmd and no 'mvn' on PATH."; exit 1 }

Write-Output "Building fat-jar..."
& $mvn -q package
if ($LASTEXITCODE -ne 0) {
    Write-Host "Maven build failed (exit $LASTEXITCODE) - fix compile errors before running Run and fix." -ForegroundColor Red
    Read-Host "Press Enter to close"
    exit 1
}

# Run the Java application with "Run and fix" trigger
Write-Output "Launching Run and fix..."
$jarPath = "target\build-test-failure-1.0.0-jar-with-dependencies.jar"
& java -Xss4m -jar $jarPath "Run and fix"

Write-Output ""
Write-Output "Done."

