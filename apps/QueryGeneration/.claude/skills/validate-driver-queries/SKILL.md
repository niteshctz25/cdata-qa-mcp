---
name: validate-driver-queries
description: Use when handed a CData JDBC driver .jar, a connection string, and driver/API docs, and asked to test the driver's query behavior end-to-end — generate test queries, execute them against the real driver, and judge whether each result and the underlying outgoing API request are correct. Self-contained — do not assume any pre-built tooling exists; build the harness yourself from just Java + the jar.
---

# Validating a CData driver's query behavior — from scratch

You've been given three things: a CData JDBC driver `.jar`, a working
connection string, and docs (an RSD file and/or the vendor's API reference).
Nothing else exists yet. Your job is to build a small harness, execute test
queries through the real driver, and judge PASS/WARN/FAIL per query — with
verdicts backed by evidence (a baseline snapshot + the actual captured HTTP
request), not by eyeballing "did rows come back."

Do not assume any pre-existing test tool. Everything below can be done with
`javac`/`java` (JDK 17+) and the driver jar alone — no build system, no
dependencies beyond the JDBC driver itself.

## 0. Find the real API doc before writing a single query

An RSD only tells you what CData *claims* to support (declared filterable
columns, types). It says nothing about what the underlying REST/SOAP API
actually accepts. Before trusting any filter result later:

- Locate the vendor's public API reference for the object/table in question
  (search "<product> API <object> filter/query parameters"). Note: which
  fields are genuinely filterable server-side, which operators are supported
  (`=`, ranges, contains/search, `IN`), the expected date/time format, and
  whether filters are query-params, path segments, or request-body fields.
- Cross-reference against the RSD's declared `filterable` columns. A column
  RSD marks filterable that the API doc doesn't expose as a real parameter is
  a strong signal the driver does client-side filtering for it (see step 6).

## 1. Build a minimal JDBC harness

Write one small Java file — no project structure needed:

```java
import java.sql.*;
import java.io.File;

public class Harness {
    public static void main(String[] args) throws Exception {
        String driverClass = args[0];   // e.g. cdata.jdbc.<product>.<Product>Driver
        String baseConnStr = args[1];   // the connection string you were given
        String tableOrQuery = args[2];  // SQL to run

        Class.forName(driverClass);
        File log = File.createTempFile("qtest_", ".log");
        String connStr = baseConnStr + (baseConnStr.endsWith(";") ? "" : ";")
            + "Logfile=" + log.getAbsolutePath() + ";Verbosity=5;";

        try (Connection c = DriverManager.getConnection(connStr);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(tableOrQuery)) {
            ResultSetMetaData m = rs.getMetaData();
            int cc = m.getColumnCount();
            for (int i = 1; i <= cc; i++) System.out.print(m.getColumnName(i) + "\t");
            System.out.println();
            while (rs.next()) {
                for (int i = 1; i <= cc; i++) System.out.print(rs.getString(i) + "\t");
                System.out.println();
            }
        }
        System.err.println("LOGFILE=" + log.getAbsolutePath());
    }
}
```

Compile and run with the driver jar on the classpath:

```
javac -cp driver.jar Harness.java
java  -cp .;driver.jar Harness cdata.jdbc.<product>.<Product>Driver "<connstr>" "SELECT * FROM [Table]"
```

Key rules, learned the hard way:

- **One connection per test run of queries you want request-captured
  together.** Re-opening a connection per query is fine; re-running the
  *same* query on a second connection just to "peek" at its request is not —
  for INSERT/UPDATE/DELETE that double-executes the write.
- **Verbosity=5 logging is the only reliable way to see the actual outgoing
  HTTP request.** Slice the log file by byte offset before/after each query
  (`file.length()` before executing, then read from that offset after) to
  attribute log lines to the right query, especially if queries run
  concurrently.
- From the sliced log, keep only the method+URL line and the request body —
  drop headers and any response content. That's the only part relevant to
  judging server- vs. client-side filtering (step 6), and it keeps reports
  readable.

## 2. Discover table metadata

Get the column list, declared types, and filterability either from the RSD
(parse the XML — columns are typically declared with attributes like
`type`, `filterable`, `key`) or via `DatabaseMetaData.getColumns(...)` /
`ResultSetMetaData` from a `SELECT * LIMIT 1`. You need this to generate
sensible per-column test queries and to run the data-mapping check in step 7.

## 3. Capture the baseline — before any test query

Run `SELECT * FROM [Table]` with **no row cap** — the whole table, however
large — and keep it in memory (columns + rows) along with its captured
request. This baseline is the ground truth every other verdict is computed
from. Cap it and every downstream "expected count" becomes a guess instead of
a fact.

## 4. Generate test queries per column

For each column, based on its declared type and filterability, generate cases
like: `=`, `!=`, `>`/`<`/`>=`/`<=` (numeric/datetime columns), `IN`/`NOT IN`,
`LIKE`/`NOT LIKE`, `CONTAINS`/`NOT CONTAINS` (string columns), `BETWEEN`,
`IS NULL`/`IS NOT NULL`, `ORDER BY` (ASC and DESC), and aggregates
(`COUNT`/`SUM`/`AVG`/`MIN`/`MAX`/`COUNT(DISTINCT ...)`, with and without
`GROUP BY`). Pull real sample values from the baseline rows rather than
inventing placeholder values — a fake value like `'sample_value'` usually
matches zero rows and tells you nothing.

Two driver-specific gotchas to bake into generation, not just validation:

- **CONTAINS**: some CData drivers error on multi-word phrases
  (`CONTAINS([Name],'john smith')`). If the sample value has multiple words,
  use only the first word as the search term.
- **BETWEEN**: `x BETWEEN a AND b` requires `a <= b` (SQL-92) — order the two
  sample values before emitting the query, using a type-aware comparison
  (numeric parse, or datetime-to-instant parse for date/time columns,
  handling timezone offsets like `+05:30` and both space- and `T`-separated
  formats) — not raw string comparison.

## 5. Execute, then compute the *expected* result yourself — don't eyeball it

For every query, parse its WHERE clause into DNF (OR-groups of AND'ed
conditions). **Strip any wrapping parentheses before splitting on OR** —
splitting first corrupts `([a]='x' OR [a]='y')` into a garbled single
condition. Evaluate the DNF against every baseline row to get the true
expected row count/set, then compare to what the driver actually returned:

- Matches → PASS.
- Baseline proves rows should match but the driver returned fewer/none → FAIL
  ("expected N rows, driver returned M — a criterion was likely dropped").
  Only soften to WARN if you're genuinely unsure the baseline is authoritative
  for this comparison.
- Baseline proves nothing should match and the driver returned nothing →
  PASS.

### SQL-92 three-valued logic (NULL) — the easiest thing to get backwards

A NULL column value makes **every** predicate except `IS NULL`/`IS NOT NULL`
evaluate to UNKNOWN, not TRUE — this includes `!=`, `NOT IN`, `NOT LIKE`, and
every comparison operator. A row with `[Col] IS NULL` must NOT be counted as
satisfying `[Col] != 'x'`, even though "null isn't x" reads as intuitively
true. Coercing NULL to `""` and running normal string comparisons produces
false FAILs against a driver that is actually behaving correctly.

### ORDER BY needs an actual ordering check, not just "rows came back"

Walk the returned rows and verify each ORDER BY column is monotonic
ASC/DESC (numeric-aware comparison; NULL/empty sorts to one end), falling
through to the next key only on a tie.

### Aggregates: GROUP BY changes what "recompute" means

Recompute `COUNT`/`SUM`/`AVG`/`MIN`/`MAX`/`DISTINCT` from the (WHERE-filtered)
baseline and compare to what came back. **If GROUP BY is present, each
returned row is one group — recompute the aggregate over only the baseline
rows sharing that group's key values**, not the whole table. Comparing a
per-group `COUNT(*)` to the whole-table row count will always look like a
false FAIL.

## 6. Judge server-side vs. client-side filtering from the captured request

Don't infer this from RSD metadata. Diff the captured request for this query
against the captured baseline `SELECT *` request:

- The filter's column/value appears in the query's request (as a query
  param, path segment, or body field) but not in the baseline request → the
  driver sent it to the API → **server-side**.
- It's absent from the request, yet the returned rows still happen to satisfy
  the filter → the driver fetched broadly and filtered locally →
  **client-side**. This is exactly the case where "rows came back correct" can
  mask the driver silently ignoring a filter the caller thought was pushed
  down — flag it even when the row-level result is technically right, since
  it has real performance/completeness implications at scale.

## 7. One-time data-mapping check (not per query)

Once, right after the baseline `SELECT *`, compare the driver's *declared*
columns (from the RSD/JDBC metadata gathered in step 2) against the columns
the baseline result *actually returned* — exact string match:

- A declared column absent from the result → not mapped at the driver level
  → FAIL.
- A column returned but not declared, or a declared column that's NULL across
  every baseline row → WARN (possible silent mapping gap against the API).

If you're aggregating this alongside per-query results in any report,
**keep it in its own slot, not mixed into the same index-aligned list as the
per-query results** — a synthetic entry inserted into an array that's
consumed by position will shift every later entry by one and misattribute
every subsequent query's verdict to the wrong query.

## 8. Report

For every bug, state: what the baseline-derived expectation was, what the
driver actually returned or sent (quote the captured request), and therefore
what specifically went wrong (dropped criterion, silent client-side filter,
unsorted result, mis-mapped column, NULL handling, etc.). Back every claim
with the evidence you captured — never assert a verdict you can't point to
data for.
