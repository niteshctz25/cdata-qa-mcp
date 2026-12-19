# ðŸ§ª Test Failure Report + Provider Setup

> **An AI-assisted automation tool for CData QA engineers** -- automatically detects failing NUnit providers from the nightly build report, enriches them with Jira/Azure DevOps context via parallel multi-agent architecture, and generates a presentation-ready HTML report. Also provides one-click local provider setup for debugging and Merged PR Report via git history.

---

## ðŸ“‹ Table of Contents

1. [Overview](#overview)
2. [Prerequisites](#prerequisites)
3. [Quick Start](#quick-start)
4. [Phase Commands Reference](#phase-commands-reference)
5. [System Architecture](#system-architecture)
5. [Multi-Agent Architecture (Phase-1)](#multi-agent-architecture-phase-1)
6. [Phase-1 -- Failure Report](#phase-1--failure-report)
8. [Phase-2 -- Provider Setup](#phase-2--provider-setup)
   - [AI Files Deployed by Provider Setup](#ai-files-deployed-by-provider-setup)
[Phase-3 -- Merged PR Report](#phase-3--merged-pr-report)
10. [End-to-End Workflow and File Map](#end-to-end-workflow--file-map)
11. [Configuration](#configuration)
12. [Data Source URLs](#data-source-urls)
13. [Output & Report Layout](#output--report-layout)
14. [Technology Stack](#technology-stack)
15. [Project Structure](#project-structure)
16. [Where AI Is Used](#where-ai-is-used)
17. [Known Limitations](#known-limitations)
18. [Troubleshooting](#troubleshooting)

---

## Overview

| Phase | Purpose | Trigger | Output |
|---|---|---|---|
| **Phase-1** -- Find Test Failure Providers | Scrape nightly build report -> filter failures -> enrich with Jira/Azure/failure history via 3 parallel agents -> generate styled HTML report | `"Generate the latest report"` / date / no args | `providers-report.html` opened in browser |
| **Phase-2** -- Provider Setup | Popup: provider, edition (jdbc/odbc/ado/powerbi/tableau), version (v25/v26/v27, default v26), action (Setup / Run tests / Build docs / Compile check). Setup builds the provider + tcl project (+ IntelliJ for jdbc/odbc). Run tests pre-fills the provider's failed tests from `providers-report-<version>.html`, runs them, and on failure starts a headless Claude fix using `skills/SKILL.md`, writing a patch + Jira draft to Downloads | `"Provider Setup"` | Project / test run / patch + Jira draft |
| **Phase-3** -- Merged PR Report | Correlate failing providers with recently merged PRs via git log -- generates separate analysis report | `"Root Cause Analysis"` | `root-cause-analysis-report.html` opened in browser |

**Audience**: QA Test Engineers at CData who need a daily snapshot of which providers are broken, whether fixes are in progress, and which providers to pick up first.

---

## End-to-End Workflow & File Map

This section traces the full lifecycle -- from detecting a failing provider to a merged test fix -- showing exactly which commands to run, which files are created/read at each stage, and what the AI agent does.

---

### Stage 1 -- Detect: Which providers are failing today?

**Command:** `powershell -File scripts/GenerateProvidersReport.ps1`

```
  scripts/GenerateProvidersReport.ps1
       |
       v  mvn package  ->  java -jar ... (Phase-1)
       |
       +- Scrapes: https://cdatabuildrep.azurewebsites.net/ (Edge CDP, SSO session)
       +- Agent 1: POST /rest/api/3/search/jql  ->  Jira tickets per provider
       +- Agent 2: GET  /pullRequests           ->  Open PRs per provider
       \- Agent 3: GET  /Product?provider=...   ->  "Failing since" date per provider
                                                         |
                                                         v
                                  reports/providers-report.html   (opens in browser)
```

**Files read:** `.env` (credentials), `config/config.properties` (version)
**Files written:** `reports/providers-report.html`

> Look at the **Pickup Priority-N** column (red badge, no open PR/Jira) -- those are the providers to work on.

---

### Stage 2 -- Setup: Prepare a provider debug project

**Command:** `powershell -File scripts/RunProviderSetup.ps1`

Swing popup appears -> enter provider name (e.g. `Exchange`), pick edition (jdbc/odbc/ado/powerbi/tableau), version (v25/v26/v27) and action. Options: SVN/Git update (on by default), Open in IntelliJ (Setup only), Already existing provider setup (off by default; on = skip setup/build). The `tcl` project step runs for jdbc/odbc/ado/powerbi (tableau has none); IntelliJ and `CLAUDE.md` apply to jdbc/odbc only.

```
  SetupMain
       |
       +- DebugSetupService  ->  builds temp PowerShell script
       |   |
       |   +- [0a]  git pull        (drivers repo)
       |   +- [0b]  svn update      (libs)
       |   +- [0c]  svn update      (tests)
       |   +- [1/3] make data prod=ProviderExchange
       |   +- [2/3] make data _urls _jdbc
       |   +- [3/3] tcl jdbcproj.tcl ProviderExchange
       |   \- [4]   idea64.exe ProviderExchange_jdbc.ipr
       |
       \- AI file setup (runs in parallel, in the Java process):
           +- reads   skills/copilot-instructions-template.md
           +- inlines skills/SKILL.md  (full content)
           |
           +- Location 1  {drivers.path}/ProviderExchange/tests/
           |   \- CLAUDE.md   (single self-contained file: provider context + full pipeline)
           |
           \- Location 2  {tests.path}/ProviderExchange/tests/
               \- CLAUDE.md   (same — skipped with warning if directory not found)
```

**Files read:** `config/config.properties`, `skills/copilot-instructions-template.md`, `skills/SKILL.md`

**Files created after setup completes:**

| File | Location | Content |
|---|---|---|
| `ProviderExchange_jdbc.ipr` | `{drivers.path}/Release/projects/ProviderExchange_jdbc/` | IntelliJ project (opened automatically) |
| `CLAUDE.md` | `{drivers.path}/ProviderExchange/tests/` | Provider context + full AI pipeline: find failures -> root cause -> fix -> Jira |
| `CLAUDE.md` | `{tests.path}/ProviderExchange/tests/` | Same — works with Claude Code, GitHub Copilot, and any other AI agent |

> Open the `ProviderExchange_jdbc` project in IntelliJ, run the tests (Shift+F10). IntelliJ writes results to:
> `%LOCALAPPDATA%\JetBrains\IdeaIC2025.2\testHistory\ProviderExchange<hash>\*.xml`

---

### Stage 3 -- Root Cause: Which PR broke the tests?

**Command:** `powershell -File scripts/RootCauseAnalysis.ps1 -SkipBuild`

Swing popup -> set date range from `[failureStartDate - 16 days]` to today.

```
  RootCauseMain
       |
       +- GitLogService: git log --grep="Merged PR" --since=<start> --until=<end>
       |     (runs in {drivers.path})
       |
       +- PRExtractor: parse commit messages
       |     -> PRCommit(prNumber, jiraKeys, description, hash, date)
       |
       +- FailureMapper: match PRs to failing providers
       |     search terms: "ProviderExchange", "exchange", provider Jira keys
       |     impactArea filter: Core, ExecModel, Code, Cnx, ProviderBase, ProviderExchange
       |
       \- ReportGeneratorPhase3
             |
             v
    reports/root-cause-analysis-report.html   (opens in browser)
```

**Files read:** `config/config.properties`, `config/pr-ignore-authors.txt`
**Files written:** `reports/root-cause-analysis-report.html`

**Confidence scoring:**

| Score | Meaning |
|---|---|
| 80-90% | PR title + Jira key both match -- very likely root cause |
| 50-70% | Weak text match only -- worth checking |
| 10-30% | No PR found in window -- likely older change |

---

### Stage 4 -- Fix: Open the provider's `tests/` folder in any AI agent

Open the `ProviderExchange/tests/` folder in Claude Code or VS Code (it has `CLAUDE.md` from Stage 2). Then say:

```
Fix ProviderExchange
```

or

```
fix the failing tests
```

The AI agent reads `CLAUDE.md` (a single self-contained file placed there by Stage 2) and executes this **automatically, end-to-end**:

```
  AI AGENT (reads CLAUDE.md — provider context + full pipeline inlined)
       |
       +- Phase 1: Root Cause Analysis
       |   +- Failure start date (in priority order):
       |   |     1. User command  ->  "fix the failing tests (2026-06-04 (6 days ago))"
       |   |     2. Build website ->  cdatabuildrep.azurewebsites.net/Product?provider=...&version=26&date=TODAY
       |   |                          reads version from config.properties (v26 -> 26)
       |   |                          retries up to 15 days back if today has no data
       |   |     3. Local report  ->  reports/providers-report.html -> Failure Started cell
       |   |     4. None found    ->  agent asks user — does NOT fall back to today
       |   +- IntelliJ test history XML  ->  parse <test status="failed"> nodes
       |   |     -> extract: test name, actual vs expected values, stack trace line
       |   |     -> classify: IsArray / ColumnCapabilities / IUD / Other
       |   \- git log  ->  expanding windows centred on FAILURE_DATE (±2d, +10d, +10d, +10d, +30d)
       |
       +- Phase 2: Fix Failing Tests
       |   +- Read failing test file + stack trace line number
       |   +- Read relevant  {drivers.path}/ProviderExchange/scripts/*.rsd
       |   +- Apply fix rules from CLAUDE.md
       |       IsArray failure      ->  section "Fix IsArray"
       |       ColumnCapabilities   ->  section "Fix ColumnCapabilities"
       |       IUD flags            ->  check RSD POST/MERGE/DELETE operations
       |       Other assertion      ->  section "Universal Fix-Flow"
       |   +- Edit test file directly (no scripts -- direct file edits)
       |   +- User re-runs tests in IntelliJ (Shift+F10)
       |   +- Agent auto-reads latest XML from testHistory folder
       |   \- Repeat until <test status="failed"> count = 0
       |
       \- Phase 3: Generate Jira ticket draft
           +- Uses FAILURE_DATE + FAILURE_DAYS from Phase 1 (no second fetch)
           \- Saves to  C:\Users\NiteshSingh\Downloads\jira-ticket-Exchange-<date>.txt
```

**Files read by agent:**

| File | Purpose |
|---|---|
| `CLAUDE.md` | Provider context + full pipeline (single self-contained file) |
| `config/config.properties` | Build version (v25/v26) for build report URL |
| `%LOCALAPPDATA%\...\testHistory\ProviderExchange*\*.xml` | Exact failing tests + assertion diffs |
| `reports/providers-report.html` | Failure start date (offline fallback) |
| `{drivers.path}/ProviderExchange/scripts/*.rsd` | Current column definitions |

**Files edited by agent:**

| File | Change |
|---|---|
| `{drivers.path}/ProviderExchange/tests/OfflineMetadataTests*.java` | Updated `assertEquals(...)` values to match current RSD |
| *(or)* `{tests.path}/ProviderExchange/tests/*.java` | Same -- whichever path the project uses |

**Output -- Jira ticket auto-saved to Downloads:**

The agent automatically writes the completed ticket to:
`C:\Users\NiteshSingh\Downloads\jira-ticket-Exchange-<date>.txt`

Example ticket content:
```
Project:      DRIVERS
Issue Type:   Bug
Title:        ProviderExchange: Fix OfflineMetadataTest failing since DRIVERS-54866
Labels:       test-fix, metadata
Linked to:    "is caused by" -> DRIVERS-54866
Description:
  Root cause: PR #80234 merged 2026-04-18 -- DRIVERS-54866 "Add ColumnCapabilities to Exchange columns"
  Changed: Exchange.rsd -- isInsertable/isUpdateable/isDeletable attributes added to 3 columns
  Fix: Updated assertEquals bitmask values in OfflineMetadataTests_jdbc.java (lines 142, 167, 203)
  Old: assertEquals(0, capabilities)
  New: assertEquals(7, capabilities)   // isInsertable|isUpdateable|isDeletable
  Files: ProviderExchange/tests/OfflineMetadataTests_jdbc.java
```

---

### Full Lifecycle Summary

```
  QA Morning Routine
  ==================

  1. GenerateProvidersReport.ps1
       |  reads  : build report website + Jira + Azure DevOps
       |  writes : reports/providers-report.html
       v
     [ Open report -> look for Pickup Priority-N providers ]

  2. RunProviderSetup.ps1   (for chosen provider, e.g. "Exchange")
       |  runs   : git pull + svn update + make + tcl + IntelliJ
       |  writes : ProviderExchange_jdbc.ipr  (IntelliJ project)
       |  writes : CLAUDE.md  (2 locations — provider context + full pipeline inlined)
       v
     [ Run tests in IntelliJ -> see failures in test history XML ]

  3. RootCauseAnalysis.ps1 -SkipBuild
       |  reads  : git log in {drivers.path}
       |  writes : reports/root-cause-analysis-report.html
       v
     [ See which PR caused the failures + confidence score ]

  4. Any AI agent (Claude Code / VS Code Copilot): "fix the failing tests"
       |  reads  : CLAUDE.md + testHistory XML + RSD files
       |  edits  : *.java test files   (direct, no scripts)
       |  saves  : Jira ticket → C:\Users\NiteshSingh\Downloads\jira-ticket-<Provider>-<date>.txt
       v
     [ Re-run tests in IntelliJ -> 0 failures -> open saved ticket -> paste into Jira -> commit ]
```

---
## Prerequisites

Everything runs **locally on Windows**. Install these before first use:

### Required for All Phases

| Requirement | Version | Install / Notes |
|---|---|---|
| **Java JDK** | 21+ | [Download JDK 21](https://adoptium.net/) -- must be in `PATH` (`java -version` should work) |
| **Maven** | 3.6+ | Bundled inside IntelliJ IDEA at `C:\Program Files\JetBrains\IntelliJ IDEA <ver>\plugins\maven\lib\maven3\bin\mvn.cmd` -- or install standalone |
| **PowerShell** | 5.1+ | Pre-installed on Windows 10/11 |

### Required for Phase-1 (Failure Report)

| Requirement | Notes |
|---|---|
| **Microsoft Edge** | Must be installed -- used for Azure AD SSO browser automation |
| **CData build report access** | Azure AD SSO account that can access `https://cdatabuildrep.azurewebsites.net/` |
| **Jira API token** *(optional)* | Required for Jira columns. Generate at: https://id.atlassian.com/manage-profile/security/api-tokens |
| **Azure DevOps PAT** *(optional)* | Required for PR columns. Generate at: `https://dev.azure.com/cdatasoftware/_usersSettings/tokens` -- needs `Code (Read)` scope |

### Required for Phase-3 (Merged PR Report)

| Requirement | Notes |
|---|---|
| **Git** | Must be in `PATH` -- used to run `git log` on the drivers repo |
| **Drivers repo** | Local clone of the drivers repository (path configured in `config.properties`) |

---

## Quick Start

### Step 1 -- One-Time Setup

```powershell
# Phase-1 secrets
copy .env.template .env
# -> Open .env and fill in JIRA_USERNAME, JIRA_API_TOKEN, AZURE_DEVOPS_PAT

# Phase-2/3 paths
copy config.properties.template config.properties
# -> Open config.properties and verify paths (drivers.path, libs.path, etc.)
```

> **First run note:** On the very first Phase-1 run, Microsoft Edge will open and you will be prompted to sign in with your CData Microsoft account. After signing in once, the session is saved to `~/.cdatabuildrep-session` and all future runs reuse it silently.

### Step 2 -- Run Any Phase

```powershell
# -- Phase-1: Generate failure report --------------------------
powershell -File scripts/GenerateProvidersReport.ps1
powershell -File scripts/GenerateProvidersReport.ps1 2026-04-14
powershell -File scripts/GenerateProvidersReport.ps1 v26
powershell -File scripts/GenerateProvidersReport.ps1 2026-04-14 v26

# -- Phase-2: Provider setup ----------------------------------
powershell -File scripts/RunProviderSetup.ps1

# -- Phase-3: Merged PR Report -----------------------------
powershell -File scripts/RootCauseAnalysis.ps1
powershell -File scripts/RootCauseAnalysis.ps1 -SkipBuild
```

### Direct Maven + Java (without scripts)

```powershell
mvn package -q
java -Xss4m -jar target/build-test-failure-1.0.0-jar-with-dependencies.jar                       # Phase-1 (today)
java -Xss4m -jar target/build-test-failure-1.0.0-jar-with-dependencies.jar 2026-04-14             # Phase-1 (specific date)
java -Xss4m -jar target/build-test-failure-1.0.0-jar-with-dependencies.jar v26                    # Phase-1 (version)
java -Xss4m -jar target/build-test-failure-1.0.0-jar-with-dependencies.jar "Provider Setup"       # Phase-2
java -Xss4m -jar target/build-test-failure-1.0.0-jar-with-dependencies.jar "Root Cause Analysis"  # Phase-3

# Explicit phase selector (same entry point; extra args go to Phase-1)
java -Xss4m -jar target/build-test-failure-1.0.0-jar-with-dependencies.jar "Phase 1" v26 yesterday  # HTML report
java -Xss4m -jar target/build-test-failure-1.0.0-jar-with-dependencies.jar "Phase 2"                # Provider Setup popup
java -Xss4m -jar target/build-test-failure-1.0.0-jar-with-dependencies.jar "Phase 3"                # PR / root cause report
```

### From the IDE

Run `com.cdata.AppLauncher` with program arguments `Phase 1`, `Phase 2` or `Phase 3`
(Phase-1 also accepts `v26`, a date, etc.). Set the working directory to the repo root so
`reports/`, `skills/` and `config/` resolve.

### From Claude

Personal skills (in `~/.claude/skills`): `/phase-1-report`, `/phase-2-provider-setup`,
`/phase-3-root-cause-analysis`, or the router `/phases 1|2|3|all`. Each opens a visible terminal window.

---

## Phase Commands Reference

All commands run from the repo root. Copy-paste ready.

### Phase-1 -- Generate Failure Report

```powershell
# Today's build (auto-detects version from config.properties)
powershell -File scripts/GenerateProvidersReport.ps1

# Specific date
powershell -File scripts/GenerateProvidersReport.ps1 2026-05-11

# Specific version
powershell -File scripts/GenerateProvidersReport.ps1 v26

# Specific date + version
powershell -File scripts/GenerateProvidersReport.ps1 v25 2026-05-11
```

**Output:** `reports/providers-report.html` -- opened automatically in browser.

---

### Phase-2 -- Provider Debug Setup

```powershell
# Opens a popup to select provider name + edition, then runs full setup
powershell -File scripts/RunProviderSetup.ps1
```

**Actions:** Setup (update, build, tcl project, optional IntelliJ), Run tests, Build docs, Compile check.
**Run tests:** pre-fills the provider's failed tests from `reports/providers-report-<version>.html`, runs them one at a time
(Java tests force US Eastern time), and on failure starts a headless Claude fix using `skills/SKILL.md`.
**Output:** project / test results, plus a patch and Jira draft in `~/Downloads` when a fix was attempted.

> The older interactive `scripts/RunAndFix.ps1` ("Run and fix", v25 only) still exists but is superseded by the Run tests action.

---

### Phase-3 -- Root Cause Analysis (Merged PR Report)

```powershell
# Build fat-jar + open date-range popup + generate report
powershell -File scripts/RootCauseAnalysis.ps1

# Skip Maven build (use existing JAR -- faster when JAR is already built)
powershell -File scripts/RootCauseAnalysis.ps1 -SkipBuild
```

**Output:** `reports/root-cause-analysis-report.html` -- opened automatically in browser.

> **Tip for AI Fix/Analyze workflow:** Always use `-SkipBuild` when Phase-3 is triggered from within an active session (JAR was already built by Phase-1).

---

## System Architecture

### Unified Entry Point -- `AppLauncher`

```
+---------------------------------------------------------------------+
|                        AppLauncher.main(args)                       |
|                                                                     |
|  "Phase 1" / "Phase 2" / "Phase 3" -> explicit phase                |
|  "Provider Setup"     -> Phase-2 (SetupMain)                        |
|  "Run and fix"        -> Phase-2 Run & Fix (RunAndFixMain)          |
|  "Root Cause Analysis"-> Phase-3 (RootCauseMain)                    |
|  else                 -> Phase-1 (CheckFailures)                    |
\---------------------------------------------------------------------+
```

### High-Level Architecture

```
  +---- LOCAL MACHINE or CI/CD AGENT (Windows) -----------------------+
  |                                                                    |
  |  PowerShell 5.1+                                                   |
  |  +-- Maven 3.6+  --> builds fat JAR                               |
  |  \-- Java 21+    --> runs AppLauncher                             |
  |       |                                                            |
  |       +-- Phase-1: Edge CDP (port 9223) -> build report scraping   |
  |       +-- Phase-1: 3 Parallel Agents (Jira + PR + History)        |
  |       +-- Phase-2: PowerShell scripts (make, tcl, svn, git)       |
  |       +-- Phase-2: IntelliJ project open + test execution         |
  |       \-- Phase-3: git log -> PR extraction -> failure mapping      |
  |                                                                    |
  \--------------------------------------------------------------------+
                    |                      |                    |
                    v                      v
  +--- REMOTE APIs --------+  +--- REMOTE APIs ------+
  | Jira Cloud REST API v3 |  | Azure DevOps REST    |
  | cdatajira.atlassian.net|  | dev.azure.com        |
  \------------------------+  \----------------------+
```

---

## Multi-Agent Architecture (Phase-1)

Phase-1 enrichment uses **3 parallel agents** coordinated by `EnrichmentOrchestrator` via `CompletableFuture`:

```
+---------------------------------------------------------------------+
|              EnrichmentOrchestrator.enrichAll()                      |
|                    (10-minute timeout)                               |
|                                                                     |
|  +-- Agent 1: JiraEnrichmentAgent -----------------------------+    |
|  |  BATCH JQL queries (4 HTTP calls total)                      |    |
|  |  component IN ("comp1","comp2",...) per status                |    |
|  |  -> In Progress / Code Review / New / Ready                   |    |
|  |  -> keyToId maps for dev-status API                           |    |
|  |  Replaces ~120 sequential calls with 4 bulk calls            |    |
|  \-------------------------+-----------------------------------+    |
|                            | depends on Jira results                |
|  +-- Agent 2: PrEnrichmentAgent -------------------------------+    |
|  |  Phase 1: Pre-fetch all active Azure PRs (1 HTTP call)       |    |
|  |  Phase 2: Map PRs to providers via:                          |    |
|  |    -> Jira dev-status REST API (PRIMARY)                      |    |
|  |      Parallelized: Semaphore(8) + CompletableFuture          |    |
|  |    -> Azure text search (FALLBACK)                            |    |
|  |    -> Deduplicated PR IDs per provider                        |    |
|  \--------------------------------------------------------------+    |
|                                                                     |
|  +-- Agent 3: FailureHistoryAgent -----------------------------+    |
|  |  Fully independent -- runs in parallel with Agents 1 & 2      |    |
|  |  Opens Edge CDP session per provider detail page              |    |
|  |  Clicks "When did this start failing?" popup                  |    |
|  |  Tightened timeouts: 4s load, 25s table, 4s popup, 2 retries|    |
|  |  Quick single-attempt retry for errored providers             |    |
|  |  Typically the slowest agent (minutes)                        |    |
|  \--------------------------------------------------------------+    |
|                                                                     |
|  Execution: Agents 1 + 2(phase1) + 3 start simultaneously          |
|  PR mapping waits for Jira + Azure pre-fetch to complete            |
|  CompletableFuture.allOf() joins all agents                         |
\---------------------------------------------------------------------+
```

### Performance Optimizations

| Optimization | Before | After | Impact |
|---|---|---|---|
| **Batch Jira queries** | ~120 sequential HTTP calls | 4 bulk `component IN (...)` calls | ~95% faster |
| **Parallel dev-status API** | Sequential per-ticket | `Semaphore(8)` + `CompletableFuture` | ~80% faster |
| **Tightened failure history** | 7s load, 45s table, 6s popup, 3 retries | 4s load, 25s table, 4s popup, 2 retries | ~30-40% per provider |
| **Quick retry pass** | Full 3-retry cycle | Single fast attempt | ~70% faster retry |

### Thread Safety

Each agent writes to **non-overlapping** `ProviderFailure` fields -- no synchronization needed:
- Agent 1: `jiraInProgress`, `jiraKeysIp`, `jiraKeyToIdIp`, `jiraCodeReview`, `jiraKeysCr`, `jiraKeyToIdCr`, `jiraTicketRaised`, `jiraKeysRaised`
- Agent 2: `prIds`, `openPrCount`
- Agent 3: `failureSince`

---

## Phase-1 -- Failure Report

### Data Flow

```
+-------------+     +------------------------------------------------------+
|  PowerShell |     |                    PHASE-1 PIPELINE                   |
|  Script     |     |                                                      |
|  (.ps1)     |---->|  1. RESOLVE date + version from CLI args             |
|  Maven build|     |  2. FETCH test results (Edge CDP / Jsoup fallback)   |
|  + java -jar|     |  3. FILTER: keep only passed < total                 |
\-------------+     |  4. ENRICH: 3 parallel agents (see Multi-Agent)      |
                    |  5. SORT: no-work-first -> oldest -> most-failed       |
                    |  6. RENDER: HTML template -> providers-report.html    |
                    \------------------------------------------------------+
```

### End-to-End Workflow

```
  QA Engineer runs: GenerateProvidersReport.ps1 [date] [version]
       |
       v
  PowerShell -> mvn package -> java -Xss4m -jar ... [args]
       |
       v
  AppLauncher -> CheckFailures.main(args)
       |
       +-- 1. Resolve date + version (auto-fallback today -> yesterday)
       +-- 2. Edge CDP Browser (port 9223, SSO session reuse)
       |       -> stabilize -> wait for rows -> scrape all pages -> deduplicate
       +-- 3. Filter: getFailingProviders() -> passed < total only
       +-- 4. EnrichmentOrchestrator.enrichAll() -- 3 PARALLEL AGENTS:
       |       +-- Agent 1: Jira batch queries (4 API calls)
       |       +-- Agent 2: PR mapping (Jira dev-status + Azure fallback)
       |       \-- Agent 3: Failure history (CDP per-provider navigation)
       +-- 5. Sort: 4-tier priority -> assign Pickup Priority-N
       \-- 6. Render HTML -> open in browser
```

### Features

- **Strict data source**: Only `https://cdatabuildrep.azurewebsites.net/` -> Test Results tab
- **Smart date handling**: Defaults to today, auto-falls back to yesterday if no data found
- **Version override**: Pass `v26` or `26` for different build versions (default: v25)
- **Full page scraping**: Edge CDP browser with Azure AD SSO, pagination, deduplication
- **Failure Started**: Per-provider detail page navigation to extract when test first started failing
- **Jira integration**: In Progress + Code Review ticket counts with clickable links
- **Ticket Raised**: Maintenance tickets in New/Ready status with "Fix failing test" summary
- **Open PR detection**: Jira-linked PRs via dev-status API (primary) + Azure DevOps text search (fallback), deduplicated by PR ID
- **Collapsible ticket lists**: When >1 item, only first link shown + "+N more" toggle
- **Smart priority sorting**: No-work providers ranked highest with Pickup Priority-N numbering
- **Action Recommendations**: Auto-computed per provider (PR -> Code Review -> In Progress -> Ticket Raised -> Pickup)
- **Interactive HTML report**: Filter by name, sort columns, critical-only toggle
- **Generation time**: Elapsed time displayed in the report footer

### Integration APIs

| Service | Endpoint | Auth | Data Retrieved |
|---|---|---|---|
| **Jira Cloud** | `POST /rest/api/3/search/jql` | Basic (email + API token) | Batch query: `component IN (...)` -- 4 calls total for all providers |
| **Jira Dev-Status** | `GET /rest/dev-status/1.0/issue/detail` | Basic (email + API token) | **Primary** Open PR detection via ticket-linked PRs (parallelized, Semaphore(8)) |
| **Azure DevOps** | `GET .../pullRequests?status=active` | Basic (PAT) | **Fallback** PR search by provider name (when Jira finds no PRs) |
| **Build Report** | CDP browser navigation | Azure AD SSO | Test results + failure history |

### Scraping Strategy

| Mode | Row Wait | Retries | Browser Attempts | Purpose |
|---|---|---|---|---|
| Quick-probe | 15s | 1 | 1 | Probe today before fallback |
| Full | 60s | 8 | 2 | Actual data fetch |

---

## Phase-2 -- Provider Setup

### Data Flow

```
+----------------------------------------------------------------------+
|                         PHASE-2 PIPELINE                             |
|                                                                      |
|  1. UIHandler.promptSetupInput() -> Swing popup                       |
|       Provider name + Edition (jdbc/odbc)                            |
|       [ ] Skip Environment Updates   [ ] Open in IntelliJ               |
|       [ ] Open Existing Project Only                                   |
|                                                                      |
|  2. ConfigLoader -> config.properties (drivers/libs/tests paths)      |
|                                                                      |
|  3. DebugSetupService.executeSetup()                                 |
|       -> Builds inline PowerShell script                              |
|       -> Writes to temp .ps1 file (UTF-8 BOM)                        |
|       -> Launches in NEW terminal window                              |
|                                                                      |
|  4. Script steps (in new terminal):                                  |
|       [0a] git pull (drivers)                                        |
|       [0b] svn update (libs)       <- skipped if "Skip Updates"      |
|       [0c] svn update (tests)                                        |
|       [1/3] make data prod=Provider<Name>                            |
|       [2/3] make data _urls _jdbc|_odbc                              |
|       [3/3] tcl jdbcproj|odbcproj.tcl Provider<Name>                 |
|       [4]   Open .ipr in IntelliJ (optional)                         |
\----------------------------------------------------------------------+
```

### End-to-End Workflow

```
  QA Engineer runs: RunProviderSetup.ps1
       |
       v
  PowerShell -> mvn package -> java -jar ... "Provider Setup"
       |
       v
  AppLauncher -> SetupMain.run()
       |
       +-- UIHandler.promptSetupInput() -> Swing popup
       |     "ZohoProjects" -> "ProviderZohoProjects"
       |     Edition: jdbc | Skip Updates: [ ] | Open IntelliJ: [ ]‘ | Open Existing: [ ]‘
       |
       +-- ConfigLoader -> config.properties
       |
       \-- DebugSetupService.executeSetup()
             |
             +-- IF openExistingOnly AND .ipr exists -> open IntelliJ only
             +-- IF openExistingOnly AND no .ipr -> auto-fallback to full setup
             \-- ELSE -> full setup script in NEW terminal window
                   -> git pull -> svn update -> make -> tcl -> IntelliJ open
```

### Features

- Custom dark-themed Swing popup (always-on-top, draggable, Enter/Escape bindings)
- **Edition selector**: `jdbc` (default) / `odbc` dropdown
- **Skip Environment Updates**: checkbox to skip SVN + Git pulls
- **Open Existing Project Only**: opens IntelliJ directly if `.ipr` exists, auto-falls back to full setup if not
- **Open in IntelliJ**: checkbox to open `.ipr` + copy runtime markdown guide
- Auto-normalisation: `"ZohoProjects"` -> `"ProviderZohoProjects"`
- SVN auto-detection: configured path -> TortoiseSVN -> `svn` on PATH
- Fire-and-forget: new terminal stays open with `Read-Host` at end
- **AI file setup**: After launching the setup script, `DebugSetupService` inlines `skills/SKILL.md` into a single `CLAUDE.md` and writes it to two locations:
  1. `{drivers.path}/{Provider}/tests/` -- `CLAUDE.md` with provider context + full pipeline
  2. `{tests.path}/{Provider}/tests/` -- same file (skipped with warning if not found)

### AI Files Deployed by Provider Setup

Every Provider Setup run writes a single `CLAUDE.md` into each provider tests directory. This file is completely self-contained — it contains the provider context and the full fix pipeline inlined, and works with Claude Code, GitHub Copilot, or any other AI agent.

#### File map

```
Provider<Name>\tests\                          (NUnit tests folder)
│
└── CLAUDE.md                                  ← Single AI instruction file:
                                                   - Provider context (name, edition, version, exact paths)
                                                   - IntelliJ test history XML path
                                                   - Full fix pipeline inlined (from SKILL.md at setup time)
                                                   - Universal Fix-Flow, IsArray, ColumnCapabilities, IUD
                                                   - Jira ticket template
                                                   - Works with Claude Code, GitHub Copilot, any AI agent
```

#### What the file contains and who reads it

| File | Claude Code | GitHub Copilot | Any AI Agent | When Used |
|---|---|---|---|---|
| `CLAUDE.md` | ✅ (auto-loaded) | ✅ (attach or open) | ✅ | "fix the failing tests" — reads XML history, classifies failures, edits Java assertions, generates Jira ticket |

#### How it works

```
You type: "fix the failing tests"   (in Claude Code, Copilot, or any AI agent)
        │
        ▼
Agent reads CLAUDE.md  (single self-contained file)
        │
        ├── Provider Context: name, edition, version, IntelliJ XML path, RSD path
        │
        ├──► Phase 1: Root Cause Analysis
        │         git log → find breaking PR/commit
        │
        ├──► Phase 2: Fix Failing Tests
        │         reads IntelliJ XML test history
        │         applies fix rules (inlined in CLAUDE.md)
        │         classifies: IsArray / ColumnCapabilities / IUD / generic
        │         edits Java test files (Java 1.6 only), verifies
        │
        └──► Phase 3: Jira Ticket Generation
                  builds ticket from pipeline data
                  saves ──► C:\Users\NiteshSingh\Downloads\jira-ticket-<Provider>-<date>.txt
```

> **To update the fix rules**: edit `Build&TestFailure\skills\SKILL.md`, then re-run **Provider Setup** for the affected provider. The new `CLAUDE.md` will inline the updated content.

> **Full technical reference**: see `docs/AGENTS.md` § 14 -- Provider Setup: AI Files Deployed.

---

> There are exactly three phases. Test fixing lives inside Phase-2 (Run tests action); no separate fix phase exists.

---

## Phase-3 -- Merged PR Report

### Data Flow

```
+---------------------------------------------------------------------+
|                        PHASE-3 PIPELINE                             |
|                                                                     |
|  1. RootCauseUIHandler.promptInput() -> Swing popup                  |
|       Start Date / End Date / Failing Providers / Drivers Path      |
|                                                                     |
|  2. GitLogService.fetchMergedPRCommits()                            |
|       git log --all --since=<start> --until=<end+1>                 |
|       --grep="Merged PR" --format="%H|||%ai|||%ci|||%an|||%s"       |
|                                                                     |
|  3. PRExtractor.extract()                                           |
|       Filters authors via pr-ignore-authors.txt                     |
|       Parses "Merged PR NNN: [DRIVERS-NNN]: Description"            |
|                                                                     |
|  4. FailureMapper.map()                                             |
|       Matches PRs to failing providers via search terms              |
|       (raw/split/prefixed/joined -- same as Azure search)            |
|                                                                     |
|  5. ReportGeneratorPhase3.generate()                                |
|       -> root-cause-analysis-report.html (never touches Phase-1)     |
|       -> Confidence scoring + clickable PR links                     |
|       -> Opened in default browser                                   |
\---------------------------------------------------------------------+
```

### End-to-End Workflow

```
  QA Engineer runs: RootCauseAnalysis.ps1
       |
       v
  PowerShell -> mvn package -> java -jar ... "Root Cause Analysis"
       |
       v
  AppLauncher -> RootCauseMain.run()
       |
       +-- Load drivers.path from config.properties
       +-- RootCauseUIHandler.promptInput() -> Swing popup
       |     Date range + optional provider list + drivers repo path
       |
       \-- RootCauseAnalyzer.analyze()
             +-- GitLogService -> git log with "Merged PR" filter
             +-- PRExtractor -> parse commit messages, extract PR numbers + Jira keys
             +-- FailureMapper -> match PRs to providers
             \-- ReportGeneratorPhase3 -> root-cause-analysis-report.html
```

### Features

- **Zero dependencies on Phase-1 or Phase-2** -- completely independent module
- Dark-themed Swing popup (date range + providers + drivers path)
- `git log` based PR extraction -- no API calls needed
- Confidence scoring (80-90% when PR+Jira matched, 50-70% weak match, 10-30% no PR)
- Clickable PR links to Azure DevOps
- Commit date + merge date columns
- Author filtering via `pr-ignore-authors.txt`
- Separate report file: `root-cause-analysis-report.html` (never overwrites Phase-1)

---

## Configuration

### Secrets (`.env`) -- Phase-1

Copy `.env.template` to `.env` and fill in the values:

| Variable | Required | Purpose |
|---|---|---|
| `AZURE_DEVOPS_PAT` | Optional | Azure DevOps PAT for PR checks |
| `JIRA_USERNAME` | Optional | Jira/Atlassian account email |
| `JIRA_API_TOKEN` | Optional | Jira API token |
| `BUILD_REPORT_USERNAME` | Optional | Basic auth fallback for build report site |
| `BUILD_REPORT_PASSWORD` | Optional | Basic auth fallback for build report site |

> **Jira/Azure columns are optional.** If credentials are missing, those columns are simply hidden.

### Paths (`config.properties`) -- Phase-2 & Phase-3

Copy `config.properties.template` to `config.properties` and adjust:

| Key | Default | Purpose |
|---|---|---|
| `drivers.path` | `C:/Dev/v25/drivers` | Git repo root |
| `libs.path` | `C:/libs` | SVN libs root |
| `tests.path` | `C:/Dev/Tests/v25` | SVN tests root |
| `svn.executable.path` | Auto-detected | Path to `svn.exe` or `TortoiseProc.exe` |
| `intellij.path` | *(optional)* | Path to `idea64.exe` |

### Provider -> Jira Mapping (`provider-jira-map.csv`)

When a provider's build-report name differs from its Jira component name, add a mapping:

```csv
ApacheKafka,Apache Kafka
PipeDrive,Pipedrive
MSTeams,MSTeams (Microsoft Teams)
AzureActiveDirectory,AzureAD
SalesforceMarketingCloud,SFMarketingCloud
```

### Ignored Authors & Assignees

- `pr-ignore-authors.txt` -- PR authors excluded from Azure PR counts
- `jira-ignore-assignees.txt` -- Jira assignees excluded from IP/CR counts

---

## Data Source URLs

| URL | Purpose |
|---|---|
| `https://cdatabuildrep.azurewebsites.net/?ActiveTab=tests&Version=25&Date=<yyyy-MM-dd>&BuildRegion=US&TargetFilter=Main` | Main test results page |
| `https://cdatabuildrep.azurewebsites.net/Product?provider=<Name>&version=25&date=<yyyy-MM-dd>` | Provider detail (failure history) |

---

## Output & Report Layout

### HTML Report Columns (Phase-1)

| # | Column | Source | Notes |
|---|---|---|---|
| 1 | **#** | Auto-generated | Row number, re-sequences on filter/sort |
| 2 | **Provider Name** | Build report | Retains `Provider` prefix |
| 3 | **NUnit Results** | Build report | `passed/total (N failed)` |
| 4 | **Failure Started** | Provider detail page | Date + "N days ago" |
| 5 | **Jira In Progress** | Jira REST API | Green "Yes" + clickable links |
| 6 | **Jira Code Review** | Jira REST API | Green "Yes" + clickable links |
| 7 | **Ticket Raised** | Jira REST API | Sky-blue "Raised" / grey "Not Raised" |
| 8 | **Open PRs (Azure)** | Jira dev-status + Azure | Green "Yes" + clickable PR links |
| 9 | **Action Recommendation** | Computed | PR -> CR -> IP -> Raised -> Pickup Priority-N |

### Action Recommendation Logic

| Priority | Condition | Badge | Colour |
|---|---|---|---|
| 1st | Active PR exists | `Waiting for PR to be merged` | ðŸŸ  Orange |
| 2nd | Jira Code Review | `Task is in Code Review` | ðŸ”µ Blue |
| 3rd | Jira In Progress | `Task is in Progress` | ðŸŸ¡ Yellow |
| 4th | Ticket Raised (New/Ready) | `Ticket Raised` | ðŸ”µ Sky blue |
| 5th | None | `Pickup Priority-N` | ðŸ”´ Red |

### Interactive Features

- ðŸ” **Filter** by provider name (real-time search)
- â¬†ï¸â¬‡ï¸ **Sort** any column (click header)
- ðŸ”´ **Critical Only** toggle
- ðŸ“‹ **Collapsible ticket lists** ("+N more" toggle)
- ðŸ”¢ **Auto row numbering**
- â± **Generation time** in footer

---

## Technology Stack

| Layer | Technology | Version | Purpose |
|---|---|---|---|
| Language | Java | 21+ | Core runtime |
| Build | Maven | 3.6+ | Dependency management, fat-jar packaging |
| Browser Automation | Microsoft Edge + CDP | -- | Scrape Azure AD SSO-protected build report |
| HTML Parsing | Jsoup | 1.17.2 | Fallback direct HTTP scraping |
| Secrets | dotenv-java | 3.0.0 | Load `.env` credentials at runtime |
| Jira API | Atlassian REST v3 | -- | Batch ticket status queries |
| Azure DevOps API | REST v7.1 | -- | Active PR listing |
| CI/CD | Azure DevOps Pipelines | -- | Scheduled daily report generation (Mon-Fri 9 AM IST) |
| Report Output | Self-contained HTML/CSS/JS | -- | Single-file browser report (Phase-1 + Phase-3) |
| UI | Java Swing | -- | Input dialogs (Phase-2, Phase-3) |
| Process Execution | ProcessBuilder | -- | Shell commands, PowerShell scripts |
| Git CLI | git log | -- | Merged PR extraction (Phase-3) |
| AI Instructions Template | skills/copilot-instructions-template.md | -- | Source template for per-provider `CLAUDE.md`; inlined with `skills/SKILL.md` at setup time to produce a single self-contained file |
| Markdown Templates | default-test-template.md | -- | Unused utility -- `{{PLACEHOLDER}}`-based test/fix guide generation (not called by current setup flow; kept for reference) |
| Configuration | java.util.Properties | -- | Load config paths |
| Wrapper Scripts | PowerShell | 5.1+ | Build + run automation |

---

## Project Structure

```
Build&TestFailure/
+-- src/main/java/com/cdata/
|   +-- AppLauncher.java                         # Unified entry point (routes Phase-1/2/3)
|   \-- testfailure/
|       +-- testfailurereport/
|       |   +-- CheckFailures.java               # Phase-1: scrape -> filter -> render
|       |   +-- EnrichmentOrchestrator.java      # 3-agent parallel coordination
|       |   +-- JiraEnrichmentAgent.java         # Agent 1: batch Jira queries
|       |   +-- PrEnrichmentAgent.java           # Agent 2: PR detection (Jira + Azure)
|       |   \-- FailureHistoryAgent.java         # Agent 3: failure duration (CDP)
|       +-- providersetup/
|       |   +-- SetupMain.java                   # Phase-2 entry point
|       |   +-- UIHandler.java                   # Swing popup + normalisation
|       |   +-- ConfigLoader.java                # Loads config.properties
|       |   +-- CommandExecutor.java             # Shell command runner
|       |   +-- DebugSetupService.java           # Inline PowerShell script builder
|       |   +-- MarkdownTestRunnerGenerator.java # test-execution-loop.md generator
|       |   +-- MarkdownGenerator.java           # Runtime markdown guides
|       |   +-- TemplateLoader.java              # MD template reader
|       |   \-- RunAndFixMain.java               # "Run and fix" interactive loop
|       \-- rootcauseanalysisreport/
|           +-- RootCauseMain.java               # Phase-3 entry point
|           +-- RootCauseUIHandler.java          # Phase-3 Swing popup
|           +-- RootCauseInput.java              # Input record
|           +-- GitLogService.java               # git log execution
|           +-- PRCommit.java                    # Parsed PR commit record
|           +-- PRExtractor.java                 # Commit message parser
|           +-- ProviderAnalysis.java            # Per-provider analysis
|           +-- FailureMapper.java               # PR -> provider mapping
|           +-- RootCauseAnalyzer.java           # Orchestrator
|           \-- ReportGeneratorPhase3.java       # HTML report generator
+-- scripts/
|   +-- GenerateProvidersReport.ps1              # Phase-1 wrapper
|   +-- RunProviderSetup.ps1                     # Phase-2 wrapper
|   +-- RunAndFix.ps1                            # Run & Fix wrapper
|   \-- RootCauseAnalysis.ps1                    # Phase-3 wrapper
+-- azure-pipelines.yml                           # Scheduled report generation pipeline
+-- pom.xml                                       # Maven (Java 21, fat-jar)
+-- .env.template / .env                          # Secrets (template committed, actual gitignored)
+-- config.properties.template / config.properties # Paths (template committed, actual local)
+-- provider-jira-map.csv                         # Provider -> Jira component mapping
+-- pr-ignore-authors.txt                         # Ignored PR authors
+-- jira-ignore-assignees.txt                     # Ignored Jira assignees
+-- default-test-template.md                      # Unused utility MD template (kept for reference)
+-- providers-report.html                         # Phase-1 output (not committed)
+-- root-cause-analysis-report.html               # Phase-3 output (not committed)
+-- presentation-report.html                      # Presentation slides
+-- skills/
|   +-- copilot-instructions-template.md          # Template for per-provider CLAUDE.md; {{SKILL_CONTENT}} is inlined at setup time
|   \-- SKILL.md                                  # Master fix rules (inlined into CLAUDE.md at setup time)
+-- docs/
|   \-- AGENTS.md                                 # AI agent architecture guide
\-- README.md                                     # This file
```

---

## Where AI Is Used

This project leverages **GitHub Copilot agent** as a development accelerator:

| Area | How AI Is Used |
|---|---|
| **Architecture Design** | Multi-agent parallel enrichment, batch JQL optimization, phase separation |
| **Code Generation** | Entire codebase (~3,000+ lines of Java) developed with AI pair-programming |
| **Multi-Agent System** | 3 parallel enrichment agents with CompletableFuture orchestration |
| **Performance Optimization** | Batch Jira queries, parallel dev-status API, tightened CDP timeouts |
| **HTML Report Templates** | Self-contained HTML/CSS/JS with interactive sorting, filtering, severity highlighting |
| **JavaScript Injection** | Complex JS for DOM scraping, pagination, failure history extraction |
| **REST API Integration** | JQL query construction, dev-status API, Azure DevOps PR matching |
| **Merged PR Report** | Git log parsing, PR extraction, provider mapping, confidence scoring |
| **PowerShell Scripts** | Build/run wrappers, inline setup scripts, SVN auto-detection |
| **Documentation** | README, AGENTS.md, presentation report -- all AI-assisted |

---

## Known Limitations

| Limitation | Detail |
|---|---|
| **Windows only** | Uses `powershell.exe`, `msedge.exe`, and PowerShell wrapper scripts |
| **Microsoft Edge required** | Phase-1 browser automation is hardcoded to Edge CDP |
| **Azure AD SSO required** | Build report site requires Azure AD login -- first run needs manual sign-in |
| **Build report data only** | All test data from `cdatabuildrep.azurewebsites.net` exclusively |
| **Jira/Azure columns optional** | Hidden when `.env` credentials are missing |
| **Self-hosted agent for pipeline** | Scheduled report pipeline needs Edge + Java 21+ on the agent |

---

## Troubleshooting

| Issue | Phase | Fix |
|---|---|---|
| Edge automation fails | 1 | Ensure Microsoft Edge is installed at the default path |
| Auth prompt on first run | 1 | Sign in with your Microsoft account -- session persists in `~/.cdatabuildrep-session` |
| No Jira/PR columns | 1 | Check `.env` has valid `JIRA_USERNAME`, `JIRA_API_TOKEN`, `AZURE_DEVOPS_PAT` |
| Wrong Jira counts | 1 | Check `provider-jira-map.csv` for name mismatches |
| PR from wrong team counted | 1 | Add author display name to `pr-ignore-authors.txt` |
| Failure Started shows N/A | 1 | Detail page may not have failure history for that provider |
| Empty report | 1 | Verify the selected date has data on the build report site |
| StackOverflowError | 1, 2 | Ensure `-Xss4m` JVM flag is used (wrapper scripts do this automatically) |
| Popup doesn't appear | 2, 3 | Check if another dialog is blocking -- uses always-on-top |
| SVN not recognized | 2 | Install TortoiseSVN or add `svn.exe` to PATH; or set `svn.executable.path` in config |
| `.ipr` not found | 2 | Auto-falls back to full setup when "Open Existing" checked but no project exists |
| git log returns 0 results | 3 | Verify `drivers.path` in `config.properties` points to a valid git repo |
| Session expired | 1 | Delete `~/.cdatabuildrep-session` folder and re-authenticate |

---

*Built with <3 and AI assistance -- CData QA Engineering, April 2026*




