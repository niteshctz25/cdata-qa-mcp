# Find-Maven.ps1 — locates a usable Maven executable and returns its full path.
#
# IntelliJ bundles Maven at ...\plugins\maven\lib\maven3\bin\mvn.cmd, but the install
# folder embeds an IDE version (e.g. "IntelliJ IDEA Community Edition 2025.2.6.3") that
# changes on every update, and the IDE may live in Program Files OR under JetBrains Toolbox
# (user profile). This searches all known locations, prefers the newest, and falls back to
# a system `mvn` on PATH. Returns $null if nothing is found.
function Find-Maven {
	$patterns = @(
		# Standalone installers (Community or Ultimate), any version
		"$env:ProgramFiles\JetBrains\IntelliJ IDEA*\plugins\maven\lib\maven3\bin\mvn.cmd",
		"${env:ProgramFiles(x86)}\JetBrains\IntelliJ IDEA*\plugins\maven\lib\maven3\bin\mvn.cmd",
		# JetBrains Toolbox installs (per-user)
		"$env:LOCALAPPDATA\JetBrains\Toolbox\apps\*\*\*\plugins\maven\lib\maven3\bin\mvn.cmd",
		"$env:LOCALAPPDATA\Programs\IntelliJ IDEA*\plugins\maven\lib\maven3\bin\mvn.cmd"
	)

	$found = Get-ChildItem -Path $patterns -ErrorAction SilentlyContinue |
		Sort-Object LastWriteTime -Descending |
		Select-Object -First 1 -ExpandProperty FullName

	if (-not $found) {
		$found = (Get-Command mvn -ErrorAction SilentlyContinue).Source
	}
	return $found
}
