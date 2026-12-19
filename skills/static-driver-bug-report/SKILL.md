---
name: static-driver-bug-report
description: Use after a static-driver-testing run (StaticDriver_*_TestReport_*.xlsx in Downloads) to turn the failures into a bug document. Clubs identical issues together, lists other issues separately, adds executed query, result, API request/response, root cause (found in the provider source under C:\Dev\v26\drivers) and a proposed fix, in the style of DRIVERS-63320 / DRIVERS-64264. Writes a .docx plus one patch per bug to Downloads.
---

# Static driver bug report (sub-skill of static-driver-testing)

Produces ONE Word document in `%USERPROFILE%\Downloads` containing every bug from the latest test report:
- **A. Identical issues** — failures with the same behaviour/root cause are clubbed into a single bug that lists every affected object/column/query.
- **B. Individual issues** — everything else, one bug each.
Each bug follows the team's ticket layout so it can be pasted into Jira.

## Inputs
Nothing required: it uses the newest `StaticDriver_*_TestReport_*.xlsx` in Downloads (or a path the user gives). For API response evidence and for re-checks it needs the connection string and driver JAR — ask for them only if a bug needs them.

## Steps

### 1. Extract and club
```powershell
python -I "$HOME/.claude/skills/static-driver-bug-report/scripts/extract_failures.py"
```
Writes `%TEMP%\static_bug_groups.json` and prints groups `G01..`. A group = same kind (error / wrong-result / integrity / pushdown) + same category + same operator + same message after normalising literals, numbers and object names. Read the JSON.
- Pushdown groups (Pass rows whose filter ran client-side) are **low-severity observations**, one group per table (club the columns); keep them last.
- Review the auto-groups: **merge groups that share one root cause and split groups that do not**. Group only after you know the cause, not by message alone.

### 2. Gather evidence per bug
- Query, result/error text, expected vs actual rows and the captured API request are already in the JSON.
- When the **response** is needed (e.g. error text the driver did not surface, wrong rows), run the single query:
```powershell
powershell -File "$HOME/.claude/skills/static-driver-bug-report/scripts/probe-query.ps1" -ConnectionString "<conn>" -DriverJar "<jar>" -Sql "<one read-only SELECT>"
```
It prints rows or the full error plus the masked request and response from the driver log (Verbosity=5). Never include credentials, tokens or secrets in the document. Read-only SELECTs only.
- For "driver returned only an error code" bugs, the response body holds the server's real message — quote it. That message is the *expected* error.

### 3. Find the root cause in the provider source
Codebase: `C:\Dev\v26\drivers`.
- Provider folder = `Provider<Product>` (also check `Provider<Product>J`); product comes from the report Summary / driver class `cdata.jdbc.<product>`. Search **only inside that provider** (`src`, the `.rsd` files in the provider's scripts/db folder, `tests`).
- If the cause sits in shared/core code, read it only as far as needed from the provider's call site, and describe the **provider-level change** (hook, option, registration, RSD attribute) that fixes it. Do not go browsing the other ~590 providers.
- Typical causes to check first:
  - Error text not surfaced → error parser / response-message mapping in the provider's utils class.
  - Wrong rows, 0 rows or silent client-side filter → RSD `other:supportedoperators`/`filterable` vs the provider's query-evaluation / slicing / pushdown registration; operators declared in the RSD that the evaluation code does not implement.
  - Wrong type/value mapping → RSD `xs:type` vs the value the API returns; formatting/conversion code.
  - Duplicate records/columns → RSD column declared twice; paging/cursor overlap.
- Cite file path and method/class for each cause. If you cannot find it, say what you checked and mark the cause "not confirmed" — never guess.
- The fix is applied and verified in step 5 (the user has authorised local edits). Record each fix as file + change + code snippet.

### 4. Apply the fix locally
Edit the provider source in `C:\Dev\v26\drivers\Provider<Product>` with the smallest change that removes the root cause (follow the surrounding code style; match `.github/copilot-instructions.md` if the repo has it). Rules:
- Edit only files of that provider (RSD / source / helper it owns). Never touch other providers or core; if core must change, stop and tell the user.
- One bug = one focused change; keep a list of changed files per bug.
- Do **not** commit, push, branch or reset. Fix the bugs **one at a time** and save **one patch file per bug**: `Downloads\<Provider>_BUG-01.patch`, `..._BUG-02.patch`, ... (ids match the document). A clubbed bug gets one patch.
- Exact per-bug patch without committing (works even when two bugs edit the same file) — snapshot the provider tree before and after each fix using a throw-away index:
```
$repo = "C:\Dev\v26\drivers"
$env:GIT_INDEX_FILE = "$env:TEMP\bugidx"; Remove-Item $env:GIT_INDEX_FILE -ErrorAction SilentlyContinue
git -C $repo read-tree HEAD
git -C $repo add -A -- Provider<Product>                 # snapshot (before)
$before = git -C $repo write-tree
#   ... edit files for BUG-01 ...
git -C $repo add -A -- Provider<Product>
$after = git -C $repo write-tree
git -C $repo diff $before $after > "$HOME\Downloads\<Provider>_BUG-01.patch"
#   next bug: $before = $after, edit, add -A, write-tree, diff ...
Remove-Item Env:GIT_INDEX_FILE
```
  (The real index and working tree are untouched; only unreferenced tree objects are created.) Also save `<Provider>_all_fixes.patch` = diff from the first `$before` to the last `$after`. Check each patch is non-empty and applies with `git apply --check`.
- Record each patch file name in the bug's `"patch"` field.

### 5. Build the jar and verify locally
Use the `build` skill (JDBC target only):
```
cd C:\Dev\v26\drivers\Release
make data prod=ProviderBase
make data prod=Provider<Product>
cd Provider<Product>
make urls
make _jdbc
cd jdbc
make run_tests -D UNIT_TEST_PATTERN=<relevant tests>
```
Find the built `cdata.jdbc.<product>.jar` under `Release\Provider<Product>\jdbc` (newest file). Then confirm each fix against the **same queries that failed**:
- Re-run the failing queries with `probe-query.ps1` and the **new jar** (same connection string) and compare result, error text and request with the original evidence.
- Re-run the whole suite for the touched objects: `run-static-test.ps1 ... -DriverJar <new jar> -Tables A,B` and compare Fail counts with the original report. A fix must not turn passing rows into failures.
- Set `"verified"` on the bug to `yes` (failing queries now correct and no regressions), `partial` or `no` (say why), or `not attempted`. If a fix does not work, revise it and repeat; do not report it as verified.
- Report the before/after results to the user in chat. Do not add a "Tested with the fix" table to the document.
If the build or tests cannot run (missing tool, long-running make, no network), say exactly what was skipped.

### 6. Write the bugs JSON and build the document
Write `%TEMP%\bugs.json` (schema in the header of `scripts/build_bug_doc.py`), then:
```powershell
python -I "$HOME/.claude/skills/static-driver-bug-report/scripts/build_bug_doc.py" "$env:TEMP\bugs.json"
```
Output: `Downloads\<Provider>_Bugs_<timestamp>.docx`. Open it back and sanity-check the counts; tell the user the doc path, the patch path and the verification result per bug.

## Bug layout (from DRIVERS-63320 and DRIVERS-64264)
- **Title:** `<Provider>: <what is wrong, with the object/operator>.` e.g. `Marketo: Activities WHERE ListId IN (...) returns 0 rows when combined with an ActivityDate filter.`
- **Intro:** one or two sentences — found during QA of the `<Provider>` static driver with the automated filter test.
- **Environment** (only what matters: data volume, setup facts).
- **Executed Query 1..n** — SQL, then **Result** (rows/time/error text) and, where useful, **Expected**. Put the working variant first when contrasting (`=` works, `IN` fails).
- **Expected result / Actual result.**
- **API request and response** — only if it proves the point (e.g. the server returns `Could not find Business View: X` but the driver shows only `HTTP protocol error. 400 Bad Request`; or the request lacks the filter parameter so filtering was local).
- **Not affected** — comparable objects/queries that behave correctly (shows the scope).
- **Root cause** — bullets with file/class/method.
- **Proposed fix** — file + code.
- Do **not** write a "Tested with the fix" section (verification results go in chat; the overview table only shows a `Fix verified` column).
- Last line: `Checked with build: <driver version from the report>`.

## Clubbing rules
Club into one bug when objects/columns/queries share (a) the same symptom and (b) the same root cause — e.g. "negative enum test returns only HTTP status" across many tables, or "`IN` not pushed down" across several columns. Keep the clubbed bug's **affected list complete** (every table.column + operator), but show 1–3 representative queries with full evidence. Different root causes stay separate even when the symptom looks alike.
Severity order: wrong results / errors on valid queries > wrong error message > integrity (duplicates, mapping) > pushdown observations.
