# Admin, one script: applies migration 003 and creates the SHARED team token (role: member).
# You paste ONE hidden value: the OWNER connection string. The token is copied to your clipboard (and shown once).
$ErrorActionPreference = "Stop"
$here = $PSScriptRoot
$py = Join-Path $here "mcp_server\.venv\Scripts\python.exe"
if (-not (Test-Path $py)) { throw "Run .\setup-admin.ps1 first (it creates the Python environment)." }

$s = Read-Host "Owner connection string (neondb_owner)" -AsSecureString
$owner = [Runtime.InteropServices.Marshal]::PtrToStringAuto([Runtime.InteropServices.Marshal]::SecureStringToBSTR($s))
if ($owner -notmatch "^postgres(ql)?://neondb_owner:") { throw "That does not look like the owner string (postgresql://neondb_owner:...)" }

$env:DATABASE_URL = $owner
try {
    & $py (Join-Path $here "admin\apply_003.py")
    if ($LASTEXITCODE -ne 0) { throw "migration failed - nothing else was changed" }
    $out = & $py (Join-Path $here "admin\create_user.py") "team@qa.local" member "QA Team shared"
    if ($LASTEXITCODE -ne 0) { throw "create_user failed" }
    $token = ($out | Where-Object { $_.Trim() } | Select-Object -Last 1).Trim()
} finally {
    Remove-Item Env:DATABASE_URL -ErrorAction SilentlyContinue
    $owner = $null
}
Set-Clipboard -Value $token
Write-Host "`nDone. The shared TEAM TOKEN is on your clipboard (paste it into 1Password now):" -ForegroundColor Green
Write-Host $token
Write-Host "`nGive teammates: this token + the team connection string (qa_mcp_app). They run .\register-mcp.ps1."
Write-Host "Then start a NEW Claude Code session so the updated server loads."
Read-Host "Press Enter to clear the clipboard and close" | Out-Null
Set-Clipboard -Value " "
