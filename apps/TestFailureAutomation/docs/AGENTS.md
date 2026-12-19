# AGENTS Guide — Test Failure Report + Provider Setup

## 1. Purpose & Overview
- **Entrypoint**: `com.cdata.AppLauncher` — unified router that dispatches to Phase-1, Phase-2, or Phase-3 based on CLI args.
- **Phase-1** (Test Failure Report): Automatically detect providers with failing NUnit tests from the CData nightly build report, enrich each with Jira ticket status, Azure DevOps PR status, and failure duration, then render a styled HTML report in the default browser.
- **Phase-2** (Provider Setup): Set up the debug project for a given provider — prompts for provider name + edition (jdbc/odbc/ado/powerbi/tableau), version (v25/v26/v27) and action (Setup/Run tests/Build docs/Compile check) via Swing popup, then builds and launches inline PowerShell scripts in a new terminal window (repo update → build → data prep → debug project generation → optional IntelliJ open).
- **Phase-3** (Merged PR Report): Generate a report of all merged PRs between two dates — prompts for date range + optional provider list via Swing popup, runs `git log` on the drivers repo, extracts "Merged PR" commits, and generates `root-cause-analysis-report.html` in the default browser. **Completely independent of Phase-1 and Phase-2.**
- **Audience**: QA Test Engineers at CData who need a daily snapshot of which providers are broken and whether fixes are already in progress.

## 2. Architecture & Data Flow

### 2a. Unified Entry Point — `AppLauncher`

```
┌─────────────────────────────────────────────────────────────────────┐
│                        AppLauncher.main(args)                       │
│                                                                     │
│  if args == "Provider Setup"                                         │
│    └──► Phase-2: SetupMain.run()                                    │
│                                                                     │
│  else if args == "Run and fix"                                       │
│    └──► Phase-2: RunAndFixMain.run()                                │
│         → Interactive test/fix loop with run-tests.ps1              │
│                                                                     │
│  else if args == "Root Cause Analysis"                               │
│    └──► Phase-3: RootCauseMain.run()                                │
│         → git log → PRExtractor → FailureMapper                     │
│         → ReportGeneratorPhase3 → root-cause-analysis-report.html   │
│                                                                     │
│  else                                                               │
│    └──► Phase-1: CheckFailures.main(args)                           │
│         (empty / "Generate the latest report" / date / version)     │
└─────────────────────────────────────────────────────────────────────┘
```

### 2b. Phase-1 — Test Failure Report

```
┌─────────────────────────────────────────────────────────────────────┐
│                        CheckFailures.main()                         │
│                                                                     │
│  1. Resolve version ─► DateUtil.resolveVersion(args)                │
│       • "v26" or "26" → BUILD_VERSION = 26                         │
│       • no version token → DEFAULT_BUILD_VERSION (25)               │
│                                                                     │
│  2. Resolve date ─► DateUtil.resolveTargetDate(args)                │
│       • no args / "Generate the latest report" → LocalDate.now()    │
│       • explicit yyyy-MM-dd or MM/dd/yyyy                           │
│                                                                     │
│  1b. Auto-fallback (latest mode only)                               │
│       • Quick-probe today (15s timeout, 1 retry)                    │
│       • If 0 results → auto-fallback to yesterday (full mode)       │
│       • Message: "No test results found for Version 25 on ..."      │
│                                                                     │
│  2. Fetch test data ─► fetchTestResults(dateIso, quickProbe)        │
│       ┌──────────────────────┐   fallback   ┌──────────────────┐   │
│       │ Edge CDP browser     │ ───────────► │ Direct HTTP/Jsoup│   │
│       │ (Azure AD SSO auth)  │              │ (basic auth)     │   │
│       └──────┬───────────────┘              └──────────────────┘   │
│              │                                                      │
│       stabilizeAndRefreshPage() ─► retry on Error/Login pages       │
│       waitForRows()             ─► poll until Provider links stable │
│       scrapeAllPages()          ─► per-page JS extraction + dedupe  │
│                                                                     │
│  3. Filter ─► getFailingProviders()                                 │
│       • Keep only rows where NUnit passed < total                   │
│       • Preserve original "Provider..." display name                │
│                                                                     │
│  4. Enrich ─► EnrichmentOrchestrator.enrichAll() (PARALLEL)         │
│       3 agents run in parallel via CompletableFuture:               │
│                                                                     │
│       ┌── Agent 1: JiraEnrichmentAgent (HTTP) ─────────────────┐    │
│       │  queryJiraByStatusBatch() — BATCH queries              │    │
│       │  → component IN (...) JQL: 4 HTTP calls total          │    │
│       │  → In Progress / Code Review / Ticket Raised            │    │
│       │  → keyToId maps for dev-status API                      │    │
│       └────────────────────────┬───────────────────────────────┘    │
│                                │ depends on Jira results            │
│       ┌── Agent 2 Phase 1 ────┴──── Agent 2 Phase 2 ──────────┐    │
│       │  PrEnrichmentAgent                                      │    │
│       │  Phase 1: fetchAllActivePrBody() (one HTTP call)        │    │
│       │  Phase 2: mapPrsToProviders()                           │    │
│       │    → Jira dev-status API (primary)                      │    │
│       │      (parallelized: Semaphore(8) + CompletableFuture)   │    │
│       │    → Azure text search (fallback)                       │    │
│       │    → Deduplicated PR IDs per provider                   │    │
│       └─────────────────────────────────────────────────────────┘    │
│                                                                     │
│       ┌── Agent 3: FailureHistoryAgent (browser CDP) ──────────┐    │
│       │  fetchFailureHistory() — fully independent              │    │
│       │  → Opens Edge CDP session per provider                  │    │
│       │  → "When did this start failing?" popup extraction      │    │
│       │  → Typically the slowest agent (minutes)                │    │
│       └─────────────────────────────────────────────────────────┘    │
│                                                                     │
│  4a. Failure History ─► fetchFailureHistory()                       │
│       • 2-second pause → opens a second Edge CDP session            │
│         (same persistent profile, same CDP port 9223)               │
│       • For each failing provider, navigates to:                    │
│         /Product?provider=<ProviderName>&version=25&date=<DATE>     │
│       • 4s initial page load wait + up to 10 auth/title polls       │
│       • Waits up to 25s for table rows to appear                    │
│       • 1s settle after table loads for JS to finish                │
│       • Runs CLICK_FAILURE_HISTORY_JS → clicks first failed row's   │
│         "When did this start failing" link                          │
│       • Polls up to 4s (every 1.2s) for popup text to appear       │
│         via EXTRACT_FAILURE_HISTORY_JS                              │
│         (STRICT: only returns text if it contains                   │
│          a date pattern OR "N days ago" — prevents page-title       │
│          garbage like "Driver Build Reports..." leaking through)     │
│       • parseFailureDate() extracts "yyyy-MM-dd (N days ago)"       │
│         Returns "" when no pattern found — caller shows "N/A"       │
│       • 2 popup retries per page load (close popup → re-click)      │
│       • 3 full page reload attempts before giving up                │
│       • Quick single-attempt retry pass for errored providers       │
│       • Falls back to "N/A" or "Error while loading"                │
│                                                                     │
│  5. Sort by priority:                                               │
│       • First: providers with NO open PRs, NO Jira In Progress,     │
│         NO Jira Code Review, NO Ticket Raised (highest priority)     │
│       • Then: providers with Ticket Raised only (New/Ready)          │
│       • Then: providers with active work (IP/CR/PR)                  │
│       • Within tiers: longest-failing first (earliest failure date)  │
│       • Same date: most tests failing first                         │
│       • Tiebreaker: alphabetical (A→Z)                              │
│                                                                     │
│  6. Render ─► generateHtmlReport() → providers-report.html          │
│       • {{KEY}} placeholders replaced in HTML_TEMPLATE text block   │
│       • Opened in default browser via Desktop.browse()              │
└─────────────────────────────────────────────────────────────────────┘
```

### 2c. Phase-2 — Provider Setup

```
┌─────────────────────────────────────────────────────────────────────┐
│                          SetupMain.run()                            │
│                                                                     │
│  1. UIHandler.promptSetupInput()                                    │
│       • Custom Swing JDialog (undecorated, dark, accent glow)       │
│       • Provider name field + Edition dropdown (jdbc/odbc)          │
│       • "Skip Environment Updates (SVN/Git)" checkbox               │
│       • "Open in IntelliJ after setup" checkbox (on)                │
│       • "Open Existing Project Only (skip full setup)" checkbox (on)│
│       • Always-on-top, draggable, Enter/Escape key bindings         │
│       • Input normalised: "ZohoProjects" → "ProviderZohoProjects"   │
│       • Returns SetupInput(providerName, edition, skipUpdates,      │
│         openIntelliJ, openExistingOnly) or null on Cancel           │
│                                                                     │
│  2. ConfigLoader → loads config.properties                          │
│       • drivers.path, libs.path, tests.path                        │
│       • svn.executable.path, intellij.path (optional)              │
│       • issue.fix.template.path for runtime MD generation           │
│                                                                     │
│  3. DebugSetupService.executeSetup(...)                             │
│       │                                                             │
│       ├── Builds inline PowerShell script with all steps            │
│       ├── Writes to temp .ps1 file (UTF-8 with BOM)                │
│       ├── Launches in NEW PowerShell terminal window                │
│       │                                                             │
│       ├── IF openExistingOnly AND .ipr exists:                      │
│       │     → buildOpenProjectOnlyScript() — opens IntelliJ only    │
│       │                                                             │
│       ├── IF openExistingOnly AND .ipr NOT found:                   │
│       │     → Auto-fallback to full setup mode                      │
│       │                                                             │
│       └── ELSE full setup script:                                   │
│           Optional environment updates (when !skipUpdates):         │
│             [0a/3] git pull in drivers.path                         │
│             [0b/3] svn update in libs.path (TortoiseProc or svn)    │
│             [0c/3] svn update in tests.path                         │
│           Setup steps:                                              │
│             [1/3] make data prod=Provider<Name> in Release          │
│             [2/3] make data _urls _jdbc|_odbc in Provider dir       │
│             [3/3] tcl jdbcproj|odbcproj.tcl Provider<Name>          │
│           Optional IntelliJ open:                                   │
│             [4] Opens .ipr in IntelliJ via idea64.exe               │
│                                                                     │
│       • New terminal stays open with Read-Host at end               │
│       • Returns immediately (fire-and-forget to new window)         │
│                                                                     │
│  4. Final status                                                    │
│       • "✓ Provider setup launched in a new terminal window."       │
│       • "✗ Failed to launch provider setup: <step>"                 │
└─────────────────────────────────────────────────────────────────────┘
```

### 2d. Phase-2 — Run & Fix (Interactive Loop)

```
┌─────────────────────────────────────────────────────────────────────┐
│                       RunAndFixMain.run()                           │
│                                                                     │
│  CLI trigger: "Run and fix" (case-insensitive)                      │
│                                                                     │
│  1. JOptionPane prompt for provider name (short, e.g. "Okta")       │
│  2. Locate run-tests.ps1 at drivers\Release\projects\              │
│  3. Interactive loop:                                               │
│       • Execute run-tests.ps1 -Provider <Name> via ProcessBuilder  │
│       • Parse JUnit output: total/passed/failures/errors            │
│       • Extract failing test method names + assertion reasons       │
│       • Deduplicate by class#method key                             │
│       • Print summary table + failing test details                  │
│       • Type 'r' to re-run after fixing, 'q' to quit               │
│       • All pass → done                                             │
└─────────────────────────────────────────────────────────────────────┘
```

### 2e. Phase-3 — Merged PR Report

```
┌─────────────────────────────────────────────────────────────────────┐
│                        RootCauseMain.run()                          │
│                                                                     │
│  CLI trigger: "Root Cause Analysis" (case-insensitive)              │
│                                                                     │
│  1. Load drivers.path from config.properties                        │
│       • Fallback: C:\Dev\v25\drivers                                │
│                                                                     │
│  2. RootCauseUIHandler.promptInput()                                │
│       • Dark Swing popup (same palette as Phase-2)                  │
│       • Start Date / End Date fields (yyyy-MM-dd)                   │
│         Default: today-7 / today                                    │
│       • Failing Providers text area (one per line, optional)        │
│         If empty → show all PRs without provider filtering          │
│       • Drivers Repo Path field (pre-filled, editable)              │
│       • ANALYZE / CANCEL buttons                                    │
│       • Returns RootCauseInput(startDate, endDate,                  │
│           failingProviders, driversPath) or null on Cancel          │
│                                                                     │
│  3. RootCauseAnalyzer.analyze()                                     │
│       │                                                             │
│       ├── GitLogService.fetchMergedPRCommits()                      │
│       │     git log --all --since=<start> --until=<end+1>           │
│       │     --grep="Merged PR"                                      │
│       │     --format="%H|||%ai|||%ci|||%an|||%s"                    │
│       │     (runs in driversPath directory)                         │
│       │                                                             │
│       ├── PRExtractor.extract()                                     │
│       │     Filters authors via pr-ignore-authors.txt               │
│       │     Parses "Merged PR NNN: [DRIVERS-NNN]...: Description"   │
│       │     → PRCommit(prNumber, jiraKeys, description,             │
│       │                 commitHash, commitDate, mergedDate, author) │
│       │                                                             │
│       └── FailureMapper.map()                                       │
│             For each failingProvider:                               │
│               build search terms (raw/split/prefixed/joined)        │
│               match against PRCommit.description (case-insensitive) │
│             → List<ProviderAnalysis>                                │
│                                                                     │
│  4. ReportGeneratorPhase3.generate()                                │
│       → root-cause-analysis-report.html (project root)             │
│       → Provider Root Cause Analysis table (when providers given)   │
│       → All Merged PRs table (always shown)                         │
│       → Opened in default browser via Desktop.browse()             │
│                                                                     │
│  Output: root-cause-analysis-report.html                            │
│  NEVER overwrites: providers-report.html (Phase-1)                  │
└─────────────────────────────────────────────────────────────────────┘
```

## 3. Technology Stack

| Layer | Technology | Version | Purpose |
|---|---|---|---|
| Language | Java | 21+ | Core runtime |
| Build | Maven | 3.6+ | Dependency management, fat-jar packaging |
| Browser automation | Microsoft Edge + CDP | — | Scrape Azure AD SSO-protected build report (Phase-1) |
| Browser dependency | selenium-java | 4.18.1 | In pom.xml for Selenium Manager (auto-downloads msedgedriver); actual scraping uses raw CDP WebSocket — no Selenium API calls in code |
| HTML parsing | Jsoup | 1.17.2 | Fallback direct HTTP scraping (Phase-1) |
| Secrets | dotenv-java | 3.0.0 | Load `.env` credentials at runtime (Phase-1) |
| Jira API | Atlassian REST v3 | `POST /rest/api/3/search/jql` | Ticket keys + counts by status (Phase-1) |
| Azure DevOps API | REST | `api-version=7.1` | Active PR listing (Phase-1) |
| Report output | Self-contained HTML/CSS/JS | — | Single-file browser report (Phase-1) |
| UI | Java Swing | — | Provider input dialog with edition selector + checkboxes (Phase-2) |
| Process execution | `ProcessBuilder` | — | Launches PowerShell scripts in new terminal windows (Phase-2) |
| Debug setup tool | PowerShell (`setup-debug.ps1`) | 1.0.0 | Legacy external debug setup workflow (Phase-2, `scripts/debug-setup/`) — kept for reference but not invoked by current code |
| Inline setup scripts | PowerShell (generated `.ps1`) | — | `DebugSetupService` builds and launches temp scripts for git pull, SVN, make, tcl, IntelliJ open (Phase-2) |
| AI instructions template | `skills/copilot-instructions-template.md` | — | Source template for per-provider `CLAUDE.md`; `{{SKILL_CONTENT}}` token is replaced with full `skills/SKILL.md` content at setup time — produces a single self-contained file (Phase-2) |
| Markdown templates | `default-test-template.md` | — | Unused utility — `{{PLACEHOLDER}}`-based test/fix guide generation; not called by current setup flow (kept for reference) |
| Configuration | `java.util.Properties` | — | Load `config.properties` paths (Phase-2) |
| Git CLI | `git log` | — | Fetch merged-PR commits from drivers repo in date range (Phase-3) |
| Wrapper | PowerShell | 5.1+ | Build + run scripts |

## 4. Source-of-Truth Data Contract (Phase-1)
- **URL**: `https://cdatabuildrep.azurewebsites.net/?ActiveTab=tests&SelectedTargets=&Version=25&Date=<yyyy-MM-dd>&__Invariant=Date&BuildRegion=US&TargetFilter=Main`
- **Provider detail URL**: `https://cdatabuildrep.azurewebsites.net/Product?provider=<ProviderName>&version=25&date=<yyyy-MM-dd>`
- **Version**: Default `BUILD_VERSION = 25`; overridable via CLI arg (e.g. `v26` or `26`)
- **Tab**: Only `Test Results` — ignore Vulnerabilities, Build Results, Tools
- **Date formats**: URL uses `yyyy-MM-dd`; UI display uses `MM/dd/yyyy`
- **No Outlook/email ingestion** — data comes exclusively from the build report website.

## 5. Scraping Strategy (Phase-1)
- **Primary**: Edge CDP (Chrome DevTools Protocol) on port `9223`, persistent profile at `~/.cdatabuildrep-session` for SSO session reuse.
- **Quick-probe mode** (`quickProbe=true`): 15s row-wait timeout, 1 stabilization retry, 1 browser attempt — used when probing today's date before fallback.
- **Full mode** (`quickProbe=false`): 60s row-wait timeout, up to 8 stabilization retries, 2 browser attempts — used for the actual report fetch.
- **Stabilization**: `stabilizeAndRefreshPage()` retries up to 8 times (full) or 1 time (quick) when title contains "Error"/"sign in"/"login".
- **Row wait**: `waitForRows()` polls Provider `<a>` anchors until count stabilizes (unchanged for 3 consecutive 1-second polls, max 60s or 15s).
- **Extraction**: `SCRAPE_TABLE_JS` finds all `<a>` elements starting with "Provider", walks up to parent `<tr>`, extracts first `digits/digits` from NUnit column. Returns `name|passed/total` pipe-separated lines.
- **Pagination**: `CLICK_NEXT_JS` clicks Next; loop until no next page. Deduplication via `Set<String> seen` on normalized lowercase name.
- **Fallback**: Direct HTTP via Jsoup with optional Basic auth (`BUILD_REPORT_USERNAME`/`BUILD_REPORT_PASSWORD`).

## 6. Filtering Rule (Phase-1)
- **Strict**: Include only providers where `passed < total` parsed from `passed/total`.
- Provider display name retains original `Provider` prefix (e.g., `ProviderSugarCRM`).
- `normalizeProvider()` strips the prefix for Jira/Azure lookups only.

## 7. Integration Details (Phase-1)

### 7a. Jira (Cloud REST API v3)
- **Endpoint**: `POST https://cdatajira.atlassian.net/rest/api/3/search/jql`
- **Auth**: Basic (`JIRA_USERNAME` + `JIRA_API_TOKEN`)
- **JQL**: `project = "DRIVERS" AND component = "<component>" AND status = "<status>" AND issuetype NOT IN ("QA Task", "QA Test Plan", "API Review", "Changelog") AND assignee NOT IN ("<name1>", ...)`
- **Excluded issue types**: QA Task, QA Test Plan, API Review, Changelog — these are not development tasks and should not count as ongoing fix work.
- **Excluded assignees**: Loaded from `jira-ignore-assignees.txt` (one display name per line, `#` comments). Tickets assigned to these people are excluded from In Progress / Code Review counts via JQL `assignee NOT IN (...)`. File is optional — when missing, no assignee filtering is applied.
- **Component resolution**: `toJiraComponent()` checks `JIRA_COMPONENT_MAP` (loaded from `provider-jira-map.csv`) then falls back to normalized name.
- **Pagination**: Loops with `nextPageToken` until `"isLast":true`; collects all `"key":"<PROJECT-NNN>"` issue keys per page.
- **Statuses queried**: `In Progress`, `Code Review`, `New`, `Ready`
- **Ticket Raised filter**: For `New` and `Ready` statuses, an additional `summary ~ "Fix test"` JQL filter is applied via the `summaryFilter` parameter of `queryJiraByStatus(provider, status, summaryFilter)` — only maintenance tickets explicitly raised for failing tests are captured.
- **Output**: `queryJiraByStatus()` returns a `JiraStatusResult(count, List<String> keys, Map<String, String> keyToId)` record. `keyToId` maps each issue key (e.g. `DRIVERS-54785`) to its numeric Jira issue ID — used by `fetchJiraLinkedOpenPrs()` to query the dev-status API. Each key gets its own clickable link: `https://cdatajira.atlassian.net/browse/<KEY>`.

### 7b. Azure DevOps PRs (FALLBACK — runs only when Jira-linked finds no PRs)
- **Endpoint**: `GET https://dev.azure.com/cdatasoftware/drivers/_apis/git/repositories/drivers/pullRequests?searchCriteria.status=active&api-version=7.1`
- **Auth**: Basic (`:AZURE_DEVOPS_PAT`)
- **Per-PR parsing**: Response split into blocks by `"pullRequestId"` boundaries; each block parsed for `title`, `description`, `sourceRefName`, `targetRefName`, `createdBy.displayName`.
- **Version filtering**: PRs whose `targetRefName` contains a different version pattern (e.g. `v26` when checking `v25`) are silently skipped. PRs targeting `main`, `master`, `develop`, `hotfix`, or any branch without a `v\d+` pattern are **always accepted** — they are not version-specific. Only PRs explicitly targeting another version (regex `v\d+` in branch name and it's NOT the current version) are excluded.
- **PR IDs**: `findMatchingPrIds()` returns `List<Integer>` of actual PR IDs; `extractPrId()` parses numeric ID from each block.
- **Search terms** (all lowercase, all checked):
  - Provider-prefixed: `providerazure`, `providergithub` (highly specific, always searched)
  - Raw: `apachekafka` | CamelCase split: `apache kafka`
  - Short with spaces (when 3+ words): `money forward` | Short joined: `moneyforward`
  - Jira keys: `drivers-55502` (collected from both In Progress + Code Review queries — PRs often reference ticket IDs)
- **Generic single-word providers** (e.g., `azure`, `exchange`): When the raw name equals the CamelCase split and contains no spaces, `isGenericSingleWord` triggers stricter matching — the raw term is searched only in title + branch (not description) to avoid false positives.
- **Author filtering**: `PR_IGNORE_AUTHORS` loaded from `pr-ignore-authors.txt`; PRs by ignored authors are silently skipped.
- **"API Profile" PRs** are always skipped (title contains "api profile") — separate task, not provider bug-fixes.
- **"Changelog" / "Doc" PRs** are always skipped — title checked for `changelog` (substring) or `\bdocs?\b` (word-boundary regex). These are documentation/release tasks, not provider bug-fixes.
- **Output**: Each matching PR gets its own clickable link: `https://dev.azure.com/cdatasoftware/drivers/_git/drivers/pullrequest/<ID>`.

### 7c. Jira-Linked PRs via dev-status REST API (PRIMARY PR source)
- **Trigger**: Called first during Open PR enrichment (step 3b) when Jira credentials are available. This is the **primary** PR detection method — more reliable than text-based Azure search because it uses actual ticket-to-PR links managed by the Jira Development integration.
- **Purpose**: Finds PRs linked to Jira issues by querying the Jira dev-status REST API. Pure HTTP — no browser, no CAPTCHA risk.
- **Input**: All unique Jira issue key → numeric ID pairs from both In Progress + Code Review queries across all failing providers (collected via `keyToId` maps from `JiraStatusResult`).
- **Method**: `fetchJiraLinkedOpenPrs(Map<String, String> keyToId)` — iterates over each Jira issue and tries multiple endpoint + applicationType combinations.
- **Endpoint variants** (tried in order until one succeeds per ticket):
  - `GET /rest/dev-status/latest/issue/detail?issueId=<ID>&applicationType=GitHub&dataType=pullrequest`
  - `GET /rest/dev-status/latest/issue/detail?issueId=<ID>&applicationType=stash&dataType=pullrequest`
  - `GET /rest/dev-status/latest/issue/detail?issueId=<ID>&applicationType=bitbucket&dataType=pullrequest`
  - Same three with `/rest/dev-status/1.0/` prefix as fallback
- **Auth**: Basic (`JIRA_USERNAME` + `JIRA_API_TOKEN`) — same credentials as the search API.
- **Response parsing**: `extractOpenPrIdsFromDevStatus()` scans the JSON for `"url"` fields containing `pullrequest/<ID>`, extracts PR IDs, checks surrounding `"status"` field for `"OPEN"`.
- **PR filtering**: Only `"OPEN"` status PRs are included. **"Changelog" / "Doc" PRs** are skipped — PR name checked for `changelog` (substring) or `\bdocs?\b` (word-boundary regex).
- **Output**: `Map<String, Set<Integer>>` — Jira issue key → set of OPEN Azure DevOps PR IDs.
- **Fallback**: If dev-status API returns zero PRs for a provider (all its tickets checked), the Azure text-based search (§7b) runs as fallback. Results are deduplicated by PR ID via `LinkedHashSet`.
- **Legacy**: `fetchJiraLinkedPrsByBrowser()` (browser-based CDP approach) still exists as private dead code in `CheckFailures.java` but is **never called** — the REST API replaced it to avoid CAPTCHA issues.

### 7d. Failure History (Browser navigation)
- **Trigger**: `fetchFailureHistory(failures, dateIso)` — runs after Jira/Azure enrichment.
- **Browser**: Second Edge CDP session on port `9223` (2-second cooldown after main session closes).
- **Navigation**: `window.location.href = /Product?provider=<name>&version=25&date=<date>`
- **Interaction JS constants**:
  - `CLICK_FAILURE_HISTORY_JS` — finds first `Result=Failed` row, clicks "When did this start failing" link.
  - `EXTRACT_FAILURE_HISTORY_JS` — **strict**: only returns popup text if it contains `\d{4}[-/]\d{1,2}[-/]\d{1,2}` (date) OR `\d+ days? ago`. This prevents page-title garbage ("Driver Build Reports...") from leaking through.
  - `CLOSE_POPUP_JS` — clicks close button or dispatches Escape key event.
- **`parseFailureDate(text)`** — extracts `"yyyy-MM-dd (N days ago)"` from popup text. Returns `""` (empty) when no pattern found — **never returns raw text**. Callers treat `""` as `"N/A"`.
- **`fetchSingleFailureHistory`** — 3 page-level retries × 2 popup-level retries; polls up to 4s for popup text; returns `"N/A"` (not raw text) when `parseFailureDate` returns empty.
- **`fetchSingleFailureHistoryQuick`** — single-attempt fast retry (1 page try, 1 popup try, 15s table wait) used in second-pass retry for errored providers.
- **`buildFailureStartedCell(raw)`** — final safety net: re-applies regex patterns; returns `"N/A"` div if nothing matches.

## 8. Report & UI (Phase-1)
- **Output file**: `providers-report.html` (project root)
- **Columns**: # | Provider Name | NUnit Results | Failure Started | Jira In Progress | Jira Code Review | Ticket Raised | Open PRs (Azure) | Action Recommendation
  - **#** row number column — auto-renumbers on filter/sort.
  - **Failure Started** always shown; Jira/Azure columns appear only when respective credentials are configured.
  - **Ticket Raised** shows Jira tickets in "New" or "Ready" status — raised but not yet started. Uses the same badge layout as other Jira columns.
  - **Action Recommendation** always shown — computed from PR/Jira data:
    1. PR exists → `"Waiting for PR to be merged"` (orange)
    2. Code Review → `"Task is in Code Review"` (blue)
    3. In Progress → `"Task is in Progress"` (yellow)
    4. Ticket Raised → `"Ticket Raised"` (sky blue)
    5. None → `"Pickup Priority-N"` (red) — N is a dynamic rank:
       Priority-1 = longest-failing provider, ties broken by most tests failing
  - **Failure Started** displays as two lines: `<span class='fs-date'>2026-03-20</span>` + `<span class='fs-ago'>9 days ago</span>`. Shows `N/A` (muted italic) if no history is found.
- **Cell layout (CRITICAL)**: Jira/Azure/Failure-Started cells use `<td><div class='cell-v'>...</div></td>`.
  - **The `.cell-v` flex class is on the inner `<div>`, NEVER on the `<td>` itself** — putting `display:flex` on `<td>` overrides `display:table-cell` and breaks table column alignment.
  - Layout: `display:flex; flex-direction:column; align-items:center; gap:4px`
- **Vertical badge layout** (Jira/Azure cells):
  - `<span class='badge-yes'>Yes</span>` at top (green pill)
  - One `<a class='item-link'>` per ticket/PR below (blue, individually clickable, `target='_blank'`)
  - **Collapsible**: When > 1 item, first 1 shown + `"+N more"` toggle to expand/collapse (keeps row height uniform).
  - `<span class='badge-no'>No</span>` when empty (red pill: `#fee2e2 / #991b1b`)
- **Row severity accent bar**: Left `box-shadow: inset 4px 0 0` colored bar on first cell (critical=red, warning=amber, moderate=blue).
- **Alternating row stripes**: Even non-severity rows get subtle `--stripe` background.
- **Badge CSS**:
  - `.badge-yes`: `background:#d1fae5; color:#065f46` (green)
  - `.badge-no`: `background:#fee2e2; color:#991b1b` (red) — **must stay red, not grey**
  - `.item-link`: `color:#2563eb; background:#eff6ff` (blue)
- **All columns center-aligned**: `thead th { text-align:center }` and `tbody td { text-align:center; vertical-align:middle }`
- **Stat cards**: Failing Providers, Critical (<80%), Build Version, Report Date (`MM/dd/yyyy`)
- **Severity CSS** (by NUnit pass %): `critical` (<50%), `warning` (<80%), `moderate` (<95%)
- **HTML template**: Inline `HTML_TEMPLATE` text block with `{{KEY}}` placeholders: `{{DATE}}`, `{{VERSION}}`, `{{TOTAL_FAILING}}`, `{{CRITICAL_COUNT}}`, `{{TIMESTAMP}}`, `{{MONTH_YEAR}}`, `{{GENERATION_TIME}}`, `{{JIRA_HEADERS}}`, `{{AZURE_HEADER}}`, `{{ACTION_HEADER}}`, `{{TABLE_ROWS}}`
- **Footer**: Shows generation timestamp, total report generation time (e.g. "3 min 42 sec"), and a re-run hint. Generation time is measured from `main()` entry to HTML rendering — includes scraping, enrichment, and failure history.
- **Interactive**: Client-side JS for filter-by-name, sort-by-column, critical-only toggle.

## 9. Phase-2 — Provider Setup Details

### 9a. Trigger & UI
- **CLI trigger**: `"Provider Setup"` (case-insensitive) — detected by `UIHandler.isProviderSetupMode(args)`.
- **Popup**: Custom Swing `JDialog` (undecorated, dark background `#1e293b`, accent glow border).
  - "DEBUG SETUP SYSTEM" subtitle, centered input field.
  - Placeholder: `e.g. ZohoProjects` (clears on focus).
  - **Edition dropdown**: `JComboBox` with jdbc (default), odbc, ado, powerbi, tableau; plus Version (v25/v26/v27, default v26) and Action (Setup / Run tests / Build docs / Compile check) dropdowns.
  - **Skip updates checkbox**: "Skip Environment Updates (SVN/Git)" — unchecked by default. When checked, skips the `Update-Repos` step (SVN + Git pull) and jumps directly to build commands.
  - **Open IntelliJ checkbox**: "Open in IntelliJ after setup" — checked by default. When checked, opens `.ipr` in IntelliJ after setup completes.
  - **Open Existing Only checkbox**: "Open Existing Project Only (skip full setup)" — checked by default. When checked AND `.ipr` exists, skips all setup commands and opens IntelliJ directly. Auto-enables the Open IntelliJ checkbox. Auto-falls back to full setup if `.ipr` not found.
  - Buttons: `INITIALIZE` (accent) and `CANCEL` (red) — styled with hover glow.
  - Always-on-top, draggable, Enter submits, Escape cancels.
  - Runs on AWT Event Dispatch Thread via `SwingUtilities.invokeAndWait()`.
  - Returns `SetupInput(providerName, edition, version, skipUpdates, openIntelliJ, openExistingOnly, action, alreadyBuilt)` record or `null` on Cancel. Checkboxes: "SVN / Git update" (on by default), "Open in IntelliJ" (Setup only), "Already existing provider setup" (off by default).

### 9b. Name Normalisation
- `UIHandler.normalise()`: If input doesn't start with `"Provider"`, prepends it.
  - `"ZohoProjects"` → `"ProviderZohoProjects"`
  - `"ProviderOdoo"` → `"ProviderOdoo"` (no change)

### 9c. Configuration — `config.properties`
- Loaded by `ConfigLoader` from project root at runtime.
- All keys are optional — sensible defaults are provided.
- **Key paths** (with defaults):
  - `drivers.path` — Git repo root (`C:/Dev/v25/drivers`)
  - `libs.path` — SVN libs root (`C:/libs`)
  - `tests.path` — SVN tests root (`C:/Dev/Tests/v25`)
  - `svn.executable.path` — path to `svn.exe` or `TortoiseProc.exe` (auto-detected if blank)
  - `intellij.path` — path to `idea64.exe` (skips IntelliJ auto-open when blank)
  - `debug.setup.tool.path` — legacy external tool path (optional, not used by current code)
- **Runtime MD keys**:
  - `issue.fix.template.path` — default template (`default-test-template.md`)
  - `issue.fix.runtime.output.dir` — output for runtime guides (`runtime-guides`)
  - `issue.fix.run.config.name` — IntelliJ run config name (`Tests in 'tests'`)
  - `issue.fix.md.path` — custom markdown guide path (defaults to `AGENTS.md` when blank)
- Backslashes must be escaped (`\\`) in `.properties` syntax.

### 9d. Command Execution — `CommandExecutor`
- **Method**: `execute(String[] command, File workDir)` — passes array directly to `ProcessBuilder` for PowerShell invocation.
- Each command blocks until completion — no parallel execution.
- 15-minute timeout per command; forcibly kills on timeout.
- Captures stdout (streamed to console in real-time) and stderr separately.
- Returns `CommandResult(exitCode, output, error, success)` record.

### 9e. Debug Setup — `DebugSetupService`
- **Entry**: `executeSetup(providerName, edition, skipUpdates, openIntelliJ, openExistingOnly, runtimeGuidePathOverride)` — called from `SetupMain`.
- **Approach**: Builds a complete PowerShell script in-memory, writes it to a temp `.ps1` file (UTF-8 with BOM for PS 5.1 compatibility), and launches it in a **new terminal window** via `Start-Process`.
- **Two modes**:
  - `buildOpenProjectOnlyScript()` — when `openExistingOnly=true` AND `.ipr` exists. Opens IntelliJ directly. No setup commands run.
  - `buildScript()` — full setup: optional git pull + SVN updates → `make data prod` → `make data _urls` → `tcl project gen` → optional IntelliJ open.
- **Auto-fallback**: If `openExistingOnly=true` but `.ipr` doesn't exist, automatically switches to full setup mode.
- **SVN auto-detection**: `Resolve-SvnCmd` function in generated script checks configured path → `TortoiseSVN` default paths → `svn` on PATH. Supports both `TortoiseProc.exe` (`/command:update`) and `svn.exe` (`update`).
- **AI file setup** (always runs, after the PowerShell script is launched):
  - `cleanupOldFiles(dir)` — removes stale `skills/`, `.github/`, `.claude/` directories from previous setups.
  - `writeClaudeMd(writeDir, ...)` — writes a single `CLAUDE.md` to the target directory. Content is produced by `buildClaudeMdContent()`.
  - `buildClaudeMdContent(...)` — reads `skills/copilot-instructions-template.md` and `skills/SKILL.md`, substitutes all `{{TOKEN}}` placeholders (provider name, edition, version, exact paths), and inlines the full SKILL.md content at the `{{SKILL_CONTENT}}` token. The result is a single self-contained file.
  - `findTestHistoryDir(providerName)` — scans `%LOCALAPPDATA%\JetBrains\IdeaIC*\testHistory\{providerName}*` at generation time and embeds the resolved path (or a `<hash>` placeholder if not yet created) as the `{{TEST_HISTORY_DIR}}` token.
  - Written to two locations: `{drivers.path}/{Provider}/tests/` and `{tests.path}/{Provider}/tests/` (skipped with warning if not found).
- **Result**: `DebugSetupResult(providerName, edition, success, failedStep, commandResult)` — `success=true` means the terminal window was launched, not that all steps passed.
- **Fire-and-forget**: Returns immediately after launching the new window. The new terminal stays open with `Read-Host` at the end.

### 9f. Runtime Markdown Generation (unused utility classes)
- **`MarkdownTestRunnerGenerator`**, **`MarkdownGenerator`**, **`TemplateLoader`**: Exist in `providersetup/` package but are **not invoked** from the current setup or run-and-fix flow. They were built for template-based `.md` generation with `{{PLACEHOLDER}}` substitution.
- **Template**: `default-test-template.md` — committed in project root. Contains AI agent instructions for test execution, failure analysis patterns, fix rules, and scope restrictions (tests module only).

### 9g. Run & Fix Mode — `RunAndFixMain`
- **CLI trigger**: `"Run and fix"` (case-insensitive) — detected by `RunAndFixMain.isRunAndFixMode(args)`.
- **Flow**: JOptionPane prompt → provider name (short, e.g. "Okta") → interactive loop.
- **Test execution**: Runs `run-tests.ps1` via `ProcessBuilder` — captures JUnit output in-process.
- **Output parsing**: Extracts total/passed/failures/errors counts, failing test method names + assertion reasons, deduplicates by `class#method` key.
- **Interactive loop**:
  1. Execute `run-tests.ps1 -Provider <Name>` — streams output live.
  2. Print summary table (total/passed/failed/errors/unique failing count).
  3. Show failing test details with reason + stack location.
  4. If all pass → done.
  5. If failures → type `r` to re-run after fixing, `q` to quit.
- **Build detection**: If no compiled test classes found, tells user to build in IntelliJ first.
- **Script**: `scripts/RunAndFix.ps1` — builds fat-jar and runs with `"Run and fix"` arg.


## 10. Configuration Files

| File | Committed | Phase | Purpose |
|---|---|---|---|
| `.env.template` | ✅ | 1 | Template with placeholder secret keys |
| `.env` | ❌ (gitignored) | 1 | Actual secrets: `AZURE_DEVOPS_PAT`, `JIRA_USERNAME`, `JIRA_API_TOKEN`, `BUILD_REPORT_USERNAME`, `BUILD_REPORT_PASSWORD` |
| `provider-jira-map.csv` | ✅ | 1 | Normalized provider → Jira component name overrides (e.g., `ApacheKafka,Apache Kafka`) |
| `pr-ignore-authors.txt` | ✅ | 1 | Azure DevOps PR author display names to exclude (e.g., `Erika Furukawa`) |
| `jira-ignore-assignees.txt` | ✅ | 1 | Jira assignee display names to exclude from In Progress / Code Review counts |
| `azure-pipelines.yml` | ✅ | 1 | Azure DevOps scheduled pipeline for report generation |
| `config.properties.template` | ✅ | 2 | Template for Phase-2 configurable paths |
| `config.properties` | ❌ (local) | 2 | All keys optional — drivers/libs/tests paths, SVN, IntelliJ, MD template |
| `default-test-template.md` | ✅ | 2 | Markdown template for runtime test/fix guide generation |

## 11. Project Structure

```
Build&TestFailure/
├── src/main/java/com/cdata/
│   ├── AppLauncher.java                         # Unified entry point (routes Phase-1/2/3)
│   └── testfailure/
│       ├── testfailurereport/
│       │   ├── CheckFailures.java               # Phase-1: report logic — scraping, filtering, HTML generation
│       │   ├── EnrichmentOrchestrator.java      # Phase-1: parallel coordination of 3 enrichment agents
│       │   ├── JiraEnrichmentAgent.java         # Phase-1: Agent 1 — Jira ticket status (IP/CR/Raised)
│       │   ├── PrEnrichmentAgent.java           # Phase-1: Agent 2 — Open PR detection (Jira API + Azure)
│       │   └── FailureHistoryAgent.java         # Phase-1: Agent 3 — Failure duration (browser CDP)
│       ├── providersetup/
│       │   ├── SetupMain.java                    # Phase-2: entry point — prompt → config → execute → status
│       │   ├── UIHandler.java                    # Swing popup + trigger detection + normalisation + edition selector
│       │   ├── ConfigLoader.java                 # Loads config.properties (all keys optional)
│       │   ├── CommandExecutor.java              # Runs shell commands (String[] → ProcessBuilder), timeout
│       │   ├── DebugSetupService.java            # Builds inline PowerShell scripts, launches in new terminal window
│       │   ├── MarkdownTestRunnerGenerator.java  # Generates test-execution-loop.md in provider tests folder
│       │   ├── MarkdownGenerator.java            # Generates runtime-test-Provider<Name>.md in runtime-guides/
│       │   ├── TemplateLoader.java               # Reads markdown template files from disk
│       │   └── RunAndFixMain.java                # "Run and fix" trigger — interactive test/fix loop via run-tests.ps1
│       └── rootcauseanalysisreport/
│           ├── RootCauseMain.java               # Phase-3: entry point + trigger detection
│           ├── RootCauseUIHandler.java          # Phase-3: Swing popup (date range + providers input)
│           ├── RootCauseInput.java              # Phase-3: immutable input record
│           ├── GitLogService.java               # Phase-3: git log execution (no external deps)
│           ├── PRCommit.java                    # Phase-3: parsed PR commit record
│           ├── PRExtractor.java                 # Phase-3: commit message parser (regex-based)
│           ├── ProviderAnalysis.java            # Phase-3: per-provider analysis result record
│           ├── FailureMapper.java               # Phase-3: maps PRs → providers (camelCase search)
│           ├── RootCauseAnalyzer.java           # Phase-3: orchestrator (git→parse→map)
│           └── ReportGeneratorPhase3.java       # Phase-3: generates root-cause-analysis-report.html
├── scripts/
│   ├── GenerateProvidersReport.ps1              # Phase-1 wrapper: build + run
│   ├── RunProviderSetup.ps1                     # Phase-2 wrapper: build + run with "Provider Setup"
│   ├── RunAndFix.ps1                            # Phase-2 wrapper: build + run with "Run and fix"
│   ├── RootCauseAnalysis.ps1                    # Phase-3 wrapper: build + launch popup in new window
│   └── debug-setup/                             # Legacy PowerShell debug setup tool (kept for reference, not invoked)
│       ├── setup-debug.ps1                      # Main 6-step workflow script
│       ├── VERSION                              # Tool version (1.0.0)
│       ├── scripts/
│       │   └── invoke-debug-setup.ps1           # Safe subprocess wrapper (timeout, structured output)
│       ├── config/
│       │   ├── defaults.psd1                    # Default paths (LibsRoot, TestsRoot, DriversRoot, etc.)
│       │   └── local.sample.psd1                # Local override template (copy to local.psd1)
│       └── modules/
│           ├── logger.ps1                       # Logging utilities
│           ├── retry.ps1                        # Retry logic
│           └── validator.ps1                    # Input validation
├── azure-pipelines.yml                           # Azure DevOps scheduled pipeline (report generation, Mon–Fri 9 AM IST)
├── pom.xml                                       # Maven build with fat-jar assembly (mainClass: com.cdata.AppLauncher)
├── .env.template                                 # Phase-1 secret key template
├── config.properties                             # Phase-2 configurable paths (local only)
├── config.properties.template                    # Phase-2 paths template (committed)
├── provider-jira-map.csv                         # Provider ↔ Jira component mapping
├── pr-ignore-authors.txt                         # Ignored PR authors list
├── jira-ignore-assignees.txt                     # Ignored Jira assignees list
├── default-test-template.md                      # Unused utility MD template with {{PLACEHOLDER}} tokens (kept for reference)
├── providers-report.html                         # Generated Phase-1 output (not committed)
├── root-cause-analysis-report.html               # Generated Phase-3 output (not committed)
├── presentation-report.html                      # Alternate report output (not committed)
├── report-run.log                                # Runtime log output (not committed)
├── runtime-guides/                               # Generated runtime markdown guides (not committed)
├── drivers/                                      # Auto-downloaded browser drivers
│   └── msedgedriver.exe                          # Edge WebDriver (auto-managed by Selenium Manager)
├── docs/
│   └── AGENTS.md                                 # This file — AI agent architecture guide
├── skills/
│   ├── copilot-instructions-template.md          # Template for per-provider CLAUDE.md
│   │                                             #   {{SKILL_CONTENT}} is replaced with full SKILL.md content at setup time
│   └── SKILL.md                                  # Master fix rules (inlined into CLAUDE.md at setup time)
└── README.md                                     # User-facing setup and usage
```

## 12. Build & Run

```powershell
# One-time setup
copy .env.template .env                  # fill in real credentials (Phase-1)
copy config.properties.template config.properties  # adjust paths (Phase-2)

# ── Phase-1: Generate failure report ────────────────────────────────
powershell -File scripts/GenerateProvidersReport.ps1
powershell -File scripts/GenerateProvidersReport.ps1 "Generate the latest report"
powershell -File scripts/GenerateProvidersReport.ps1 2026-03-27
powershell -File scripts/GenerateProvidersReport.ps1 v26              # latest report for v26
powershell -File scripts/GenerateProvidersReport.ps1 2026-03-27 v26   # specific date + v26

# ── Phase-2: Provider setup ────────────────────────────────────────
powershell -File scripts/RunProviderSetup.ps1
# or via the generic script:
powershell -File scripts/GenerateProvidersReport.ps1 "Provider Setup"

# ── Phase-2: Run and fix (interactive test/fix loop) ────────────────
powershell -File scripts/RunAndFix.ps1

# ── Phase-3: Merged PR Report ────────────────────────────────────
powershell -File scripts/RootCauseAnalysis.ps1
# Skip rebuild if jar is already current:
powershell -File scripts/RootCauseAnalysis.ps1 -SkipBuild

# Or directly (Maven bundled inside IntelliJ)
& "C:\Program Files\JetBrains\IntelliJ IDEA Community Edition 2025.2.6.1\plugins\maven\lib\maven3\bin\mvn.cmd" package -q
java -Xss4m -jar target/build-test-failure-1.0.0-jar-with-dependencies.jar
java -Xss4m -jar target/build-test-failure-1.0.0-jar-with-dependencies.jar "Provider Setup"
java -Xss4m -jar target/build-test-failure-1.0.0-jar-with-dependencies.jar "Run and fix"
java -Xss4m -jar target/build-test-failure-1.0.0-jar-with-dependencies.jar "Root Cause Analysis"
java -Xss4m -jar target/build-test-failure-1.0.0-jar-with-dependencies.jar 2026-03-27
java -Xss4m -jar target/build-test-failure-1.0.0-jar-with-dependencies.jar v26
java -Xss4m -jar target/build-test-failure-1.0.0-jar-with-dependencies.jar 2026-03-27 v26
```

## 13. Key Conventions for AI Agents

### General
- `AppLauncher.main()` is the single entry point — routes to Phase-1, Phase-2, or Phase-3.
- Phase-1, Phase-2, and Phase-3 are **completely independent** — no shared state or dependencies between them.
- `-Xss4m` JVM flag required in wrapper to handle large CDP response parsing.

### Phase-1 (testfailurereport)
- `CheckFailures.main()` uses a single top-level `try/catch`.
- **Enrichment is parallelized via 3 concurrent Java worker classes** coordinated by `EnrichmentOrchestrator` (these are plain Java classes in a `FixedThreadPool(3)` — **not** AI agents or LLM systems; the word "agent" in their names is just a naming convention for a focused worker class):
  - **Agent 1 — `JiraEnrichmentAgent`**: Uses **batch JQL queries** (`component IN (...)`) — makes only 4 HTTP calls total (one per status: In Progress, Code Review, New, Ready) instead of N×4 sequential calls. Results are distributed back to each `ProviderFailure` by component name. Pure HTTP, no browser.
  - **Agent 2 — `PrEnrichmentAgent`**: Two-phase execution. Phase 1 pre-fetches all active Azure PRs (one `$top=1000` HTTP call) in parallel. Phase 2 maps PRs to providers via Jira dev-status API (primary, **parallelized with semaphore(8)**) + Azure text search (fallback). Phase 2 depends on Jira Agent results.
  - **Agent 3 — `FailureHistoryAgent`**: Opens an Edge CDP browser session and navigates to each provider's detail page to extract "When did this start failing?" popup. Fully independent — typically the slowest agent (minutes). Uses **tightened timeouts** (4s initial load, 25s table wait, 4s popup poll, 2 popup retries per page). Quick single-attempt retry pass for errored providers.
- **Performance optimizations**:
  - **Batch Jira queries**: `queryJiraByStatusBatch()` uses `component IN (...)` JQL — collapses ~120 sequential HTTP calls into 4 bulk API calls.
  - **Parallel dev-status API**: `fetchJiraLinkedOpenPrs()` uses `CompletableFuture` + `Semaphore(8)` to process all Jira tickets concurrently (2-min timeout).
  - **Tightened failure history**: Initial load 7s→4s, auth poll 20→10 iterations, table wait 45s→25s, popup poll 6s→4s, popup retries 3→2 per page. Second-pass retry is a quick single-attempt (`fetchSingleFailureHistoryQuick`).
- **Parallel execution flow**: Jira Agent + Azure pre-fetch + History Agent all start simultaneously. PR mapping waits for both Jira and Azure pre-fetch to complete. `CompletableFuture.allOf()` with 10-minute timeout.
- **Thread safety**: Each agent writes to non-overlapping `ProviderFailure` fields — no synchronization needed. `cachedAzurePrBody` is `volatile`. Azure body is passed explicitly through `CompletableFuture.thenCombineAsync()`.
- All secrets loaded via `DOTENV.get("VAR", "")` — never hardcoded.
- Provider name in report keeps `Provider` prefix; `normalizeProvider()` strips it only for API lookups.
- `toJiraComponent()` resolves name via `provider-jira-map.csv` → file is the single source of truth for Jira name mismatches.
- `splitCamelCase()` + short-join terms handle Azure PR title variations.
- `isIgnoredAuthor()` filters PRs from `pr-ignore-authors.txt` names.
- HTML template uses `{{KEY}}` placeholders — do not change to another syntax.
- **NEVER put `display:flex` on `<td>` directly** — always wrap content in `<div class='cell-v'>` inside the `<td>`.
- **`parseFailureDate()` contract**: always returns `""` when no date/days-ago pattern found — callers must treat `""` as `"N/A"`.
- **`EXTRACT_FAILURE_HISTORY_JS` contract**: only returns text containing `\d{4}[-/]\d` (date) or `\d+ days? ago`.
- `badge-no` must stay red (`#fee2e2 / #991b1b`) — do not change to grey.


### Phase-2 (providersetup)
- `SetupMain.run()` is the Phase-2 entry point — no `main()`, called from `AppLauncher`.
- Trigger phrase `"Provider Setup"` is case-insensitive, detected by `UIHandler.isProviderSetupMode()`.
- `UIHandler.promptSetupInput()` returns `SetupInput(providerName, edition, version, skipUpdates, openIntelliJ, openExistingOnly, action, alreadyBuilt)` — the dialog has edition (jdbc/odbc/ado/powerbi/tableau), version and action combos, and checkboxes "SVN / Git update", "Open in IntelliJ" (Setup only) and "Already existing provider setup".
- `AppLauncher` also accepts `Phase 1|2|3` (1 = HTML report, 2 = Provider Setup, 3 = PR / root cause report). `SetupMain` pre-fills the Run tests pattern from `reports/providers-report-<version>.html`; `DebugSetupService.executeBuildAction` runs tests per failing test (Java forces US Eastern time) and starts a headless Claude fix (`skills/SKILL.md`) that writes a patch + Jira draft to Downloads.
- `DebugSetupService` is the setup executor — builds inline PowerShell scripts and launches them in a **new terminal window**. Does NOT use the legacy `scripts/debug-setup/` tool.
- `ConfigLoader` has all keys optional — no required keys. Sensible defaults for `drivers.path`, `libs.path`, `tests.path`.
- SVN auto-detection: configured path → TortoiseSVN default locations → `svn` on PATH.
- `RunAndFixMain` is a separate trigger (`"Run and fix"`) — interactive test/fix loop using `run-tests.ps1` via `ProcessBuilder`.

### Phase-3 (rootcauseanalysisreport)
- `RootCauseMain.run()` is the Phase-3 entry point — trigger phrase `"Root Cause Analysis"` (case-insensitive), detected by `RootCauseMain.isRootCauseMode()`.
- **Zero dependencies on Phase-1 or Phase-2** — reads `drivers.path` from `config.properties` directly via `java.util.Properties`, not through `ConfigLoader`.
- `GitLogService.fetchMergedPRCommits()` uses `|||` (triple-pipe) as separator in `--format` to avoid splitting on pipe chars in commit messages.
- `GitLogService` adds 1 day to the end-date for `--until` so the range is **inclusive** on both ends.
- `PRExtractor.parseLine()` handles both `DRIVERS-NNN: description` and `[DRIVERS-NNN][DRIVERS-NNN]: description` formats — all `DRIVERS-\d+` tokens extracted via regex.
- `FailureMapper.buildSearchTerms()` generates: raw lowercase, with-prefix lowercase, CamelCase-split, and joined-split variants — same strategy as Phase-1's Azure search.
- `ReportGeneratorPhase3.generate()` writes to `root-cause-analysis-report.html` — **NEVER touches `providers-report.html`** (Phase-1 output).
- Report has two sections: "Provider Root Cause Analysis" table (only when providers provided) + "All Merged PRs in Range" table (always shown).
- The `.cell-v` flex layout rule from Phase-1 applies here too — `display:flex` on inner `<div>`, never on `<td>`.
- `scripts/RootCauseAnalysis.ps1` supports `-SkipBuild` flag to skip Maven packaging when jar is already current.

---

## 14. Provider Setup — AI Files Deployed

When **Phase-2 Provider Setup** runs for a provider (e.g. `ProviderGmail`, `jdbc`, `v25`), `DebugSetupService` writes a single `CLAUDE.md` into each provider tests directory. This is the only AI file deployed — it is completely self-contained and works with Claude Code, GitHub Copilot, or any other AI agent.

Two locations receive this file:
- `C:\Dev\v25\drivers\Provider<Name>\tests\` — the NUnit tests folder
- `{tests.path}\Provider<Name>\tests\` — the QA tests path (skipped with warning if not found)

The file gives any AI agent full context to autonomously fix failing tests, trace root causes, and write Jira tickets — without any manual copy-paste by the engineer.

---

### 14a. File Map (per provider)

```
Provider<Name>\tests\                          (NUnit tests folder)
│
└── CLAUDE.md                                  ← Single AI instruction file (self-contained):
                                                   - Provider name, edition, version
                                                   - Absolute paths: test history XML, RSD files,
                                                     drivers repo, QA workspace
                                                   - Full fix pipeline inlined (from SKILL.md at setup time):
                                                       Universal Fix-Flow, IsArray, ColumnCapabilities,
                                                       Insertable/Updateable/Deletable, Generic
                                                   - Jira ticket template + examples
                                                   - Java 1.6 constraints, allowed collections
                                                   - Discovered patterns log
```

---

### 14b. File Reference

#### `CLAUDE.md` — Single Self-Contained AI Instruction File

Auto-generated per provider during setup. Loaded automatically by Claude Code when you open the tests folder. Can also be attached manually to GitHub Copilot or any other AI agent.

Contains everything the agent needs in one file:
- Provider name, edition, version (e.g. `ProviderGmail`, `jdbc`, `V25`)
- Absolute paths to: IntelliJ test history XML, RSD scripts, drivers repo, QA workspace
- Failure start date resolution: user command → build report website → local providers-report.html → ask user
- The full fix pipeline (Universal Fix-Flow + all fix categories) — inlined from `skills/SKILL.md` at setup time
- Jira ticket template

**No external file references** — the agent does not need to read any `skills/` folder or separate pipeline file.

---

### 14c. How They Connect — Full Dependency Diagram

```
┌─────────────────────────────────────────────────────────────────────┐
│  Engineer opens tests/ folder in Claude Code, VS Code, or any agent │
└────────────────────┬────────────────────────────────────────────────┘
                     │
                     ▼
              Reads CLAUDE.md
         (single self-contained file)
                     │
                     ├── Provider Context
                     │     name, edition, version, all absolute paths
                     │
          ▼  "fix the failing tests"
                     │
          ├──► Step 1: Discover failing tests
          │         reads IntelliJ XML test history
          │         classifies: IsArray / ColumnCapabilities / IUD / generic
          │
          ├──► Step 1D: Determine failure start date
          │         1. user command  →  parse "(2026-06-04 (6 days ago))"
          │         2. build website →  cdatabuildrep.azurewebsites.net/Product?...
          │                             version from config.properties (v26→26)
          │                             retries up to 15 days back
          │         3. local HTML    →  reports/providers-report.html
          │         4. not found     →  ask user (never falls back to today)
          │
          ├──► Phase 1: Root Cause Analysis
          │         git log → expanding windows centred on FAILURE_DATE
          │         output: originating PR, author, date, what changed
          │
          ├──► Phase 2: Fix Failing Tests
          │         fix rules inlined in CLAUDE.md
          │         edits Java test files (Java 1.6 only)
          │         verifies all targeted tests pass
          │
          └──► Phase 3: Jira Ticket Generation
                    uses FAILURE_DATE / FAILURE_DAYS from Step 1D (no re-fetch)
                    builds ticket: failing tests + root-cause PR + diffs
                    saves ──► C:\Users\NiteshSingh\Downloads\
                              jira-ticket-<Provider>-<date>.txt
```

---

### 14d. Source of Truth — Where the Pipeline Content Comes From

`CLAUDE.md` is generated at setup time by inlining the master skill file:

```
Build&TestFailure\skills\SKILL.md     ← MASTER FIX RULES (this repo)
        │
        │  (inlined by DebugSetupService.buildClaudeMdContent() during Phase-2 setup)
        │
        ▼
C:\Dev\v25\drivers\Provider<Name>\tests\CLAUDE.md     ← deployed, self-contained
{tests.path}\Provider<Name>\tests\CLAUDE.md           ← deployed, self-contained
```

**To update the fix rules**: edit the master `Build&TestFailure\skills\SKILL.md`, then re-run **Provider Setup** for the affected provider — `CLAUDE.md` will be regenerated with the latest content inlined.

---

### 14e. CLAUDE.md — Contents Detail

Written to `{Provider}\tests\CLAUDE.md` during setup. Loaded automatically by Claude Code when the folder is opened.

Contains:
- Provider name, edition, version
- Absolute paths to RSD files, test history XML, drivers repo root, QA workspace
- Full Universal Fix-Flow pipeline (all phases end-to-end)
- All fix categories with examples: IsArray, ColumnCapabilities bitmask, IUD flags, Generic offline
- Java 1.6 constraints, allowed collections, golden rules
- Jira ticket format and required sections

---

### 14f. Quick Reference — Which AI Reads What

| File | Claude Code | GitHub Copilot | Any AI Agent | Java App | When |
|---|---|---|---|---|---|
| `CLAUDE.md` | ✅ (auto-loaded) | ✅ (attach or open) | ✅ | ❌ | On project open or "fix the failing tests" command |
| `skills/copilot-instructions-template.md` | ❌ | ❌ | ❌ | ✅ | During Provider Setup — template for generating CLAUDE.md |
| `skills/SKILL.md` | ❌ (inlined at setup) | ❌ (inlined at setup) | ❌ | ✅ | During Provider Setup — content inlined into CLAUDE.md |

