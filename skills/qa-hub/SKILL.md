---
name: qa-hub
description: One entry point for the QA/driver tools. Use /qa-hub static|build|setup|verify|report|rules [args]. Routes to exactly one existing skill; it holds no logic of its own, so each tool is still updated in its own skill.
---

Route by the first argument; invoke ONLY the matching skill via Skill and pass the remaining args. Do not read other files.

- `static` -> `static-driver-testing` (opens the Static Test UI: SELECT / CUD / procs / auth / properties -> one workbook)
- `build` -> `fix-provider-build` (provider name + failure date/build)
- `setup` -> `phase-2-provider-setup` (Provider Setup UI)
- `verify` -> `qa-verify-ticket` (DRIVERS ticket key or URL)
- `report` -> `phase-1-report` (v25|v26, date)
- `rules` -> `qa` (central QA rules: status, cases, skills, propose, approve, publish ...)
- No arg -> list these six and ask which one.

Never copy another skill's steps here; to change a tool, edit that tool's own SKILL.md.
