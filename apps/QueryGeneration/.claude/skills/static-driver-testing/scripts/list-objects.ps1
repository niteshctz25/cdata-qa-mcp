# Lists the testable objects in a DB folder so the user can pick. Runs nothing against the driver.
# Stored procedures are listed serially with their Required / Not required inputs; driver properties are the
# Miscellaneous section of help.htm.
param(
    [Parameter(Mandatory=$true)][string]$DbFolder,        # db\ or db\<Schema> (or the jar's folder: ..\db is used)
    [string]$ConnectionString = "",                        # optional: Schema=... picks the schema folder under db\
    [string]$HelpPath = ""
)
$ErrorActionPreference = "Stop"
# multi-schema drivers keep one folder per schema under db\ : pick it from Schema=... in the connection string
if (-not (Get-ChildItem $DbFolder -Include *.rsd,*.rsb -File -ErrorAction SilentlyContinue | Select-Object -First 1)) {
    $subs = Get-ChildItem $DbFolder -Directory | Where-Object { Get-ChildItem $_.FullName -Filter *.rsd -File -ErrorAction SilentlyContinue | Select-Object -First 1 }
    $schema = if ($ConnectionString -match '(?i)(^|;)\s*Schema\s*=\s*([^;]+)') { $Matches[2].Trim() } else { "" }
    $pick = $null
    if ($schema) { $pick = $subs | Where-Object { $_.Name -ieq $schema -or $_.Name -like "*$schema" -or $_.Name -like "*$schema*" } | Select-Object -First 1 }
    elseif (@($subs).Count -eq 1) { $pick = $subs | Select-Object -First 1 }
    if (-not $pick) { "Schema folders under ${DbFolder}: " + (($subs | ForEach-Object Name) -join ", ") + ". Pass -ConnectionString with Schema=... or give the schema folder."; exit 2 }
    "Schema folder: $($pick.FullName)  (Schema=$schema)"; ""
    $DbFolder = $pick.FullName
}
$tables = Get-ChildItem $DbFolder -Filter *.rsd | Where-Object { $_.Name -notmatch '^sys_' } | Sort-Object Name
$procs  = Get-ChildItem $DbFolder -Filter *.rsb | Sort-Object Name
"TABLES / VIEWS ($($tables.Count))   [W = RSD declares a write script (POST/PUT/PATCH/MERGE/DELETE), heuristic]"
$i = 0
foreach ($f in $tables) {
    $i++; $t = Get-Content $f.FullName -Raw
    $w = if ($t -match '(?i)method\s*=\s*"(POST|PUT|PATCH|MERGE|DELETE|INSERT|UPDATE)"') { "W" } else { " " }
    "{0,4}. [{1}] {2}" -f $i, $w, $f.BaseName
}
""
"STORED PROCEDURES ($($procs.Count))"
$i = 0
foreach ($f in $procs) {
    $i++
    $req = @(); $opt = @()
    foreach ($m in [regex]::Matches((Get-Content $f.FullName -Raw), '<input\s[^>]*?/?>')) {
        $tag = $m.Value
        if ($tag -match 'name="([^"]+)"') {
            $pn = $Matches[1]
            if ($tag -match '(?i)(\bother:)?isrequired\s*=\s*"true"|(?<![\w:])required\s*=\s*"true"') { $req += $pn } else { $opt += $pn }
        }
    }
    "{0,4}. {1}" -f $i, $f.BaseName
    "        Required:     " + ($(if ($req) { $req -join ", " } else { "-" }))
    "        Not required: " + ($(if ($opt) { $opt -join ", " } else { "-" }))
}
""
if (-not $HelpPath) {
    $d = Get-Item $DbFolder
    for ($k = 0; $k -lt 4 -and $d; $k++) {
        $c = Join-Path $d.FullName "help\help.htm"
        if (Test-Path $c) { $HelpPath = $c; break }
        $d = $d.Parent
    }
}
if ($HelpPath -and (Test-Path $HelpPath)) {
    $doc = Get-Content $HelpPath -Raw
    $c = [regex]::Match($doc, 'href="#[A-Za-z0-9]+_c_Miscellaneous"')
    if ($c.Success) {
        $after = $c.Index + $c.Length
        $ul = $doc.IndexOf("</UL>", $after, [StringComparison]::OrdinalIgnoreCase)
        $nx = [regex]::Match($doc.Substring($after), 'href="#[A-Za-z0-9]+_c_[A-Za-z0-9_]+"')
        $end = $doc.Length
        if ($ul -ge 0) { $end = $ul }
        if ($nx.Success -and ($after + $nx.Index) -lt $end) { $end = $after + $nx.Index }
        $names = [regex]::Matches($doc.Substring($c.Index + $c.Length, $end - $c.Index - $c.Length), 'href="#[A-Za-z0-9]+_p_([A-Za-z0-9_]+)"') | ForEach-Object { $_.Groups[1].Value }
        "DRIVER PROPERTIES - Miscellaneous ($(@($names).Count))   [$HelpPath]"
        $i = 0
        foreach ($n in $names) { $i++; "{0,4}. {1}" -f $i, $n }
    } else { "DRIVER PROPERTIES: no Miscellaneous section found in $HelpPath" }
} else { "DRIVER PROPERTIES: help.htm not found (pass -HelpPath)" }
