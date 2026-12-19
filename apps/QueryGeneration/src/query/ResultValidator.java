package query;

import java.util.*;
import java.util.regex.*;

/**
 * Validates that every row in a result set actually satisfies the WHERE clause
 * of the SQL that produced it. Returns null on success, or a description of
 * the first violation found.
 */
public class ResultValidator {

    private static final int MAX_CHECK = 150;

    /** Verdict of a full validation pass. */
    public static class Verdict {
        public final String status;  // PASS | WARN | FAIL
        public final String message;
        public Verdict(String status, String message) { this.status = status; this.message = message; }
    }

    /**
     * Validate a filtered SELECT against the SELECT * baseline. Beyond checking
     * that returned rows satisfy the WHERE, this computes the EXPECTED matching
     * rows from the baseline so it can catch a driver that dropped a criterion
     * (too many rows) or sent an incomplete request (too few / zero rows).
     *
     * @param actualTotal      full row count the driver returned (not just the sample)
     * @param sampleRows       first few returned rows (for per-row WHERE checking)
     * @param baseCols         baseline column names
     * @param baseRows         baseline rows (the SELECT * snapshot)
     * @param baselineComplete true when baseRows is the entire table
     */
    public static Verdict validateFull(String sql, List<String> resultCols, List<String[]> sampleRows,
                                       int actualTotal, List<String> baseCols, List<String[]> baseRows,
                                       boolean baselineComplete) {
        // Aggregate / DISTINCT query → validate the computed values against the table.
        if (isAggregateQuery(sql) && baseRows != null && baseCols != null) {
            return validateAggregate(sql, sampleRows, actualTotal, baseCols, baseRows);
        }

        // ORDER BY: verify the returned rows are actually sorted as requested.
        List<OrderKey> order = parseOrderBy(sql);
        if (!order.isEmpty() && sampleRows != null) {
            String orderViolation = checkOrder(order, resultCols, sampleRows);
            if (orderViolation != null) return new Verdict("FAIL", orderViolation);
        }

        // LIMIT / TOP / OFFSET: verify the returned row count matches the page the
        // driver should have produced, not just "some rows came back".
        int[] paging = parseLimitOffset(sql);
        int pgLimit = paging[0], pgOffset = paging[1];
        boolean paged = pgLimit >= 0 || pgOffset >= 0;

        String where = extractWhere(sql);

        // No WHERE → plain SELECT * (possibly with ORDER BY, already verified above).
        if (where == null || where.isBlank()) {
            if (paged && baselineComplete && baseRows != null) {
                int total = baseRows.size();
                int expectedPaged = pagedCount(total, pgLimit, pgOffset);
                if (actualTotal != expectedPaged) {
                    return new Verdict("FAIL", "LIMIT/OFFSET mismatch: expected " + expectedPaged
                        + " row(s) (table has " + total + " row(s), offset=" + Math.max(pgOffset, 0)
                        + (pgLimit >= 0 ? ", limit=" + pgLimit : "") + ") but the driver returned " + actualTotal);
                }
                return actualTotal == 0
                    ? new Verdict("PASS", "0 rows — correct for this LIMIT/OFFSET (table has " + total + " row(s))")
                    : new Verdict("PASS", actualTotal + " rows — matches the expected page size ("
                        + total + " row(s) in the table)");
            }
            if (actualTotal == 0) return new Verdict("WARN", "0 rows — table appears empty");
            return new Verdict("PASS", actualTotal + " rows"
                + (order.isEmpty() ? "" : " — correctly ordered"));
        }

        List<List<Condition>> orGroups;
        try { orGroups = parsePredicate(where); } catch (Exception e) { orGroups = null; }
        if (orGroups == null || orGroups.isEmpty()) {
            // Unparseable filter — fall back to the lenient count-only judgement.
            return actualTotal == 0
                ? new Verdict("WARN", "0 rows — no data matched (filter not verifiable)")
                : new Verdict("PASS", actualTotal + " rows");
        }

        // 1) Every returned sample row must satisfy the filter (no false-positive rows).
        if (sampleRows != null) {
            int limit = Math.min(sampleRows.size(), MAX_CHECK);
            for (int i = 0; i < limit; i++) {
                String[] row = sampleRows.get(i);
                if (!matches(orGroups, resultCols, row)) {
                    return new Verdict("FAIL", "Row " + (i + 1)
                        + " does not satisfy the WHERE clause — filter not fully applied by the driver: "
                        + filteredRowRepr(sql, resultCols, row));
                }
            }
        }

        // 2) Compare the actual count against what the baseline says should match.
        if (baselineComplete && baseRows != null && baseCols != null) {
            int expected = 0;
            for (String[] br : baseRows) if (matches(orGroups, baseCols, br)) expected++;

            if (paged) {
                int expectedPaged = pagedCount(expected, pgLimit, pgOffset);
                if (actualTotal == expectedPaged) {
                    return new Verdict("PASS", actualTotal + " rows — matches the paged expectation ("
                        + expected + " row(s) in the table match this filter, LIMIT/OFFSET applied correctly)");
                }
                return new Verdict("FAIL", "Expected " + expectedPaged + " row(s) after LIMIT/OFFSET ("
                    + expected + " row(s) in the table match this filter) but the driver returned " + actualTotal);
            }

            if (actualTotal == expected) {
                return actualTotal == 0
                    ? new Verdict("PASS", "0 rows — correct: no row in the table matches this filter")
                    : new Verdict("PASS", actualTotal + " rows — matches the " + expected + " expected from the table");
            }
            if (actualTotal == 0) {
                return new Verdict("FAIL", "Filter matches " + expected
                    + " row(s) in the table but the driver returned 0 — driver likely sent an incorrect request");
            }
            if (actualTotal < expected) {
                return new Verdict("FAIL", "Expected " + expected + " row(s) for this filter but the driver returned "
                    + actualTotal + " — some criteria may have been dropped from the request");
            }
            return new Verdict("FAIL", "Driver returned " + actualTotal + " row(s) but only " + expected
                + " match the filter — the filter was not fully applied");
        }

        // 3) Baseline incomplete (large table) — cannot compute exact expected count.
        if (actualTotal == 0) {
            return new Verdict("WARN", "0 rows — table exceeds the baseline sample, cannot confirm whether data should match");
        }
        return new Verdict("PASS", actualTotal + " rows (sample satisfies the filter; exact count unverified — large table)");
    }

    /**
     * Number of baseline rows that satisfy the query's WHERE clause, or null when
     * it cannot be computed (no WHERE, unparseable filter, aggregate query).
     * Only meaningful when the baseline holds the entire table.
     */
    public static Integer expectedCount(String sql, List<String> baseCols, List<String[]> baseRows) {
        if (baseRows == null || baseCols == null || isAggregateQuery(sql)) return null;
        String where = extractWhere(sql);
        if (where == null || where.isBlank()) return null;
        try {
            List<List<Condition>> groups = parsePredicate(where);
            if (groups == null || groups.isEmpty()) return null;
            int n = 0;
            for (String[] r : baseRows) if (matches(groups, baseCols, r)) n++;
            return n;
        } catch (Exception e) { return null; }
    }

    /**
     * Validate a round-trip SELECT that immediately follows an INSERT/UPDATE/DELETE
     * in the same query list. The pre-write baseline can't judge these (the row
     * either didn't exist yet or had different values), so this skips the
     * baseline-diff comparison entirely and instead checks driver-write semantics:
     * after INSERT/UPDATE the written row must be readable back; after DELETE it
     * must no longer be readable.
     */
    public static Verdict validateRoundTrip(String writeOp, String sql, List<String> resultCols,
                                            List<String[]> sampleRows, int actualTotal) {
        if ("DELETE".equalsIgnoreCase(writeOp)) {
            return actualTotal == 0
                ? new Verdict("PASS", "0 rows — round-trip verified: row no longer readable after DELETE")
                : new Verdict("FAIL", "Round-trip failed: " + actualTotal
                    + " row(s) still readable after DELETE — the row may not have actually been removed");
        }

        // INSERT / UPDATE: the written row must come back, and must actually satisfy
        // the WHERE clause used to look it up (not just "some rows came back").
        String where = extractWhere(sql);
        List<List<Condition>> orGroups = null;
        if (where != null && !where.isBlank()) {
            try { orGroups = parsePredicate(where); } catch (Exception ignored) {}
        }
        if (actualTotal == 0) {
            return new Verdict("FAIL", "Round-trip failed: written row not found via SELECT after "
                + writeOp + " — the write may have failed silently or the value was not persisted");
        }
        if (orGroups != null && !orGroups.isEmpty() && sampleRows != null) {
            int limit = Math.min(sampleRows.size(), MAX_CHECK);
            for (int i = 0; i < limit; i++) {
                if (!matches(orGroups, resultCols, sampleRows.get(i))) {
                    return new Verdict("FAIL", "Round-trip failed: row " + (i + 1)
                        + " read back after " + writeOp + " does not have the written value(s): "
                        + filteredRowRepr(sql, resultCols, sampleRows.get(i)));
                }
            }
        }
        return new Verdict("PASS", actualTotal + " row(s) — round-trip verified: written value(s) readable after "
            + writeOp);
    }

    /** Legacy per-row check kept for callers that only have a result sample. */
    public static String validate(String sql, List<String> columns, List<String[]> rows) {
        if (rows == null || rows.isEmpty()) return null;
        String where = extractWhere(sql);
        if (where == null || where.isBlank()) return null;

        List<List<Condition>> orGroups;
        try { orGroups = parsePredicate(where); } catch (Exception e) { return null; }
        if (orGroups == null || orGroups.isEmpty()) return null;

        int limit = Math.min(rows.size(), MAX_CHECK);
        for (int i = 0; i < limit; i++) {
            String[] row = rows.get(i);
            if (!matches(orGroups, columns, row)) {
                return "WHERE violated at row " + (i + 1) + ": " + filteredRowRepr(sql, columns, row);
            }
        }
        return null;
    }

    /** True when the row satisfies the predicate (any OR-group whose conditions all hold). */
    private static boolean matches(List<List<Condition>> orGroups, List<String> columns, String[] row) {
        for (List<Condition> group : orGroups) {
            boolean all = true;
            for (Condition c : group) {
                int idx = colIdx(columns, c.col);
                if (idx < 0 || idx >= row.length) continue; // column not in result — can't refute
                if (!c.test(row[idx])) { all = false; break; }
            }
            if (all) return true;
        }
        return false;
    }

    private static String rowRepr(List<String> cols, String[] row) {
        StringBuilder sb = new StringBuilder("{");
        int n = Math.min(cols.size(), row.length);
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(", ");
            sb.append(cols.get(i)).append("=").append(repr(row[i]));
        }
        return sb.append("}").toString();
    }

    /**
     * Human-readable row dump for a WHERE-violation message: only the columns the
     * filter actually references, one "name: value" pair per line, instead of every
     * column in the row (some objects have 100+, which buries the relevant fields).
     */
    private static String filteredRowRepr(String sql, List<String> cols, String[] row) {
        List<String> wanted = filterColumns(sql);
        if (wanted.isEmpty()) return rowRepr(cols, row);

        StringBuilder sb = new StringBuilder("\n");
        for (String col : wanted) {
            int idx = colIdx(cols, col);
            String val = (idx >= 0 && idx < row.length) ? repr(row[idx]) : "(not in result)";
            sb.append("    ").append(col).append(": ").append(val).append("\n");
        }
        return sb.toString();
    }

    /** Column names referenced anywhere in the WHERE clause. */
    public static List<String> filterColumns(String sql) {
        List<String> out = new ArrayList<>();
        String where = extractWhere(sql);
        if (where == null || where.isBlank()) return out;
        try {
            for (List<Condition> group : parsePredicate(where))
                for (Condition c : group) if (!out.contains(c.col)) out.add(c.col);
        } catch (Exception ignored) {}
        return out;
    }

    /** Literal values compared against in the WHERE clause. */
    public static List<String> filterValues(String sql) {
        List<String> out = new ArrayList<>();
        String where = extractWhere(sql);
        if (where == null || where.isBlank()) return out;
        try {
            for (List<Condition> group : parsePredicate(where))
                for (Condition c : group) {
                    if (c.list != null) out.addAll(c.list);
                    else if (c.rhs != null) for (String p : c.rhs.split("\0")) if (!p.isBlank()) out.add(p);
                }
        } catch (Exception ignored) {}
        return out;
    }

    // ── WHERE extraction ──────────────────────────────────────────────────────

    public static String extractWhere(String sql) {
        sql = sql.strip().replaceAll(";\\s*$", "");
        String up = sql.toUpperCase();
        int wi = wordIdx(up, "WHERE", 0);
        if (wi < 0) return null;
        int from = wi + 5;
        int end = sql.length();
        for (String kw : new String[]{"ORDER BY", "GROUP BY", "HAVING", "LIMIT"}) {
            int ki = wordIdx(up, kw, from);
            if (ki >= 0 && ki < end) end = ki;
        }
        return sql.substring(from, end).strip();
    }

    private static int wordIdx(String s, String kw, int from) {
        int i = s.indexOf(kw, from);
        while (i >= 0) {
            boolean okBefore = i == 0 || !Character.isLetterOrDigit(s.charAt(i - 1));
            boolean okAfter  = i + kw.length() >= s.length()
                               || !Character.isLetterOrDigit(s.charAt(i + kw.length()));
            if (okBefore && okAfter) return i;
            i = s.indexOf(kw, i + 1);
        }
        return -1;
    }

    // ── LIMIT / TOP / OFFSET validation ─────────────────────────────────────────

    /** Returns {limit, offset}, either -1 if not present in the query. */
    static int[] parseLimitOffset(String sql) {
        String s = sql.strip().replaceAll(";\\s*$", "");
        int limit = -1, offset = -1;
        Matcher ml = Pattern.compile("(?i)\\bLIMIT\\s+(\\d+)").matcher(s);
        if (ml.find()) limit = Integer.parseInt(ml.group(1));
        Matcher mt = Pattern.compile("(?i)\\bTOP\\s+(\\d+)").matcher(s);
        if (limit < 0 && mt.find()) limit = Integer.parseInt(mt.group(1));
        Matcher mo = Pattern.compile("(?i)\\bOFFSET\\s+(\\d+)").matcher(s);
        if (mo.find()) offset = Integer.parseInt(mo.group(1));
        return new int[]{limit, offset};
    }

    /** Row count expected after applying OFFSET then LIMIT to a set of `total` matches. */
    static int pagedCount(int total, int limit, int offset) {
        int remaining = Math.max(0, total - Math.max(offset, 0));
        return limit >= 0 ? Math.min(remaining, limit) : remaining;
    }

    // ── ORDER BY validation ─────────────────────────────────────────────────────

    static class OrderKey {
        final String col; final boolean desc;
        OrderKey(String col, boolean desc) { this.col = col; this.desc = desc; }
    }

    /** Parse the ORDER BY column list (col + ASC/DESC), stopping at LIMIT. */
    static List<OrderKey> parseOrderBy(String sql) {
        List<OrderKey> keys = new ArrayList<>();
        if (sql == null) return keys;
        String s = sql.strip().replaceAll(";\\s*$", "");
        String up = s.toUpperCase();
        int oi = wordIdx(up, "ORDER BY", 0);
        if (oi < 0) return keys;
        int from = oi + 8;
        int end = s.length();
        int li = wordIdx(up, "LIMIT", from);
        if (li >= 0) end = li;
        String clause = s.substring(from, end).strip();
        for (String part : clause.split(",")) {
            String[] toks = part.trim().split("\\s+");
            if (toks.length == 0 || toks[0].isBlank()) continue;
            String col = col(toks[0]);
            boolean desc = toks.length > 1 && toks[1].equalsIgnoreCase("DESC");
            keys.add(new OrderKey(col, desc));
        }
        return keys;
    }

    /** Returns a violation description if the rows are not in the requested order, else null. */
    private static String checkOrder(List<OrderKey> keys, List<String> columns, List<String[]> rows) {
        int limit = Math.min(rows.size(), MAX_CHECK);
        for (int i = 1; i < limit; i++) {
            String[] prev = rows.get(i - 1), cur = rows.get(i);
            for (OrderKey k : keys) {
                int idx = colIdx(columns, k.col);
                if (idx < 0 || idx >= prev.length || idx >= cur.length) break; // column not selected
                int c = cmpVals(prev[idx], cur[idx]);
                if (c == 0) continue;              // tie on this key → next key decides
                boolean wrong = k.desc ? c < 0 : c > 0;
                if (wrong) {
                    return "ORDER BY " + k.col + " " + (k.desc ? "DESC" : "ASC")
                        + " violated: row " + i + " (" + repr(prev[idx]) + ") precedes row "
                        + (i + 1) + " (" + repr(cur[idx]) + ") — driver did not sort correctly";
                }
                break; // this key decided the pair
            }
        }
        return null;
    }

    /** Numeric-aware comparison, NULL/empty sorts first. */
    private static int cmpVals(String a, String b) {
        boolean ae = a == null || a.isEmpty(), be = b == null || b.isEmpty();
        if (ae && be) return 0;
        if (ae) return -1;
        if (be) return 1;
        try { return Double.compare(Double.parseDouble(a), Double.parseDouble(b)); }
        catch (NumberFormatException e) { return a.compareToIgnoreCase(b); }
    }

    // ── Aggregate / DISTINCT validation ─────────────────────────────────────────

    static class Agg {
        final String func; final boolean distinct; final String col;
        Agg(String func, boolean distinct, String col) { this.func = func; this.distinct = distinct; this.col = col; }
        String label() { return func + "(" + (distinct ? "DISTINCT " : "") + col + ")"; }
    }

    static boolean isAggregateQuery(String sql) {
        String sl = extractSelectList(sql);
        if (sl == null) return false;
        String up = sl.toUpperCase();
        return up.startsWith("DISTINCT ")
            || up.matches("(?s).*\\b(COUNT|SUM|AVG|MIN|MAX)\\s*\\(.*");
    }

    /** SELECT list text between SELECT and the top-level FROM. */
    static String extractSelectList(String sql) {
        if (sql == null) return null;
        String s = sql.strip().replaceAll(";\\s*$", "");
        String up = s.toUpperCase();
        int si = wordIdx(up, "SELECT", 0);
        if (si < 0) return null;
        int from = si + 6;
        int depth = 0; boolean inQ = false;
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inQ) { if (c == '\'') inQ = false; continue; }
            if (c == '\'') { inQ = true; continue; }
            if (c == '(') depth++;
            else if (c == ')') depth--;
            else if (depth == 0 && up.regionMatches(i, " FROM ", 0, 6)) return s.substring(from, i).strip();
        }
        return null;
    }

    private static Verdict validateAggregate(String sql, List<String[]> sampleRows,
                                             int actualTotal, List<String> baseCols, List<String[]> baseRows) {
        // Apply the query's WHERE (if any) to the table before aggregating.
        List<String[]> rows = baseRows;
        String where = extractWhere(sql);
        if (where != null && !where.isBlank()) {
            try {
                List<List<Condition>> og = parsePredicate(where);
                if (og != null && !og.isEmpty()) {
                    List<String[]> f = new ArrayList<>();
                    for (String[] br : baseRows) if (matches(og, baseCols, br)) f.add(br);
                    rows = f;
                }
            } catch (Exception ignored) {}
        }

        String selectList = extractSelectList(sql);
        if (selectList == null) return new Verdict("PASS", actualTotal + " rows");

        // SELECT DISTINCT [col] — validate the distinct value count.
        if (selectList.toUpperCase().startsWith("DISTINCT ")) {
            String cn = col(selectList.substring(9).trim());
            int idx = colIdx(baseCols, cn);
            if (idx < 0) return new Verdict("PASS", actualTotal + " rows (DISTINCT — column not in table, unverified)");
            java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
            for (String[] r : rows) set.add(idx < r.length && r[idx] != null ? r[idx] : "");
            int expected = set.size();
            return actualTotal == expected
                ? new Verdict("PASS", actualTotal + " distinct value(s) — matches the table")
                : new Verdict("FAIL", "DISTINCT " + cn + " returned " + actualTotal
                    + " value(s) but the table has " + expected);
        }

        // GROUP BY: one result row per group. Recompute each aggregate within the
        // group (baseline rows sharing the grouping-column values), not over the
        // whole table.
        List<String> groupCols = extractGroupBy(sql);
        if (groupCols != null && !groupCols.isEmpty()) {
            return validateGroupBy(splitTopComma(selectList), parseAggregates(selectList),
                                   sampleRows, rows, baseCols);
        }

        // Scalar aggregates: single result row, columns positionally match SELECT items.
        List<Agg> aggs = parseAggregates(selectList);
        if (aggs.isEmpty()) return new Verdict("PASS", actualTotal + " rows");
        if (sampleRows == null || sampleRows.isEmpty()) return new Verdict("WARN", "aggregate query returned no row");
        String[] rrow = sampleRows.get(0);

        int checked = 0;
        for (int i = 0; i < aggs.size() && i < rrow.length; i++) {
            Agg a = aggs.get(i);
            String exp = computeAggregate(a, rows, baseCols);
            if (exp == null) continue; // column missing or non-numeric SUM/AVG — skip
            if (!aggEquals(a.func, exp, rrow[i])) {
                return new Verdict("FAIL", a.label() + " = " + repr(rrow[i])
                    + " but the table gives " + repr(exp));
            }
            checked++;
        }
        return checked == 0
            ? new Verdict("PASS", "aggregate returned (values unverifiable)")
            : new Verdict("PASS", "aggregates match the table (" + checked + " checked)");
    }

    /** Parse the GROUP BY column list, stopping at HAVING/ORDER BY/LIMIT. */
    static List<String> extractGroupBy(String sql) {
        List<String> cols = new ArrayList<>();
        if (sql == null) return cols;
        String s = sql.strip().replaceAll(";\\s*$", "");
        String up = s.toUpperCase();
        int gi = wordIdx(up, "GROUP BY", 0);
        if (gi < 0) return cols;
        int from = gi + 8;
        int end = s.length();
        for (String kw : new String[]{"HAVING", "ORDER BY", "LIMIT"}) {
            int ki = wordIdx(up, kw, from);
            if (ki >= 0 && ki < end) end = ki;
        }
        for (String part : s.substring(from, end).split(",")) {
            String c = col(part.trim());
            if (!c.isBlank()) cols.add(c);
        }
        return cols;
    }

    /**
     * Validate a GROUP BY result: for each returned group row, rebuild the group's
     * baseline subset from the grouping-column values and recompute each aggregate.
     */
    private static Verdict validateGroupBy(List<String> selItems, List<Agg> aggs,
                                           List<String[]> resultRows, List<String[]> rows,
                                           List<String> baseCols) {
        if (resultRows == null || resultRows.isEmpty())
            return new Verdict("WARN", "GROUP BY query returned no rows");

        // Non-aggregate SELECT positions are the grouping keys: map position -> baseline col index.
        java.util.LinkedHashMap<Integer, Integer> groupPos = new java.util.LinkedHashMap<>();
        for (int i = 0; i < selItems.size(); i++) {
            if (i < aggs.size() && aggs.get(i) != null) continue; // aggregate column
            int bi = colIdx(baseCols, col(selItems.get(i).trim()));
            groupPos.put(i, bi); // -1 if the key column is not present in the baseline
        }

        int checked = 0;
        for (String[] rrow : resultRows) {
            List<String[]> grp = new ArrayList<>();
            boolean keyResolvable = true;
            for (String[] br : rows) {
                boolean same = true;
                for (var e : groupPos.entrySet()) {
                    int pos = e.getKey(), bi = e.getValue();
                    if (bi < 0) { keyResolvable = false; same = false; break; }
                    String rv = pos < rrow.length ? rrow[pos] : null;
                    String bv = bi  < br.length   ? br[bi]    : null;
                    if (!eqVal(rv, bv)) { same = false; break; }
                }
                if (same) grp.add(br);
            }
            if (!keyResolvable || grp.isEmpty()) continue; // cannot verify this group — skip

            for (int i = 0; i < aggs.size() && i < rrow.length; i++) {
                Agg a = aggs.get(i);
                if (a == null) continue;
                String exp = computeAggregate(a, grp, baseCols);
                if (exp == null) continue;
                if (!aggEquals(a.func, exp, rrow[i])) {
                    return new Verdict("FAIL", a.label() + " for group " + groupKeyLabel(groupPos, rrow)
                        + " = " + repr(rrow[i]) + " but the table gives " + repr(exp));
                }
                checked++;
            }
        }
        return checked == 0
            ? new Verdict("PASS", resultRows.size() + " group(s) returned (values unverifiable)")
            : new Verdict("PASS", "GROUP BY aggregates match the table ("
                + checked + " checked across " + resultRows.size() + " group(s))");
    }

    /** Null/empty-equivalent, case-insensitive value equality. */
    private static boolean eqVal(String a, String b) {
        boolean ae = a == null || a.isEmpty(), be = b == null || b.isEmpty();
        if (ae || be) return ae && be;
        return a.equalsIgnoreCase(b);
    }

    private static String groupKeyLabel(java.util.LinkedHashMap<Integer, Integer> groupPos, String[] rrow) {
        List<String> parts = new ArrayList<>();
        for (Integer pos : groupPos.keySet())
            parts.add(repr(pos < rrow.length ? rrow[pos] : null));
        return "[" + String.join(", ", parts) + "]";
    }

    private static List<Agg> parseAggregates(String selectList) {
        List<Agg> out = new ArrayList<>();
        Pattern p = Pattern.compile("(?i)^\\s*(COUNT|SUM|AVG|MIN|MAX)\\s*\\(\\s*(DISTINCT\\s+)?(.+?)\\s*\\)");
        for (String item : splitTopComma(selectList)) {
            Matcher m = p.matcher(item.trim());
            if (m.find()) {
                String arg = m.group(3).trim();
                out.add(new Agg(m.group(1).toUpperCase(), m.group(2) != null, "*".equals(arg) ? "*" : col(arg)));
            } else {
                out.add(null); // non-aggregate select item — keep positions aligned
            }
        }
        // Drop trailing nulls but keep alignment for leading/middle by replacing with skip markers.
        List<Agg> aligned = new ArrayList<>();
        for (Agg a : out) aligned.add(a);
        return aligned.stream().anyMatch(java.util.Objects::nonNull)
            ? aligned : new ArrayList<>();
    }

    private static List<String> splitTopComma(String s) {
        List<String> parts = new ArrayList<>();
        int depth = 0; boolean inQ = false; int start = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inQ) { if (c == '\'') inQ = false; continue; }
            if (c == '\'') { inQ = true; continue; }
            if (c == '(') depth++;
            else if (c == ')') depth--;
            else if (c == ',' && depth == 0) { parts.add(s.substring(start, i)); start = i + 1; }
        }
        parts.add(s.substring(start));
        return parts;
    }

    private static String computeAggregate(Agg a, List<String[]> rows, List<String> baseCols) {
        if (a == null) return null;
        if ("COUNT".equals(a.func) && "*".equals(a.col)) return String.valueOf(rows.size());
        int idx = colIdx(baseCols, a.col);
        if (idx < 0) return null;

        List<String> vals = new ArrayList<>();
        for (String[] r : rows) {
            String v = idx < r.length ? r[idx] : null;
            if (v != null && !v.isEmpty()) vals.add(v);
        }
        switch (a.func) {
            case "COUNT" -> {
                if (a.distinct) return String.valueOf(new java.util.LinkedHashSet<>(vals).size());
                return String.valueOf(vals.size());
            }
            case "MIN", "MAX" -> {
                if (vals.isEmpty()) return null;
                String best = vals.get(0);
                for (String v : vals) {
                    int c = cmpVals(v, best);
                    if ("MIN".equals(a.func) ? c < 0 : c > 0) best = v;
                }
                return best;
            }
            case "SUM", "AVG" -> {
                double sum = 0; int n = 0;
                for (String v : vals) {
                    try { sum += Double.parseDouble(v); n++; }
                    catch (NumberFormatException e) { return null; } // non-numeric → cannot verify
                }
                if ("SUM".equals(a.func)) return trimNum(sum);
                return n == 0 ? null : trimNum(sum / n);
            }
        }
        return null;
    }

    private static String trimNum(double d) {
        if (d == Math.rint(d) && !Double.isInfinite(d)) return String.valueOf((long) d);
        return String.valueOf(d);
    }

    private static boolean aggEquals(String func, String expected, String got) {
        if (got == null) got = "";
        switch (func) {
            case "COUNT" -> {
                try { return Long.parseLong(expected.trim()) == Long.parseLong(got.trim()); }
                catch (NumberFormatException e) { return expected.equals(got); }
            }
            case "SUM", "AVG" -> {
                try {
                    double e = Double.parseDouble(expected), g = Double.parseDouble(got);
                    return Math.abs(e - g) <= 1e-4 * Math.max(1.0, Math.abs(e));
                } catch (NumberFormatException ex) { return expected.equalsIgnoreCase(got); }
            }
            default -> { // MIN / MAX
                return cmpVals(expected, got) == 0 || expected.equalsIgnoreCase(got);
            }
        }
    }

    // ── Condition parsing ─────────────────────────────────────────────────────

    /** Parse into disjunctive form: a list of OR-groups, each an AND-list of conditions. */
    static List<List<Condition>> parsePredicate(String where) {
        List<List<Condition>> groups = new ArrayList<>();
        // Strip wrapping parens first so a fully-parenthesised OR splits correctly,
        // e.g. "([Id] = 'a' OR [Id] = 'b')" → two OR groups, not one bad condition.
        for (String orPart : splitTop(stripParens(where.strip()), " OR ", 4)) {
            List<Condition> conds = parse(stripParens(orPart.strip()));
            if (!conds.isEmpty()) groups.add(conds);
        }
        return groups;
    }

    private static String stripParens(String s) {
        s = s.strip();
        while (s.startsWith("(") && s.endsWith(")")) {
            // Only strip when the outer parens wrap the whole expression.
            int depth = 0; boolean wraps = true;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '(') depth++;
                else if (c == ')') { depth--; if (depth == 0 && i < s.length() - 1) { wraps = false; break; } }
            }
            if (wraps) s = s.substring(1, s.length() - 1).strip(); else break;
        }
        return s;
    }

    static List<Condition> parse(String where) {
        List<Condition> out = new ArrayList<>();
        for (String part : splitTop(where, " AND ", 5)) {
            Condition c = parseOne(part.strip());
            if (c != null) out.add(c);
        }
        return out;
    }

    /** Split on a top-level keyword (not inside parentheses or quotes). */
    private static List<String> splitTop(String s, String kw, int kwLen) {
        List<String> parts = new ArrayList<>();
        String up = s.toUpperCase();
        int depth = 0; boolean inQ = false; int start = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inQ) { if (c == '\'') inQ = false; continue; }
            if (c == '\'') { inQ = true; continue; }
            if (c == '(') { depth++; continue; }
            if (c == ')') { depth--; continue; }
            if (depth == 0 && up.regionMatches(i, kw, 0, kwLen)) {
                parts.add(s.substring(start, i).strip());
                i += kwLen; start = i; i--;
            }
        }
        parts.add(s.substring(start).strip());
        return parts;
    }

    private static Condition parseOne(String expr) {
        expr = expr.replaceAll("\\s+", " ").strip();
        Matcher m;

        m = Pattern.compile("^(.+?)\\s+IS\\s+NOT\\s+NULL$", Pattern.CASE_INSENSITIVE).matcher(expr);
        if (m.matches()) return new Condition(col(m.group(1)), "IS NOT NULL", null, null);

        m = Pattern.compile("^(.+?)\\s+IS\\s+NULL$", Pattern.CASE_INSENSITIVE).matcher(expr);
        if (m.matches()) return new Condition(col(m.group(1)), "IS NULL", null, null);

        m = Pattern.compile("^(.+?)\\s+NOT\\s+IN\\s*\\((.+)\\)\\s*$", Pattern.CASE_INSENSITIVE).matcher(expr);
        if (m.matches()) return new Condition(col(m.group(1)), "NOT IN", null, valList(m.group(2)));

        m = Pattern.compile("^(.+?)\\s+IN\\s*\\((.+)\\)\\s*$", Pattern.CASE_INSENSITIVE).matcher(expr);
        if (m.matches()) return new Condition(col(m.group(1)), "IN", null, valList(m.group(2)));

        m = Pattern.compile("^(.+?)\\s+BETWEEN\\s+(.+?)\\s+AND\\s+(.+)$", Pattern.CASE_INSENSITIVE).matcher(expr);
        if (m.matches()) return new Condition(col(m.group(1)), "BETWEEN",
                unq(m.group(2)) + "\0" + unq(m.group(3)), null);

        m = Pattern.compile("^(.+?)\\s+NOT\\s+LIKE\\s+(.+)$", Pattern.CASE_INSENSITIVE).matcher(expr);
        if (m.matches()) return new Condition(col(m.group(1)), "NOT LIKE", unq(m.group(2)), null);

        m = Pattern.compile("^(.+?)\\s+LIKE\\s+(.+)$", Pattern.CASE_INSENSITIVE).matcher(expr);
        if (m.matches()) return new Condition(col(m.group(1)), "LIKE", unq(m.group(2)), null);

        for (String op : new String[]{">=", "<=", "!=", "<>", "=", ">", "<"}) {
            int oi = expr.indexOf(op);
            if (oi > 0) {
                return new Condition(col(expr.substring(0, oi).strip()),
                        "<>".equals(op) ? "!=" : op,
                        unq(expr.substring(oi + op.length()).strip()), null);
            }
        }
        return null;
    }

    private static List<String> valList(String s) {
        List<String> r = new ArrayList<>();
        int start = 0; boolean inQ = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\'') { inQ = !inQ; continue; }
            if (c == ',' && !inQ) { r.add(unq(s.substring(start, i).strip())); start = i + 1; }
        }
        r.add(unq(s.substring(start).strip()));
        return r;
    }

    private static String col(String s) {
        s = s.strip();
        return s.startsWith("[") && s.endsWith("]") ? s.substring(1, s.length() - 1) : s;
    }

    private static String unq(String s) {
        s = s.strip();
        return s.startsWith("'") && s.endsWith("'") && s.length() >= 2
               ? s.substring(1, s.length() - 1) : s;
    }

    private static int colIdx(List<String> cols, String name) {
        for (int i = 0; i < cols.size(); i++)
            if (cols.get(i).equalsIgnoreCase(name)) return i;
        return -1;
    }

    private static String repr(String s) { return s == null ? "NULL" : "'" + s + "'"; }

    // ── Condition ─────────────────────────────────────────────────────────────

    static class Condition {
        final String col, op, rhs;
        final List<String> list;

        Condition(String col, String op, String rhs, List<String> list) {
            this.col = col; this.op = op; this.rhs = rhs; this.list = list;
        }

        boolean test(String v) {
            boolean isNull = (v == null || v.isEmpty());
            if (op.equals("IS NULL"))     return isNull;
            if (op.equals("IS NOT NULL")) return !isNull;
            // SQL-92 three-valued logic: any predicate compared against a NULL
            // column value evaluates to UNKNOWN — which is not TRUE — so the row
            // is NOT part of the result set (this includes != and NOT IN/NOT LIKE).
            if (isNull) return false;
            String val = v;
            return switch (op) {
                case "IN"      -> list != null && list.stream().anyMatch(x -> x.equalsIgnoreCase(val));
                case "NOT IN"  -> list == null || list.stream().noneMatch(x -> x.equalsIgnoreCase(val));
                case "LIKE"     ->  likematch(val, rhs);
                case "NOT LIKE" -> !likematch(val, rhs);
                case "="  -> rhs != null && rhs.equalsIgnoreCase(val);
                case "!=" -> rhs == null || !rhs.equalsIgnoreCase(val);
                case ">"  -> cmp(val, rhs) > 0;
                case "<"  -> cmp(val, rhs) < 0;
                case ">=" -> cmp(val, rhs) >= 0;
                case "<=" -> cmp(val, rhs) <= 0;
                case "BETWEEN" -> {
                    if (rhs == null) yield true;
                    String[] p = rhs.split("\0", 2);
                    yield p.length >= 2 && cmp(val, p[0]) >= 0 && cmp(val, p[1]) <= 0;
                }
                default -> true;
            };
        }

        private static boolean likematch(String val, String pattern) {
            if (pattern == null) return true;
            StringBuilder rx = new StringBuilder("(?i)^");
            for (int i = 0; i < pattern.length(); i++) {
                char c = pattern.charAt(i);
                if (c == '%')      rx.append(".*");
                else if (c == '_') rx.append('.');
                else if ("\\.^$|?*+()[]{}".indexOf(c) >= 0) rx.append('\\').append(c);
                else               rx.append(c);
            }
            rx.append('$');
            return val.matches(rx.toString());
        }

        private static int cmp(String a, String b) {
            if (a == null) a = "";
            if (b == null) b = "";
            try { return Double.compare(Double.parseDouble(a), Double.parseDouble(b)); }
            catch (NumberFormatException ignore) { /* not numeric */ }
            Long ea = epoch(a), eb = epoch(b);
            if (ea != null && eb != null) return Long.compare(ea, eb);
            return a.compareToIgnoreCase(b);
        }

        private static Long epoch(String s) {
            if (s == null) return null;
            String v = s.trim();
            String iso = (v.contains(" ") && !v.contains("T")) ? v.replace(" ", "T") : v;
            try { return java.time.OffsetDateTime.parse(iso).toInstant().toEpochMilli(); } catch (Exception ignore) {}
            try { return java.time.LocalDateTime.parse(iso).toInstant(java.time.ZoneOffset.UTC).toEpochMilli(); } catch (Exception ignore) {}
            try { return java.time.LocalDate.parse(iso).atStartOfDay().toInstant(java.time.ZoneOffset.UTC).toEpochMilli(); } catch (Exception ignore) {}
            return null;
        }

        @Override public String toString() {
            return col + " " + op + " " + (list != null ? list.toString() : rhs);
        }
    }
}
