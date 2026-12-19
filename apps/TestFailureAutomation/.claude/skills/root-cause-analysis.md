---
name: root-cause-analysis
description: Build the fat-jar and launch Root Cause Analysis in a new PowerShell window. Invoke with /root-cause-analysis. Accepts -SkipBuild flag.
triggers:
  - "root cause analysis"
  - "rootCauseAnalysis"
  - "root-cause-analysis"
  - "rca"
---

Run `scripts\RootCauseAnalysis.ps1` from the repo root.
Pass `-SkipBuild` if the user says to skip building.

```powershell
& "d:\Projects\TestFailureAutomation\scripts\RootCauseAnalysis.ps1"
# or with skip build:
& "d:\Projects\TestFailureAutomation\scripts\RootCauseAnalysis.ps1" -SkipBuild
```

Use the PowerShell tool (foreground, not background — it opens a new window). 120000ms timeout is fine.
Report back what it prints.
