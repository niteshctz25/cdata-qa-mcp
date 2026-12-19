---
name: phase-1-report
description: Phase 1 only - generate the providers failure HTML report in a visible terminal window. Args - v25|v26, yesterday|today|yyyy-MM-dd.
---

Do only this; read no other files.

1. If the user's args do not include a version (v25 or v26), ask which version to run (v25 or v26) with AskUserQuestion before doing anything else. Do not guess or use the script default. If a date is also missing, leave it to the script default; do not ask.

2. Run the script in the user's Terminal panel with `mcp__terminal__run_in_terminal` (load it via ToolSearch `select:mcp__terminal__run_in_terminal` if its schema is not loaded). Omit `cwd` (the repo is outside the session folders; the script does its own Set-Location). Title the tab "Providers report".

```powershell
& 'D:\Projects\TestFailureAutomation\scripts\GenerateProvidersReport.ps1' v26 yesterday
```
Append the user's args as extra words (e.g. `v26 yesterday`). Output: `D:\Projects\TestFailureAutomation\reports\providers-report-v<NN>.html`.
Reply in one line: terminal tab opened, args used, report path. Mention that a Chrome window may ask for Microsoft sign-in.

Why the Terminal panel and not Start-Process: the Bash/PowerShell tools run sandboxed, the sandbox blocks the loopback sockets Java needs (error "Unable to establish loopback connection"), and a window started with Start-Process inherits it even with dangerouslyDisableSandbox=true. The Terminal panel runs outside the sandbox.
