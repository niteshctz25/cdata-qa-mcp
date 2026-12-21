# Fix Failing Tests — Full Pipeline
CData Software · QA Engineering. Works in Claude Code (CLAUDE.md) and GitHub Copilot (.github/copilot-instructions.md).

**Trigger:** "fix the failing tests" [optional date: `(2026-06-04 (6 days ago))` or `(2026-06-04)`]. No date → read from `reports/providers-report*.html`.

**Paths:** All provider-specific paths (test history dir, drivers path, scripts dir) live in the "Provider Context" table in CLAUDE.md / copilot-instructions.md. Use those values wherever `<TEST_HISTORY_DIR>`, `<DRIVERS_PATH>` etc. appear below.

## Time Zone (tests assume US Central, UTC-6/-5)
Offline JDBC tests (dates/times, `CorrectDateTime`, `Filter_Date*`, timestamps, `UseToDate`, etc.) are recorded in US Central time and fail when the machine is in another zone (e.g. India, IST). Never "fix" such a failure by editing assertions or recordings without first re-running under Central:
- Command-line runs: `$env:JAVA_TOOL_OPTIONS = '-Duser.timezone=America/Chicago'` before `make run_tests` (Provider Setup already does this for jdbc).
- IntelliJ runs: add `-Duser.timezone=America/Chicago` to the run configuration's VM options (or set the Windows zone to "(UTC-06:00) Central Time (US & Canada)").
- Run once with Central first. If a test fails only in the local zone and passes in Central, it is NOT a code or test bug: report "passes in Central time (environment)" and change nothing. Only failures that also fail in Central are real.
- ADO.NET (NUnit) tests run on .NET and ignore JAVA_TOOL_OPTIONS; they need the Windows zone set to Central.

## Agent Rules (never break)
- Never pause to ask "continue" — run every step end-to-end automatically.
- Never ask the user to paste terminal output — read it from disk.
- Never run the whole suite from the command line — the full suite runs in IntelliJ; read results from the test history folder. EXCEPTION (debugging): you may run ONE targeted test at a time for real-time debugging: `make run_tests -D UNIT_TEST_PATTERN=<class>#<method>` from `<Release>\<Provider>\jdbc` with `JAVA_TOOL_OPTIONS=-Duser.timezone=America/Chicago`, then read the stack trace / `tests\AntReport.xml` and the run log.
- Running ONE test (verified 2026-12-21 on ProviderSalesforcePardot):
  1. `cd <Drivers repo>\Release\<Provider>\jdbc`, then `make build_tests` (rebuilds the tests jar; needed after any test edit).
  2. `make run_tests -D 'UNIT_TEST_PATTERN=tests.<Class>#<method>'` (quote it so PowerShell keeps `#`). Use the JUnit method name exactly as in the .java source, usually lowercase `test_...`; the report/NUnit name `Test_...` gives "No tests found matching method name".
  3. IGNORE the console line `run_tests  target does not exist`. It is a harmless make warning; the test still runs (a single test takes about 2-5 s). The console shows no pass/fail.
  4. Read the result from `<Release>\<Provider>\jdbc\tests\AntReport.xml`: `<failure message=...>` plus the stack trace means failed; no `<failure>` means passed; `No tests found matching method name` means the pattern or the method name is wrong. Copy the file if you run a second test, as each run overwrites it.
  5. Run from the user's Terminal panel, not a sandboxed shell (Java needs loopback sockets).
- Never conclude "no test results" from the make console output alone; always open `tests\AntReport.xml` first.
- Never touch `changelog.md` (any case/dir). Never edit `Provider*J` directories.
- Java 1.6 only — no lambdas, `var`, records, `Map.of`, `List.of`, modern switch.

## Fix Preference — test files first, product code only if required
Lesson from DRIVERS-65444 (ServiceNow, test files updated at SVN r26574) and DRIVERS-65448 (Neo4j, test files updated at r26601): when a platform change (e.g. DRIVERS-63019 `StrictDateComparison`, now default true) makes an offline test fail, the developers kept the new platform behaviour and updated the TEST FILES (expected request sequence/ordering in the recordings, assertions). A first attempt that switched the behaviour off in `ProviderOptions.java` (`StrictDateComparison=false`) was NOT the preferred fix: the new behaviour was judged advantageous and the real problem was a small request-ordering mismatch.

Decision order for every failing test (stop at the first that fixes it):
1. **Test files** (`<Provider>/tests/*`, offline recordings/expected request order, assertions). Tests are SVN-versioned (`Test/v26/<Provider>`); say so in the ticket and give the changed files.
2. **RSD / provider scripts** if the metadata or schema is what is wrong.
3. **Provider or platform source** (`ProviderOptions.java`, `code/provider/core`, `code/shared`, ExecModel) ONLY when the driver itself is wrong, i.e. the driver-level check (Step 5) proves a real defect. Never add an option opt-out, flag or workaround to make a test green without first proving the test cannot simply be adapted.
Before choosing 3, write down why 1 and 2 cannot work, and check whether the new behaviour is intended/beneficial (read the root-cause PR/ticket). If the new behaviour is intended → fix the tests.

**Review the whole picture and debug in real time (do not guess from the test name alone):**
- Read the full failing test and the code path it hits (stack trace → class/line), plus the root-cause PR diff.
- Run the single failing test (see Agent Rules exception), read the real error, and compare actual vs expected. For offline recordings compare the recorded request sequence with the actual one (what extra/missing/reordered requests, e.g. extra metadata "Columns"/GetTable calls) and adapt the expectation.
- Re-run that test after each change; then run the other failing tests of the provider one by one. Report what you saw, not what you assumed.
- If two valid fixes exist (test update vs code option), show both with the trade-off and recommend the test update unless the code is actually defective.

## Pipeline (3 phases)
```
PHASE 1 — ROOT CAUSE
  1a. Read IntelliJ test history XML → discover failing tests + classify
  1d. Determine FAILURE_DATE: user command → build report website → local HTML report → ask user
  1b. Search git log in expanding windows centred on FAILURE_DATE
  1c. Confirm root cause PR/commit
  1e. Check open PRs for the same/alternate fix (STEP 2B) — before any edit

PHASE 2 — FIX TESTS
  2a. Apply fix rules (IsArray / ColumnCapabilities / IUD / Other)
  2b. Ask user to re-run in IntelliJ (Shift+F10) → re-read XML automatically
  2c. Loop until 0 failures

PHASE 3 — JIRA TICKET
  3a. Fill ticket template from Phases 1+2
  3b. Save to C:\Users\NiteshSingh\Downloads\jira-ticket-<Provider>-<date>.txt
  3c. Print to screen
```

## STEP 1 — Discover Failing Tests
Check in order, stop at first with data:

**1A — IntelliJ test history XML (primary):** most-recently-modified `*.xml` under the IntelliJ test history path from CLAUDE.md. Subfolder = `<ProviderShortName><hash>`; list and match provider name.
> XML uses `version='1.1'` — standard parsers reject it. Read as raw text (`[System.IO.File]::ReadAllText`) + regex, OR strip the XML declaration before loading as XmlDocument.

Parse `<test status="failed">`: `name` attr (class+method), `<diff actual=".." expected=".."/>`, `<output type="stderr">` (stack trace, file+line).

**1B — surefire-reports (fallback, only if 1A empty):** `<IntelliJ project>\target\surefire-reports\*.xml` — parse `<testcase>` with `<failure>` child.

**1C — Screenshot/pasted text:** only if both above empty.

**Classify:**
| Assertion pattern | Type |
|---|---|
| `expected:<true/false>` on `*IsArray*` | IsArray |
| `expected:<N> but was:<M>` on `*ColumnCapabilities*` | ColumnCapabilities |
| `expected:<X>` on `*IsInsertable*`/`*IsUpdateable*`/`*IsDeletable*` | IUD |
| Anything else | Other |

**Print summary:**
```
📋 Test Failures Found
   Total failing     : N
   IsArray           : N
   ColumnCapabilities: N
   IUD               : N
   Other             : N
   Failing since     : [Step 1D]
```

## STEP 1D — Determine Failure Start Date
Required before Step 2 (need FAILURE_DATE + FAILURE_DAYS). Try in order, stop at first confirmed date.

**Source 1 — user provided date (highest priority), skip 2 & 3 if present:**
| User input | Result |
|---|---|
| `fix the failing tests (2026-06-04 (6 days ago))` | FAILURE_DATE=2026-06-04, FAILURE_DAYS=6 |
| `fix the failing tests (2026-06-04)` | FAILURE_DATE=2026-06-04, FAILURE_DAYS=today−date |
| `fix failing tests since 04/06/2026` | FAILURE_DATE=2026-06-04 |

**Source 2 — build report website (most up-to-date):**
1. Read `{QA_WORKSPACE}/config/config.properties`, `drivers.path` value: contains `v26` → VERSION=26; contains `v25` or no token → VERSION=25.
2. `GET https://cdatabuildrep.azurewebsites.net/Product?provider={PROVIDER_NAME}&version={VERSION}&date={TODAY}` (yyyy-MM-dd). Empty → subtract 1 day, retry up to 15 days back.
3. Extract FAILURE_DATE (e.g. `2026-06-04`) and FAILURE_DAYS (e.g. `6 days`/`(6 days ago)`) from the page.
4. Unreachable → fall to Source 3.

**Source 3 — local providers report HTML (offline fallback):** most-recently-modified `reports/providers-report*.html` in QA workspace. Open as raw text, find row for current provider, read "Failure Started" cell (`2026-06-04 (6 days ago)` or `6 days ago` — compute date from N days ago if no explicit date).

No match/file → **stop and ask user**: "I could not determine when the tests started failing from the build report website or the local providers report. Please provide the failure start date, e.g.: `fix the failing tests (2026-06-04 (6 days ago))`". Do not proceed to Step 2 without confirmed FAILURE_DATE.

**Output:**
```
📅 Failure Start Date
   FAILURE_DATE  : yyyy-mm-dd
   FAILURE_DAYS  : N
   Source        : "user-provided" | "build-report-website" | "local-report-html"
```
Update summary: `Failing since : yyyy-mm-dd (N days)`

## STEP 2 — Find Root Cause PRs
Uses FAILURE_DATE from 1D.

**PRE-SEARCH — check test file git history first:**
```powershell
git -C "<Drivers repo>" log --all --format="%H|||%ai|||%s" -- "<Provider>/tests/<TestFile>.java"
```
Scan last 5–10 commits. If most recent is "fix test"/"adapt test"/"update assertion": `git show <hash> -- <file>` to see what it changed; the message may name the PR it was adapting to. That original regression is the real root cause — the "fix test" commit is a false lead (see Pattern: Test adapted to regression). Do this before the full window search.

**Expanding windows — stop at first with candidates:**
| Window | Range |
|---|---|
| 0 Primary | FAILURE_DATE−2d to FAILURE_DATE+1d |
| 1 | FAILURE_DATE−12d to −2d |
| 2 | FAILURE_DATE−22d to −12d |
| 3 | FAILURE_DATE−32d to −22d |
| 4 Final | FAILURE_DATE−62d to −32d |

**Git command per window** (Drivers repo/Provider from CLAUDE.md):
```powershell
git -C "<Drivers repo>" log --all `
    --since="<window_start>" --until="<window_end>" `
    --grep="Merged PR" `
    --format="%H|||%ai|||%an|||%s" --name-only `
    -- "<Provider>/" "code/provider/core/" "code/provider/sql/" "code/shared/" `
    "code/shared/ops/oputils/" "code/shared/ops/oputils/xml2/" "code/execmodel/" "ProviderBase/"
```
Candidate = commit touching: `<Provider>/scripts/*.rsd` or `<Provider>/tests/`, `code/execmodel/`, `code/provider/core|sql/`, `code/shared/`, `ProviderBase/`.

**Confirm root cause:** `git show <hash> -- <file>` per candidate; trace changed value → RSD attribute → failing assertion. Only confirm if the code path directly explains the failure.
> **Timing guard (mandatory):** candidate merge date must be ≤ FAILURE_DATE. Later date → discard, keep searching. Same-day merge is valid.

**Output:**
```
🔍 Root Cause
   Window used    : 0 / 1 / 2 / 3 / 4
   PR             : #NNNNN — [title]
   Jira ticket    : DRIVERS-NNN
   What changed   : [one-line summary]
   Why tests fail : [how the change flips the assertion]
   Blast radius   : [other providers/tests affected, or "isolated"]
```
No candidate after all 5 windows → proceed to Step 3 anyway, fix directly from RSD + assertion errors; mark root cause `not found — fixed directly from source`.

## STEP 2B — Check Open PRs for the Same or an Alternate Fix (mandatory before editing anything)
Another developer may already have an open PR fixing this regression (in code, RSD or tests). Do this after the root cause is known and BEFORE writing any fix.

1. List active PRs (read-only; works with the existing `az` login and the `azure-devops` extension):
```powershell
az repos pr list --organization https://dev.azure.com/cdatasoftware --project drivers --repository drivers --status active --top 300 --query "[].{id:pullRequestId,title:title,by:createdBy.displayName,target:targetRefName}" -o json
```
2. Filter by: the root-cause Jira key (e.g. DRIVERS-63830), the provider name / short name, and keywords from the failing area (e.g. `expandSchemaInfo`, `AllowWildCardFilter`). Also check the target branch matches the version being fixed (`v25` / `v26`).
3. For each candidate PR, inspect its changes before judging it:
```powershell
az repos pr show --id <ID> --organization https://dev.azure.com/cdatasoftware -o json
git -C "<Drivers repo>" fetch origin refs/pull/<ID>/merge
git -C "<Drivers repo>" diff HEAD...FETCH_HEAD --stat
git -C "<Drivers repo>" diff HEAD...FETCH_HEAD -- <relevant files>
```
4. Classify and act:
| Finding | Action |
|---|---|
| An open PR already contains the same fix | Tell the user immediately (PR id/title/author/target). Do NOT write your own fix. Apply THAT PR's changes locally (uncommitted, e.g. `git diff HEAD...FETCH_HEAD -- <files> \| git apply` or `git cherry-pick -n`), rebuild, and run the failing tests (Step 4). If ALL pass → the root cause is already being fixed: generate NO new ticket; Step 5 writes a short "NO TICKET NEEDED" note instead (see Step 5). If some still fail → revert the applied PR changes, keep the PR as context, and continue with Step 3 for the remaining failures. |
| An open PR fixes it differently (alternate approach, other files or other layer) | Do not choose silently. Show both approaches (diff summary + trade-off) and recommend one; apply yours only if the user agrees, and mention the other PR in the ticket. |
| An open PR touches the same files but not the fix (possible merge conflict) | Apply the fix, and note the PR id as a conflict risk. |
| No related open PR | Continue to Step 3. |
5. Always print this block, even when nothing was found:
```
🔎 Open PR Check
   Searched         : [N active PRs, filter terms used]
   Same fix         : [PR #id — title — author, or "none"]
   Alternate fix    : [PR #id — title — author, or "none"]
   Possible conflict: [PR #id, or "none"]
   Decision         : [fix applied / skipped (already in PR #id) / waiting for user]
```
If `az` is not signed in or fails, say so and continue, marking the check "not performed" in the block and in the ticket.

## STEP 3 — Fix Tests
**Universal Fix-Flow** for every failure:
```
1. UNDERSTAND — read failing assertion + corresponding RSD/source.
2. COMPARE    — does assertion match current RSD/behaviour?
3. JUDGE      — EXPECTED CHANGE → fix test files/assertions/recordings (default, see "Fix Preference").  |  CODE BUG (proven by the driver-level check) → fix root cause in RSD/Java. Never use a code opt-out just to turn a test green.
4. FIX        — apply targeted minimal fix per category below.
5. REPORT     — Iteration N format (see Reporting Format).
6. REPEAT     — until all targeted tests pass or a real blocker.
```
> **Golden rule:** never change SQL queries inside offline tests — the query is the contract.

**A — IsArray:** map test name → RSD file (`Test_BillExpenseItemsMetadataTest` → `BillExpenseItems.rsd`). Parse RSD columns with `other:isArray="true"`. In test, track current table (`[TableName]='XXX'`) and column (`assertEquals("ColumnName", resultSet.getString("ColumnName"))`). When IsArray assertion is `"false"` for an array column → `"true"`; leave others `"false"`.
```java
// Before
assertEquals("false", Utilities.toLowerCase(resultSet.getString("IsArray")));
// After
assertEquals("true", Utilities.toLowerCase(resultSet.getString("IsArray")));
```

**B — ColumnCapabilities:** bitmask `capabilities = 0; +2 if other:isInsertable="true"; +1 if other:isRequired="true"; +4 if other:isUpdateable="true"`.
| Value | Meaning |
|-------|---------|
| 0 | Read-only |
| 2 | Insertable (optional), not updatable |
| 3 | Required on insert, not updatable |
| 4 | Not insertable, updatable only |
| 6 | Insertable (optional) and updatable |
| 7 | Required on insert, also updatable |

Values 1 and 5 are invalid — must not appear. Parse RSD's `other:isInsertable/isUpdateable/isRequired` per column, compute expected int, replace asserted `ColumnCapabilities` value.

**C — IsInsertable/IsUpdateable/IsDeletable:** ⚠️ check current platform behavior before auto-fixing. Platform now explicitly sets flags `false` when the HTTP op isn't in the RSD (was `NULL` before).
| RSD condition | Flag |
|---|---|
| POST defined | isInsertable=true |
| MERGE or PUT defined | isUpdateable=true |
| DELETE defined | isDeletable=true |
| Op not defined | flag now explicitly false |

Open RSD, check defined HTTP ops, update assertions; apply ColumnCapabilities fix in same pass.

**D — Other/Generic:** 1) read assertion error (expected vs received). 2) trace value to source (RSD attr, Java constant, runtime computation). 3) apply Universal Fix-Flow. 4) if dialect test with `actual=""`, check `parseQuery()` helper — if it doesn't call `parser.getFailedParseException()` and re-throw, add it. 5) document new pattern under `## Discovered Patterns`.

## STEP 4 — Verify
1. Tell user to re-run in IntelliJ (Shift+F10).
2. Automatically re-read latest XML from IntelliJ test history path.
3. Still failing → re-read fix rules + source → apply next rule → repeat.
4. All pass → Step 5.

## STEP 5 — Generate Jira Ticket
**Exception — open PR already fixes it (Step 2B, tests pass with that PR applied locally):** do NOT fill the ticket template. Save a short note to `C:\Users\NiteshSingh\Downloads\jira-ticket-<ShortName>-<today-date>.txt` and print it:
```
NO TICKET NEEDED — an open PR already fixes this.
Provider      : <Provider>
Open PR       : #<id> — <title> (<author>, target <branch>) <PR link>
Verified      : applied locally, N/N previously failing tests pass
Failing since : [FAILURE_DATE]; root cause [ROOT_CAUSE_KEY]
Action        : wait for the PR to merge; no new ticket / patch required.
```
Leave the local PR changes uncommitted, and tell the user they can discard them once the PR merges. Otherwise fill the template below.

Fill template from Steps 1–4 (Provider/Short name from CLAUDE.md, FAILURE_DATE/DAYS from 1D). Save to `C:\Users\NiteshSingh\Downloads\jira-ticket-<ShortName>-<today-date>.txt`. Also print to screen.

**Template:**
```
While investigating test failures in the <Provider> provider, I found that the following
tests have been consistently failing since [FAILING_SINCE_DATE] ([DAYS_FAILING] days):

[LIST_FAILING_TESTS — full class path, one per line, e.g.:
RSSBus.tests.OfflineMetadataTests.Test_AccountsMetadataTest]

Root Cause

Upon further investigation I found that these tests were failing after recent changes made in
this PR: [PR_LINK] ([JIRA_KEY]), which [ONE_LINE_SUMMARY].

[2–4 sentences: what the PR changed, which field is affected (IsArray / ColumnCapabilities /
IUD), and how it flips the assertion.]

Existing tests were asserting:

  assertEquals("[OLD_VALUE]", ...);

Given the updated metadata behavior, these should now be:

  assertEquals("[NEW_VALUE]", ...);

Files Updated

[FILE_NAME] — [N] assertions updated across [M] table test(s)
  (for columns where [CONDITION, e.g. other:isArray="true"])

[Repeat for each file changed.]

I have attached the patch file for your reference. After applying these changes, the test passes successfully in my local debug setup.
```

**Open-PR check result (Step 2B) — chat only:** never write a "Related Open PRs" section, "N active PRs checked", or the PR filter keywords into the Jira draft/description or the ticket file. Report that result (PRs found with id/title/author, or "none found as of <date>") to the user in chat only.

**Jira Fields:** Project=DRIVERS · Issue Type=**Maintenance** (default) or **Bug** (see below) · Summary=`<ShortName>: <what is fixed> failing since [ROOT_CAUSE_KEY]` · Component=exact Jira component of the provider · Labels=`test-fix` (+ e.g. `metadata`) · Linked Issues="is caused by" → `[ROOT_CAUSE_KEY]` · Attachment = the patch file.

**Issue type rule (decide before drafting, and say why in the draft):**
| Where the defect is | Type |
|---|---|
| The driver/platform behaves wrongly: provider source, `code/provider/core`, `code/shared`, ExecModel, RSD (verified at driver level — see below) | **Bug** |
| Only tests/recordings/assertions are outdated because of an intended change (API change, expected PR behaviour) | **Maintenance** |
**Driver-level check (required before choosing Bug):** reproduce the query/call through the driver (offline recording, or JDBC statement) and write down: the query/call, the expected result (from the recording/assertion/spec), the actual driver result, and the exact source location that causes it. If the driver's behaviour is correct and only the expectation is stale → Maintenance. If you cannot establish it either way, use Maintenance and say the driver check was inconclusive.

**Raising the ticket (never without the user's review):**
1. Save the description to a text file and the patch to `Downloads\<Provider>-fix-<date>.patch` (no patch / empty patch → no attachment; say so).
2. Show the user the full draft here: type + reason, summary, component, labels, link, description, patch name. Wait for an explicit "create".
3. Only then run the script with `-Create`. Without `-Create` it is a dry run that sends nothing:
```powershell
& 'D:\Projects\TestFailureAutomation\scripts\New-FixTicket.ps1' -Type Bug|Maintenance -Summary '<summary>' -DescriptionFile '<desc.txt>' -Component '<component>' -PatchFile '<patch>' -CausedBy '<KEY>' [-AssigneeAccountId '<id>'] -Create
```
It uses `JIRA_EMAIL` / `JIRA_API_TOKEN` (never read or print them), creates the issue, links "is caused by", and attaches the patch. NOTE: Jira may auto-assign the issue to the component's default assignee and attach Maintenance issues to a release epic; report the key, assignee and parent after creating.
4. NEVER run the script with `-Create` for a test or to check the credentials path.

## Reporting Format (every iteration)
```
Iteration N:
  Provider          : <Provider from CLAUDE.md>
  Root cause PR     : PR #NNNNN — [description]  (or "not found — fixed from source")
  Root cause ticket : DRIVERS-NNN — [summary]
  Fixed this round  : [test method names]
  Changed files     : [path — N assertions updated]
  Remaining failures: [list or "none"]
```

## Hard Constraints
- Java 1.6 compatible only — no lambdas, `var`, records, modern switch, `Map.of`, `List.of`.
- Avoid C# reserved keywords as identifiers: `object, string, params, readonly, event, lock, base, as, is, ref, in, out, new, this`.
- Allowed collections only: `Hashtable, List, ArrayList, LinkedList, HashSet, HashMap`.
- Use `Utilities` helpers for string/value ops. Use `ExceptionUtil` + `ErrorRecord` for exceptions.
- NEVER read/edit/create/delete any `changelog.md` (case-insensitive).
- Exclude `...\Drivers\Provider*J` directories unless explicitly asked.
- Do not edit generated wrapper/edition layer files.

## Stop Conditions
- **SUCCESS** — all targeted tests pass → generate Jira ticket and stop.
- **BLOCKED** — stop only for a true external blocker (missing credentials, service down). Provide: exact error lines, what was tried, minimal next action for the user.

## Discovered Patterns
> Add new patterns here. Format: `### Pattern Name` → symptom, root cause, fix before/after, affected files.

### Pattern: Offline test fails after a platform validation/metadata change (DRIVERS-63019, 2026-11)
**Symptom:** Many providers fail from the same day (JOIN, subquery, CTE, DISTINCT FROM, date GT/LT tests). Errors such as `Base URLs are different: expected athena, was glue` or `ClientRequestToken ... expected SysData but was Columns`.
**Root cause:** PR 97730 / DRIVERS-63019 made `StrictDateComparison` default true; `CDataStatement.validateCriteriaConstantTypes()` → `prepareSchemas()` issues extra metadata requests before the data query, so the recorded request sequence no longer matches.
**Wrong fix (used first, rejected by developers):** add `config(DbOptions.StrictDateComparison, false)` to `ProviderOptions.java`.
**Right fix (DRIVERS-65444 ServiceNow r26574, DRIVERS-65448 Neo4j r26601):** keep the behaviour on and update the test files — adapt the expected request order / recordings and assertions. Check with the developer/ticket first whether the opt-out is wanted for that provider; default is to update tests.
**Blast radius:** every provider whose offline recordings contain a WHERE clause on a column with metadata (the shared change affected 8+ providers on one day).

### Pattern: status="error" ≠ connection failure — always complete root-cause search
**Symptom:** All failing tests show `status="error"` with `UnknownHostException` or similar.
**Why it's wrong to stop here:** A platform-level change can throw a `SQLException` the moment a query runs — before any assertion — which also shows as `status="error"`. If only some tests error while others on the same connection pass, the cause is almost certainly a code change, not network.
**Rule:** Always complete Step 2 (full git log across all candidate paths incl. `code/execmodel/`, `code/provider/core/`, `ProviderBase/`) before concluding root cause. Treat connection-only error as root cause only after confirming no relevant platform change in the last 62 days.

### Pattern: Test adapted to regression — root cause is the earlier PR, not the fix PR
**Symptom:** A previously-passing test fails for several days. Git log for the test file shows a recent "fix test"/"adapt test"/"update assertion" commit changing `assertEquals(X)` → `assertEquals(Y)`. Test now fails again with `actual=X`.
**Chain:** PR A (regression) changes tested value X→Y → intermediate commit adapts assertion to `assertEquals(Y)` → PR B (true fix) reverts/corrects the regression, value returns to X, adapted test fails again.
**Root cause:** PR A, NOT PR B. If candidate PR merged strictly after FAILURE_DATE, apply timing guard and discard — that's PR B.
**Detect:** Run PRE-SEARCH on test file history; if most recent commit adapted an assertion, `git show` it and read what regression it adapted to — that's PR A.
**Fix:** Revert assertion to the original correct value (`assertEquals(X)`), matching behavior after PR B's fix.
**Real example (DRIVERS-57763 / ProviderYahooAds, 2026):** PR 85382 (May 21) added `hasElementMapsOutsideRepeat` guard in `JsonStream.java` → `pushOutput()` suppressed for Yahoo Ads → `executeUpdate()` returned 0 instead of 1. DRIVERS-58029 (May 26) adapted test: `assertEquals(1)`→`assertEquals(0)`. PR 85746 (May 29) reverted regression → `executeUpdate()` returns 1 again → test fails. Fix: change assertion back to `assertEquals(1)`.

### Pattern: SELECT * with GROUP BY throws after DRIVERS-38374 (merged 2026-05-20, v26)
**Root cause PR:** PR 83454 / DRIVERS-38374 — "Restore validation of correctly grouped items in the SELECT list." Activated `checkGrouped()` in `code/execmodel/SelectStatement.java`.
**What breaks:** `SELECT * FROM table GROUP BY col` — `SELECT *` expands to all columns, non-grouped columns fail validation: `SQL syntax error: column '<name>' is not in the GROUP BY clause`.
**Fix pattern:**
```java
// Before — throws after DRIVERS-38374
rs = statement.executeQuery("select * from Account group by A1 having A1='B'");
while (rs.next()) {
    if ("table:hash3".equals(rs.getString("RedisKey"))) { count++; }
}

// After — select only the GROUP BY column
rs = statement.executeQuery("select A1 from Account group by A1 having A1='B'");
while (rs.next()) {
    count++;
}
```
**Blast radius:** Any provider test using `SELECT *` with `GROUP BY` on a subset of columns. Search: `grep -rn "select \*" ProviderXxx/tests/ | grep -i "group by"`

### Pattern: Hardcoded error message in test — use the existing constant instead
**Symptom:** A test asserting a specific error message string fails because the message changed; the new message is already a named constant (e.g. `UNSUPPORTED_CRITERIA_ERROR`) somewhere in provider/platform source.
**Wrong fix:** Update the hardcoded string literal in the test.
**Right fix:** 1) search for the message text — it may already be a constant. 2) If it exists, import its namespace and reference it in the assertion instead of repeating the string. 3) If none exists, extract into a `static final` constant, reference in both source and test.
```java
// Before — brittle hardcoded string
assertEquals("Unsupported criteria in GQLQueryEvaluation", ex.getMessage());
// After — reuse the platform constant
import com.cdata.db.providers.SomeNamespace;
...
assertEquals(SomeNamespace.UNSUPPORTED_CRITERIA_ERROR, ex.getMessage());
```
**Why:** Hardcoded strings rot silently; a constant means a wording change breaks one definition, not N test files.
**Search:** `grep -rn "UNSUPPORTED\|_ERROR\|_MESSAGE" --include="*.java" ProviderXxx/`
**Reference PR:** Azure DevOps PR #93144 (ProviderGithub, 2026-08-28) — `test_Mirror_Unsupported` updated to assert via `UNSUPPORTED_CRITERIA_ERROR` constant.
