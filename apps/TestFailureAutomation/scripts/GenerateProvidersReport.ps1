param(
	[Parameter(ValueFromRemainingArguments = $true)]
	[string[]] $ReportArgs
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
& $mvn -q package | Out-Null

# Resolve relative date keywords to concrete yyyy-MM-dd from the system clock, so callers
# never have to compute (or mistype) the date. Recognized (case-insensitive): "yesterday",
# "today". Anything else (an explicit date, a version token, "latest", etc.) passes through.
if ($ReportArgs) {
	$ReportArgs = @($ReportArgs | ForEach-Object {
		switch -Regex ($_) {
			'^(?i)yesterday$' { (Get-Date).AddDays(-1).ToString('yyyy-MM-dd') }
			'^(?i)today$'     { (Get-Date).ToString('yyyy-MM-dd') }
			default           { $_ }
		}
	})
	Write-Output ("Resolved date : today=$((Get-Date).ToString('yyyy-MM-dd')), yesterday=$((Get-Date).AddDays(-1).ToString('yyyy-MM-dd'))")
}

# Run the Java application
Write-Output "Running application..."
$javaTmp = (New-Object -ComObject Scripting.FileSystemObject).GetFolder($env:TEMP).ShortPath
$jarPath = "target\build-test-failure-1.0.0-jar-with-dependencies.jar"
if ($ReportArgs -and $ReportArgs.Count -gt 0) {
	Write-Output ("Arguments: " + ($ReportArgs -join ' | '))
	& java -Xss4m "-Djava.io.tmpdir=$javaTmp" -jar $jarPath @ReportArgs
} else {
	& java -Xss4m "-Djava.io.tmpdir=$javaTmp" -jar $jarPath
}

Write-Output ""
Write-Output "Done."
