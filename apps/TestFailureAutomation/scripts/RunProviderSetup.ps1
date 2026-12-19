param(
	[Parameter(ValueFromRemainingArguments = $true)]
	[string[]] $SetupArgs
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

# Run from repository root regardless of current shell directory
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot ".." )).Path
Set-Location $repoRoot

# Build the fat-jar (quiet mode) — locate Maven via shared helper (see Find-Maven.ps1)
. (Join-Path $PSScriptRoot "Find-Maven.ps1")
$mvn = Find-Maven
if (-not $mvn) {
	Write-Error "Maven not found: no IntelliJ bundled mvn.cmd and no 'mvn' on PATH."
	exit 1
}
Write-Output "Using Maven: $mvn"

Write-Output "Building fat-jar..."
& $mvn -q package
if ($LASTEXITCODE -ne 0) {
    Write-Host "Maven build failed (exit $LASTEXITCODE) - fix compile errors before running Provider Setup." -ForegroundColor Red
    Read-Host "Press Enter to close"
    exit 1
}

# Run the Java application with "Provider Setup" trigger
Write-Output "Launching Provider Setup..."
$jarPath = "target\build-test-failure-1.0.0-jar-with-dependencies.jar"
& java -Xss4m -jar $jarPath "Provider Setup"

Write-Output ""
Write-Output "Done."

