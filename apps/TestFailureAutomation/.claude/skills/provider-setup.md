---
name: provider-setup
description: Run the Provider Setup UI — builds the fat-jar then launches the Provider Setup Java app. Invoke with /provider-setup.
triggers:
  - "provider setup"
  - "providerSetup"
  - "provider-setup"
---

Run `scripts\RunProviderSetup.ps1` from the repo root.

```powershell
& "d:\Projects\TestFailureAutomation\scripts\RunProviderSetup.ps1"
```

Use the PowerShell tool with `run_in_background: true` and a 300000ms timeout.
Report back what it prints.
