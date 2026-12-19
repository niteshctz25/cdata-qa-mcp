# QA Toolkit - Setup and Usage Guide

Two parts, independent of each other:

1. **Skills + Static Test UI** - slash commands in Claude Code and the web UI for driver testing. Needs only Git, Java 17+ and Claude Code.
2. **Central QA rules (MCP + Neon)** - shared, versioned rules and an approval flow for new test cases. Optional; needs Python 3.10+ and a Neon database.

---

## Part 1 - Skills and the driver-testing UI

### 1.1 Prerequisites
| Need | Check |
|---|---|
| Claude Code (desktop app or CLI) | `claude --version` |
| Git | `git --version` |
| JDK 17 or newer | `javac -version` (the UI compiles itself on first run) |
| A CData JDBC driver install | folders `lib\` (jar), `db\` (RSD/RSB), `help\help.htm` |

### 1.2 Install
```powershell
git clone https://github.com/niteshctz25/qa-toolkit.git
cd qa-toolkit
.\install.ps1
```
- Copies every folder in `skills\` to `%USERPROFILE%\.claude\skills`. Existing copies are kept as `<name>.bak-<time>`.
- Sets the user variable `QUERYGEN_HOME` to `apps\QueryGeneration`. **Open a new terminal / restart Claude Code afterwards.**
- Update later: `git pull` then `.\install.ps1`.
- If you do not have `D:\Projects\TestFailureAutomation`, the `phase-1-report` and `phase-2-provider-setup` skills will not work (they call scripts there). The others do not need it.

### 1.3 One entry point: `/qa-hub`
Type it in Claude Code; it runs exactly one tool.

| Command | Runs | Use it when |
|---|---|---|
| `/qa-hub static` | static-driver-testing | test a static / semi-dynamic CData JDBC driver |
| `/qa-hub build <Provider> [date]` | fix-provider-build | a provider build fails on CI |
| `/qa-hub setup` | phase-2-provider-setup | set up a provider, run tests, build docs, compile check |
| `/qa-hub verify DRIVERS-12345` | qa-verify-ticket | read-only QA verification of a Jira ticket |
| `/qa-hub report v26 yesterday` | phase-1-report | providers failure HTML report |
| `/qa-hub` | - | lists the five and asks |

You can also call each skill directly, e.g. `/static-driver-testing`. Each tool lives in its own `skills/<name>/SKILL.md`, so each can be changed on its own.

### 1.4 Driver testing from Claude Code (UI mode)
1. In Claude Code type `/static-driver-testing` (or `/qa-hub static`). Claude opens a Terminal tab and starts the app; the browser opens at `http://localhost:5000`. Keep that terminal tab open while you work.
2. Click **Configure** and fill in:
   - **Connection String** (your credentials; they stay on your machine, and are masked in the reports)
   - **CData Driver JAR Path**: `<install>\lib\cdata.jdbc.<product>.jar`
   - **Driver Class Name**: e.g. `cdata.jdbc.pipedrive.PipedriveDriver`
   - **RSD Folder Path**: `<install>\db` (for drivers with schemas, the `Schema=` value in the connection string picks the subfolder)
   - Click **Save & Connect**.
3. Open the **Static Test** page (header button).
4. Tick the test types you want:
   - **SELECT** - filters, mirror/pseudo columns, server- vs client-side filtering, query slicing, 404 handling, subqueries, aggregates, JOINs, enums. Pick the tables/views.
   - **CUD** - limited INSERT/UPDATE/DELETE plus the BatchSize check. Pick tables explicitly (never all). Type the name of a **TEST account** to confirm writes; add seed ids for parent records if needed; use a new run tag per run. **Never run CUD against production.**
   - **Stored Procedures** - pick procedures (optionally give real parameter values).
   - **Driver Properties** - pick the Miscellaneous properties to check.
   - **Authentication** - documented auth properties, invalid/omitted secrets, bad `AuthScheme`.
5. Click **Run**. The console shows progress. When done, click **Download workbook**: one Excel file with four sheets (CRUD Operations, Stored Procedures, Authentication, Driver-Specific Properties); a copy is also written to `Downloads\StaticDriver_<product>_TestReport_<time>.xlsx`.
6. Read the result: **PASS** = proven correct; **WARN** = unexpected but generic, or the API refused a generated value; **FAIL** = driver problem. Filtering that should run on the server but runs client-side is a FAIL even if the rows are right.
7. For FAIL rows run `/static-driver-bug-report` to turn them into a bug document and patches in Downloads.

Other pages in the same UI (header buttons): object browser with query generation and validation, **Pagination**, **Procedures**, **Driver Props**, **CUD**.

### 1.5 Driver testing in chat (no UI)
Tell Claude: "Test the driver with this connection string and jar `<path>`". It lists tables, procedures and properties as numbered lists and asks what to run (for example `SELECT: 1-10; CUD: 3,4; procs: 2,5; props: 1,5; auth: yes`), asks you to approve the test account before any CUD, then runs everything and reports counts and the workbook path. Use this when you want it scripted or headless.

### 1.6 The other skills in short
- **fix-provider-build** - give a provider name and when it started failing. It reproduces the build, finds the PR that broke it in git history, applies and verifies a fix, and drafts a Jira ticket in chat.
- **qa-verify-ticket** - give a DRIVERS key or URL. It reads the ticket, comments and PRs, builds the scenario matrix, runs read-only JDBC tests on your installed jars, saves cases and logs to `D:\LogFile\<KEY>`, and drafts a QA comment in chat. It never writes to Jira.
- **static-driver-bug-report** - run after a driver test. Groups identical failures, adds query, result, API request/response, root cause and proposed fix; writes a `.docx` and patches to Downloads.
- **phase-1-report / phase-2-provider-setup** - open the failure report and the provider setup window (need `D:\Projects\TestFailureAutomation`).

---

## Part 2 - Central QA rules (MCP + Neon)

Everyone reads the same approved rules; anyone can propose a new rule or test case; only QA admins approve and publish. Rules are versioned (V1.0, V1.1 ...); nothing is overwritten.

### 2.1 One-time setup by the owner / QA admin
1. Create a Neon project (the Free plan is enough). From **Connect** copy the connection string - this is the **owner string**. Keep it private; never commit it or paste it into chat.
2. Run both migrations (SQL Editor, or `psql "<owner string>" -f <file>`): `qa-platform\migrations\001_schema.sql`, then `002_change_management.sql`.
3. Create the team role: run the `CREATE ROLE qa_mcp_app ...` and `GRANT ...` block at the bottom of `002_change_management.sql` (choose a password). Build its connection string like step 1 with that user and password - this is the **team string**. It cannot write to any table or read the users table.
4. In your own terminal:
   ```powershell
   $env:DATABASE_URL = "<owner string>"
   pip install "psycopg[binary]"
   python -I qa-platform\import_rules.py --dry-run     # counts only
   python -I qa-platform\import_rules.py               # loads seed/rules.json + skills, publishes V1.0
   ```
5. Review `qa-platform\seed\rules.json` (see its `_note`): operator sets per data type come from the static-driver-testing skill; confirm them for your drivers.
6. Create a token per person (printed once, send it privately):
   ```powershell
   python qa-platform\admin\create_user.py you@company.com qa_admin "Your Name"
   python qa-platform\admin\create_user.py colleague@company.com member "Colleague"
   ```

### 2.2 Install the MCP server (every team member)
```powershell
cd qa-toolkit\qa-platform\mcp_server
python -m venv .venv
.venv\Scripts\pip install -r requirements.txt
claude mcp add qa-knowledge --scope user --env DATABASE_URL="<team string>" --env QA_TOKEN="<your personal token>" -- "$PWD\.venv\Scripts\python.exe" "$PWD\server.py"
claude mcp list
```
`qa-knowledge` should be listed as connected. Restart Claude Code, then ask: "get the active QA rules version". (`.\install.ps1 -Mcp` creates the venv for you.)

### 2.3 Reading rules
Ask Claude, for example: "get the supported operators for VARCHAR", "get the test cases for INTEGER", "show the rule history". Tools: `get_active_version`, `get_latest_rules`, `get_rule_by_data_type`, `get_supported_operators`, `get_column_capabilities`, `get_test_cases`, `get_rule_history`, `list_skills`, `get_skill`. If the database is unreachable the tools fail with a clear error; do not fall back to old local rules.

### 2.4 How to request a new rule or test case (any member)
Ask Claude in plain words, always with a source:
> "Propose adding NOT LIKE for VARCHAR, Filterable. Source: <help page or ticket>."

Claude calls `validate_rule_change` then `submit_rule_change`. The database checks: data type, operator and capability exist, the driver exists, the rule is not already there, no conflict with an existing rule, and a source is given. Support by the target driver cannot be checked automatically - the reviewer confirms it against the driver documentation or a real run. Status becomes `PENDING_REVIEW`. Use "save as draft" to keep it unsubmitted; `get_my_changes` shows your requests and their status; `update_draft_change` edits your own.

Proposal shapes:
- `add_rule`: `{action, driver?, data_type, operator, capability, supported?, source}`
- `add_test_case`: `{action, driver?, data_type?, code, title, description, expected}`

### 2.5 Review and publish (QA admin)
1. "Show pending changes" -> `get_pending_changes`.
2. "Show change 12" -> `get_change_details`: existing vs proposed, fresh validation, impact, history.
3. "Approve change 12" or "Reject change 12, reason ..." (a reason is required). Approving does not publish.
4. "Publish change 12" -> re-validates against the current version, creates the next version (for example V1.1), moves the active pointer in one transaction, writes the audit log.
5. Roll back with "Roll back to V1.0": publishes a **new** version equal to V1.0; history is never deleted.
Members calling admin tools get `forbidden` from the database itself.

### 2.6 Requesting a feature in the tools themselves (skills, UI, scripts)
Rules go through the MCP flow above. Changes to the **tools** go through GitHub:
1. Open an Issue in the repo describing what you need, an example, and the expected result.
2. Or make the change: edit the file (`skills\<name>\SKILL.md`, `apps\QueryGeneration\src\...`), commit on a branch, open a Pull Request. A QA admin reviews and merges.
3. After merging, everyone runs `git pull` and `.\install.ps1`.

---

## Troubleshooting
| Symptom | Fix |
|---|---|
| `/qa-hub` or a skill is not found | Run `.\install.ps1`, restart Claude Code |
| UI says `QueryGeneration project not found` | Open a new terminal (so `QUERYGEN_HOME` is set) or set it to `...\qa-toolkit\apps\QueryGeneration` |
| `javac` not found | Install JDK 17+ and reopen the terminal |
| "Unable to establish loopback connection" | Start the UI from the Claude **Terminal panel** (the skill does this), not from a sandboxed tool |
| UI port busy | It picks the next free port from 5000; read the URL printed in the terminal |
| MCP not listed | Re-run `claude mcp add`; check Python path points to `.venv\Scripts\python.exe` |
| `unauthenticated` from a tool | `QA_TOKEN` is missing or wrong; ask the admin to re-issue it |
| `forbidden: QA admin role required` | Expected for members; ask a QA admin |
| `validation failed` | Read the error list; usually a missing source, an unknown type/operator, or a duplicate |
| Driver test FAIL on filtering | Check the Comments column: where the predicate ran (server / client), request count, expected vs actual rows |

## Safety rules
- CUD tests write to the connected account: test accounts only, never production.
- Never commit or paste connection strings, tokens or the Neon owner string. `.env` files are git-ignored.
- Reports mask secrets, but check a workbook before sharing it outside the team.
- The central rules are the source for test generation: do not invent driver support; every rule needs a documented source.

## Not built yet
A thin shared SKILL.md that makes the testing skills fetch rules from the MCP server automatically (Phase 4), and CData JAR execution logging into Neon (Phase 5). For now the MCP server serves and manages rules; the testing skills still use their built-in rules.
