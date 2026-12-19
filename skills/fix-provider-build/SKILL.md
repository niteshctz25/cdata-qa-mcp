---
name: fix-provider-build
description: Use this skill when the user reports a provider build is failing on CI (with a provider name and optionally a failure start date/build number). Runs a full root-cause pipeline: build locally to reproduce the error, search git history around the failure date, identify the PR that caused it, apply the fix, verify locally, and generate a Jira ticket draft. Triggers include "build failing", "build broken", "fix build for Provider*", "CI failing since", "build error", or any mention of a provider that stopped compiling.
---

# Fix Provider Build Failure — Full Pipeline

## Overview

Given a **provider name** and **failure start date** (or build number), this skill:
1. Reproduces the error locally
2. Identifies the root-cause PR via git log
3. Applies the fix
4. Verifies locally
5. Generates a Jira ticket draft saved to `C:\Users\NiteshSingh\Downloads\`

---

## Agent Rules (never break these)

- **Never pause and ask "continue"** — run every step end-to-end automatically.
- **Never touch `changelog.md`** (any case, any directory).
- **Never edit `Provider*J` directories.**
- **Prefer the narrowest fix.** If the cause is a shared file (ProviderBase, shared `.ent`/`.dtd`, shared makefile) that only some providers consume, fix each affected provider's own config rather than changing the shared default — unless the shared file is itself clearly wrong for all providers. Reviewers have rejected shared-default changes (DRIVERS-65816). When unsure, state both options in the Jira draft and apply the per-provider one.
- **One ticket covers all providers with the same root cause.** Check other providers for the same failure and list them in the draft (title and body).
- **Java 1.6 only** — no lambdas, `var`, records, `Map.of`, `List.of`, modern switch.
- **No C# reserved keywords as identifiers:** `object`, `string`, `params`, `readonly`, `event`, `lock`, `base`, `as`, `is`, `ref`, `in`, `out`, `new`, `this`.
- SSH failures on local builds (e.g. `Could not resolve hostname zebra`) are **expected and harmless** — they occur in the JNI/native build step after Java compilation. Only treat javac errors as real failures.

---

## STEP 1 — Determine Failure Date

If the user provided a date or build number, use it. Build numbers increment daily; today is build **9741** (2026-09-02). Compute approximate date as: `date = 2026-09-02 - (9741 - BUILD_NUMBER) days`.

If not provided, fetch from the build report:

```
GET https://cdatabuildrep.azurewebsites.net/Product?provider=<ProviderName>&version=26&date=<TODAY>
```

Subtract 1 day and retry up to 15 days back if no data. Extract `FAILURE_DATE` (yyyy-MM-dd) and `FAILURE_DAYS` (number of days failing).

**Output:**
```
📅 Failure Start Date
   FAILURE_DATE      : yyyy-mm-dd
   LAST_GOOD_DATE    : yyyy-mm-dd
   FAILURE_DAYS      : N
   Last good build   : NNNN
```

---

## STEP 2 — Reproduce Locally

Build sequence (always in this order):

```powershell
# 1. Build ProviderBase (required dependency for all providers)
cd c:\Dev\v26\drivers\release
make data prod=ProviderBase

# 2. Build the failing provider
make data prod=<Provider>
cd <Provider>
make urls

# 3. Attempt compile for the target (use _jdbc unless user specifies otherwise)
cd jdbc        # or: ado / odbc
make 2>&1

# 4. ALWAYS run the project-generation tcl after make data / urls / jdbc — every time, hardcoded, never skip.
#    Run from the drivers ROOT (not release). Edition script = jdbcproj.tcl | adoproj.tcl | odbcproj.tcl (match the target).
#    Argument is the FULL folder name, e.g. ProviderSalesforce (bare "Salesforce" fails: it looks for Release\<arg>\jdbc\javaopts.txt).
cd c:\Dev\v26\drivers
tcl jdbcproj.tcl <Provider>      # e.g. tcl jdbcproj.tcl ProviderReckon
```

The failure may occur already in `make data` (nsgmls/help DTD errors, see Pattern F) — then there is no javac step; treat that as the error to fix.

Capture the **full error output**. Identify:
- The **error type** (javac "cannot find symbol", missing file, linker error, etc.)
- The **failing file(s)** and **line numbers**
- The **missing symbol / class / resource** name

**Output:**
```
🔨 Local Build Result
   Target        : <Provider> / jdbc (or ado/odbc)
   Error type    : [cannot find symbol | missing file | other]
   Failing file  : code/execmodel/foo/Bar.java (line N)
   Missing symbol: SomeClass
   Error count   : N errors
```

---

## STEP 3 — Find Root Cause PR

### Determine the search window

The CI build report runs on **weekdays only** (Monday–Friday). Use this logic to set `SEARCH_FROM` and `SEARCH_TO`:

```
LAST_GOOD_DATE = the last date the build passed
FAILURE_DATE   = the first date the build failed

IF FAILURE_DATE is Monday AND LAST_GOOD_DATE is Friday:
    # Weekend gap — no builds ran Saturday/Sunday.
    # PRs from Friday through Monday are all candidates.
    SEARCH_FROM = LAST_GOOD_DATE (Friday)
    SEARCH_TO   = FAILURE_DATE (Monday)
ELSE:
    # Normal weekday-to-weekday gap.
    # The failing PR landed on LAST_GOOD_DATE or FAILURE_DATE.
    SEARCH_FROM = LAST_GOOD_DATE
    SEARCH_TO   = FAILURE_DATE
```

> **Rule:** always include both `LAST_GOOD_DATE` and `FAILURE_DATE` in Window 0 — a PR merged on either day is a valid candidate.

### Window search — search expanding windows, stop at first candidates found

Search paths depend on the error type:

| Error type | Search paths |
|---|---|
| `cannot find symbol` for execmodel class | `code/execmodel/` |
| `cannot find symbol` for provider class | `<Provider>/src/` |
| `cannot find symbol` for shared class | `code/shared/` `code/provider/core/` |
| Missing `.md` / resource file | `<Provider>/` |
| `make data` / nsgmls / "entity not defined" / help DTD error | `ProviderBase/help/` `<Provider>/help/` |
| Any / unknown | `<Provider>/` `code/execmodel/` `code/provider/core/` `code/shared/` `ProviderBase/` |

```powershell
# Window 0 — primary: LAST_GOOD_DATE through FAILURE_DATE (covers normal AND weekend gaps)
git -C "c:\Dev\v26\drivers" log --all `
    --since="<SEARCH_FROM>" --until="<SEARCH_TO>" `
    --grep="Merged PR" `
    --format="%H|||%ai|||%an|||%s" --name-only `
    -- <search-paths>

# Window 1 — fallback: 2 more days before SEARCH_FROM
git -C "c:\Dev\v26\drivers" log --all `
    --since="<SEARCH_FROM minus 2 days>" --until="<SEARCH_FROM minus 1 day>" ...

# Window 2 — 10 days before SEARCH_FROM
# Window 3 — 20 days before SEARCH_FROM
# Window 4 — 30 days before SEARCH_FROM (final fallback)
```

A commit is a **candidate** if its changed files directly touch the missing class, file, or the config that registers it (e.g. `javaopts.txt`, `j2cs.tcl`, `makefile`).

**Timing guard:** The candidate PR's merge date MUST be on or before `FAILURE_DATE`. Discard any PR merged strictly after.

For each candidate: `git show <hash> -- <file>` to confirm the exact change that caused the failure.

**Output:**
```
🔍 Root Cause
   Window used    : 0 / 1 / 2 / 3 / 4
   PR             : #NNNNN — [title]
   Jira ticket    : DRIVERS-NNN
   What changed   : [one-line summary]
   Why build fails: [how the change causes the compile/link error]
   Blast radius   : [other providers affected, or "isolated to <Provider>"]
```

---

## STEP 4 — Apply Fix

Match the error to a known fix pattern below, or derive a new one.

### Pattern A — Missing execmodel subdirectory in javaopts.txt

**Symptom:** `error: cannot find symbol` for a class that exists in `code/execmodel/<subdir>/` but `<subdir>` is not listed in `<Provider>/javaopts.txt`.

**Fix:**
1. List actual subdirs: `Get-ChildItem "c:\Dev\v26\drivers\code\execmodel" -Directory`
2. Compare against entries in `<Provider>/javaopts.txt`.
3. Add the missing line after the last `execmodel\` line:
   ```
   ..\..\..\code\execmodel\<missing-subdir>\*.java
   ```
4. Remove any duplicate lines in the same block.

### Pattern B — Missing file reference in build config

**Symptom:** `The system cannot find the file specified` for a `.md`, `.png`, or other resource during a `copy` step.

**Fix:** Check if the file was deleted, renamed, or moved in a recent PR. Either restore it, add it, or update the makefile/copy step to point to the new location.

### Pattern C — New class added without registering in javaopts.txt

**Symptom:** `error: cannot find symbol` for a brand-new class in `<Provider>/src/` or `code/provider/`.

**Fix:** Add the file or its directory wildcard to the provider's `javaopts.txt` at the appropriate location.

**C# (ADO) counterpart — ALWAYS apply together with the Java fix (DRIVERS-67248/67249, PR 101335):** the same provider also lists the sources in `<Provider>/cscopts.txt`, which points at the *generated* C# under `Release\csgen`. Add the matching `.cs` line right after the neighbouring entry of the same folder:
```
..\..\..\Release\csgen\ProviderQB\src\quickbooksadoops\DesktopQueryEvaluation.cs
```
(Java: `..\..\..\ProviderQB\src\quickbooksadoops\X.java`  ->  C#: `..\..\..\Release\csgen\ProviderQB\src\quickbooksadoops\X.cs`). Check each file independently (`javaopts.txt` and `cscopts.txt` can drift); wildcard lines (`*.cs`) already cover new files in that folder. Verify the ADO target too (`cd <Provider>\ado ; make`, then `tcl adoproj.tcl <Provider>`), not just JDBC.

### Pattern D — Package rename / class moved

**Symptom:** `error: cannot find symbol` for a class whose package changed (import path no longer valid).

**Fix:** Update all import statements in the affected Java files to use the new package path. Or add both old and new wildcard paths to `javaopts.txt` if the rename was partial.

### Pattern F — Undefined parameter entity in help DTD (`make data` / nsgmls failure)

**Symptom:** `make data` fails (before any javac) with `nsgmls ... parameter entity "<name>" not defined`, usually only for providers that set a feature switch to `IGNORE`.

**Decide WHERE to fix — do this before editing (DRIVERS-65816 lesson):**
1. Find who consumes the entity: `Grep "%<name>;" ProviderBase/help/source` (shared `.ent` files such as `azuread.ent`, `azureadoauthcustomappcreate.ent`).
2. Find where it is declared (`ProviderBase/help/source/help.dtd`, often inside a `<![%switch[ ... ]]>` conditional block) and check how sibling switches consumed by the same `.ent` files are handled (e.g. `azureoauthembedded`, `includeazurepermissions`).
3. **Default fix = per provider.** Shared `.ent` files are included by providers WITHOUT the whole feature enabled, so each affected provider must declare every switch it consumes. Add `<!entity % <name> "IGNORE">` to each affected provider's `<Provider>/help/source/defaults.dtd`, matching how the sibling switches are declared. Providers that want it on already override it with `INCLUDE` there.
4. **Do NOT** move the declaration out of the conditional block in shared `ProviderBase/help/source/help.dtd` — that changes the shared default for every provider and was rejected in review (DRIVERS-65816; the accepted fix was PR 98837, defaults.dtd per provider).
5. Find ALL affected providers, not just the reported one: grep for providers whose `defaults.dtd` sets the parent switch to `IGNORE` and that pull in the consuming `.ent` (e.g. VeevaVault + AzureDevOps). Apply the same one-line change to each and verify each with `make data`.

### Pattern E — Unknown pattern

1. Read the exact error + stack trace.
2. Trace the missing symbol back to its definition (Grep across the repo).
3. Determine whether it exists but isn't on the compile path, was deleted, or was never created.
4. Apply the minimal targeted fix.
5. Document the new pattern under `## Discovered Patterns` at the bottom of this file.

---

## STEP 5 — Verify Fix Locally

Re-run the build after applying the fix:

```powershell
cd c:\Dev\v26\drivers\release
cd <Provider>\jdbc   # or ado/odbc
make 2>&1 | Select-String "javac|error:|fatal error"
cd c:\Dev\v26\drivers
tcl jdbcproj.tcl <Provider>   # hardcoded: run every time after the build (jdbcproj / adoproj / odbcproj per target)
```

Confirm:
- `javac.exe` runs without errors
- Error count is 0
- SSH / `zebra` failures after `javah` are **expected and harmless**

**Output:**
```
✅ Fix Verified
   Errors before : N
   Errors after  : 0
   Changed files : [list]
```

---

## STEP 6 — Generate Jira Ticket Draft

Save to: `C:\Users\NiteshSingh\Downloads\jira-ticket-build-<Provider>-<today-date>.txt`

Also print to screen (copy-paste ready).

### Ticket Template

```
While investigating the build failure for the <Provider> provider, I found that builds
have been consistently failing since [FAILURE_DATE] ([FAILURE_DAYS] days, ~build [BUILD_NUMBER]).

Root Cause

Upon investigation, the failure was caused by changes introduced in:
  PR: #[PR_NUMBER] — [PR_TITLE]  ([ROOT_CAUSE_JIRA_KEY])
  Merged: [MERGE_DATE]

[2–4 sentences: what the PR changed, what was left out (e.g. javaopts.txt not updated),
and why that causes the compile/link error.]

Error (before fix):

  [exact error lines from javac output — 3–5 representative lines]
  N errors total

Fix Applied

[FILE_NAME] — [description of change, e.g. "added missing execmodel\explaining\*.java entry; removed duplicate algebra entry"]

[Repeat for each file changed.]

After applying the fix, the provider compiles cleanly (0 javac errors) in the local build.
I have attached the patch file for your reference.
```

### Jira Fields

| Field | Value |
|---|---|
| **Project** | DRIVERS |
| **Issue Type** | Bug |
| **Summary** | `<Provider>: Fix build failure since [ROOT_CAUSE_JIRA_KEY] — [one-line cause]` |
| **Labels** | `build-fix` |
| **Linked Issues** | "is caused by" → `[ROOT_CAUSE_JIRA_KEY]` |

---

## Reporting Format (each iteration)

```
Iteration N:
  Provider         : <Provider>
  Target           : jdbc / ado / odbc
  Root cause PR    : PR #NNNNN — [description]  (or "not found — fixed directly")
  Root cause ticket: DRIVERS-NNN — [summary]
  Fix applied      : [file — what changed]
  Errors before    : N
  Errors after     : 0
  Jira draft saved : C:\Users\NiteshSingh\Downloads\jira-ticket-build-<Provider>-<date>.txt
```

---

## Discovered Patterns

### Pattern: `includeazureadcert` not defined — VeevaVault, AzureDevOps (DRIVERS-65816, 2026-11)

**Symptom:** `make data` fails with nsgmls `parameter entity "includeazureadcert" not defined`; build red since 2026-11-13.
**Root cause:** PR 98454 (DRIVERS-65207) declared the entity inside the `azureoauth` conditional block of `ProviderBase/help/source/help.dtd`, but shared `azuread.ent` / `azureadoauthcustomappcreate.ent` use it unconditionally; providers with `azureoauth=IGNORE` never get it defined.
**My first suggestion (rejected):** move the `IGNORE` default out of the block in shared `help.dtd`.
**Accepted fix (PR 98837):** add `<!entity % includeazureadcert "IGNORE">` to each affected provider's `help/source/defaults.dtd`, like `azureoauthembedded` / `includeazurepermissions`. Exchange keeps its `INCLUDE` override.
**Blast radius:** every provider that includes those `.ent` files with azureoauth ignored (VeevaVault, AzureDevOps).

### Pattern: New ProviderQB class not listed in Reckon javaopts.txt (DRIVERS-66837, 2026-12)

**Symptom:** javac `cannot find symbol ... DesktopQueryEvaluation` in `ProviderQB\src\quickbooksadoops\DesktopQueryAttributeBuilder.java`; ProviderReckon + ProviderReckonAccountsHosted red after PR 100806 (merged Fri 2026-12-11 17:44 UTC, after that day's report).
**Fix:** add `..\..\..\ProviderQB\src\quickbooksadoops\DesktopQueryEvaluation.java` to each Reckon provider's `javaopts.txt` (they list QB files one by one). Blast radius: only those two (grep `DesktopQueryAttributeBuilder` in javaopts.txt).
**C# fix (same PR 101335, merged 2026-12-16):** also add `..\..\..\Release\csgen\ProviderQB\src\quickbooksadoops\DesktopQueryEvaluation.cs` to each Reckon provider's `cscopts.txt` (ProviderReckon: after `DesktopQueryAttributeBuilder.cs`; ProviderReckonAccountsHosted: same place). Final change = 4 files, 1 line each: `javaopts.txt` + `cscopts.txt` in ProviderReckon and ProviderReckonAccountsHosted. Jira draft should mention both Java and C#; tests: JDBC + ADO.
**Env note:** local tree may be far behind origin; `git fetch` + stash local edits + `git merge --ff-only origin/v26` before reproducing.

### Pattern: Missing execmodel\explaining in ProviderJDBCODBC\javaopts.txt (DRIVERS-53092, 2026)

**Symptom:** 42 javac errors — `EstimatedImpact`, `ExplainTraceContext`, `ExplainResultSet` not found.
**Root cause:** DRIVERS-53092 added `code/execmodel/explaining/` but did not update `ProviderJDBCODBC/javaopts.txt`.
**Fix:** Added `..\..\..\code\execmodel\explaining\*.java`; removed duplicate `algebra` line.
**Blast radius:** ProviderJDBCODBC only (only provider that manually lists execmodel sources).
