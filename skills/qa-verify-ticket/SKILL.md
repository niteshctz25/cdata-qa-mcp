---
name: qa-verify-ticket
description: Read-only QA verification of a DRIVERS Jira ticket. Given a ticket key or URL, reads the ticket, comments, linked tickets, QA sub-task and every PR (via local git and az repos), lists the providers and wrappers to test, builds the full scenario matrix, runs read-only JDBC tests on the user's installed jars, saves the test cases and logs to D:\LogFile\<KEY>, and drafts a short QA comment in chat only. Use when the user says "test this ticket as QA", "verify DRIVERS-NNNNN", or pastes a DRIVERS link for QA. Never writes to Jira.
---

# QA verify a DRIVERS ticket (read-only)

Arg: `<DRIVERS-key or URL>`. Optional: jar paths and connection strings the user pastes in chat.

## Hard rules
- Read-only on Jira, Azure DevOps and git. Allowed: `getJiraIssue`, `listJiraIssueComments`, `searchJiraIssuesUsingJql`, `executeRead`, `az repos pr show/list`, `git log/show/grep`. Never call create/edit/comment/transition Jira tools. Never post, transition or watch. The QA comment is drafted in chat only.
- Do not run any `az` command that writes (no `pr create/update/set-vote`). Do not push, commit or checkout in `C:\Dev\v26\drivers`; use `git show HEAD:<path>` / `git grep HEAD`.
- Credentials the user pastes (connection strings, tokens) go only to files in the scratchpad dir for the run. Never put them in this skill, memory, Jira text or the final comment.
- Test against the user's INSTALLED jars (`C:\Program Files\CData\CData JDBC Driver for <X> 2026\lib\`). Do not rebuild unless asked.
- SELECT-only by default. Run INSERT/UPDATE/DELETE/DDL only if the user approves, only on a throwaway object you create yourself, only on a test account, and clean it up and confirm it is gone. Never write to shared production-like sites (e.g. the shared Jira site); if a permission check blocks a write, report it as NOT TESTED, do not work around it.
- Force `-Duser.timezone=America/New_York` for date-sensitive Java runs (user's Windows is on IST).
- Fix tests before code. Debug live. Never claim a build version without reading it (class names inside jar: `unzip -l <jar> | grep -o "XcoreX<name>X[0-9X]*" | sort -u`).

## Step 1: Gather (all read-only, run in parallel)
1. `getJiraIssue` (view `full`, large: it saves to a file, so parse with `python -I` and `sys.stdout.reconfigure(encoding='utf-8')`). Pull: summary, description, components, status, QA fields, issuelinks, subtasks (QA Test Plan sub-task).
2. `listJiraIssueComments` (all pages). Treat each developer/QA comment as a requirement or a regression the fix had to address. Note the follow-up PR numbers each comment names.
3. Linked and related tickets: `searchJiraIssuesUsingJql` `key in (...)` with summary, status, description. These often show provider side effects (tests that had to change, providers that needed a follow-up).
4. PRs: `az repos pr show --id N --organization https://dev.azure.com/cdatasoftware` for each PR number found in comments. Also list by source branch: `az repos pr list --organization https://dev.azure.com/cdatasoftware --project drivers --repository drivers --status all --source-branch <KEY>`.
5. Code: in `C:\Dev\v26\drivers` run `git log --oneline --all --grep="<KEY>"`, then `git show --first-parent -m --stat <merge>` per merged PR. Read the final code with `git show HEAD:<file>`, and the dev's own tests (list test names with `git grep -n "void test" HEAD -- <TestFile>`). Find affected providers with `git grep -ln "<interface or class changed>" HEAD`.
6. Past sessions: `search_session_transcripts` for similar tickets to reuse the harness approach.
7. Docs and property definitions (do this BEFORE calling any behaviour a bug or asking "is this intended?"): find the connection property / feature in the provider help source (`git grep -n "<PropertyName>" HEAD -- "*Provider<X>*"`, `.rsb`/help/`<desc>` and `<rem>` blocks in the provider's property definition files, the provider's docs folder) and in the ticket that introduced it (`git log -S"<PropertyName>" --oneline`, then read that DRIVERS ticket). A documented restriction (for example "used in all cases except Relational") is intended behaviour: do not raise it as a gap or question, mention at most as a note.
   - Driver doc location (read it first, every ticket): the installed help `C:\Program Files\CData\CData JDBC Driver for <X> 2026\help\help.htm` (strip tags with `python -I`, search the object, column and property names) and its source `.ent` files in `C:\Dev\v26\drivers\Provider<X>\help\source\<X>Specific\` (`git show HEAD:<file>`; `git show <merge> -- "*.ent"` for the ticket's own doc change). For a doc-only ticket (for example DRIVERS-66441: Google Analytics `StartDate`/`EndDate` support only `=`, base views default to the past month), the doc IS the fix: test each documented sentence and example, and mark behaviour the doc states (operator not supported on `StartDate`/`EndDate`, `Date` only on predefined report views) as PASS (by design), never WARN and never a question to the developer. Check the doc text really reached the installed help.htm.
8. Run the "Deep analysis and research phase" below (root cause, history, similar tickets, API docs, raw baseline, data inventory) before building any matrix.

## Full-coverage rule (MANDATORY for every ticket; lesson from DRIVERS-63625)
Test EVERYTHING the ticket and its PRs touch, in one pass, before drafting any comment. Never stop at the headline query. Do not wait to be asked, and never answer "have you tested every edge case?" with a gap list: the gaps must already be closed.
- Build a coverage checklist from the PR diff (every changed file: RSD/RSB, `.ent` help text, `.prp`, tests, fixtures) and the description. Each changed attribute, path, operator, property and doc sentence gets at least one row.
- READ: every column of the changed object compared with the raw API response (`curl`/Python with the token from the scratchpad conn file, never echoed), per row, count mismatches; the dev's own test asserts replayed live; unknown / malformed / uppercase / padded / empty / NULL values; nonexistent parent; id from another parent; multi-parent `IN`; `SELECT` of specific columns vs `*`; filter order swapped; prepared statement with `?`; `LIMIT`/`ORDER BY`; both `SupportEnhancedSQL` values; infoscripts copy vs installed `db\` copy.
- CRUD on the changed object (even when the PR only touches read): a path shared with INSERT/UPDATE/DELETE (for example `deletePath`, `createPath`, the same `{id}` URL) must be exercised. On a TEST account with a throwaway row you create yourself: INSERT (all writable columns, NULL, missing required column), SELECT it back (8 s wait), UPDATE every writable column (value, NULL, with another column), DELETE by full key / by key only / by `IN` / by non-id column, DELETE of a nonexistent id, then confirm it is gone. Record affected rows and the request order from the trace. If the account cannot be written to, list the rows as NOT TESTED with the reason; never skip silently. Ask the user for approval once, up front, naming the throwaway rows, and clean up.
- Other wrappers (ADO.NET, ODBC) and the infoscripts copy: test or list as NOT TESTED with the reason.
- Docs: check every sentence the PR adds to the help text against measured behaviour.
- SupportEnhancedSQL (and any other hidden toggle): test `SupportEnhancedSQL=false` ONLY if the property is listed as a connection property in the installed help (`help\help.htm` of the user's install, search `grep -i "SupportEnhancedSQL" help.htm`; a capability-table cell such as SUPPORTSENHANCEDSQL does not count) or in the connection UI. If it is not exposed, run the default only, do not add a `=false` sheet, row or table column, and do not mention it in the comment. Check this once per provider at the start (lesson from DRIVERS-63625: PingOne does not expose it).
- API-originated behaviour is expected, not a question: when the API itself rejects an input or is case-sensitive about it (verify with a raw API call: for example DRIVERS-63625, single-record endpoint answers 404 for an uppercase group UUID while the list endpoint accepts it), mark the row `<result> from API (expected)`, do not use WARN, and do not put an Observation or question to the developer in the comment. Always confirm with the raw call first; if the driver changes the input or hides the API error, that is driver behaviour and is reported.
- Only after the checklist is fully run (or each gap named NOT TESTED with a reason) draft the comment.
- A 4xx the API itself returns for malformed input and the driver passes on is expected: mark it "ERROR <code> from API (expected)", not WARN, and do not ask the developer about it.

## Additional scope: documented views (every ticket)
After the ticket's own matrix, also check the views documented in the installed `help\help.htm` (`#pg_restallviews` in the SharePoint REST help; the equivalent Views section for other drivers). These are the static objects backed by RSD files.
- For each documented view of a provider under test: `SELECT`, `WHERE` on its columns (including `IS NULL`, `<>`, `IN`) and `ORDER BY`, compared with the unfiltered rows. Read-only.
- Run slow views one at a time in the background. Name every view that was not run as NOT TESTED, with the reason.
- This is an addition to the ticket scope, and overrides the "only the tables and columns the ticket names" rule for these read-only checks.
- A failure not caused by the fix is WARN: list it in the sheet and chat, not in the QA comment.
- Lesson: a SharePoint sanity dropped the `Lists` view and missed DRIVERS-68131 (`TableName` in WHERE / ORDER BY).

## Deep analysis and research phase (MANDATORY, before the matrix; added after the request for exhaustive edge-case coverage)
Do this for every ticket, in addition to the Full-coverage rule. Output: a short "Research notes + edge-case register" saved to `D:\LogFile\<KEY>\research.md` (first sheet of the workbook gets the same list as `Edge-case register`: id, edge case, source of the idea, query/call, expected, result). Scope still follows the ticket's own tables/columns/properties; edge cases go deep on those, not wide onto other objects.

### A. Research (collect evidence for what "correct" means)
1. Root cause: read the ticket description, every comment and the PR diff, then name the exact code path changed (class, method, branch, condition). List every OTHER caller/branch of that code (`git grep -n "<method>" HEAD`) and every provider sharing it: each is a regression candidate.
2. Introduction history: `git log -S"<symbol>" --oneline` and `git log -L` on the changed lines; read the ticket that introduced the behaviour and earlier fixes in the same area (`git log --oneline -- <file>` last 20). Past regressions in the same code become mandatory rows.
3. Similar tickets: `searchJiraIssuesUsingJql` text search on the symptom words, component and provider (read-only), plus `search_session_transcripts`. Reuse their failing cases; note what they missed.
4. Source API / DB / protocol docs for the object: endpoint, parameters, types, limits, pagination, rate limits, case rules, nullability, max lengths, enum values, deprecated fields (use WebSearch/browser only for public docs, never paste credentials or user data into a search). Record the doc URL and the sentence each expected result relies on.
5. Provider help, `.rsd`/`.rsb`/`.prp`/`.ent` text, and installed `help.htm` for every property involved: defaults, allowed values, interactions, "except when" clauses (Step 1.7 rule: documented = intended).
6. Raw baseline: call the API/DB directly (curl/Python/SQL, token from the scratchpad conn file, never echoed) for each object and keep the raw response, so every driver result is compared to ground truth, not to the old build.
7. Test data inventory: unfiltered SELECT of the ticket's objects first; note distinct values, NULLs, empty strings, longest/shortest values, special characters, duplicates, row counts, so every filter value used actually exists and every expected count is known.

### B. Edge-case catalogue (go through ALL categories, mark each row run / N/A with reason / NOT TESTED with reason)
- Values: NULL, empty string, whitespace-only, leading/trailing spaces, very long (at/over documented max), unicode/emoji/accents, RTL text, quotes `'` `"`, backslash, `%` `_` (LIKE wildcards), `;` `--` `/* */` (injection-looking text, as plain data), newline/tab, SQL keywords as values, case variants (upper/lower/mixed), numeric strings vs numbers, leading zeros, negative, zero, max/min of the type, overflow, decimals/scale/precision (38 digits), scientific notation, NaN/Infinity, boolean forms (true/false/1/0/'true'), UUID with/without braces/uppercase, URL-encoded values.
- Dates/time: date only, datetime, with offset `Z`/`+05:30`, DST transitions, leap day, epoch 0, year 1/9999, far future/past, null date, string date in wrong format, both `America/New_York` and IST runs when the ticket is date-sensitive.
- Cardinality: 0 rows, 1 row, exactly one page, page boundary +/-1, many pages, more than the API max page size, `IN` with 1 / 2 / 100+ / 1000+ values, duplicate IN values, IN with NULL, IN with mixed types, very long WHERE, row counts equal to API total.
- Structure: parent missing, parent from another account, orphan child, id from another parent, deleted/archived rows, read-only columns, required columns missing, unknown column, wrong-case column/table name, quoted/bracketed identifiers, reserved words, aliases, `SELECT *` vs listed columns vs duplicated column, column order swapped, `SELECT COUNT(*)`, `DISTINCT`, subquery, JOIN with the object, self-join, UNION, CASE, functions (UPPER/LOWER/SUBSTRING/COALESCE/CAST) on the filtered column.
- Execution mode: Statement vs PreparedStatement (`?` params, set to NULL, reuse with new values, batch), re-execute same statement, close then reuse (expect clean error), cancel/timeout, fetch size 0/1/large, `setMaxRows`, `ResultSet` scroll/forward-only, `getObject` vs typed getters, metadata (`getColumns`, `getTables`, type, size, nullable, PK) matches RSD, `getProcedures`/parameters, stored procedure with missing/extra/NULL params.
- Connection/config: every property the ticket mentions with default / true / false / each enum value / invalid value / empty / unset, interactions with neighbouring properties (Step "Every PR test and every property"), `Other=` overrides, `UseConnectionPooling`, `Pagesize`, `MaxRows`, `Timeout`, `Verbosity`, proxy/SSL off when applicable, expired or wrong token (clean error, no secret in log), JVM heap small/large only when the ticket is about memory.
- Concurrency/repeat: same query 3x (stable counts), parallel threads, open/close loops, re-run after 8 s (eventual consistency), cached vs fresh.
- Negative/security: malformed input, wrong type, SQL injection strings as values (must be treated as data or rejected, never executed), unsupported operator/function (clean "not supported" error, no stack trace/ClassCast/NPE), error message names the real cause and contains no token.
- Cross-wrapper and build parity: JDBC vs ADO.NET vs ODBC where installed, infoscripts copy vs installed `db\` copy, old vs new build (bucket every difference: caused by fix / already broken / by design), other platforms' help/docs.
- Docs/UI: every sentence the PR adds to help/`.ent`/`.prp` checked against measured behaviour; property default shown in help equals the real default.

### C. Method (so the result is trustworthy)
1. Equivalence + boundary: for each input dimension pick one value per class plus both boundaries; pairwise-combine dimensions that interact (operator x type x property x wrapper) instead of testing them only alone.
2. Oracle for every row: raw API/DB result, a known count, or a documented rule. A row with no oracle is INFO, not PASS.
3. Metamorphic checks (no oracle needed): `A AND B` count = `B AND A`; `col = x` + `col <> x` + `col IS NULL` = total; `IN (a,b)` = `= a OR = b`; `NOT IN` = total - `IN` (NULL aware); `BETWEEN a AND b` = `>= a AND <= b`; `LIMIT n` is a prefix of the unlimited result; `SELECT cols` rows = `SELECT *` rows; prepared = plain; run 2 = run 1.
4. Negative controls: for each fix, at least one input that must NOT trigger the new path and must behave as before (compare old and new).
5. Trace-level proof: with `Verbosity=2+` check the HTTP request/SQL actually pushed (filter pushed vs client-side, page count, ORDER BY) for each distinct shape, not only the row count.
6. Mutation thinking: for each changed condition ask "what if it were `<` vs `<=`, `&&` vs `||`, null not checked, empty list, first/last element", and add a row that would catch it.
7. Re-run every FAIL/WARN twice, and every network error once, before reporting; keep the flaky ones labelled.
8. Coverage audit before drafting: tick every changed line/branch of the PR diff against a row; list unreachable branches as NOT TESTED with the reason (and use fault injection if safe, see Core section). Never write "all edge cases covered" unless the register shows every category run or justified N/A.

### D. Reporting the depth
- Workbook: `Edge-case register` sheet plus the normal per-driver sheets; chat gets only counts per category (run / pass / warn / fail / not tested) and the failures.
- Comment stays within the Step 5 templates (short mode unless asked); depth lives in the workbook and logs, not in the comment.
- Findings not caused by the fix go to the WARN list in chat with a bucket and a separate-ticket proposal.

## Step 2: Decide the providers
Build a table: provider, why it matters (mechanism: implements the changed interface, or a comment/linked ticket names it), installed jar and build, connection available (yes/need from user), risk. Always include: (a) API-based drivers touched by comments, (b) one real-DB provider per mechanism, (c) one NEGATIVE CONTROL that should be unaffected, (d) both wrappers where the ticket touches core (JDBC and ADO.NET). Say which are not installed.

## Step 3: Scenario matrix
Start from the Edge-case register of the Deep analysis phase: every register row that is run becomes a matrix row (or is already one); nothing is dropped silently.
For each requirement/comment/PR produce rows: id, what, exact query or call, expected, wrapper (JDBC/ADO), providers. Cover: happy path, each reported bug from the description, each regression raised in comments, each follow-up PR, boundaries (empty, null, unknown count -1, zero), error paths, re-execute, close, prepared vs plain, stored procedure / output params, and cross-wrapper parity. Mark which rows need write access (needs user approval).

### Every PR test and every property (any ticket)
Before building the matrix, list each test the PRs added (`git grep -n "void test" HEAD -- <TestFiles>`, plus the PR's `OfflineTests`/unit tests) and EVERY property the PRs add, change or mention (read the `.prp` files in the PR, the PR description, and neighbouring properties the code reads, for example `IgnoreTypes`, `TypeDetectionScheme`, `RowScanDepth`). Make one scenario row per dev test and per property value (default, true, false, each documented interaction and limit: boundaries such as 38 digits, scale, NULL ordering, scientific notation, keys, ignored types, detection off). Hidden properties still count. Run the matrix on old and new builds, and say in the sheet which dev test each row mirrors.

### SQL-92 compliance (for any ticket that touches query, filter or WHERE handling)
MANDATORY coverage rule (lesson from DRIVERS-65913, where only =, <>, IN, NOT, IS NULL, AND, OR were run on one column and the worklog said "all operators"): generate the matrix as column x operator for EVERY column the ticket names, with every operator in the list below (=, <>, !=, <, <=, >, >=, IN, NOT IN, NOT (IN), BETWEEN, NOT BETWEEN, LIKE, NOT LIKE, IS NULL, IS NOT NULL, OR, AND, NOT, plus pairs of ticket columns together), on old and new builds, and with each setting that changes WHERE handling and is exposed in the provider's help/UI (SupportEnhancedSQL=true and false only when exposed, see Full-coverage rule). Do not use the words "all operators" / "every operator" in the worklog or comment until that full matrix has run; before that, list exactly which operators were run. For mirror/pseudo columns keep only the restricted set below. Record each query's pushed request, so unsupported operators are shown to stay client-side.
Write the test queries as standard SQL-92 and cover every SQL-92 predicate and operator on the changed object, not only the one in the ticket:
- Comparison: `=`, `<>` (and `!=`), `<`, `<=`, `>`, `>=`.
- `IN` / `NOT IN` (single value, several values, duplicates, no match, NULL entry, empty string, mixed with other columns), `NOT (... IN ...)`.
- `BETWEEN` / `NOT BETWEEN`, `LIKE` / `NOT LIKE` (`'x%'`, `'%x'`, `'%x%'`, no wildcard), `IS NULL` / `IS NOT NULL`.
- `AND`, `OR`, `NOT`, parentheses, and mixes of column kinds (for example dimension with metric, string with numeric, date).
- Mirror columns (RSD `mirror` tag) and pseudocolumns (RSD `<input>` tag instead of `<attr>`): test ONLY `=`, `IN` and `OR` on the same column (`col = 1`, `col IN (1,2)`, `col = 1 OR col = 2`). Skip every other operator in the list above for these columns, and never combine them with other columns. Check the RSD for the tag before choosing the operators. Pseudocolumns are not returned by `SELECT *`: to list them in the result add `Pseudocolumn=*=*` to the connection string (record it in the `Property used` column).
- Scope: test and report only the tables and columns the ticket names. Do not add other columns, aggregate queries or negative-control tables to the sheet unless the user asks (this overrides the "negative control" line in Step 2 for ticket-scoped work).
- Do NOT write or run ORDER BY (or LIMIT/OFFSET) cases combined with an equality filter on a unique/primary key (`WHERE Id = 9 ORDER BY ...`): it returns at most one row, so the sort tests nothing. `IN (...)` lists, ranges and unfiltered queries on the key are fine. Remove such rows from the suite and the workbook.
- Every column data type the object has (string, integer, decimal, date/time, boolean), with a literal in the type's own format and in the format the driver displays.
- `ORDER BY`, `LIMIT`/`TOP`, `COUNT/SUM/MIN/MAX/AVG` and `GROUP BY` when the ticket touches pushdown.
Run each query with every EXPOSED setting that changes how WHERE is handled (for example `SupportEnhancedSQL=false` and `true`, only when listed in the provider's help or UI) and compare the row count with an unfiltered baseline and, where possible, with a known value. Check the same query on the old build too, so each failure can be put in one bucket: caused by the fix (new or changed behaviour), already broken on the old build (separate bug), or by design (confirmed in docs/source). Use filter values that exist in the data (check with an unfiltered query first) so a 0-row result can be trusted.

### Data mapping check (any ticket that adds, renames or flattens columns)
Confirm each new column maps to the right source field, not only that it exists and filters work:
- Read the column to source mapping from the final code (`git show HEAD:<rsd>`: each column's `other:internalname` / path) and check the names against the API field names.
- Read path: for every row, compare each flattened column with the matching field of the aggregate/JSON column (or the raw API response) and count mismatches. Cover NULL vs empty, numbers and special characters. Use values that differ per column so a swapped mapping shows (for example a street number must not land in the postal code).
- Write path (test account, approved, throwaway row): INSERT a distinct value in every writable new column, read the row back and check each value lands in its own column and in the right API field (check the request body in the trace log). Do the same for UPDATE, including the documented side effects (for example omitted columns cleared).
- Read-only columns: INSERT and UPDATE must error with the read-only message.
- Record the result in the sheet as its own rows (one per table) and in the worklog.
Known result on Pipedrive 26.0.9839 (DRIVERS-65607): Activities Location* and Organizations Address* flattened columns match the aggregate JSON on all 20 rows with data per table (220 field checks each, 0 mismatches), RSD paths are location/<field> and address/<field>.

### New objects added by the ticket (new tables, views, stored procedures)
When the PRs add RSD/RSB files (find them with `git show --first-parent -m --stat <merge>` and `git diff --name-only <base>..<merge> -- "*.rsd" "*.rsb"`), treat each new object as a fresh static-driver target and run the same operations as the `static-driver-testing` skill, scoped to ONLY the new objects (this overrides "no extra tables" for them):
- Resolve the schema folder from `Schema=` and the NEW jar's `db\` (see that skill, section 0); confirm the new RSD files are really in the installed build (`unzip -l` / the db folder) and name any that are missing. The old build is expected to say the object does not exist: record that as the OLD result.
- Run `run-suite.ps1 -Types select,proc,props -Tables <new tables> -Procs <new procs>` (read-only by default). That covers: filterable/key columns with every operator, near-miss negatives, key AND rules, mirror/pseudo columns, server vs client-side filtering and query slicing, 404 handling, enums, OR/AND, subquery, aggregates, JOINs, integrity and data-mapping checks, and stored-procedure positive/negative/RSB-vs-doc checks.
- Also compare each new RSD against the API docs for its endpoint (endpoint, parameters, types, filters) as in section 7 of that skill, plus the data-mapping check above.
- INSERT/UPDATE/DELETE on new writable objects (`-Types cud`, limited INSERT/UPDATE/DELETE + BatchSize + NULL cases): only with the user's explicit approval for the named TEST account, throwaway rows, cleanup confirmed; otherwise list them as NOT TESTED.
- The consolidated workbook (CRUD Operations / Stored Procedures / Authentication / Driver-Specific Properties) is saved to `D:\LogFile\<KEY>\` next to `<KEY>_TestCases.xlsx`; summarise it in the comment as one line ("new objects X, Y tested with the static-driver suite, results in the attached sheet"). WARN/FAIL wording follows the rules below: FAIL only when caused by the new object's own definition.

### DELETE / UPDATE affected-rows check (write tickets, test account only)
For the DELETE section of the report and comment, use only these shapes, and record the affected-rows count the driver returns against the rows that were really removed (verify with a SELECT after an 8 second wait, because reads right after a write can be stale):
- Key column only, matching several rows, e.g. `DELETE FROM TeamMembers WHERE TeamId = 534954293;`
- Key column with `IN`, e.g. `DELETE FROM TeamMembers WHERE TeamId IN (534954293, 534955566);`
- Full key, e.g. `DELETE FROM TeamMembers WHERE TeamId = 534955566 AND UserId = 105680447;`
- ONE query on a non-id column, e.g. `DELETE FROM TeamMembers WHERE Type = 'EXTRA';`. Run it with `Logfile=...;Verbosity=5` and show the request order: first GET requests list the rows, then one DELETE per id found. Report only the URLs and any JSON/XML body.
For tables that can be deleted by id (e.g. Teams) also run these four, which target ids that do not exist or are already deleted, so no real row is touched:
- `DELETE FROM Teams WHERE Id = 999999999;`
- `DELETE FROM Teams WHERE Name = 'does-not-exist';`
- `DELETE FROM Teams WHERE Id = <id of an already deleted team>;`
- `DELETE FROM Teams WHERE Id IN (<id of an already deleted team>, 999999999);`
Known result on HubSpot 26.0.9830: the Id equality queries send `DELETE .../settings/teams/2026-09/<id>` straight away (no GET), HubSpot answers `204 No Content` even for ids that do not exist, and the driver shows -1 affected (FAIL, since nothing was deleted). The Name query sends one GET of the teams list, no DELETE, and shows 0 (Pass). The `IN` query sends one DELETE per id and shows 0 (observation, not FAIL: the count cannot be checked because the API answers 204 either way).
Mark a case FAIL when rows were deleted but the driver reports 0 affected (multi-row) or -1 (full key). Known result on HubSpot 26.0.9830 (DRIVERS-63127): the first two show 0 affected, the full-key query shows -1, and the non-id query shows 0 even though both rows were deleted. Put these in the comment as one row each with the evidence, and no other DELETE variants unless the user asks.

## Step 4: Run (read-only)
- Write a single-file Java runner in the scratchpad and launch with `java -Duser.timezone=America/New_York -cp "<jar>" Runner.java "<conn>" ...` (no compile step). Print `SQL: ...`, result, rows, exception text per case; write to `.out` files, then compare old-jar vs new-jar with `paste`/`diff` when the user provides both builds.
- Run long suites in the background with a timeout (<= 580 s) and read the output file after.
- Record per case: PASS (new behaviour correct and valid queries unchanged) / FAIL (bug still reproduces, name the evidence) / NOT TESTED (say why).
- If OAuth expired or a token is rejected, stop and ask the user for fresh credentials; do not retry in a loop.
- Save everything for the ticket in `D:\LogFile\<KEY>\`: test data (`testfiles\`), the runner and query files, `logs\` (one log per old/new run; if a run's console output was not saved to a file, copy it into a log file), and the workbook `<KEY>_TestCases.xlsx`.
- Logs are ALWAYS delivered as `.txt`: after the runs copy every trace log and run output into `D:\LogFile\<KEY>\logs\txt\*.txt` (`.log`/`.out` renamed to `.txt`), add small `SUMMARY_old_<build>.txt` / `SUMMARY_new_<build>.txt` with only the key evidence lines (for TLS tickets: `grep -o "requested protocols \[[^]]*\]\|Selected TLS Version: [A-Za-z0-9.]*" <trace> | sort | uniq -c`), and tell the user the `logs\txt` path in the final answer, with the file names to use for screenshots.
- Run every old and new suite with `Logfile=<scratch>\<driver>_<set>_<old|new>.trace.log;Verbosity=2` appended to the connection string and keep those trace logs in `D:\LogFile\<KEY>\logs\trace\`. For each query take the LAST `[EXEC|Normlz] Normalized query:` line before its `[EXEC|Parsed] Executing query:` line: that is the top-level normalised query the driver ran. Put it in the sheet as `old_log` / `new_log`. If the ticket changes how queries are rewritten or pushed down, also quote the HTTP request or ORDER BY/LIMIT seen in the log.
- Build the workbook with `make_testcases_xlsx.py` (in this skill folder): ONE sheet per driver, plain flat table, no section rows, columns `#`, `Query`, `Property used`, `JVM heap`, `Old <build>`, `Old log`, `New <build>`, `New log` (each log column directly beside its result; the log columns are dropped when no row has a log). Use the real query for that driver (real table name, real positions). Leave `Property used` and `JVM heap` blank on rows not run with them. List only what was really executed on that driver: if a property (for example `RowSetBuffer=Disk` / `Memory`) or heap size (4 GB / 12 GB) was run on one driver only, either run it on the others too or leave those rows out. Never imply a test ran when it did not. A negative test (for example an out-of-range position that must error on both builds) gets "<error> (expected)" in both result columns, not PASS. A run that fails on both builds for an environment reason (out of memory) is written as that result, not PASS. Colour the result cells: PASS green, FAIL red, anything else (WARN, INFO, OBSERVATION, By design, NOT TESTED, expected error) yellow; the script does this from the text prefix, so start each result with PASS / FAIL / WARN. When API calls matter (pushdown, ORDER BY, filters) capture the API request of the NEW build for each row (from the trace log, Verbosity=2+): URL and request body only, never headers, token stripped, no response; put it in an `api` value for the `API Request (URL + body)` column (`METHOD url` then the body on the next line, body omitted for GET). A test run that mixes settings (for example `SupportEnhancedSQL` default vs `false`) may use one sheet per setting with a Status column instead of old/new. Re-run any case that failed with a network error (`UnknownHostException`) before reporting; do not report it as a failure.
- When asked for logs of failures, write one file per setting with only the failed queries, each preceded by a line with the case and the expected result.

## Step 5: Report (chat only)
Give: ticket understanding in 5 lines, provider table, PR list with what each changed, risks, what is NOT testable and why. Do not paste the long scenario table in chat or in the comment: it lives in the workbook (Step 4). Then the QA comment, kept short:
- Greeting to the developer (`Hi @Dev, thank you for the fix.`).
- One paragraph: the build tested against the old build, the drivers, and the properties used (for example `RowSetBuffer=Disk` and `RowSetBuffer=Memory`). Then: "I have executed the test cases in the attached sheet (one sheet per driver) and they are working as expected", with one sentence on what the old build did (error text) and that the new build passes.
- A small table only for the headline scenario where a property or setting changes the result (for example RowSetBuffer x JVM heap x old x new).
- `**Observation**` only for a limitation or issue found during testing that is outside the ticket and needs the developer. Word it as one short question, exactly in this form: "Is <the mentioned issue> intended or a known limitation? If not, would you like a separate issue for it, or would you rather handle it here?" (replace `<the mentioned issue>` with the concrete behaviour, with the query and what the driver did). Check the docs and the origin ticket first (Step 1.7): a documented behaviour is not asked about. Do not list already-tracked bugs there unless the user asks.
- Closing line: "Since everything works as expected on my end, I'm moving this from **In QA** to **Resolved**." (or the Fail wording naming the items), then `**Checked with build:** X`. No Jira handles besides the developer, no dates, no emoji. Say clearly "nothing was posted to Jira".
- Worklog and replies to developer questions follow the `jira-drafts` skill (4-point worklog; replies short, state whether behaviour is the same on the old build, and leave "should it be supported?" to the owner).
- SHORT COMMENT MODE: when the user asks for a "2-3 line" / "short" comment (or says "after the issue reported"), use exactly this template, with no table, no build-by-build story and no extra paragraph, replacing the name and the build list:
  `Hi <Dev>, Thank you for the fix! I have verified the reported issue. <the failing test case(s) in one sentence: the query or queries that failed, what the old/previous build did, and what the new build returns now, on which drivers>. I have also performed regression testing as well. Everything is working as expected on my end.`
  Always name the real failing test case and its new result inside that sentence (example: "The standalone case `SELECT INTERVAL '1' DAY`, which failed with a `ClassCastException`, now returns a clean `Unsupported INTERVAL expression: INTERVAL '1' DAY.` on HubSpot, Salesforce, Jira and Zendesk."). Keep it to that one sentence; do not add the table, fix explanation or other test groups. Only cases that failed before count as the "reported issue" here; take the status from the latest build run, not from an earlier draft.
  `Since everything works as expected on my end, I'm moving this from **In QA** to **Resolved**.`
  `**Checked with build:** <Driver> <build>, <Driver> <build>, ...`
  Use the Fail wording instead if anything failed. In this mode the worklog (4 points, `jira-drafts` style) uses the same short wording: verified the reported issue on the old and latest build, performed regression testing, everything works as expected, added the comment and moving the ticket to Resolved. Keep the full workbook and logs for the attachment as before.
- Each case gets ONE result per row; a case that differs by setting is listed once under the failing setting.
- Put in the comment only failures caused by the fix. Cases that also fail on the old build or are by design go in a separate list in chat with a proposal for a separate ticket.
- A question to the developer is an open question that suggests no answer. For a failed ticket the closing line is "Since several filters do not work as expected on my end, I'm reopening this ticket."

## Old/new jar validation (every ticket with an old build)
- A jar is only a valid OLD build if it was built from a commit before the fix AND after any earlier feature the ticket builds on. Check, never assume from the file date or the build number: `unzip -p <jar> META-INF/MANIFEST.MF | grep -E "Scm-Revision|Configuration"`, then in `C:\Dev\v26\drivers`: `git merge-base --is-ancestor <commit> <Scm-Revision>` (exit 0 = the jar contains that commit). Do this for the fix merge commit (NEW must contain it, OLD must not) and for the introducing commit (OLD must contain it, found with `git log -S"<symbol>"`).
- Old and new must be the same provider and major version. If none is installed, ask the user for the old jar by provider name and the commit window (after X, before the fix).
- Example DRIVERS-66921: the 26.0.9770 jars (2026-09-30) predate the pool-managed custom logger (Nov 5) and `asyncClose` (Nov 25), so they were not a baseline; 26.0.9832 was.

## Core / logger / close-path tickets (lessons from DRIVERS-66921)
- A defensive error branch (for example `closeConnection()` catch/finally) usually cannot be reached with real faults, because `callDisconnect()` and most close steps swallow exceptions. Try the cheap real triggers once (bad host/port/user/password/SSL, cut TCP link, running query, interrupt, double and concurrent close), record that they do not throw, then use FAULT INJECTION.
- Fault injection with a Java agent (JDK 25, `java.lang.classfile`, no extra libraries): the agent source is `D:\LogFile\DRIVERS-66921\agent\Inj.java` (build: `javac -d out Inj.java; jar cfm inj.jar manifest.txt -C out .`, manifest `Premain-Class: Inj`). It finds the obfuscated method by a string constant and makes it throw, so it works on every provider jar. For close errors it patches the static void one-argument method that loads the constant `_userconnection`, in the class that also contains "Unknown connection: _userconnection is not defined" (`RSBParallelCaller.cleanupIterator(conn)`, called inside `closeInternalConnection()`). Reuse the same idea for other swallowed paths: pick a constant inside the target method (`git show HEAD:<file>`), patch it, run old and new with `-javaagent:inj.jar`.
- Proof that a logger was released: with `Logfile=<f>;Verbosity=3` count logs that lack the "Closed ... connection" line (old build 100% missing after an injected close failure, new build 0%) and logs that contain "Failed to close" (the error must still reach the caller). The leaked `AsyncLogger.Instances` ref-count has no public view; say so in the report.
- Thread/perf tests for pooled custom logger (`CustomizedLog` object in the connection Properties, `UseConnectionPooling=true;PoolMaxSize=8`): 300 open/close cycles (compare elapsed time and `ThreadMXBean.getTotalStartedThreadCount()` delta), 50 threads x 20 requests with and without the custom logger (control must be unchanged), 20 cycles with `Logfile=` then delete the file. Runner sources: `D:\LogFile\DRIVERS-66921\Runner.java`, `Variants.java`, `Race.java`, `Inject.java`, `InjectLoop.java`; they take the connection string as an argument and hold no credentials. `run_all.sh` in that folder contains connection strings: keep it there, never copy it into this skill.
- Always add a "How to reproduce" sheet (first sheet) to the workbook with the numbered steps, jar choice, commands and open points, so the work survives a lost chat.
- Obfuscated thread names cannot tell a closer thread from a per-attach logger thread: report that as unconfirmed and ask the developer.

## NULL on writable columns (write tickets, test account)
For every writable column the ticket adds, check NULL on both paths and compare with the raw API:
- `INSERT ... (col) VALUES (NULL)`: expect the row is created with the column empty or the API default. PASS if it matches leaving the column out.
- `UPDATE ... SET col = NULL WHERE Id = n` (also once together with another column): read the row back, and read the trace for the PATCH/PUT body. The driver skips NULLs in UPDATE (affected 0, no field in the body), so the value stays.
- Then send the raw API request with `{"field": null}` (curl, token read from the scratchpad conn file, never echoed). If the API clears the value but the driver cannot, report it as WARN: "driver cannot clear the column, API can". If the API rejects null too (for example Persons.MarketingStatus "not a valid string"), report PASS (API does not allow NULL).
- Check one non-ticket column (for example Note) once to say whether it is generic. A generic NULL-skip is not caused by the fix: keep it out of the QA comment and list it in the sheet only.
- Use a throwaway row for this, delete it afterwards, and say so. Known result on Pipedrive 26.0.9844 (DRIVERS-65602): Activities.Outcome NULL in UPDATE ignored by the driver, raw PATCH {"outcome": null} clears it.
- WARN in the sheet means: behaviour is not right but not caused by the fix. FAIL means caused by the fix. Always write one clear sentence saying which, never just "observation".

## Mock scenarios (when live data cannot show the case)
Use a mock only after the live account has been tried, and label each row `Mock` in the data-source column.
- Build the mock response from the RSD and the real API shape: include every field the driver reads. A filter the driver applies client-side is checked against each returned row, so a missing field in the mock gives 0 rows and a misleading FAIL. If a client-side filter returns 0 rows on the mock, first look for a column in the RSD (filterable, with an `internalname`) that the API response does not carry, for example `Term` on Pipedrive FindUsersByName, and re-run with that field added to the mock before calling it a bug.
- Report both runs: the plain mock (shows the real-API behaviour) and the mock with the extra field (shows the column logic itself). Put the cause in the Bucket column.
- Mock the values the live account cannot hold (deleted users, empty string, null, missing project name). Include rows for every value kind so each operator has a known expected count: `IS NOT NULL`, `=`, `<>`, `NOT (=)`, `IN (a,b)`, `IN (a,a)`, `NOT IN`, `NOT (IN)`, `= OR IS NULL`, `= OR =`, `IS NOT NULL AND <>`.
- Setup that worked for the Pipedrive driver (the host is built as `<CompanyDomain>.pipedrive.com`): a local Python HTTPS server on 127.0.0.1:443 with a self-signed cert (openssl, `ssl.cnf` with the SAN) plus a custom `InetAddressResolverProvider` jar that maps only `<name>.pipedrive.com` to 127.0.0.1; add the resolver jar to the classpath and `SSLServerCert=*` to the connection string with a dummy APIToken. `-Djdk.net.hosts.file` and `InitiateOAuth=OFF` broke the licence check; a Java HttpsServer failed on loopback. Stop only the mock processes you started (by process id) and delete the key afterwards.
- Keep the mock server and runner files in `D:\LogFile\<KEY>\testdata\`; they hold no credentials.

## Status wording: FAIL vs WARN (apply to every sheet and comment)
- FAIL = caused by the change under test (new or changed behaviour broken). Only FAIL goes into the QA comment and counts as failed in the sheet totals.
- WARN = behaviour is wrong or unexpected but not caused by the change: already broken on the old build, generic to every column or table (for example the driver skipping NULL in UPDATE, or a second filter next to `Term` on Pipedrive FindUsersByName returning 0 rows), a limitation of the test data or mock, or by design. Colour yellow, list it in the sheet and in chat only, and put the cause in the Bucket column.
- A case that fails on live or on a plain mock only because the mock/API response lacks a field the driver filters on: once the same query passes on a mock that carries the field, mark it PASS (not WARN) and write the cause in the result text; keep the extra-field mock rows as PASS too. WARN is only for what could not be verified or proven fine with a mock.
- Never leave such a case as FAIL, and never write a bare "observation": state in one sentence why it is WARN and whether the fix caused it. Re-check the status column and the totals after every rebuild.

## Test cases for UPDATE to NULL, and how to mock the request and response
Cases per writable ticket column (run each on live first, then on the mock when live cannot hold the value or cannot show the request):
1. `UPDATE t SET col = NULL WHERE Id = n` (only that column).
2. `UPDATE t SET other = 'x', col = NULL WHERE Id = n` (NULL next to another column).
3. `UPDATE t SET col = <value> WHERE Id = n`, then `SET col = NULL`: read back after each step.
4. `INSERT ... (col) VALUES (NULL)` and the same INSERT without the column.
5. Raw API call with `{"field": null}` to the same id. Verdict: driver clears it = PASS; driver skips it but the API clears it = report it (WARN when generic to all columns, FAIL when the ticket's own change caused it); API rejects null = PASS (API does not allow NULL).
Exact queries (replace table/column/ids; shown for Pipedrive 26.0.9844, DRIVERS-65602). Run each with `Logfile=<f>;Verbosity=2` and keep the trace:
```
-- setup: throwaway row with a value
INSERT INTO Activities (Subject, Type, DealId, Outcome) VALUES ('QA_Tmp_Null', 'meeting', 19, 33);
SELECT Id, Subject, Outcome FROM Activities WHERE Subject = 'QA_Tmp_Null';
-- 1 UPDATE to NULL, only that column
UPDATE Activities SET Outcome = NULL WHERE Id = <id>;
SELECT Id, Outcome FROM Activities WHERE Id = <id>;
-- 2 UPDATE to NULL next to another column
UPDATE Activities SET Subject = 'QA_Tmp_Null2', Outcome = NULL WHERE Id = <id>;
SELECT Id, Subject, Outcome FROM Activities WHERE Id = <id>;
-- 3 value, then NULL, with read back after each
UPDATE Activities SET Outcome = 33 WHERE Id = <id>;
UPDATE Activities SET Outcome = NULL WHERE Id = <id>;
-- 4 INSERT with NULL, and INSERT without the column
INSERT INTO Activities (Subject, Type, DealId, Outcome) VALUES ('QA_Tmp_Null3', 'meeting', 19, NULL);
INSERT INTO Activities (Subject, Type, DealId) VALUES ('QA_Tmp_Null4', 'meeting', 19);
-- same shapes on the other writable ticket columns
INSERT INTO Persons (Name, EmailsAggregate, MarketingStatus) VALUES ('QA_Tmp_P', '[{"value":"qa.tmp@example.com","primary":true,"label":"work"}]', 'subscribed');
UPDATE Persons SET MarketingStatus = NULL WHERE Id = <id>;
INSERT INTO Persons (Name, MarketingStatus) VALUES ('QA_Tmp_P2', NULL);
INSERT INTO Products (Name, FilterId) VALUES ('QA_Tmp_Prod', NULL);
UPDATE Products SET FilterId = NULL WHERE Id = <id>;
-- 5 raw API for the same id (token from the scratchpad conn file)
curl -X PATCH "https://<company>.pipedrive.com/api/v2/activities/<id>?api_token=$TOKEN" -H "Content-Type: application/json" -d '{"outcome":null}'
```
Expected for the driver: affected 1 and the column empty for INSERT; for UPDATE affected 1 and the column empty. Observed: UPDATE ... SET Outcome = NULL returns 0 and the value stays (case 5 shows the API clears it). Delete every QA_Tmp row afterwards (driver `DELETE FROM <t> WHERE Id = <id>` or the raw API) and say so.
Mock for request and response (checks what the driver SENDS, not only what it returns):
- Run the local HTTPS mock described in "Mock scenarios". Give the handler `do_PATCH`, `do_PUT`, `do_POST` and `do_DELETE` that read `Content-Length` bytes, append `METHOD path body` to a capture file (token stripped), merge the JSON body into the stored object (a `null` value clears the field), and answer `{"success":true,"data":<object>}`.
- After the statement, read the capture file and assert the body: for UPDATE to NULL expect `"field": null` in the body. No field in the body, or no PATCH at all, means the driver skipped the NULL. Also assert the other columns are present for case 2 and the URL carries the right id.
- Make the response mock the same way: return the object with the field set, empty string and null in separate rows, and with every field the RSD maps (including filter-only columns such as `term`), then run the SELECT/filter checks and compare counts with the values you stored.
- Mock the error side too: return the API's real error JSON (`{"success":false,"error":"..."}` with HTTP 400) and check the driver surfaces the text.
- Save the mock, the capture file and the assertion output in `D:\LogFile\<KEY>\testdata\` and `logs\`; mark the rows `Mock`.

## Side bugs and patches
- Before raising a separate bug, check the docs/property definitions (Step 1.7). If the docs describe the behaviour, it is not a bug.
- If asked to debug or patch, find where the wrong value FIRST gets introduced (trace upstream) and fix it there. Do not add an override downstream that hides it (lesson from DRIVERS-66177: the stale metadata was copied by the loop for columns it never pushes; the dev fixed it by moving the assignments into the matching branch, not by overriding the type).

## Output hygiene
Keep it plain and precise. Open-ended questions to developers go in one short sentence at the end of the comment, only when behaviour is ambiguous after checking the docs and the original ticket. Any limitation or issue found during testing is written while commenting, in the form: "Is <the mentioned issue> intended or a known limitation? If not, would you like a separate issue for it, or would you rather handle it here?"
