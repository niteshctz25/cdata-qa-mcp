# Stored-procedure / driver-property / CUD tests. They land in the SAME consolidated workbook as everything else
# (sheets Stored Procedures, Driver-Specific Properties, CRUD Operations) - there are no separate files any more.
param(
    [Parameter(Mandatory=$true)][ValidateSet("proc","props","cud")][string]$Mode,
    [Parameter(Mandatory=$true)][string]$ConnectionString,
    [Parameter(Mandatory=$true)][string]$DriverJar,
    [string]$DbFolder = "",
    [Parameter(Mandatory=$true)][string]$Selection,
    [string]$ConfirmAccount = "", [string]$CudTag = "R1", [string]$CudSeed = "", [string]$CudCleanup = "true",
    [string]$ProcValues = "", [string]$IncludeAuth = "false",
    [string]$HelpPath = "",
    [string]$OutDir = (Join-Path $env:USERPROFILE "Downloads")
)
$p = @{ ConnectionString=$ConnectionString; DriverJar=$DriverJar; DbFolder=$DbFolder; HelpPath=$HelpPath; OutDir=$OutDir }
switch ($Mode) {
  "proc"  { & "$PSScriptRoot\run-suite.ps1" @p -Types proc -Procs $Selection -ProcValues $ProcValues -IncludeAuth $IncludeAuth }
  "props" { & "$PSScriptRoot\run-suite.ps1" @p -Types props -Props $Selection }
  "cud"   { & "$PSScriptRoot\run-suite.ps1" @p -Types cud -CudTables $Selection -ConfirmAccount $ConfirmAccount -CudTag $CudTag -CudSeed $CudSeed -CudCleanup $CudCleanup }
}
exit $LASTEXITCODE
