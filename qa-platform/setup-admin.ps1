# One-shot admin setup. You paste two hidden values; the script does the rest:
#   1. imports the rules (V1.0) if not done yet
#   2. creates YOUR admin token (never displayed, never copied by hand)
#   3. registers the qa-knowledge MCP server with the token and the TEAM string
$ErrorActionPreference = "Stop"
$here = $PSScriptRoot
$srv  = Join-Path $here "mcp_server"
$py   = Join-Path $srv ".venv\Scripts\python.exe"
$email = "niteshsingh915312@gmail.com"

if (-not (Test-Path $py)) {
    & python -m venv (Join-Path $srv ".venv")
}
& (Join-Path $srv ".venv\Scripts\pip.exe") install -q -r (Join-Path $srv "requirements.txt")

function Read-Secret($prompt) {
    $s = Read-Host $prompt -AsSecureString
    [Runtime.InteropServices.Marshal]::PtrToStringAuto([Runtime.InteropServices.Marshal]::SecureStringToBSTR($s))
}

Write-Host "`nSTEP 1 of 2: paste the OWNER connection string (user neondb_owner, from the Neon Connect button)" -ForegroundColor Cyan
$owner = Read-Secret "Owner connection string"
if ($owner -notmatch "^postgres(ql)?://neondb_owner:") { throw "That does not look like the owner string (it should start postgresql://neondb_owner:)" }

$env:DATABASE_URL = $owner
try {
    Write-Host "Importing rules..." -ForegroundColor Yellow
    & $py -I (Join-Path $here "import_rules.py")
    if ($LASTEXITCODE -ne 0) { throw "import_rules.py failed" }
    Write-Host "Creating your admin token..." -ForegroundColor Yellow
    $out = & $py (Join-Path $here "admin\create_user.py") $email qa_admin "Nitesh"
    if ($LASTEXITCODE -ne 0) { throw "create_user.py failed" }
    $token = ($out | Where-Object { $_.Trim() } | Select-Object -Last 1).Trim()
} finally {
    Remove-Item Env:DATABASE_URL -ErrorAction SilentlyContinue
    $owner = $null
}

Write-Host "`nSTEP 2 of 2: paste the TEAM connection string (user qa_mcp_app)" -ForegroundColor Cyan
$team = Read-Secret "Team connection string"
if ($team -match "neondb_owner") { throw "That is the OWNER string. Use the qa_mcp_app one." }
if ($team -notmatch "^postgres(ql)?://qa_mcp_app:") { throw "It should start with postgresql://qa_mcp_app:" }

& claude mcp remove qa-knowledge --scope user 2>$null
& claude mcp add qa-knowledge $py (Join-Path $srv "server.py") --scope user -e "DATABASE_URL=$team" -e "QA_TOKEN=$token"
$token = $null; $team = $null
Write-Host "`nDone. Status:" -ForegroundColor Green
& claude mcp list 2>&1 | Select-String "qa-knowledge"
Write-Host "Now start a NEW Claude Code session and ask: get the active QA rules version"
