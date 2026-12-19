# Registers the qa-knowledge MCP server for the current user. Asks for the two secrets (input is hidden),
# so nothing is typed into a long command line or saved in a script.
#   DATABASE_URL = the TEAM connection string (user qa_mcp_app), NEVER the owner string
#   QA_TOKEN     = your personal token from admin\create_user.py
$ErrorActionPreference = "Stop"
$srv = Join-Path $PSScriptRoot "mcp_server"
$py  = Join-Path $srv ".venv\Scripts\python.exe"
if (-not (Test-Path $py)) {
    & python -m venv (Join-Path $srv ".venv")
    & (Join-Path $srv ".venv\Scripts\pip.exe") install -r (Join-Path $srv "requirements.txt")
}
function Read-Secret($prompt) {
    $s = Read-Host $prompt -AsSecureString
    [Runtime.InteropServices.Marshal]::PtrToStringAuto([Runtime.InteropServices.Marshal]::SecureStringToBSTR($s))
}
$db  = Read-Secret "Team connection string (qa_mcp_app)"
if ($db -match "neondb_owner") { throw "That is the OWNER string. Use the qa_mcp_app team string." }
if ($db -notmatch "^postgres(ql)?://qa_mcp_app:") { throw "Expected a string starting postgresql://qa_mcp_app:" }
$tok = Read-Secret "Your QA token"
& claude mcp remove qa-knowledge --scope user 2>$null
& claude mcp add qa-knowledge $py (Join-Path $srv "server.py") --scope user -e "DATABASE_URL=$db" -e "QA_TOKEN=$tok"
& claude mcp list
