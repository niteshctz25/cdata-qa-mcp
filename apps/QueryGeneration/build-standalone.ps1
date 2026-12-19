# ============================================================
#  build-standalone.ps1
#  Creates QueryGeneration-standalone.jar — one file to share.
#  Recipients need only:  java -jar QueryGeneration-standalone.jar
# ============================================================
param([switch]$SkipCompile)

$ErrorActionPreference = "Stop"
$OUTPUT  = "QueryGeneration-standalone.jar"
$TMP     = "$env:TEMP\qg_fatbuild_$(Get-Random)"
$ROOT    = $PSScriptRoot

Set-Location $ROOT

function Step($n, $msg) { Write-Host "`n[$n/4] $msg" -ForegroundColor Cyan }
function OK($msg)        { Write-Host "  OK  $msg"   -ForegroundColor Green }
function Die($msg)       { Write-Host "FAIL $msg"    -ForegroundColor Red; exit 1 }

# ── 1. Compile ────────────────────────────────────────────────────────────────
if (-not $SkipCompile) {
    Step 1 "Compiling Java sources..."
    $sources = Get-ChildItem "$ROOT\src" -Recurse -Filter "*.java" |
               Select-Object -ExpandProperty FullName
    $out = & javac --release 17 -cp "lib\*" -d out @sources 2>&1
    if ($LASTEXITCODE -ne 0) { Die "javac failed:`n$out" }
    OK "Compiled $($sources.Count) source files -> out\"
}

# ── 2. Extract all lib JARs into temp dir ─────────────────────────────────────
Step 2 "Extracting dependencies..."
New-Item -ItemType Directory $TMP | Out-Null

Get-ChildItem "$ROOT\lib\*.jar" | ForEach-Object {
    Write-Host "   + $($_.Name)"
    Push-Location $TMP
    & jar xf $_.FullName 2>&1 | Out-Null
    Pop-Location
}
OK "All library classes extracted"

# ── 3. Overlay our compiled classes (takes priority over anything in libs) ─────
Step 3 "Merging application classes..."
Copy-Item -Path "$ROOT\out\*" -Destination $TMP -Recurse -Force

# Remove JAR signing files — they become invalid once JARs are merged
@("SF","RSA","DSA","EC") | ForEach-Object {
    Get-ChildItem "$TMP\META-INF" -Filter "*.$_" -ErrorAction SilentlyContinue |
        Remove-Item -Force
}

# Write our clean MANIFEST (overwrite whatever was extracted from the libs)
$manifestDir = "$TMP\META-INF"
if (!(Test-Path $manifestDir)) { New-Item -ItemType Directory $manifestDir | Out-Null }
# JAR spec requires blank line at end; use ASCII to avoid BOM
$bytes = [System.Text.Encoding]::ASCII.GetBytes("Manifest-Version: 1.0`nMain-Class: Main`n`n")
[System.IO.File]::WriteAllBytes("$manifestDir\MANIFEST.MF", $bytes)
OK "Manifest written (Main-Class: Main)"

# ── 4. Package into a single fat JAR ─────────────────────────────────────────
Step 4 "Packaging $OUTPUT..."
if (Test-Path "$ROOT\$OUTPUT") { Remove-Item "$ROOT\$OUTPUT" -Force }
Push-Location $TMP
& jar cfm "$ROOT\$OUTPUT" "$manifestDir\MANIFEST.MF" .
Pop-Location
if ($LASTEXITCODE -ne 0) { Die "jar packaging failed" }

# Cleanup
Remove-Item $TMP -Recurse -Force

$sizeMB = [math]::Round((Get-Item "$ROOT\$OUTPUT").Length / 1MB, 1)

Write-Host "`n=========================================" -ForegroundColor Green
Write-Host " Built:  $OUTPUT  ($sizeMB MB)"            -ForegroundColor Green
Write-Host "=========================================" -ForegroundColor Green
Write-Host ""
Write-Host " HOW TO SHARE" -ForegroundColor Yellow
Write-Host " ─────────────────────────────────────────"
Write-Host " 1. Send colleagues only this one file:"
Write-Host "       $OUTPUT"
Write-Host ""
Write-Host " HOW COLLEAGUES RUN IT" -ForegroundColor Yellow
Write-Host " ─────────────────────────────────────────"
Write-Host " Requirement : Java 17+ installed"
Write-Host " Command     : java -jar $OUTPUT"
Write-Host " (or double-click run-standalone.bat)"
Write-Host ""
Write-Host " ON FIRST LAUNCH they fill in their own:" -ForegroundColor Yellow
Write-Host "   • Connection String  (their API key / credentials)"
Write-Host "   • CData Driver JAR   (their own cdata.jdbc.*.jar)"
Write-Host "   • Driver Class Name  (e.g. cdata.jdbc.okta.OktaDriver)"
Write-Host "   • RSD Folder         (their local RSD files path)"
Write-Host ""
