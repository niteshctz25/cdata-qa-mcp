# Opens the QueryGeneration web UI (Static Test page included). Compiles the project, then runs Main
# (picks a free port from 5000 and opens the browser). Keep this window open while you use the UI.
$ErrorActionPreference = "Stop"
$root = $env:QUERYGEN_HOME; if (-not $root) { $root = "C:\Users\NiteshSingh\IdeaProjects\QueryGeneration" }
if (-not (Test-Path "$root\src\Main.java")) { throw "QueryGeneration project not found at $root (set QUERYGEN_HOME)" }
$out = Join-Path $root "out-static"; New-Item -ItemType Directory -Force $out | Out-Null
$src = Get-ChildItem (Join-Path $root "src") -Recurse -Filter *.java | Select-Object -ExpandProperty FullName
& javac --release 17 -cp "$root\lib\*" -d $out @src
if ($LASTEXITCODE -ne 0) { throw "javac failed" }
& java "-Djdk.net.unixdomain.tmpdir=$env:TEMP" -cp "$out;$root\lib\*" Main
