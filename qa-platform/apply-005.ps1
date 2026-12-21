# Admin, one script: applies migration 005 (adds the "new-feature" option to the skill field).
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
    & $py (Join-Path $here "admin\apply_005.py")
    if ($LASTEXITCODE -ne 0) { throw "migration failed - nothing was changed" }
} finally {
    Remove-Item Env:DATABASE_URL -ErrorAction SilentlyContinue
    $owner = $null
}
Write-Host "`nDone. No restart needed: the database now accepts 'new-feature'." -ForegroundColor Green
