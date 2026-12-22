# CData QA MCP - Team Guide

Three things you can do with this repository:
1. **Run driver tests** from Claude Code (with a web UI).
2. **Use the shared QA rules** (`/qa` commands) and suggest new ones.
3. **Update the tools** for everyone.

---

## 1. Set up on your computer (once)

**You need:** Claude Code, Git, JDK 17+, Python 3.10+ (Python only for step 1.3).

### 1.1 Get the code
```powershell
git clone https://github.com/niteshctz25/cdata-qa-mcp.git
cd cdata-qa-mcp
.\install.ps1
```
Close and reopen your terminal and Claude Code afterwards. This installs the skills and sets `QUERYGEN_HOME`.

### 1.2 Check it works
In Claude Code type `/qa-hub`. It should list the tools.

### 1.3 Connect the shared QA rules (optional, needs two values from your QA admin)
Ask your QA admin for: **(a)** the team connection string and **(b)** the team token (the same token for everyone). Then run:
```powershell
cd cdata-qa-mcp\qa-platform
.\register-mcp.ps1
```
Paste the two values when asked (nothing shows as you type). Start a **new** Claude Code session and type `/qa status`. It should show the active rules version.

Keep the string and token private: never paste them into chat, tickets or files in the repo.

---

## 2. Everyday use

### 2.1 Commands
| Type | What it does |
|---|---|
| `/qa-hub static` or `/static-driver-testing` | open the driver testing UI |
| `/qa-hub build <Provider>` | find and fix a failing provider build |
| `/qa-hub setup` | provider setup, tests, docs, compile check |
| `/qa-hub verify DRIVERS-12345` | read-only QA verification of a ticket |
| `/qa-hub rules` | same as `/qa` (shared QA rules) |
| `/static-driver-bug-report` | turn a test run's failures into a bug document |
| `/qa status` | is the shared rules server active, which version |
| `/qa cases VARCHAR` | list test cases (leave the type out for all) |
| `/qa skills` | list shared skills (ask for one by name to read it) |
| `/qa operators VARCHAR` | operators supported for a data type |
| `/qa rules VARCHAR` | all rules (operators and capabilities) for a data type |
| `/qa capabilities` | column capabilities (Filterable, Sortable ...) |
| `/qa history` | published rule versions |
| `/qa propose <idea + source>` | suggest a new rule or test case |
| `/qa mine <your name>` | your suggestions and their status |
| `/qa help` | list of `/qa` commands |

### 2.2 Driver testing step by step
1. Type `/static-driver-testing`. A terminal tab opens and the UI starts at `http://localhost:5000`. Keep that tab open.
2. Click **Configure** and fill in: connection string, driver jar (`<install>\lib\cdata.jdbc.<product>.jar`), driver class, and the `db` folder. Click **Save & Connect**.
3. Open **Static Test** (top bar). Tick what to run:
   - **SELECT**: filters, server- vs client-side filtering, query slicing, JOINs, aggregates, enums. Pick tables.
   - **CUD**: INSERT/UPDATE/DELETE. Pick tables, type the **TEST account** name to confirm. **Never use production.**
   - **Stored Procedures**, **Driver Properties**, **Authentication**.
4. Click **Run**, watch the console, then **Download workbook** (one Excel file, four sheets, also saved to Downloads).
5. PASS = correct, WARN = unexpected but generic or the API refused a value, FAIL = driver problem. Read the Comments column: it shows where each filter ran and how many requests were made.
6. For FAIL rows run `/static-driver-bug-report`.

No UI? Tell Claude "test this driver" with the connection string and jar. It lists tables, procedures and properties and asks what to run.

### 2.3 Suggest a new rule or test case
Type `/qa propose` with the idea **and where it comes from** (a help page or ticket):
```
/qa propose add NOT LIKE for VARCHAR filterable columns, source: help.htm Data Model
```
Claude asks for your name (so the admin knows who requested it) and where it should be implemented: `static-driver-testing` (driver testing), `phase-2-provider-setup` (test failures), `fix-provider-build` (build failures), `qa-verify-ticket` (ticket verification), `new-feature` (a new skill or feature that doesn't exist yet; you give it a name), or `all` if it applies to every skill. Both are shown to the admin on the request. Claude then checks the idea and shows the result, then submits it after you say yes. A QA admin reviews it, and once it is published every team member gets it automatically. `/qa mine <your name>` shows its status.

Before it submits, Claude also searches your local copy of this repository for the exact places where the feature is implemented or tested (a skill section, a script, app code), and for where coverage is missing. It lists each place as a file path, line numbers and a one-line note, plus the git commit the line numbers refer to. Check that list and correct it. The admin then reviews not only which skill is affected but the exact lines to change. Locations are required, except when you choose `new-feature`. Before anything is sent, a review window shows everything that will be submitted (title, your name, skill, source, the change, the check result, and each code location). Choose Submit, Change something or Cancel. Tip: `git pull` and commit or stash your changes first so the line numbers match what the admin sees.

---

## 3. Update or add something

### 3.1 Test rules and test cases
Use `/qa propose` (above). Do not edit rules by hand.

### 3.2 Skills, the UI, or scripts
Everything lives in this repository:

| What | Where |
|---|---|
| A skill's instructions | `skills\<name>\SKILL.md` (scripts in `skills\<name>\scripts`) |
| The driver testing UI and engine | `apps\QueryGeneration\src` |
| Shared rules server | `qa-platform` |

Steps:
```powershell
cd cdata-qa-mcp
git pull
git checkout -b my-change
```
1. Edit the file you need.
2. Test it: reinstall with `.\install.ps1` and try the command in Claude Code. For the UI, run `/static-driver-testing` and check the page.
3. Commit and push your branch:
   ```powershell
   git add .
   git commit -m "Short description of the change"
   git push -u origin my-change
   ```
4. Open a Pull Request on GitHub. Once it is merged, everyone runs `git pull` and `.\install.ps1`.

No write access? Open an **Issue** on GitHub describing what you need, with an example and the expected result.

### 3.3 Adding a new skill
Create `skills\<new-name>\SKILL.md` with this header, then follow 3.2:
```
---
name: new-name
description: When to use it, in one or two sentences.
---
(instructions)
```
To make it reachable from `/qa-hub`, add one line for it in `skills\qa-hub\SKILL.md`.

---

### 3.4 Provider setup (`/qa-hub setup`)
The Provider Setup tool is included in `apps\TestFailureAutomation` (Java + Maven; you need Maven or IntelliJ's bundled Maven, JDK 17+, Git and SVN).
1. Run `.\install.ps1`. On the first run it creates `apps\TestFailureAutomation\config\config.properties` and `.env` from the templates.
2. Edit `config\config.properties`: your local paths (drivers repo, libs, tests, svn.exe, IntelliJ).
3. Edit `.env`: **your own** Azure DevOps token, Jira credentials and build-report login. These files are git-ignored: never commit or share them.
4. Type `/qa-hub setup`. A window opens: choose version, edition and action (Setup / Run tests / Build docs / Compile check).
5. "Run tests" pre-fills failing tests from `reports\providers-report-<version>.html`. To refresh that report run `apps\TestFailureAutomation\scripts\GenerateProvidersReport.ps1 v26 yesterday`.
To change this tool, edit files under `apps\TestFailureAutomation` (see 3.2).

## 4. Troubleshooting
| Problem | Fix |
|---|---|
| A command is not found | Run `.\install.ps1`, restart Claude Code |
| `/qa` says tools are missing | Run `claude mcp list`. If `qa-knowledge` is absent, run `qa-platform\register-mcp.ps1`, then start a **new** session |
| `qa-knowledge` shows "Failed to connect" | Run `register-mcp.ps1` again; check the two values with your QA admin |
| `unauthenticated` | The team token is wrong or was changed: ask your QA admin for the current one |
| UI says project not found | Open a new terminal (so `QUERYGEN_HOME` is set) |
| `javac` not found | Install JDK 17+ and reopen the terminal |
| "Unable to establish loopback connection" | Start the UI through the skill (Claude Terminal panel), not from a sandboxed tool |

## 5. Safety
- CUD tests write data: test accounts only.
- Never commit or paste connection strings or tokens.
- Check a workbook before sharing it outside the team.
- Do not invent driver support: every rule needs a documented source.
