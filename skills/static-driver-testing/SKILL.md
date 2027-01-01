---
name: static-driver-testing
description: Use when asked to test a CData STATIC (or semi-dynamic) JDBC driver given a connection string and the driver jar from a CData install (lib/ jar, db/ RSD folders, help/help.htm). Works out the driver structure and schema folder, lists tables/views, stored procedures and Miscellaneous properties so the USER picks what to test, then runs SELECT (filters, pagination, mirror/pseudo columns, server- vs client-side filtering, query slicing, 404 handling, OR/AND/subquery/aggregate/JOIN, enums), CUD (limited INSERT/UPDATE/DELETE + BatchSize), stored procedures, authentication and driver-property tests, and writes ONE Excel workbook with four sheets (CRUD Operations, Stored Procedures, Authentication, Driver-Specific Properties) to Downloads.
---

# Static driver testing

## UI mode (default when the user just says "static driver testing" / gives no full test selection)
Open the QueryGeneration web UI; its **Static Test** page does steps 1-3 below (pick objects per test type, run, download the workbook). Run it in the user's Terminal panel (the sandbox blocks the loopback sockets Java needs; load via ToolSearch `select:mcp__terminal__run_in_terminal` if needed), omit `cwd`, title the tab "Static driver testing":
```powershell
& "$HOME\.claude\skills\static-driver-testing\scripts\open-ui.ps1"
```
The browser opens by itself. Tell the user: Configure (connection string, driver jar, driver class, db/RSD folder) -> Connect -> **Static Test** -> tick test types, pick tables / procedures / properties -> Run -> Download workbook. CUD asks for the TEST account name; never answer that for the user. Reply in one line: UI opened. Use the CLI sections below only when the user wants it headless or in chat.

Engine: the QueryGeneration project (`C:\Users\NiteshSingh\IdeaProjects\QueryGeneration`, class `staticdriver.Suite`). All scripts compile it and run it.
A query that returns the right rows is NOT automatically a PASS: where the filter ran (server / client / query slicing) is part of the verdict.

## 0. Understand the driver first
Inputs (ask in plain chat for what is missing): connection string, driver jar. Everything else is derived from the install layout:

```
<install>\lib\cdata.jdbc.<product>.jar     <- the jar the user gives
<install>\db\...                           <- RSD (tables/views) and RSB (stored procedures) files
<install>\help\help.htm                    <- documentation: Data Model (Tables / Views / Stored Procedures) and Connection String Options
```
- `db\` may hold one folder per **schema** (Pipedrive: `db\Pipedrive`, `db\PipedriveV2`). The `Schema=` value in the connection string picks the folder (`SchemaResolver`; `Schema=PipedriveV2` -> `db\PipedriveV2`; the driver wants the exact schema name, a short `V2` is refused). Drivers without schemas have the RSD files directly in `db\`. If the user gave a db folder, use it; otherwise it is `..\db` next to the jar.
- The connection string may omit `jdbc:<product>:`; the suite adds it from the driver class.
- RSD file / title names can differ from the SQL object (`DealsInternal.rsd` backs table `Deals`); the suite maps names through `sys_tables`.
- **Driver type** (printed at the start): *Static* = every `sys_tables` object has an RSD; *Semi-dynamic* = some `sys_tables` objects have no RSD (those are dynamic: count them, say they are untested, test them like a dynamic driver: ONE representative column per data type); *Dynamic* = no RSDs.
- Read help.htm: Data Model sections (Tables, Views, Stored Procedures) and Connection String Options (Authentication, Miscellaneous ...). Test only the Miscellaneous properties the user names.

## 0b. Documented views are always in scope
Take the object list from the installed `help\help.htm`, starting with the views section (`#pg_restallviews` in the SharePoint REST help; the equivalent Views section for other drivers). These are the static objects backed by RSD files.
- Test every documented view: `SELECT`, `WHERE` on its columns (including `IS NULL`, `<>`, `IN`) and `ORDER BY`, comparing with the unfiltered rows. This applies to sanity runs and to static views inside semi-dynamic or dynamic drivers.
- Run slow views one at a time in the background. Do not drop one because it is slow.
- This overrides "run only what is selected" (section 1) for SELECT on documented views. CUD and procedures still need the user's selection and approval.
- Name every view that was not run as NOT TESTED, with the reason.
- Lesson: a SharePoint sanity dropped the `Lists` view and missed DRIVERS-68131 (`TableName` in WHERE / ORDER BY).

## 1. List, never auto-run
```powershell
powershell -File "$HOME/.claude/skills/static-driver-testing/scripts/list-objects.ps1" -DbFolder "<install>\db" -ConnectionString "<conn>"
```
Print numbered lists (Tables/Views with the `W` write marker; stored procedures with `Required:` / `Not required:`; Miscellaneous properties) and ask which to run per test type (e.g. "SELECT: 1-10; CUD: 3,4; procs: 2,5; props: 1,5,13; auth: yes"). Run only what is selected. Test types with no selection are skipped. Recommend a few tables for a first CUD run.

## 2. Run (one command, one workbook)
```powershell
powershell -File "$HOME/.claude/skills/static-driver-testing/scripts/run-suite.ps1" `
  -ConnectionString "<conn>" -DriverJar "<install>\lib\cdata.jdbc.<product>.jar" -Types "select,paging,cud,proc,props,auth" `
  -Tables "A,B" -PageTables "A,B" -PageSizes "8,50" -CudTables "C" -Procs "P1,P2" -Props "BatchSize,MaxRows" `
  -ConfirmAccount "<approved TEST account>" -CudTag R1 -CudSeed "Table.Col=value"
```
`-DbFolder` is optional (derived from the jar + `Schema=`). `run-static-test.ps1` (SELECT only) and `run-ops-test.ps1` (proc/props/cud) are thin wrappers of the same suite: there are **no separate workbooks any more**. Last console line: `REPORT <path>`.

**CUD safety gate (hard stop).** CUD WRITES to the connected account. Before running, name the account the connection string points to, say rows will be created, updated and deleted there, and get an explicit "yes" for THAT account in this conversation. Never production. Ask for seed ids of parent records the tester cannot create (`-CudSeed`), use a NEW `-CudTag` per run, never an empty `-CudTables`. UPDATE/DELETE only touch rows the run created; leftovers are printed (`LEFTOVER ...`) and must be listed to the user.

## 3. Workbook (follows the team's reference sheet; do not invent another layout)
Columns `S No. | Driver Version | Table/View | Test Case | Queries | Status | Result | Comments`, then `API Request` and `Server-side / Client-side Filtering`. **Comments = API analysis**: endpoint, where each predicate ran, query slicing (request count), expected vs actual rows, then the data check.
1. **CRUD Operations** - per object, blocks SELECT / INSERT / UPDATE / DELETE (Test Case merged per block); extra columns Column, Operator, Category, Expected/Actual Rows. Read-backs sit under the operation they verify.
2. **Stored Procedures** 3. **Authentication** (OAuth/token procedures too) 4. **Driver-Specific Properties**.
Exactly these four sheets, one file. No credentials appear in any cell (secrets masked in queries, requests and messages).

## 4. SELECT rules (implemented in `QueryGenerator`, `StaticDriverTester`, `FilterAnalysis`; do not hand-write queries)
- **Columns**: key columns and all filterable columns (`other:filterable` / `other:supportedoperators`) get every operator of their type (int/date/datetime: `= != > < >= <= BETWEEN IS NULL IS NOT NULL IN NOT IN`; string: `LIKE NOT LIKE CONTAINS NOT CONTAINS IN NOT IN` + `=`/`!=`/NULL; only operators the RSD declares when it lists them). Non-filterable: ONE column per data type, `=`/`!=`. Positive values come from the real `SELECT *` baseline; negatives are near-miss / non-existing values (valid dates for date columns).
- **Key rule**: one key column is never ANDed with another column (`Id=1`, `Id=1 OR Id=2` only); composite keys: key AND key only. Non-key columns: AND pairs, then 3 columns, then all together, cross-column OR pairs + all, same-column OR; also filterable AND non-filterable.
- **Mirror columns** (`other:mirror="true"`): only the RSD's declared operators; when `=` is supported also `IN (a,b)` and `(c = a OR c = b)`.
- **Pseudo columns** (`<input>`): `=`, `IN`, same-column OR; a control row connects with `PseudoColumns=*=*` and checks they appear in `SELECT *`.
- **Server vs client side** (`FilterAnalysis`): each predicate is located in the driver log. Operator declared in `supportedoperators` but evaluated client-side = **FAIL** ("filtering is handled on the client side"), even if rows are right. `=` supported and IN / OR used: expected = **query slicing** (one request per value; request count in Comments); client-side = FAIL. Operator not declared: client-side is by design (noted). Filterable column with no operator list: soft expectation (WARN).
- **404 / non-existing values**: for key / mirror / pseudo columns `IN (existing, nonexistent)` and `(c = existing OR c = nonexistent)` must return the existing record; a 404 that fails the query is a driver bug; other API errors (400, 403) must be exposed, not swallowed.
- **Enums**: every allowed value, then an invalid one: descriptive error (valid values named) = PASS; status-code-only error = FAIL; silent 0 rows = WARN.
- **Also**: subquery `IN` / `NOT IN` (inner query run separately and the result recomputed), aggregates COUNT/SUM/AVG/MIN/MAX, JOINs (INNER, LEFT, RIGHT, FULL, CROSS over `sys_foreignkeys` or RSD `references=`), integrity (duplicate columns, duplicate keys/rows), data mapping (RSD vs returned columns, NULL-only columns, type validity).
- Excluded by default: `ActivityHistories` (`-Exclude`). Objects in `sys_tables` without an RSD are counted and reported untested.

## 4b. Pagination (`-Types paging -PageTables A,B -PageSizes 8,50`, read-only; engine `paging.PaginationTester`)
How it is checked: a reference `SELECT *` (fetched twice, volatile columns ignored) gives the row count N. Then for every PageSize, EACH query runs on its own new connection with its own log (`PageSize=<n>;Verbosity=3`), so the HTTP request count is exact. Queries: `SELECT *`, `LIMIT 5`, `LIMIT 11`, `LIMIT 2 OFFSET 3`, `LIMIT 2 OFFSET 9`, `COUNT(*)`, `WHERE <real value> LIMIT 3`, `ORDER BY ... LIMIT`.
- Rows: equal the reference rows (`LIMIT`/`OFFSET` slice = `min(limit, N-offset)`), `COUNT(*)` = N, filtered rows are a subset of the filtered reference, ORDER BY values are the smallest values.
- Requests (SELECT * and LIMIT): expected = `ceil(needed / PageSize)`; the first request must carry `per_page/limit/page_size` = `min(limit+offset, PageSize)`; cursor requests must not carry a larger page size; extra requests after enough rows = FAIL (one extra is allowed when N is an exact multiple of PageSize; derived views are exempt).
- Small objects (N <= page size) are re-run with `-SmallPageSize` (default 3) to force cursor paging; `-BigPageSize 500` re-runs large objects at the API maximum. Objects with 0 rows or a failing `SELECT *` (e.g. a required filter) are "Pass (paging not exercised)" / WARN "Not tested". Results land in the CRUD sheet under the object's SELECT block (category `Pagination (PageSize=n)`, Comments = requests observed vs expected, per-page values).

## 5. CUD rules (`CudTests`; eligibility from `insertable` / `updatable` / `readonly`, i.e. `other:isInsertable`, `other:isUpdateable`, `other:isRequired`)
- **INSERT** (limited): without required columns (error must name them); required columns / all insertable columns with valid values + read-back; invalid value in up to 3 columns of different types; NULL into a nullable column (read back) and into a required column; into a read-only column (error must name it); **BatchSize=2 with 5 INSERTs -> expect 3 write requests (2+2+1)** (5 requests = WARN, "BatchSize not applied, confirm bulk endpoint").
- **UPDATE**: valid value per updatable column (max 5) + read-back; several columns in one statement; invalid values; set a value then NULL and read back (a skipped NULL is FAIL, compare with the raw API `{"field": null}`); required column to NULL; read-only / `updatable=false` column; `WHERE Id IN (a,b)` (affected 2, request count noted).
- **DELETE**: `= id`; `IN` with two existing ids (2 requests when the API needs one per id) with read-back; `IN` with non-existing ids.
- Every statement records the API requests it caused; also verify endpoint, payload and final data in the source. Errors that only carry a status code are FAIL. FAIL = driver problem; WARN = API refused a generated value (business rule / seed) - recheck FAILs in the driver log before calling them bugs.

## 6. Stored procedures, authentication, properties
- **Procedures** (`-Procs`): positive (required only, + each optional, + pairs, all), negative (each required omitted, none, wrong types, unknown parameter), RSB vs help.htm inputs/outputs, returned columns vs RSB outputs, conditional-required descriptions. A negative call that succeeds is FAIL; a positive call the API rejects with placeholder values is WARN (give real ones with `-ProcValues`).
- **Authentication**: documented Authentication/OAuth properties; valid connection + a real data call; every secret invalid and omitted; invalid `AuthScheme`; identity properties (CompanyDomain/User...) omitted/invalid. If the valid connection fails all negatives are marked INCONCLUSIVE. OAuth/token procedures need `-IncludeAuth true`.
- **Properties** (`-Props`, only those the user named): documented type/default, reconnect with the default, invalid value for boolean/integer types; `MaxRows` is checked by behaviour, `BatchSize` by the CUD batch test, `PseudoColumns` by the pseudo-column control. PageSize / Readonly behaviour is checked by hand.

## 7. API documentation vs RSD (spec 12) - after the run, for the same objects
```powershell
powershell -File "$HOME/.claude/skills/static-driver-testing/scripts/run-api-check.ps1" `
  -ConnectionString "<conn>" -DriverJar "<jar>" -DbFolder "<db folder>" -Tables "A,B" -Procs "P1"
```
`Downloads\ApiCheck_<ts>\findings.md` + one `.log` per object. findings.md is a heuristic: confirm each item in the `.log`, then research the endpoint (WebSearch / fetch the vendor's API reference and help.htm): endpoint, parameters, request/response structure, types, supported filters/operators. Classify: confirmed extra column / missing column / wrong type / wrong endpoint or parameters / filter documented but not implemented / false positive, with the log line, doc link and RSD line as evidence. Never replay requests with the user's credentials outside the driver.

## 8. After the run
Report totals per sheet and the workbook path. List failures by object, say which objects' baseline failed, the driver type and what was NOT covered (excluded RSDs, unparsable RSDs, dynamic `sys_tables`-only objects, CUD leftovers, tests that were INCONCLUSIVE). Never claim "all passed" without that list.

## Reference
- FAIL = driver problem in the object under test; WARN = unexpected but generic (same on every column/table), test-data/mock limitation, or API business rule; PASS = proven correct. A filterable column that is also evaluated client-side per row can make a mock without that field return 0 rows: add the field to the mock and re-run before calling it a bug.
- SupportEnhancedSQL (and any other hidden toggle) is tested ONLY when it is listed as a connection property in the provider's help (`help\help.htm` of the install: `grep -i SupportEnhancedSQL help.htm`; a capability-table cell such as SUPPORTSENHANCEDSQL does not count) or in the connection UI. If it is not exposed, run the default only: no `=false` run, sheet, row or column. Check once per provider before generating queries.
- API-originated behaviour is expected, not a finding: when the API itself rejects an input or is case-sensitive about it (confirm with a raw API call, for example a single-record endpoint answering 404 for an uppercase UUID while the list endpoint accepts it), the result is `<result> from API (expected)`, not WARN or FAIL, with no question in the bug report or comment. If the driver alters the input or hides the API error, that is driver behaviour and is reported.
- NULL handling checks and the local HTTPS mock approach (merge body, null clears, assert `"field": null` in the captured PATCH/PUT body, real 400 JSON error) from earlier versions still apply for DRIVERS tickets; mark such rows `Mock`.
