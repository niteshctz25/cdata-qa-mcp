package staticdriver;

import db.DriverShimLoader;
import model.ColumnMetadata;
import model.TableMetadata;

import java.io.File;
import java.sql.Connection;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Single entry point of the static-driver testing skill. Runs the selected test types against one driver and writes ONE
 * workbook with four sheets (CRUD Operations, Stored Procedures, Authentication, Driver-Specific Properties).
 *
 *   java -cp out-static;lib/* staticdriver.Suite --conn "..." --jar "<lib>\x.jar" [--rsd "<db or schema folder>"]
 *        --types select,paging,cud,proc,props,auth,functions,datamodel
 *        [--func-table T] [--func-column StringCol]   (functions: one table, read-only; default = first table with no required column)
 *        [--page-tables A,B] [--page-sizes 8,50] [--small-page-size 3] [--big-page-size 0]
 *        [--tables A,B] [--cud-tables A,B] [--procs P,Q|*] [--props P,Q] [--exclude A,B]
 *        [--confirm-account "<TEST account>"] [--cud-tag R1] [--cud-seed T.Col=v,..] [--cud-cleanup true|false]
 *        [--proc-values k=v,..] [--include-auth true] [--help <help.htm>] [--out <dir>]
 *        [--max-and-pairs N] [--max-baseline-rows N] [--log-wait-ms N]
 */
public class Suite {

    static final java.util.regex.Pattern PREFIX = java.util.regex.Pattern.compile("^(?i)(jdbc:[A-Za-z0-9_]+:)");

    static String withProps(String conn, String... kv) {
        java.util.regex.Matcher pm = PREFIX.matcher(conn);
        String prefix = pm.find() ? pm.group(1) : "";
        conn = conn.substring(prefix.length());
        StringBuilder sb = new StringBuilder(prefix);
        Set<String> drop = new HashSet<>();
        for (int i = 0; i < kv.length; i += 2) drop.add(kv[i].toLowerCase());
        for (String part : conn.split(";")) {
            int eq = part.indexOf('=');
            String k = eq > 0 ? part.substring(0, eq).trim().toLowerCase() : "";
            if (!part.isBlank() && !drop.contains(k)) sb.append(part.trim()).append(';');
        }
        for (int i = 0; i < kv.length; i += 2) sb.append(kv[i]).append('=').append(kv[i + 1]).append(';');
        return sb.toString();
    }

    static Map<String, String> args(String[] args) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) if (args[i].startsWith("--") && i + 1 < args.length) m.put(args[i].substring(2), args[++i]);
        return m;
    }

    static Set<String> csv(String s) { return OpsRunner.csv(s); }

    static Map<String, String> kv(String s) {
        Map<String, String> m = new HashMap<>();
        if (s != null) for (String x : s.split(",")) { int i = x.indexOf('='); if (i > 0) m.put(x.substring(0, i).trim().toLowerCase(), x.substring(i + 1).trim()); }
        return m;
    }

    static void die(String m) { System.err.println("ERROR: " + m); System.exit(2); }

    public static void main(String[] argv) throws Exception {
        Map<String, String> a = args(argv);
        String conn = a.get("conn"), jar = a.get("jar");
        if (conn == null || conn.isBlank() || jar == null || jar.isBlank()) die("--conn and --jar are required");
        if (!new File(jar).isFile()) die("Driver JAR not found: " + jar);
        String driverClass0 = a.getOrDefault("driver-class", StaticDriverTester.detectDriverClass(jar));
        if (driverClass0 != null && !PREFIX.matcher(conn).find()) {
            String[] dc = driverClass0.split("\\.");
            conn = "jdbc:" + (dc.length > 2 ? dc[dc.length - 2] : "driver") + ":" + conn;
            a.put("conn", conn);
        }
        Set<String> types = csv(a.getOrDefault("types", "select"));
        // full object testing (SELECT) always includes the Functions sheet; opt out with --functions false
        if (types.contains("select") && !"false".equalsIgnoreCase(a.get("functions"))) types.add("functions");
        // the Data Model check runs by itself for exactly the objects / procedures that are being tested
        if ((types.contains("select") || types.contains("cud") || types.contains("proc")) && !"false".equalsIgnoreCase(a.get("datamodel"))) types.add("datamodel");
        File outDir = new File(a.getOrDefault("out", System.getProperty("user.home") + File.separator + "Downloads"));
        outDir.mkdirs();

        // schema folder + doc
        SchemaResolver.Result sr = SchemaResolver.resolve(a.get("rsd"), jar, conn);
        if (sr.folder == null) die(sr.note + (sr.candidates.isEmpty() ? "" : "  Schema folders: " + sr.candidates + " - pass --rsd <folder> or add Schema=... to the connection string"));
        String rsd = sr.folder.getPath();
        String help = a.getOrDefault("help", SchemaResolver.findHelp(sr.folder));
        System.out.println("DB folder    : " + rsd + "   (" + sr.note + ")");
        System.out.println("Documentation: " + (help.isEmpty() ? "(help.htm not found)" : help));

        String driverClass = a.getOrDefault("driver-class", StaticDriverTester.detectDriverClass(jar));
        if (driverClass == null) die("Could not detect the JDBC driver class; pass --driver-class.");
        long wait = Long.parseLong(a.getOrDefault("log-wait-ms", "100"));

        File log = File.createTempFile("static_suite_", ".log"); log.deleteOnExit();
        DriverShimLoader loader = new DriverShimLoader();
        loader.loadDriver(jar, driverClass);
        Connection c = loader.connect(StaticDriverTester.withLogging(conn, log.getAbsolutePath()));
        String version = "";
        try { version = c.getMetaData().getDriverVersion(); } catch (Exception ignored) {}
        System.out.println("Driver       : " + driverClass + "  " + version);

        ConsolidatedReportWriter.Data data = new ConsolidatedReportWriter.Data();
        data.driverVersion = version;

        // objects (needed by select / cud / probe)
        StaticDriverTester.SelectRun probeRun = new StaticDriverTester.SelectRun();
        StaticDriverTester.Loaded L = StaticDriverTester.loadObjects(c, rsd, probeRun);
        long dynN = L.tables.stream().filter(model.TableMetadata::isDynamic).count();
        String driverType = L.tables.isEmpty() ? "Dynamic (no RSD files)" : dynN == L.tables.size() ? "Dynamic (" + dynN + " object(s), metadata from sys_tablecolumns)" : dynN > 0 ? "Semi-dynamic (" + dynN + " object(s) without RSD, metadata from sys_tablecolumns)" : L.sysOnly > 0 ? "Semi-dynamic (" + L.sysOnly + " sys_tables object(s) have no RSD)" : "Static (every sys_tables object has an RSD)";
        System.out.println("Driver type  : " + driverType);
        String probe = "";
        for (TableMetadata t : L.tables) {
            boolean req = false;
            for (ColumnMetadata k : t.getColumns()) if (k.isRequired() || k.isInputOnly() && k.isRequired()) req = true;
            if (!req) { probe = "SELECT * FROM [" + t.getTableName() + "] LIMIT 1"; break; }
        }

        // ── SELECT ──
        if (types.contains("select")) {
            Connection pseudo = null;
            try {
                File plog = File.createTempFile("static_suite_pseudo_", ".log"); plog.deleteOnExit();
                pseudo = java.sql.DriverManager.getConnection(StaticDriverTester.withLogging(withProps(conn, "PseudoColumns", "*=*"), plog.getAbsolutePath()));
            } catch (Exception e) { System.out.println("PseudoColumns connection failed: " + e.getMessage()); }
            Set<String> exclude = csv(a.getOrDefault("exclude", "ActivityHistories"));
            StaticDriverTester.SelectRun run = StaticDriverTester.runSelect(c, log, rsd, pseudo, exclude, csv(a.get("tables")),
                    Integer.parseInt(a.getOrDefault("max-and-pairs", "30")), Integer.parseInt(a.getOrDefault("max-baseline-rows", "0")),
                    wait, kv(a.get("required")));
            data.selects = run.reports;
            System.out.println("SELECT objects tested: " + run.reports.size() + (run.sysOnly > 0 ? "; NOT tested (no RSD, dynamic): " + run.sysOnly : "")
                    + (run.unparsable.isEmpty() ? "" : "; unparsable RSDs: " + run.unparsable));
            if (pseudo != null) try { pseudo.close(); } catch (Exception ignored) {}
        }

        // ── pagination (read-only; every query on its own connection + log so the request count is exact) ──
        if (types.contains("paging")) {
            Set<String> only = csv(a.getOrDefault("page-tables", a.get("tables")));
            if (only.isEmpty()) die("Pagination needs an explicit table selection (--page-tables A,B).");
            List<String> objs = new ArrayList<>();
            Map<String, String> typesMap = new HashMap<>();
            for (TableMetadata t : L.tables) {
                String lo = t.getTableName().toLowerCase();
                if (only.contains(lo) || only.contains(lo + "internal")) { objs.add(t.getTableName()); typesMap.put(lo, L.sysTypes.getOrDefault(lo, "TABLE")); }
            }
            paging.PaginationJob.Config pc = new paging.PaginationJob.Config();
            List<Integer> sizes = new ArrayList<>();
            for (String x : a.getOrDefault("page-sizes", "8").split(",")) if (!x.isBlank()) sizes.add(Integer.parseInt(x.trim()));
            pc.pageSizes = sizes;
            pc.smallPageSize = Integer.parseInt(a.getOrDefault("small-page-size", "3"));
            pc.bigPageSize = Integer.parseInt(a.getOrDefault("big-page-size", "0"));
            paging.PaginationJob job = new paging.PaginationJob("suite", objs, pc);
            paging.PaginationTester.run(job, typesMap, conn);
            for (paging.PaginationJob.Result pr : job.results) data.cud.add(pagingRecord(pr));
            System.out.println("Pagination objects: " + objs.size() + ", results: " + job.results.size());
        }

        // ── CUD ──
        if (types.contains("cud")) {
            String confirm = a.get("confirm-account");
            if (confirm == null || confirm.isBlank()) die("CUD writes to the connected account. Pass --confirm-account \"<TEST account>\" after the user approved that account.");
            Set<String> only = csv(a.getOrDefault("cud-tables", a.get("tables")));
            if (only.isEmpty()) die("CUD needs an explicit table selection (--cud-tables A,B); refusing to write to every table.");
            File blog = File.createTempFile("static_suite_batch_", ".log"); blog.deleteOnExit();
            Connection bc = null;
            try { bc = java.sql.DriverManager.getConnection(StaticDriverTester.withLogging(withProps(conn, "BatchSize", "2"), blog.getAbsolutePath())); }
            catch (Exception e) { System.out.println("BatchSize connection failed: " + e.getMessage()); }
            CudTests.run(c, log, bc, blog, wait, L.tables, only, kv(a.get("cud-seed")), a.getOrDefault("cud-tag", "R1"),
                    !"false".equals(a.get("cud-cleanup")), data.cud);
            if (bc != null) try { bc.close(); } catch (Exception ignored) {}
        }

        // ── stored procedures (OAuth / token procedures go to the Authentication sheet) ──
        if (types.contains("proc")) {
            Map<String, String> pa = new HashMap<>(a);
            String sel = a.getOrDefault("procs", "");
            if (sel.equals("*") || sel.equalsIgnoreCase("all")) pa.put("procs", "");
            else if (sel.isBlank()) die("Stored procedure tests need --procs A,B (or --procs * for all).");
            List<TestRecord> all = new ArrayList<>();
            OpsRunner.procTests(c, rsd, help, pa, log, wait, all);
            for (TestRecord r : all) (r.object.toLowerCase().matches(".*(oauth|token|authorize).*") ? data.auth : data.procs).add(r);
        }

        // ── driver properties ──
        if (types.contains("props")) {
            if (a.getOrDefault("props", "").isBlank()) die("Property tests need --props A,B (the Miscellaneous properties you selected).");
            OpsRunner.propTests(c, conn, jar, help, a, data.props);
            if (csv(a.get("props")).contains("maxrows") && !probe.isEmpty()) {
                TestRecord r = TestRecord.of("MaxRows", "Driver property", "MaxRows=2 limits the rows returned", probe.replace(" LIMIT 1", ""));
                r.operation = "SELECT";
                try (Connection mc = java.sql.DriverManager.getConnection(withProps(conn, "MaxRows", "2"));
                     java.sql.Statement st = mc.createStatement(); java.sql.ResultSet rs = st.executeQuery(r.query)) {
                    int n = 0; while (rs.next()) n++;
                    r.result = n + " row(s) returned with MaxRows=2";
                    r.status = n <= 2 ? "PASS" : "FAIL";
                    r.comments = n <= 2 ? "MaxRows limits the result set." : "MaxRows=2 was ignored.";
                } catch (Exception e) { r.status = "WARN"; r.result = "ERROR: " + StaticDriverTester.msg(e); }
                data.props.add(r);
            }
        }

        // ── Data Model: help.htm vs RSD / RSB (offline) ──
        if (types.contains("datamodel")) {
            Set<String> objs = new HashSet<>(csv(a.get("tables"))); objs.addAll(csv(a.get("cud-tables")));
            Set<String> pr = csv(a.get("procs")); if (a.getOrDefault("procs", "").equals("*")) pr = new HashSet<>();
            boolean allProcs = types.contains("proc") && pr.isEmpty();
            DataModelCheck.run(help, rsd, allProcs ? new HashSet<>() : objs, pr, data.dataModel);
            System.out.println("Data Model objects checked: " + data.dataModel.size());
        }

        // ── functions + parser edge cases (once, on one table; not per object) ──
        if (types.contains("functions")) {
            String ft = a.get("func-table"), fc = a.get("func-column");
            Set<String> picked = csv(a.get("tables"));
            if (ft == null || ft.isBlank()) {
                outer:
                for (TableMetadata t : L.tables) {
                    if (!picked.isEmpty() && !picked.contains(t.getTableName().toLowerCase()) && !picked.contains(t.getTableName().toLowerCase().replace("internal", ""))) continue;
                    boolean req = false;
                    for (ColumnMetadata k : t.getColumns()) if (k.isRequired()) req = true;
                    if (req) continue;
                    for (ColumnMetadata k : t.getColumns()) if (!k.isInputOnly() && OpsRunner.family(k.getXsType()).equals("string")) { ft = t.getTableName(); fc = k.getName(); break outer; }
                }
            } else if (fc == null || fc.isBlank()) {
                for (TableMetadata t : L.tables) if (t.getTableName().equalsIgnoreCase(ft))
                    for (ColumnMetadata k : t.getColumns()) if (fc == null && !k.isInputOnly() && OpsRunner.family(k.getXsType()).equals("string")) fc = k.getName();
            }
            System.out.println("Functions    : table " + ft + ", string column " + fc);
            String fnum = null, fdate = null;
            for (TableMetadata t : L.tables) if (t.getTableName().equalsIgnoreCase(String.valueOf(ft)))
                for (ColumnMetadata k : t.getColumns()) {
                    if (k.isInputOnly()) continue;
                    String fam = OpsRunner.family(k.getXsType());
                    if (fnum == null && fam.equals("number")) fnum = k.getName();
                    else if (fdate == null && fam.equals("datetime")) fdate = k.getName();
                }
            FunctionTests.run(c, log, wait, ft, fc, fnum, fdate, version, new HashSet<>(), () -> false, null, data.functions);

            // QueryPassThrough / SupportEnhancedSQL: ONLY when the driver's help lists the property (a capability-table cell does not count).
            // The default is covered by the run above, so the non-default value is run here and labelled.
            String helpText = "";
            try { if (!help.isEmpty()) helpText = new String(java.nio.file.Files.readAllBytes(new File(help).toPath()), java.nio.charset.StandardCharsets.UTF_8); } catch (Exception ignored) {}
            String[][] toggles = {{"QueryPassThrough", "true"}, {"SupportEnhancedSQL", "false"}};
            for (String[] tg : toggles) {
                if (!java.util.regex.Pattern.compile("(?i)<h1>\\s*" + tg[0] + "\\s*</h1>").matcher(helpText).find()) {
                    System.out.println(tg[0] + " is not listed in the driver help: not tested (default only).");
                    continue;
                }
                try (Connection vc = loader.connect(StaticDriverTester.withLogging(withProps(conn, tg[0], tg[1]), log.getAbsolutePath()))) {
                    List<TestRecord> variant = new ArrayList<>();
                    FunctionTests.run(vc, log, wait, ft, fc, fnum, fdate, version, new HashSet<>(), () -> false, null, variant);
                    for (TestRecord r : variant) { r.category = r.category + " [" + tg[0] + "=" + tg[1] + "]"; data.functions.add(r); }
                    System.out.println("Functions re-run with " + tg[0] + "=" + tg[1] + ": " + variant.size() + " case(s).");
                } catch (Exception e) { System.out.println(tg[0] + "=" + tg[1] + " run failed: " + e.getMessage()); }
            }
        }

        // ── authentication ──
        if (types.contains("auth")) AuthTests.run(conn, help, probe, data.auth);

        try { loader.disconnect(); } catch (Exception ignored) {}

        String product = driverClass.split("\\.").length > 2 ? driverClass.split("\\.")[driverClass.split("\\.").length - 2] : "driver";
        File out = new File(outDir, "StaticDriver_" + product + "_TestReport_" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")) + ".xlsx");
        ConsolidatedReportWriter.write(out, data);

        List<TestRecord> crud = new ArrayList<>();
        for (TableReport tr : data.selects) crud.addAll(tr.records);
        crud.addAll(data.cud);
        System.out.println();
        count("CRUD Operations", crud); count("Stored Procedures", data.procs); count("Authentication", data.auth); count("Driver-Specific Properties", data.props);
        if (!data.dataModel.isEmpty()) count("Data Model", data.dataModel);
        if (!data.functions.isEmpty()) count("Functions", data.functions);
        System.out.println("REPORT " + out.getAbsolutePath());
    }

    static TestRecord pagingRecord(paging.PaginationJob.Result pr) {
        TestRecord r = TestRecord.of(pr.object, "Pagination (PageSize=" + pr.pageSize + ")", "Pagination", pr.query);
        r.operation = "SELECT";
        r.status = pr.status.startsWith("Pass") ? "PASS" : pr.status.equals("Fail") ? "FAIL" : "WARN";
        r.operator = pr.pageSize > 0 ? "PageSize=" + pr.pageSize : "";
        r.column = "Paging";
        r.result = "Rows returned " + pr.returnedRows + " / expected " + pr.expectedRows + (pr.status.equals("Pass") || pr.status.equals("Fail") ? "" : "  [" + pr.status + "]");
        StringBuilder sb = new StringBuilder("API analysis: ");
        sb.append(pr.observedRequests.isEmpty() ? "no request logged" : pr.observedRequests + " request(s)");
        if (!pr.expectedRequests.isEmpty()) sb.append(" (expected ").append(pr.expectedRequests).append(")");
        sb.append(", cursor requests ").append(pr.cursorRequests.isEmpty() ? "n/a" : pr.cursorRequests);
        sb.append("; per-page in first request ").append(pr.observedPerPage.isEmpty() ? "n/a" : pr.observedPerPage);
        if (!pr.expectedPerPage.isEmpty()) sb.append(" (expected ").append(pr.expectedPerPage).append(")");
        sb.append(". | Result check: ").append(pr.notes);
        r.comments = sb.toString();
        r.request = pr.requestLog;
        try { r.actualRows = Integer.parseInt(pr.returnedRows); } catch (Exception ignored) {}
        try { r.expectedRows = Integer.parseInt(pr.expectedRows); } catch (Exception ignored) {}
        r.pushdown = "Paging";
        return r;
    }

    static void count(String sheet, List<TestRecord> l) {
        long p = l.stream().filter(r -> "PASS".equals(r.status)).count(), w = l.stream().filter(r -> "WARN".equals(r.status)).count(),
             f = l.stream().filter(r -> "FAIL".equals(r.status)).count();
        System.out.printf("%-28s total=%d pass=%d warn=%d fail=%d%n", sheet, l.size(), p, w, f);
    }
}
