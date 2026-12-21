# One run -> ONE workbook (CRUD Operations / Stored Procedures / Authentication / Driver-Specific Properties).
# Compiles the QueryGeneration project and runs staticdriver.Suite.
param(
    [Parameter(Mandatory=$true)][string]$ConnectionString,
    [Parameter(Mandatory=$true)][string]$DriverJar,           # ...\lib\cdata.jdbc.<product>.jar
    [string]$DbFolder = "",                                    # db\ or db\<Schema>; blank = ..\db next to the jar; Schema=... in the connection string picks the folder
    [string]$Types = "select",                                 # select,paging,cud,proc,props,auth (any combination)
    [string]$Tables = "",                                      # SELECT tables
    [string]$PageTables = "",                                  # pagination tables (read-only)
    [string]$PageSizes = "8",                                  # PageSize values to test, e.g. "8,50"
    [int]$SmallPageSize = 3, [int]$BigPageSize = 0,
    [string]$CudTables = "",                                   # CUD tables (explicit, never blank)
    [string]$Procs = "",                                       # stored procedures, or *
    [string]$Props = "",                                       # Miscellaneous driver properties
    [string]$Exclude = "ActivityHistories",
    [string]$ConfirmAccount = "", [string]$CudTag = "R1", [string]$CudSeed = "", [string]$CudCleanup = "true",
    [string]$ProcValues = "", [string]$IncludeAuth = "false",
    [string]$Required = "", [int]$MaxAndPairs = 30, [int]$MaxBaselineRows = 0,
    [string]$HelpPath = "",
    [string]$OutDir = (Join-Path $env:USERPROFILE "Downloads")
)
$ErrorActionPreference = "Stop"
$root = $env:QUERYGEN_HOME; if (-not $root) { $root = "C:\Users\NiteshSingh\IdeaProjects\QueryGeneration" }
if (-not (Test-Path "$root\src\staticdriver")) { throw "QueryGeneration project not found at $root (set QUERYGEN_HOME)" }
$out = Join-Path $root "out-static"; New-Item -ItemType Directory -Force $out | Out-Null
$src = Get-ChildItem (Join-Path $root "src") -Recurse -Filter *.java | Select-Object -ExpandProperty FullName
& javac --release 17 -cp "$root\lib\*" -d $out @src
if ($LASTEXITCODE -ne 0) { throw "javac failed" }
$a = @("--conn",$ConnectionString,"--jar",$DriverJar,"--types",$Types,"--out",$OutDir,"--exclude",$Exclude,
       "--max-and-pairs",$MaxAndPairs,"--max-baseline-rows",$MaxBaselineRows)
if ($DbFolder) { $a += @("--rsd",$DbFolder) }
if ($HelpPath) { $a += @("--help",$HelpPath) }
if ($Tables) { $a += @("--tables",$Tables) }
if ($PageTables) { $a += @("--page-tables",$PageTables) }
$a += @("--page-sizes",$PageSizes,"--small-page-size",$SmallPageSize,"--big-page-size",$BigPageSize)
if ($CudTables) { $a += @("--cud-tables",$CudTables) }
if ($Procs) { $a += @("--procs",$Procs) }
if ($Props) { $a += @("--props",$Props) }
if ($Required) { $a += @("--required",$Required) }
if ($ProcValues) { $a += @("--proc-values",$ProcValues) }
$a += @("--include-auth",$IncludeAuth)
if ($Types -match "cud") {
    if (-not $ConfirmAccount) { throw "CUD writes to the account. Pass -ConfirmAccount after the user approved that account." }
    $a += @("--confirm-account",$ConfirmAccount,"--cud-tag",$CudTag,"--cud-cleanup",$CudCleanup)
    if ($CudSeed) { $a += @("--cud-seed",$CudSeed) }
}
& java "-Djdk.net.unixdomain.tmpdir=$env:TEMP" -cp "$out;$root\lib\*" staticdriver.Suite @a
exit $LASTEXITCODE
