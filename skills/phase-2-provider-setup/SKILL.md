---
name: phase-2-provider-setup
description: Phase 2 - open the Provider Setup UI (setup, run tests with auto-fix + patch + Jira draft, build docs, compile check for jdbc/odbc/ado/powerbi/tableau; v25/v26/v27) in a visible terminal window.
---

Do only this; read no other files.

First run only: if `{{TOOLKIT}}\apps\TestFailureAutomation\config\config.properties` or `.env` is missing, tell the user to run `.\install.ps1` again and fill them in (paths in config.properties, credentials in .env); do not read or print .env.
Run it in the user's Terminal panel with `mcp__terminal__run_in_terminal` (load via ToolSearch `select:mcp__terminal__run_in_terminal` if needed). Omit `cwd`. Title the tab "Provider setup".
```powershell
& '{{TOOLKIT}}\apps\TestFailureAutomation\scripts\RunProviderSetup.ps1'
```
Popup: Version (v26 default), Edition (jdbc/odbc/ado/powerbi/tableau), Action (Setup / Run tests / Build docs / Compile check).
Options: Multiple providers, one after another (type several provider names separated by commas; each runs to completion before the next, windows close by themselves, logs go to Downloads/batch-<provider>-<action>-<date>.log); SVN/Git update (checked by default); Open in IntelliJ (Setup only); Already existing provider setup (unchecked = set up the provider first, checked = skip setup).
Run tests: field is pre-filled with the provider's failed tests from apps\TestFailureAutomation\reports\providers-report-<version>.html. If tests fail, headless Claude follows skills\SKILL.md, then writes a patch and a Jira draft to Downloads.
Each action runs in its own terminal window.
Reply in one line: window opened.

Why the Terminal panel and not Start-Process: the sandboxed tools block the loopback sockets Java needs (error "Unable to establish loopback connection"), and a window started with Start-Process inherits that even with dangerouslyDisableSandbox=true. The Terminal panel runs outside the sandbox.
