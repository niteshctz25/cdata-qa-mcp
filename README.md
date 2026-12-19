# CData QA MCP - everything in one place

```
cdata-qa-mcp/
  skills/                 each skill stays separate; edit the one you need
    qa-hub/                 one entry point: /qa-hub static|build|setup|verify|rules
    static-driver-testing/  opens the Static Test UI (or headless scripts)
    static-driver-bug-report/
    fix-provider-build/
    phase-2-provider-setup/
    qa/                     /qa commands for the shared QA rules (needs the MCP server)
    qa-verify-ticket/
  apps/QueryGeneration/   the web UI (Java 17+): query generation, pagination, procedures, props, CUD, Static Test
  apps/TestFailureAutomation/  Provider Setup tool (Java + Maven): failing-test report, setup, auto-fix
  qa-platform/            Neon schema + MCP server (central rules, change requests, approval, versions)
  install.ps1             copies skills to ~\.claude\skills and sets QUERYGEN_HOME
```

**Full setup and usage guide (skills, driver testing, MCP, requesting rules/features): [docs/GUIDE.md](docs/GUIDE.md)**

## Install (each team member)
```powershell
.\install.ps1          # add -Mcp to also create the MCP virtual environment
```
Then in Claude Code: `/qa-hub static` opens the UI. The other routes: `build`, `setup`, `verify`, `rules`.

## Update flow
Edit the file in `skills/<name>/` (or `apps/`, `qa-platform/`), commit, push. Teammates `git pull` and re-run `.\install.ps1`.

## Not included (lives elsewhere on purpose)
- `apps/TestFailureAutomation`: your `config/config.properties` and `.env` (credentials) are created locally by `install.ps1` and are git-ignored. Never commit them.
- `fix-provider-build` and `qa-verify-ticket` use your local driver sources, installed jars and `az`/git.
- Connection strings, tokens and the Neon owner string: never commit them. `qa-platform/.gitignore` excludes `.env`.

## Central rules (optional, Neon)
See `qa-platform/README.md`: run the two migrations, import the seed, create users, register the MCP server.
