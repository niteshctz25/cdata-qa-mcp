param(
	[Parameter(Mandatory)] [ValidateSet('Maintenance', 'Bug')] [string] $Type,
	[Parameter(Mandatory)] [string] $Summary,
	[Parameter(Mandatory)] [string] $DescriptionFile,   # plain-text description; blank line = new paragraph
	[Parameter(Mandatory)] [string] $Component,         # exact Jira component name
	[string] $PatchFile = '',                           # attached to the issue when given
	[string] $CausedBy = '',                            # e.g. DRIVERS-63830 -> link "is caused by"
	[string[]] $Labels = @('test-fix'),
	[string] $AssigneeAccountId = '',                   # optional; unassigned when empty
	[switch] $Create                                    # REQUIRED to really create the issue; without it this is a dry run (no Jira call)
)

$ErrorActionPreference = 'Stop'
$site = 'https://cdatajira.atlassian.net'
$typeIds = @{ Maintenance = '10010'; Bug = '10007' }

if (-not (Test-Path $DescriptionFile)) { Write-Error "Description file not found: $DescriptionFile"; exit 1 }
if ($PatchFile -and -not (Test-Path $PatchFile)) { Write-Error "Patch file not found: $PatchFile"; exit 1 }

# Plain text -> Atlassian Document Format (paragraphs split on blank lines, single newlines become hard breaks)
$text = (Get-Content -Raw -Encoding UTF8 $DescriptionFile).Trim() -replace "`r`n", "`n"
$content = @()
foreach ($para in ($text -split "`n\s*`n")) {
	$nodes = @()
	$lines = $para -split "`n"
	for ($i = 0; $i -lt $lines.Count; $i++) {
		if ($i -gt 0) { $nodes += @{ type = 'hardBreak' } }
		if ($lines[$i].Length -gt 0) { $nodes += @{ type = 'text'; text = $lines[$i] } }
	}
	if ($nodes.Count -gt 0) { $content += @{ type = 'paragraph'; content = $nodes } }
}

$fields = @{
	project     = @{ key = 'DRIVERS' }
	issuetype   = @{ id = $typeIds[$Type] }
	summary     = $Summary
	components  = @(@{ name = $Component })
	labels      = @($Labels)
	description = @{ type = 'doc'; version = 1; content = $content }
}
if ($AssigneeAccountId) { $fields.assignee = @{ accountId = $AssigneeAccountId } }
$body = @{ fields = $fields }
if ($CausedBy) {
	# On the NEW issue, inwardIssue = the cause, so it reads "<new issue> is caused by <CausedBy>"
	$body.update = @{ issuelinks = @(@{ add = @{ type = @{ name = 'Problem/Incident' }; inwardIssue = @{ key = $CausedBy } } }) }
}
$json = $body | ConvertTo-Json -Depth 15

if (-not $Create) {
	Write-Output "DRY RUN - nothing sent to Jira. Re-run with -Create only after the user has approved this exact draft."
	Write-Output "Type      : $Type ($($typeIds[$Type]))"
	Write-Output "Summary   : $Summary"
	Write-Output "Component : $Component"
	Write-Output "Labels    : $($Labels -join ', ')"
	Write-Output "Caused by : $(if ($CausedBy) { $CausedBy } else { '(none)' })"
	Write-Output "Assignee  : $(if ($AssigneeAccountId) { $AssigneeAccountId } else { '(unassigned)' })"
	Write-Output "Patch     : $(if ($PatchFile) { $PatchFile } else { '(none)' })"
	Write-Output "Payload   : $($json.Length) chars, $($content.Count) description paragraph(s)"
	exit 0
}

$email = $env:JIRA_EMAIL
$token = $env:JIRA_API_TOKEN
if (-not $email -or -not $token) {
	Write-Error 'Set JIRA_EMAIL and JIRA_API_TOKEN environment variables first (token: https://id.atlassian.com/manage-profile/security/api-tokens).'
	exit 1
}
$auth = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("${email}:${token}"))
$headers = @{ Authorization = "Basic $auth"; Accept = 'application/json' }

$resp = Invoke-RestMethod -Method Post -Uri "$site/rest/api/3/issue" -Headers $headers -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($json))
$key = $resp.key
Write-Output "Created $key ($Type): $site/browse/$key"

if ($PatchFile) {
	Add-Type -AssemblyName System.Net.Http
	$client = New-Object System.Net.Http.HttpClient
	try {
		$client.DefaultRequestHeaders.Add('Authorization', "Basic $auth")
		$client.DefaultRequestHeaders.Add('X-Atlassian-Token', 'no-check')
		$form = New-Object System.Net.Http.MultipartFormDataContent
		$bytes = [System.IO.File]::ReadAllBytes((Resolve-Path $PatchFile).Path)
		$part = New-Object System.Net.Http.ByteArrayContent(, $bytes)
		$part.Headers.ContentType = [System.Net.Http.Headers.MediaTypeHeaderValue]::Parse('text/plain')
		$form.Add($part, 'file', [System.IO.Path]::GetFileName($PatchFile))
		$r = $client.PostAsync("$site/rest/api/3/issue/$key/attachments", $form).Result
		if ($r.IsSuccessStatusCode) { Write-Output "Attached patch: $([System.IO.Path]::GetFileName($PatchFile))" }
		else { Write-Warning "Issue $key was created but the patch upload failed: $($r.StatusCode). Attach it manually." }
	} finally { $client.Dispose() }
}
