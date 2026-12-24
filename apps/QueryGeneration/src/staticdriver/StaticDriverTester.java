package staticdriver;

import db.DriverShimLoader;
import model.ColumnMetadata;
import model.TableMetadata;
import parser.RsdParser;
import query.QueryGenerator;
import query.JoinValidator;
import query.ResultValidator;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Headless runner for the static-driver testing skill.
 *
 *   java -cp out-static;lib/* staticdriver.StaticDriverTester
 *        --conn "<connection string>" --jar "<driver.jar>" --rsd "<DB folder>"
 *        [--out <dir>] [--exclude A,B] [--tables A,B] [--driver-class <cls>]
 *        [--max-and-pairs N] [--max-baseline-rows N] [--log-wait-ms N]
 *
 * Discovers every RSD in the folder (sys_* excluded), generates filter / AND / enum
 * queries per the static-driver rules, executes them, validates each result against a
 * full SELECT * baseline, checks server-side pushdown from the driver log, and writes
 * an Excel report.
 */
public class StaticDriverTester {

    /** RSDs already covered by a dedicated implementation in the existing project. */
    private static final String DEFAULT_EXCLUDE = "ActivityHistories";

    private static final Set<String> CATEGORIES = new LinkedHashSet<>(List.of("filters", "and", "or", "enum", "subquery", "aggregate", "join"));
    static Connection PSEUDO_CONN;
    static List<TableMetadata> ALL_TABLES = new ArrayList<>();

    /** Legacy entry point: runs the whole suite (SELECT only unless other types are requested) into one workbook. */
    public static void main(String[] args) throws Exception {
        Suite.main(args);
    }

    /** Result of the SELECT part of a run. */
    public static class SelectRun {
        public List<TableReport> reports = new ArrayList<>();
        public List<String> excluded = new ArrayList<>(), unparsable = new ArrayList<>(), renamed = new ArrayList<>();
        public int sysOnly, rsdCount, sysCount;
    }

    /** Loaded objects: parsed RSDs (names mapped to the SQL object names) and sys_tables types. */
    static class Loaded { List<TableMetadata> tables; Map<String, String> sysTypes = new HashMap<>(); int sysOnly; }

    static Loaded loadObjects(Connection c, String rsd, SelectRun run) {
        List<TableMetadata> parsed = RsdParser.parseAllRsdFiles(rsd);
        List<String> unparsable = run.unparsable;
        Set<String> parsedNames = new HashSet<>();
        File[] rsdFiles = new File(rsd).listFiles((d, n) -> n.toLowerCase().endsWith(".rsd") && !n.toLowerCase().startsWith("sys_"));
        if (rsdFiles != null) for (File f : rsdFiles) {
            String n = f.getName().substring(0, f.getName().length() - 4);
            boolean ok = false;
            for (TableMetadata t : parsed) if (t.getTableName().equalsIgnoreCase(n)) ok = true;
            if (!ok) unparsable.add(n);
        }

        Map<String, String> sysTableTypes = new HashMap<>();   // lower name -> TABLE/VIEW
        Map<String, String> origNames = new HashMap<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT TableName, TableType FROM sys_tables")) {
            while (rs.next()) { sysTableTypes.put(rs.getString(1).toLowerCase(), rs.getString(2)); origNames.put(rs.getString(1).toLowerCase(), rs.getString(1)); }
        } catch (Exception e) {
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT TableName FROM sys_tables")) {
                while (rs.next()) { sysTableTypes.put(rs.getString(1).toLowerCase(), "TABLE"); origNames.put(rs.getString(1).toLowerCase(), rs.getString(1)); }
            } catch (Exception ignored) {}
        }
        // RSD file / title names can differ from the SQL object name (e.g. DealsInternal.rsd backs table Deals):
        // use the sys_tables name when the RSD name is not listed but the name without "Internal" is.
        List<TableMetadata> mapped = new ArrayList<>();
        for (TableMetadata t : parsed) {
            String lo = t.getTableName().toLowerCase();
            if (!sysTableTypes.isEmpty() && !sysTableTypes.containsKey(lo) && lo.endsWith("internal")
                    && sysTableTypes.containsKey(lo.substring(0, lo.length() - 8))) {
                String nn = t.getTableName().substring(0, t.getTableName().length() - 8);
                TableMetadata r = new TableMetadata(nn, t.getColumns());
                r.setInsertSupported(t.isInsertSupported()); r.setUpdateSupported(t.isUpdateSupported());
                r.setDeleteSupported(t.isDeleteSupported()); r.setCapabilitiesKnown(true);
                run.renamed.add(t.getTableName() + " -> " + nn);
                t = r;
            }
            mapped.add(t);
        }
        parsed = mapped;
        for (TableMetadata t : parsed) parsedNames.add(t.getTableName().toLowerCase());
        // Objects listed in sys_tables but without an RSD (dynamic / semi-dynamic): build their metadata from
        // sys_tablecolumns, else from the result set of SELECT * ... LIMIT 1. Nothing is created on the account.
        List<String> dynNames = new ArrayList<>();
        for (String n : sysTableTypes.keySet()) if (!n.startsWith("sys_") && !parsedNames.contains(n)) dynNames.add(n);
        if (!dynNames.isEmpty()) {
            Map<String, List<ColumnMetadata>> cols = sysColumns(c, new HashSet<>(dynNames));
            List<TableMetadata> built = new ArrayList<>(parsed);
            for (String n : dynNames) {
                List<ColumnMetadata> cl = cols.get(n);
                String how = "sys_tablecolumns";
                if (cl == null || cl.isEmpty()) { cl = resultSetColumns(c, origNames.getOrDefault(n, n)); how = "result set"; }
                if (cl == null || cl.isEmpty()) continue;
                TableMetadata dt = new TableMetadata(origNames.getOrDefault(n, n), cl, true);
                built.add(dt); parsedNames.add(n);
                run.renamed.add(n + " (metadata from " + how + ")");
            }
            parsed = built;
        }
        int sysOnly = 0;
        for (String n : sysTableTypes.keySet()) if (!n.startsWith("sys_") && !parsedNames.contains(n)) sysOnly++;

        Loaded L = new Loaded();
        L.tables = parsed; L.sysTypes = sysTableTypes; L.sysOnly = sysOnly;
        ALL_TABLES = parsed;
        return L;
    }

    /** Column metadata for dynamic objects from sys_tablecolumns, keyed by lower-case table name. Columns are matched by name
     *  with what SELECT * returns later; type = sys DataType, key / read-only flags when the driver reports them. */
    static Map<String, List<ColumnMetadata>> sysColumns(Connection c, Set<String> wanted) {
        Map<String, List<ColumnMetadata>> out = new HashMap<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM sys_tablecolumns")) {
            ResultSetMetaData m = rs.getMetaData();
            Map<String, Integer> ix = new HashMap<>();
            for (int i = 1; i <= m.getColumnCount(); i++) ix.put(m.getColumnName(i).toLowerCase(), i);
            Integer tn = ix.get("tablename"), cn = ix.get("columnname");
            if (tn == null || cn == null) return out;
            Integer dt = ix.containsKey("datatypename") ? ix.get("datatypename") : ix.get("datatype");
            Integer key = ix.get("iskey"), ro = ix.get("isreadonly"), req = ix.get("isrequired"), desc = ix.get("description");
            while (rs.next()) {
                String t = String.valueOf(rs.getString(tn)).toLowerCase();
                if (!wanted.contains(t)) continue;
                String type = dt == null ? "string" : String.valueOf(rs.getString(dt)).toLowerCase();
                boolean isKey = key != null && "true".equalsIgnoreCase(rs.getString(key));
                boolean isRo = ro != null && "true".equalsIgnoreCase(rs.getString(ro));
                boolean isReq = req != null && "true".equalsIgnoreCase(rs.getString(req)) && !isKey;
                String d = desc == null ? "" : String.valueOf(rs.getString(desc));
                // filterability is unknown for a dynamic object: treat every column as a candidate; the tests find where it is applied
                out.computeIfAbsent(t, k -> new ArrayList<>()).add(new ColumnMetadata(rs.getString(cn), type, isKey, isRo, true, false, false, "", true, d, isReq));
            }
        } catch (Exception ignored) {}
        return out;
    }

    /** Fallback: names and JDBC types from an empty result of SELECT * (no rows needed). */
    static List<ColumnMetadata> resultSetColumns(Connection c, String table) {
        List<ColumnMetadata> out = new ArrayList<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM [" + table + "] LIMIT 1")) {
            ResultSetMetaData m = rs.getMetaData();
            for (int i = 1; i <= m.getColumnCount(); i++)
                out.add(new ColumnMetadata(m.getColumnName(i), String.valueOf(m.getColumnTypeName(i)).toLowerCase(), false, false, true, false, false, "", true, "", false));
        } catch (Exception ignored) {}
        return out;
    }

    /** Tests the RSD-backed objects selected by {@code only} (all when empty). */
    public static SelectRun runSelect(Connection c, File logFile, String rsd, Connection pseudoConn,
                                      Set<String> exclude, Set<String> only, int maxPairs, int maxBaseline, long logWait,
                                      Map<String, String> requiredSeeds) throws Exception {
        REQ_SEEDS.putAll(requiredSeeds);
        SelectRun run = new SelectRun();
        PSEUDO_CONN = pseudoConn;
        Loaded L = loadObjects(c, rsd, run);
        List<TableMetadata> parsed = L.tables;
        Map<String, String> sysTableTypes = L.sysTypes;
        int sysOnly = L.sysOnly;
        Set<String> parsedNames = new HashSet<>();
        for (TableMetadata t : parsed) parsedNames.add(t.getTableName().toLowerCase());
        List<TableReport> reports = run.reports;
        List<String> excluded = run.excluded;
        for (TableMetadata t : parsed) {
            String lo = t.getTableName().toLowerCase();
            if (exclude.contains(lo)) { excluded.add(t.getTableName()); continue; }
            if (!only.isEmpty() && !only.contains(lo) && !only.contains(lo + "internal")) continue;
            TableReport tr = new TableReport(t);
            tr.objectType = sysTableTypes.getOrDefault(lo, "TABLE");
            t.setTableType(tr.objectType);
            reports.add(tr);
        }
        for (String r : run.renamed) System.out.println("RSD name mapped to SQL object: " + r);
        System.out.println("RSD-backed objects to test: " + reports.size()
                + (excluded.isEmpty() ? "" : "  (excluded: " + String.join(", ", excluded) + ")")
                + (sysOnly > 0 ? "  [" + sysOnly + " sys_tables object(s) without RSD are NOT tested]" : ""));

        // ── Test each object ─────────────────────────────────────────────────
        // Objects with no input columns run first so their real values are available (POOL)
        // to seed the required / input columns of the objects that depend on them.
        List<TableReport> runOrder = new ArrayList<>(reports);
        runOrder.sort(Comparator.comparingInt(r -> hasInputColumn(r.meta) ? 1 : 0));
        int n = 0;
        for (TableReport tr : runOrder) {
            n++;
            System.out.printf("[%d/%d] %s ...%n", n, reports.size(), tr.name());
            try {
                runTable(tr, c, logFile, maxPairs, maxBaseline, logWait);
            } catch (Throwable t) {
                TestRecord r = new TestRecord();
                r.category = "Runner"; r.query = "(runner error)"; r.status = "FAIL";
                r.error = String.valueOf(t.getMessage()); r.result = "ERROR: " + r.error;
                tr.records.add(r);
            }
            System.out.printf("      pass=%d warn=%d fail=%d%n", tr.count("PASS"), tr.count("WARN"), tr.count("FAIL"));
        }

        run.sysOnly = sysOnly; run.rsdCount = parsedNames.size(); run.sysCount = sysTableTypes.size();
        return run;
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  Per-object test
    // ══════════════════════════════════════════════════════════════════════════

    private static void runTable(TableReport tr, Connection c, File logFile, int maxPairs,
                                 int maxBaseline, long logWait) {
        TableMetadata t = tr.meta;
        String tbl = t.getTableName();

        // Baseline: full SELECT * (no cap unless --max-baseline-rows), the ground truth.
        List<String> baseCols = new ArrayList<>();
        List<String[]> baseRows = new ArrayList<>();
        boolean complete = true;
        long from = size(logFile);
        Map<String, String[]> reqVals = resolveRequired(t);
        String reqWhere = requiredWhere(t, reqVals);
        String baseSql = "";
        TestRecord base = new TestRecord();
        List<String> discoveredNotes = new ArrayList<>();
        for (int attempt = 0; attempt < 4; attempt++) {
            baseSql = "SELECT * FROM [" + tbl + "]" + (reqWhere.isEmpty() ? "" : " WHERE " + reqWhere);
            base = new TestRecord();
            baseCols.clear(); baseRows.clear(); complete = true;
            base.category = "Baseline"; base.query = baseSql + ";";
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(baseSql)) {
                ResultSetMetaData m = rs.getMetaData();
                int cc = m.getColumnCount();
                for (int i = 1; i <= cc; i++) baseCols.add(m.getColumnName(i));
                while (rs.next()) {
                    if (maxBaseline > 0 && baseRows.size() >= maxBaseline) { complete = false; break; }
                    String[] row = new String[cc];
                    for (int i = 0; i < cc; i++) row[i] = rs.getString(i + 1);
                    baseRows.add(row);
                }
                base.status = baseRows.isEmpty() ? "WARN" : "PASS";
                base.actualRows = baseRows.size();
                base.result = baseRows.size() + " row(s) returned" + (complete ? "" : " (capped)");
                base.comments = baseRows.isEmpty() ? "Table returned no rows — filters cannot be verified against data." : "Baseline for all filter checks.";
                if (!discoveredNotes.isEmpty()) base.comments += " Required filter(s) found automatically: " + String.join("; ", discoveredNotes) + ".";
            } catch (Exception e) {
                complete = false;
                base.status = "FAIL"; base.error = msg(e); base.result = "ERROR: " + base.error;
                base.comments = errorQuality(base.error);
                tr.baselineError = base.error;
                String note = discoverRequired(c, t, base.error, reqVals);
                if (note != null) {
                    discoveredNotes.add(note);
                    reqWhere = requiredWhere(t, reqVals);
                    tr.baselineError = "";
                    base.request = "";
                    continue;                      // retry the baseline with the discovered filter
                }
                if (attempt > 0 && reqVals.size() > 0)
                    base.comments += " Tried required filter(s) " + String.join("; ", discoveredNotes) + " but the query still failed; enter a valid value in the UI.";
            }
            break;
        }
        base.request = captureRequest(logFile, from, logWait);
        String baselineRequest = base.request;
        tr.baselineRows = baseRows.size();
        tr.baselineComplete = complete && base.error.isEmpty();
        tr.records.add(base);
        tr.records.add(dataMappingCheck(t, baseCols, baseRows, base.error.isEmpty()));
        tr.records.add(duplicateColumnCheck(t, baseCols));
        tr.records.add(duplicateKeyCheck(t, baseCols, baseRows, complete && base.error.isEmpty()));

        // Sample values + a single real row used to anchor AND combinations.
        Map<String, String[]> sample = new LinkedHashMap<>();
        Map<String, String> anchor = new LinkedHashMap<>();
        collectSamples(baseCols, baseRows, sample, anchor);
        if (sample.isEmpty()) fallbackSamples(c, baseSql, sample, anchor);
        for (Map.Entry<String, String[]> e : reqVals.entrySet()) {
            sample.put(e.getKey(), e.getValue());
            anchor.put(e.getKey(), e.getValue()[0]);
        }
        for (Map.Entry<String, String[]> e : sample.entrySet()) POOL.put((tbl + "." + e.getKey()).toLowerCase(), e.getValue());
        seedFromPool(t, sample);

        List<TableMetadata> related = new ArrayList<>();
        List<String[]> fks = foreignKeys(c, t);
        for (String[] fk : fks) for (int k : new int[]{0, 2}) {
            for (TableMetadata o : ALL_TABLES)
                if (o.getTableName().equalsIgnoreCase(fk[k]) && !o.getTableName().equalsIgnoreCase(tbl)
                        && related.stream().noneMatch(x -> x.getTableName().equalsIgnoreCase(o.getTableName()))) related.add(o);
        }
        QueryGenerator gen = new QueryGenerator(tbl, t.getColumns(), t.getColumns(), sample, "", "", related);
        gen.setForeignKeys(fks);
        gen.setCategories(CATEGORIES);
        gen.setStaticMode(true);
        gen.setMaxAndPairs(maxPairs);
        gen.setAnchorRow(anchor);
        List<String> lines = gen.generateAllQueries();

        TestRecord pe = pseudoExposureCheck(t, reqWhere);
        if (!pe.status.isEmpty()) tr.records.add(pe);
        tr.records.addAll(handling404(c, t, tbl, baseCols, baseRows, tr.baselineComplete, sample, reqWhere, baselineRequest, logFile, logWait));

        String marker = null;
        for (String line : lines) {
            String q = line.trim();
            if (q.isEmpty()) continue;
            if (q.startsWith("--")) {
                if (q.startsWith("-- @")) marker = q;
                continue;
            }
            boolean join = JoinValidator.isJoin(q);
            boolean agg = !join && isAggregate(q);
            // Plain SELECT * / LIMIT / ORDER BY / invalid-name probes are not part of the filter scope.
            if (!join && !agg && ResultValidator.extractWhere(q) == null) { marker = null; continue; }
            tr.records.add(execute(c, t, q, marker, baseCols, baseRows, tr.baselineComplete,
                    baselineRequest, logFile, logWait));
            if (!join && !agg) for (String col : ResultValidator.filterColumns(q)) tr.testedColumns.add(col.toLowerCase());
            marker = null;
        }
        // remaining QA-skill checks, built on top of the runs above (missing date operators, path params, boolean variants, solo counts)
        tr.records.addAll(ExtraChecks.run(c, t, tbl, baseCols, baseRows, tr.baselineComplete, sample, reqWhere, baselineRequest, logFile, logWait, new ArrayList<>(tr.records)));
        ExtraChecks.postProcess(t, tr.records);
    }

    static boolean isAggregate(String q) {
        return q.toUpperCase().matches("(?s)^\\s*SELECT\\s+(DISTINCT\\s+.*|.*\\b(COUNT|SUM|AVG|MIN|MAX)\\s*\\(.*)\\bFROM\\b.*");
    }

    /** Foreign keys touching this object: sys_foreignkeys first, then RSD references="Table.col". */
    private static final Map<String, List<String[]>> FK_CACHE = new HashMap<>();
    private static List<String[]> foreignKeys(Connection c, TableMetadata t) {
        List<String[]> all = FK_CACHE.computeIfAbsent("*", k -> {
            List<String[]> out = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM sys_foreignkeys")) {
                ResultSetMetaData m = rs.getMetaData();
                int cT = -1, cC = -1, pT = -1, pC = -1;
                for (int i = 1; i <= m.getColumnCount(); i++) {
                    String n = m.getColumnName(i).toLowerCase();
                    if (n.equals("tablename") || n.equals("childtablename") || n.equals("fktablename")) cT = i;
                    else if (n.equals("columnname") || n.equals("childcolumnname") || n.equals("fkcolumnname")) cC = i;
                    else if (n.equals("primarykeytablename") || n.equals("referencedtablename") || n.equals("pktablename")) pT = i;
                    else if (n.equals("primarykeycolumnname") || n.equals("referencedcolumnname") || n.equals("pkcolumnname")) pC = i;
                }
                if (cT > 0 && cC > 0 && pT > 0 && pC > 0) while (rs.next()) {
                    String[] fk = {rs.getString(cT), rs.getString(cC), rs.getString(pT), rs.getString(pC)};
                    if (fk[0] != null && fk[1] != null && fk[2] != null && fk[3] != null && seen.add(String.join("|", fk).toLowerCase())) out.add(fk);
                }
            } catch (Exception ignored) {}
            for (TableMetadata o : ALL_TABLES) for (ColumnMetadata col : o.getColumns()) {
                String ref = col.getReferences();
                if (ref == null || !ref.contains(".")) continue;
                String[] fk = {o.getTableName(), col.getName(), ref.substring(0, ref.indexOf('.')), ref.substring(ref.indexOf('.') + 1)};
                if (seen.add(String.join("|", fk).toLowerCase())) out.add(fk);
            }
            return out;
        });
        List<String[]> mine = new ArrayList<>();
        for (String[] fk : all) if (fk[0].equalsIgnoreCase(t.getTableName()) || fk[2].equalsIgnoreCase(t.getTableName())) {
            boolean known = false;
            for (TableMetadata o : ALL_TABLES) if (o.getTableName().equalsIgnoreCase(fk[0])) known = true;
            boolean known2 = false;
            for (TableMetadata o : ALL_TABLES) if (o.getTableName().equalsIgnoreCase(fk[2])) known2 = true;
            if (known && known2) mine.add(fk);
        }
        return mine;
    }

    // ── 404 / non-existing value handling (spec 10) ──────────────────────────

    /**
     * For every key / mirror / input column that the RSD says is filtered with "=" server-side:
     * WHERE col IN (existing, nonexistent) and (col = existing OR col = nonexistent). The API answers 404 for the
     * missing value; the driver must ignore that 404 and still return the existing record. Other API errors
     * (400, 403 ...) must NOT be swallowed.
     */
    private static List<TestRecord> handling404(Connection c, TableMetadata t, String tbl, List<String> baseCols,
                                                List<String[]> baseRows, boolean complete, Map<String, String[]> sample,
                                                String reqWhere, String baselineRequest, File logFile, long logWait) {
        List<TestRecord> out = new ArrayList<>();
        for (ColumnMetadata col : t.getColumns()) {
            boolean candidate = col.isKey() || col.isMirror() || col.isInputOnly();
            if (!candidate || col.isRequired() && !col.isKey() && !col.isMirror() && !col.isInputOnly()) continue;
            String d = col.getSupportedOperators();
            boolean eq = d == null || d.isBlank() || Arrays.stream(d.split(",")).anyMatch(x -> x.trim().equals("="));
            String type = col.getDisplayType();
            if (!eq || type.equals("boolean") || type.equals("binary") || type.equals("datetime")) continue;
            String[] sv = sample.get(col.getName());
            if (sv == null || sv[0] == null) continue;
            String good = sv[0];
            String bad = type.equals("numeric") ? "999999999" : good + "_zz_nonexistent";
            String g = type.equals("numeric") ? good : "'" + good.replace("'", "''") + "'";
            String b = type.equals("numeric") ? bad : "'" + bad + "'";
            String ref = "[" + col.getName() + "]";
            String pre = reqWhere.isEmpty() || col.isRequired() ? "" : reqWhere + " AND ";
            String[] qs = {
                "SELECT * FROM [" + tbl + "] WHERE " + pre + ref + " IN (" + g + ", " + b + ");",
                "SELECT * FROM [" + tbl + "] WHERE " + pre + "(" + ref + " = " + g + " OR " + ref + " = " + b + ");"};
            for (String q : qs) {
                TestRecord r = execute(c, t, q, "-- @404", baseCols, baseRows, complete, baselineRequest, logFile, logWait);
                r.category = "404 / non-existing value (" + (q.contains(" IN ") ? "IN" : "OR") + ")";
                String low = String.valueOf(r.error).toLowerCase();
                if (!r.error.isEmpty()) {
                    r.status = "FAIL";
                    r.comments = (low.contains("404") || low.contains("not found")
                            ? "BUG: the API answered 404 for the non-existing value and the driver did not ignore it - the record for the existing value is lost. "
                            : "The query failed with an API error (not a 404): the driver must expose it, but a missing record should not cause 400/403. Verify against the API. ")
                            + r.comments;
                } else {
                    String goodOnly = q.replace(", " + b, "").replace(" OR " + ref + " = " + b, "");
                    Integer ec = complete ? ResultValidator.expectedCount(goodOnly, baseCols, baseRows) : null;
                    int exp = ec == null ? -1 : ec;
                    r.expectedRows = exp >= 0 ? exp : r.expectedRows;
                    boolean input = baseCols.stream().noneMatch(x -> x.equalsIgnoreCase(col.getName()));
                    if (r.actualRows != null && r.actualRows == 0 && !input) {
                        r.status = "FAIL";
                        r.comments = "BUG: the existing value returned no rows - the non-existing value spoiled the whole query. " + r.comments;
                    } else if (exp >= 0 && r.actualRows != null && !input && r.actualRows != exp) {
                        r.status = "FAIL";
                        r.comments = "Expected " + exp + " row(s) (only the existing value matches) but got " + r.actualRows + ". " + r.comments;
                    } else if (!"FAIL".equals(r.faStatus)) {
                        r.status = r.actualRows != null && r.actualRows > 0 || input ? "PASS" : "WARN";
                    }
                }
                out.add(r);
            }
            // E2 / E3 (edge rows): a value that cannot exist, and the empty string. 0 rows is only a PASS when the API
            // itself answered 404; any other API error is shown as it is, never turned into "0 rows".
            List<String> edge = new ArrayList<>();
            if (type.equals("numeric")) edge.add("= -99999");
            else { edge.add("= '00000_does_not_exist'"); edge.add("= ''"); }
            for (String e : edge) {
                String q = "SELECT * FROM [" + tbl + "] WHERE " + pre + ref + " " + e + ";";
                long from = logFile.length();
                TestRecord r = execute(c, t, q, "-- @edge", baseCols, baseRows, complete, baselineRequest, logFile, logWait);
                String slice = ApiLogCapture.readFromQuiet(logFile, from).toLowerCase();
                boolean api404 = slice.contains(" 404") || slice.contains("status: 404") || slice.contains("\"404\"") || slice.contains("not found");
                r.category = e.equals("= ''") ? "Edge: empty string" : "Edge: non-existing value";
                if (!r.error.isEmpty()) {
                    r.status = "WARN";
                    r.comments = "The API returned an error and the driver exposed it as it is (shown in Result). Confirm it is the API's own response: " + r.comments;
                } else if (r.actualRows != null && r.actualRows == 0) {
                    r.status = api404 ? "PASS" : "WARN";
                    r.comments = api404 ? "0 rows returned because the API answered 404 for the value (expected)."
                                        : "0 rows returned but no 404 was seen in the log - the filter may have been evaluated by the driver; confirm the API response. " + r.comments;
                } else if (r.actualRows != null) {
                    r.status = "FAIL";
                    r.comments = "BUG: " + r.actualRows + " row(s) returned for a value that cannot exist. " + r.comments;
                }
                out.add(r);
            }
        }
        return out;
    }

    /** With PseudoColumns=*=* the pseudo columns must show up in SELECT * (spec 8.2). */
    private static TestRecord pseudoExposureCheck(TableMetadata t, String reqWhere) {
        TestRecord r = new TestRecord();
        r.category = "Pseudo columns exposed";
        List<String> pc = new ArrayList<>();
        for (ColumnMetadata c : t.getColumns()) if (c.isPseudoColumn()) pc.add(c.getName());
        if (pc.isEmpty()) { r.status = ""; return r; }
        r.query = "SELECT * FROM [" + t.getTableName() + "]" + (reqWhere.isEmpty() ? "" : " WHERE " + reqWhere) + " LIMIT 1;   -- connection has PseudoColumns=*=*";
        r.column = String.join(", ", pc);
        if (PSEUDO_CONN == null) { r.status = "WARN"; r.result = "No PseudoColumns connection available"; return r; }
        try (Statement st = PSEUDO_CONN.createStatement(); ResultSet rs = st.executeQuery(r.query.substring(0, r.query.indexOf(";")))) {
            ResultSetMetaData m = rs.getMetaData();
            Set<String> have = new HashSet<>();
            for (int i = 1; i <= m.getColumnCount(); i++) have.add(m.getColumnName(i).toLowerCase());
            List<String> missing = new ArrayList<>();
            for (String p : pc) if (!have.contains(p.toLowerCase())) missing.add(p);
            r.actualRows = null;
            r.status = missing.isEmpty() ? "PASS" : "FAIL";
            r.result = missing.isEmpty() ? pc.size() + " pseudo column(s) returned in the result set" : "Missing from the result: " + String.join(", ", missing);
            r.comments = "Pseudo columns are declared with <input> in the RSD and are only returned when the connection string has PseudoColumns=*=* (property format TableName=Column; * wildcard).";
        } catch (Exception e) {
            r.status = "FAIL"; r.error = msg(e); r.result = "ERROR: " + r.error;
            r.comments = "SELECT with PseudoColumns=*=* failed.";
        }
        return r;
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  Data-integrity checks on the baseline: duplicate columns, duplicate records
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * Data-mapping check on the baseline SELECT *: every column declared in the RSD must be returned
     * (exact name), columns returned but undeclared or NULL in every row are flagged, and each
     * non-null value must be valid for its declared SQL-92 type family (numeric / datetime / boolean).
     */
    private static TestRecord dataMappingCheck(TableMetadata t, List<String> returned, List<String[]> rows, boolean baselineOk) {
        TestRecord r = new TestRecord();
        r.category = "Integrity: data mapping";
        r.query = "-- Data mapping check: RSD columns vs SELECT * [" + t.getTableName() + "] (presence, non-null data, value types)";
        if (!baselineOk || returned.isEmpty()) {
            r.status = "FAIL"; r.result = "SELECT * failed — data mapping could not be verified";
            r.comments = "Fix the SELECT * error first.";
            return r;
        }
        Set<String> retSet = new LinkedHashSet<>(returned);
        Set<String> declSet = new LinkedHashSet<>();
        for (ColumnMetadata c : t.getColumns()) declSet.add(c.getName());
        List<String> unmapped = new ArrayList<>(), undeclared = new ArrayList<>(), allNull = new ArrayList<>(), caseOnly = new ArrayList<>();
        for (String d : declSet) if (!retSet.contains(d)) {
            if (indexOf(returned, d) >= 0) caseOnly.add(d + " (returned as " + returned.get(indexOf(returned, d)) + ")"); else unmapped.add(d);
        }
        for (String x : returned) if (!declSet.contains(x) && indexOf(new ArrayList<>(declSet), x) < 0) undeclared.add(x);

        List<String> badTypes = new ArrayList<>();
        for (ColumnMetadata c : t.getColumns()) {
            int i = returned.indexOf(c.getName());
            if (i < 0) continue;
            String type = c.getDisplayType();
            int nonNull = 0, bad = 0; String example = null;
            for (String[] row : rows) {
                String v = i < row.length ? row[i] : null;
                if (v == null || v.isEmpty()) continue;
                nonNull++;
                boolean ok = switch (type) {
                    case "numeric" -> isNumeric(v);
                    case "boolean" -> v.equalsIgnoreCase("true") || v.equalsIgnoreCase("false") || v.equals("0") || v.equals("1");
                    case "datetime" -> isDateTime(v);
                    default -> true;
                };
                if (!ok) { bad++; if (example == null) example = v; }
            }
            if (!rows.isEmpty() && nonNull == 0) allNull.add(c.getName());
            if (bad > 0) badTypes.add(c.getName() + " [" + type + "]: " + bad + " of " + nonNull + " value(s) not valid, e.g. '" + (example.length() > 40 ? example.substring(0, 40) + "…" : example) + "'");
        }

        StringBuilder m = new StringBuilder();
        m.append(declSet.size()).append(" declared, ").append(returned.size()).append(" returned. ");
        String status = "PASS";
        if (!unmapped.isEmpty()) { status = "FAIL"; m.append("Not mapped (declared but absent from SELECT *): ").append(String.join(", ", unmapped)).append(". "); }
        if (!caseOnly.isEmpty()) { status = "FAIL"; m.append("Name mismatch (case): ").append(String.join(", ", caseOnly)).append(". "); }
        if (!badTypes.isEmpty()) { status = "FAIL"; m.append("Values do not match the declared type — ").append(String.join("; ", badTypes)).append(". "); }
        if (!undeclared.isEmpty()) { if (status.equals("PASS")) status = "WARN"; m.append("Returned but not declared in the RSD: ").append(String.join(", ", undeclared)).append(". "); }
        if (!allNull.isEmpty()) { if (status.equals("PASS")) status = "WARN"; m.append("Declared but NULL in every row (possibly unmapped from the API): ").append(String.join(", ", allNull)).append(". "); }
        if (status.equals("PASS")) m.append("All declared columns are returned, contain data and hold values valid for their types.");
        r.status = status; r.result = m.toString().trim();
        r.comments = status.equals("PASS") ? "Data mapping verified on " + rows.size() + " row(s)." : "Review the mapping of the listed columns in the RSD.";
        return r;
    }

    private static boolean isNumeric(String v) { try { new java.math.BigDecimal(v.trim()); return true; } catch (Exception e) { return false; } }

    private static boolean isDateTime(String v) {
        String t = v.trim();
        String iso = (t.contains(" ") && !t.contains("T")) ? t.replace(" ", "T") : t;
        try { java.time.OffsetDateTime.parse(iso); return true; } catch (Exception ignore) {}
        try { java.time.LocalDateTime.parse(iso); return true; } catch (Exception ignore) {}
        try { java.time.LocalDate.parse(iso); return true; } catch (Exception ignore) {}
        try { java.time.LocalTime.parse(iso); return true; } catch (Exception ignore) {}
        try { java.time.Instant.parse(iso); return true; } catch (Exception ignore) {}
        try { java.time.ZonedDateTime.parse(iso); return true; } catch (Exception ignore) {}
        return false;
    }

    private static TestRecord duplicateColumnCheck(TableMetadata t, List<String> returned) {
        TestRecord r = new TestRecord();
        r.category = "Integrity: duplicate columns";
        r.query = "-- Duplicate column check: RSD columns + SELECT * [" + t.getTableName() + "] result columns";
        List<String> declared = new ArrayList<>();
        for (ColumnMetadata c : t.getColumns()) declared.add(c.getName());
        List<String> dupDecl = duplicates(declared), dupRet = duplicates(returned);
        StringBuilder m = new StringBuilder();
        if (!dupDecl.isEmpty()) m.append("Duplicate column(s) declared in the RSD: ").append(String.join(", ", dupDecl)).append(". ");
        if (!dupRet.isEmpty()) m.append("Duplicate column(s) in the SELECT * result: ").append(String.join(", ", dupRet)).append(". ");
        if (m.length() == 0) {
            r.status = "PASS";
            r.result = declared.size() + " declared / " + returned.size() + " returned column(s), no duplicates";
            r.comments = "Every column name is unique (case-insensitive) in the RSD and in the SELECT * result.";
        } else {
            r.status = "FAIL"; r.result = m.toString().trim(); r.comments = "Column names must be unique.";
        }
        return r;
    }

    private static TestRecord duplicateKeyCheck(TableMetadata t, List<String> cols, List<String[]> rows, boolean complete) {
        TestRecord r = new TestRecord();
        r.category = "Integrity: duplicate records";
        List<String> keys = new ArrayList<>();
        for (ColumnMetadata c : t.getColumns()) if (c.isKey() && !c.isPseudoColumn()) keys.add(c.getName());
        r.query = "-- Duplicate record check on " + (keys.isEmpty() ? "all columns (no primary key in RSD)" : "primary key [" + String.join(", ", keys) + "]");
        if (rows.isEmpty()) {
            r.status = "WARN"; r.result = "No rows returned"; r.comments = "Nothing to check for duplicates.";
            return r;
        }
        int[] idx;
        if (keys.isEmpty()) {
            idx = new int[cols.size()];
            for (int i = 0; i < idx.length; i++) idx[i] = i;
        } else {
            List<Integer> l = new ArrayList<>();
            for (String k : keys) { int i = indexOf(cols, k); if (i < 0) { r.status = "FAIL"; r.result = "Key column [" + k + "] missing from SELECT * result"; r.comments = "Cannot verify key uniqueness."; return r; } l.add(i); }
            idx = l.stream().mapToInt(Integer::intValue).toArray();
        }
        Map<String, Integer> seen = new LinkedHashMap<>();
        int nullKeys = 0;
        for (String[] row : rows) {
            StringBuilder sb = new StringBuilder();
            boolean anyNull = false;
            for (int i : idx) { String v = i < row.length ? row[i] : null; if (v == null) anyNull = true; sb.append(v).append(''); }
            if (!keys.isEmpty() && anyNull) { nullKeys++; continue; }
            seen.merge(sb.toString(), 1, Integer::sum);
        }
        List<String> dups = new ArrayList<>();
        int dupRows = 0;
        for (Map.Entry<String, Integer> e : seen.entrySet()) if (e.getValue() > 1) {
            dupRows += e.getValue() - 1;
            if (dups.size() < 10) dups.add(e.getKey().replace('', '|') + " x" + e.getValue());
        }
        String scope = complete ? "" : " (baseline capped — only the fetched rows were checked)";
        if (dupRows == 0) {
            r.status = nullKeys > 0 ? "WARN" : "PASS";
            r.result = rows.size() + " row(s), no duplicate " + (keys.isEmpty() ? "records" : "primary keys") + scope;
            r.comments = nullKeys > 0 ? nullKeys + " row(s) have a NULL primary key value." : "All " + (keys.isEmpty() ? "rows are distinct." : "primary key values are unique.");
        } else {
            r.status = "FAIL";
            r.result = dupRows + " duplicate " + (keys.isEmpty() ? "record(s)" : "record(s) sharing a primary key") + ": " + String.join("; ", dups) + scope;
            r.comments = keys.isEmpty() ? "Identical rows returned more than once — likely a paging/fan-out bug." : "Primary key values must be unique; duplicates suggest paging overlap or a fan-out bug.";
        }
        return r;
    }

    private static List<String> duplicates(List<String> names) {
        Map<String, Integer> c = new LinkedHashMap<>();
        for (String n : names) c.merge(n.toLowerCase(), 1, Integer::sum);
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : c.entrySet()) if (e.getValue() > 1) out.add(e.getKey());
        return out;
    }

    private static int indexOf(List<String> cols, String name) {
        for (int i = 0; i < cols.size(); i++) if (cols.get(i).equalsIgnoreCase(name)) return i;
        return -1;
    }

    private static final Map<String, JoinValidator.Table> JOIN_TABLES = new HashMap<>();

    static TestRecord execute(Connection c, TableMetadata t, String query, String marker, List<String> baseCols,
                                      List<String[]> baseRows, boolean baselineComplete,
                                      String baselineRequest, File logFile, long logWait) {
        TestRecord r = new TestRecord();
        r.query = query;
        boolean join = JoinValidator.isJoin(query);
        boolean agg = !join && isAggregate(query);
        boolean sub = !join && !agg && query.toUpperCase().contains("(SELECT ");
        boolean enumNeg = QueryGenerator.ENUM_NEG_MARK.equals(marker);
        boolean neg = QueryGenerator.NEG_MARK.equals(marker);
        boolean andKeys = QueryGenerator.AND_KEYS_MARK.equals(marker);
        if (join || agg) {
            r.column = ""; r.operator = join ? "JOIN" : "AGGREGATE";
        } else {
            r.column = String.join(", ", ResultValidator.filterColumns(query));
            r.operator = operators(query);
        }
        List<FilterAnalysis.Pred> preds = (join || agg) ? List.of() : FilterAnalysis.predicates(ResultValidator.extractWhere(query));
        boolean orSame = preds.size() == 1 && preds.get(0).viaOr;
        r.category = enumNeg ? "Enum negative"
                : join ? "JOIN"
                : agg ? "Aggregate"
                : sub ? "Subquery (" + (query.toUpperCase().contains(" NOT IN (SELECT") ? "NOT IN" : "IN") + ")"
                : neg ? "Negative (near-miss value)"
                : andKeys ? "AND (key columns)"
                : orSame ? "OR (same column)"
                : query.toUpperCase().contains(" OR ") ? "OR (different columns)"
                : query.toUpperCase().contains(" AND ") && ResultValidator.filterColumns(query).size() > 1 ? "AND (non-key columns)"
                : "Single-column filter";
        for (ColumnMetadata mc : t.getColumns()) {
            boolean used = false;
            for (String fc : ResultValidator.filterColumns(query)) if (fc.equalsIgnoreCase(mc.getName())) used = true;
            if (used && mc.isMirror() && r.category.equals("Single-column filter")) { r.category = "Single-column filter (mirror column)"; break; }
            if (used && mc.isPseudoColumn() && r.category.startsWith("Single-column")) { r.category = "Single-column filter (pseudo column)"; break; }
        }

        String exec = query.endsWith(";") ? query.substring(0, query.length() - 1).trim() : query;
        long from = size(logFile);
        List<String[]> sample = new ArrayList<>();
        List<String> cols = new ArrayList<>();
        int total = 0;
        Exception err = null;
        int cap = join ? JoinValidator.MAX_EXPECTED : 150;
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(exec)) {
            ResultSetMetaData m = rs.getMetaData();
            int cc = m.getColumnCount();
            for (int i = 1; i <= cc; i++) cols.add(m.getColumnName(i));
            while (rs.next()) {
                total++;
                if (sample.size() < cap) {
                    String[] row = new String[cc];
                    for (int i = 0; i < cc; i++) row[i] = rs.getString(i + 1);
                    sample.add(row);
                }
            }
        } catch (Exception e) { err = e; }
        List<String> reqs = captureRequests(logFile, from, logWait);
        r.request = String.join("\n\n", reqs);
        r.requestCount = reqs.size();
        FilterAnalysis.Result fa = (join || agg) ? new FilterAnalysis.Result() : FilterAnalysis.analyse(query, t, baselineRequest, reqs);
        r.pushdown = fa.pushdown;
        r.faStatus = fa.status; r.faAnalysis = fa.analysis;
        if (join || agg) r.faAnalysis = reqs.isEmpty() ? "" : "API: " + FilterAnalysis.firstLine(reqs.get(0)) + (reqs.size() > 1 ? "  (+" + (reqs.size() - 1) + " more request(s))" : "") + ".";

        if (!join && !agg && !sub && baselineComplete && err == null) r.expectedRows = ResultValidator.expectedCount(query, baseCols, baseRows);

        if (err != null) {
            r.error = msg(err);
            r.result = "ERROR: " + r.error;
            String quality = errorQuality(r.error);
            if (enumNeg) {
                boolean codeOnly = isCodeOnly(r.error);
                r.status = codeOnly ? "FAIL" : "PASS";
                r.comments = codeOnly
                    ? "Negative enum test: the driver returned only an error code/status - the server's error message was not surfaced (the valid values should be listed). " + quality
                    : "Negative enum test: invalid value was rejected and the driver surfaced a descriptive error. " + quality;
            } else {
                r.status = "FAIL";
                r.comments = "Query raised an error. " + quality;
            }
            return finish(r);
        }

        r.actualRows = total;
        r.result = total + " row(s) returned";
        if (enumNeg) {
            if (total == 0) {
                r.status = "WARN";
                r.comments = "Negative enum test: invalid value was accepted without any error and returned 0 rows - "
                           + "neither the driver nor the server reported that the value is not allowed.";
            } else {
                r.status = "FAIL";
                r.comments = "Negative enum test: invalid value returned " + total + " row(s) - filter not applied.";
            }
            return finish(r);
        }
        if (join) {
            ResultValidator.Verdict v = JoinValidator.validate(query, sample, total, name -> joinTable(c, name));
            r.status = v.status; r.comments = v.message;
            return finish(r);
        }
        if (sub) {
            Verdict2 v = subqueryVerdict(c, query, total, baseCols, baseRows, baselineComplete, r);
            r.status = v.status; r.comments = v.message;
            return finish(r);
        }
        // Input columns (pseudocolumns / path parameters) are request parameters, not result columns:
        // the baseline cannot say how many rows they should return, so only the absence of an error counts.
        if (!agg && !baseCols.isEmpty() && !andKeys) {
            List<String> fc = ResultValidator.filterColumns(query);
            boolean allInput = !fc.isEmpty();
            for (String f : fc) if (indexOf(baseCols, f) >= 0) { allInput = false; break; }
            if (allInput) {
                r.status = "PASS";
                r.expectedRows = null;
                r.comments = "Input column (not in the SELECT * result): its filter is a request parameter, so the row count cannot be derived from the baseline (" + baseRows.size() + " row(s)). Query executed without error.";
                return finish(r);
            }
        }
        ResultValidator.Verdict v = ResultValidator.validateFull(query, cols, sample, total,
                baseCols, baseRows, baselineComplete);
        r.status = v.status;
        r.comments = v.message;
        return finish(r);
    }

    static class Verdict2 { String status, message; Verdict2(String s, String m) { status = s; message = m; } }

    /** x IN (SELECT x ... LIMIT 2) / NOT IN: run the inner query, rewrite it as a literal list, compare with the baseline. */
    private static Verdict2 subqueryVerdict(Connection c, String query, int total, List<String> baseCols,
                                            List<String[]> baseRows, boolean complete, TestRecord r) {
        java.util.regex.Matcher m = Pattern.compile("(?is)\\(\\s*(SELECT\\s+\\[?(\\w+)\\]?\\s+FROM\\s+.*?)\\)(\\s*;?\\s*)$").matcher(query.trim());
        if (!m.find() || !complete) return new Verdict2(total == 0 ? "WARN" : "PASS", total + " row(s) returned (subquery result not independently verifiable)");
        List<String> vals = new ArrayList<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(m.group(1))) {
            while (rs.next()) vals.add(rs.getString(1));
        } catch (Exception e) { return new Verdict2("WARN", "Inner query failed on its own: " + msg(e)); }
        int ci = indexOf(baseCols, m.group(2));
        if (ci < 0 || vals.isEmpty()) return new Verdict2("WARN", "Inner query returned " + vals.size() + " value(s); expected result not computable");
        Set<String> in = new HashSet<>(vals);
        boolean not = query.toUpperCase().contains(" NOT IN (SELECT");
        int exp = 0;
        for (String[] row : baseRows) { boolean hit = ci < row.length && row[ci] != null && in.contains(row[ci]); if (hit != not) exp++; }
        r.expectedRows = exp;
        return exp == total
                ? new Verdict2("PASS", total + " row(s) - matches the " + exp + " expected (inner query returned " + vals.size() + " value(s): " + String.join(", ", vals) + ")")
                : new Verdict2("FAIL", "Expected " + exp + " row(s) for " + (not ? "NOT IN" : "IN") + " (" + String.join(", ", vals) + ") but the driver returned " + total);
    }

    private static JoinValidator.Table joinTable(Connection c, String table) throws Exception {
        JoinValidator.Table cached = JOIN_TABLES.get(table.toLowerCase());
        if (cached != null) return cached;
        List<String> cols = new ArrayList<>(), cols2 = new ArrayList<>();
        List<String[]> first = fetchAll(c, table, cols), second = fetchAll(c, table, cols2);
        Set<String> vol = new HashSet<>();
        if (first.size() == second.size())
            for (int k = 0; k < cols.size(); k++)
                for (int i = 0; i < first.size(); i++) {
                    String x = first.get(i)[k], y = k < cols2.size() ? second.get(i)[k] : null;
                    if (!Objects.equals(x, y)) { vol.add(cols.get(k).toLowerCase()); break; }
                }
        JoinValidator.Table tb = new JoinValidator.Table(cols, first, vol);
        JOIN_TABLES.put(table.toLowerCase(), tb);
        return tb;
    }

    private static List<String[]> fetchAll(Connection c, String table, List<String> colsOut) throws Exception {
        List<String[]> rows = new ArrayList<>();
        TableMetadata meta = null;
        for (TableMetadata o : ALL_TABLES) if (o.getTableName().equalsIgnoreCase(table)) meta = o;
        String where = meta == null ? "" : requiredWhere(meta, resolveRequired(meta));
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM [" + table + "]" + (where.isEmpty() ? "" : " WHERE " + where))) {
            ResultSetMetaData m = rs.getMetaData();
            for (int i = 1; i <= m.getColumnCount(); i++) colsOut.add(m.getColumnName(i));
            while (rs.next() && rows.size() < JoinValidator.MAX_EXPECTED) {
                String[] row = new String[colsOut.size()];
                for (int i = 0; i < row.length; i++) row[i] = rs.getString(i + 1);
                rows.add(row);
            }
        }
        return rows;
    }

    /** Merge the data verdict with the filter-handling verdict and write the API analysis into Comments. */
    private static TestRecord finish(TestRecord r) {
        boolean noFilterVerdict = r.category.startsWith("Enum negative") || !r.error.isEmpty() && !r.category.startsWith("404");
        if (!noFilterVerdict) {
            if (r.status.equals("PASS") && r.faStatus.equals("FAIL")) r.status = "FAIL";
            else if (r.status.equals("PASS") && r.faStatus.equals("WARN")) r.status = "WARN";
        }
        String check = r.comments == null ? "" : r.comments.trim();
        String api = r.faAnalysis == null ? "" : r.faAnalysis.trim();
        StringBuilder sb = new StringBuilder();
        if (!api.isEmpty()) sb.append("API analysis: ").append(api);
        if (!check.isEmpty()) sb.append(sb.length() > 0 ? " | " : "").append("Result check: ").append(check);
        if (r.expectedRows != null && r.actualRows != null) sb.append(" | Expected ").append(r.expectedRows).append(" row(s), actual ").append(r.actualRows).append(".");
        r.comments = sb.toString();
        return r;
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  Sample values
    // ══════════════════════════════════════════════════════════════════════════

    /** Real values harvested from already-tested objects, keyed "table.column" (lower case). */
    private static final Map<String, String[]> POOL = new HashMap<>();

    /** Optional user values for required columns, "table.column" or "*.column" (lower case) -> value. */
    private static final Map<String, String> REQ_SEEDS = new HashMap<>();

    private static boolean hasInputColumn(TableMetadata t) {
        for (ColumnMetadata c : t.getColumns()) if (c.isInputOnly() || c.isRequired()) return true;
        return false;
    }

    /** Fill sample values for input / required / key columns that have none, using the column's
     *  references="Table.col", then <Prefix>Id -> <Prefix>s.id, then the same column name elsewhere. */
    private static void seedFromPool(TableMetadata t, Map<String, String[]> sample) {
        for (ColumnMetadata c : t.getColumns()) {
            if (!(c.isInputOnly() || c.isRequired() || c.isKey())) continue;
            if (sample.containsKey(c.getName())) continue;
            String[] v = poolValue(t, c);
            if (v != null) sample.put(c.getName(), v);
        }
    }

    private static String[] poolValue(TableMetadata t, ColumnMetadata c) {
        String[] v = null;
        String ref = c.getReferences();
        if (ref != null && !ref.isBlank()) v = POOL.get(ref.toLowerCase());
        String lo = c.getName().toLowerCase();
        if (v == null && lo.endsWith("id") && lo.length() > 2) {
            String p = lo.substring(0, lo.length() - 2);
            v = POOL.get(p + "s.id");
            if (v == null) v = POOL.get(p + ".id");
        }
        if (v == null) {
            for (Map.Entry<String, String[]> e : POOL.entrySet())
                if (e.getKey().endsWith("." + lo) && !e.getKey().startsWith(t.getTableName().toLowerCase() + ".")) { v = e.getValue(); break; }
        }
        return v;
    }

    private static void collectSamples(List<String> cols, List<String[]> rows,
                                       Map<String, String[]> sample, Map<String, String> anchor) {
        if (rows.isEmpty()) return;
        for (int i = 0; i < cols.size(); i++) {
            LinkedHashSet<String> distinct = new LinkedHashSet<>();
            for (String[] r : rows) {
                String v = i < r.length ? r[i] : null;
                if (v != null && !v.isEmpty()) { distinct.add(v); if (distinct.size() >= 2) break; }
            }
            if (distinct.isEmpty()) continue;
            List<String> d = new ArrayList<>(distinct);
            sample.put(cols.get(i), new String[]{d.get(0), d.size() > 1 ? d.get(1) : d.get(0)});
        }
        // Anchor row = the row (of the first 500) with the most non-empty values.
        String[] best = null; int bestN = -1;
        for (int k = 0; k < Math.min(rows.size(), 500); k++) {
            int cnt = 0;
            for (String v : rows.get(k)) if (v != null && !v.isEmpty()) cnt++;
            if (cnt > bestN) { bestN = cnt; best = rows.get(k); }
        }
        if (best != null) for (int i = 0; i < cols.size() && i < best.length; i++)
            if (best[i] != null && !best[i].isEmpty()) anchor.put(cols.get(i), best[i]);
    }

    /** Values for the object's required (non-key) columns: user --required seed, then real values of
     *  already-tested objects, then the first allowed value. Columns with no value are left out. */
    private static Map<String, String[]> resolveRequired(TableMetadata t) {
        Map<String, String[]> out = new LinkedHashMap<>();
        for (ColumnMetadata c : t.getColumns()) {
            if (!c.isRequired() || c.isKey()) continue;
            String key = (t.getTableName() + "." + c.getName()).toLowerCase();
            String seed = REQ_SEEDS.get(key);
            if (seed == null) seed = REQ_SEEDS.get("*." + c.getName().toLowerCase());
            String[] v = seed != null ? new String[]{seed, seed} : poolValue(t, c);
            if (v == null && !c.getAllowedValues().isEmpty()) {
                List<String> av = c.getAllowedValues();
                v = new String[]{av.get(0), av.size() > 1 ? av.get(1) : av.get(0)};
            }
            if (v != null) out.put(c.getName(), v);
        }
        return out;
    }


    private static final String[] REQ_MARKERS = {"required", "mandatory", "must be", "must specify", "must provide", "missing", "specify", "please provide", "filter"};

    /** The baseline failed: when the message names a column of this object as required, give it a value
     *  (user seed, value from an already-tested object, allowed value, type-based guess), mark it required and
     *  return a short note describing where the value came from. null = nothing to add. */
    private static String discoverRequired(Connection c, TableMetadata t, String error, Map<String, String[]> reqVals) {
        if (error == null || error.isEmpty()) return null;
        String low = error.toLowerCase();
        boolean marker = false;
        for (String m : REQ_MARKERS) if (low.contains(m)) { marker = true; break; }
        if (!marker) return null;
        for (ColumnMetadata col : t.getColumns()) {
            if (col.isInputOnly() && !low.contains(col.getName().toLowerCase())) continue;
            String n = col.getName().toLowerCase();
            if (reqVals.containsKey(col.getName())) continue;
            if (!java.util.regex.Pattern.compile("(?<![a-z0-9_])" + java.util.regex.Pattern.quote(n) + "(?![a-z0-9_])").matcher(low).find()) continue;
            String key = (t.getTableName() + "." + col.getName()).toLowerCase();
            String seed = REQ_SEEDS.get(key); if (seed == null) seed = REQ_SEEDS.get("*." + n);
            String[] v = null; String src = null;
            if (seed != null) { v = new String[]{seed, seed}; src = "value entered in the UI"; }
            if (v == null) { v = poolValue(t, col); if (v != null) src = "real value from an already-tested object"; }
            if (v == null && !col.getAllowedValues().isEmpty()) {
                List<String> av = col.getAllowedValues();
                v = new String[]{av.get(0), av.size() > 1 ? av.get(1) : av.get(0)}; src = "allowed value from the schema";
            }
            if (v == null) {
                String d = col.getDisplayType();
                if (d.equals("numeric")) { v = new String[]{"1", "1"}; src = "numeric guess"; }
                else if (d.equals("boolean")) { v = new String[]{"true", "true"}; src = "boolean guess"; }
                else if (d.contains("date")) { String x = java.time.LocalDate.now().minusDays(30).toString(); v = new String[]{x, x}; src = "date guess (30 days ago)"; }
            }
            if (v == null) continue;
            col.setRequired(true);
            reqVals.put(col.getName(), v);
            return "[" + col.getName() + "] = " + v[0] + " (named as required in the error; " + src + ")";
        }
        return null;
    }

    private static String requiredWhere(TableMetadata t, Map<String, String[]> vals) {
        StringBuilder sb = new StringBuilder();
        for (ColumnMetadata c : t.getColumns()) {
            String[] v = vals.get(c.getName());
            if (v == null) continue;
            String lit = switch (c.getDisplayType()) {
                case "boolean" -> v[0].toLowerCase();
                case "numeric" -> v[0];
                default -> "'" + v[0].replace("'", "''") + "'";
            };
            if (sb.length() > 0) sb.append(" AND ");
            sb.append("[").append(c.getName()).append("] = ").append(lit);
        }
        return sb.toString();
    }

    private static void fallbackSamples(Connection c, String baseSql, Map<String, String[]> sample, Map<String, String> anchor) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(baseSql + " LIMIT 10")) {
            ResultSetMetaData m = rs.getMetaData();
            List<String> cols = new ArrayList<>(); List<String[]> rows = new ArrayList<>();
            for (int i = 1; i <= m.getColumnCount(); i++) cols.add(m.getColumnName(i));
            while (rs.next()) {
                String[] row = new String[cols.size()];
                for (int i = 0; i < row.length; i++) row[i] = rs.getString(i + 1);
                rows.add(row);
            }
            collectSamples(cols, rows, sample, anchor);
        } catch (Exception ignored) {}
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  Operator detection
    // ══════════════════════════════════════════════════════════════════════════

    private static final Pattern OP = Pattern.compile(
        "(?i)\\bNOT\\s+CONTAINS\\s*\\(|\\bCONTAINS\\s*\\(|\\bNOT\\s+LIKE\\b|\\bLIKE\\b|\\bNOT\\s+IN\\b|\\bIN\\b|\\bBETWEEN\\b"
        + "|\\bIS\\s+NOT\\s+NULL\\b|\\bIS\\s+NULL\\b|<=|>=|!=|<>|<|>|=");

    static String operators(String sql) {
        String where = ResultValidator.extractWhere(sql);
        if (where == null) return "";
        // drop quoted literals so '=' or 'IN' inside a value is not counted
        String stripped = where.replaceAll("'(?:[^']|'')*'", "''");
        LinkedHashSet<String> ops = new LinkedHashSet<>();
        Matcher m = OP.matcher(stripped);
        while (m.find()) {
            String o = m.group().toUpperCase().replaceAll("\\s+", " ").replace("(", "").trim();
            if (o.equals("<>")) o = "!=";
            ops.add(o);
        }
        // "BETWEEN a AND b" contributes only BETWEEN; "x IN (SELECT ...)" is not used in static mode
        return String.join(" + ", ops);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  Error-message quality
    // ══════════════════════════════════════════════════════════════════════════

    private static final Set<String> NOISE = new HashSet<>(Arrays.asList(
        "http", "https", "protocol", "error", "errors", "bad", "request", "status", "code", "response", "failed",
        "failure", "exception", "sqlexception", "cdata", "jdbc", "driver", "the", "and", "returned", "server",
        "internal", "unauthorized", "forbidden", "not", "found", "service", "unavailable", "gateway", "timeout",
        "method", "allowed", "conflict", "unprocessable", "entity", "content", "too", "many", "requests",
        "invalid", "unknown", "a", "an", "of", "was", "is", "with", "from", "for"));

    /** True when the message carries no information beyond an HTTP status code / generic phrase. */
    static boolean isCodeOnly(String message) {
        if (message == null) return true;
        String s = message.toLowerCase().replaceAll("\\b[1-5]\\d\\d\\b", " ").replaceAll("[^a-z]+", " ").trim();
        int informative = 0;
        for (String w : s.split("\\s+")) {
            if (w.length() > 2 && !NOISE.contains(w)) informative++;
        }
        return informative < 2;
    }

    static String errorQuality(String message) {
        return isCodeOnly(message)
            ? "Error message contains only a status code / generic text — no server-provided detail."
            : "Error message includes descriptive server/driver detail.";
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  Driver-log request capture + server/client-side classification
    //  (same approach as the main project's AppServer)
    // ══════════════════════════════════════════════════════════════════════════

    static long size(File f) { return f.exists() ? f.length() : 0; }

    /** Every outgoing request in the log slice written since {@code from}: "METHOD url" plus any JSON/XML body. */
    static List<String> captureRequests(File logFile, long from, long waitMs) {
        List<String> out = new ArrayList<>();
        if (logFile == null || !logFile.exists()) return out;
        try { Thread.sleep(waitMs); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        long to = logFile.length();
        int len = (int) Math.min(to - from, 1_000_000);
        if (len <= 0) return out;
        String slice;
        try (RandomAccessFile raf = new RandomAccessFile(logFile, "r")) {
            raf.seek(from);
            byte[] buf = new byte[len];
            int read = raf.read(buf);
            slice = read > 0 ? new String(buf, 0, read, StandardCharsets.UTF_8) : "";
        } catch (Exception e) { return out; }
        Pattern start = Pattern.compile("(?i).*\\b(GET|POST|PUT|PATCH|DELETE|MERGE)\\b\\s+https?://\\S+.*|.*\\bURL\\s*[:=]\\s*https?://\\S+.*");
        StringBuilder chunk = new StringBuilder();
        boolean open = false;
        for (String line : slice.split("\\r?\\n")) {
            String lo = line.toLowerCase();
            boolean resp = lo.contains("response:") || lo.contains("received response") || lo.contains("http response") || lo.contains("response status");
            if (!resp && start.matcher(line).matches()) {
                if (open) addReq(out, chunk.toString());
                chunk.setLength(0); open = true;
            }
            if (open) chunk.append(line).append('\n');
        }
        if (open) addReq(out, chunk.toString());
        return out;
    }

    private static String urlKey(String r) {
        String first = r.split("\\r?\\n")[0].replaceFirst("^(?i)(GET|POST|PUT|PATCH|DELETE|MERGE)\\s+", "");
        int q = first.indexOf('?');
        return (q >= 0 ? first.substring(0, q) : first).trim();
    }

    private static void addReq(List<String> out, String chunk) {
        String r = extractRequest(chunk);
        if (r.isEmpty()) return;
        if (!out.isEmpty()) {
            String prev = out.get(out.size() - 1);
            boolean hasMethod = r.matches("(?is)^(GET|POST|PUT|PATCH|DELETE|MERGE)\\s+.*");
            // the driver logs the same call twice (method + url, then the bare url): keep the first
            if (prev.equals(r) || !hasMethod && urlKey(prev).equals(urlKey(r))) return;
        }
        out.add(r);
    }

    /** Credentials in a logged URL must never reach the report. */
    static String maskSecrets(String s) {
        return s == null ? "" : s.replaceAll("(?i)((?:api[_-]?token|api[_-]?key|access[_-]?token|token|password|secret|client[_-]?secret)=)[^&\\s]+", "$1***");
    }

    static String captureRequest(File logFile, long from, long waitMs) {
        if (logFile == null || !logFile.exists()) return "";
        try { Thread.sleep(waitMs); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        long to = logFile.length();
        int len = (int) Math.min(to - from, 16384);
        if (len <= 0) return "";
        String slice;
        try (RandomAccessFile raf = new RandomAccessFile(logFile, "r")) {
            raf.seek(from);
            byte[] buf = new byte[len];
            int read = raf.read(buf);
            slice = read > 0 ? new String(buf, 0, read, StandardCharsets.UTF_8) : "";
        } catch (Exception e) { return ""; }
        return extractRequest(slice);
    }

    static String extractRequest(String slice) {
        if (slice == null || slice.isBlank()) return "";
        String urlLine = "";
        StringBuilder body = new StringBuilder();
        boolean inRequest = false, inBody = false;
        Pattern methodUrl = Pattern.compile("(?i).*\\b(GET|POST|PUT|PATCH|DELETE|MERGE)\\b\\s+(https?://\\S+).*");
        Pattern urlOnly = Pattern.compile("(?i).*\\bURL\\s*[:=]\\s*(https?://\\S+).*");
        for (String raw : slice.split("\\r?\\n")) {
            String line = raw.trim();
            String lo = line.toLowerCase();
            if (lo.contains("response:") || lo.contains("received response")
                || lo.contains("http response") || lo.contains("response status")) break;
            if (urlLine.isEmpty()) {
                Matcher m = methodUrl.matcher(line);
                if (m.matches()) { urlLine = m.group(1).toUpperCase() + " " + m.group(2); inRequest = true; continue; }
                Matcher m2 = urlOnly.matcher(line);
                if (m2.matches()) { urlLine = m2.group(1); inRequest = true; continue; }
            }
            if (!inRequest) continue;
            if (!inBody) {
                // Only a real JSON/XML payload starts a body; "[HTTP Headers]", header lines and
                // the raw "GET /path HTTP/1.1" line must never be captured.
                if (line.matches("^(\\{.*|\\[\\s*[\\{\\[\"\\d\\]].*|<[?!A-Za-z].*)")) inBody = true;
                else continue;
            }
            if (line.isEmpty() || line.matches("^\\[?\\d{1,4}[-/:].*") || line.startsWith("[HTTP")
                || line.matches("^(?i)(GET|POST|PUT|PATCH|DELETE|MERGE)\\s+/.*")
                || line.matches("^[A-Za-z-]+:\\s.*")) break;
            body.append(line).append("\n");
            if (body.length() > 8192) break;
        }
        if (urlLine.isEmpty() && body.length() == 0) return "";
        urlLine = maskSecrets(urlLine);
        StringBuilder out = new StringBuilder();
        if (!urlLine.isEmpty()) out.append(urlLine).append("\n");
        if (body.length() > 0) out.append("\n").append(body.toString().trim());
        String result = out.toString().trim();
        return result.length() > 8192 ? result.substring(0, 8192) + "\n...[truncated]" : result;
    }

    /** Server-side if a filter token appears in the query's request but not in the SELECT * request. */
    private static String classifyFilter(String query, String baselineRequest, String queryRequest) {
        String where = ResultValidator.extractWhere(query);
        if (where == null || where.isBlank()) return "";
        if (queryRequest == null || queryRequest.isBlank()) return "Not determinable (no request captured)";
        String q = queryRequest.toLowerCase();
        String bl = baselineRequest == null ? "" : baselineRequest.toLowerCase();
        List<String> tokens = new ArrayList<>(ResultValidator.filterValues(query));
        tokens.addAll(ResultValidator.filterColumns(query));
        boolean anyServer = false, anyClient = false;
        for (String tok : tokens) {
            if (tok == null || tok.isBlank()) continue;
            String t = tok.toLowerCase();
            String enc = java.net.URLEncoder.encode(tok, StandardCharsets.UTF_8).toLowerCase();
            boolean inQuery = q.contains(t) || q.contains(enc);
            boolean inBase = bl.contains(t) || bl.contains(enc);
            if (inQuery && !inBase) anyServer = true; else anyClient = true;
        }
        if (anyServer && anyClient) return "Partial (mixed)";
        return anyServer ? "Server-side" : "Client-side";
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  Helpers
    // ══════════════════════════════════════════════════════════════════════════

    static String msg(Throwable e) {
        String m = e.getMessage();
        if (m == null || m.isBlank()) m = e.getClass().getName();
        Throwable cause = e.getCause();
        if (cause != null && cause.getMessage() != null && !m.contains(cause.getMessage()))
            m += " | cause: " + cause.getMessage();
        return m.strip();
    }

    static String withLogging(String base, String logPath) {
        StringBuilder sb = new StringBuilder();
        for (String part : base.split(";")) {
            String lp = part.trim().toLowerCase();
            if (!lp.isEmpty() && !lp.startsWith("logfile=") && !lp.startsWith("verbosity=")) sb.append(part.trim()).append(';');
        }
        return sb + "Logfile=" + logPath + ";Verbosity=5;";
    }

    /** Reads META-INF/services/java.sql.Driver, else the first *Driver class under cdata/jdbc. */
    static String detectDriverClass(String jarPath) {
        try (JarFile jf = new JarFile(jarPath)) {
            var e = jf.getEntry("META-INF/services/java.sql.Driver");
            if (e != null) {
                for (String line : new String(jf.getInputStream(e).readAllBytes(), StandardCharsets.UTF_8).split("\\R")) {
                    String l = line.trim();
                    if (!l.isEmpty() && !l.startsWith("#")) return l;
                }
            }
            var en = jf.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                if (n.startsWith("cdata/jdbc/") && n.endsWith("Driver.class") && n.indexOf('/', 11) > 0 && !n.contains("$"))
                    return n.replace('/', '.').substring(0, n.length() - 6);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String productFrom(String driverClass) {
        String[] p = driverClass.split("\\.");
        for (int i = 0; i < p.length - 1; i++) if (p[i].equals("jdbc") && i + 1 < p.length - 1) return p[i + 1];
        return p.length > 1 ? p[p.length - 2] : "driver";
    }

    private static Set<String> lowerSet(String csv) {
        Set<String> s = new LinkedHashSet<>();
        for (String x : csv.split(",")) if (!x.isBlank()) s.add(x.trim().toLowerCase());
        return s;
    }

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].startsWith("--") && i + 1 < args.length) m.put(args[i].substring(2), args[++i]);
        }
        return m;
    }

    private static String req(Map<String, String> a, String k) {
        String v = a.get(k);
        if (v == null || v.isBlank()) die("Missing required argument --" + k);
        return v;
    }

    private static void die(String m) { System.err.println("ERROR: " + m); System.exit(2); }
}
