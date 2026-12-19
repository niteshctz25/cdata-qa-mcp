# API cross-check: runs selected tables/views (read-only SELECT ... LIMIT 5) and selected procedures, saves the driver's
# request/response log per object and writes findings.md (RSD vs driver columns vs fields in the API response).
param(
    [Parameter(Mandatory=$true)][string]$ConnectionString,
    [Parameter(Mandatory=$true)][string]$DriverJar,
    [Parameter(Mandatory=$true)][string]$DbFolder,
    [string]$Tables = "", [string]$Procs = "",
    [string]$Seed = "", [string]$ProcValues = "",
    [string]$OutDir = (Join-Path $env:USERPROFILE "Downloads")
)
$ErrorActionPreference = "Stop"
if (-not $Tables -and -not $Procs) { throw "Pass -Tables and/or -Procs (the user's selection)." }
$root = $env:QUERYGEN_HOME; if (-not $root) { $root = "C:\Users\NiteshSingh\IdeaProjects\QueryGeneration" }
$out = Join-Path $root "out-static"; New-Item -ItemType Directory -Force $out | Out-Null
$src = Get-ChildItem (Join-Path $root "src") -Recurse -Filter *.java | Select-Object -ExpandProperty FullName
& javac --release 17 -cp "$root\lib\*" -d $out @src
if ($LASTEXITCODE -ne 0) { throw "javac failed" }
$a = @("--conn",$ConnectionString,"--jar",$DriverJar,"--rsd",$DbFolder,"--out",$OutDir)
if ($Tables) { $a += @("--tables",$Tables) }
if ($Procs) { $a += @("--procs",$Procs) }
if ($Seed) { $a += @("--seed",$Seed) }
if ($ProcValues) { $a += @("--proc-values",$ProcValues) }
& java "-Djdk.net.unixdomain.tmpdir=$env:TEMP" -cp "$out;$root\lib\*" staticdriver.ApiLogCapture @a
exit $LASTEXITCODE
