---
name: generate-report
description: Build the fat-jar and run the Providers Report generator. Accepts date args like "yesterday", "today", or an explicit yyyy-MM-dd. Invoke with /generate-report [date].
triggers:
  - "generate report"
  - "generateReport"
  - "generate-report"
  - "providers report"
---

Run `scripts\GenerateProvidersReport.ps1` from the repo root.
Pass any date arguments the user provides (e.g. "yesterday", "today", or "2026-08-30").

```powershell
& "d:\Projects\TestFailureAutomation\scripts\GenerateProvidersReport.ps1" [args]
```

Use the PowerShell tool with `run_in_background: true` and a 300000ms timeout.
Report back what it prints, including the resolved date line.
