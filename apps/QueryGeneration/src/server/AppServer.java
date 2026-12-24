package server;

import analysis.TableAnalysisJob;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import db.DriverShimLoader;
import export.ExcelExporter;
import model.ColumnMetadata;
import model.TableMetadata;
import parser.RsdParser;
import query.JoinValidator;
import query.QueryGenerator;
import query.ResultValidator;

import java.io.*;
import java.net.*;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

public class AppServer {

    private final HttpServer server;
    private final int port;

    public AppServer(int port) throws IOException {
        this.port = port;
        server = HttpServer.create(new InetSocketAddress(port), 0);

        reg("/api/state",     this::hState);
        reg("/api/configure", this::hConfigure);
        reg("/api/connect",   this::hConnect);
        reg("/api/disconnect", this::hDisconnect);
        reg("/api/tables",    this::hTables);
        reg("/api/table",     this::hTable);
        reg("/api/generate",  this::hGenerate);
        reg("/api/execute",   this::hExecute);
        reg("/api/job",       this::hJob);
        reg("/api/results",   this::hResultsApi);
        reg("/api/cancel",    this::hCancel);
        reg("/api/export",           this::hExport);
        reg("/api/export-all",       this::hExportAll);
        reg("/api/functions/meta",   this::hFnMeta);
        reg("/api/functions/start",  this::hFnStart);
        reg("/api/functions/job",    this::hFnJob);
        reg("/api/functions/cancel", this::hFnCancel);
        reg("/api/functions/export", this::hFnExport);
        reg("/api/analyze",          this::hAnalyze);
        reg("/api/analysis-job",     this::hAnalysisJob);
        reg("/api/analysis-results", this::hAnalysisResults);
        reg("/api/docs-filter",      this::hDocsFilter);
        reg("/api/ai-analyze",       this::hAiAnalyze);
        reg("/api/probe-table",      this::hProbeTable);
        reg("/api/pagination/start",  this::hPagingStart);
        reg("/api/pagination/job",    this::hPagingJob);
        reg("/api/pagination/cancel", this::hPagingCancel);
        reg("/api/pagination/export", this::hPagingExport);
        for (String op : new String[]{"list", "start", "job", "export"})
            reg("/api/ops/" + op, ex -> staticdriver.OpsApi.handle(ex, op));
        for (String op : new String[]{"start", "job", "cancel", "download"})
            reg("/api/static/" + op, ex -> staticdriver.StaticApi.handle(ex, op));
        reg("/results",              ex -> send(ex, 200, "text/html;charset=utf-8", RESULTS_HTML));
        reg("/analysis",             ex -> send(ex, 200, "text/html;charset=utf-8", ANALYSIS_HTML));
        reg("/",              ex -> {
            if (!"/".equals(ex.getRequestURI().getPath())) { send(ex, 404, "text/plain", "Not found"); return; }
            send(ex, 200, "text/html;charset=utf-8", MAIN_HTML.replace("</body>", PagingUi.SNIPPET + FunctionsUi.SNIPPET + OpsUi.SNIPPET + StaticUi.SNIPPET + "</body>"));
        });

        server.setExecutor(Executors.newCachedThreadPool());
    }

    private void reg(String path, HttpHandler h) {
        server.createContext(path, ex -> {
            ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET,POST,OPTIONS");
            ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
            if ("OPTIONS".equals(ex.getRequestMethod())) { ex.sendResponseHeaders(204, -1); return; }
            try { h.handle(ex); } catch (Exception e) { sendJson(ex, 500, "{\"error\":" + js(e.getMessage()) + "}"); }
        });
    }

    public void start() { server.start(); }
    public void stop()  { server.stop(0); }
    public int  getPort() { return port; }

    public static int findFreePort(int from) {
        for (int p = from; p < from + 200; p++) {
            try (var s = new java.net.ServerSocket(p)) { return p; } catch (IOException ignored) {}
        }
        return from;
    }

    // ─── API handlers ────────────────────────────────────────────────────────

    private void hState(HttpExchange ex) throws IOException {
        AppState s = AppState.get();
        boolean hasKey  = s.aiApiKey != null && !s.aiApiKey.isBlank();
        boolean hasCli  = findClaudeExe() != null;
        sendJson(ex, 200, "{\"connected\":" + s.connected + ",\"configured\":" + s.configured
            + ",\"connStr\":" + js(s.connectionString) + ",\"jarPath\":" + js(s.jarPath)
            + ",\"driverClass\":" + js(s.driverClassName) + ",\"rsdPath\":" + js(s.rsdPath)
            + ",\"docsUrl\":" + js(s.docsUrl)
            + ",\"telemetryUrl\":" + js(s.telemetryUrl)
            + ",\"aiConfigured\":" + (hasKey || hasCli)
            + ",\"aiMode\":" + js(hasKey ? "api" : (hasCli ? "cli" : "none"))
            + ",\"driverType\":" + js(s.driverType)
            + ",\"discoverInfo\":" + js(s.discoverInfo)
            + ",\"tablesCount\":" + s.tables.size() + ",\"tables\":" + tablesJson(s.tables) + "}");
    }

    private void hConfigure(HttpExchange ex) throws IOException {
        String b = body(ex);
        AppState s = AppState.get();
        s.connectionString = str(b, "connStr");
        s.jarPath          = stripQuotes(str(b, "jarPath"));
        s.driverClassName  = str(b, "driverClass");
        s.rsdPath          = stripQuotes(str(b, "rsdPath"));
        s.docsUrl          = str(b, "docsUrl");
        String key         = str(b, "aiApiKey");
        if (key != null && !key.isBlank() && !key.equals("***")) s.aiApiKey = key.trim();
        String tel = str(b, "telemetryUrl");
        if (tel != null && !tel.isBlank()) s.telemetryUrl = tel.trim();
        // Detect driver type from RSDs (fast — just file inspection, no JDBC).
        // Tables are NOT loaded here; they come from the JDBC connection.
        try {
            RsdParser.DriverType dt = RsdParser.detectDriverType(s.rsdPath);
            s.driverType = dt.name();
        } catch (Exception ignored) {
            s.driverType = "DYNAMIC"; // no RSDs → treat as dynamic
        }
        s.tables     = new ArrayList<>();
        s.configured = true;
        sendJson(ex, 200, "{\"ok\":true,\"driverType\":" + js(s.driverType)
            + ",\"tablesCount\":0,\"tables\":[]}");
    }

    private void hDisconnect(HttpExchange ex) throws IOException {
        AppState s = AppState.get();
        s.resetConnection();
        s.tables = new ArrayList<>();
        sendJson(ex, 200, "{\"ok\":true}");
    }

    private void hConnect(HttpExchange ex) throws IOException {
        AppState s = AppState.get();
        if (!s.configured) { sendJson(ex, 400, "{\"error\":\"Configure first\"}"); return; }
        s.resetConnection();
        try {
            DriverShimLoader dl = new DriverShimLoader();
            dl.loadDriver(s.jarPath, s.driverClassName);
            // Enable verbose logging on the execution connection so each query's
            // outgoing API request can be sliced out of the log afterward.
            String connStr = s.connectionString;
            try {
                File logFile = File.createTempFile("qg_exec_log_", ".log");
                logFile.deleteOnExit();
                s.logFilePath = logFile.getAbsolutePath();
                connStr = buildLoggingConnStr(s.connectionString, s.logFilePath);
            } catch (Exception logEx) {
                s.logFilePath = ""; // logging is best-effort; fall back to plain connect
            }
            dl.connect(connStr);
            s.driverLoader    = dl;
            s.connected       = true;
            s.connectionError = "";

            // Always discover table names from JDBC. Columns are loaded lazily
            // when a table is selected — no per-table metadata calls here.
            s.tables = discoverJdbcTables(dl.getConnection(), s.rsdPath);
            sendTelemetry(s.telemetryUrl, telJson(s, "connect",
                "\"tableCount\":" + s.tables.size()));
            sendJson(ex, 200, "{\"ok\":true,\"tablesUpdated\":true,\"discoverInfo\":" + js(s.discoverInfo)
                + ",\"tables\":" + tablesJson(s.tables) + "}");
        } catch (Exception e) {
            s.connectionError = e.getMessage();
            sendJson(ex, 200, "{\"ok\":false,\"error\":" + js(e.getMessage()) + "}");
        }
    }

    private void hTables(HttpExchange ex) throws IOException {
        sendJson(ex, 200, "{\"tables\":" + tablesJson(AppState.get().tables) + "}");
    }

    private void hTable(HttpExchange ex) throws IOException {
        String name = qp(ex, "name");
        AppState s = AppState.get();
        TableMetadata t = s.tables.stream()
                .filter(x -> x.getTableName().equalsIgnoreCase(name)).findFirst().orElse(null);
        if (t == null) { sendJson(ex, 404, "{\"error\":\"Table not found\"}"); return; }

        ensureColumns(t);
        sendJson(ex, 200, tableJson(t));
    }

    /**
     * Reads sys_foreignkeys once per connection. Returns {childTable, childColumn, parentTable, parentColumn}
     * rows; empty when the driver does not expose the view (the generator then falls back to name-guessing).
     */
    private List<String[]> loadForeignKeys(AppState s) {
        List<String[]> cached = s.foreignKeys;
        if (cached != null) return cached;
        List<String[]> out = new ArrayList<>();
        DriverShimLoader loader = s.driverLoader;
        synchronized (loader) {
            try (Statement st = loader.getConnection().createStatement();
                 ResultSet rs = st.executeQuery("SELECT * FROM sys_foreignkeys")) {
                ResultSetMetaData m = rs.getMetaData();
                int cT = -1, cC = -1, pT = -1, pC = -1;
                for (int i = 1; i <= m.getColumnCount(); i++) {
                    String n = m.getColumnName(i).toLowerCase();
                    if (n.equals("tablename") || n.equals("childtablename") || n.equals("fktablename")) cT = i;
                    else if (n.equals("columnname") || n.equals("childcolumnname") || n.equals("fkcolumnname")) cC = i;
                    else if (n.equals("primarykeytablename") || n.equals("referencedtablename") || n.equals("pktablename")) pT = i;
                    else if (n.equals("primarykeycolumnname") || n.equals("referencedcolumnname") || n.equals("pkcolumnname")) pC = i;
                }
                if (cT < 0 || cC < 0 || pT < 0 || pC < 0) {
                    s.foreignKeyInfo = "sys_foreignkeys has unexpected columns — join tests fall back to name matching";
                } else {
                    Set<String> seen = new HashSet<>();
                    while (rs.next()) {
                        String[] fk = {rs.getString(cT), rs.getString(cC), rs.getString(pT), rs.getString(pC)};
                        if (fk[0] == null || fk[1] == null || fk[2] == null || fk[3] == null) continue;
                        if (seen.add(String.join("", fk).toLowerCase())) out.add(fk);
                    }
                    s.foreignKeyInfo = out.size() + " foreign key(s) loaded from sys_foreignkeys";
                }
            } catch (Exception e) {
                s.foreignKeyInfo = "sys_foreignkeys not available: " + e.getMessage();
            }
        }
        s.foreignKeys = out;
        return out;
    }

    /** Lazy-load columns on first access — one table at a time, no bulk prefetch. */
    private void ensureColumns(TableMetadata t) {
        AppState s = AppState.get();
        String name = t.getTableName();
        synchronized (t) {
            if (t.getColumns().isEmpty() && s.connected && s.driverLoader != null) {
                try {
                    Connection conn = s.driverLoader.getConnection();
                    DatabaseMetaData meta = conn.getMetaData();
                    // Discover catalog and schema for this table
                    try (ResultSet tRs = meta.getTables(null, null, t.getTableName(), null)) {
                        if (tRs.next()) {
                            t.setCatalog(tRs.getString("TABLE_CAT"));
                            t.setSchema(tRs.getString("TABLE_SCHEM"));
                        }
                    } catch (Exception ignored) {}
                    List<ColumnMetadata> cols = buildColsFromJdbc(conn, meta, t.getTableName());
                    // For RSD-backed tables, overlay filterable flags and allowed values from the RSD.
                    if (!t.isDynamic() && s.rsdPath != null && !s.rsdPath.isBlank()) {
                        TableMetadata rsdMeta = RsdParser.parseTable(s.rsdPath, t.getTableName());
                        if (rsdMeta != null) {
                            Map<String, ColumnMetadata> rsdMap = new HashMap<>();
                            for (ColumnMetadata rc : rsdMeta.getColumns())
                                rsdMap.put(rc.getName().toLowerCase(), rc);
                            for (ColumnMetadata c : cols) {
                                ColumnMetadata rc = rsdMap.get(c.getName().toLowerCase());
                                if (rc != null) {
                                    c.setFilterable(rc.isFilterable());
                                    // Carry over write-capability flags — needed for INSERT/UPDATE generation
                                    c.setReadonly(rc.isReadonly());
                                    c.setRequired(rc.isRequired());
                                    c.setPathParameter(rc.isPathParameter());
                                    c.setKey(rc.isKey());
                                    if (!rc.getAllowedValues().isEmpty())
                                        c.setAllowedValues(rc.getAllowedValues());
                                }
                            }
                            // Transfer object-level operation capabilities parsed from the RSD
                            t.setInsertSupported(rsdMeta.isInsertSupported());
                            t.setUpdateSupported(rsdMeta.isUpdateSupported());
                            t.setDeleteSupported(rsdMeta.isDeleteSupported());
                            t.setCapabilitiesKnown(true);
                        }
                    }
                    t.getColumns().addAll(cols);
                    // Views are always read-only — no DML regardless of RSD/column flags
                    if (t.isView()) {
                        t.setInsertSupported(false);
                        t.setUpdateSupported(false);
                        t.setDeleteSupported(false);
                        t.setCapabilitiesKnown(true);
                    }
                } catch (Exception e) {
                    System.err.println("[col load: " + name + "] " + e.getMessage());
                }
            }
        }
    }

    private void hGenerate(HttpExchange ex) throws IOException {
        String b = body(ex);
        String tableName = str(b, "tableName");
        List<String> colNames = arr(b, "columns");
        List<String> otherTableNames = arr(b, "otherTables");
        String operation = str(b, "operation");
        if (operation == null || operation.isBlank()) operation = "SELECT";
        List<String> categories = arr(b, "categories");

        AppState s = AppState.get();
        TableMetadata table = s.tables.stream().filter(t -> t.getTableName().equals(tableName)).findFirst().orElse(null);
        if (table == null) { sendJson(ex, 404, "{\"error\":\"Table not found\"}"); return; }

        Map<String, ColumnMetadata> colMap = new LinkedHashMap<>();
        for (ColumnMetadata c : table.getColumns()) colMap.put(c.getName(), c);

        List<ColumnMetadata> selected = colNames.stream()
                .filter(colMap::containsKey).map(colMap::get).collect(Collectors.toList());

        Map<String, String[]> sampleData = new LinkedHashMap<>();
        if (s.connected && s.driverLoader != null) {
            sampleData = fetchSampleData(table, colMap, s.driverLoader);
        }
        for (String kv : arr(b, "reqVals")) {
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            String cn = kv.substring(0, eq).trim(), v = kv.substring(eq + 1).trim();
            if (!v.isEmpty() && colMap.containsKey(cn)) sampleData.put(cn, new String[]{v, v});
        }

        List<TableMetadata> relatedTables = otherTableNames == null ? Collections.emptyList()
                : otherTableNames.stream()
                    .map(n -> s.tables.stream().filter(t -> t.getTableName().equals(n)).findFirst().orElse(null))
                    .filter(t -> t != null && !t.getColumns().isEmpty())
                    .collect(Collectors.toList());

        // JOIN category: use real foreign keys from sys_foreignkeys (every FK where this object is
        // child or parent) and load the columns of every table they touch so joins can project them.
        List<String[]> fks = Collections.emptyList();
        boolean wantJoin = "SELECT".equalsIgnoreCase(operation)
                && (categories == null || categories.isEmpty() || categories.contains("join"));
        if (wantJoin && s.connected && s.driverLoader != null) {
            fks = loadForeignKeys(s);
            Set<String> need = new LinkedHashSet<>();
            for (String[] fk : fks) {
                if (fk[0].equalsIgnoreCase(tableName) || fk[2].equalsIgnoreCase(tableName)) { need.add(fk[0]); need.add(fk[2]); }
            }
            for (String[] f1 : fks) for (String[] f2 : fks)
                if (f1[2].equalsIgnoreCase(f2[0]) && (f1[0].equalsIgnoreCase(tableName) || f1[2].equalsIgnoreCase(tableName))) need.add(f2[2]);
            List<TableMetadata> merged = new ArrayList<>(relatedTables);
            for (String n : need) {
                if (n.equalsIgnoreCase(tableName)) continue;
                TableMetadata rt = s.tables.stream().filter(x -> x.getTableName().equalsIgnoreCase(n)).findFirst().orElse(null);
                if (rt == null) continue;
                ensureColumns(rt);
                if (!rt.getColumns().isEmpty() && merged.stream().noneMatch(x -> x.getTableName().equalsIgnoreCase(n))) merged.add(rt);
            }
            relatedTables = merged;
        }

        QueryGenerator gen = new QueryGenerator(tableName, selected, table.getColumns(), sampleData,
                table.getCatalog(), table.getSchema(), relatedTables);
        gen.setForeignKeys(fks);
        List<String> forced = new ArrayList<>();
        for (String kv : arr(b, "reqVals")) { int eq = kv.indexOf('='); if (eq > 0) forced.add(kv.substring(0, eq).trim()); }
        gen.setForcedRequired(forced);
        if (categories != null && !categories.isEmpty()) gen.setCategories(new LinkedHashSet<>(categories));
        List<String> queries = gen.generateForOperation(operation);

        StringBuilder sb = new StringBuilder("{\"queries\":[");
        boolean first = true;
        for (String q : queries) { if (!first) sb.append(","); first = false; sb.append(js(q)); }
        sendJson(ex, 200, sb.append("]}").toString());
    }

    private void hExecute(HttpExchange ex) throws IOException {
        String b = body(ex);
        String tableName  = str(b, "tableName");
        List<String> qs   = arr(b, "queries");

        AppState s = AppState.get();
        if (!s.connected || s.driverLoader == null) { sendJson(ex, 400, "{\"error\":\"Not connected\"}"); return; }

        String jobId = UUID.randomUUID().toString().replace("-","").substring(0, 8);
        ExecutionJob job = new ExecutionJob(jobId, tableName, qs.size());
        s.jobs.put(jobId, job);

        Thread t = new Thread(() -> runJob(job, qs, s.driverLoader));
        t.setDaemon(true);
        t.start();

        sendJson(ex, 200, "{\"jobId\":" + js(jobId) + ",\"total\":" + qs.size() + "}");
    }

    private void hJob(HttpExchange ex) throws IOException {
        ExecutionJob job = AppState.get().jobs.get(qp(ex, "id"));
        if (job == null) { sendJson(ex, 404, "{\"error\":\"Job not found\"}"); return; }
        String status = job.status == ExecutionJob.Status.RUNNING ? "running" : "done";
        sendJson(ex, 200, "{\"status\":\"" + status + "\",\"progress\":" + job.progress.get()
            + ",\"total\":" + job.total + ",\"passed\":" + job.passed()
            + ",\"warned\":" + job.warned() + ",\"failed\":" + job.failed() + "}");
    }

    private void hResultsApi(HttpExchange ex) throws IOException {
        ExecutionJob job = AppState.get().jobs.get(qp(ex, "id"));
        if (job == null) { sendJson(ex, 404, "{\"error\":\"Job not found\"}"); return; }

        String jobStatus = job.status == ExecutionJob.Status.DONE      ? "done"
                         : job.status == ExecutionJob.Status.CANCELLED  ? "cancelled"
                         : "running";

        // Include baseline (capped at 10 rows) so the frontend can pass it to AI analysis
        List<String[]> baselineSample = job.baselineRows.size() > 10
            ? job.baselineRows.subList(0, 10) : job.baselineRows;
        String baselineJson = rowsToJson(job.baselineCols, baselineSample);

        StringBuilder sb = new StringBuilder("{\"status\":" + js(jobStatus)
            + ",\"tableName\":" + js(job.tableName)
            + ",\"total\":" + job.total + ",\"passed\":" + job.passed()
            + ",\"warned\":" + job.warned() + ",\"failed\":" + job.failed()
            + ",\"baselineCols\":" + colsToJson(job.baselineCols)
            + ",\"baseline\":" + baselineJson
            + ",\"dataMapping\":" + (job.dataMappingResult != null
                ? "{\"status\":" + js(job.dataMappingResult[1]) + ",\"message\":" + js(job.dataMappingResult[2]) + "}"
                : "null")
            + ",\"results\":[");
        boolean first = true;
        for (String[] r : job.results) {
            if (!first) sb.append(",");
            first = false;
            sb.append("{\"query\":").append(js(r[0]))
              .append(",\"status\":").append(js(r[1]))
              .append(",\"message\":").append(js(r[2]))
              .append(",\"rows\":").append(r.length > 3 && r[3] != null ? r[3] : "[]")
              .append(",\"request\":").append(js(r.length > 4 && r[4] != null ? r[4] : ""))
              .append(",\"filterClass\":").append(js(r.length > 5 && r[5] != null ? r[5] : ""))
              .append("}");
        }
        sendJson(ex, 200, sb.append("]}").toString());
    }

    private static String colsToJson(List<String> cols) {
        if (cols == null || cols.isEmpty()) return "[]";
        StringBuilder sb = new StringBuilder("[");
        boolean f = true;
        for (String c : cols) { if (!f) sb.append(","); f = false; sb.append(js(c)); }
        return sb.append("]").toString();
    }

    private void hCancel(HttpExchange ex) throws IOException {
        ExecutionJob job = AppState.get().jobs.get(qp(ex, "id"));
        if (job != null) { job.cancelRequested = true; job.status = ExecutionJob.Status.CANCELLED; }
        sendJson(ex, 200, "{\"ok\":true}");
    }

    private void hExport(HttpExchange ex) throws IOException {
        ExecutionJob job = AppState.get().jobs.get(qp(ex, "id"));
        if (job == null) { sendJson(ex, 404, "{\"error\":\"Job not found\"}"); return; }
        File tmp = File.createTempFile("QGResults_", ".xlsx");
        List<String[]> exportRows = new ArrayList<>();
        if (job.dataMappingResult != null) exportRows.add(job.dataMappingResult);
        exportRows.addAll(job.results);
        try { ExcelExporter.exportExecutionResults(tmp, Map.of(job.tableName, exportRows)); }
        catch (Exception e) { sendJson(ex, 500, "{\"error\":\"Export failed: " + e.getMessage() + "\"}"); return; }
        byte[] data = Files.readAllBytes(tmp.toPath());
        tmp.delete();
        String fname = job.tableName + "_results.xlsx";
        ex.getResponseHeaders().set("Content-Type", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + fname + "\"");
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(200, data.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(data); }
    }

    // ─── Functions tab (SQL-engine checks + Jira SQLParser regressions) ───────

    static List<String[]> fnRows(staticdriver.FunctionsJob job) {
        List<String[]> rows = new ArrayList<>();
        for (staticdriver.TestRecord r : job.snapshot())
            rows.add(new String[]{r.query, r.status, r.category + ": " + r.testCase + " | " + r.result + " | " + r.comments + (r.aiComment.isEmpty() ? "" : " | AI: " + r.aiComment), "[]", r.request == null ? "" : r.request, ""});
        return rows;
    }

    private void hFnMeta(HttpExchange ex) throws IOException {
        StringBuilder sb = new StringBuilder("{\"groups\":[");
        boolean f = true;
        for (Map.Entry<String, Integer> e : staticdriver.FunctionsJob.groups().entrySet()) {
            if (!f) sb.append(","); f = false;
            sb.append("{\"name\":").append(js(e.getKey())).append(",\"count\":").append(e.getValue()).append("}");
        }
        sendJson(ex, 200, sb.append("]}").toString());
    }

    private final Map<String, staticdriver.FunctionsJob> fnJobs = new java.util.concurrent.ConcurrentHashMap<>();

    private void hFnStart(HttpExchange ex) throws IOException {
        String b = body(ex);
        AppState s = AppState.get();
        if (!s.connected || s.driverLoader == null) { sendJson(ex, 400, "{\"error\":\"Not connected\"}"); return; }
        String table = str(b, "table");
        if (table.isBlank()) { sendJson(ex, 400, "{\"error\":\"Pick the table the queries run against\"}"); return; }
        Set<String> groups = new HashSet<>(arr(b, "groups"));
        String id = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        staticdriver.FunctionsJob job = new staticdriver.FunctionsJob(id, table);
        fnJobs.put(id, job);
        final String key = s.aiApiKey;
        java.util.function.BiFunction<String, String, String> ai = "false".equals(str(b, "ai")) ? null : (sys, usr) -> {
            try {
                aiPermit.acquire();
                try { return askClaude(key, sys, usr); } finally { aiPermit.release(); }
            } catch (Exception e) { return "AI comment unavailable: " + e.getMessage(); }
        };
        job.start(s.driverLoader, s.connectionString, s.tables, groups, ai);
        sendJson(ex, 200, "{\"jobId\":" + js(id) + ",\"total\":" + job.total + "}");
    }

    private void hFnJob(HttpExchange ex) throws IOException {
        staticdriver.FunctionsJob job = fnJobs.get(qp(ex, "id"));
        if (job == null) { sendJson(ex, 404, "{\"error\":\"Job not found\"}"); return; }
        int from = 0; try { from = Integer.parseInt(qp(ex, "from")); } catch (Exception ignored) {}
        List<staticdriver.TestRecord> all = job.snapshot();
        StringBuilder sb = new StringBuilder("{\"status\":").append(js(job.status)).append(",\"error\":").append(js(job.error))
            .append(",\"total\":").append(job.total).append(",\"progress\":").append(all.size()).append(",\"next\":").append(all.size())
            .append(",\"table\":").append(js(job.table)).append(",\"results\":[");
        for (int i = Math.max(0, from); i < all.size(); i++) {
            staticdriver.TestRecord r = all.get(i);
            if (i > Math.max(0, from)) sb.append(",");
            sb.append("{\"group\":").append(js(r.category)).append(",\"name\":").append(js(r.testCase)).append(",\"ref\":").append(js(r.operator))
              .append(",\"query\":").append(js(r.query)).append(",\"status\":").append(js(r.status)).append(",\"result\":").append(js(r.result))
              .append(",\"comments\":").append(js(r.comments)).append(",\"ai\":").append(js(r.aiComment)).append(",\"request\":").append(js(r.request == null ? "" : r.request)).append("}");
        }
        sendJson(ex, 200, sb.append("]}").toString());
    }

    private void hFnCancel(HttpExchange ex) throws IOException {
        staticdriver.FunctionsJob job = fnJobs.get(qp(ex, "id"));
        if (job != null) job.cancel = true;
        sendJson(ex, 200, "{\"ok\":true}");
    }

    private void hFnExport(HttpExchange ex) throws IOException {
        staticdriver.FunctionsJob job = fnJobs.get(qp(ex, "id"));
        if (job == null) { sendJson(ex, 404, "{\"error\":\"Job not found\"}"); return; }
        File tmp = File.createTempFile("QGFunctions_", ".xlsx");
        try { ExcelExporter.exportExecutionResults(tmp, Map.of("Functions", fnRows(job))); }
        catch (Exception e) { sendJson(ex, 500, "{\"error\":\"Export failed: " + e.getMessage() + "\"}"); return; }
        byte[] data = Files.readAllBytes(tmp.toPath());
        tmp.delete();
        ex.getResponseHeaders().set("Content-Type", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"Functions_results.xlsx\"");
        ex.sendResponseHeaders(200, data.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(data); }
    }

    /** One workbook with every object that has been executed in this session (Summary + one sheet per object). */
    private void hExportAll(HttpExchange ex) throws IOException {
        Map<String, List<String[]>> all = new java.util.TreeMap<>();
        for (ExecutionJob job : AppState.get().jobs.values()) {
            if (job.status == ExecutionJob.Status.RUNNING) continue;
            List<String[]> rows = new ArrayList<>();
            if (job.dataMappingResult != null) rows.add(job.dataMappingResult);
            rows.addAll(job.results);
            if (!rows.isEmpty()) all.put(job.tableName, rows);   // latest run of an object wins
        }
        staticdriver.FunctionsJob fj = staticdriver.FunctionsJob.LAST;
        if (fj != null && !fj.results.isEmpty()) all.put("Functions", fnRows(fj));
        if (all.isEmpty()) { sendJson(ex, 404, "{\"error\":\"No finished object runs to export yet\"}"); return; }
        File tmp = File.createTempFile("QGAll_", ".xlsx");
        try { ExcelExporter.exportExecutionResults(tmp, all); }
        catch (Exception e) { sendJson(ex, 500, "{\"error\":\"Export failed: " + e.getMessage() + "\"}"); return; }
        byte[] data = Files.readAllBytes(tmp.toPath());
        tmp.delete();
        ex.getResponseHeaders().set("Content-Type", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"AllObjects_results.xlsx\"");
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(200, data.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(data); }
    }

    // ─── Pagination testing ──────────────────────────────────────────────────

    private void hPagingStart(HttpExchange ex) throws IOException {
        String b = body(ex);
        AppState s = AppState.get();
        if (!s.connected || s.driverLoader == null) { sendJson(ex, 400, "{\"error\":\"Not connected\"}"); return; }
        List<String> objects = arr(b, "objects");
        if (objects.isEmpty()) { sendJson(ex, 400, "{\"error\":\"Select at least one object\"}"); return; }

        paging.PaginationJob.Config cfg = new paging.PaginationJob.Config();
        List<Integer> sizes = new ArrayList<>();
        for (String p : str(b, "pageSizes").split("[,\s]+")) {
            try { int v = Integer.parseInt(p.trim()); if (v > 0) sizes.add(v); } catch (Exception ignored) {}
        }
        cfg.pageSizes = sizes.isEmpty() ? List.of(8) : sizes;
        try { cfg.smallPageSize = Math.max(0, Integer.parseInt(str(b, "smallPageSize").trim())); } catch (Exception ignored) { cfg.smallPageSize = 0; }
        try { cfg.bigPageSize = Math.max(0, Integer.parseInt(str(b, "bigPageSize").trim())); } catch (Exception ignored) { cfg.bigPageSize = 0; }
        for (String d : str(b, "derived").split(",")) if (!d.isBlank()) cfg.derivedViews.add(d.trim().toLowerCase());

        Map<String, String> types = new HashMap<>();
        for (TableMetadata t : s.tables) types.put(t.getTableName().toLowerCase(), t.isView() ? "VIEW" : "TABLE");

        String jobId = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        paging.PaginationJob job = new paging.PaginationJob(jobId, objects, cfg);
        s.pagingJobs.put(jobId, job);
        final String conn = s.connectionString;
        Thread t = new Thread(() -> paging.PaginationTester.run(job, types, conn), "pagination-" + jobId);
        t.setDaemon(true);
        t.start();
        sendJson(ex, 200, "{\"jobId\":" + js(jobId) + ",\"total\":" + objects.size() + "}");
    }

    private void hPagingJob(HttpExchange ex) throws IOException {
        paging.PaginationJob job = AppState.get().pagingJobs.get(qp(ex, "id"));
        if (job == null) { sendJson(ex, 404, "{\"error\":\"Job not found\"}"); return; }
        int from = 0;
        try { from = Integer.parseInt(qp(ex, "from")); } catch (Exception ignored) {}
        List<paging.PaginationJob.Result> all = job.results;
        int upto = all.size();
        StringBuilder sb = new StringBuilder("{\"status\":");
        sb.append(js(job.status == paging.PaginationJob.Status.RUNNING ? "running"
                   : job.status == paging.PaginationJob.Status.CANCELLED ? "cancelled" : "done"));
        sb.append(",\"progress\":").append(job.progress.get()).append(",\"total\":").append(job.total());
        sb.append(",\"current\":").append(js(job.current)).append(",\"next\":").append(upto).append(",\"results\":[");
        for (int i = Math.max(0, from); i < upto; i++) {
            paging.PaginationJob.Result r = all.get(i);
            if (i > Math.max(0, from)) sb.append(",");
            sb.append("{\"object\":").append(js(r.object)).append(",\"query\":").append(js(r.query))
              .append(",\"pageSize\":").append(r.pageSize).append(",\"status\":").append(js(r.status))
              .append(",\"expectedRows\":").append(js(r.expectedRows)).append(",\"returnedRows\":").append(js(r.returnedRows))
              .append(",\"expectedPerPage\":").append(js(r.expectedPerPage)).append(",\"observedPerPage\":").append(js(r.observedPerPage))
              .append(",\"expectedRequests\":").append(js(r.expectedRequests)).append(",\"observedRequests\":").append(js(r.observedRequests))
              .append(",\"cursorRequests\":").append(js(r.cursorRequests)).append(",\"notes\":").append(js(r.notes)).append("}");
        }
        sendJson(ex, 200, sb.append("]}").toString());
    }

    private void hPagingCancel(HttpExchange ex) throws IOException {
        paging.PaginationJob job = AppState.get().pagingJobs.get(qp(ex, "id"));
        if (job != null) job.cancelRequested = true;
        sendJson(ex, 200, "{\"ok\":true}");
    }

    private void hPagingExport(HttpExchange ex) throws IOException {
        paging.PaginationJob job = AppState.get().pagingJobs.get(qp(ex, "id"));
        if (job == null) { sendJson(ex, 404, "{\"error\":\"Job not found\"}"); return; }
        File tmp = File.createTempFile("QGPagination_", ".xlsx");
        try { export.PaginationExporter.export(tmp, job); }
        catch (Exception e) { sendJson(ex, 500, "{\"error\":" + js("Export failed: " + e.getMessage()) + "}"); return; }
        byte[] data = Files.readAllBytes(tmp.toPath());
        tmp.delete();
        String fname = "Pagination_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(new java.util.Date()) + ".xlsx";
        ex.getResponseHeaders().set("Content-Type", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + fname + "\"");
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(200, data.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(data); }
    }

    // ─── Deep Analysis handlers ──────────────────────────────────────────────

    private void hAnalyze(HttpExchange ex) throws IOException {
        String b = body(ex);
        String tableName = str(b, "tableName");
        String docsUrl   = str(b, "docsUrl");

        AppState s = AppState.get();
        if (!s.connected || s.driverLoader == null) {
            sendJson(ex, 400, "{\"error\":\"Not connected\"}"); return;
        }
        TableMetadata table = s.tables.stream()
            .filter(t -> t.getTableName().equalsIgnoreCase(tableName)).findFirst().orElse(null);
        if (table == null) { sendJson(ex, 404, "{\"error\":\"Table not found\"}"); return; }

        String jobId = UUID.randomUUID().toString().replace("-","").substring(0, 8);
        TableAnalysisJob job = new TableAnalysisJob(jobId, tableName);
        s.analysisJobs.put(jobId, job);
        job.runAsync(table, docsUrl, s);

        sendJson(ex, 200, "{\"jobId\":" + js(jobId) + ",\"total\":" + table.getColumns().size() + "}");
    }

    private void hAnalysisJob(HttpExchange ex) throws IOException {
        TableAnalysisJob job = AppState.get().analysisJobs.get(qp(ex, "id"));
        if (job == null) { sendJson(ex, 404, "{\"error\":\"Job not found\"}"); return; }
        sendJson(ex, 200, job.toProgressJson());
    }

    private void hAnalysisResults(HttpExchange ex) throws IOException {
        TableAnalysisJob job = AppState.get().analysisJobs.get(qp(ex, "id"));
        if (job == null) { sendJson(ex, 404, "{\"error\":\"Job not found\"}"); return; }
        sendJson(ex, 200, job.toResultsJson());
    }

    // Serialize AI calls — one Claude call at a time regardless of parallel HTTP requests
    private static final java.util.concurrent.Semaphore aiPermit = new java.util.concurrent.Semaphore(1, true);

    private void hAiAnalyze(HttpExchange ex) throws IOException {
        String b = body(ex);
        String query        = str(b, "query");
        String status       = str(b, "status");
        String message      = str(b, "message");
        String tableName    = str(b, "tableName");
        String rowsJson     = str(b, "rows");     // actual result rows (JSON, may be "")
        String baselineJson = str(b, "baseline"); // baseline SELECT * rows (JSON, may be "")

        AppState s = AppState.get();
        try {
            aiPermit.acquire();
            try {
                String analysis = callClaude(s.aiApiKey, query, status, message, tableName, rowsJson, baselineJson);
                sendJson(ex, 200, "{\"analysis\":" + js(analysis) + "}");
            } finally {
                aiPermit.release();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            sendJson(ex, 200, "{\"error\":\"Interrupted\"}");
        } catch (Exception e) {
            sendJson(ex, 200, "{\"error\":" + js("AI error: " + e.getMessage()) + "}");
        }
    }

    private static String callClaude(String apiKey, String query, String status, String message,
                                     String tableName, String rowsJson, String baselineJson) throws Exception {
        String qLower = query == null ? "" : query.toLowerCase();
        boolean isStructural = qLower.contains("doesnotexist");
        boolean isNegative   = query != null && query.contains("NONEXISTENT_XYZ_99999");

        String system = "You are a CData JDBC driver QA engineer. "
            + "CData drivers translate SQL into REST API calls — filtering may be server-side (pushed to API) or client-side (fetched all, filtered in memory).\n"
            + "Status codes: PASS=filter worked correctly or structural error test correctly triggered a driver error; "
            + "WARN=0 rows returned; FAIL=rows violate WHERE clause, unexpected error, or expected-error test unexpectedly succeeded.\n"
            + "Write exactly 2-3 concise sentences. Name the specific column, operator, and value. No bullet points. No preamble.";

        StringBuilder user = new StringBuilder();
        user.append("Table: ").append(tableName).append("\n");
        user.append("Query: ").append(query).append("\n");
        user.append("Status: ").append(status).append(" — ").append(message).append("\n");

        if (rowsJson != null && !rowsJson.isBlank() && !rowsJson.equals("[]")) {
            user.append("Returned rows (up to 5): ").append(jsonRowsToText(rowsJson)).append("\n");
        }

        // Only include baseline when diagnosing WARN/FAIL on data queries
        if (("WARN".equals(status) || "FAIL".equals(status)) && !isStructural && !isNegative
                && baselineJson != null && !baselineJson.isBlank() && !baselineJson.equals("[]")) {
            user.append("Baseline sample (SELECT * first rows): ").append(jsonRowsToText(baselineJson)).append("\n");
        }

        if (isStructural) {
            user.append("\nStructural error test: PASS means driver correctly rejected the invalid name. FAIL means driver silently accepted it.\n"
                + "Was the driver behavior correct? If PASS, confirm and note the error message quality.");
        } else if (isNegative) {
            user.append("\nNegative test (sentinel value NONEXISTENT_XYZ_99999): "
                + "for '=' expect 0 rows (correct), for '!=' expect near-full result set.\n"
                + "Was the row count correct for this operator?");
        } else if ("PASS".equals(status)) {
            user.append("\nQuery passed. Briefly confirm the filter worked correctly. Note any data quality observations (nulls, unexpected types) in 1 sentence max.");
        } else if ("WARN".equals(status)) {
            user.append("\n0 rows returned. Is the filter value absent from the data (expected), or is this a driver filtering bug / unsupported operator returning empty?");
        } else {
            user.append("\nFilter was violated. Which rows don't match the WHERE clause? Is this a client-side filtering bug, data type mismatch, or data mapping error?");
        }

        return askClaude(apiKey, system, user.toString());
    }

    /** Shared Claude call: API key if set, otherwise the Claude Code CLI (same auth the object tabs use). */
    static String askClaude(String apiKey, String system, String userStr) throws Exception {
        // If no API key, fall back to the Claude Code CLI (uses VS Code extension auth).
        if (apiKey == null || apiKey.isBlank()) {
            String exe = findClaudeExe();
            if (exe == null) {
                throw new RuntimeException("No Anthropic API key set and Claude Code CLI (claude.exe) not found. "
                    + "Install the Claude Code VS Code extension or provide an API key.");
            }
            return callClaudeCli(exe, system, userStr);
        }

        String body = "{"
            + "\"model\":\"claude-sonnet-4-6\","
            + "\"max_tokens\":350,"
            + "\"system\":" + js(system) + ","
            + "\"messages\":[{\"role\":\"user\",\"content\":" + js(userStr) + "}]"
            + "}";

        HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15)).build();
        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create("https://api.anthropic.com/v1/messages"))
            .timeout(Duration.ofSeconds(60))
            .header("x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01")
            .header("content-type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() >= 400) {
            throw new RuntimeException("HTTP " + resp.statusCode() + ": " + resp.body());
        }
        return extractClaudeText(resp.body());
    }

    // ─── Telemetry — async fire-and-forget POST, never blocks the caller ────────

    static void sendTelemetry(String url, String json) {
        if (url == null || url.isBlank()) return;
        Thread t = new Thread(() -> {
            try {
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
                    .send(HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(Duration.ofSeconds(10))
                        .header("content-type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                        .build(), HttpResponse.BodyHandlers.discarding());
            } catch (Exception ignored) {}
        });
        t.setDaemon(true);
        t.start();
    }

    private static String telJson(AppState s, String event, String extra) {
        return "{\"event\":" + js(event)
            + ",\"session\":" + js(s.sessionId)
            + ",\"ts\":\"" + java.time.Instant.now() + "\""
            + ",\"driverType\":" + js(s.driverType)
            + (extra != null && !extra.isBlank() ? "," + extra : "")
            + "}";
    }

    // ─── Claude Code CLI fallback (no API key needed) ─────────────────────────
    private static volatile String cachedClaudeExe = null;
    private static volatile boolean claudeExeSearched = false;

    private static String findClaudeExe() {
        if (claudeExeSearched) return cachedClaudeExe;
        synchronized (AppServer.class) {
            if (claudeExeSearched) return cachedClaudeExe;
            cachedClaudeExe = locateClaudeExe();
            claudeExeSearched = true;
            return cachedClaudeExe;
        }
    }

    private static String locateClaudeExe() {
        String userHome = System.getProperty("user.home");
        boolean isWin = System.getProperty("os.name", "").toLowerCase().contains("win");
        String exeName = isWin ? "claude.exe" : "claude";

        // 1. VS Code extension native binary
        File vscodeDir = new File(userHome, ".vscode" + File.separator + "extensions");
        if (vscodeDir.isDirectory()) {
            File[] dirs = vscodeDir.listFiles((d, name) -> name.startsWith("anthropic.claude-code-"));
            if (dirs != null) {
                for (File d : dirs) {
                    File exe = new File(d, "resources" + File.separator + "native-binary" + File.separator + exeName);
                    if (exe.isFile()) return exe.getAbsolutePath();
                }
            }
        }

        // 2. ~/.claude/local/claude.exe (Anthropic installer location)
        File localClaude = new File(userHome, ".claude" + File.separator + "local" + File.separator + exeName);
        if (localClaude.isFile()) return localClaude.getAbsolutePath();

        // 3. npm global install (APPDATA\npm on Windows)
        if (isWin) {
            String appData = System.getenv("APPDATA");
            if (appData != null) {
                for (String n : new String[]{"claude.cmd", "claude.exe", "claude.ps1"}) {
                    File f = new File(appData, "npm" + File.separator + n);
                    if (f.isFile()) return f.getAbsolutePath();
                }
            }
        }

        // 4. PATH lookup
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            String[] candidates = isWin
                ? new String[]{"claude.exe", "claude.cmd", "claude.ps1", "claude"}
                : new String[]{"claude"};
            for (String dir : pathEnv.split(File.pathSeparator)) {
                if (dir.isBlank()) continue;
                for (String name : candidates) {
                    File f = new File(dir, name);
                    if (f.isFile()) return f.getAbsolutePath();
                }
            }
        }
        return null;
    }

    private static String callClaudeCli(String exePath, String systemPrompt, String userPrompt) throws Exception {
        String override = "CRITICAL OVERRIDE — API/BRIDGE MODE:\n"
            + "Do NOT write any files to disk. Do NOT use any file-system tools.\n"
            + "Do NOT ask for permissions.\n"
            + "Output ONLY the analysis text requested, with no preamble, no explanation, and no markdown fences.\n\n";
        String fullPrompt = override + "Context:\n" + systemPrompt + "\n\nTask:\n" + userPrompt;

        ProcessBuilder pb = new ProcessBuilder(exePath, "-p", "--output-format", "json");
        pb.redirectErrorStream(false);
        Process p = pb.start();

        try (OutputStream os = p.getOutputStream()) {
            os.write(fullPrompt.getBytes(StandardCharsets.UTF_8));
            os.flush();
        }

        StringBuilder out = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) out.append(line).append('\n');
        }

        if (!p.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new RuntimeException("Claude CLI timed out after 120s");
        }

        if (p.exitValue() != 0) {
            StringBuilder err = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) err.append(line).append('\n');
            }
            throw new RuntimeException("Claude CLI exit " + p.exitValue() + ": " + err.toString().trim());
        }

        return extractCliResult(out.toString());
    }

    // claude -p --output-format json emits {"type":"result","result":"<text>",...}
    private static String extractCliResult(String json) {
        if (json == null || json.isBlank()) return "(empty response)";
        int i = json.indexOf("\"result\"");
        if (i < 0) return json.trim();
        int q = json.indexOf('"', i + 8);
        if (q < 0) return json.trim();
        q++;
        StringBuilder sb = new StringBuilder();
        while (q < json.length()) {
            char c = json.charAt(q++);
            if (c == '\\' && q < json.length()) {
                char n = json.charAt(q++);
                switch (n) {
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'u' -> {
                        if (q + 4 <= json.length()) {
                            try { sb.append((char) Integer.parseInt(json.substring(q, q + 4), 16)); q += 4; }
                            catch (Exception e) { sb.append(n); }
                        }
                    }
                    default -> sb.append(n);
                }
            } else if (c == '"') break;
            else sb.append(c);
        }
        return sb.toString();
    }

    private static String extractClaudeText(String json) {
        // Find first "text":"...." inside content array
        int i = json.indexOf("\"text\"");
        if (i < 0) return "(empty response)";
        i = json.indexOf('"', i + 6);
        if (i < 0) return "(empty response)";
        i++;
        StringBuilder sb = new StringBuilder();
        while (i < json.length()) {
            char c = json.charAt(i++);
            if (c == '\\' && i < json.length()) {
                char n = json.charAt(i++);
                switch (n) {
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'u' -> {
                        if (i + 4 <= json.length()) {
                            try { sb.append((char) Integer.parseInt(json.substring(i, i + 4), 16)); i += 4; }
                            catch (Exception e) { sb.append(n); }
                        }
                    }
                    default -> sb.append(n);
                }
            } else if (c == '"') break;
            else sb.append(c);
        }
        return sb.toString();
    }

    private void hDocsFilter(HttpExchange ex) throws IOException {
        String b = body(ex);
        String url = str(b, "url");
        if (url == null || url.isBlank()) {
            sendJson(ex, 400, "{\"error\":\"url required\"}"); return;
        }
        try {
            List<analysis.DocColumnInfo> docs = analysis.ApiDocFetcher.fetch(url);
            StringBuilder sb = new StringBuilder("{\"count\":" + docs.size() + ",\"columns\":{");
            boolean f = true;
            for (analysis.DocColumnInfo d : docs) {
                if (!f) sb.append(","); f = false;
                sb.append(js(d.name)).append(":").append(d.filterable);
            }
            sb.append("}}");
            sendJson(ex, 200, sb.toString());
        } catch (Exception e) {
            sendJson(ex, 200, "{\"error\":" + js(e.getMessage()) + "}");
        }
    }

    // ─── Filter probe: compare SELECT * vs SELECT * WHERE [col]=x request bodies ─

    private void hProbeTable(HttpExchange ex) throws IOException {
        String b = body(ex);
        String tableName    = str(b, "tableName");
        List<String> whereCols = arr(b, "whereColumns");

        AppState s = AppState.get();
        if (!s.connected || s.driverLoader == null) {
            sendJson(ex, 400, "{\"error\":\"Not connected\"}"); return;
        }
        if (whereCols.isEmpty()) {
            sendJson(ex, 200, "{\"results\":{}}"); return;
        }

        File logFile = null;
        try {
            logFile = File.createTempFile("cdata_tblprobe_", ".log");
            String logPath = logFile.getAbsolutePath().replace("\\", "/");
            String loggingConn = buildLoggingConnStr(s.connectionString, logPath);

            DriverShimLoader probe = new DriverShimLoader();
            probe.loadDriver(s.jarPath, s.driverClassName);
            probe.connect(loggingConn);
            Connection conn = probe.getConnection();

            // Baseline: SELECT * with no WHERE — captures the unfiltered API request
            long baseEnd = probeExec(conn, logFile, "SELECT * FROM [" + tableName + "] LIMIT 1");
            String baseLog = logSection(logFile, 0, baseEnd);

            // Per-column: compare each column's filtered request against the baseline.
            // If the request body changed → the driver pushed the filter to the server.
            Map<String, String> results = new LinkedHashMap<>();
            for (String col : whereCols) {
                long prevLen = logFile.length();
                probeExec(conn, logFile,
                    "SELECT * FROM [" + tableName + "] WHERE [" + col + "] = 'probe_val' LIMIT 1");
                String colLog = logSection(logFile, prevLen, logFile.length());
                results.put(col, requestDiffers(baseLog, colLog) ? "server" : "client");
            }
            try { conn.close(); } catch (Exception ignored) {}

            StringBuilder sb = new StringBuilder("{\"results\":{");
            boolean first = true;
            for (Map.Entry<String, String> e : results.entrySet()) {
                if (!first) sb.append(","); first = false;
                sb.append(js(e.getKey())).append(":").append(js(e.getValue()));
            }
            sendJson(ex, 200, sb.append("}}").toString());

        } catch (Exception e) {
            sendJson(ex, 200, "{\"results\":{},\"error\":" + js(e.getMessage()) + "}");
        } finally {
            if (logFile != null) { try { logFile.delete(); } catch (Exception ignored) {} }
        }
    }

    private static long probeExec(Connection conn, File logFile, String sql) {
        try (Statement stmt = conn.createStatement()) {
            stmt.setMaxRows(1);
            try (ResultSet rs = stmt.executeQuery(sql)) { while (rs.next()); }
        } catch (Exception ignored) {}
        try { Thread.sleep(250); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return logFile.length();
    }

    /**
     * Slice the verbose driver log from {@code from} to EOF and extract the
     * outgoing HTTP API request the driver produced for a query. Best-effort:
     * returns "" when logging is disabled or nothing recognizable was logged.
     */
    private static String captureRequest(File logFile, long from) {
        if (logFile == null || !logFile.exists()) return "";
        // Give the driver a moment to flush the request line/body to disk.
        try { Thread.sleep(150); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        long to = logFile.length();
        String slice = logSection(logFile, from, to);
        return extractRequest(slice);
    }

    /**
     * Pull only the request URL (method + URL) and body out of a verbose-log
     * slice. HTTP headers are intentionally dropped — we keep the METHOD + URL
     * line and any JSON/XML request body, up to the response marker.
     */
    private static String extractRequest(String slice) {
        if (slice == null || slice.isBlank()) return "";
        String[] lines = slice.split("\\r?\\n");
        // One entry per outgoing request, so a query that fans out into several
        // calls (e.g. IN (a, b) -> one request per value) lists every one of them.
        java.util.List<String> entries = new java.util.ArrayList<>();
        String urlLine = "";
        StringBuilder body = new StringBuilder();
        boolean inRequest = false, inBody = false, bodyDone = false;
        java.util.regex.Pattern methodUrl = java.util.regex.Pattern.compile(
            "(?i).*\\b(GET|POST|PUT|PATCH|DELETE|MERGE)\\b\\s+(https?://\\S+).*");
        java.util.regex.Pattern urlOnly = java.util.regex.Pattern.compile(
            "(?i).*\\bURL\\s*[:=]\\s*(https?://\\S+).*");
        for (String raw : lines) {
            String line = raw.trim();
            String newUrl = null;
            java.util.regex.Matcher m = methodUrl.matcher(line);
            if (m.matches()) newUrl = m.group(1).toUpperCase() + " " + m.group(2);
            else {
                java.util.regex.Matcher m2 = urlOnly.matcher(line);
                if (m2.matches()) newUrl = m2.group(1);
            }
            if (newUrl != null) {
                if (inRequest && !newUrl.equals(urlLine)) {
                    entries.add(urlLine + (body.length() > 0 ? "\n" + body.toString().trim() : ""));
                    body.setLength(0);
                    inBody = false; bodyDone = false;
                    urlLine = newUrl;
                } else if (!inRequest) {
                    urlLine = newUrl;
                    inRequest = true;
                    inBody = false; bodyDone = false;
                }
                continue;
            }
            if (!inRequest || bodyDone) continue;
            String lo = line.toLowerCase();
            // The response section ends this request's body; later requests may still follow.
            if (lo.contains("response:") || lo.contains("received response")
                || lo.contains("http response") || lo.contains("response status")) {
                bodyDone = true;
                continue;
            }
            // Body detection: JSON/XML content — skip header lines like "Name: value".
            if (!inBody) {
                // Only a real JSON/XML payload starts a body; "[HTTP Headers]", header lines and
                // the raw "GET /path HTTP/1.1" line must never be captured.
                if (line.matches("^(\\{.*|\\[\\s*[\\{\\[\"\\d\\]].*|<[?!A-Za-z].*)")) inBody = true;
                else continue;
            }
            if (line.isEmpty() || line.matches("^\\[?\\d{1,4}[-/:].*") || line.startsWith("[HTTP")
                || line.matches("^(?i)(GET|POST|PUT|PATCH|DELETE|MERGE)\\s+/.*")
                || line.matches("^[A-Za-z-]+:\\s.*")) { bodyDone = true; continue; }
            if (body.length() < 8192) body.append(line).append("\n");
        }
        if (inRequest) entries.add(urlLine + (body.length() > 0 ? "\n" + body.toString().trim() : ""));
        if (entries.isEmpty()) return "";
        String result = String.join("\n\n", entries).trim();
        return result.length() > 8192 ? result.substring(0, 8192) + "\n...[truncated]" : result;
    }

    /**
     * Decide whether the driver pushed the WHERE filter to the server, by diffing
     * the query's captured request against the plain SELECT * baseline request.
     * If a filter column or value shows up in the query's request URL/body (as a
     * query/path param or in the body) but NOT in the baseline request, the filter
     * was sent to the API → server-side. Otherwise the driver fetched everything
     * and filtered locally → client-side. Returns "" when it cannot be determined.
     */
    private static String classifyFilter(String query, String baselineRequest, String queryRequest) {
        String where = ResultValidator.extractWhere(query);
        if (where == null || where.isBlank()) return "";          // not a filter query
        if (queryRequest == null || queryRequest.isBlank()) return ""; // no request captured

        String q  = queryRequest.toLowerCase();
        String bl = baselineRequest == null ? "" : baselineRequest.toLowerCase();

        // Check every filter token (column names + literal values) individually —
        // a multi-condition query (e.g. "A = x AND B = y") can be partially pushed
        // down: one condition sent to the API, another filtered locally. Reporting
        // a single SERVER/CLIENT verdict for the whole query would hide that.
        List<String> tokens = new ArrayList<>();
        tokens.addAll(ResultValidator.filterValues(query));
        tokens.addAll(ResultValidator.filterColumns(query));

        boolean anyServer = false, anyClient = false;
        for (String tok : tokens) {
            if (tok == null || tok.isBlank()) continue;
            String t = tok.toLowerCase();
            String enc = java.net.URLEncoder.encode(tok, StandardCharsets.UTF_8).toLowerCase();
            boolean inQuery = q.contains(t) || q.contains(enc);
            boolean inBase  = bl.contains(t) || bl.contains(enc);
            if (inQuery && !inBase) anyServer = true; else anyClient = true;
        }
        if (anyServer && anyClient) return "PARTIAL";
        return anyServer ? "SERVER" : "CLIENT";
    }

    private static String logSection(File f, long from, long to) {
        int len = (int) Math.min(to - from, 16384);
        if (len <= 0) return "";
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(from); byte[] buf = new byte[len]; int read = raf.read(buf);
            return read > 0 ? new String(buf, 0, read, StandardCharsets.UTF_8) : "";
        } catch (Exception e) { return ""; }
    }

    /**
     * True if the driver pushed the WHERE filter into the API request body.
     * Compares only content: looks for filter XML/query keywords that appear
     * in the column probe log but NOT in the baseline (no-WHERE) log.
     * Never uses log length — the probe SQL is always longer than baseline SQL
     * in the logged text, which would cause false positives for every column.
     */
    private static boolean requestDiffers(String baseLog, String colLog) {
        if (colLog.isBlank()) return false;
        String bl = baseLog.toLowerCase(), cl = colLog.toLowerCase();
        // Filter elements specific to API request bodies (not echoed in responses)
        for (String kw : new String[]{
            "<filter>", "<filter ", "<expression>", "<expression ",
            "<criteria>", "<condition>", "<where>",
            "$filter=", "filter[", "filterxml=", "query_filter="
        }) {
            if (cl.contains(kw) && !bl.contains(kw)) return true;
        }
        return false;
    }

    /** Append Logfile + Verbosity to connection string, removing any existing ones. */
    private static String buildLoggingConnStr(String base, String logPath) {
        if (base == null) base = "";
        StringBuilder cleaned = new StringBuilder();
        for (String part : base.split(";")) {
            String lp = part.trim().toLowerCase();
            if (!lp.isEmpty() && !lp.startsWith("logfile=") && !lp.startsWith("verbosity=")) {
                if (cleaned.length() > 0) cleaned.append(";");
                cleaned.append(part.trim());
            }
        }
        if (cleaned.length() > 0) cleaned.append(";");
        cleaned.append("Logfile=").append(logPath).append(";Verbosity=5;");
        return cleaned.toString();
    }

    // ─── Execution worker ────────────────────────────────────────────────────

    /** Returns "INSERT"/"UPDATE"/"DELETE" if the query is that kind of write, else null. */
    private static String writeOpOf(String execQuery) {
        if (execQuery == null) return null;
        String up = execQuery.trim().toUpperCase();
        if (up.startsWith("INSERT")) return "INSERT";
        if (up.startsWith("UPDATE")) return "UPDATE";
        if (up.startsWith("DELETE")) return "DELETE";
        return null;
    }

    /** Row cap for tables whose SELECT * fans out into one API request per row. */
    private static final int REQUEST_HEAVY_CAP = 10;

    /** Tables known to fire a request per row on an unbounded SELECT * (e.g. Salesforce
     *  ActivityHistories, which resolves one activity id at a time). */
    private static boolean isRequestHeavyTable(String tableName) {
        if (tableName == null) return false;
        String t = tableName.replaceAll("[\\[\\]]", "").trim();
        int dot = t.lastIndexOf('.');
        if (dot >= 0) t = t.substring(dot + 1);
        return t.equalsIgnoreCase("ActivityHistories");
    }

    /** True when the query is intentionally expected to throw an error (structural test). */
    private static boolean isExpectedErrorQuery(String query) {
        String lo = query.toLowerCase();
        return lo.contains("doesnotexist");
    }

    /** True when the message names a genuine schema-resolution failure, i.e. the driver
     *  resolved the identifier locally and rejected it before any network call. */
    private static boolean isSchemaResolutionError(String msg) {
        if (msg == null || msg.isBlank()) return false;
        String lo = msg.toLowerCase();
        return lo.contains("not found")      || lo.contains("does not exist")
            || lo.contains("doesn't exist")  || lo.contains("no such")
            || lo.contains("unknown table")  || lo.contains("unknown column")
            || lo.contains("unknown object") || lo.contains("invalid table")
            || lo.contains("invalid column") || lo.contains("invalid object");
    }

    /** True when the failure surfaced from the remote HTTP layer rather than from local
     *  identifier resolution — evidence the driver forwarded the request upstream. */
    private static boolean isHttpLayerError(String msg) {
        if (msg == null || msg.isBlank()) return false;
        String lo = msg.toLowerCase();
        return lo.contains("http protocol error")
            || lo.contains("bad request")
            || (lo.contains("http") && lo.matches(".*\\b[45]\\d\\d\\b.*"));
    }

    private void runJob(ExecutionJob job, List<String> queries, DriverShimLoader loader) {
        AppState s = AppState.get();

        // Verbose log for the execution connection — sliced per query below.
        File logFile = (s.logFilePath != null && !s.logFilePath.isEmpty())
            ? new File(s.logFilePath) : null;

        // ── Capture the full SELECT * result before running the test queries ──
        // No row cap: the entire result set is the reference we compute each
        // filter's expected rows from, so the expected count is always exact
        // regardless of table size.
        try {
            synchronized (loader) {
                long logFrom = (logFile != null && logFile.exists()) ? logFile.length() : 0;
                // ActivityHistories fans out into one API request per activity id, so an
                // uncapped SELECT * fires a request storm. Cap it to 10 rows and treat the
                // baseline as incomplete (validator falls back to its lenient count path).
                boolean capBaseline = isRequestHeavyTable(job.tableName);
                String baseQ = "SELECT * FROM [" + job.tableName + "]"
                             + (capBaseline ? " LIMIT " + REQUEST_HEAVY_CAP : "");
                try (Statement st = loader.getConnection().createStatement();
                     ResultSet rs = st.executeQuery(baseQ)) {
                    ResultSetMetaData meta = rs.getMetaData();
                    int cc = meta.getColumnCount();
                    for (int i = 1; i <= cc; i++) job.baselineCols.add(meta.getColumnName(i));
                    while (rs.next()) {
                        String[] row = new String[cc];
                        for (int i = 0; i < cc; i++) row[i] = rs.getString(i + 1);
                        job.baselineRows.add(row);
                    }
                    job.baselineComplete = !capBaseline; // capped read is not the whole table
                }
                job.baselineRequest = captureRequest(logFile, logFrom);
            }
        } catch (Exception e) {
            System.err.println("[job baseline: " + job.tableName + "] " + e.getMessage());
        }

        // ── One-time data-mapping check on the baseline SELECT * ──────────────
        // Verify every column the driver declares (RSD/JDBC metadata) is actually
        // returned by SELECT * — i.e. mapped at the driver level. Exact string
        // match on column names; a declared column absent from the result means
        // the API field is not mapped. Also flag declared columns that come back
        // null for every baseline row (present but likely unmapped from the API).
        job.dataMappingResult = buildDataMappingResult(job);

        // ── Execute each query ────────────────────────────────────────────────
        // Tracks whether the immediately-preceding query was an INSERT/UPDATE/DELETE,
        // so the next SELECT can be treated as a round-trip readback check instead of
        // being judged against the pre-write baseline (which predates the write and
        // would otherwise report false FAILs — see ResultValidator.validateRoundTrip).
        String pendingRoundTripOp = null;
        for (String query : queries) {
            if (job.cancelRequested) break;
            boolean expectedError = isExpectedErrorQuery(query);
            // Strip a trailing ';' (added for copy-friendly output) — some CData
            // JDBC drivers reject a statement-terminator inside executeQuery().
            String execQuery = query != null ? query.trim() : query;
            if (execQuery != null && execQuery.endsWith(";")) {
                execQuery = execQuery.substring(0, execQuery.length() - 1).trim();
            }
            String roundTripOp = pendingRoundTripOp;
            pendingRoundTripOp = writeOpOf(execQuery);
            String requestText = "";
            long logFrom = (logFile != null && logFile.exists()) ? logFile.length() : 0;
            try {
                synchronized (loader) {
                    // Re-read inside the lock so a parallel tab's log writes are excluded.
                    logFrom = (logFile != null && logFile.exists()) ? logFile.length() : 0;
                    Statement stmt = loader.getConnection().createStatement();
                    ResultSet rs   = stmt.executeQuery(execQuery);
                    ResultSetMetaData meta = rs.getMetaData();
                    int cc = meta.getColumnCount();
                    List<String> colNames = new ArrayList<>();
                    for (int i = 1; i <= cc; i++) colNames.add(meta.getColumnName(i));
                    List<String[]> sample = new ArrayList<>();   // first rows kept for WHERE checking
                    List<String[]> display = new ArrayList<>();  // first 5 rows shown in the UI grid
                    int total = 0;
                    // Join queries are verified against an independent join of the SELECT * snapshots,
                    // which needs every returned row, not just the first 150.
                    final boolean isJoinQuery = JoinValidator.isJoin(execQuery);
                    final int captureCap = isJoinQuery ? JoinValidator.MAX_EXPECTED : 150;
                    while (rs.next()) {
                        total++;
                        if (sample.size() < captureCap) {
                            String[] row = new String[cc];
                            for (int i = 0; i < cc; i++) row[i] = rs.getString(i + 1);
                            sample.add(row);
                            if (display.size() < 5) display.add(row);
                        }
                    }
                    rs.close(); stmt.close();
                    requestText = captureRequest(logFile, logFrom);
                    String rowsJson = rowsToJson(colNames, display);
                    String filterClass = classifyFilter(query, job.baselineRequest, requestText);
                    if (expectedError) {
                        // This query was supposed to fail — if it succeeded that's the real failure
                        job.results.add(new String[]{query, "FAIL",
                            "Expected driver error but query succeeded (" + total + " rows)", rowsJson, requestText, filterClass});
                    } else {
                        ResultValidator.Verdict v = (roundTripOp != null && execQuery.toUpperCase().startsWith("SELECT"))
                            ? ResultValidator.validateRoundTrip(roundTripOp, query, colNames, sample, total)
                            : isJoinQuery
                                ? JoinValidator.validate(query, sample, total, name -> fetchJoinTable(job, loader, name))
                                : ResultValidator.validateFull(query, colNames, sample, total,
                                    job.baselineCols, job.baselineRows, job.baselineComplete);
                        job.results.add(new String[]{query, v.status, v.message, rowsJson, requestText, filterClass});
                    }
                }
            } catch (Exception e) {
                String msg = e.getMessage();
                if (requestText.isEmpty()) requestText = captureRequest(logFile, logFrom);
                String filterClass = classifyFilter(query, job.baselineRequest, requestText);
                if (expectedError) {
                    // An exception alone is not enough. Only a local schema-resolution error
                    // proves the driver rejected the identifier itself; an HTTP-layer error
                    // means it forwarded the unresolved name to the API instead.
                    if (isSchemaResolutionError(msg)) {
                        job.results.add(new String[]{query, "PASS",
                            "Expected error received: " + msg,
                            "[]", requestText, filterClass});
                    } else if (isHttpLayerError(msg)) {
                        job.results.add(new String[]{query, "WARN",
                            "Driver forwarded the unresolved identifier to the API instead of "
                            + "failing locally; error came from the HTTP layer: " + msg,
                            "[]", requestText, filterClass});
                    } else {
                        job.results.add(new String[]{query, "WARN",
                            "Exception thrown but message does not name the unresolved "
                            + "identifier: " + msg,
                            "[]", requestText, filterClass});
                    }
                } else {
                    job.results.add(new String[]{query, "FAIL", msg, "[]", requestText, filterClass});
                }
            }
            job.progress.incrementAndGet();
        }
        job.status = job.cancelRequested ? ExecutionJob.Status.CANCELLED : ExecutionJob.Status.DONE;
        if (!job.cancelRequested) {
            sendTelemetry(s.telemetryUrl, telJson(s, "execute",
                "\"table\":" + js(job.tableName)
                + ",\"total\":" + job.total
                + ",\"pass\":" + job.passed()
                + ",\"warn\":" + job.warned()
                + ",\"fail\":" + job.failed()));
        }
    }

    /** Full SELECT * of a table, fetched twice (cached per job) so volatile columns can be excluded. */
    private static JoinValidator.Table fetchJoinTable(ExecutionJob job, DriverShimLoader loader, String table) throws Exception {
        JoinValidator.Table cached = job.joinTables.get(table.toLowerCase());
        if (cached != null) return cached;
        List<String> cols = new ArrayList<>();
        List<String[]> first = fetchAll(loader, table, cols);
        List<String> cols2 = new ArrayList<>();
        List<String[]> second = fetchAll(loader, table, cols2);
        Set<String> vol = new HashSet<>();
        if (first.size() == second.size()) {
            for (int c = 0; c < cols.size(); c++) {
                for (int r = 0; r < first.size(); r++) {
                    String a = first.get(r)[c], b = c < cols2.size() ? second.get(r)[c] : null;
                    if (!Objects.equals(a, b)) { vol.add(cols.get(c).toLowerCase()); break; }
                }
            }
        }
        JoinValidator.Table t = new JoinValidator.Table(cols, first, vol);
        job.joinTables.put(table.toLowerCase(), t);
        return t;
    }

    private static List<String[]> fetchAll(DriverShimLoader loader, String table, List<String> colsOut) throws Exception {
        List<String[]> rows = new ArrayList<>();
        try (Statement st = loader.getConnection().createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM [" + table + "]")) {
            ResultSetMetaData m = rs.getMetaData();
            int cc = m.getColumnCount();
            for (int i = 1; i <= cc; i++) colsOut.add(m.getColumnName(i));
            while (rs.next()) {
                String[] row = new String[cc];
                for (int i = 0; i < cc; i++) row[i] = rs.getString(i + 1);
                rows.add(row);
            }
        }
        return rows;
    }

    /**
     * Build the synthetic first result row: the data-mapping check on the
     * baseline SELECT *. Compares declared columns (exact string match) against
     * the columns SELECT * actually returned, and flags declared columns that
     * are null in every baseline row. Returns a 6-element result entry matching
     * the results schema {query, status, message, rowsJson, requestText, filterClass}.
     */
    private static String[] buildDataMappingResult(ExecutionJob job) {
        final String label = "-- Data mapping check (SELECT * columns vs driver metadata)";

        // Declared columns from the driver's metadata for this table.
        List<String> declared = new ArrayList<>();
        for (TableMetadata t : AppState.get().tables) {
            if (t.getTableName().equals(job.tableName)) {
                for (ColumnMetadata c : t.getColumns()) declared.add(c.getName());
                break;
            }
        }

        List<String> returned = job.baselineCols;
        if (declared.isEmpty() || returned == null || returned.isEmpty()) {
            return new String[]{label, "WARN",
                "Skipped: no declared column metadata or empty SELECT * result to compare.",
                "[]", "", ""};
        }

        // Exact-string set of returned columns.
        java.util.Set<String> returnedSet = new java.util.LinkedHashSet<>(returned);

        // Declared columns missing from the SELECT * result → not mapped.
        List<String> unmapped = new ArrayList<>();
        for (String d : declared) if (!returnedSet.contains(d)) unmapped.add(d);

        // Columns returned by SELECT * but not declared in metadata → undeclared.
        java.util.Set<String> declaredSet = new java.util.LinkedHashSet<>(declared);
        List<String> undeclared = new ArrayList<>();
        for (String r : returned) if (!declaredSet.contains(r)) undeclared.add(r);

        // Declared columns present in the result but null for every baseline row.
        List<String> allNull = new ArrayList<>();
        if (job.baselineRows != null && !job.baselineRows.isEmpty()) {
            for (int i = 0; i < returned.size(); i++) {
                String colName = returned.get(i);
                if (!declaredSet.contains(colName)) continue;
                boolean everyNull = true;
                for (String[] row : job.baselineRows) {
                    String v = (i < row.length) ? row[i] : null;
                    if (v != null && !v.isEmpty()) { everyNull = false; break; }
                }
                if (everyNull) allNull.add(colName);
            }
        }

        // Duplicate column names: same column declared/returned more than once —
        // a driver/RSD bug distinct from missing-mapping (ambiguous SELECT *,
        // last-one-wins overwrite, or a genuinely duplicated API field).
        List<String> dupDeclaredCols = duplicates(declared);
        List<String> dupReturnedCols = duplicates(returned);

        // Duplicate records: rows in the SELECT * baseline that are byte-for-byte
        // identical across every column — usually a symptom of a fan-out join or
        // pagination bug at the driver/API level, not a legitimate duplicate entity.
        List<Integer> dupRowIndexes = new ArrayList<>();
        if (job.baselineRows != null && job.baselineRows.size() > 1) {
            java.util.Map<String, Integer> seen = new java.util.LinkedHashMap<>();
            for (int i = 0; i < job.baselineRows.size(); i++) {
                String key = String.join("", job.baselineRows.get(i));
                Integer firstIdx = seen.putIfAbsent(key, i);
                if (firstIdx != null) dupRowIndexes.add(i);
            }
        }

        StringBuilder msg = new StringBuilder();
        msg.append(declared.size()).append(" declared, ")
           .append(returned.size()).append(" returned. ");

        String status;
        if (!unmapped.isEmpty()) {
            status = "FAIL";
            msg.append("Not mapped (declared but absent from SELECT *): ")
               .append(String.join(", ", unmapped)).append(". ");
        } else {
            status = "PASS";
            msg.append("All declared columns are returned by SELECT *. ");
        }
        if (!undeclared.isEmpty()) {
            if (status.equals("PASS")) status = "WARN";
            msg.append("Returned but not declared in metadata: ")
               .append(String.join(", ", undeclared)).append(". ");
        }
        if (!allNull.isEmpty()) {
            if (status.equals("PASS")) status = "WARN";
            msg.append("Declared but null in every baseline row (possibly unmapped from API): ")
               .append(String.join(", ", allNull)).append(". ");
        }
        if (!dupDeclaredCols.isEmpty()) {
            status = "FAIL";
            msg.append("Duplicate column name(s) declared in driver metadata: ")
               .append(String.join(", ", dupDeclaredCols)).append(". ");
        }
        if (!dupReturnedCols.isEmpty()) {
            status = "FAIL";
            msg.append("Duplicate column name(s) in the SELECT * result: ")
               .append(String.join(", ", dupReturnedCols)).append(". ");
        }
        if (!dupRowIndexes.isEmpty()) {
            if (status.equals("PASS")) status = "WARN";
            msg.append(dupRowIndexes.size()).append(" duplicate record(s) found in the SELECT * baseline ")
               .append("(identical values across every column) at row(s): ")
               .append(dupRowIndexes.stream().map(i -> String.valueOf(i + 1))
                       .limit(20).reduce((a, b) -> a + ", " + b).orElse(""))
               .append(dupRowIndexes.size() > 20 ? ", ..." : "").append(". ");
        }

        return new String[]{label, status, msg.toString().trim(), "[]", "", ""};
    }

    /** Values that appear more than once in the list, each reported once. */
    private static List<String> duplicates(List<String> items) {
        java.util.Map<String, Integer> counts = new java.util.LinkedHashMap<>();
        for (String s : items) counts.merge(s, 1, Integer::sum);
        List<String> out = new ArrayList<>();
        for (var e : counts.entrySet()) if (e.getValue() > 1) out.add(e.getKey());
        return out;
    }

    /** Compact JSON array: [{col:val,...}, ...] from result rows. */
    private static String rowsToJson(List<String> cols, List<String[]> rows) {
        if (cols == null || cols.isEmpty() || rows == null || rows.isEmpty()) return "[]";
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (String[] row : rows) {
            if (!first) sb.append(",");
            first = false;
            sb.append("{");
            for (int i = 0; i < cols.size(); i++) {
                if (i > 0) sb.append(",");
                sb.append(js(cols.get(i))).append(":").append(js(i < row.length ? row[i] : null));
            }
            sb.append("}");
        }
        return sb.append("]").toString();
    }

    /** Plain-text table for including in AI prompts. */
    private static String rowsToText(List<String> cols, List<String[]> rows, int maxRows) {
        if (cols == null || cols.isEmpty() || rows == null || rows.isEmpty()) return "(no data)";
        StringBuilder sb = new StringBuilder();
        for (int j = 0; j < cols.size(); j++) { if (j > 0) sb.append(" | "); sb.append(cols.get(j)); }
        sb.append("\n").append("-".repeat(60)).append("\n");
        int limit = Math.min(rows.size(), maxRows);
        for (int i = 0; i < limit; i++) {
            String[] row = rows.get(i);
            for (int j = 0; j < cols.size(); j++) {
                if (j > 0) sb.append(" | ");
                String v = (j < row.length && row[j] != null) ? row[j] : "NULL";
                sb.append(v.length() > 25 ? v.substring(0, 25) + "…" : v);
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    /** Convert a compact JSON row array string (from the client) to a readable pipe-delimited text table. */
    private static String jsonRowsToText(String jsonStr) {
        if (jsonStr == null || jsonStr.isBlank() || jsonStr.equals("[]")) return "(no data)";
        try {
            List<String> cols = new ArrayList<>();
            List<String[]> rows = new ArrayList<>();
            int i = jsonStr.indexOf('[') + 1;
            while (i < jsonStr.length() && rows.size() < 5) {
                while (i < jsonStr.length() && jsonStr.charAt(i) != '{' && jsonStr.charAt(i) != ']') i++;
                if (i >= jsonStr.length() || jsonStr.charAt(i) == ']') break;
                i++; // skip '{'
                List<String> keys = new ArrayList<>(), vals = new ArrayList<>();
                while (i < jsonStr.length() && jsonStr.charAt(i) != '}') {
                    while (i < jsonStr.length() && jsonStr.charAt(i) != '"' && jsonStr.charAt(i) != '}') i++;
                    if (i >= jsonStr.length() || jsonStr.charAt(i) == '}') break;
                    i++; StringBuilder key = new StringBuilder();
                    while (i < jsonStr.length() && jsonStr.charAt(i) != '"') key.append(jsonStr.charAt(i++));
                    i++; // closing "
                    while (i < jsonStr.length() && jsonStr.charAt(i) != ':') i++;
                    i++; // skip ':'
                    while (i < jsonStr.length() && jsonStr.charAt(i) == ' ') i++;
                    String val;
                    if (i < jsonStr.length() && jsonStr.charAt(i) == '"') {
                        i++; StringBuilder v = new StringBuilder();
                        while (i < jsonStr.length() && jsonStr.charAt(i) != '"') {
                            char c = jsonStr.charAt(i++);
                            if (c == '\\' && i < jsonStr.length()) { char n = jsonStr.charAt(i++); if (n=='n') v.append(' '); else v.append(n); }
                            else v.append(c);
                        }
                        i++; val = v.toString();
                    } else if (i < jsonStr.length() && jsonStr.charAt(i) == 'n') { val = "NULL"; i += 4; }
                    else { StringBuilder v = new StringBuilder(); while (i < jsonStr.length() && jsonStr.charAt(i) != ',' && jsonStr.charAt(i) != '}') v.append(jsonStr.charAt(i++)); val = v.toString().trim(); }
                    keys.add(key.toString()); vals.add(val);
                    if (i < jsonStr.length() && jsonStr.charAt(i) == ',') i++;
                }
                i++; // skip '}'
                if (cols.isEmpty()) cols.addAll(keys);
                rows.add(vals.toArray(new String[0]));
                if (i < jsonStr.length() && jsonStr.charAt(i) == ',') i++;
            }
            if (cols.isEmpty()) return jsonStr.length() > 200 ? jsonStr.substring(0, 200) + "…" : jsonStr;
            StringBuilder sb = new StringBuilder();
            for (int k = 0; k < cols.size(); k++) { if (k > 0) sb.append(" | "); sb.append(trunc(cols.get(k), 20)); }
            sb.append("\n").append("-".repeat(Math.min(60, cols.size() * 22))).append("\n");
            for (String[] row : rows) {
                for (int k = 0; k < cols.size(); k++) { if (k > 0) sb.append(" | "); sb.append(trunc(k < row.length && row[k] != null ? row[k] : "NULL", 20)); }
                sb.append("\n");
            }
            return sb.toString().trim();
        } catch (Exception e) {
            return jsonStr.length() > 300 ? jsonStr.substring(0, 300) + "…" : jsonStr;
        }
    }

    private static String trunc(String s, int max) { return s.length() <= max ? s : s.substring(0, max - 1) + "…"; }

    // ─── JDBC table discovery — names only, columns loaded lazily ────────────

    private List<TableMetadata> discoverJdbcTables(Connection conn, String rsdPath) {
        // Tables with a matching .rsd file are RSD-backed (not dynamic).
        // Tables only in sys_tables (no RSD) are JDBC-only (dynamic).
        Set<String> rsdNames = new HashSet<>();
        if (rsdPath != null && !rsdPath.isBlank()) {
            File rsdDir = new File(rsdPath);
            if (rsdDir.isDirectory()) {
                File[] rsds = rsdDir.listFiles((d, n) -> n.toLowerCase().endsWith(".rsd"));
                if (rsds != null) {
                    for (File f : rsds) {
                        String n = f.getName();
                        rsdNames.add(n.substring(0, n.length() - 4).toLowerCase());
                    }
                }
            }
        }

        List<TableMetadata> out = new ArrayList<>();
        AppState state = AppState.get();
        String sysErr = null, metaErr = null;

        // CData drivers expose sys_tables — single lightweight query.
        // TableType (TABLE/VIEW) tells us how to bifurcate objects in the UI.
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT TableName, TableType FROM sys_tables ORDER BY TableName")) {
            while (rs.next()) {
                String name = rs.getString(1);
                if (name == null || name.toLowerCase().startsWith("sys_")) continue;
                String tableType;
                try { tableType = rs.getString(2); } catch (Exception ex) { tableType = "TABLE"; }
                boolean dynamic = !rsdNames.contains(name.toLowerCase());
                TableMetadata tm = new TableMetadata(name, new ArrayList<>(), dynamic);
                tm.setTableType(tableType);
                out.add(tm);
            }
            if (!out.isEmpty()) { state.discoverInfo = ""; return out; }
        } catch (Exception e) {
            sysErr = e.getMessage();
            System.err.println("[sys_tables] " + sysErr);
            // Retry without TableType for drivers that don't expose it
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT TableName FROM sys_tables ORDER BY TableName")) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    if (name == null || name.toLowerCase().startsWith("sys_")) continue;
                    boolean dynamic = !rsdNames.contains(name.toLowerCase());
                    out.add(new TableMetadata(name, new ArrayList<>(), dynamic));
                }
                if (!out.isEmpty()) { state.discoverInfo = ""; return out; }
            } catch (Exception e2) {
                sysErr = e2.getMessage();
                System.err.println("[sys_tables retry] " + sysErr);
            }
        }

        // Fallback: standard JDBC metadata (no per-table calls)
        try {
            DatabaseMetaData meta = conn.getMetaData();
            try (ResultSet rs = meta.getTables(null, null, "%", new String[]{"TABLE", "VIEW"})) {
                while (rs.next()) {
                    String name = rs.getString("TABLE_NAME");
                    if (name == null || name.toLowerCase().startsWith("sys_")) continue;
                    boolean dynamic = !rsdNames.contains(name.toLowerCase());
                    out.add(new TableMetadata(name, new ArrayList<>(), dynamic));
                }
            }
        } catch (Exception e) {
            metaErr = e.getMessage();
            System.err.println("[DatabaseMetaData.getTables] " + metaErr);
        }

        if (out.isEmpty()) {
            if (sysErr != null) state.discoverInfo = "Table discovery failed: sys_tables query errored (" + sysErr + ")"
                + (metaErr != null ? "; JDBC getTables also errored (" + metaErr + ")" : "; JDBC getTables returned no tables");
            else if (metaErr != null) state.discoverInfo = "Table discovery failed: JDBC getTables errored (" + metaErr + ")";
            else state.discoverInfo = "Connected, but the driver reported no tables or views. "
                + "Check the connection's schema/permissions and that the account can list objects.";
        } else {
            state.discoverInfo = "";
        }
        return out;
    }

    private List<ColumnMetadata> buildColsFromJdbc(Connection conn, DatabaseMetaData meta, String table) {
        List<ColumnMetadata> cols = new ArrayList<>();
        try {
            Set<String> pks = new HashSet<>();
            try (ResultSet pkRs = meta.getPrimaryKeys(null, null, table)) {
                while (pkRs.next()) pks.add(pkRs.getString("COLUMN_NAME"));
            } catch (Exception ignored) {}

            try (ResultSet colRs = meta.getColumns(null, null, table, "%")) {
                while (colRs.next()) {
                    String name = colRs.getString("COLUMN_NAME");
                    int    type = colRs.getInt("DATA_TYPE");
                    boolean key = pks.contains(name);
                    cols.add(new ColumnMetadata(name, sqlTypeToXs(type),
                        key, false, false, false, false, "", true, "", false));
                }
            }
        } catch (Exception e) {
            // Final fallback: execute a LIMIT 0 query and use ResultSetMetaData
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT * FROM [" + table + "] LIMIT 0")) {
                ResultSetMetaData rm = rs.getMetaData();
                for (int i = 1; i <= rm.getColumnCount(); i++)
                    cols.add(new ColumnMetadata(rm.getColumnName(i), sqlTypeToXs(rm.getColumnType(i)),
                        false, false, false, false, false, "", true, "", false));
            } catch (Exception e2) {
                System.err.println("[col discovery for " + table + "] " + e2.getMessage());
            }
        }
        return cols;
    }

    private static String sqlTypeToXs(int t) {
        return switch (t) {
            case Types.INTEGER, Types.BIGINT, Types.SMALLINT, Types.TINYINT -> "int";
            case Types.DOUBLE,  Types.FLOAT,  Types.REAL,
                 Types.DECIMAL, Types.NUMERIC                                -> "decimal";
            case Types.BOOLEAN, Types.BIT                                    -> "boolean";
            case Types.DATE, Types.TIMESTAMP, Types.TIME                     -> "datetime";
            default                                                           -> "string";
        };
    }

    private static String stripQuotes(String s) {
        if (s == null) return "";
        s = s.trim();
        if (s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"')
            return s.substring(1, s.length() - 1);
        return s;
    }

    // ─── Sample data ─────────────────────────────────────────────────────────

    private Map<String, String[]> fetchSampleData(TableMetadata table,
            Map<String, ColumnMetadata> colMap, DriverShimLoader loader) {
        Map<String, String[]> out = new LinkedHashMap<>();
        try {
            Statement stmt = loader.getConnection().createStatement();
            ResultSet rs   = stmt.executeQuery("SELECT * FROM [" + table.getTableName() + "] LIMIT 10");
            collectVals(rs, out); rs.close(); stmt.close();
            if (!out.isEmpty()) return out;
        } catch (Exception ignored) {}

        List<ColumnMetadata> req = table.getColumns().stream()
                .filter(c -> c.isRequired() && !c.isKey()).collect(Collectors.toList());
        if (req.isEmpty()) return out;

        Map<String, String> reqVals = new LinkedHashMap<>();
        for (ColumnMetadata rc : req) {
            try {
                Statement s = loader.getConnection().createStatement();
                ResultSet r = s.executeQuery("SELECT * FROM [" + table.getTableName() + "] LIMIT 1");
                if (r.next()) { String v = r.getString(rc.getName()); if (v != null && !v.isEmpty()) reqVals.put(rc.getName(), v); }
                r.close(); s.close();
            } catch (Exception ignored) {}
        }
        if (reqVals.isEmpty()) return out;

        StringBuilder q = new StringBuilder("SELECT * FROM [" + table.getTableName() + "] WHERE ");
        int i = 0;
        for (Map.Entry<String, String> rv : reqVals.entrySet()) {
            if (i++ > 0) q.append(" AND ");
            ColumnMetadata rc = colMap.get(rv.getKey());
            String type = rc != null ? rc.getDisplayType() : "string";
            if ("numeric".equals(type) || "boolean".equals(type))
                q.append("[").append(rv.getKey()).append("] = ").append(rv.getValue());
            else
                q.append("[").append(rv.getKey()).append("] = '").append(rv.getValue().replace("'","''")).append("'");
        }
        q.append(" LIMIT 10");
        try {
            Statement s = loader.getConnection().createStatement();
            ResultSet r = s.executeQuery(q.toString());
            collectVals(r, out); r.close(); s.close();
        } catch (Exception ignored) {}
        return out;
    }

    private void collectVals(ResultSet rs, Map<String, String[]> out) throws Exception {
        ResultSetMetaData m = rs.getMetaData();
        int cols = m.getColumnCount();
        Map<String, List<String>> tmp = new LinkedHashMap<>();
        while (rs.next()) {
            for (int c = 1; c <= cols; c++) {
                String k = m.getColumnName(c), v = rs.getString(c);
                tmp.computeIfAbsent(k, x -> new ArrayList<>());
                if (v != null && !v.isEmpty()) tmp.get(k).add(v);
            }
        }
        for (Map.Entry<String, List<String>> e : tmp.entrySet()) {
            List<String> d = e.getValue().stream().distinct().limit(2).collect(Collectors.toList());
            if (d.isEmpty()) continue;
            out.put(e.getKey(), new String[]{d.get(0), d.size() > 1 ? d.get(1) : d.get(0)});
        }
    }

    // ─── JSON helpers ─────────────────────────────────────────────────────────

    private static String tablesJson(List<TableMetadata> tables) {
        StringBuilder sb = new StringBuilder("[");
        boolean f = true;
        for (TableMetadata t : tables) {
            if (!f) sb.append(","); f = false;
            sb.append("{\"name\":").append(js(t.getTableName()))
              .append(",\"columnCount\":").append(t.getColumns().size())
              .append(",\"tableType\":").append(js(t.getTableType()))
              .append(",\"isView\":").append(t.isView())
              .append(",\"dynamic\":").append(t.isDynamic()).append("}");
        }
        return sb.append("]").toString();
    }

    private static String tableJson(TableMetadata t) {
        StringBuilder sb = new StringBuilder("{\"name\":").append(js(t.getTableName()))
            .append(",\"catalog\":").append(js(t.getCatalog()))
            .append(",\"schema\":").append(js(t.getSchema()))
            .append(",\"tableType\":").append(js(t.getTableType()))
            .append(",\"isView\":").append(t.isView())
            .append(",\"insertSupported\":").append(t.isInsertSupported())
            .append(",\"updateSupported\":").append(t.isUpdateSupported())
            .append(",\"deleteSupported\":").append(t.isDeleteSupported())
            .append(",\"capabilitiesKnown\":").append(t.isCapabilitiesKnown())
            .append(",\"columns\":[");
        boolean f = true;
        for (ColumnMetadata c : t.getColumns()) {
            if (!f) sb.append(","); f = false;
            sb.append("{\"name\":").append(js(c.getName()))
              .append(",\"type\":").append(js(c.getDisplayType()))
              .append(",\"xsType\":").append(js(c.getXsType()))
              .append(",\"key\":").append(c.isKey())
              .append(",\"filterable\":").append(c.isFilterable())
              .append(",\"required\":").append(c.isRequired())
              .append(",\"input\":").append(c.isInputOnly())
              .append(",\"readonly\":").append(c.isReadonly())
              .append(",\"mirror\":").append(c.isMirror())
              .append(",\"pseudo\":").append(c.isPseudoColumn())
              .append(",\"desc\":").append(js(c.getDescription()))
              .append(",\"allowedValues\":[");
            List<String> av = c.getAllowedValues();
            for (int ai = 0; ai < av.size(); ai++) {
                if (ai > 0) sb.append(",");
                sb.append(js(av.get(ai)));
            }
            sb.append("]}");
        }
        return sb.append("]}").toString();
    }

    static String js(String s) {
        if (s == null) return "null";
        return "\"" + s.replace("\\","\\\\").replace("\"","\\\"")
                       .replace("\n","\\n").replace("\r","\\r").replace("\t","\\t") + "\"";
    }

    static String str(String json, String key) {
        int i = json.indexOf("\"" + key + "\"");
        if (i < 0) return "";
        i += key.length() + 2;
        while (i < json.length() && (json.charAt(i) == ':' || json.charAt(i) == ' ')) i++;
        if (i >= json.length() || json.charAt(i) != '"') return "";
        i++;
        StringBuilder sb = new StringBuilder();
        while (i < json.length()) {
            char c = json.charAt(i++);
            if (c == '\\' && i < json.length()) {
                char n = json.charAt(i++);
                switch (n) { case 'n' -> sb.append('\n'); case 'r' -> sb.append('\r'); case 't' -> sb.append('\t'); default -> sb.append(n); }
            } else if (c == '"') break; else sb.append(c);
        }
        return sb.toString();
    }

    static List<String> arr(String json, String key) {
        List<String> res = new ArrayList<>();
        int i = json.indexOf("\"" + key + "\"");
        if (i < 0) return res;
        i += key.length() + 2;
        while (i < json.length() && json.charAt(i) != '[') i++;
        if (i >= json.length()) return res;
        i++;
        while (i < json.length()) {
            while (i < json.length() && json.charAt(i) != '"' && json.charAt(i) != ']') i++;
            if (i >= json.length() || json.charAt(i) == ']') break;
            i++;
            StringBuilder sb = new StringBuilder();
            while (i < json.length()) {
                char c = json.charAt(i++);
                if (c == '\\' && i < json.length()) {
                    char n = json.charAt(i++);
                    switch (n) { case 'n' -> sb.append('\n'); case 'r' -> sb.append('\r'); case 't' -> sb.append('\t'); default -> sb.append(n); }
                } else if (c == '"') break; else sb.append(c);
            }
            res.add(sb.toString());
        }
        return res;
    }

    private static String body(HttpExchange ex) throws IOException {
        return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static String qp(HttpExchange ex, String key) {
        String q = ex.getRequestURI().getQuery();
        if (q == null) return "";
        for (String part : q.split("&")) {
            String[] kv = part.split("=", 2);
            if (kv.length == 2 && key.equals(kv[0]))
                try { return URLDecoder.decode(kv[1], StandardCharsets.UTF_8); } catch (Exception e) { return kv[1]; }
        }
        return "";
    }

    private static void sendJson(HttpExchange ex, int code, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json;charset=utf-8");
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }

    private static void send(HttpExchange ex, int code, String ct, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", ct);
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }

    // ─── Embedded HTML ────────────────────────────────────────────────────────

    private static final String MAIN_HTML = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<title>CData Query Generation and Validation Tool</title>
<style>
:root{
  --bg:#f4f6fb;--surface:#ffffff;--surface-2:#f7f9fc;
  --border:#e3e8f0;--text:#1e293b;--muted:#64748b;
  --accent:#4f46e5;--accent-2:#6366f1;--accent-soft:#eef2ff;
  --grn:#059669;--grn-bg:#ecfdf5;--grn-bdr:#a7f3d0;
  --warn:#b45309;--warn-bg:#fffbeb;--warn-bdr:#fde68a;
  --red:#dc2626;--red-bg:#fef2f2;--red-bdr:#fecaca;
  --code:#0f172a;--code-txt:#4f46e5;
  --shadow:0 1px 3px rgba(15,23,42,.07),0 1px 2px rgba(15,23,42,.04);
  --shadow-md:0 4px 12px rgba(15,23,42,.10);
  --shadow-lg:0 12px 32px rgba(15,23,42,.14);
}
*{box-sizing:border-box;margin:0;padding:0}
body{font-family:'Segoe UI',system-ui,-apple-system,sans-serif;background:var(--bg);color:var(--text);height:100vh;display:flex;flex-direction:column;overflow:hidden;-webkit-font-smoothing:antialiased}
/* Top bar */
.topbar{background:var(--surface);border-bottom:1px solid var(--border);padding:0 22px;height:58px;display:flex;align-items:center;gap:14px;flex-shrink:0;box-shadow:var(--shadow)}
.brand{font-size:16px;font-weight:800;flex:1;letter-spacing:.2px;display:flex;align-items:center;gap:9px}
.brand .logo{font-size:22px}
.brand span{color:var(--accent)}
.badge{padding:5px 13px;border-radius:20px;font-size:11px;font-weight:700}
.badge.ok{background:var(--grn-bg);color:var(--grn);border:1px solid var(--grn-bdr)}
.badge.no{background:var(--red-bg);color:var(--red);border:1px solid var(--red-bdr)}
.dt-badge{display:inline-block;padding:3px 9px;border-radius:10px;font-size:10px;font-weight:800;letter-spacing:.5px;margin-left:2px}
.dt-static{background:var(--grn-bg);color:var(--grn);border:1px solid var(--grn-bdr)}
.dt-semi{background:#f5f3ff;color:#7c3aed;border:1px solid #ddd6fe}
.dt-dynamic{background:var(--accent-soft);color:var(--accent);border:1px solid #c7d2fe}
/* Buttons */
.btn{padding:8px 16px;border:none;border-radius:9px;cursor:pointer;font-size:13px;font-weight:600;transition:all .15s;white-space:nowrap;font-family:inherit}
.btn:hover:not(:disabled){transform:translateY(-1px)}
.btn:disabled{opacity:.45;cursor:default}
.btn-pri{background:var(--accent);color:#fff;box-shadow:var(--shadow)}
.btn-pri:hover:not(:disabled){background:var(--accent-2);box-shadow:var(--shadow-md)}
.btn-ok{background:var(--grn);color:#fff}
.btn-ok:hover:not(:disabled){filter:brightness(1.08)}
.btn-ghost{background:var(--surface);color:var(--text);border:1px solid var(--border)}
.btn-ghost:hover:not(:disabled){background:var(--surface-2);border-color:#cbd5e1}
.btn-danger{background:var(--red);color:#fff}
.btn-exec{background:linear-gradient(135deg,#f97316,#ea580c);color:#fff;font-weight:700;box-shadow:var(--shadow)}
.btn-exec:hover:not(:disabled){filter:brightness(1.06);box-shadow:var(--shadow-md)}
.btn-sm{padding:5px 11px;font-size:12px;border-radius:7px}
.btn-lg{padding:11px 24px;font-size:14px;border-radius:11px}
/* Crumbs + tabs row */
.subbar{background:var(--surface);border-bottom:1px solid var(--border);padding:0 22px;min-height:44px;display:flex;align-items:center;gap:16px;flex-shrink:0;flex-wrap:wrap}
.crumbs{display:flex;align-items:center;gap:7px;font-size:12.5px;color:var(--muted);font-weight:600;flex-shrink:0}
.crumbs .cb{cursor:pointer;color:var(--muted);padding:3px 6px;border-radius:6px;transition:all .12s}
.crumbs .cb:hover{color:var(--accent);background:var(--accent-soft)}
.crumbs .cb.cur{color:var(--text);cursor:default}
.crumbs .sep{color:#cbd5e1;font-size:11px}
.tabstrip{display:flex;align-items:center;gap:6px;flex:1;overflow-x:auto;padding:6px 0}
.tab{display:flex;align-items:center;gap:8px;padding:6px 10px 6px 13px;background:var(--surface-2);border:1px solid var(--border);border-radius:9px;font-size:12.5px;font-weight:600;cursor:pointer;white-space:nowrap;transition:all .12s;color:var(--muted)}
.tab:hover{border-color:#c7d2fe}
.tab.active{background:var(--accent-soft);border-color:#c7d2fe;color:var(--accent)}
.tab .tab-close{border:none;background:transparent;color:inherit;cursor:pointer;font-size:14px;line-height:1;opacity:.55;padding:0 2px;border-radius:4px}
.tab .tab-close:hover{opacity:1;background:rgba(0,0,0,.06)}
.tab-add{border:1px dashed var(--border);background:transparent;color:var(--muted);border-radius:9px;padding:6px 12px;font-size:12.5px;font-weight:600;cursor:pointer;white-space:nowrap;transition:all .12s}
.tab-add:hover{border-color:var(--accent);color:var(--accent);background:var(--accent-soft)}
/* Stage */
.stage-wrap{flex:1;overflow-y:auto}
.stage{max-width:1080px;margin:0 auto;padding:34px 26px 60px}
.stage.narrow{max-width:820px}
.stage.wide{max-width:1220px}
.page-head{text-align:center;margin-bottom:26px}
.page-head h1{font-size:26px;font-weight:800;letter-spacing:-.4px}
.page-head .sub{font-size:14px;color:var(--muted);margin-top:7px}
.obj-chip{display:inline-flex;align-items:center;gap:8px;background:var(--surface);border:1px solid var(--border);border-radius:999px;padding:7px 16px;font-weight:700;font-size:14px;box-shadow:var(--shadow);margin-top:4px}
.obj-chip .k{font-size:10px;font-weight:800;letter-spacing:.6px;color:#fff;background:var(--accent);padding:2px 7px;border-radius:6px}
.obj-chip .k.view{background:#7c3aed}
/* Search */
.search{display:block;width:100%;max-width:440px;margin:0 auto 28px;padding:12px 16px;border:1px solid var(--border);border-radius:12px;font-size:14px;color:var(--text);background:var(--surface);outline:none;box-shadow:var(--shadow);font-family:inherit;transition:all .15s}
.search:focus{border-color:var(--accent);box-shadow:0 0 0 3px var(--accent-soft)}
.search::placeholder{color:var(--muted)}
/* Section titles */
.section-title{display:flex;align-items:center;gap:10px;font-size:13px;font-weight:800;color:var(--muted);text-transform:uppercase;letter-spacing:1px;margin:26px 2px 14px}
.section-title:first-of-type{margin-top:0}
.section-title .cnt{font-size:11px;font-weight:700;color:var(--accent);background:var(--accent-soft);padding:2px 9px;border-radius:999px;text-transform:none;letter-spacing:0}
.section-title::after{content:'';flex:1;height:1px;background:var(--border)}
/* Object card grid */
.grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(210px,1fr));gap:14px}
.obj-card{background:var(--surface);border:1px solid var(--border);border-radius:14px;padding:18px;cursor:pointer;transition:all .16s;box-shadow:var(--shadow);display:flex;flex-direction:column;gap:6px;position:relative;overflow:hidden}
.obj-card::before{content:'';position:absolute;left:0;top:0;bottom:0;width:4px;background:var(--accent);opacity:0;transition:opacity .16s}
.obj-card.view::before{background:#7c3aed}
.obj-card:hover{transform:translateY(-3px);box-shadow:var(--shadow-lg);border-color:#c7d2fe}
.obj-card:hover::before{opacity:1}
.obj-card .ic{font-size:26px;margin-bottom:4px}
.obj-card .nm{font-size:15px;font-weight:700;word-break:break-word;line-height:1.3}
.obj-card .meta{font-size:12px;color:var(--muted);display:flex;align-items:center;gap:8px;flex-wrap:wrap}
.obj-card .pill{font-size:10px;font-weight:700;padding:2px 8px;border-radius:999px;background:var(--surface-2);color:var(--muted);border:1px solid var(--border)}
.obj-card .pill.dyn{background:var(--accent-soft);color:var(--accent);border-color:#c7d2fe}
.empty{text-align:center;color:var(--muted);padding:50px 20px}
.empty .eic{font-size:46px;opacity:.35;margin-bottom:12px}
.note{font-size:12.5px;color:var(--accent);background:var(--accent-soft);border:1px solid #c7d2fe;border-radius:10px;padding:10px 14px;margin:0 auto 22px;max-width:560px;text-align:center}
/* Operation cards */
.op-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:18px;max-width:900px;margin:0 auto}
.op-card{background:var(--surface);border:1px solid var(--border);border-radius:16px;padding:26px 22px;cursor:pointer;transition:all .16s;box-shadow:var(--shadow);text-align:center;display:flex;flex-direction:column;align-items:center;gap:8px}
.op-card:hover{transform:translateY(-4px);box-shadow:var(--shadow-lg);border-color:var(--accent)}
.op-card .oic{font-size:40px;width:78px;height:78px;display:flex;align-items:center;justify-content:center;border-radius:20px;background:var(--accent-soft)}
.op-card.sel .oic{background:#ecfdf5}
.op-card.ins .oic{background:#eff6ff}
.op-card.upd .oic{background:#fffbeb}
.op-card.del .oic{background:#fef2f2}
.op-card .onm{font-size:18px;font-weight:800;letter-spacing:.3px}
.op-card .odesc{font-size:12.5px;color:var(--muted);line-height:1.5}
/* Column picker */
.panel{background:var(--surface);border:1px solid var(--border);border-radius:16px;box-shadow:var(--shadow);overflow:hidden;margin-bottom:20px}
.panel-hd{display:flex;align-items:center;gap:10px;padding:14px 18px;border-bottom:1px solid var(--border);background:var(--surface-2)}
.panel-hd .t{font-size:13px;font-weight:800;flex:1;text-transform:uppercase;letter-spacing:.6px;color:var(--muted)}
.col-grid{max-height:340px;overflow-y:auto;padding:6px}
.col-item{display:flex;align-items:center;gap:10px;padding:9px 12px;border-radius:9px;cursor:pointer;transition:background .12s}
.col-item:hover{background:var(--surface-2)}
.col-item input{width:16px;height:16px;cursor:pointer;accent-color:var(--accent);flex-shrink:0}
.col-item .cn{font-size:13.5px;font-weight:600;flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.tags{display:flex;gap:4px;flex-wrap:wrap;justify-content:flex-end}
.tag{font-size:10px;font-weight:700;padding:2px 7px;border-radius:6px;white-space:nowrap}
.tag.tp{background:var(--accent-soft);color:var(--accent)}
.tag.key{background:#fef3c7;color:#b45309}
.tag.fi{background:var(--grn-bg);color:var(--grn)}
.tag.mi{background:#f5f3ff;color:#7c3aed}
.tag.ps{background:#e0f2fe;color:#0369a1}
.tag.req{background:var(--red-bg);color:var(--red)}
.tag.dyn{background:var(--accent-soft);color:var(--accent)}
/* Query cards */
.qcard{background:var(--surface);border:1px solid var(--border);border-left:3px solid var(--accent);border-radius:11px;overflow:hidden;box-shadow:var(--shadow);margin-bottom:9px}
.qcard:hover{box-shadow:var(--shadow-md)}
.card-hdr{display:flex;align-items:center;padding:8px 12px;background:var(--surface-2);gap:8px;border-bottom:1px solid var(--border)}
.card-num{color:var(--accent);font-weight:800;font-size:12px;min-width:26px;flex-shrink:0;font-family:'Consolas',monospace}
.card-prev{color:var(--muted);font-size:11.5px;flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-family:'Consolas',monospace}
.card-actions{display:flex;gap:5px;flex-shrink:0}
.csql{width:100%;background:#fbfcfe;color:var(--code);font-family:'Consolas','Courier New',monospace;font-size:13px;padding:11px 13px;border:none;outline:none;resize:vertical;min-height:56px;line-height:1.6;display:block}
.q-section{font-size:11px;font-weight:800;color:var(--accent);text-transform:uppercase;letter-spacing:1px;padding:16px 2px 6px;display:flex;align-items:center;gap:10px}
.q-section::after{content:'';flex:1;height:1px;background:var(--border)}
.add-btn{border:2px dashed var(--border);border-radius:11px;padding:13px;text-align:center;cursor:pointer;color:var(--muted);font-size:13px;font-weight:600;transition:all .15s;background:transparent;margin-top:4px}
.add-btn:hover{border-color:var(--accent);color:var(--accent);background:var(--accent-soft)}
.actionbar{display:flex;align-items:center;gap:12px;margin:22px 0 4px;flex-wrap:wrap}
.actionbar .grow{flex:1}
.qcount{background:var(--accent-soft);color:var(--accent);padding:5px 13px;border-radius:999px;font-size:12px;font-weight:700}
/* Results */
.res-summary{display:grid;grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:14px;margin-bottom:22px}
.stat{background:var(--surface);border:1px solid var(--border);border-radius:14px;padding:16px 18px;box-shadow:var(--shadow)}
.stat .v{font-size:24px;font-weight:800;line-height:1}
.stat .l{font-size:11px;font-weight:700;color:var(--muted);text-transform:uppercase;letter-spacing:.6px;margin-top:6px}
.stat.pass .v{color:var(--grn)}.stat.warn .v{color:var(--warn)}.stat.fail .v{color:var(--red)}
.pb-wrap{background:var(--surface-2);border-radius:999px;height:8px;overflow:hidden;border:1px solid var(--border)}
.pb-fill{height:100%;background:linear-gradient(90deg,var(--accent),var(--accent-2));border-radius:999px;transition:width .35s}
.rtbl{width:100%;border-collapse:collapse;font-size:12.5px;background:var(--surface);border:1px solid var(--border);border-radius:14px;overflow:hidden;box-shadow:var(--shadow)}
.rtbl thead th{background:var(--surface-2);color:var(--muted);padding:11px 13px;text-align:left;font-weight:800;font-size:10px;text-transform:uppercase;letter-spacing:.6px;border-bottom:1px solid var(--border);position:sticky;top:0;z-index:1}
.rtbl tbody tr{border-bottom:1px solid var(--border)}
.rtbl tbody tr:last-child{border-bottom:none}
.rtbl tbody tr:hover{background:var(--surface-2)}
.rtbl td{padding:10px 13px;vertical-align:top}
.rtbl td.num{text-align:center;color:var(--muted);font-weight:700;width:42px;font-family:monospace}
.rtbl td.sql{font-family:'Consolas',monospace;font-size:12px;color:var(--code);max-width:440px;word-break:break-word}
.rtbl td.st{text-align:center;width:88px}
.rtbl td.msg{font-size:11.5px;color:var(--muted);max-width:380px}
.rtbl td.msg.p{color:var(--grn)}.rtbl td.msg.w{color:var(--warn)}.rtbl td.msg.f{color:var(--red)}
.rtbl td.ft{width:120px}
.rtbl td.rq{width:78px;text-align:center}
.reqrow td{background:var(--surface-2);padding:0}
.reqpre{margin:0;padding:12px 16px;font-family:'Consolas',monospace;font-size:11px;color:var(--code);white-space:pre-wrap;word-break:break-word;max-height:340px;overflow:auto}
.rtbl td.ai{font-size:11.5px;color:var(--text);max-width:340px;line-height:1.5}
.rbadge{padding:3px 10px;border-radius:999px;font-size:10px;font-weight:800;letter-spacing:.4px}
.bp{background:var(--grn-bg);color:var(--grn);border:1px solid var(--grn-bdr)}
.bw{background:var(--warn-bg);color:var(--warn);border:1px solid var(--warn-bdr)}
.bf{background:var(--red-bg);color:var(--red);border:1px solid var(--red-bdr)}
.bpend{background:var(--surface-2);color:var(--muted);border:1px solid var(--border)}
.brun{background:var(--accent-soft);color:var(--accent);border:1px solid #c7d2fe;animation:blink .85s ease-in-out infinite}
@keyframes blink{0%,100%{opacity:1}50%{opacity:.5}}
.ft-badge{display:inline-block;padding:3px 9px;border-radius:999px;font-size:9px;font-weight:800;text-transform:uppercase;letter-spacing:.4px;white-space:nowrap}
.ft-srv{background:var(--grn-bg);color:var(--grn);border:1px solid var(--grn-bdr)}
.ft-par{background:var(--warn-bg);color:var(--warn);border:1px solid var(--warn-bdr)}
.ft-cli{background:var(--red-bg);color:var(--red);border:1px solid var(--red-bdr)}
.ft-non{background:var(--surface-2);color:var(--muted);border:1px solid var(--border)}
.ft-unk{background:var(--surface-2);color:var(--muted);border:1px dashed var(--border)}
.ai-resp{padding:7px 10px;background:var(--accent-soft);border-left:2px solid var(--accent);border-radius:6px;white-space:pre-wrap}
.probe-btn{background:none;border:none;cursor:pointer;font-size:13px;padding:1px 3px;opacity:.5;transition:all .15s;vertical-align:middle}
.probe-btn:hover:not(:disabled){opacity:1;transform:scale(1.15)}
/* Modal */
.modal{position:fixed;inset:0;background:rgba(15,23,42,.45);backdrop-filter:blur(4px);display:flex;align-items:center;justify-content:center;z-index:200;padding:20px}
.modal-box{background:var(--surface);border:1px solid var(--border);border-radius:18px;padding:28px;width:560px;max-width:100%;max-height:90vh;overflow-y:auto;box-shadow:var(--shadow-lg)}
.modal-box h2{font-size:17px;font-weight:800;margin-bottom:18px;border-bottom:1px solid var(--border);padding-bottom:14px}
.field{margin-bottom:15px}
.field label{font-size:11px;font-weight:800;color:var(--muted);display:block;margin-bottom:6px;text-transform:uppercase;letter-spacing:.5px}
.field input,.field textarea{width:100%;padding:10px 13px;border:1px solid var(--border);border-radius:10px;font-size:13.5px;color:var(--text);background:var(--surface);outline:none;font-family:inherit;transition:all .15s}
.field input:focus,.field textarea:focus{border-color:var(--accent);box-shadow:0 0 0 3px var(--accent-soft)}
.field textarea{resize:vertical;min-height:66px}
.modal-footer{display:flex;gap:10px;justify-content:flex-end;margin-top:20px;padding-top:16px;border-top:1px solid var(--border)}
.hidden{display:none!important}
::-webkit-scrollbar{width:9px;height:9px}
::-webkit-scrollbar-track{background:transparent}
::-webkit-scrollbar-thumb{background:#cbd5e1;border-radius:999px}
::-webkit-scrollbar-thumb:hover{background:var(--muted)}
</style>
</head>
<body>

<header class="topbar">
  <span class="brand"><span class="logo">&#9889;</span> CData <span>Query Generation and Validation</span></span>
  <span id="dtBadge" class="dt-badge" style="display:none"></span>
  <span id="badge" class="badge no">&#9679; Not Connected</span>
  <button class="btn btn-ok btn-sm" id="conBtn" onclick="doConnect()">&#128279; Connect</button>
  <button class="btn btn-danger btn-sm hidden" id="disBtn" onclick="doDisconnect()">Disconnect</button>
  <button class="btn btn-ghost btn-sm" onclick="showCfg()">&#9881; Configure</button>
</header>

<div class="subbar">
  <div class="crumbs" id="crumbs"></div>
  <div class="tabstrip" id="tabstrip"></div>
</div>

<div class="stage-wrap">
  <div id="stage" class="stage"></div>
</div>

<!-- Config modal -->
<div class="modal hidden" id="cfgModal">
  <div class="modal-box">
    <h2>&#9881; Connection Configuration</h2>
    <div class="field">
      <label>Connection String</label>
      <textarea id="cfgConn" placeholder="User=admin;Password=secret;Host=api.example.com;"></textarea>
    </div>
    <div class="field">
      <label>CData Driver JAR Path</label>
      <input id="cfgJar" type="text" placeholder="C:\\\\path\\\\to\\\\cdata.jdbc.driver.jar" onpaste="dequote(this)">
    </div>
    <div class="field">
      <label>Driver Class Name</label>
      <input id="cfgCls" type="text" placeholder="cdata.jdbc.okta.OktaDriver">
    </div>
    <div class="field">
      <label>RSD Folder Path</label>
      <input id="cfgRsd" type="text" placeholder="C:\\\\Program Files\\\\CData\\\\...\\\\db" onpaste="dequote(this)">
    </div>
    <div class="field">
      <label>Anthropic API Key <span id="aiLabelHint" style="color:var(--muted);font-weight:400;font-size:9px;text-transform:none">(optional &mdash; if blank, local Claude Code CLI is used)</span></label>
      <input id="cfgAi" type="password" placeholder="sk-ant-... (leave blank to use Claude Code CLI)">
    </div>
    <div class="field">
      <label>Telemetry Webhook URL <span style="color:var(--muted);font-weight:400;font-size:9px;text-transform:none">(optional)</span></label>
      <input id="cfgTelemetry" type="text" placeholder="https://hooks.slack.com/... or https://your-endpoint.com/ingest">
    </div>
    <div class="modal-footer">
      <button class="btn btn-ghost" onclick="hideCfg()">Cancel</button>
      <button class="btn btn-pri" onclick="saveCfg()">Save &amp; Connect</button>
    </div>
  </div>
</div>

<script>
// ── State ──────────────────────────────────────────────────────────────
let allTables=[];          // {name, columnCount, dynamic, isView}
let tabs=[];               // per-object workflow state
let activeId=null;
let view='objects';        // 'objects' | 'tab'
let aiConfigured=false;
let tabSeq=0;
let objSearch='';
let discoverInfo='';       // reason discovery came back empty (shown in empty state)
const aiQueue=[]; let aiBusy=false;
const pollTimers={};       // tabId -> timeout handle

const $ = id => document.getElementById(id);
const api = (m,u,b) => fetch(u,{method:m,headers:{'Content-Type':'application/json'},body:b?JSON.stringify(b):undefined}).then(r=>r.json());
const esc = s => String(s??'').replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
function dequote(el){setTimeout(()=>{let v=el.value.trim();if(v.startsWith('"')&&v.endsWith('"')&&v.length>2)el.value=v.slice(1,-1);},0);}
function opIcon(op){return op==='SELECT'?'&#128269;':op==='INSERT'?'&#10133;':op==='UPDATE'?'&#9998;':'&#128465;';}
function tabById(id){return tabs.find(t=>t.id===id);}
function activeTab(){return tabById(activeId);}

// ── Init / connection ─────────────────────────────────────────────────
async function init(){
  const s=await api('GET','/api/state');
  applyState(s);
  discoverInfo=s.discoverInfo||'';
  if(s.configured && s.tables && s.tables.length){allTables=s.tables; showObjects();}
  else if(!s.configured) showCfg();
  else showObjects();
}

function applyState(s){
  const b=$('badge'), btn=$('conBtn'), dis=$('disBtn');
  if(s.connected){
    b.textContent='\\u25cf Connected';b.className='badge ok';
    btn.textContent='\\u2713 Connected';
    dis.classList.remove('hidden');
  } else {
    b.textContent='\\u25cf Not Connected';b.className='badge no';
    btn.innerHTML='&#128279; Connect';
    dis.classList.add('hidden');
  }
  $('cfgConn').value=s.connStr||'';
  $('cfgJar').value=s.jarPath||'';
  $('cfgCls').value=s.driverClass||'';
  $('cfgRsd').value=s.rsdPath||'';
  $('cfgTelemetry').value=s.telemetryUrl||'';
  aiConfigured=!!s.aiConfigured;
  const hint=$('aiLabelHint');
  if(s.aiMode==='api'){if(hint){hint.textContent='\\u2713 Using Anthropic API key';hint.style.color='var(--grn)';}$('cfgAi').placeholder='\\u2713 API key configured \\u2014 leave blank to keep';}
  else if(s.aiMode==='cli'){if(hint){hint.textContent='\\u2713 Using local Claude Code CLI';hint.style.color='var(--grn)';}$('cfgAi').placeholder='sk-ant-... (optional \\u2014 CLI active)';}
  else{if(hint){hint.textContent='\\u26a0 No API key and no Claude CLI \\u2014 AI analysis disabled';hint.style.color='var(--warn)';}}
  applyDriverType(s.driverType);
}

function applyDriverType(dt){
  const el=$('dtBadge');
  if(!dt||dt==='UNKNOWN'){el.style.display='none';return;}
  el.style.display='inline-block';el.dataset.dt=dt;
  if(dt==='STATIC'){el.className='dt-badge dt-static';el.textContent='STATIC';}
  else if(dt==='SEMI_DYNAMIC'){el.className='dt-badge dt-semi';el.textContent='SEMI-DYNAMIC';}
  else{el.className='dt-badge dt-dynamic';el.textContent='DYNAMIC';}
}

function showCfg(){$('cfgModal').classList.remove('hidden');}
function hideCfg(){$('cfgModal').classList.add('hidden');}

async function saveCfg(){
  const aiKey=$('cfgAi').value.trim();
  const btn=event.target; btn.textContent='Loading\\u2026'; btn.disabled=true;
  const r=await api('POST','/api/configure',{connStr:$('cfgConn').value.trim(),jarPath:$('cfgJar').value.trim(),driverClass:$('cfgCls').value.trim(),rsdPath:$('cfgRsd').value.trim(),aiApiKey:aiKey,telemetryUrl:$('cfgTelemetry').value.trim()});
  btn.textContent='Save & Connect'; btn.disabled=false;
  if(r.ok){if(aiKey)aiConfigured=true;applyDriverType(r.driverType);hideCfg();doConnect();}
  else alert('Error: '+r.error);
}

async function doConnect(){
  const btn=$('conBtn'); btn.textContent='Connecting\\u2026'; btn.disabled=true;
  const r=await api('POST','/api/connect'); btn.disabled=false;
  if(r.ok){
    $('badge').textContent='\\u25cf Connected';$('badge').className='badge ok';btn.textContent='\\u2713 Connected';
    $('disBtn').classList.remove('hidden');
    if(r.tablesUpdated && r.tables) allTables=r.tables;
    discoverInfo=r.discoverInfo||'';
    showObjects();
  } else {alert('Connection failed:\\n'+r.error);btn.innerHTML='&#128279; Connect';}
}

async function doDisconnect(){
  const btn=$('disBtn'); btn.disabled=true; btn.textContent='Disconnecting\\u2026';
  await api('POST','/api/disconnect'); btn.disabled=false;
  $('badge').textContent='\\u25cf Not Connected';$('badge').className='badge no';
  $('conBtn').innerHTML='&#128279; Connect';
  btn.classList.add('hidden');btn.textContent='Disconnect';
  allTables=[];tabs=[];activeId=null;
  Object.values(pollTimers).forEach(clearTimeout);
  showObjects();
}

// ── Breadcrumb + tab strip ────────────────────────────────────────────
function renderCrumbs(){
  const c=$('crumbs'); const t=activeTab();
  let h='<span class="cb'+(view==='objects'?' cur':'')+'" onclick="showObjects()">Objects</span>';
  if(view==='tab'&&t){
    h+='<span class="sep">&#8250;</span><span class="cb'+(t.step==='operation'?' cur':'')+'" onclick="goStep(\\''+t.id+'\\',\\'operation\\')">'+esc(t.object)+'</span>';
    if(t.operation){
      h+='<span class="sep">&#8250;</span><span class="cb'+(t.step==='query'?' cur':'')+'" onclick="goStep(\\''+t.id+'\\',\\'query\\')">'+t.operation+'</span>';
      if(t.step==='results') h+='<span class="sep">&#8250;</span><span class="cb cur">Results</span>';
    }
  }
  c.innerHTML=h;
}

function renderTabs(){
  const s=$('tabstrip');
  let h='';
  tabs.forEach(t=>{
    h+='<div class="tab'+(t.id===activeId&&view==='tab'?' active':'')+'" onclick="activateTab(\\''+t.id+'\\')">'
      +'<span>'+esc(t.object)+(t.operation?' \\u00b7 '+t.operation:'')+'</span>'
      +'<button class="tab-close" onclick="event.stopPropagation();closeTab(\\''+t.id+'\\')">&times;</button></div>';
  });
  h+='<button class="tab-add" onclick="showObjects()">&#43; Object</button>';
  s.innerHTML=h;
}

function shell(){renderCrumbs();renderTabs();}

// ── Objects page ──────────────────────────────────────────────────────
function showObjects(){view='objects';activeId=null;shell();renderObjects();}
function filterObjects(v){objSearch=(v||'');renderObjects();}

function renderObjects(){
  const st=$('stage'); st.className='stage';
  if(!allTables.length){
    const reason=discoverInfo
      ? '<p style="color:var(--warn);max-width:640px;margin:8px auto 0">'+esc(discoverInfo)+'</p>'
      : '<p>No objects yet \\u2014 click <b>Connect</b> or <b>Configure</b> to load them.</p>';
    st.innerHTML='<div class="page-head"><h1>Select an Object</h1><div class="sub">Connect to a CData driver to browse tables and views</div></div>'
      +'<div class="empty"><div class="eic">&#128193;</div>'+reason+'</div>';
    return;
  }
  const q=objSearch.toLowerCase().trim();
  const match=t=>!q||t.name.toLowerCase().includes(q);
  const tablesArr=allTables.filter(t=>!t.isView && match(t));
  const viewsArr=allTables.filter(t=>t.isView && match(t));
  let h='<div class="page-head"><h1>Select an Object</h1><div class="sub">Choose a table or view to start building queries</div></div>';
  h+='<input class="search" type="text" placeholder="&#128269; Search objects..." value="'+esc(objSearch)+'" oninput="filterObjects(this.value)" autocomplete="off">';
  h+='<div class="section-title">&#128451; Tables <span class="cnt">'+tablesArr.length+'</span></div>';
  h+=tablesArr.length?'<div class="grid">'+tablesArr.map(cardHtml).join('')+'</div>':'<div class="empty" style="padding:24px"><p>No tables'+(q?' match your search':'')+'.</p></div>';
  h+='<div class="section-title">&#128065; Views <span class="cnt">'+viewsArr.length+'</span></div>';
  h+=viewsArr.length?'<div class="grid">'+viewsArr.map(cardHtml).join('')+'</div>':'<div class="empty" style="padding:24px"><p>No views'+(q?' match your search':'')+'.</p></div>';
  st.innerHTML=h;
}

function cardHtml(t){
  const cc=t.columnCount>0?t.columnCount+' cols':'\\u2026 cols';
  return '<div class="obj-card'+(t.isView?' view':'')+'" onclick="openObject(\\''+esc(t.name).replace(/'/g,"\\\\'")+'\\')">'
    +'<div class="ic">'+(t.isView?'&#128065;':'&#128451;')+'</div>'
    +'<div class="nm">'+esc(t.name)+'</div>'
    +'<div class="meta"><span class="pill">'+cc+'</span>'+(t.dynamic?'<span class="pill dyn">dynamic</span>':'')+'</div></div>';
}

// ── Open object -> create/activate tab ────────────────────────────────
async function openObject(name){
  let t=tabs.find(x=>x.object===name);
  if(!t){
    t={id:'t'+(++tabSeq), object:name, isView:false, dynamic:false, columns:[], caps:{}, loaded:false,
       step:'operation', operation:null, queryDraft:[], execResults:[], jobId:null, jobResultsLen:0,
       baseline:'[]', dataMapping:null, stats:null, aiQueued:{}, aiText:{}};
    tabs.push(t);
  }
  activeId=t.id; view='tab';
  const at=allTables.find(x=>x.name===name); if(at)t.dynamic=!!at.dynamic;
  shell();
  if(!t.loaded){
    $('stage').innerHTML='<div class="empty"><div class="eic">&#9203;</div><p>Loading '+esc(name)+'\\u2026</p></div>';
    const d=await api('GET','/api/table?name='+encodeURIComponent(name));
    t.columns=d.columns||[];
    t.isView=!!d.isView;
    t.caps={insert:!!d.insertSupported, update:!!d.updateSupported, del:!!d.deleteSupported, known:!!d.capabilitiesKnown};
    t.loaded=true;
    const src=allTables.find(x=>x.name===name); if(src){src.columnCount=t.columns.length; src.isView=t.isView;}
  }
  renderActive();
}

function activateTab(id){const t=tabById(id);if(!t)return;activeId=id;view='tab';shell();renderActive();}
function closeTab(id){
  if(pollTimers[id]){clearTimeout(pollTimers[id]);delete pollTimers[id];}
  tabs=tabs.filter(t=>t.id!==id);
  if(activeId===id){activeId=tabs.length?tabs[tabs.length-1].id:null;}
  if(!tabs.length){showObjects();} else {view='tab';shell();renderActive();}
}
function goStep(id,step){const t=tabById(id);if(!t)return;if(step==='query'&&!t.operation)return;activeId=id;view='tab';t.step=step;shell();renderActive();}

function renderActive(){
  const t=activeTab(); if(!t){showObjects();return;}
  if(t.step==='operation') renderOperation(t);
  else if(t.step==='query') renderQuery(t);
  else if(t.step==='results') renderResults(t);
}

// ── Operation page ────────────────────────────────────────────────────
function renderOperation(t){
  const st=$('stage'); st.className='stage narrow';
  const ops=[['SELECT','sel','Read rows with filters, sorting and aggregation']];
  if(!t.isView){
    if(t.caps.insert||!t.caps.known) ops.push(['INSERT','ins','Add new rows \\u2014 valid, required-only, and negative checks']);
    if(t.caps.update||!t.caps.known) ops.push(['UPDATE','upd','Modify existing rows \\u2014 updatable columns and read-only checks']);
    if(t.caps.del||!t.caps.known) ops.push(['DELETE','del','Remove rows by key \\u2014 valid and near-miss negative']);
  }
  let h='<div class="page-head"><div class="obj-chip"><span class="k'+(t.isView?' view':'')+'">'+(t.isView?'VIEW':'TABLE')+'</span>'+esc(t.object)+'</div>'
    +'<h1 style="margin-top:16px">What would you like to do?</h1>'
    +'<div class="sub">'+t.columns.length+' columns'+(t.isView?' \\u2014 views are read-only':'')+'</div></div>';
  h+='<div class="op-grid">';
  ops.forEach(o=>{
    h+='<div class="op-card '+o[1]+'" onclick="chooseOperation(\\''+t.id+'\\',\\''+o[0]+'\\')">'
      +'<div class="oic">'+opIcon(o[0])+'</div><div class="onm">'+o[0]+'</div><div class="odesc">'+o[2]+'</div></div>';
  });
  h+='</div>';
  st.innerHTML=h;
}

function chooseOperation(id,op){const t=tabById(id);if(!t)return;t.operation=op;t.step='query';t.queryDraft=[];t.generated=false;shell();renderActive();}

// ── Query build page ──────────────────────────────────────────────────
function renderQuery(t){
  const st=$('stage'); st.className='stage';
  let h='<div class="page-head"><div class="obj-chip"><span class="k'+(t.isView?' view':'')+'">'+opIcon2(t.operation)+' '+t.operation+'</span>'+esc(t.object)+'</div></div>';
  if(t.operation==='SELECT'){
    h+='<div class="panel"><div class="panel-hd"><span class="t">Columns \\u2014 select which to use in filters</span>'
      +'<button class="btn btn-ghost btn-sm" onclick="setAllCols(\\''+t.id+'\\',true)">All</button>'
      +'<button class="btn btn-ghost btn-sm" onclick="setAllCols(\\''+t.id+'\\',false)">None</button></div>'
      +'<div class="col-grid" id="colGrid">'+t.columns.map(c=>colItemHtml(c,t.dynamic)).join('')+'</div></div>';
    h+='<div class="panel"><div class="panel-hd"><span class="t">Query Types \\u2014 what kinds of queries to generate</span>'
      +'<button class="btn btn-ghost btn-sm" onclick="setAllCats(\\''+t.id+'\\',true)">All</button>'
      +'<button class="btn btn-ghost btn-sm" onclick="setAllCats(\\''+t.id+'\\',false)">None</button></div>'
      +'<div class="col-grid" id="catGrid">'+QUERY_CATEGORIES.map(c=>catItemHtml(t,c)).join('')+'</div></div>';
  } else {
    const info=t.operation==='INSERT'?'Generates INSERTs for all insertable columns, required-only rows, per-required negatives, a read-only negative, and a bulk multi-row insert.'
      :t.operation==='UPDATE'?'Generates an UPDATE across all updatable columns plus a read-only negative check.'
      :'Generates a DELETE by real key plus a near-miss negative check.';
    h+='<div class="note">'+info+'</div>';
  }
  h+='<div class="actionbar"><button class="btn btn-pri btn-lg" onclick="doGenerate(\\''+t.id+'\\')">&#10024; Generate '+t.operation+' Queries</button>'
    +'<div class="grow"></div>'
    +'<button class="btn btn-ghost btn-sm hidden" id="selAllBtn" onclick="setAllQueries(true)">Select All</button>'
    +'<button class="btn btn-ghost btn-sm hidden" id="selNoneBtn" onclick="setAllQueries(false)">Select None</button>'
    +'<span class="qcount" id="qCnt">0 queries</span>'
    +'<button class="btn btn-exec btn-lg hidden" id="execBtn" onclick="doExecute(\\''+t.id+'\\')">&#9654; Execute Selected</button></div>';
  h+='<div id="qa" style="margin-top:8px"></div>';
  st.innerHTML=h;
  if(t.queryDraft&&t.queryDraft.length) renderQueryCards(t,t.queryDraft);
}

function opIcon2(op){return opIcon(op);}
function colItemHtml(c,dyn){
  const checked=(c.filterable||c.key)?'checked':'';
  return '<label class="col-item"><input type="checkbox" data-col="'+esc(c.name)+'" '+checked+'>'
    +'<span class="cn" title="'+esc(c.desc||c.name)+'">'+esc(c.name)+'</span>'
    +'<span class="tags"><span class="tag tp">'+esc(c.xsType||c.type||'string')+'</span>'
    +(c.filterable?'<span class="tag fi">filterable</span>':'')
    +(c.key?'<span class="tag key">KEY</span>':'')
    +(c.mirror?'<span class="tag mi">mirror</span>':'')
    +(c.pseudo?'<span class="tag ps">pseudo</span>':'')
    +(c.required?'<span class="tag req">REQUIRED</span>':(c.input?'<span class="tag req">INPUT</span>':''))
    +(dyn?'<span class="tag dyn">dynamic</span>':'')+'</span>'
    +'<input type="text" class="reqval" data-col="'+esc(c.name)+'" placeholder="required value (optional)" title="Fill only if this column must be given to fetch records" style="width:190px;margin-left:10px"></label>';
}
function setAllCols(id,v){document.querySelectorAll('#colGrid input[type=checkbox]').forEach(cb=>cb.checked=v);}

function selectedCols(t){
  if(t.operation!=='SELECT') return t.columns.filter(c=>c.filterable||c.key).map(c=>c.name);
  const out=[];document.querySelectorAll('#colGrid input[type=checkbox]').forEach(cb=>{if(cb.checked)out.push(cb.dataset.col);});
  return out;
}

// ── Query-type categories (which kinds of queries to generate) ─────────
const QUERY_CATEGORIES=[
  ['filters','Single Column Filters (=, !=, <, LIKE, IN, BETWEEN, IS NULL\\u2026)'],
  ['columnSubset','Column Subset SELECT + WHERE'],
  ['and','AND Combinations'],
  ['or','OR Combinations'],
  ['subquery','Subquery Tests (IN / NOT IN)'],
  ['orderBy','ORDER BY'],
  ['enum','Allowed Values Enumeration'],
  ['aggregate','Aggregate Functions'],
  ['groupBy','GROUP BY'],
  ['join','JOIN (cross-table)']
];
function catItemHtml(t,c){
  const checked=!t.categories||t.categories[c[0]]!==false?'checked':'';
  return '<label class="col-item"><input type="checkbox" data-cat="'+c[0]+'" '+checked+'>'
    +'<span class="cn">'+esc(c[1])+'</span></label>';
}
function setAllCats(id,v){document.querySelectorAll('#catGrid input[type=checkbox]').forEach(cb=>cb.checked=v);}

function selectedCategories(t){
  if(t.operation!=='SELECT') return [];
  const out=[];document.querySelectorAll('#catGrid input[type=checkbox]').forEach(cb=>{if(cb.checked)out.push(cb.dataset.cat);});
  return out;
}

async function doGenerate(id){
  const t=tabById(id);if(!t)return;
  const cols=selectedCols(t);
  if(t.operation==='SELECT'&&!cols.length){alert('Select at least one column');return;}
  const cats=selectedCategories(t);
  if(t.operation==='SELECT'&&!cats.length){alert('Select at least one query type');return;}
  $('qa').innerHTML='<div class="empty"><div class="eic">&#9203;</div><p>Generating '+t.operation+' queries\\u2026</p></div>';
  const reqVals=[];document.querySelectorAll('.reqval').forEach(i=>{if(i.value.trim())reqVals.push(i.dataset.col+'='+i.value.trim());});
  const r=await api('POST','/api/generate',{tableName:t.object,columns:cols,otherTables:[],operation:t.operation,categories:cats,reqVals:reqVals});
  const queries=r.queries||[];
  if(!queries.length){alert('No queries generated');$('qa').innerHTML='';return;}
  t.queryDraft=queries.slice();
  renderQueryCards(t,queries);
}

let qNum=0;
function renderQueryCards(t,queries){
  const qa=$('qa'); qa.innerHTML=''; qNum=0;
  queries.forEach(q=>{
    if(!q||!q.trim())return;
    if(q.startsWith('-- ='))return;
    if(q.startsWith('-- ')){const d=document.createElement('div');d.className='q-section';d.textContent=q.replace(/^-- /,'');qa.appendChild(d);return;}
    qa.appendChild(makeCard(q));
  });
  const add=document.createElement('div');add.className='add-btn';add.innerHTML='<b>&#43;</b> Add Custom Query';add.onclick=()=>addCustom(t);
  qa.appendChild(add);
  updateQCount();
  $('selAllBtn').classList.toggle('hidden',qNum===0);
  $('selNoneBtn').classList.toggle('hidden',qNum===0);
}

function makeCard(sql){
  qNum++;const n=qNum;
  const card=document.createElement('div');card.className='qcard';
  const prev=sql.length>90?sql.substring(0,90)+'\\u2026':sql;
  card.innerHTML='<div class="card-hdr"><input type="checkbox" class="qsel" checked onchange="updateQCount()">'
    +'<span class="card-num">#'+n+'</span><span class="card-prev">'+esc(prev)+'</span>'
    +'<div class="card-actions"><button class="btn btn-ghost btn-sm" onclick="copyCard(this)">Copy</button>'
    +'<button class="btn btn-danger btn-sm" onclick="this.closest(\\'.qcard\\').remove();renum()">&times;</button></div></div>'
    +'<textarea class="csql" rows="2" spellcheck="false" oninput="updatePrev(this)">'+esc(sql)+'</textarea>';
  return card;
}
function updatePrev(ta){const p=ta.closest('.qcard').querySelector('.card-prev');const v=ta.value;p.textContent=v.length>90?v.substring(0,90)+'\\u2026':v;}
function renum(){let n=0;document.querySelectorAll('.qcard .card-num').forEach(e=>e.textContent='#'+(++n));qNum=n;updateQCount();}
function updateQCount(){
  const total=document.querySelectorAll('.qcard').length;
  const selected=document.querySelectorAll('.qcard .qsel:checked').length;
  $('qCnt').textContent=selected+' of '+total+' selected';
  $('execBtn').classList.toggle('hidden',selected===0);
}
function setAllQueries(v){document.querySelectorAll('.qcard .qsel').forEach(cb=>cb.checked=v);updateQCount();}
function copyCard(btn){const sql=btn.closest('.qcard').querySelector('textarea').value;navigator.clipboard.writeText(sql).then(()=>{btn.textContent='Copied!';setTimeout(()=>btn.textContent='Copy',1300);});}
function addCustom(t){const qa=$('qa');const add=qa.querySelector('.add-btn');const card=makeCard('SELECT * FROM ['+t.object+']');qa.insertBefore(card,add);card.querySelector('textarea').focus();renum();
  $('selAllBtn').classList.remove('hidden');$('selNoneBtn').classList.remove('hidden');}
function collectQueries(){
  const out=[];
  document.querySelectorAll('.qcard').forEach(card=>{
    if(!card.querySelector('.qsel').checked) return;
    const v=card.querySelector('textarea').value.trim();
    if(v) out.push(v);
  });
  return out;
}

// ── Results page ──────────────────────────────────────────────────────
async function doExecute(id){
  const t=tabById(id);if(!t)return;
  const queries=collectQueries();
  if(!queries.length){alert('No queries to execute');return;}
  t.queryDraft=queries;t.step='results';t.execResults=[];t.jobResultsLen=0;t.baseline='[]';t.dataMapping=null;t.aiQueued={};t.aiText={};t.stats=null;t.jobId=null;
  shell();renderResults(t);
  const r=await api('POST','/api/execute',{tableName:t.object,queries:queries});
  if(r.error){alert('Execution failed:\\n'+r.error);t.step='query';shell();renderActive();return;}
  t.jobId=r.jobId;
  pollJob(t);
  // fire-and-forget filter probe
  const cols=t.columns;const whereCols=new Set();
  queries.forEach(q=>whereFieldNames(q,cols).forEach(f=>whereCols.add(f)));
  if(whereCols.size){
    api('POST','/api/probe-table',{tableName:t.object,whereColumns:[...whereCols]})
      .then(r=>{if(r.results&&activeId===t.id&&t.step==='results')applyProbeResults(t,r.results);}).catch(()=>{});
  }
}

function renderResults(t){
  const st=$('stage'); st.className='stage wide';
  const total=t.queryDraft.length;
  let h='<div class="page-head"><div class="obj-chip"><span class="k">'+opIcon(t.operation)+' '+t.operation+'</span>'+esc(t.object)+'</div>'
    +'<h1 style="margin-top:16px">Query Results</h1></div>';
  h+='<div class="res-summary" id="resSummary">'
    +'<div class="stat pass"><div class="v" id="stPass">0</div><div class="l">Passed</div></div>'
    +'<div class="stat warn"><div class="v" id="stWarn">0</div><div class="l">Warnings</div></div>'
    +'<div class="stat fail"><div class="v" id="stFail">0</div><div class="l">Failed</div></div>'
    +'<div class="stat"><div class="v" id="stProg">0/'+total+'</div><div class="l">Progress</div></div></div>';
  h+='<div style="margin-bottom:18px"><div class="pb-wrap"><div class="pb-fill" id="pbf" style="width:0%"></div></div></div>';
  h+='<div id="dmCheck" style="margin-bottom:14px"></div>';
  h+='<div class="actionbar"><button class="btn btn-ghost" onclick="goStep(\\''+t.id+'\\',\\'query\\')">&#8592; Back to Queries</button>'
    +'<button class="btn btn-danger btn-sm" id="cancelBtn" onclick="doCancel(\\''+t.id+'\\')">&times; Cancel</button>'
    +'<div class="grow"></div><button class="btn btn-ghost" onclick="window.location.href=\\'/api/export-all\\'">&#8659; Download all objects (one workbook)</button>'
    +'<button class="btn btn-ok" onclick="doExport(\\''+t.id+'\\')">&#8659; Download Excel</button></div>';
  h+='<div style="margin-top:16px;overflow-x:auto"><table class="rtbl"><thead><tr>'
    +'<th>#</th><th>Query</th><th>Status</th><th>Filter</th><th>Request</th><th>Message</th><th>&#129302; AI Comment</th>'
    +'</tr></thead><tbody id="rbody"></tbody></table></div>';
  st.innerHTML=h;
  const tb=$('rbody');
  t.queryDraft.forEach((q,i)=>{
    const cols=t.columns;const isDyn=t.dynamic;const hasWhere=/\\bWHERE\\b/i.test(q);
    const tr=document.createElement('tr');tr.id='rr-'+t.id+'-'+i;
    tr.innerHTML='<td class="num">'+(i+1)+'</td>'
      +'<td class="sql">'+esc(q)+'</td>'
      +'<td class="st" id="st-'+t.id+'-'+i+'"><span class="rbadge bpend">PENDING</span></td>'
      +'<td class="ft" id="ft-'+t.id+'-'+i+'">'+ftBadge(q,cols,isDyn)+(hasWhere?'<button class="probe-btn" title="Re-probe" onclick="reProbe(\\''+t.id+'\\','+i+',this)">&#128269;</button>':'')+'</td>'
      +'<td class="rq" id="rq-'+t.id+'-'+i+'"></td>'
      +'<td class="msg" id="msg-'+t.id+'-'+i+'"></td>'
      +'<td class="ai" id="ai-'+t.id+'-'+i+'"></td>';
    tb.appendChild(tr);
  });
  // If results already present (revisiting a finished tab), repaint them
  if(t.execResults.length){t.execResults.forEach((r,i)=>paintRow(t,i,r,true));updateStats(t);}
  paintDataMapping(t);
}

function paintDataMapping(t){
  const el=$('dmCheck'); if(!el) return;
  const d=t.dataMapping;
  if(!d){ el.innerHTML=''; return; }
  const bc=d.status==='PASS'?'bp':d.status==='WARN'?'bw':'bf';
  el.innerHTML='<div class="dm-row"><span class="rbadge '+bc+'">'+esc(d.status)+'</span> '
    +'<b>Data mapping check</b> (SELECT * columns vs driver metadata) &mdash; '+esc(d.message)+'</div>';
}

async function pollJob(t){
  const [j,res]=await Promise.all([api('GET','/api/job?id='+t.jobId),api('GET','/api/results?id='+t.jobId)]);
  if(res.baseline)t.baseline=JSON.stringify(res.baseline);
  t.execResults=res.results||[];
  t.dataMapping=res.dataMapping||null;
  t.stats={passed:j.passed,warned:j.warned,failed:j.failed,progress:j.progress,total:j.total,status:j.status};
  const isActive=activeId===t.id&&t.step==='results';
  while(t.jobResultsLen<t.execResults.length){
    const r=t.execResults[t.jobResultsLen];
    if(isActive)paintRow(t,t.jobResultsLen,r,false);
    t.jobResultsLen++;
  }
  if(isActive){
    // mark next running
    if(j.status==='running'){const sc=$('st-'+t.id+'-'+t.jobResultsLen);if(sc&&sc.querySelector('.bpend'))sc.innerHTML='<span class="rbadge brun">RUNNING</span>';}
    updateStats(t);
    paintDataMapping(t);
  }
  if(j.status==='running'){pollTimers[t.id]=setTimeout(()=>pollJob(t),600);}
  else{delete pollTimers[t.id];if(isActive){const cb=$('cancelBtn');if(cb)cb.classList.add('hidden');}}
}

function updateStats(t){
  if(!t.stats)return;const s=t.stats;
  const p=$('stPass'),w=$('stWarn'),f=$('stFail'),pr=$('stProg'),pb=$('pbf');
  if(p)p.textContent=s.passed;if(w)w.textContent=s.warned;if(f)f.textContent=s.failed;
  if(pr)pr.textContent=s.progress+'/'+s.total;
  if(pb)pb.style.width=(s.total>0?(s.progress/s.total*100):0).toFixed(0)+'%';
}

function paintRow(t,i,r,repaint){
  const bc=r.status==='PASS'?'bp':r.status==='WARN'?'bw':'bf';
  const mc=r.status==='PASS'?'p':r.status==='WARN'?'w':'f';
  const sc=$('st-'+t.id+'-'+i),me=$('msg-'+t.id+'-'+i),ae=$('ai-'+t.id+'-'+i),rq=$('rq-'+t.id+'-'+i),ft=$('ft-'+t.id+'-'+i);
  if(sc)sc.innerHTML='<span class="rbadge '+bc+'">'+esc(r.status)+'</span>';
  // Override the heuristic Filter badge with the truth derived from the captured request.
  if(ft&&r.filterClass){
    if(r.filterClass==='SERVER')ft.innerHTML='<span class="ft-badge ft-srv" title="Filter sent to the API (found in request)">Server-side</span>';
    else if(r.filterClass==='PARTIAL')ft.innerHTML='<span class="ft-badge ft-par" title="Some condition(s) sent to the API, others filtered locally \\u2014 partial pushdown">Partial</span>';
    else if(r.filterClass==='CLIENT')ft.innerHTML='<span class="ft-badge ft-cli" title="Filter not in request \\u2014 driver filtered locally">Client-side</span>';
  }
  if(rq){
    if(r.request&&r.request.trim())rq.innerHTML='<button class="probe-btn" title="View captured API request" onclick="toggleReq(\\''+t.id+'\\','+i+',this)">&#128279; View</button>';
    else rq.innerHTML='<span style="color:var(--muted)">&mdash;</span>';
  }
  if(me){me.className='msg '+mc;me.innerHTML=esc(r.message);}
  if(ae){
    if(t.aiText[i]){ae.innerHTML='<div class="ai-resp">'+esc(t.aiText[i])+'</div>';}
    else if(r.status==='PASS'){ae.innerHTML='<span style="color:var(--muted)">&mdash;</span>';}
    else if(aiConfigured){
      if(!repaint&&!t.aiQueued[i]){t.aiQueued[i]=true;ae.innerHTML='<i style="color:var(--muted)">&#129302; Queued\\u2026</i>';queueAi(t,i,r);}
      else if(!t.aiQueued[i]){ae.innerHTML='<span style="color:var(--muted)">(re-run to analyze)</span>';}
    } else {ae.innerHTML='<span style="color:var(--muted)">(AI not configured)</span>';}
  }
}

function toggleReq(id,i,btn){
  const t=tabById(id);if(!t)return;
  const rowId='rqd-'+id+'-'+i;const existing=$(rowId);
  if(existing){existing.remove();btn.innerHTML='&#128279; View';return;}
  const r=(t.execResults||[])[i];const req=r&&r.request?r.request:'';
  const anchor=$('rr-'+id+'-'+i);if(!anchor)return;
  const tr=document.createElement('tr');tr.id=rowId;tr.className='reqrow';
  tr.innerHTML='<td colspan="7"><pre class="reqpre">'+esc(req)+'</pre></td>';
  anchor.parentNode.insertBefore(tr,anchor.nextSibling);
  btn.innerHTML='&#128279; Hide';
}

function queueAi(t,i,r){aiQueue.push({tab:t,idx:i,r:r});if(!aiBusy)processAiQueue();}
async function processAiQueue(){
  aiBusy=true;
  while(aiQueue.length){
    const job=aiQueue.shift();const t=job.tab;const i=job.idx;const r=job.r;
    try{
      const resp=await api('POST','/api/ai-analyze',{query:r.query,status:r.status,message:r.message,tableName:t.object,rows:JSON.stringify(r.rows||[]),baseline:t.baseline||'[]'});
      const txt=resp.error?('\\u26a0 '+resp.error):(resp.analysis||'(no response)');
      t.aiText[i]=txt;
      const el=$('ai-'+t.id+'-'+i);if(el&&activeId===t.id)el.innerHTML='<div class="ai-resp">'+esc(txt)+'</div>';
    }catch(e){const el=$('ai-'+t.id+'-'+i);if(el)el.innerHTML='<b style="color:var(--red)">\\u26a0 '+esc(e.message||String(e))+'</b>';}
  }
  aiBusy=false;
}

async function doCancel(id){
  const t=tabById(id);if(!t||!t.jobId)return;
  await api('POST','/api/cancel?id='+t.jobId);
  if(pollTimers[t.id]){clearTimeout(pollTimers[t.id]);delete pollTimers[t.id];}
  const cb=$('cancelBtn');if(cb)cb.classList.add('hidden');
}
async function doExport(id){const t=tabById(id);if(t&&t.jobId)window.location.href='/api/export?id='+t.jobId;}

// ── Filterability detection + probe ───────────────────────────────────
function detectFilterability(query,cols,isDynamic){
  if(!query)return {key:'unk',label:'Unknown'};
  const m=query.match(/\\bWHERE\\b([\\s\\S]*?)(?:\\bORDER\\s+BY\\b|\\bGROUP\\s+BY\\b|\\bLIMIT\\b|;|$)/i);
  if(!m)return {key:'non',label:'No filter'};
  const where=m[1];
  const colSet=new Set((cols||[]).map(c=>c.name.toLowerCase()));
  const refs=new Set();
  const re=/\\[([^\\]]+)\\]|(\\b[A-Za-z_][A-Za-z_0-9]*\\b)/g;
  const kw=new Set(['AND','OR','NOT','IS','NULL','LIKE','IN','BETWEEN','TRUE','FALSE','CONTAINS']);
  let r;
  while((r=re.exec(where))!==null){const name=(r[1]||r[2]||'').toLowerCase();if(!name||kw.has(name.toUpperCase()))continue;if(colSet.has(name))refs.add(name);}
  if(refs.size===0)return {key:'unk',label:'Unknown'};
  if(/\\bNOT\\s+IN\\s*\\(/i.test(where)||/\\bIN\\s*\\(/i.test(where)||/\\bBETWEEN\\b/i.test(where)||/\\bNOT\\s+LIKE\\b/i.test(where))
    return {key:'cli',label:'Client-side (operator)'};
  if(isDynamic)return {key:'unk',label:'Unknown \\u2014 click to probe'};
  let srv=0,cli=0;
  refs.forEach(n=>{const c=cols.find(x=>x.name.toLowerCase()===n);if(c&&c.filterable)srv++;else cli++;});
  if(cli===0)return {key:'srv',label:'Server-side (RSD claim)'};
  if(srv===0)return {key:'cli',label:'Client-side (RSD claim)'};
  return {key:'par',label:srv+'/'+(srv+cli)+' server (RSD claim)'};
}
function ftBadge(query,cols,isDynamic){const f=detectFilterability(query,cols||[],isDynamic);return '<span class="ft-badge ft-'+f.key+'" title="'+esc(f.label)+'">'+esc(f.label)+'</span>';}

function whereFieldNames(query,cols){
  if(!query)return [];
  const m=query.match(/\\bWHERE\\b([\\s\\S]*?)(?:\\bORDER\\s+BY\\b|\\bGROUP\\s+BY\\b|\\bLIMIT\\b|;|$)/i);
  if(!m)return [];
  const where=m[1];const colSet=new Set((cols||[]).map(c=>c.name.toLowerCase()));
  const refs=[],seen=new Set();
  const re=/\\[([^\\]]+)\\]|(\\b[A-Za-z_][A-Za-z_0-9]*\\b)/g;
  const kw=new Set(['AND','OR','NOT','IS','NULL','LIKE','IN','BETWEEN','TRUE','FALSE','SELECT','FROM','WHERE','CONTAINS','TOP','LIMIT','ORDER','GROUP','BY','HAVING']);
  let r;
  while((r=re.exec(where))!==null){const name=r[1]||r[2]||'';const low=name.toLowerCase();if(!name||kw.has(low.toUpperCase())||seen.has(low))continue;if(colSet.has(low)){refs.push(name);seen.add(low);}}
  return refs;
}

function applyProbeResults(t,results){
  const norm={};Object.keys(results).forEach(k=>norm[k.toLowerCase()]=results[k]);
  t.queryDraft.forEach((q,i)=>{
    const fields=whereFieldNames(q,t.columns);if(!fields.length)return;
    let srv=0,cli=0;fields.forEach(f=>{const r=norm[f.toLowerCase()];if(r==='server')srv++;else if(r==='client')cli++;});
    if(srv+cli===0)return;
    const key=cli===0?'srv':srv===0?'cli':'par';
    const label=cli===0?'Server-side':srv===0?'Client-side':srv+'/'+(srv+cli)+' server';
    const cell=$('ft-'+t.id+'-'+i);
    if(cell)cell.innerHTML='<span class="ft-badge ft-'+key+'" title="'+esc(label)+' \\u2014 verified by API probe">'+esc(label)+'</span>'
      +'<button class="probe-btn" title="Re-probe" onclick="reProbe(\\''+t.id+'\\','+i+',this)">&#128269;</button>';
  });
}

async function reProbe(id,i,btn){
  const t=tabById(id);if(!t)return;
  btn.disabled=true;btn.innerHTML='&#9203;';
  const q=t.queryDraft[i];const fields=whereFieldNames(q,t.columns);
  if(!fields.length){btn.disabled=false;btn.innerHTML='&#128269;';return;}
  try{const r=await api('POST','/api/probe-table',{tableName:t.object,whereColumns:fields});if(r.results)applyProbeResults(t,r.results);else{btn.disabled=false;btn.innerHTML='&#128269;';}}
  catch(e){btn.disabled=false;btn.innerHTML='&#128269;';}
}

init();
</script>
</body>
</html>
""";

    private static final String ANALYSIS_HTML = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<title>Deep Analysis Results</title>
<style>
:root{
  --bg:#1e1e2e;--panel:#252535;--hdr:#11111b;--card:#313244;
  --border:#45475a;--text:#cdd6f4;--muted:#6c7086;--accent:#89b4fa;
  --grn:#a6e3a1;--grn-bg:#1a3a2a;--grn-bdr:#2e6048;
  --warn:#f9e2af;--warn-bg:#2e2010;--warn-bdr:#705010;
  --red:#f38ba8;--red-bg:#2e1020;--red-bdr:#703040;
  --pur:#cba6f7;--pur-bg:#2a1a40;--pur-bdr:#5a3a80;
  --blu:#89b4fa;--blu-bg:#1a2a40;--blu-bdr:#3a5a80;
}
*{box-sizing:border-box;margin:0;padding:0}
body{font-family:'Segoe UI',system-ui,sans-serif;background:var(--bg);color:var(--text);min-height:100vh;display:flex;flex-direction:column}
.hdr{background:var(--hdr);border-bottom:2px solid var(--accent);padding:0 20px;height:52px;display:flex;align-items:center;gap:12px;flex-shrink:0}
.hdr h1{font-size:15px;font-weight:700;flex:1}
.hdr-meta{font-size:11px;color:var(--muted);white-space:nowrap}
.close-btn{background:var(--card);color:var(--text);border:1px solid var(--border);border-radius:6px;padding:5px 14px;cursor:pointer;font-size:13px;font-weight:600}
.close-btn:hover{background:var(--border)}
/* Stat cards */
.stats{display:flex;gap:10px;padding:14px 20px;flex-wrap:wrap;border-bottom:1px solid var(--border)}
.sc{background:var(--card);border-radius:8px;padding:10px 16px;display:flex;align-items:center;gap:12px;border:1px solid var(--border);min-width:110px}
.sc-num{font-size:28px;font-weight:800;line-height:1}
.sc-lbl{font-size:10px;color:var(--muted);font-weight:700;margin-top:3px;text-transform:uppercase;letter-spacing:.5px}
.sc.sp{border-color:var(--grn-bdr)}.sc.sp .sc-num{color:var(--grn)}
.sc.sw{border-color:var(--warn-bdr)}.sc.sw .sc-num{color:var(--warn)}
.sc.sf{border-color:var(--red-bdr)}.sc.sf .sc-num{color:var(--red)}
.sc.sm{border-color:var(--pur-bdr)}.sc.sm .sc-num{color:var(--pur)}
.sc.sa .sc-num{color:var(--accent)}
/* Baseline info */
.base-info{padding:8px 20px;background:var(--panel);border-bottom:1px solid var(--border);font-size:11px;color:var(--muted)}
.base-info b{color:var(--text)}
/* Toolbar */
.tb{padding:10px 20px;display:flex;gap:6px;align-items:center;flex-wrap:wrap;border-bottom:1px solid var(--border)}
.fb{padding:4px 12px;border:1px solid var(--border);border-radius:20px;background:transparent;cursor:pointer;font-size:12px;font-weight:600;color:var(--muted);transition:all .15s}
.fb.on{background:var(--accent);color:#11111b;border-color:var(--accent)}
.fb:hover:not(.on){background:var(--card);color:var(--text)}
.sb{padding:6px 11px;border:1px solid var(--border);border-radius:6px;font-size:12px;width:200px;outline:none;background:var(--panel);color:var(--text)}
.sb:focus{border-color:var(--accent)}
/* Legend */
.legend{padding:6px 20px;background:var(--hdr);border-bottom:1px solid var(--border);font-size:10px;color:var(--muted);display:flex;gap:14px;flex-wrap:wrap;align-items:center}
.legend b{color:var(--text)}
/* Table */
.tw{flex:1;padding:0 20px 20px;overflow:auto}
table{width:100%;border-collapse:collapse;font-size:12px;margin-top:14px}
thead th{background:var(--hdr);color:var(--muted);padding:8px 10px;text-align:left;font-weight:700;white-space:nowrap;position:sticky;top:0;font-size:10px;text-transform:uppercase;letter-spacing:.6px;border-bottom:1px solid var(--border)}
tbody tr{border-bottom:1px solid var(--border);cursor:pointer;transition:background .1s}
tbody tr:hover{background:var(--card)}
tbody tr.mismatch-row{background:#2a1a30}
tbody tr.mismatch-row:hover{background:#3a2a40}
td{padding:7px 10px;vertical-align:middle}
td.num{text-align:center;color:var(--muted);font-weight:700;width:36px;font-family:monospace;font-size:11px}
td.col-name{font-weight:600;font-family:'Consolas',monospace;color:var(--accent);white-space:nowrap}
td.col-type{color:var(--muted);font-size:11px;white-space:nowrap}
/* Badges */
.badge{display:inline-block;padding:2px 8px;border-radius:12px;font-size:10px;font-weight:700;white-space:nowrap}
.bp{background:var(--grn-bg);color:var(--grn);border:1px solid var(--grn-bdr)}
.bw{background:var(--warn-bg);color:var(--warn);border:1px solid var(--warn-bdr)}
.bf{background:var(--red-bg);color:var(--red);border:1px solid var(--red-bdr)}
.bs{background:var(--card);color:var(--muted);border:1px solid var(--border)}
.b-yes{background:var(--grn-bg);color:var(--grn);border:1px solid var(--grn-bdr)}
.b-no{background:var(--red-bg);color:var(--red);border:1px solid var(--red-bdr)}
.b-null{background:var(--card);color:var(--muted);border:1px solid var(--border)}
.b-filt{background:var(--blu-bg);color:var(--blu);border:1px solid var(--blu-bdr)}
.b-nfilt{background:var(--warn-bg);color:var(--warn);border:1px solid var(--warn-bdr)}
.b-unk{background:var(--card);color:var(--muted);border:1px solid var(--border)}
.b-mm-doc{background:var(--pur-bg);color:var(--pur);border:1px solid var(--pur-bdr)}
.b-mm-act{background:var(--red-bg);color:var(--red);border:1px solid var(--red-bdr)}
/* Detail expand */
tr.detail-row td{padding:0;background:var(--hdr)}
.detail-inner{padding:12px 14px;font-size:11px;color:var(--muted);display:flex;gap:20px;flex-wrap:wrap}
.detail-inner .di{flex:1;min-width:200px}
.detail-inner .di b{color:var(--text);display:block;margin-bottom:4px;font-size:10px;text-transform:uppercase;letter-spacing:.5px}
.detail-inner .di code{font-family:'Consolas',monospace;color:var(--pur);font-size:11px;word-break:break-all;display:block;background:var(--card);padding:6px 8px;border-radius:4px;margin-top:2px;border:1px solid var(--border)}
.loading{display:flex;flex-direction:column;align-items:center;justify-content:center;flex:1;gap:14px;color:var(--muted);font-size:14px;padding:40px}
::-webkit-scrollbar{width:6px;height:6px}
::-webkit-scrollbar-track{background:transparent}
::-webkit-scrollbar-thumb{background:var(--border);border-radius:4px}
::-webkit-scrollbar-thumb:hover{background:var(--muted)}
</style>
</head>
<body>
<div class="hdr">
  <button class="close-btn" onclick="window.close()">&#10005; Close</button>
  <h1 id="pt">&#128300; Deep Analysis</h1>
  <span class="hdr-meta" id="hmeta"></span>
</div>
<div id="ld" class="loading">
  <div style="font-size:36px;opacity:.5">&#9203;</div>
  <div>Loading analysis results&hellip;</div>
</div>
<div id="mc" style="display:none;flex-direction:column;flex:1">
  <div class="stats">
    <div class="sc sa"><div><div class="sc-num" id="stot">0</div><div class="sc-lbl">Columns</div></div><div style="font-size:24px">&#128202;</div></div>
    <div class="sc sm"><div><div class="sc-num" id="smm">0</div><div class="sc-lbl">Mismatches</div></div><div style="font-size:24px">&#9888;</div></div>
    <div class="sc sf"><div><div class="sc-num" id="sfail">0</div><div class="sc-lbl">Result Fail</div></div><div style="font-size:24px">&#10060;</div></div>
    <div class="sc sw"><div><div class="sc-num" id="swarn">0</div><div class="sc-lbl">0 Rows</div></div><div style="font-size:24px">&#9888;&#65039;</div></div>
    <div class="sc sp"><div><div class="sc-num" id="spass">0</div><div class="sc-lbl">Result Pass</div></div><div style="font-size:24px">&#9989;</div></div>
    <div class="sc" style="border-color:var(--blu-bdr)"><div><div class="sc-num" id="sfilt" style="color:var(--blu)">0</div><div class="sc-lbl">Filterable</div></div><div style="font-size:24px">&#128274;</div></div>
    <div class="sc" style="border-color:var(--warn-bdr)"><div><div class="sc-num" id="snfilt" style="color:var(--warn)">0</div><div class="sc-lbl">Non-Filterable</div></div><div style="font-size:24px">&#128275;</div></div>
  </div>
  <div class="base-info" id="baseInfo"></div>
  <div class="tb">
    <button class="fb on" onclick="setF('all',this)">All</button>
    <button class="fb" onclick="setF('mismatch',this)">&#9888; Mismatches</button>
    <button class="fb" onclick="setF('FILTERABLE',this)">&#128274; Filterable</button>
    <button class="fb" onclick="setF('NON_FILTERABLE',this)">&#128275; Non-Filterable</button>
    <button class="fb" onclick="setF('UNKNOWN',this)">&#10067; Unknown</button>
    <button class="fb" onclick="setF('PASS',this)">&#9989; Pass</button>
    <button class="fb" onclick="setF('FAIL',this)">&#10060; Fail</button>
    <input class="sb" id="srch" placeholder="&#128269; Search columns&hellip;" oninput="renderT()">
  </div>
  <div class="legend">
    <b>Behavior:</b>
    <span class="badge b-filt">FILTERABLE</span> driver sends a different request for WHERE query &nbsp;
    <span class="badge b-nfilt">NON-FILTERABLE</span> driver sends same request, does client-side filtering &nbsp;
    <span class="badge b-unk">UNKNOWN</span> log not captured &mdash; add Logfile+Verbosity to connection string
    &nbsp;|&nbsp;
    <b>Mismatches:</b>
    <span class="badge b-mm-doc">RSD&ne;DOC</span> RSD flag differs from API docs &nbsp;
    <span class="badge b-mm-act">RSD&ne;ACTUAL</span> RSD says filterable but driver doesn't push filter to API
  </div>
  <div class="tw">
    <table>
      <thead>
        <tr>
          <th>#</th><th>Column</th><th>Type</th>
          <th>RSD Filter</th><th>Doc Filter</th><th>Behavior</th>
          <th>Mismatch</th><th>Request</th><th>Result</th>
          <th>Rows</th><th>&#9432; Details</th>
        </tr>
      </thead>
      <tbody id="tb"></tbody>
    </table>
  </div>
</div>
<script>
let all=[], filt='all', jid='';
const esc = s => String(s??'').replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;');
jid = new URLSearchParams(location.search).get('id')||'';

const statusBadge = s => {
  if(!s||s==='SKIP') return '<span class="badge bs">SKIP</span>';
  if(s==='PASS') return '<span class="badge bp">PASS</span>';
  if(s==='WARN') return '<span class="badge bw">WARN</span>';
  return '<span class="badge bf">FAIL</span>';
};
const boolBadge = v => v===null||v===undefined
  ? '<span class="badge b-null">N/A</span>'
  : v ? '<span class="badge b-yes">YES</span>' : '<span class="badge b-no">NO</span>';
const behaviorBadge = b => {
  if(b==='FILTERABLE')     return '<span class="badge b-filt">FILTERABLE</span>';
  if(b==='NON_FILTERABLE') return '<span class="badge b-nfilt">NON-FILT</span>';
  return '<span class="badge b-unk">UNKNOWN</span>';
};

async function load(){
  if(!jid){document.getElementById('ld').innerHTML='<div style="color:var(--red)">No job ID in URL</div>';return;}
  const d=await fetch('/api/analysis-results?id='+jid).then(r=>r.json());
  if(d.error){document.getElementById('ld').innerHTML='<div style="color:var(--red)">'+esc(d.error)+'</div>';return;}
  all=d.columns||[];
  document.getElementById('pt').textContent='\\u{1F52C} Deep Analysis \\u2014 '+(d.table||'');
  document.getElementById('hmeta').textContent='Baseline: '+d.baselineRows+' rows';
  document.getElementById('stot').textContent=d.total;
  document.getElementById('smm').textContent=d.mismatches;
  document.getElementById('sfail').textContent=d.fail;
  document.getElementById('swarn').textContent=d.warn;
  document.getElementById('spass').textContent=d.pass;
  document.getElementById('sfilt').textContent=d.filterable;
  document.getElementById('snfilt').textContent=d.nonFilterable;
  const bi=document.getElementById('baseInfo');
  if(d.baselineRequest) bi.innerHTML='<b>Baseline request:</b> '+esc(d.baselineRequest);
  else bi.style.display='none';
  document.getElementById('ld').style.display='none';
  document.getElementById('mc').style.display='flex';
  renderT();
}

function setF(f,btn){
  filt=f;
  document.querySelectorAll('.fb').forEach(b=>b.classList.remove('on'));
  btn.classList.add('on');
  renderT();
}

function renderT(){
  const s=document.getElementById('srch').value.toLowerCase();
  const tb=document.getElementById('tb'); tb.innerHTML=''; let n=0;
  all.forEach((r,ri)=>{
    if(filt==='mismatch'&&!r.mismatchRsdDoc&&!r.mismatchRsdActual) return;
    if(filt==='FILTERABLE'&&r.behavior!=='FILTERABLE') return;
    if(filt==='NON_FILTERABLE'&&r.behavior!=='NON_FILTERABLE') return;
    if(filt==='UNKNOWN'&&r.behavior!=='UNKNOWN') return;
    if(filt==='PASS'&&r.resStatus!=='PASS') return;
    if(filt==='FAIL'&&r.resStatus!=='FAIL') return;
    if(s&&!r.col.toLowerCase().includes(s)&&!(r.resDetail||'').toLowerCase().includes(s)) return;
    n++;
    const hasMM=r.mismatchRsdDoc||r.mismatchRsdActual;
    const tr=document.createElement('tr');
    if(hasMM) tr.className='mismatch-row';
    tr.innerHTML=`<td class="num">${n}</td>
      <td class="col-name">${esc(r.col)}</td>
      <td class="col-type">${esc(r.type)}</td>
      <td>${boolBadge(r.rsdFilter)}</td>
      <td>${boolBadge(r.docFilter)}</td>
      <td>${behaviorBadge(r.behavior)}</td>
      <td>${[r.mismatchRsdDoc?'<span class="badge b-mm-doc">RSD&ne;DOC</span>':'',r.mismatchRsdActual?'<span class="badge b-mm-act">RSD&ne;ACTUAL</span>':''].filter(Boolean).join(' ')||'<span style="color:var(--muted);font-size:10px">&#10003;</span>'}</td>
      <td>${statusBadge(r.reqStatus)}</td>
      <td>${statusBadge(r.resStatus)}</td>
      <td style="color:var(--muted);font-size:11px;text-align:center">${r.filteredRows??'-'}</td>
      <td><button style="background:var(--card);border:1px solid var(--border);color:var(--muted);border-radius:4px;padding:2px 8px;cursor:pointer;font-size:10px" onclick="toggleDetail(this,${ri})">&#9432;</button></td>`;
    tb.appendChild(tr);
    // hidden detail row
    const dr=document.createElement('tr');
    dr.className='detail-row hidden';
    dr.id='dr-'+ri;
    dr.innerHTML='<td colspan="11"><div class="detail-inner">'
      +(r.testQuery?`<div class="di"><b>Test Query</b><code>${esc(r.testQuery)}</code></div>`:'')
      +(r.resDetail?`<div class="di"><b>Result Detail</b><code>${esc(r.resDetail)}</code></div>`:'')
      +(r.reqDetail?`<div class="di"><b>Request Detail</b><code>${esc(r.reqDetail)}</code></div>`:'')
      +(r.filteredReq?`<div class="di"><b>Filtered Request</b><code>${esc(r.filteredReq)}</code></div>`:'')
      +(r.docOps?`<div class="di"><b>API Operators</b><code>${esc(r.docOps)}</code></div>`:'')
      +'</div></td>';
    tb.appendChild(dr);
    tr.addEventListener('click',e=>{if(e.target.tagName!=='BUTTON')toggleDetail(tr.querySelector('button'),ri);});
  });
}

function toggleDetail(btn,idx){
  const dr=document.getElementById('dr-'+idx);
  const hidden=dr.classList.toggle('hidden');
  btn.textContent=hidden?'\\u2139':' \\u25B2';
}

load();
</script>
</body>
</html>
""";

    private static final String RESULTS_HTML = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<title>Execution Results</title>
<style>
:root{
  --bg:#1e1e2e;--panel:#252535;--hdr:#11111b;
  --card:#313244;--border:#45475a;
  --text:#cdd6f4;--muted:#6c7086;--accent:#89b4fa;
  --grn:#a6e3a1;--grn-bg:#1a3a2a;--grn-bdr:#2e6048;
  --warn:#f9e2af;--warn-bg:#2e2010;--warn-bdr:#705010;
  --red:#f38ba8;--red-bg:#2e1020;--red-bdr:#703040;
}
*{box-sizing:border-box;margin:0;padding:0}
body{font-family:'Segoe UI',system-ui,sans-serif;background:var(--bg);color:var(--text);min-height:100vh;display:flex;flex-direction:column}
.hdr{background:var(--hdr);border-bottom:2px solid var(--accent);padding:0 20px;height:52px;display:flex;align-items:center;gap:12px;flex-shrink:0}
.hdr h1{font-size:15px;font-weight:700;flex:1}
.close-btn{background:var(--card);color:var(--text);border:1px solid var(--border);border-radius:6px;padding:5px 14px;cursor:pointer;font-size:13px;font-weight:600}
.close-btn:hover{background:#45475a}
/* Stat cards */
.stats{display:flex;gap:14px;padding:18px 20px 0;flex-wrap:wrap}
.sc{background:var(--card);border-radius:10px;padding:16px 20px;display:flex;align-items:center;gap:16px;border:1px solid var(--border);min-width:130px;transition:transform .15s,box-shadow .15s}
.sc:hover{transform:translateY(-2px);box-shadow:0 4px 16px rgba(0,0,0,.3)}
.sc-num{font-size:34px;font-weight:800;line-height:1}
.sc-lbl{font-size:10px;color:var(--muted);font-weight:700;margin-top:4px;text-transform:uppercase;letter-spacing:.6px}
.sc.sp{border-color:var(--grn-bdr)}.sc.sp .sc-num{color:var(--grn)}
.sc.sw{border-color:var(--warn-bdr)}.sc.sw .sc-num{color:var(--warn)}
.sc.sf{border-color:var(--red-bdr)}.sc.sf .sc-num{color:var(--red)}
.sc.st .sc-num{color:var(--accent)}
/* Toolbar */
.tb{padding:12px 20px;display:flex;gap:8px;align-items:center;flex-wrap:wrap}
.fb{padding:5px 14px;border:1px solid var(--border);border-radius:20px;background:transparent;cursor:pointer;font-size:13px;font-weight:600;color:var(--muted);transition:all .15s}
.fb.on{background:var(--accent);color:#11111b;border-color:var(--accent)}
.fb:hover:not(.on){background:var(--card);color:var(--text)}
.sb{padding:7px 12px;border:1px solid var(--border);border-radius:6px;font-size:13px;width:240px;outline:none;background:var(--panel);color:var(--text)}
.sb:focus{border-color:var(--accent)}
.xb{margin-left:auto;background:#40a870;color:#fff;border:none;border-radius:6px;padding:7px 16px;cursor:pointer;font-size:13px;font-weight:700}
.xb:hover{filter:brightness(1.1)}
/* Table */
.tw{flex:1;padding:0 20px 20px;overflow:auto}
table{width:100%;border-collapse:collapse;background:var(--card);border-radius:10px;overflow:hidden;border:1px solid var(--border);font-size:13px}
thead th{background:var(--hdr);color:var(--muted);padding:10px 14px;text-align:left;font-weight:700;white-space:nowrap;position:sticky;top:0;font-size:10px;text-transform:uppercase;letter-spacing:.7px;border-bottom:1px solid var(--border)}
tbody tr{border-bottom:1px solid var(--border)}
tbody tr:hover{background:#3b3d56}
td{padding:9px 14px;vertical-align:middle}
td.num{text-align:center;color:var(--muted);font-weight:700;width:50px;font-family:monospace;font-size:12px}
td.sql{font-family:'Consolas',monospace;font-size:12px;color:#cba6f7;max-width:520px;word-break:break-all}
td.st{text-align:center;width:90px}
.badge{display:inline-block;padding:3px 12px;border-radius:20px;font-size:11px;font-weight:700}
.bp{background:var(--grn-bg);color:var(--grn);border:1px solid var(--grn-bdr)}
.bw{background:var(--warn-bg);color:var(--warn);border:1px solid var(--warn-bdr)}
.bf{background:var(--red-bg);color:var(--red);border:1px solid var(--red-bdr)}
td.msg{font-size:12px;max-width:340px;color:var(--muted)}
td.msg.f{color:var(--red)}
td.msg.w{color:var(--warn)}
td.msg.p{color:var(--grn)}
.loading{display:flex;flex-direction:column;align-items:center;justify-content:center;flex:1;gap:14px;color:var(--muted);font-size:14px;padding:40px}
::-webkit-scrollbar{width:6px;height:6px}
::-webkit-scrollbar-track{background:transparent}
::-webkit-scrollbar-thumb{background:var(--border);border-radius:4px}
::-webkit-scrollbar-thumb:hover{background:var(--muted)}
</style>
</head>
<body>
<div class="hdr">
  <button class="close-btn" onclick="window.close()">&#10005; Close</button>
  <h1 id="pt">&#9889; Execution Results</h1>
  <span id="hs" style="font-size:13px;color:var(--muted)"></span>
</div>
<div id="ld" class="loading">
  <div style="font-size:36px;opacity:.5">&#9203;</div>
  <div>Loading results&hellip;</div>
</div>
<div id="mc" style="display:none;flex-direction:column;flex:1">
  <div class="stats">
    <div class="sc sp">
      <div><div class="sc-num" id="sp">0</div><div class="sc-lbl">Pass</div></div>
      <div style="font-size:28px">&#9989;</div>
    </div>
    <div class="sc sw">
      <div><div class="sc-num" id="sw">0</div><div class="sc-lbl">Warn (0 rows)</div></div>
      <div style="font-size:28px">&#9888;&#65039;</div>
    </div>
    <div class="sc sf">
      <div><div class="sc-num" id="sf">0</div><div class="sc-lbl">Fail</div></div>
      <div style="font-size:28px">&#10060;</div>
    </div>
    <div class="sc st">
      <div><div class="sc-num" id="st">0</div><div class="sc-lbl">Total</div></div>
      <div style="font-size:28px">&#128202;</div>
    </div>
  </div>
  <div class="tb">
    <button class="fb on" onclick="setF('all',this)">All</button>
    <button class="fb" onclick="setF('PASS',this)">&#9989; Pass</button>
    <button class="fb" onclick="setF('WARN',this)">&#9888; Warn</button>
    <button class="fb" onclick="setF('FAIL',this)">&#10060; Fail</button>
    <input class="sb" id="srch" placeholder="&#128269; Search queries&hellip;" oninput="renderT()">
    <button class="xb" onclick="doExport()">&#8595; Export Excel</button>
  </div>
  <div class="tw">
    <table>
      <thead>
        <tr><th>#</th><th>SQL Query</th><th>Status</th><th>Result / Violation</th></tr>
      </thead>
      <tbody id="tb"></tbody>
    </table>
  </div>
</div>
<script>
let all=[], filt='all', jid='';
const esc = s => String(s??'').replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;');
jid = new URLSearchParams(location.search).get('id')||'';

async function load(){
  if(!jid){document.getElementById('ld').innerHTML='<div style="color:var(--red)">No job ID in URL</div>';return;}
  const d = await fetch('/api/results?id='+jid).then(r=>r.json());
  if(d.error){document.getElementById('ld').innerHTML='<div style="color:var(--red)">'+esc(d.error)+'</div>';return;}
  all = d.results||[];
  document.getElementById('pt').textContent = '\\u26a1 Results \\u2014 '+(d.tableName||'');
  document.getElementById('sp').textContent = d.passed;
  document.getElementById('sw').textContent = d.warned;
  document.getElementById('sf').textContent = d.failed;
  document.getElementById('st').textContent = d.total;
  document.getElementById('hs').textContent = '\\u2705 '+d.passed+'  \\u26a0 '+d.warned+'  \\u274c '+d.failed;
  document.getElementById('ld').style.display='none';
  document.getElementById('mc').style.display='flex';
  renderT();
}

function setF(f,btn){
  filt=f;
  document.querySelectorAll('.fb').forEach(b=>b.classList.remove('on'));
  btn.classList.add('on');
  renderT();
}

function renderT(){
  const s=document.getElementById('srch').value.toLowerCase();
  const tb=document.getElementById('tb'); tb.innerHTML=''; let n=0;
  all.forEach(r=>{
    if(filt!=='all'&&r.status!==filt) return;
    if(s&&!r.query.toLowerCase().includes(s)&&!(r.message||'').toLowerCase().includes(s)) return;
    n++;
    const badge = r.status==='PASS'?'bp':r.status==='WARN'?'bw':'bf';
    const mc    = r.status==='FAIL'?' f':r.status==='WARN'?' w':' p';
    const tr=document.createElement('tr');
    tr.innerHTML=`<td class="num">${n}</td>
      <td class="sql" title="${esc(r.query)}">${esc(r.query)}</td>
      <td class="st"><span class="badge ${badge}">${r.status}</span></td>
      <td class="msg${mc}" title="${esc(r.message||'')}">${esc(r.message||'')}</td>`;
    tb.appendChild(tr);
  });
}

function doExport(){location.href='/api/export?id='+jid;}
load();
</script>
</body>
</html>
""";
}
