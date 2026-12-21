# Admin, one script: applies migration 004 (adds the "skill" field to change requests).
# You paste ONE hidden value: the OWNER connection string. Nothing is stored.
$ErrorActionPreference = "Stop"
$here = $PSScriptRoot
$py = Join-Path $here "mcp_server\.venv\Scripts\python.exe"
if (-not (Test-Path $py)) { throw "Run .\setup-admin.ps1 first (it creates the Python environment)." }

$s = Read-Host "Owner connection string (neondb_owner)" -AsSecureString
$owner = [Runtime.InteropServices.Marshal]::PtrToStringAuto([Runtime.InteropServices.Marshal]::SecureStringToBSTR($s))
if ($owner -notmatch "^postgres(ql)?://neondb_owner:") { throw "That does not look like the owner string (postgresql://neondb_owner:...)" }

$env:DATABASE_URL = $owner
try {
    & $py (Join-Path $here "admin\apply_004.py")
    if ($LASTEXITCODE -ne 0) { throw "migration failed - nothing was changed" }
} finally {
    Remove-Item Env:DATABASE_URL -ErrorAction SilentlyContinue
    $owner = $null
}
Write-Host "`nDone. Start a NEW Claude Code session so the updated server loads." -ForegroundColor Green
