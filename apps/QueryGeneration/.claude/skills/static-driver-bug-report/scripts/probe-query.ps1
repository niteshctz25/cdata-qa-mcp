# Runs one read-only query and prints rows/error + masked request/response from the driver log.
param(
    [Parameter(Mandatory=$true)][string]$ConnectionString,
    [Parameter(Mandatory=$true)][string]$DriverJar,
    [Parameter(Mandatory=$true)][string]$Sql,
    [int]$Rows = 10,
    [int]$MaxLogLines = 300
)
$ErrorActionPreference = "Stop"
$root = $env:QUERYGEN_HOME
if (-not $root) { $root = "C:\Users\NiteshSingh\IdeaProjects\QueryGeneration" }
$out = Join-Path $root "out-static"
New-Item -ItemType Directory -Force $out | Out-Null
$src = @("model","parser","query","db","staticdriver") | ForEach-Object { Get-ChildItem (Join-Path $root "src\$_") -Filter *.java | Select-Object -ExpandProperty FullName }
& javac --release 17 -cp "$root\lib\*" -d $out @src
if ($LASTEXITCODE -ne 0) { throw "javac failed" }
& java "-Djdk.net.unixdomain.tmpdir=$env:TEMP" -cp "$out;$root\lib\*" staticdriver.QueryProbe --conn $ConnectionString --jar $DriverJar --sql $Sql --rows $Rows --max-log-lines $MaxLogLines
