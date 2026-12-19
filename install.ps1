# Installs CData QA MCP for the current user:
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
    # skills may refer to the toolkit location with {{TOOLKIT}}; fill in this machine's path
    Get-ChildItem $target -Recurse -File -Include *.md,*.ps1 | ForEach-Object {
        $t = Get-Content $_.FullName -Raw
        if ($t -match [regex]::Escape("{{TOOLKIT}}")) { Set-Content $_.FullName ($t -replace [regex]::Escape("{{TOOLKIT}}"), $root.Replace('$','$$')) -NoNewline }
    }
    Write-Host "skill installed: $($s.Name)"
}
# Provider Setup project: create local config files from the templates (never overwrites yours)
$tfa = Join-Path $root "apps\TestFailureAutomation"
if (Test-Path $tfa) {
    $cfg = Join-Path $tfa "config\config.properties"
    if (-not (Test-Path $cfg)) { Copy-Item "$cfg.template" $cfg; Write-Host "CREATED $cfg  -> edit the paths for your machine" -ForegroundColor Yellow }
    $envf = Join-Path $tfa ".env"
    if (-not (Test-Path $envf)) { Copy-Item (Join-Path $tfa ".env.template") $envf; Write-Host "CREATED $envf  -> fill in your own credentials (never commit it)" -ForegroundColor Yellow }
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
