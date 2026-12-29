package staticdriver;

import java.io.File;
import java.math.BigDecimal;
import java.sql.*;
import java.util.*;

/**
 * "Functions" sheet: SQL-engine checks that are NOT per object (if a function or parser rule is broken it is broken for
 * every table), so they run ONCE against a single representative table. Read-only.
 *
 * Groups: Math, String, Date/Time, Cast/Conversion, Case/NULL, Operators, Window, Aggregate (VALUES), and
 * Parser edge cases taken from DRIVERS Core Code bugs (SQLParser / ExecModel): keyword-like string literals in IN
 * lists (DRIVERS-67387), quoted "*" column (66923), unary plus (67050), || in GROUP BY (66045), CAST of
 * empty / whitespace / NaN text (65315, 66756), NCHAR out of range (65119, 67129), window function inside an
 * expression (66889), ORDER BY position / expression (66613, 67413).
 *
 * Verdicts: PASS = expected value (or no parser error); FAIL = wrong value, parser error on valid SQL, NPE;
 * WARN = function not available in the CData dialect (name differs: MySQL / T-SQL), table has no row, or a
 * SQL-92 gap with no developer decision. An error the case expects is a PASS.
 */
public class FunctionTests {

    enum Mode { VALUE, NO_PARSE_ERROR, NO_NPE, NOT_WILDCARD, NULL_RESULT, EXPECT_ERROR, EXPECT_ERROR_GAP }

    static class Case {
        final String group, name, sql, expect, ref; final Mode mode; final boolean full;
        String on = "", off = "", failOn = "";   // driver-name filters and bug error text, "~" separated
        Case(String group, String name, String sql, String expect, Mode mode, boolean full, String ref) {
            this.group = group; this.name = name; this.sql = sql; this.expect = expect; this.mode = mode; this.full = full; this.ref = ref;
        }
    }

    // expression case: "SELECT <expr> AS v" (retried with FROM [T] LIMIT 1 when the driver wants a FROM)
    static Case v(String g, String n, String expr, String exp) { return new Case(g, n, expr, exp, Mode.VALUE, false, ""); }
    static Case nul(String g, String n, String expr, String ref) { return new Case(g, n, expr, "NULL", Mode.NULL_RESULT, false, ref); }
    static Case npe(String g, String n, String expr, String ref) { return new Case(g, n, expr, "", Mode.NO_NPE, false, ref); }
    // full statement; {T} = table, {C} = string column
    static Case full(String g, String n, String sql, String exp) { return new Case(g, n, sql, exp, Mode.VALUE, true, ""); }
    static Case parse(String g, String n, String sql, String ref) { return new Case(g, n, sql, "", Mode.NO_PARSE_ERROR, true, ref); }

    static List<Case> cases() {
        List<Case> l = new ArrayList<>();
        String M = "Math", S = "String", D = "Date/Time", C = "Cast/Conversion", N = "Case/NULL", O = "Operators", A = "Aggregate", P = "Parser edge cases";
        // ---- Math (n = 3 / 5 / 10 constants, expected computed by hand) ----
        l.add(v(M, "POWER(3,3)", "POWER(3,3)", "27"));
        l.add(v(M, "SQRT(16)", "SQRT(16)", "4"));
        l.add(v(M, "CEIL(5.25)", "CEIL(5.25)", "6"));
        l.add(v(M, "FLOOR(5.75)", "FLOOR(5.75)", "5"));
        l.add(v(M, "ROUND(10/3.0,2)", "ROUND(10/3.0,2)", "3.33"));
        l.add(v(M, "ABS(3-5)", "ABS(3-5)", "2"));
        l.add(v(M, "EXP(0)", "EXP(0)", "1"));
        l.add(v(M, "LOG(EXP(1)) natural log", "LOG(EXP(1))", "1"));
        l.add(v(M, "LOG10(100)", "LOG10(100)", "2"));
        l.add(v(M, "MOD(10,3)", "MOD(10,3)", "1"));
        l.add(v(M, "10 % 3", "10 % 3", "1"));
        l.add(v(M, "SIGN(-7)", "SIGN(-7)", "-1"));
        // ---- String ----
        l.add(v(S, "LEN('SQL Functions')", "LEN('SQL Functions')", "13"));
        l.add(v(S, "ASCII('A')", "ASCII('A')", "65"));
        l.add(v(S, "CHAR(65)", "CHAR(65)", "A"));
        l.add(v(S, "CONCAT", "CONCAT('Hello', ', ', 'World!')", "Hello, World!"));
        l.add(v(S, "SUBSTRING('Database',1,4)", "SUBSTRING('Database', 1, 4)", "Data"));
        l.add(v(S, "UPPER", "UPPER('sql')", "SQL"));
        l.add(v(S, "LOWER", "LOWER('SQL')", "sql"));
        l.add(v(S, "TRIM", "TRIM('   padded   ')", "padded"));
        l.add(v(S, "LTRIM", "LTRIM('  x ')", "x "));
        l.add(v(S, "RTRIM", "RTRIM(' x  ')", " x"));
        l.add(v(S, "REPLACE", "REPLACE('2025-09-19','-','/')", "2025/09/19"));
        l.add(v(S, "LEFT / RIGHT", "LEFT('Database',4) || RIGHT('Database',4)", "Database"));
        l.add(v(S, "|| concatenation", "'a' || 'b' || 'c'", "abc"));
        // ---- Date / time (fixed inputs -> deterministic) ----
        l.add(v(D, "YEAR", "YEAR('2025-09-19')", "2025"));
        l.add(v(D, "MONTH", "MONTH('2025-09-19')", "9"));
        l.add(v(D, "DAY", "DAY('2025-09-19')", "19"));
        l.add(v(D, "DATEADD(DAY,7,..)", "DATEADD(DAY, 7, '2025-09-19')", "2025-09-26"));
        l.add(v(D, "DATEDIFF(DAY,..)", "DATEDIFF(DAY, '2025-01-01', '2025-09-19')", "261"));
        l.add(v(D, "FORMAT(date,'yyyy/MM/dd')", "FORMAT('2025-09-19', 'yyyy/MM/dd')", "2025/09/19"));
        l.add(v(D, "YEAR(CURRENT_DATE) = now", "YEAR(CURRENT_DATE)", String.valueOf(java.time.LocalDate.now().getYear())));
        l.add(v(D, "CURRENT_TIMESTAMP year", "YEAR(CURRENT_TIMESTAMP)", String.valueOf(java.time.LocalDate.now().getYear())));
        // ---- Cast / conversion ----
        l.add(v(C, "CAST('123' AS INTEGER)", "CAST('123' AS INTEGER)", "123"));
        l.add(v(C, "CAST(2 AS DOUBLE)", "CAST(2 AS DOUBLE)", "2"));
        l.add(v(C, "CAST(123.45 AS VARCHAR)", "CAST(123.45 AS VARCHAR)", "123.45"));
        l.add(nul(C, "CAST(NULL AS INTEGER)", "CAST(NULL AS INTEGER)", ""));
        l.add(v(C, "CAST('2025-09-19' AS DATE)", "CAST('2025-09-19' AS DATE)", "2025-09-19"));
        l.add(npe(C, "CAST('' AS INTEGER) must not NPE", "CAST('' AS INTEGER)", "DRIVERS-65315"));
        l.add(npe(C, "CAST('   ' AS INTEGER) must not NPE", "CAST('   ' AS INTEGER)", "DRIVERS-65315"));
        l.add(npe(C, "CAST('NaN' AS DOUBLE) must not NPE", "CAST('NaN' AS DOUBLE)", "DRIVERS-65315"));
        l.add(npe(C, "CAST('   ' AS DATETIME(3)) must not NPE", "CAST('   ' AS DATETIME(3))", "DRIVERS-66756"));
        l.add(nul(C, "NCHAR(65536) out of range -> NULL", "NCHAR(65536)", "DRIVERS-65119"));
        l.add(nul(C, "NCHAR(2147483648) above int -> NULL", "NCHAR(2147483648)", "DRIVERS-67129 (open)"));
        // ---- Case / NULL ----
        l.add(v(N, "CASE WHEN even", "CASE WHEN 4 % 2 = 0 THEN 'Even' ELSE 'Odd' END", "Even"));
        l.add(v(N, "CASE WHEN odd", "CASE WHEN 5 % 2 = 0 THEN 'Even' ELSE 'Odd' END", "Odd"));
        l.add(v(N, "COALESCE", "COALESCE(NULL, 'Fallback Value')", "Fallback Value"));
        l.add(v(N, "ISNULL / IFNULL", "ISNULL(NULL, 'Default Value')", "Default Value"));
        l.add(nul(N, "NULLIF(5,5)", "NULLIF(5,5)", ""));
        l.add(v(N, "NULLIF(5,4)", "NULLIF(5,4)", "5"));
        // ---- Operators ----
        l.add(v(O, "precedence 2+3*4", "2+3*4", "14"));
        l.add(v(O, "parentheses (2+3)*4", "(2+3)*4", "20"));
        l.add(v(O, "unary plus +5", "+5", "5"));
        l.add(v(O, "unary minus -(-5)", "-(-5)", "5"));
        l.add(v(O, "integer division 7/2 (document result)", "7/2", "3"));
        // ---- Aggregate over a VALUES derived table ----
        l.add(v(A, "COUNT/SUM/AVG/MIN/MAX over VALUES",
                "(SELECT COUNT(*) || ',' || SUM(s) || ',' || AVG(s) || ',' || MIN(s) || ',' || MAX(s) FROM (VALUES (1000),(2000),(3000),(4000),(5000)) AS Salaries(s))",
                "5,15000,3000,1000,5000"));
        // ---- Parser edge cases (DRIVERS Core Code bugs) ----
        for (String kw : new String[]{"with", "select", "from", "where", "and", "or", "null", "case", "As", "WITH"}) {
            l.add(parse(P, "IN list, keyword-like literal FIRST: '" + kw + "'", "SELECT [{C}] FROM [{T}] WHERE [{C}] IN ('" + kw + "','only') LIMIT 1", "DRIVERS-67387"));
        }
        l.add(parse(P, "IN list, keyword-like literal second", "SELECT [{C}] FROM [{T}] WHERE [{C}] IN ('only','with') LIMIT 1", "DRIVERS-67387"));
        l.add(parse(P, "NOT IN list, keyword-like literal first", "SELECT [{C}] FROM [{T}] WHERE [{C}] NOT IN ('select','only') LIMIT 1", "DRIVERS-67387"));
        l.add(parse(P, "equality with keyword-like literal", "SELECT [{C}] FROM [{T}] WHERE [{C}] = 'with' LIMIT 1", "DRIVERS-67387"));
        l.add(parse(P, "LIKE with keyword-like literal", "SELECT [{C}] FROM [{T}] WHERE [{C}] LIKE 'select%' LIMIT 1", "DRIVERS-67387"));
        l.add(new Case(P, "quoted \"*\" is a column name, not a wildcard", "SELECT \"*\" FROM [{T}] LIMIT 1", "", Mode.NOT_WILDCARD, true, "DRIVERS-66923 (open)"));
        l.add(parse(P, "ORDER BY +1 (unary plus)", "SELECT [{C}] FROM [{T}] ORDER BY +1 LIMIT 1", "DRIVERS-67050"));
        l.add(parse(P, "WHERE +1 = 1", "SELECT [{C}] FROM [{T}] WHERE +1 = 1 LIMIT 1", "DRIVERS-67050"));
        l.add(parse(P, "GROUP BY with || expression also in select list", "SELECT [{C}] || 'x' AS k, COUNT(*) AS n FROM [{T}] GROUP BY [{C}] || 'x' LIMIT 1", "DRIVERS-66045"));
        l.add(parse(P, "ORDER BY position", "SELECT [{C}] FROM [{T}] ORDER BY 1 LIMIT 1", "DRIVERS-66613"));
        l.add(parse(P, "SELECT * ... ORDER BY position", "SELECT * FROM [{T}] ORDER BY 1 LIMIT 1", "DRIVERS-66443 / 66455"));
        l.add(parse(P, "ORDER BY expression over select-list alias", "SELECT LEN([{C}]) AS k FROM [{T}] ORDER BY k + 1 LIMIT 1", "DRIVERS-67413"));
        l.add(parse(P, "ORDER BY alias of a plain column", "SELECT [{C}] AS k FROM [{T}] ORDER BY k LIMIT 1", "DRIVERS-67322"));
        l.add(parse(P, "scalar subquery in select list, inner alias", "SELECT (SELECT COUNT(*) FROM [{T}] x) AS n FROM [{T}] LIMIT 1", "DRIVERS-67073 / 67219"));
        l.add(parse(P, "NOT IN (subquery) over the same table", "SELECT [{C}] FROM [{T}] WHERE [{C}] NOT IN (SELECT [{C}] FROM [{T}] WHERE [{C}] = 'qa-no-such-value') LIMIT 1", "DRIVERS-62481"));
        l.add(parse(P, "EXISTS subquery", "SELECT [{C}] FROM [{T}] t WHERE EXISTS (SELECT 1 FROM [{T}] u WHERE u.[{C}] = t.[{C}]) LIMIT 1", "DRIVERS-63965 / 66673"));
        l.add(parse(P, "CTE with column list", "WITH cte (a) AS (SELECT [{C}] FROM [{T}]) SELECT a FROM cte LIMIT 1", "DRIVERS-65196"));
                // ---- rewrite checks (from the QA skill's DB workflows) ----
        l.add(parse(P, "reserved words as quoted aliases ([order], [select])", "SELECT [{C}] AS [order], [{C}] AS [select] FROM [{T}] LIMIT 3", "QA skill RW-01"));
        l.add(parse(P, "CASE expression with alias", "SELECT CASE WHEN [{C}] IS NULL THEN 'none' ELSE 'some' END AS Band FROM [{T}] LIMIT 3", "QA skill RW-02"));
        l.add(parse(P, "self-join, table aliased twice", "SELECT a.[{C}] FROM [{T}] a JOIN [{T}] b ON a.[{C}] = b.[{C}] WHERE a.[{C}] IS NOT NULL LIMIT 5", "QA skill RW-07"));
        l.add(parse(P, "BETWEEN on a string column", "SELECT [{C}] FROM [{T}] WHERE [{C}] BETWEEN 'A' AND 'Z' LIMIT 5", "QA skill RW-09"));
        l.add(parse(P, "WHERE 1=1", "SELECT [{C}] FROM [{T}] WHERE 1=1 LIMIT 1", "QA skill S8"));
        l.add(parse(P, "WHERE 1=0 returns no rows", "SELECT [{C}] FROM [{T}] WHERE 1=0", "QA skill S8"));
        l.add(new Case(P, "non-existent column must be rejected", "SELECT NONEXISTENT_COLUMN_XYZ FROM [{T}]", "", Mode.EXPECT_ERROR, true, "QA skill S8"));
        l.add(parse(P, "numeric column + NULL (no error)", "SELECT [{N}] + NULL AS r FROM [{T}] LIMIT 3", "QA skill RW-10"));
        // ---- Alias / CTE (positive, constant data so the expected value is exact) ----
        String AC = "Alias / CTE";
        l.add(full(AC, "CTE, column used in expression", "WITH c AS (SELECT 1 AS a) SELECT a + 1 AS v FROM c", "2"));
        l.add(full(AC, "CTE with column list", "WITH c (x, y) AS (SELECT 2, 3) SELECT x * y AS v FROM c", "6"));
        l.add(full(AC, "two chained CTEs", "WITH a AS (SELECT 5 AS n), b AS (SELECT n * 2 AS m FROM a) SELECT m AS v FROM b", "10"));
        l.add(full(AC, "CTE referenced twice (self-join)", "WITH c AS (SELECT 4 AS n) SELECT x.n + y.n AS v FROM c x JOIN c y ON x.n = y.n", "8"));
        l.add(full(AC, "CTE with aggregate and alias", "WITH c AS (SELECT * FROM (VALUES (1),(2),(3)) AS t(n)) SELECT SUM(n) AS v FROM c", "6"));
        l.add(full(AC, "CTE filtered on its own alias", "WITH c AS (SELECT * FROM (VALUES (1),(2),(3)) AS t(n)) SELECT COUNT(*) AS v FROM c WHERE n > 1", "2"));
        l.add(full(AC, "derived table with column aliases", "SELECT s.a + s.b AS v FROM (SELECT 1 AS a, 2 AS b) AS s", "3"));
        l.add(full(AC, "alias without AS", "SELECT 7 v", "7"));
        l.add(full(AC, "ORDER BY select-list alias", "SELECT n AS k FROM (VALUES (3),(1),(2)) AS t(n) ORDER BY k LIMIT 1", "1"));
        l.add(full(AC, "GROUP BY alias source with alias in select", "SELECT COUNT(*) AS v FROM (VALUES (1),(1),(2)) AS t(n) GROUP BY n ORDER BY v DESC LIMIT 1", "2"));
        l.add(full(AC, "UNION ALL of two aliased selects", "SELECT COUNT(*) AS v FROM (SELECT 1 AS a UNION ALL SELECT 2 AS a) AS u", "2"));
        l.add(parse(AC, "CTE over the table", "WITH c AS (SELECT [{C}] AS k FROM [{T}]) SELECT k FROM c LIMIT 3", "QA: CTE"));
        l.add(parse(AC, "CTE joined to the table by alias", "WITH c AS (SELECT [{C}] AS k FROM [{T}] LIMIT 5) SELECT t.[{C}] FROM [{T}] t JOIN c ON t.[{C}] = c.k LIMIT 3", "QA: CTE"));
        l.add(parse(AC, "table alias in WHERE and ORDER BY", "SELECT t.[{C}] AS k FROM [{T}] AS t WHERE t.[{C}] IS NOT NULL ORDER BY t.[{C}] LIMIT 3", "QA: alias"));
        l.add(parse(AC, "alias in IN subquery", "SELECT a.[{C}] FROM [{T}] a WHERE a.[{C}] IN (SELECT b.[{C}] FROM [{T}] b LIMIT 5) LIMIT 3", "QA: alias"));
        // ---- Negative: must be rejected with a clean SQL-92 style error (never an NPE) ----
        String NG = "Negative (SQL-92)";
        String SX = "SQL-92 syntax";      // syntax errors: no API request may be sent before the statement is rejected
        l.add(new Case(NG, "missing select list", "SELECT FROM [{T}]", "", Mode.EXPECT_ERROR, true, SX));
        l.add(new Case(NG, "missing FROM keyword", "SELECT [{C}] [{T}]", "", Mode.EXPECT_ERROR, true, SX));
        l.add(new Case(NG, "missing table name", "SELECT * FROM", "", Mode.EXPECT_ERROR, true, SX));
        l.add(new Case(NG, "empty WHERE", "SELECT [{C}] FROM [{T}] WHERE", "", Mode.EXPECT_ERROR, true, SX));
        l.add(new Case(NG, "unbalanced parenthesis", "SELECT [{C}] FROM [{T}] WHERE ([{C}] = 'a'", "", Mode.EXPECT_ERROR, true, SX));
        l.add(new Case(NG, "unterminated string literal", "SELECT [{C}] FROM [{T}] WHERE [{C}] = 'abc", "", Mode.EXPECT_ERROR, true, SX));
        l.add(new Case(NG, "trailing comma in select list", "SELECT [{C}], FROM [{T}]", "", Mode.EXPECT_ERROR_GAP, true, SX));
        l.add(new Case(NG, "BETWEEN without AND", "SELECT [{C}] FROM [{T}] WHERE [{C}] BETWEEN 'a'", "", Mode.EXPECT_ERROR, true, SX));
        l.add(new Case(NG, "empty IN list", "SELECT [{C}] FROM [{T}] WHERE [{C}] IN ()", "", Mode.EXPECT_ERROR, true, SX));
        l.add(new Case(NG, "two WHERE clauses", "SELECT [{C}] FROM [{T}] WHERE 1=1 WHERE 1=1", "", Mode.EXPECT_ERROR, true, SX));
        l.add(new Case(NG, "ORDER BY before WHERE", "SELECT [{C}] FROM [{T}] ORDER BY [{C}] WHERE 1=1", "", Mode.EXPECT_ERROR, true, SX));
        l.add(new Case(NG, "unknown table", "SELECT * FROM [qa_no_such_table_xyz]", "", Mode.EXPECT_ERROR, true, "SQL-92 semantic"));
        l.add(new Case(NG, "unknown column in WHERE", "SELECT [{C}] FROM [{T}] WHERE qa_no_such_col = 1", "", Mode.EXPECT_ERROR, true, "SQL-92 semantic"));
        l.add(new Case(NG, "unknown column in ORDER BY", "SELECT [{C}] FROM [{T}] ORDER BY qa_no_such_col", "", Mode.EXPECT_ERROR, true, "SQL-92 semantic"));
        l.add(new Case(NG, "unknown function", "SELECT QA_NO_SUCH_FUNC(1) AS v", "", Mode.EXPECT_ERROR, true, "SQL-92 semantic"));
        l.add(new Case(NG, "ABS with two arguments", "SELECT ABS(1, 2) AS v", "", Mode.EXPECT_ERROR, true, "SQL-92 semantic"));
        l.add(new Case(NG, "non-grouped column with aggregate", "SELECT [{C}], COUNT(*) AS n FROM [{T}]", "", Mode.EXPECT_ERROR, true, "SQL-92 semantic"));
        l.add(new Case(NG, "aggregate in WHERE", "SELECT [{C}] FROM [{T}] WHERE COUNT(*) > 1", "", Mode.EXPECT_ERROR, true, "SQL-92 semantic"));
        l.add(new Case(NG, "ambiguous column in self-join", "SELECT [{C}] FROM [{T}] a JOIN [{T}] b ON a.[{C}] = b.[{C}]", "", Mode.EXPECT_ERROR, true, "SQL-92 semantic"));
        l.add(new Case(NG, "duplicate table alias", "SELECT a.[{C}] FROM [{T}] a JOIN [{T}] a ON a.[{C}] = a.[{C}]", "", Mode.EXPECT_ERROR_GAP, true, "SQL-92 semantic"));
        l.add(new Case(NG, "CTE on an unknown table", "WITH c AS (SELECT * FROM [qa_no_such_table_xyz]) SELECT * FROM c", "", Mode.EXPECT_ERROR, true, "SQL-92 semantic"));
        l.add(new Case(NG, "CTE column-list count mismatch", "WITH c (a, b) AS (SELECT 1) SELECT a FROM c", "", Mode.EXPECT_ERROR, true, "SQL-92 semantic"));
        l.add(new Case(NG, "CTE referenced outside its scope", "SELECT * FROM qa_cte_not_defined", "", Mode.EXPECT_ERROR, true, "SQL-92 semantic"));
        l.add(new Case(NG, "undefined alias reference", "SELECT x.[{C}] FROM [{T}] y", "", Mode.EXPECT_ERROR, true, "SQL-92 semantic"));
        l.add(new Case(NG, "CAST of text to INTEGER", "SELECT CAST('abc' AS INTEGER) AS v", "", Mode.EXPECT_ERROR, true, "SQL-92 data"));
        l.add(new Case(NG, "division by zero", "SELECT 1/0 AS v", "", Mode.EXPECT_ERROR, true, "SQL-92 data"));
        l.add(new Case(NG, "invalid date literal", "SELECT CAST('2025-13-45' AS DATE) AS v", "", Mode.EXPECT_ERROR, true, "SQL-92 data"));
        l.add(new Case(NG, "negative LIMIT", "SELECT [{C}] FROM [{T}] LIMIT -1", "", Mode.EXPECT_ERROR, true, "SQL-92 data"));
        l.addAll(jiraCases());
        return l;
    }

    /** Regression queries taken from DRIVERS bugs (component Core Code - SQLParser). Rows live in JiraCases. */
    static List<Case> jiraCases() {
        List<Case> l = new ArrayList<>();
        for (String row : JiraCases.ROWS) {
            String[] p = row.split("\\s*\\|\\s*", 5);
            if (p.length < 5) continue;
            String[] dia = p[4].trim().split(";");
            String key = p[0].trim(), status = p[1].trim(), title = p[2].trim(), sql = p[3].trim(), exp = dia[0].trim();
            Mode m = Mode.NO_PARSE_ERROR; String ev = "";
            if (exp.startsWith("VALUE=")) { m = Mode.VALUE; ev = exp.substring(6); }
            else if (exp.equals("NULL")) { m = Mode.NULL_RESULT; ev = "NULL"; }
            else if (exp.equals("ERROR")) m = Mode.EXPECT_ERROR;
            else if (exp.equals("NO_NPE")) m = Mode.NO_NPE;
            Case k = new Case(JIRA_GROUP, key + ": " + title, sql, ev, m, true, key + " (" + status + ")");
            for (int i = 1; i < dia.length; i++) {
                String[] kv = dia[i].split("=", 2);
                if (kv[0].equals("on")) k.on = kv[1]; else if (kv[0].equals("off")) k.off = kv[1]; else if (kv[0].equals("fail")) k.failOn = kv[1];
            }
            l.add(k);
        }
        return l;
    }

    static final String JIRA_GROUP = "Jira: SQLParser bugs";

    static final String[] PARSE_MARKERS = {"expected token", "expected column", "syntax error", "unexpected token", "parse error", "parser"};
    static final String[] NPE_MARKERS = {"nullpointer", "null reference", "object reference", "cannot invoke"};
    static final String[] UNSUPPORTED = {"not recognized", "not supported", "unknown function", "unsupported", "invalid function", "is not a function"};

    static boolean has(String m, String[] marks) { String x = m.toLowerCase(); for (String s : marks) if (x.contains(s)) return true; return false; }

    static boolean same(String actual, String expect) {
        if (actual == null) return "NULL".equals(expect);
        String a = actual.trim(), e = expect.trim();
        if (a.equalsIgnoreCase(e)) return true;
        if (e.contains(",") && a.contains(",")) {                      // list of values, e.g. COUNT,SUM,AVG
            String[] x = a.split(",", -1), y = e.split(",", -1);
            if (x.length == y.length) { boolean all = true; for (int i = 0; i < x.length && all; i++) all = same(x[i], y[i]); if (all) return true; }
        }
        String an = a.replaceFirst("(Z|[+-]\\d\\d:\\d\\d)$", "").replace('T', ' ').replaceFirst("\\.0+$", "");
        if (an.equals(e.replace('T', ' '))) return true;              // timestamp with zone / millis vs plain
        try { return new BigDecimal(a).subtract(new BigDecimal(e)).abs().compareTo(new BigDecimal("0.000001")) < 0; } catch (Exception ignored) {}
        if (a.length() >= 10 && e.length() == 10 && a.substring(0, 10).equals(e)) return true;   // date / datetime
        return false;
    }

    /** Runs every case once; adds one TestRecord per case (object = "Functions", category = group). */
    public static void run(Connection c, File log, long wait, String table, String strCol, String version, List<TestRecord> out) {
        run(c, log, wait, table, strCol, null, null, version, new HashSet<>(), () -> false, null, out);
    }

    /** groups: empty = all groups. cancel: polled before every case. out may be a synchronized list read by the UI. */
    public static void run(Connection c, File log, long wait, String table, String strCol, String numCol, String dateCol,
                           String version, Set<String> groups, java.util.function.BooleanSupplier cancel,
                           java.util.function.Consumer<TestRecord> onRecord, List<TestRecord> out) {
        String driver = "";
        try { driver = c.getMetaData().getDriverName().toLowerCase(); } catch (Exception ignored) {}
        for (Case k : cases()) {
            if (cancel.getAsBoolean()) return;
            if (!k.on.isEmpty() && !has(driver, k.on.split("~"))) continue;
            if (!k.off.isEmpty() && has(driver, k.off.split("~"))) continue;
            if (!groups.isEmpty() && !groups.contains(k.group)) continue;
            TestRecord r = TestRecord.of("Functions", k.group, k.name, "");
            r.operation = "SELECT"; r.column = k.group; r.operator = k.ref;
            boolean needsTable = k.full && k.sql.contains("{");
            String miss = null;
            if (needsTable) {
                if ((k.sql.contains("{T}")) && (table == null || table.isEmpty())) miss = "a table";
                else if (k.sql.contains("{C}") && strCol == null) miss = "a string column";
                else if (k.sql.contains("{N}") && numCol == null) miss = "a numeric column";
                else if (k.sql.contains("{D}") && dateCol == null) miss = "a date column";
            }
            if (miss != null) {
                r.query = k.sql; r.status = "WARN"; r.result = "not run";
                r.comments = "Needs " + miss + " in the selected table.";
                emit(out, r, onRecord); continue;
            }
            String sql = k.full ? k.sql.replace("{T}", String.valueOf(table)).replace("{C}", String.valueOf(strCol)).replace("{N}", String.valueOf(numCol)).replace("{D}", String.valueOf(dateCol)) : "SELECT " + k.sql + " AS v";
            Outcome o = exec(c, log, wait, sql);
            if (!k.full && o.error != null && table != null && !table.isEmpty()
                    && !has(o.error, UNSUPPORTED) && o.error.toLowerCase().matches(".*(from|table|expected).*")) {
                sql = "SELECT " + k.sql + " AS v FROM [" + table + "] LIMIT 1";
                o = exec(c, log, wait, sql);
            }
            r.query = sql; r.request = o.request; r.requestCount = o.requests;
            r.result = o.error != null ? "ERROR: " + o.error : (o.rows == 0 ? "0 rows" : "value = " + (o.value == null ? "NULL" : o.value));
            r.actualRows = o.error == null ? o.rows : null;
            String ref = k.ref.isEmpty() ? "" : " Ref: " + k.ref + ".";
            switch (k.mode) {
                case VALUE: case NULL_RESULT:
                    if (o.error != null) {
                        boolean uns = has(o.error, UNSUPPORTED);
                        r.status = uns ? "WARN" : "FAIL";
                        r.comments = (uns ? "Function / syntax not available in the CData dialect (check the provider's function list; MySQL and T-SQL names differ)."
                                          : "Valid SQL was rejected.") + " Expected " + k.expect + "." + ref;
                    } else if (o.rows == 0) {
                        r.status = "WARN"; r.comments = "No row came back (the selected table is empty). Expected " + k.expect + "." + ref;
                    } else {
                        String[] e = k.expect.split("@", 2);       // value, or value@columnName
                        boolean ok = same(o.value, e[0]) && (e.length < 2 || e[1].equalsIgnoreCase(o.label));
                        r.status = ok ? "PASS" : "FAIL";
                        String got = e.length < 2 ? String.valueOf(o.value) : o.value + " in column " + o.label;
                        r.comments = ok ? "Value matches the expected " + k.expect + "." + ref
                                        : "Expected " + k.expect + " but the driver returned " + got + "." + ref;
                    }
                    break;
                case NO_NPE:
                    if (o.error != null && has(o.error, NPE_MARKERS)) { r.status = "FAIL"; r.comments = "Internal null-reference error instead of a value or a clean error." + ref; }
                    else { r.status = "PASS"; r.comments = (o.error != null ? "Clean error (no NPE): " + o.error : "Value returned: " + o.value) + "." + ref; }
                    break;
                case NO_PARSE_ERROR:
                    if (o.error != null && !k.failOn.isEmpty() && has(o.error, k.failOn.split("~"))) { r.status = "FAIL"; r.comments = "Valid SQL failed with the error this ticket fixed: " + o.error + "." + ref; }
                    else if (o.error != null && has(o.error, PARSE_MARKERS)) { r.status = "FAIL"; r.comments = "Parser rejected valid SQL before any API call." + ref; }
                    else if (o.error != null && has(o.error, NPE_MARKERS)) { r.status = "FAIL"; r.comments = "Internal null-reference error." + ref; }
                    else if (o.error != null && has(o.error, UNSUPPORTED)) { r.status = "WARN"; r.comments = "Syntax not supported by the CData engine (not a parser crash)." + ref; }
                    else { r.status = "PASS"; r.comments = "Parsed and executed" + (o.error != null ? " (API / data error is not a parser problem: " + o.error + ")" : " (" + o.rows + " row(s))") + "." + ref; }
                    break;
                case EXPECT_ERROR: case EXPECT_ERROR_GAP:
                    if (o.error == null) {
                        boolean gap = k.mode == Mode.EXPECT_ERROR_GAP;
                        r.status = gap ? "WARN" : "FAIL";
                        r.comments = (gap ? "Accepted although SQL-92 rejects it; no developer decision on this yet." : "The statement was accepted but must be rejected with an error.") + ref;
                    }
                    else if (has(o.error, NPE_MARKERS)) { r.status = "FAIL"; r.comments = "Rejected with an internal null-reference error instead of a clean message: " + o.error + "." + ref; }
                    else if (o.error.trim().isEmpty() || o.error.trim().equalsIgnoreCase("null")) { r.status = "FAIL"; r.comments = "Rejected with an empty error message; a proper SQL error text is expected." + ref; }
                    else { r.status = "PASS"; r.comments = "Rejected with the expected error: " + o.error + "." + ref; }
                    break;
                case NOT_WILDCARD:
                    if (o.error == null && o.cols > 1) { r.status = "FAIL"; r.comments = "Quoted \"*\" was expanded to " + o.cols + " columns (treated as a wildcard)." + ref; }
                    else { r.status = "PASS"; r.comments = (o.error != null ? "Rejected as an unknown column: " + o.error : "Returned " + o.cols + " column(s)") + "." + ref; }
                    break;
            }
            emit(out, r, onRecord);
        }
    }

    static void emit(List<TestRecord> out, TestRecord r, java.util.function.Consumer<TestRecord> onRecord) {
        if (onRecord != null) try { onRecord.accept(r); } catch (Exception ignored) {}
        out.add(r);
    }

    static class Outcome { String value, label, error, request = ""; int rows, cols, requests; }

    static Outcome exec(Connection c, File log, long wait, String sql) {
        Outcome o = new Outcome();
        long from = log.length();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            o.cols = rs.getMetaData().getColumnCount();
            o.label = rs.getMetaData().getColumnLabel(1);
            while (rs.next()) { if (o.rows == 0) o.value = rs.getString(1); o.rows++; }
        } catch (Exception e) { o.error = StaticDriverTester.msg(e); }
        List<String> reqs = StaticDriverTester.captureRequests(log, from, wait);
        o.request = String.join("\n\n", reqs); o.requests = reqs.size();
        return o;
    }
}
