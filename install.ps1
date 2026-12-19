# Installs the toolkit for the current user:
#  1. copies every folder in skills\ into ~\.claude\skills (existing copies are backed up as <name>.bak-<time>)
#  2. sets QUERYGEN_HOME (user environment) so the static-driver skills find apps\QueryGeneration here
# Re-run after every `git pull` to update. Add -Mcp to also create the MCP virtual environment.
param([switch]$Mcp)
$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
$dest = Join-Path $HOME ".claude\skills"
New-Item -ItemType Directory -Force $dest | Out-Null
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
foreach ($s in Get-ChildItem (Join-Path $root "skills") -Directory) {
    $target = Join-Path $dest $s.Name
    if (Test-Path $target) { Move-Item $target "$target.bak-$stamp" }
    Copy-Item $s.FullName $target -Recurse
    Write-Host "skill installed: $($s.Name)"
}
$app = Join-Path $root "apps\QueryGeneration"
[Environment]::SetEnvironmentVariable("QUERYGEN_HOME", $app, "User")
$env:QUERYGEN_HOME = $app
Write-Host "QUERYGEN_HOME = $app  (open a NEW terminal for it to apply everywhere)"
if ($Mcp) {
    $srv = Join-Path $root "qa-platform\mcp_server"
    & python -m venv (Join-Path $srv ".venv")
    & (Join-Path $srv ".venv\Scripts\pip.exe") install -r (Join-Path $srv "requirements.txt")
    Write-Host "MCP venv ready. Register it with the claude mcp add line in qa-platform\README.md (needs your DATABASE_URL and QA_TOKEN)."
}
Write-Host "Done. Try /qa-hub in Claude Code."
