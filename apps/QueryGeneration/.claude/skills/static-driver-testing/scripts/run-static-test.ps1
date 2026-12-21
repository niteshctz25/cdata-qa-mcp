# SELECT tests only. Same workbook layout as run-suite.ps1 (this is a shortcut for -Types select).
param(
    [Parameter(Mandatory=$true)][string]$ConnectionString,
    [Parameter(Mandatory=$true)][string]$DriverJar,
    [string]$DbFolder = "",
    [string]$OutDir = (Join-Path $env:USERPROFILE "Downloads"),
    [string]$Exclude = "ActivityHistories",
    [string]$Tables = "",
    [string]$Required = "",
    [int]$MaxAndPairs = 30,
    [int]$MaxBaselineRows = 0
)
& "$PSScriptRoot\run-suite.ps1" -ConnectionString $ConnectionString -DriverJar $DriverJar -DbFolder $DbFolder -Types select `
    -Tables $Tables -Exclude $Exclude -Required $Required -MaxAndPairs $MaxAndPairs -MaxBaselineRows $MaxBaselineRows -OutDir $OutDir
exit $LASTEXITCODE
