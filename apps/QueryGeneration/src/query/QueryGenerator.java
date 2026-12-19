package query;

import model.ColumnMetadata;
import model.TableMetadata;
import java.util.*;

public class QueryGenerator {

    private final String tableName;
    private final List<ColumnMetadata> selectedColumns;
    private final List<ColumnMetadata> allColumns;
    private final Map<String, String[]> sampleData;
    private final String catalog;
    private final String schema;
    private final List<TableMetadata> relatedTables;

    private static final String NEG_STR = "'NONEXISTENT_XYZ_99999'";
    private static final String NEG_NUM = "-9999999";
    private static final String NEG_DT  = "'1900-01-01 00:00:00.000'";

    /** Selectable SELECT-query categories: {key, label}. "structural" and the bare
     *  "SELECT * (no filter)" baseline are always generated — everything else here
     *  can be toggled on/off from the UI before generating. */
    public static final List<String[]> CATEGORIES = List.of(
        new String[]{"filters",      "Single Column Filters (=, !=, <, LIKE, IN, BETWEEN, IS NULL\\u2026)"},
        new String[]{"columnSubset", "Column Subset SELECT + WHERE"},
        new String[]{"and",          "AND Combinations"},
        new String[]{"or",           "OR Combinations"},
        new String[]{"subquery",     "Subquery Tests (IN / NOT IN)"},
        new String[]{"orderBy",      "ORDER BY"},
        new String[]{"enum",         "Allowed Values Enumeration"},
        new String[]{"aggregate",    "Aggregate Functions"},
        new String[]{"groupBy",      "GROUP BY"},
        new String[]{"join",         "JOIN (cross-table)"}
    );

    private static final Set<String> ALL_CATEGORIES =
        CATEGORIES.stream().map(c -> c[0]).collect(java.util.stream.Collectors.toSet());

    /** Categories to include when generating SELECT queries. Defaults to everything
     *  so existing callers (and INSERT/UPDATE/DELETE, which ignore this) are unaffected. */
    private Set<String> categories = ALL_CATEGORIES;

    /** Restrict generateAllQueries() to only these categories (see {@link #CATEGORIES}).
     *  Pass null or an empty set to mean "all". */
    public void setCategories(Set<String> categories) {
        this.categories = (categories == null || categories.isEmpty()) ? ALL_CATEGORIES : categories;
    }

    private boolean want(String category) { return categories.contains(category); }

    // ── Static-driver mode ────────────────────────────────────────────────────
    // Used by the dedicated static-driver skill. Differences from the default mode:
    //  * only filterable (or key) columns get the full operator sweep; non-filterable
    //    columns are represented by ONE column per data type (= / != only)
    //  * AND combinations obey the key-column rules (see staticAndClauses)
    //  * negative / enum-negative queries are preceded by a "-- @NEG" / "-- @ENUMNEG"
    //    marker line so the runner can judge them differently
    private boolean staticMode = false;
    private int maxAndPairs = 30;
    private Map<String, String> anchorRow = Collections.emptyMap();

    public static final String NEG_MARK     = "-- @NEG";
    public static final String ENUM_NEG_MARK = "-- @ENUMNEG";
    public static final String AND_KEYS_MARK = "-- @ANDKEYS";
    public static final String INVALID_ENUM  = "INVALID_ENUM_VALUE_XYZ";

    /** Foreign keys from sys_foreignkeys: {childTable, childColumn, parentTable, parentColumn}. */
    private List<String[]> foreignKeys = Collections.emptyList();
    public void setForeignKeys(List<String[]> fks) { this.foreignKeys = fks != null ? fks : Collections.emptyList(); }

    public void setStaticMode(boolean v) { this.staticMode = v; }

    private final Set<String> forcedRequired = new HashSet<>();
    public void setForcedRequired(Collection<String> names) { forcedRequired.clear(); for (String n : names) forcedRequired.add(n.toLowerCase()); }
    public void setMaxAndPairs(int n)    { this.maxAndPairs = Math.max(0, n); }
    /** Values taken from ONE real row, so AND combinations are guaranteed to match >= 1 row. */
    public void setAnchorRow(Map<String, String> row) { this.anchorRow = row != null ? row : Collections.emptyMap(); }

    private void neg(List<String> queries, String q) {
        if (staticMode) queries.add(NEG_MARK);
        queries.add(q);
    }

    /** `[col] = <value>` using the anchor row's value when available. */
    private String anchoredEq(ColumnMetadata col) {
        String v = anchorRow.get(col.getName());
        if (v != null) return "[" + col.getName() + "] = " + formatValue(col, v);
        return buildWhereClause(col, "=");
    }

    /** One representative non-filterable column per data type (string/numeric/datetime/boolean). */
    private List<ColumnMetadata> onePerType(List<ColumnMetadata> cols) {
        Map<String, ColumnMetadata> byType = new LinkedHashMap<>();
        for (ColumnMetadata c : cols) {
            if (c.isFilterable() || c.isKey() || c.isPseudoColumn() || c.isRequired()) continue;
            byType.putIfAbsent(c.getDisplayType(), c);
        }
        return new ArrayList<>(byType.values());
    }

    /**
     * AND combinations for static drivers.
     *  - exactly one key column: no key AND anything (key is only tested on its own)
     *  - two or more key columns: AND of the key columns only (never plus a non-key column)
     *  - non-key columns: pairwise AND among themselves, never with a key column
     */
    private List<String> staticAndClauses(List<ColumnMetadata> keyCols, List<ColumnMetadata> nonKeyCols) {
        List<String> out = new ArrayList<>();
        if (keyCols.size() >= 2) {
            // every pair of keys, then all keys together (de-duplicated when there are exactly 2)
            if (keyCols.size() > 2)
              for (int i = 0; i < keyCols.size(); i++)
                for (int j = i + 1; j < keyCols.size(); j++) {
                    out.add(AND_KEYS_MARK);
                    out.add(buildSelectWithWhere(anchoredEq(keyCols.get(i)) + " AND " + anchoredEq(keyCols.get(j))));
                }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < keyCols.size(); i++) {
                if (i > 0) sb.append(" AND ");
                sb.append(anchoredEq(keyCols.get(i)));
            }
            out.add(AND_KEYS_MARK);
            out.add(buildSelectWithWhere(sb.toString()));
        }
        int pairs = 0;
        outer:
        for (int i = 0; i < nonKeyCols.size(); i++) {
            for (int j = i + 1; j < nonKeyCols.size(); j++) {
                if (pairs >= maxAndPairs) break outer;
                out.add(buildSelectWithWhere(anchoredEq(nonKeyCols.get(i)) + " AND " + anchoredEq(nonKeyCols.get(j))));
                pairs++;
            }
        }
        // 3 columns, then every column together (the "all columns" case of the AND matrix)
        if (nonKeyCols.size() >= 3) {
            out.add(buildSelectWithWhere(anchoredEq(nonKeyCols.get(0)) + " AND " + anchoredEq(nonKeyCols.get(1)) + " AND " + anchoredEq(nonKeyCols.get(2))));
            if (nonKeyCols.size() > 3) {
                StringBuilder all = new StringBuilder();
                for (ColumnMetadata c : nonKeyCols) { if (all.length() > 0) all.append(" AND "); all.append(anchoredEq(c)); }
                out.add(buildSelectWithWhere(all.toString()));
            }
        }
        return out;
    }

    public QueryGenerator(String tableName, List<ColumnMetadata> selectedColumns,
                          List<ColumnMetadata> allColumns, Map<String, String[]> sampleData) {
        this(tableName, selectedColumns, allColumns, sampleData, "", "");
    }

    public QueryGenerator(String tableName, List<ColumnMetadata> selectedColumns,
                          List<ColumnMetadata> allColumns, Map<String, String[]> sampleData,
                          String catalog, String schema) {
        this(tableName, selectedColumns, allColumns, sampleData, catalog, schema, Collections.emptyList());
    }

    public QueryGenerator(String tableName, List<ColumnMetadata> selectedColumns,
                          List<ColumnMetadata> allColumns, Map<String, String[]> sampleData,
                          String catalog, String schema, List<TableMetadata> relatedTables) {
        this.tableName = tableName;
        this.selectedColumns = selectedColumns;
        this.allColumns = allColumns;
        this.sampleData = sampleData != null ? sampleData : Collections.emptyMap();
        this.catalog = catalog != null ? catalog : "";
        this.schema  = schema  != null ? schema  : "";
        this.relatedTables = relatedTables != null ? relatedTables : Collections.emptyList();
    }

    private String getRequiredColumnsWherePrefix() {
        StringBuilder sb = new StringBuilder();
        for (ColumnMetadata col : allColumns) {
            if ((col.isRequired() && !col.isKey()) || forcedRequired.contains(col.getName().toLowerCase())) {
                if (sb.length() > 0) sb.append(" AND ");
                sb.append("[").append(col.getName()).append("] = ").append(getSampleValue(col));
            }
        }
        return sb.toString();
    }

    private String wrapWithRequired(String whereClause) {
        String reqPrefix = getRequiredColumnsWherePrefix();
        if (reqPrefix.isEmpty()) return whereClause;
        if (whereClause == null || whereClause.isEmpty()) return reqPrefix;
        return reqPrefix + " AND " + whereClause;
    }

    private String buildSelectWithWhere(String whereClause) {
        String fullWhere = wrapWithRequired(whereClause);
        if (fullWhere == null || fullWhere.isEmpty()) {
            String req = getRequiredColumnsWherePrefix();
            if (!req.isEmpty()) return "SELECT * FROM [" + tableName + "] WHERE " + req;
            return "SELECT * FROM [" + tableName + "]";
        }
        return "SELECT * FROM [" + tableName + "] WHERE " + fullWhere;
    }

    private String buildSelectWithOrderBy(String colName, String direction) {
        return buildSelectWithWhere(null) + " ORDER BY [" + colName + "] " + direction;
    }

    private String buildFromWhere() {
        String req = getRequiredColumnsWherePrefix();
        return "[" + tableName + "]" + (req.isEmpty() ? "" : " WHERE " + req);
    }

    /** SELECT with an explicit column projection (rather than *) plus a WHERE
     *  clause — used to check the WHERE filter still applies correctly even
     *  when the filtered column is not itself part of the projection. */
    private String buildSelectColsWithWhere(List<String> cols, String whereClause) {
        String colsCsv = String.join(", ", cols.stream().map(c -> "[" + c + "]").toList());
        String fullWhere = wrapWithRequired(whereClause);
        if (fullWhere == null || fullWhere.isEmpty()) return "SELECT " + colsCsv + " FROM [" + tableName + "]";
        return "SELECT " + colsCsv + " FROM [" + tableName + "] WHERE " + fullWhere;
    }

    /** Swap the case of every letter (abc123 -> ABC123) — used to probe whether
     *  string equality is case-sensitive server-side. */
    private static String flipCase(String s) {
        if (s == null || s.isEmpty()) return s;
        StringBuilder sb = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            if (Character.isUpperCase(c)) sb.append(Character.toLowerCase(c));
            else if (Character.isLowerCase(c)) sb.append(Character.toUpperCase(c));
            else sb.append(c);
        }
        return sb.toString();
    }

    public List<String> generateAllQueries() {
        List<String> queries = new ArrayList<>();
        String reqPrefix = getRequiredColumnsWherePrefix();
        String qualified = catalog.isBlank() || schema.isBlank() ? ""
                         : catalog + "." + schema + "." + tableName;

        // ── Structural & Boundary Tests ───────────────────────────────────────
        queries.add("-- ==========================================");
        queries.add("-- Structural & Boundary Tests");
        queries.add("-- ==========================================");
        queries.add("");

        queries.add("-- LIMIT / OFFSET / pagination support");
        String rw = reqPrefix.isEmpty() ? "" : " WHERE " + reqPrefix;
        queries.add("SELECT * FROM [" + tableName + "]" + rw + " LIMIT 2");
        queries.add("SELECT * FROM [" + tableName + "]" + rw + " LIMIT 1 OFFSET 1");
        queries.add("SELECT * FROM [" + tableName + "]" + rw + " OFFSET 2");
        queries.add("");

        if (!qualified.isEmpty()) {
            queries.add("-- Catalog.Schema.Table notation");
            queries.add("SELECT * FROM " + qualified + rw);
            queries.add("SELECT * FROM " + qualified + rw + " LIMIT 2");
            queries.add("");
        }

        queries.add("-- Invalid column name (driver must return error, not 0 rows)");
        queries.add("SELECT [InvalidColumnXYZ_DoesNotExist] FROM [" + tableName + "]" + rw);
        queries.add("");

        queries.add("-- Invalid table name (driver must return error, not 0 rows)");
        queries.add("SELECT * FROM [TableNameThatDoesNotExist_XYZ]");
        queries.add("");

        if (!qualified.isEmpty()) {
            queries.add("-- Invalid schema name (driver must return error, not 0 rows)");
            queries.add("SELECT * FROM " + catalog + ".InvalidSchema_DoesNotExist." + tableName);
            queries.add("");
            queries.add("-- Invalid catalog name (driver must return error, not 0 rows)");
            queries.add("SELECT * FROM InvalidCatalog_DoesNotExist." + schema + "." + tableName);
            queries.add("");
        }

        queries.add("-- Data mapping verification (inspect driver logs for API request/response)");
        queries.add("SELECT * FROM [" + tableName + "]" + rw + " LIMIT 1");
        queries.add("");

        // ── SELECT * ──────────────────────────────────────────────────────────
        queries.add("-- ==========================================");
        queries.add("-- SELECT * (no filter)");
        queries.add("-- ==========================================");
        queries.add(!reqPrefix.isEmpty()
            ? "SELECT * FROM [" + tableName + "] WHERE " + reqPrefix
            : "SELECT * FROM [" + tableName + "]");
        queries.add("");

        // ── Column classification ──────────────────────────────────────────────
        // Required non-key columns go into WHERE prefix, not as query subjects
        List<ColumnMetadata> queryCols = selectedColumns.stream()
                .filter(c -> (!c.isRequired() || c.isKey()) && !forcedRequired.contains(c.getName().toLowerCase()))
                .toList();

        // Split: filterable (RSD says filterable=true or it's a key) vs non-filterable
        boolean hasFilterInfo = queryCols.stream().anyMatch(ColumnMetadata::isFilterable);

        List<ColumnMetadata> filterableCols = queryCols.stream()
                .filter(c -> c.isFilterable() || c.isKey())
                .toList();

        // Non-filterable: cap at 3 so we don't flood the results
        List<ColumnMetadata> nonFilterableCols = staticMode ? onePerType(queryCols)
                : queryCols.stream()
                    .filter(c -> !c.isFilterable() && !c.isKey())
                    .limit(3)
                    .toList();

        // For dynamic tables (no RSD filter info), treat everything as filterable
        List<ColumnMetadata> activeCols   = (hasFilterInfo || staticMode) ? filterableCols : queryCols;
        List<ColumnMetadata> limitedCols  = (hasFilterInfo || staticMode) ? nonFilterableCols : List.of();

        // ── Single Column WHERE — Filterable Columns (all operators) ──────────
        // Negative/sentinel tests for a column are generated right after its
        // positive tests, in the same block — not in a separate section later.
        if (want("filters")) {
        queries.add("-- ==========================================");
        queries.add("-- Single Column WHERE — Filterable Columns");
        queries.add("-- (all supported operators per column, + negative/sentinel tests)");
        queries.add("-- ==========================================");
        for (ColumnMetadata col : activeCols) {
            String colLabel = col.getName() + " [" + col.getDisplayType() + "]"
                + (col.isKey() ? " (key)" : "");
            String supportedOpsNote = col.getSupportedOperators() != null && !col.getSupportedOperators().isBlank()
                ? " — supported: " + col.getSupportedOperators() : "";
            queries.add("-- " + colLabel + supportedOpsNote);
            List<String> ops = getOperatorsForColumn(col);
            String negVal = getNegativeSampleValue(col);
            String colRef = "[" + col.getName() + "]";
            // Each operator's negative (near-miss/sentinel) test is emitted right after
            // its positive test, so e.g. positive IN and negative IN sit together.
            for (String op : ops) {
                String w = buildWhereClause(col, op);
                if (w != null) queries.add(buildSelectWithWhere(w));
                switch (op) {
                    case "=":
                        neg(queries, buildSelectWithWhere(colRef + " = " + negVal));
                        break;
                    case "!=":
                        neg(queries, buildSelectWithWhere(colRef + " != " + negVal));
                        break;
                    case "IN":
                        neg(queries, buildSelectWithWhere(colRef + " IN (" + getSampleValue(col) + ", " + negVal + ")"));
                        break;
                    case "NOT IN":
                        neg(queries, buildSelectWithWhere(colRef + " NOT IN (" + getSampleValue(col) + ", " + negVal + ")"));
                        break;
                    case "LIKE":
                        // Different wildcard placements can hit different API search
                        // modes — a driver handling CONTAINS-style '%x%' may still
                        // mishandle a prefix or suffix pattern.
                        queries.add(buildSelectWithWhere(colRef + " LIKE " + patternValue(col, "PREFIX")));
                        queries.add(buildSelectWithWhere(colRef + " LIKE " + patternValue(col, "SUFFIX")));
                        break;
                    default:
                        break;
                }
            }
            // Input-only columns (pseudocolumns / path parameters): OR is tested as well
            // (same column, two values) next to =, IN.
            if (staticMode && (col.isInputOnly() || col.isMirror()) && ops.contains("=") && !"boolean".equals(col.getDisplayType())) {
                queries.add("-- OR (same input / mirror column, two values)");
                queries.add(buildSelectWithWhere("(" + colRef + " = " + getSampleValue(col)
                        + " OR " + colRef + " = " + getSampleValue2(col) + ")"));
            }
            // Case-sensitivity probe: same value with letters case-flipped. A result
            // count that differs from the "=" test above indicates case-sensitive
            // matching server-side — informational, not necessarily a bug.
            if ("string".equals(col.getDisplayType())) {
                String raw = rawSampleValue(col);
                if (raw != null) {
                    String flipped = flipCase(raw);
                    if (!flipped.equals(raw)) {
                        queries.add("-- Case sensitivity probe (informational: a different row count above vs. below indicates case-sensitive matching)");
                        queries.add(buildSelectWithWhere(colRef + " = " + formatValue(col, flipped)));
                    }
                }
            }
            queries.add("");
        }
        }

        // ── Single Column WHERE — Non-Filterable Columns (= and != only) ──────
        if (want("filters") && !limitedCols.isEmpty()) {
            queries.add("-- ==========================================");
            queries.add("-- Single Column WHERE — Non-Filterable (basic = / != only)");
            queries.add("-- ==========================================");
            for (ColumnMetadata col : limitedCols) {
                queries.add("-- " + col.getName() + " [" + col.getDisplayType() + "] (not filterable in RSD)");
                String we = buildWhereClause(col, "=");
                String wne = buildWhereClause(col, "!=");
                if (we != null) queries.add(buildSelectWithWhere(we));
                if (wne != null) queries.add(buildSelectWithWhere(wne));
                queries.add("");
            }
        }

        // ── Column Subset SELECT + WHERE ─────────────────────────────────────
        // A common driver bug: the filter column gets silently dropped from the
        // request when it isn't also part of the SELECT projection. Test a few
        // filterable columns with the filter column excluded from the SELECT list.
        List<ColumnMetadata> subsetFilterCols = activeCols.stream()
                .filter(c -> !c.isKey())
                .limit(3)
                .toList();
        if (want("columnSubset") && !subsetFilterCols.isEmpty() && selectedColumns.size() >= 2) {
            queries.add("-- ==========================================");
            queries.add("-- Column Subset SELECT + WHERE (filter column excluded from projection)");
            queries.add("-- ==========================================");
            for (ColumnMetadata filterCol : subsetFilterCols) {
                String projCol = selectedColumns.stream()
                        .map(ColumnMetadata::getName)
                        .filter(n -> !n.equalsIgnoreCase(filterCol.getName()))
                        .findFirst().orElse(null);
                if (projCol == null) continue;
                String w = buildWhereClause(filterCol, "=");
                if (w != null) queries.add(buildSelectColsWithWhere(List.of(projCol), w));
            }
            queries.add("");
        }

        // ── AND Combinations ─────────────────────────────────────────────────
        // Minimized scope: only the "=" operator is used to combine columns —
        // AND/OR combinations are about testing multi-predicate queries, not
        // re-testing every operator (that's already covered above per-column).
        // Scope widened to include non-filterable columns too, so pairs like
        // "filterable AND non-filterable" (A and D) are exercised as well.
        List<ColumnMetadata> comboCols = queryCols.stream()
                .filter(c -> !c.isKey())
                .toList();

        if (staticMode && want("and")) {
            List<ColumnMetadata> keyCols = queryCols.stream()
                    .filter(c -> c.isKey() && !c.isPseudoColumn()).toList();
            List<ColumnMetadata> nonKeyCols = new ArrayList<>();
            for (ColumnMetadata c : activeCols)  if (!c.isKey() && !c.isPseudoColumn() && !c.isMirror()) nonKeyCols.add(c);
            for (ColumnMetadata c : limitedCols) if (!c.isKey() && !c.isMirror() && !nonKeyCols.contains(c)) nonKeyCols.add(c);
            List<String> andQs = staticAndClauses(keyCols, nonKeyCols);
            if (!andQs.isEmpty()) {
                queries.add("-- ==========================================");
                queries.add("-- AND Combinations (static driver rules: key AND key only; never key AND non-key)");
                queries.add("-- ==========================================");
                queries.addAll(andQs);
                queries.add("");
            }
        }

        if (want("and") && !staticMode && comboCols.size() >= 2) {
            queries.add("-- ==========================================");
            queries.add("-- AND Combinations (pairwise, filterable + non-filterable, = only)");
            queries.add("-- ==========================================");
            for (int i = 0; i < comboCols.size(); i++) {
                for (int j = i + 1; j < comboCols.size(); j++) {
                    ColumnMetadata c1 = comboCols.get(i);
                    ColumnMetadata c2 = comboCols.get(j);
                    String w1 = buildWhereClause(c1, "=");
                    String w2 = buildWhereClause(c2, "=");
                    if (w1 != null && w2 != null) queries.add(buildSelectWithWhere(w1 + " AND " + w2));
                }
            }
            queries.add("");
        }

        List<ColumnMetadata> nonIdActive = activeCols.stream()
                .filter(c -> !c.isKey())
                .toList();
        if (want("and") && !staticMode && nonIdActive.size() >= 2) {
            queries.add("-- All filterable columns with AND (=)");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < nonIdActive.size(); i++) {
                if (i > 0) sb.append(" AND ");
                sb.append(buildWhereClause(nonIdActive.get(i), "="));
            }
            queries.add(buildSelectWithWhere(sb.toString()));
            queries.add("");
        }

        // ── OR Combinations ───────────────────────────────────────────────────
        if (want("or") && !activeCols.isEmpty()) {
            queries.add("-- ==========================================");
            queries.add("-- OR — Same Column, Two Values (A or A)");
            queries.add("-- ==========================================");
            for (ColumnMetadata col : activeCols) {
                if (staticMode && (col.isInputOnly() || col.isMirror() || !canEq(col) || "boolean".equals(col.getDisplayType()))) continue;
                String colRef = "[" + col.getName() + "]";
                String w1 = colRef + " = " + getSampleValue(col);
                String w2 = colRef + " = " + getSampleValue2(col);
                queries.add(buildSelectWithWhere("(" + w1 + " OR " + w2 + ")"));
            }
            queries.add("");
        }

        // Static drivers: cross-column OR only between ordinary filterable, non-key columns that support "="
        // (never key, pseudo / input or mirror columns); pairs plus ONE all-columns OR.
        List<ColumnMetadata> orCols = staticMode
                ? activeCols.stream().filter(c -> !c.isKey() && !c.isInputOnly() && !c.isMirror() && canEq(c)
                        && !"boolean".equals(c.getDisplayType()) && !"binary".equals(c.getDisplayType())).toList()
                : comboCols;
        if (want("or") && staticMode && orCols.size() >= 2) {
            queries.add("-- ==========================================");
            queries.add("-- OR — different filterable columns (A or B, then A or B or C ...)");
            queries.add("-- ==========================================");
            int emitted = 0;
            for (int i = 0; i < orCols.size() && emitted < maxAndPairs; i++)
                for (int j = i + 1; j < orCols.size() && emitted < maxAndPairs; j++) {
                    String w1 = buildWhereClause(orCols.get(i), "="), w2 = buildWhereClause(orCols.get(j), "=");
                    if (w1 != null && w2 != null) { queries.add(buildSelectWithWhere("(" + w1 + " OR " + w2 + ")")); emitted++; }
                }
            if (orCols.size() >= 3) {
                StringBuilder sb = new StringBuilder();
                for (ColumnMetadata c : orCols) { String w = buildWhereClause(c, "="); if (w == null) continue; if (sb.length() > 0) sb.append(" OR "); sb.append(w); }
                queries.add(buildSelectWithWhere("(" + sb + ")"));
            }
            queries.add("");
        }
        if (want("or") && !staticMode && comboCols.size() >= 2) {
            queries.add("-- ==========================================");
            queries.add("-- OR Combinations (pairwise, filterable + non-filterable, = only)");
            queries.add("-- ==========================================");
            for (int i = 0; i < comboCols.size(); i++) {
                for (int j = i + 1; j < comboCols.size(); j++) {
                    ColumnMetadata c1 = comboCols.get(i);
                    ColumnMetadata c2 = comboCols.get(j);
                    String w1 = buildWhereClause(c1, "=");
                    String w2 = buildWhereClause(c2, "=");
                    if (w1 != null && w2 != null) queries.add(buildSelectWithWhere("(" + w1 + " OR " + w2 + ")"));
                }
            }
            queries.add("");
        }

        if (want("or") && !staticMode && activeCols.size() >= 2) {
            queries.add("-- All filterable columns with OR (=)");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < activeCols.size(); i++) {
                if (i > 0) sb.append(" OR ");
                sb.append(buildWhereClause(activeCols.get(i), "="));
            }
            queries.add(buildSelectWithWhere("(" + sb + ")"));
            queries.add("");
        }

        // ── Subquery Tests ────────────────────────────────────────────────────
        ColumnMetadata subqueryKey = allColumns.stream().filter(ColumnMetadata::isKey).findFirst()
                .orElse(!selectedColumns.isEmpty() ? selectedColumns.get(0) : null);
        if (want("subquery") && subqueryKey != null) {
            queries.add("-- ==========================================");
            queries.add("-- Subquery Tests (IN / NOT IN)");
            queries.add("-- ==========================================");
            String keyRef = "[" + subqueryKey.getName() + "]";
            String inner = "SELECT " + keyRef + " FROM " + buildFromWhere() + " LIMIT 2";
            queries.add(buildSelectWithWhere(keyRef + " IN (" + inner + ")"));
            queries.add(buildSelectWithWhere(keyRef + " NOT IN (" + inner + ")"));
            queries.add("");
        }

        // ── ORDER BY ─────────────────────────────────────────────────────────
        if (want("orderBy")) {
        queries.add("-- ==========================================");
        queries.add("-- ORDER BY (ASC and DESC per selected column)");
        queries.add("-- ==========================================");
        for (ColumnMetadata col : selectedColumns) {
            queries.add(buildSelectWithOrderBy(col.getName(), "ASC"));
            queries.add(buildSelectWithOrderBy(col.getName(), "DESC"));
            queries.add("");
        }
        }

        // ── Allowed Values Enumeration ────────────────────────────────────────
        // For enum/picklist columns that have 2–15 known values, generate one
        // query per value (= 'val') plus an IN(...all values...) query so testers
        // can confirm every picklist option is accepted by the driver.
        List<ColumnMetadata> enumCols = selectedColumns.stream()
                .filter(c -> { int s = c.getAllowedValues().size(); return s >= 2 && s <= 15; })
                .toList();
        if (want("enum") && !enumCols.isEmpty()) {
            queries.add("-- ==========================================");
            queries.add("-- Allowed Values Enumeration");
            queries.add("-- (picklist/enum columns — one query per value)");
            queries.add("-- ==========================================");
            for (ColumnMetadata col : enumCols) {
                List<String> vals = col.getAllowedValues();
                queries.add("-- " + col.getName() + " — allowed: " + String.join(", ", vals));
                for (String v : vals) {
                    queries.add(buildSelectWithWhere("[" + col.getName() + "] = " + formatValue(col, v)));
                }
                // IN(...) with all values
                StringBuilder inVals = new StringBuilder();
                for (int i = 0; i < vals.size(); i++) {
                    if (i > 0) inVals.append(", ");
                    inVals.append(formatValue(col, vals.get(i)));
                }
                queries.add(buildSelectWithWhere("[" + col.getName() + "] IN (" + inVals + ")"));
                if (staticMode) {
                    // Negative: a value that is not in the picklist. The driver/server should reject
                    // it with a descriptive message (or at worst return 0 rows) — the runner checks
                    // that the error text is the server's message and not just a status code.
                    String bad = "numeric".equals(col.getDisplayType()) ? NEG_NUM
                               : "boolean".equals(col.getDisplayType()) ? null
                               : "'" + INVALID_ENUM + "'";
                    if (bad != null) {
                        queries.add(ENUM_NEG_MARK);
                        queries.add(buildSelectWithWhere("[" + col.getName() + "] = " + bad));
                    }
                }
                queries.add("");
            }
        }

        // ── Aggregate Queries ─────────────────────────────────────────────────
        // One combined query per column (COUNT/COUNT DISTINCT/MIN/MAX/SUM/AVG as
        // applicable to its type) instead of a separate query per aggregate function.
        String fw = buildFromWhere();
        if (want("aggregate")) {
        queries.add("-- ==========================================");
        queries.add("-- Aggregate Function Queries (combined per column)");
        queries.add("-- (string/boolean columns excluded — aggregates not meaningful)");
        queries.add("-- ==========================================");
        queries.add("SELECT COUNT(*) AS Total FROM " + fw);
        queries.add("");

        for (ColumnMetadata col : selectedColumns) {
            String n = col.getName();
            String ce = "[" + n + "]";
            String type = col.getDisplayType();
            if ("boolean".equals(type)) continue;
            queries.add("-- " + n + " [" + type + "]");

            if ("string".equals(type)) {
                queries.add("SELECT COUNT(" + ce + ") AS Count" + n + ", COUNT(DISTINCT " + ce + ") AS Distinct" + n
                        + " FROM " + fw);
                queries.add("SELECT DISTINCT " + ce + " FROM " + fw);
            } else if ("datetime".equals(type)) {
                queries.add("SELECT COUNT(" + ce + ") AS Count" + n + ", MIN(" + ce + ") AS First" + n
                        + ", MAX(" + ce + ") AS Last" + n + " FROM " + fw);
            } else {
                queries.add("SELECT COUNT(" + ce + ") AS Count" + n + ", COUNT(DISTINCT " + ce + ") AS Distinct" + n
                        + ", MIN(" + ce + ") AS Min" + n + ", MAX(" + ce + ") AS Max" + n
                        + ", SUM(" + ce + ") AS Sum" + n + ", AVG(" + ce + ") AS Avg" + n + " FROM " + fw);
            }
            queries.add("");
        }
        }

        // ── GROUP BY Queries ─────────────────────────────────────────────────
        List<ColumnMetadata> groupCols = selectedColumns.stream()
                .filter(c -> !c.isKey() && "string".equals(c.getDisplayType()))
                .limit(2)
                .toList();
        if (want("groupBy") && !groupCols.isEmpty()) {
            ColumnMetadata dtCol = selectedColumns.stream()
                    .filter(c -> "datetime".equals(c.getDisplayType())).findFirst().orElse(null);
            ColumnMetadata numCol = selectedColumns.stream()
                    .filter(c -> "numeric".equals(c.getDisplayType())).findFirst().orElse(null);

            queries.add("-- ==========================================");
            queries.add("-- GROUP BY Queries");
            queries.add("-- ==========================================");
            for (ColumnMetadata gc : groupCols) {
                String gce = "[" + gc.getName() + "]";
                queries.add("-- GROUP BY " + gc.getName());
                queries.add("SELECT " + gce + ", COUNT(*) AS Cnt FROM " + fw + " GROUP BY " + gce);
                if (dtCol != null) {
                    String dce = "[" + dtCol.getName() + "]";
                    queries.add("SELECT " + gce + ", MIN(" + dce + ") AS First" + dtCol.getName()
                            + ", MAX(" + dce + ") AS Last" + dtCol.getName() + " FROM " + fw + " GROUP BY " + gce);
                }
                if (numCol != null) {
                    String nce = "[" + numCol.getName() + "]";
                    queries.add("SELECT " + gce + ", AVG(" + nce + ") AS Avg" + numCol.getName()
                            + " FROM " + fw + " GROUP BY " + gce);
                }
                queries.add("");
            }
        }

        // ── JOIN Queries (cross-table) ────────────────────────────────────────
        if (want("join")) {
            if (!foreignKeys.isEmpty()) queries.addAll(buildForeignKeyJoinQueries());
            else if (!relatedTables.isEmpty()) queries.addAll(buildJoinQueries());
        }

        terminate(queries);
        return queries;
    }

    /** Dispatch to the right generator for a DML operation (SELECT default). */
    public List<String> generateForOperation(String op) {
        if (op == null) return generateAllQueries();
        switch (op.toUpperCase()) {
            case "INSERT": return generateInsertQueries();
            case "UPDATE": return generateUpdateQueries();
            case "DELETE": return generateDeleteQueries();
            case "SELECT":
            default:       return generateAllQueries();
        }
    }

    /** Terminate every real SQL statement with ';' so it stays valid when copied
     *  out of the UI (or pasted into Excel). Comment / blank lines are left alone. */
    private static void terminate(List<String> queries) {
        for (int i = 0; i < queries.size(); i++) {
            String q = queries.get(i);
            if (q == null) continue;
            String trimmed = q.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("--") || trimmed.endsWith(";")) continue;
            queries.set(i, q + ";");
        }
    }

    private ColumnMetadata findKeyColumn() {
        return allColumns.stream().filter(ColumnMetadata::isKey).findFirst()
                .orElse(!allColumns.isEmpty() ? allColumns.get(0) : null);
    }

    /** Naive English singularization — good enough for FK-name guessing (Drives -> Drive). */
    private static String singularize(String s) {
        if (s == null || s.isEmpty()) return s;
        if (s.endsWith("ies") && s.length() > 3) return s.substring(0, s.length() - 3) + "y";
        if (s.endsWith("ses") || s.endsWith("xes") || s.endsWith("ches") || s.endsWith("shes")) {
            return s.substring(0, s.length() - 2);
        }
        if (s.endsWith("s") && !s.endsWith("ss") && s.length() > 1) return s.substring(0, s.length() - 1);
        return s;
    }

    private static ColumnMetadata findColumnByName(List<ColumnMetadata> cols, String name) {
        for (ColumnMetadata c : cols) {
            if (c.getName().equalsIgnoreCase(name)) return c;
        }
        return null;
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  JOIN queries driven by sys_foreignkeys
    //  Every FK where this object is the child OR the parent is tested with
    //  INNER / LEFT / RIGHT / FULL / CROSS (count + limited) plus WHERE, LIMIT and
    //  COUNT(*) variants and 3-table chains. Aliases: C1 child, P1 parent, G1 grandparent.
    //  The SQL shape is parsed back by JoinValidator, so keep the two in sync.
    // ══════════════════════════════════════════════════════════════════════════

    private static boolean sameName(String a, String b) { return a != null && a.equalsIgnoreCase(b); }

    private List<ColumnMetadata> columnsOf(String table) {
        if (sameName(table, tableName)) return allColumns;
        for (TableMetadata t : relatedTables) if (sameName(t.getTableName(), table)) return t.getColumns();
        return Collections.emptyList();
    }

    /** Explicit projection "ALIAS.[col], ..." — join columns first, then up to 12 columns in total. */
    private String projection(String alias, String table, String... mustInclude) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        List<ColumnMetadata> cols = columnsOf(table);
        for (String m : mustInclude) {
            for (ColumnMetadata c : cols) if (sameName(c.getName(), m)) { names.add(c.getName()); break; }
            if (cols.isEmpty()) names.add(m);
        }
        for (ColumnMetadata c : cols) { if (names.size() >= 12) break; names.add(c.getName()); }
        StringBuilder sb = new StringBuilder();
        for (String n : names) { if (sb.length() > 0) sb.append(", "); sb.append(alias).append(".[").append(n).append("]"); }
        return sb.toString();
    }

    private List<String> buildForeignKeyJoinQueries() {
        List<String> out = new ArrayList<>();
        out.add("-- ==========================================");
        out.add("-- JOIN Queries from sys_foreignkeys (every FK involving " + tableName + ")");
        out.add("-- ==========================================");
        int emitted = 0;
        for (String[] fk : foreignKeys) {
            boolean involves = sameName(fk[0], tableName) || sameName(fk[2], tableName);
            if (!involves) continue;
            if (sameName(fk[0], fk[2])) {
                out.add("-- Skipped self-reference: [" + fk[0] + "].[" + fk[1] + "] -> [" + fk[2] + "].[" + fk[3] + "]");
                continue;
            }
            String child = fk[0], cc = fk[1], parent = fk[2], pc = fk[3];
            String on = "C1.[" + cc + "] = P1.[" + pc + "]";
            String from = "[" + child + "] AS C1";
            String sel = projection("C1", child, cc) + ", " + projection("P1", parent, pc);
            out.add("-- FK: [" + child + "].[" + cc + "] -> [" + parent + "].[" + pc + "]");
            for (String kind : new String[]{"INNER", "LEFT", "RIGHT", "FULL"})
                out.add("SELECT " + sel + " FROM " + from + " " + kind + " JOIN [" + parent + "] AS P1 ON " + on);
            out.add("SELECT COUNT(*) AS Total FROM " + from + " CROSS JOIN [" + parent + "] AS P1");
            out.add("SELECT " + sel + " FROM " + from + " CROSS JOIN [" + parent + "] AS P1 LIMIT 10");
            out.add("SELECT COUNT(*) AS Total FROM " + from + " INNER JOIN [" + parent + "] AS P1 ON " + on);
            out.add("SELECT COUNT(*) AS Total FROM " + from + " LEFT JOIN [" + parent + "] AS P1 ON " + on);
            out.add("SELECT " + sel + " FROM " + from + " INNER JOIN [" + parent + "] AS P1 ON " + on + " LIMIT 5");
            // WHERE on the join, using a real value from this object's sample data
            String whereCol = sameName(child, tableName) ? cc : pc;
            String whereAlias = sameName(child, tableName) ? "C1" : "P1";
            ColumnMetadata wc = allColumns.stream().filter(c -> sameName(c.getName(), whereCol)).findFirst().orElse(null);
            String[] sv = sampleData.get(whereCol);
            if (wc != null && sv != null && sv.length > 0 && sv[0] != null)
                out.add("SELECT " + sel + " FROM " + from + " INNER JOIN [" + parent + "] AS P1 ON " + on
                        + " WHERE " + whereAlias + ".[" + whereCol + "] = " + formatValue(wc, sv[0]));
            out.add("");
            emitted++;
        }
        // 3-table chains: C1 -> P1 -> G1 where this object is any of the first two links
        int chains = 0;
        for (String[] f1 : foreignKeys) {
            for (String[] f2 : foreignKeys) {
                if (chains >= 6) break;
                if (!sameName(f1[2], f2[0])) continue;                   // f1.parent == f2.child
                if (sameName(f1[0], f1[2]) || sameName(f2[0], f2[2])) continue;
                if (sameName(f2[2], f1[0])) continue;                    // cycle
                if (!(sameName(f1[0], tableName) || sameName(f1[2], tableName))) continue;
                String c = f1[0], p = f1[2], g = f2[2];
                String sel = projection("C1", c, f1[1]) + ", " + projection("P1", p, f1[3], f2[1]) + ", " + projection("G1", g, f2[3]);
                String base = "FROM [" + c + "] AS C1 %s JOIN [" + p + "] AS P1 ON C1.[" + f1[1] + "] = P1.[" + f1[3]
                        + "] %s JOIN [" + g + "] AS G1 ON P1.[" + f2[1] + "] = G1.[" + f2[3] + "]";
                if (chains == 0) out.add("-- Three-table chains (child -> parent -> grandparent)");
                out.add("SELECT " + sel + " " + String.format(base, "INNER", "INNER"));
                out.add("SELECT " + sel + " " + String.format(base, "LEFT", "LEFT"));
                out.add("SELECT COUNT(*) AS Total " + String.format(base, "INNER", "INNER"));
                chains++;
            }
        }
        if (chains > 0) out.add("");
        if (emitted == 0 && chains == 0) {
            out.add("-- No usable foreign key found for " + tableName + " (self-references are skipped).");
            out.add("");
        }
        return out;
    }

    /** Detects a naive FK relationship between this table and each related table
     *  (by matching "<SingularTableName>Id" style column names against key columns),
     *  then generates INNER/LEFT/RIGHT/FULL/CROSS JOIN queries for any match found. */
    private List<String> buildJoinQueries() {
        List<String> out = new ArrayList<>();
        ColumnMetadata thisKey = findKeyColumn();
        if (thisKey == null) return out;

        String c1Second = selectedColumns.stream()
                .filter(c -> !c.getName().equals(thisKey.getName()))
                .map(ColumnMetadata::getName).findFirst().orElse(null);

        for (TableMetadata related : relatedTables) {
            if (related.getTableName().equals(tableName)) continue;
            List<ColumnMetadata> relCols = related.getColumns();
            if (relCols == null || relCols.isEmpty()) continue;

            // Direction 1: related table has a column referencing this table's key
            // (e.g. this=Drives/Id, related=Files, fkCol=DriveId)
            String candidate1 = singularize(tableName) + thisKey.getName();
            String candidate2 = tableName + thisKey.getName();
            ColumnMetadata fkCol = findColumnByName(relCols, candidate1);
            if (fkCol == null) fkCol = findColumnByName(relCols, candidate2);

            String leftAlias = "C1", rightAlias = "U1";
            String leftTable = tableName, rightTable = related.getTableName();
            ColumnMetadata leftKey = thisKey, rightFk = fkCol;

            if (fkCol == null) {
                // Direction 2: this table has a column referencing the related table's key
                ColumnMetadata relKey = relCols.stream().filter(ColumnMetadata::isKey).findFirst().orElse(null);
                if (relKey == null) continue;
                String rc1 = singularize(related.getTableName()) + relKey.getName();
                String rc2 = related.getTableName() + relKey.getName();
                ColumnMetadata thisFk = findColumnByName(allColumns, rc1);
                if (thisFk == null) thisFk = findColumnByName(allColumns, rc2);
                if (thisFk == null) continue;
                leftTable = related.getTableName(); rightTable = tableName;
                leftKey = relKey; rightFk = thisFk;
            }

            String rightFkName = rightFk.getName();
            String relSecond = relCols.stream()
                    .filter(c -> !c.getName().equals(rightFkName) && !c.isKey())
                    .map(ColumnMetadata::getName).findFirst().orElse(null);

            StringBuilder cols = new StringBuilder();
            cols.append(leftAlias).append(".[").append(leftKey.getName()).append("]");
            if (c1Second != null) cols.append(", ").append(leftAlias).append(".[").append(c1Second).append("]");
            ColumnMetadata rightKeyCol = relCols.stream().filter(ColumnMetadata::isKey).findFirst().orElse(null);
            if (rightKeyCol != null) cols.append(", ").append(rightAlias).append(".[").append(rightKeyCol.getName()).append("]");
            if (relSecond != null) cols.append(", ").append(rightAlias).append(".[").append(relSecond).append("]");
            cols.append(", ").append(rightAlias).append(".[").append(rightFk.getName()).append("]");

            String from = "[" + leftTable + "] AS " + leftAlias;
            String join = "[" + rightTable + "] AS " + rightAlias;
            String on = leftAlias + ".[" + leftKey.getName() + "] = " + rightAlias + ".[" + rightFk.getName() + "]";

            out.add("-- ==========================================");
            out.add("-- JOIN Queries: " + leftTable + " <-> " + rightTable);
            out.add("-- ==========================================");
            out.add("SELECT " + cols + " FROM " + from + " INNER JOIN " + join + " ON " + on);
            out.add("SELECT " + cols + " FROM " + from + " LEFT JOIN " + join + " ON " + on);
            out.add("SELECT " + cols + " FROM " + from + " RIGHT JOIN " + join + " ON " + on);
            out.add("SELECT " + cols + " FROM " + from + " FULL JOIN " + join + " ON " + on);
            out.add("SELECT " + cols + " FROM " + from + " CROSS JOIN " + join);
            out.add("");
        }
        return out;
    }

    /** True when the column can be filtered with "=" (declared operators include it, or none are declared). */
    private static boolean canEq(ColumnMetadata c) {
        String d = c.getSupportedOperators();
        if (d == null || d.isBlank()) return true;
        for (String x : d.split(",")) if (x.trim().equals("=")) return true;
        return false;
    }

    private List<String> getOperatorsForColumn(ColumnMetadata col) {
        boolean isBoolean = "boolean".equals(col.getDisplayType());

        if (col.isMirror()) {
            // Mirror column: only the operators the RSD declares; when "=" is supported, IN (and the
            // same-column OR, generated separately) are tested too so slicing / client-side handling shows up.
            List<String> ops = new ArrayList<>();
            String declared = col.getSupportedOperators();
            if (declared != null && !declared.isBlank()) {
                for (String d : declared.split(",")) { String o = d.trim(); if (!o.isEmpty() && !ops.contains(o)) ops.add(o); }
            } else ops.add("=");
            if (ops.contains("=") && !ops.contains("IN") && !isBoolean) ops.add("IN");
            return ops;
        }

        // Input-only columns (<input> pseudocolumns, other:pathparameter): only =, IN (and OR,
        // generated separately) - never range / NULL / LIKE operators. When the RSD declares
        // supported operators, only those of =, IN are used.
        if (col.isInputOnly()) {
            List<String> ops = new ArrayList<>();
            String declared = col.getSupportedOperators();
            for (String op : List.of("=", "IN")) {
                boolean allowed = declared == null || declared.isBlank()
                    || Arrays.stream(declared.split(",")).anyMatch(d -> d.trim().equalsIgnoreCase(op));
                if (allowed && !(isBoolean && op.equals("IN"))) ops.add(op);
            }
            return ops;
        }

        // If the RSD specifies supported operators, use those (they're authoritative)
        String supported = col.getSupportedOperators();
        if (supported != null && !supported.isBlank()) {
            List<String> ops = new ArrayList<>();
            for (String op : supported.split(",")) {
                String o = op.trim();
                if (!o.isBlank()) ops.add(o);
            }
            if (!ops.contains("IS NULL")) ops.add("IS NULL");
            if (!ops.contains("IS NOT NULL")) ops.add("IS NOT NULL");
            // IN / NOT IN don't add value for a two-valued (true/false) column.
            if (isBoolean) ops.removeAll(List.of("IN", "NOT IN"));
            return ops;
        }

        return switch (col.getDisplayType()) {
            case "boolean"  -> List.of("=", "!=", "IS NULL", "IS NOT NULL");
            case "binary"   -> List.of("IS NULL", "IS NOT NULL");
            case "datetime" -> List.of("=", "!=", "<", ">", ">=", "<=", "BETWEEN", "IN", "NOT IN", "IS NULL", "IS NOT NULL");
            case "string"   -> List.of("=", "!=", "<", ">", ">=", "<=", "IN", "NOT IN", "IS NULL", "IS NOT NULL",
                                       "LIKE", "NOT LIKE", "CONTAINS", "NOT CONTAINS");
            default         -> List.of("=", "!=", "<", ">", ">=", "<=", "IN", "NOT IN", "IS NULL", "IS NOT NULL");
        };
    }

    private String getNegativeSampleValue(ColumnMetadata col) {
        switch (col.getDisplayType()) {
            case "boolean":
                return "true".equals(getSampleValue(col)) ? "false" : "true";
            case "datetime": {
                // Near-miss: flip the last digit of a real timestamp (keeps it a valid
                // datetime shape, e.g. ...T10:30:00Z -> ...T10:30:01Z), else fall back.
                String raw = rawSampleValue(col);
                if (raw != null) {
                    String m = mutateLastDigit(raw);
                    if (m != null && !m.equals(raw)) return formatValue(col, m);
                }
                return NEG_DT;
            }
            case "numeric": {
                // Near-miss: mutate a real numeric sample if we have one, else fall back.
                String raw = rawSampleValue(col);
                if (raw != null) {
                    String m = mutateRaw(raw);
                    if (m != null && !m.equals(raw)) return m;
                }
                return NEG_NUM;
            }
            default: {
                // Prefer a value that looks like a real one but won't match — e.g. a GUID
                // with its last character flipped — rather than an obvious fake sentinel.
                String raw = rawSampleValue(col);
                if (raw != null) {
                    String m = mutateRaw(raw);
                    if (m != null && !m.equals(raw)) return formatValue(col, m);
                }
                return NEG_STR;
            }
        }
    }

    /** The unformatted (unquoted) first sample value for a column, or null if none. */
    private String rawSampleValue(ColumnMetadata col) {
        List<String> av = col.getAllowedValues();
        if (!av.isEmpty() && av.get(0) != null) return av.get(0);
        String[] real = sampleData.get(col.getName());
        if (real != null && real.length > 0 && real[0] != null) return real[0];
        return null;
    }

    /** Flip the last numeric digit of a value (leaving letters/punctuation intact) so a
     *  timestamp like ...T10:30:00Z stays a valid datetime but points to a non-existent instant. */
    private static String mutateLastDigit(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        char[] chars = raw.toCharArray();
        for (int i = chars.length - 1; i >= 0; i--) {
            char c = chars[i];
            if (c >= '0' && c <= '9') { chars[i] = (c == '9') ? '0' : (char) (c + 1); return new String(chars); }
        }
        return null;
    }

    /** Flip the last alphanumeric character of a value to a different one so the
     *  result stays the same shape/length but references something that won't exist. */
    private static String mutateRaw(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        char[] chars = raw.toCharArray();
        for (int i = chars.length - 1; i >= 0; i--) {
            char c = chars[i];
            if (c >= '0' && c <= '9') { chars[i] = (c == '9') ? '0' : (char) (c + 1); return new String(chars); }
            if (c >= 'a' && c <= 'z') { chars[i] = (c == 'z') ? 'a' : (char) (c + 1); return new String(chars); }
            if (c >= 'A' && c <= 'Z') { chars[i] = (c == 'Z') ? 'A' : (char) (c + 1); return new String(chars); }
        }
        return null;
    }

    private String buildWhereClause(ColumnMetadata col, String op) {
        String colName = "[" + col.getName() + "]";
        String val1 = getSampleValue(col);
        String val2 = getSampleValue2(col);

        return switch (op) {
            case "IS NULL"      -> colName + " IS NULL";
            case "IS NOT NULL"  -> colName + " IS NOT NULL";
            case "IN"           -> colName + " IN (" + val1 + ", " + val2 + ")";
            case "NOT IN"       -> colName + " NOT IN (" + val1 + ", " + val2 + ")";
            case "BETWEEN"      -> betweenClause(col, colName);
            case "LIKE"         -> colName + " LIKE " + patternValue(col);
            case "NOT LIKE"     -> colName + " NOT LIKE " + patternValue(col);
            case "CONTAINS"     -> "CONTAINS(" + colName + ", " + containsValue(col) + ")";
            case "NOT CONTAINS" -> "NOT CONTAINS(" + colName + ", " + containsValue(col) + ")";
            default             -> colName + " " + op + " " + val1;
        };
    }

    /** SQL-92: `x BETWEEN low AND high` requires low <= high, otherwise the
     *  predicate is always false. The two sample values come from arbitrary
     *  rows, so order them (numeric- and datetime-aware) before emitting. */
    private String betweenClause(ColumnMetadata col, String colName) {
        String r1 = rawSampleValue(col, 0);
        String r2 = rawSampleValue(col, 1);
        if (compareTyped(col, r1, r2) > 0) { String t = r1; r1 = r2; r2 = t; }
        return colName + " BETWEEN " + formatValue(col, r1) + " AND " + formatValue(col, r2);
    }

    /** Unformatted (raw) sample value for a column at the given row index,
     *  mirroring getSampleValue / getSampleValue2 selection but without quoting. */
    private String rawSampleValue(ColumnMetadata col, int index) {
        List<String> av = col.getAllowedValues();
        if (av.size() > index) return av.get(index);
        if (!av.isEmpty())     return av.get(0);
        String[] rv = sampleData.get(col.getName());
        if (rv != null && rv.length > index && rv[index] != null) return rv[index];
        if (rv != null && rv.length > 0     && rv[0]     != null) return rv[0];
        return switch (col.getDisplayType()) {
            case "boolean"  -> index == 0 ? "true" : "false";
            case "datetime" -> index == 0 ? "2024-01-01 00:00:00.000" : "2024-06-01 00:00:00.000";
            case "numeric"  -> index == 0 ? "1" : "2";
            default         -> index == 0 ? "sample_value" : "sample_value2";
        };
    }

    /** Type-aware comparison of two raw values: numeric, then datetime, then
     *  case-insensitive string. Nulls sort first. */
    private int compareTyped(ColumnMetadata col, String a, String b) {
        if (a == null && b == null) return 0;
        if (a == null) return -1;
        if (b == null) return 1;
        String type = col.getDisplayType();
        if ("numeric".equals(type)) {
            try { return Double.compare(Double.parseDouble(a.trim()), Double.parseDouble(b.trim())); }
            catch (NumberFormatException ignore) { /* fall through */ }
        }
        if ("datetime".equals(type)) {
            Long ta = parseEpoch(a), tb = parseEpoch(b);
            if (ta != null && tb != null) return Long.compare(ta, tb);
        }
        return a.compareToIgnoreCase(b);
    }

    /** Parse an ISO/space-separated datetime to epoch millis; null if unparseable. */
    private static Long parseEpoch(String s) {
        if (s == null) return null;
        String v = s.trim();
        String iso = (v.contains(" ") && !v.contains("T")) ? v.replace(" ", "T") : v;
        try { return java.time.OffsetDateTime.parse(iso).toInstant().toEpochMilli(); } catch (Exception ignore) {}
        try { return java.time.LocalDateTime.parse(iso).toInstant(java.time.ZoneOffset.UTC).toEpochMilli(); } catch (Exception ignore) {}
        try { return java.time.LocalDate.parse(iso).atStartOfDay().toInstant(java.time.ZoneOffset.UTC).toEpochMilli(); } catch (Exception ignore) {}
        return null;
    }

    private static final java.util.regex.Pattern DATE_LIKE_NAME =
        java.util.regex.Pattern.compile("(?i).*(date|time|before|after|created|modified|since|until).*");

    /** Date-like text input (e.g. CreatedBefore) with no real data: a valid date, not 'sample_value'. */
    private static boolean dateLikeInput(ColumnMetadata col) {
        return col.isInputOnly() && "string".equals(col.getDisplayType())
            && DATE_LIKE_NAME.matcher(col.getName()).matches();
    }

    private String getSampleValue(ColumnMetadata col) {
        List<String> av = col.getAllowedValues();
        if (!av.isEmpty()) return formatValue(col, av.get(0));
        String[] realValues = sampleData.get(col.getName());
        if (realValues != null && realValues.length > 0 && realValues[0] != null) {
            return formatValue(col, realValues[0]);
        }
        return switch (col.getDisplayType()) {
            case "boolean"  -> "true";
            case "datetime" -> "'2024-01-01 00:00:00.000'";
            case "numeric"  -> "1";
            default         -> dateLikeInput(col) ? "'2024-01-01'" : "'sample_value'";
        };
    }

    private String getSampleValue2(ColumnMetadata col) {
        List<String> av = col.getAllowedValues();
        if (av.size() >= 2) return formatValue(col, av.get(1));
        if (!av.isEmpty()) return formatValue(col, av.get(0));
        String[] realValues = sampleData.get(col.getName());
        if (realValues != null && realValues.length > 1 && realValues[1] != null) return formatValue(col, realValues[1]);
        if (realValues != null && realValues.length > 0 && realValues[0] != null) return formatValue(col, realValues[0]);
        return switch (col.getDisplayType()) {
            case "boolean"  -> "false";
            case "datetime" -> "'2024-06-01 00:00:00.000'";
            case "numeric"  -> "2";
            default         -> dateLikeInput(col) ? "'2024-06-01'" : "'sample_value2'";
        };
    }

    private String formatValue(ColumnMetadata col, String rawValue) {
        if (rawValue == null) return "NULL";
        return switch (col.getDisplayType()) {
            case "boolean" -> rawValue.toLowerCase();
            case "numeric" -> rawValue;
            default        -> "'" + rawValue.replace("'", "''") + "'";
        };
    }

    private String patternValue(ColumnMetadata col) { return patternValue(col, "CONTAINS"); }

    /** LIKE pattern in one of three shapes: CONTAINS ('%frag%'), PREFIX ('frag%'),
     *  or SUFFIX ('%frag') — different wildcard placements can map to different
     *  API search modes, so a driver that handles one shape can still mishandle another. */
    private String patternValue(ColumnMetadata col, String mode) {
        String[] realValues = sampleData.get(col.getName());
        String val = (realValues != null && realValues.length > 0 && realValues[0] != null)
                ? realValues[0] : "sample";
        String frag = (val.length() > 3 ? val.substring(0, 3) : val).replace("'", "''");
        return switch (mode) {
            case "PREFIX" -> "'" + frag + "%'";
            case "SUFFIX" -> "'%" + frag + "'";
            default       -> "'%" + frag + "%'";
        };
    }

    /** CONTAINS() search term. The driver cannot handle a multi-word phrase
     *  (e.g. 'nitesh singh' errors out), so for a multi-word value use only the
     *  first word ('nitesh') as a single search keyword. */
    private String containsValue(ColumnMetadata col) {
        String[] realValues = sampleData.get(col.getName());
        String val = (realValues != null && realValues.length > 0 && realValues[0] != null)
                ? realValues[0] : "sample";
        String firstWord = val.trim().split("\\s+")[0];
        return "'" + firstWord.replace("'", "''") + "'";
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  INSERT / UPDATE / DELETE generation
    // ══════════════════════════════════════════════════════════════════════════

    /** Columns that can be written on INSERT: not read-only, not a key (usually
     *  server-generated), not a mirror/pseudo column. */
    private List<ColumnMetadata> insertableColumns() {
        List<ColumnMetadata> out = new ArrayList<>();
        for (ColumnMetadata c : allColumns) {
            if (!c.isReadonly() && !c.isKey() && !c.isMirror() && !c.isPseudoColumn()) out.add(c);
        }
        return out;
    }

    /** Columns updatable on UPDATE — same rule as insertable here. */
    private List<ColumnMetadata> updateableColumns() {
        return insertableColumns();
    }

    private List<ColumnMetadata> requiredColumns() {
        List<ColumnMetadata> out = new ArrayList<>();
        for (ColumnMetadata c : insertableColumns()) if (c.isRequired()) out.add(c);
        return out;
    }

    /** First read-only, non-key column — used to trigger a "read only" error. */
    private ColumnMetadata firstReadonlyColumn() {
        for (ColumnMetadata c : allColumns) {
            if (c.isReadonly() && !c.isKey() && !c.isMirror() && !c.isPseudoColumn()) return c;
        }
        return null;
    }

    /** A realistic value to write. Prefers an allowed/real sample (varying by row for
     *  bulk inserts), else synthesizes a type-appropriate test value. */
    private String writeValue(ColumnMetadata col, int row) {
        List<String> av = col.getAllowedValues();
        if (!av.isEmpty()) return formatValue(col, av.get(row % av.size()));
        String[] real = sampleData.get(col.getName());
        if (real != null && real.length > 0) {
            String v = real[row % real.length];
            if (v == null) v = real[0];
            if (v != null) return formatValue(col, v);
        }
        switch (col.getDisplayType()) {
            case "numeric":  return String.valueOf(row + 1);
            case "boolean":  return (row % 2 == 0) ? "true" : "false";
            case "datetime": return "'2024-01-0" + Math.min(row + 1, 9) + " 00:00:00.000'";
            default:         return "'QGTest_" + col.getName() + (row > 0 ? String.valueOf(row) : "") + "'";
        }
    }

    /** A changed value for UPDATE SET — picks a different enum value or a modified string. */
    private String updateValue(ColumnMetadata col) {
        List<String> av = col.getAllowedValues();
        if (av.size() >= 2) return formatValue(col, av.get(1));
        if (!av.isEmpty()) return formatValue(col, av.get(0));
        switch (col.getDisplayType()) {
            case "numeric":  return "5";
            case "boolean":  return "false";
            case "datetime": return "'2024-06-01 00:00:00.000'";
            default:         return "'Updated_" + col.getName() + "'";
        }
    }

    /** WHERE-clause value identifying an existing row by key (real sample if available). */
    private String keyWhereValue(ColumnMetadata keyCol) {
        String[] real = sampleData.get(keyCol.getName());
        if (real != null && real.length > 0 && real[0] != null) return formatValue(keyCol, real[0]);
        return getSampleValue(keyCol);
    }

    private static String colList(List<ColumnMetadata> cols) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append("[").append(cols.get(i).getName()).append("]");
        }
        return sb.toString();
    }

    private String valueList(List<ColumnMetadata> cols, int row) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(writeValue(cols.get(i), row));
        }
        return sb.toString();
    }

    /** `[c1] = v1 AND [c2] = v2 ...` using the exact values written by writeValue()
     *  at the given row — pairs with an INSERT/bulk-insert so the round-trip SELECT
     *  that follows can look the row up by the values that were actually written. */
    private String equalsAndClause(List<ColumnMetadata> cols, int row) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(" AND ");
            sb.append("[").append(cols.get(i).getName()).append("] = ").append(writeValue(cols.get(i), row));
        }
        return sb.toString();
    }

    public List<String> generateInsertQueries() {
        List<String> queries = new ArrayList<>();
        String tbl = "[" + tableName + "]";
        List<ColumnMetadata> insertable = insertableColumns();
        List<ColumnMetadata> required   = requiredColumns();

        queries.add("-- ==========================================");
        queries.add("-- INSERT Queries — " + tableName);
        queries.add("-- ==========================================");

        if (insertable.isEmpty()) {
            queries.add("-- No insertable columns detected for this object.");
            return queries;
        }

        // Valid: required columns only (minimal valid insert)
        if (!required.isEmpty()) {
            queries.add("-- Valid: required columns only (expect PASS)");
            queries.add("INSERT INTO " + tbl + " (" + colList(required) + ") VALUES (" + valueList(required, 0) + ")");
            queries.add("");
        }

        // Valid: all insertable columns (required + optional)
        queries.add("-- Valid: all insertable columns (expect PASS)");
        queries.add("INSERT INTO " + tbl + " (" + colList(insertable) + ") VALUES (" + valueList(insertable, 0) + ")");
        queries.add("");

        // Round-trip check: the row just inserted must be readable back by the
        // values that were actually written (looked up via the required columns,
        // or the first insertable column if none are required).
        List<ColumnMetadata> rtLookup = required.isEmpty() ? List.of(insertable.get(0)) : required;
        queries.add("-- Round-trip check: verify the inserted row is readable back (expect PASS)");
        queries.add(buildSelectWithWhere(equalsAndClause(rtLookup, 0)));
        queries.add("");

        // Negative: one query per required column, providing only that column
        // (all other required columns omitted) → expect "X is required" error.
        if (required.size() >= 1) {
            queries.add("-- Negative: each required column alone, others omitted (expect 'required' error)");
            for (ColumnMetadata rc : required) {
                List<ColumnMetadata> single = new ArrayList<>();
                single.add(rc);
                queries.add("INSERT INTO " + tbl + " (" + colList(single) + ") VALUES (" + valueList(single, 0) + ")");
            }
            queries.add("");
        }

        // Negative: include a read-only column → expect "read only" error.
        ColumnMetadata ro = firstReadonlyColumn();
        if (ro != null) {
            List<ColumnMetadata> withRo = new ArrayList<>(required.isEmpty() ? insertable : required);
            withRo.add(ro);
            queries.add("-- Negative: includes read-only column [" + ro.getName() + "] (expect 'read only' error)");
            queries.add("INSERT INTO " + tbl + " (" + colList(withRo) + ") VALUES (" + valueList(withRo, 0) + ")");
            queries.add("");
        }

        // Bulk multi-row insert
        List<ColumnMetadata> bulkCols = required.isEmpty() ? insertable : required;
        queries.add("-- Bulk: multi-row insert (expect PASS)");
        StringBuilder bulk = new StringBuilder("INSERT INTO " + tbl + " (" + colList(bulkCols) + ") VALUES ");
        for (int r = 0; r < 3; r++) {
            if (r > 0) bulk.append(", ");
            bulk.append("(").append(valueList(bulkCols, r)).append(")");
        }
        queries.add(bulk.toString());
        queries.add("");

        terminate(queries);
        return queries;
    }

    public List<String> generateUpdateQueries() {
        List<String> queries = new ArrayList<>();
        String tbl = "[" + tableName + "]";
        ColumnMetadata keyCol = findKeyColumn();
        List<ColumnMetadata> updateable = updateableColumns();

        queries.add("-- ==========================================");
        queries.add("-- UPDATE Queries — " + tableName);
        queries.add("-- ==========================================");

        if (keyCol == null) {
            queries.add("-- No key column detected — cannot build a targeted UPDATE.");
            return queries;
        }
        String where = " WHERE [" + keyCol.getName() + "] = " + keyWhereValue(keyCol);

        if (updateable.isEmpty()) {
            queries.add("-- No updatable columns detected for this object.");
            return queries;
        }

        // Valid: set all updatable columns
        StringBuilder sets = new StringBuilder();
        for (int i = 0; i < updateable.size(); i++) {
            if (i > 0) sets.append(", ");
            sets.append("[").append(updateable.get(i).getName()).append("] = ").append(updateValue(updateable.get(i)));
        }
        queries.add("-- Valid: update all updatable columns (expect PASS)");
        queries.add("UPDATE " + tbl + " SET " + sets + where);
        queries.add("");

        // Round-trip check: the key row must read back with the newly-set value.
        queries.add("-- Round-trip check: verify the updated value is readable back (expect PASS)");
        queries.add("SELECT * FROM " + tbl + where
                + " AND [" + updateable.get(0).getName() + "] = " + updateValue(updateable.get(0)));
        queries.add("");

        // Negative: set a read-only column → expect "read only" error
        ColumnMetadata ro = firstReadonlyColumn();
        if (ro != null) {
            StringBuilder roSet = new StringBuilder();
            roSet.append("[").append(updateable.get(0).getName()).append("] = ").append(updateValue(updateable.get(0)));
            roSet.append(", [").append(ro.getName()).append("] = ").append(updateValue(ro));
            queries.add("-- Negative: update read-only column [" + ro.getName() + "] (expect 'read only' error)");
            queries.add("UPDATE " + tbl + " SET " + roSet + where);
            queries.add("");
        }

        terminate(queries);
        return queries;
    }

    public List<String> generateDeleteQueries() {
        List<String> queries = new ArrayList<>();
        String tbl = "[" + tableName + "]";
        ColumnMetadata keyCol = findKeyColumn();

        queries.add("-- ==========================================");
        queries.add("-- DELETE Queries — " + tableName);
        queries.add("-- ==========================================");

        if (keyCol == null) {
            queries.add("-- No key column detected — cannot build a targeted DELETE.");
            return queries;
        }
        String keyRef = "[" + keyCol.getName() + "]";

        String keyVal = keyWhereValue(keyCol);
        queries.add("-- Valid: delete an existing row by key (expect PASS — deletes real data!)");
        queries.add("DELETE FROM " + tbl + " WHERE " + keyRef + " = " + keyVal);
        queries.add("");

        // Round-trip check: the deleted row must no longer be readable by its key.
        queries.add("-- Round-trip check: verify the row no longer exists after DELETE (expect 0 rows)");
        queries.add("SELECT * FROM " + tbl + " WHERE " + keyRef + " = " + keyVal);
        queries.add("");

        // Negative: near-miss key that shouldn't exist → expect 0 rows affected / no error
        String neg = getNegativeSampleValue(keyCol);
        queries.add("-- Negative: non-existent key (expect 0 rows affected)");
        queries.add("DELETE FROM " + tbl + " WHERE " + keyRef + " = " + neg);
        queries.add("");

        terminate(queries);
        return queries;
    }
}
