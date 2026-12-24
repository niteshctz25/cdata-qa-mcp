package staticdriver;

import db.DriverShimLoader;
import model.ColumnMetadata;
import model.TableMetadata;
import parser.RsdParser;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.*;

/**
 * API cross-check capture. Tables/views run a read-only SELECT ... LIMIT 5; procedures run only when listed in --procs.
 * For each selected object it saves the driver's full HTTP log slice (request + response, Verbosity=5) and compares
 * RSD columns, driver result columns and the field names that actually appear in the API response.
 * Differences go to findings.md for review and research.
 * Usage: --conn .. --jar .. --rsd .. [--out dir] [--tables A,B] [--procs P,Q] [--seed T.Col=v,..] [--proc-values k=v,..]
 */
public class ApiLogCapture {
    public static void main(String[] args) throws Exception {
        Map<String, String> a = new HashMap<>();
        for (int i = 0; i + 1 < args.length; i += 2) a.put(args[i].replaceFirst("^--", ""), args[i + 1]);
        String conn = a.get("conn"), jar = a.get("jar"), rsd = a.get("rsd");
        if (conn == null || jar == null || rsd == null) { System.err.println("--conn, --jar, --rsd are required"); System.exit(2); }
        Set<String> tables = OpsRunner.csv(a.get("tables")), procs = OpsRunner.csv(a.get("procs"));
        if (tables.isEmpty() && procs.isEmpty()) { System.err.println("Pass --tables and/or --procs (explicit selection required)."); System.exit(2); }
        Map<String, String> seed = OpsRunner.kv(a.get("seed")), pv = OpsRunner.kv(a.get("proc-values"));
        long wait = Long.parseLong(a.getOrDefault("log-wait-ms", "300"));
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        File dir = new File(a.getOrDefault("out", System.getProperty("user.home") + File.separator + "Downloads"), "ApiCheck_" + stamp);
        dir.mkdirs();

        File log = File.createTempFile("apicheck_", ".log");
        log.deleteOnExit();
        DriverShimLoader loader = new DriverShimLoader();
        loader.loadDriver(jar, StaticDriverTester.detectDriverClass(jar));
        Connection c = loader.connect(StaticDriverTester.withLogging(conn, log.getAbsolutePath()));
        StringBuilder md = new StringBuilder("# API cross-check findings\n\nLogs: `" + dir + "`\n\n"
            + "Heuristic: API field names are every JSON key or XML element name found in the response part of the driver log.\n"
            + "Nested or renamed fields can show as false positives - confirm each item in the saved log and the API docs.\n\n");

        for (TableMetadata t : RsdParser.parseAllRsdFiles(rsd)) {
            if (!tables.contains(t.getTableName().toLowerCase())) continue;
            List<String> rsdNames = new ArrayList<>();
            for (ColumnMetadata col : t.getColumns()) if (!col.isInputOnly()) rsdNames.add(col.getName());
            StringBuilder sql = new StringBuilder("SELECT * FROM [" + t.getTableName() + "]");
            List<String> where = new ArrayList<>();
            for (ColumnMetadata col : t.getColumns()) if (col.isRequired() && !col.isKey()) {
                String v = seed.get((t.getTableName() + "." + col.getName()).toLowerCase());
                String f = OpsRunner.family(col.getXsType());
                boolean bare = f.equals("number") || f.equals("boolean");
                if (v == null) v = f.equals("number") ? "1" : f.equals("boolean") ? "false" : "x";
                where.add("[" + col.getName() + "] = " + (bare ? v : "'" + v.replace("'", "''") + "'"));
            }
            if (!where.isEmpty()) sql.append(" WHERE ").append(String.join(" AND ", where));
            sql.append(" LIMIT 5");
            capture(c, log, wait, dir, t.getTableName() + (t.isView() ? " (view)" : ""), sql.toString(), rsdNames, false, md);
        }
        File[] rsbs = new File(rsd).listFiles((d, n) -> n.toLowerCase().endsWith(".rsb"));
        if (rsbs != null) for (File f : rsbs) {
            OpsRunner.Proc p = OpsRunner.parseRsb(f);
            if (!procs.contains(p.name.toLowerCase())) continue;
            List<OpsRunner.Param> req = new ArrayList<>();
            Map<OpsRunner.Param, String> over = new HashMap<>();
            for (OpsRunner.Param q : p.inputs) if (q.required) { req.add(q); over.put(q, OpsRunner.valueFor(p, q, pv)); }
            List<String> outs = new ArrayList<>();
            for (OpsRunner.Param q : p.outputs) outs.add(q.name);
            capture(c, log, wait, dir, p.name + " (procedure)", OpsRunner.call(p, req, over), outs, true, md);
        }
        c.close();
        File out = new File(dir, "findings.md");
        Files.write(out.toPath(), md.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("FINDINGS " + out);
    }

    static void capture(Connection c, File log, long wait, File dir, String label, String sql,
                        List<String> declared, boolean proc, StringBuilder md) throws Exception {
        long from = StaticDriverTester.size(log);
        List<String> driverCols = new ArrayList<>();
        int rows = 0;
        String err = "";
        Set<Integer> nonNull = new HashSet<>();
        try (Statement st = c.createStatement()) {
            if (st.execute(sql)) try (ResultSet rs = st.getResultSet()) {
                ResultSetMetaData m = rs.getMetaData();
                for (int i = 1; i <= m.getColumnCount(); i++) driverCols.add(m.getColumnName(i));
                while (rs.next()) {
                    rows++;
                    for (int i = 1; i <= driverCols.size(); i++) if (rs.getObject(i) != null) nonNull.add(i);
                }
            }
        } catch (Throwable e) { err = StaticDriverTester.msg(e); }
        try { Thread.sleep(wait); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        String slice = readFrom(log, from);
        String safe = label.replaceAll("[^A-Za-z0-9_.-]", "_");
        Files.write(new File(dir, safe + ".log").toPath(), slice.getBytes(StandardCharsets.UTF_8));
        String request = StaticDriverTester.extractRequest(slice);
        String respPart = slice;
        for (String line : request.split("\\r?\\n")) if (!line.isBlank()) respPart = respPart.replace(line, "");
        Set<String> api = apiKeys(respPart);

        md.append("## ").append(label).append("\n- Query: `").append(sql).append("`\n- Request: `")
          .append(request.replace("\n", " ").trim()).append("`\n- Rows returned: ").append(rows).append("\n");
        if (!err.isEmpty()) md.append("- **Driver error:** ").append(err).append("\n");
        if (request.isEmpty()) md.append("- **No HTTP request found in the log** - nothing to compare.\n");
        Map<String, String> declN = norm(declared), drvN = norm(driverCols), apiN = norm(api);
        if (!driverCols.isEmpty()) {
            list(md, proc ? "Result columns the driver returns that the RSB does not declare" : "Columns the driver returns that the RSD does not declare", drvN, declN);
            list(md, proc ? "RSB outputs the driver does not return" : "RSD columns the driver does not return", declN, drvN);
        }
        if (!api.isEmpty()) {
            list(md, "Returned columns whose name never appears in the API response (computed / renamed / phantom?)", drvN, apiN);
            list(md, "API response fields not exposed as a column (possible MISSING columns)", apiN, declN.isEmpty() ? drvN : declN);
        } else if (err.isEmpty()) md.append("- No response fields found in the log (no data, or response not logged).\n");
        List<String> allNull = new ArrayList<>();
        if (rows > 0) for (int i = 1; i <= driverCols.size(); i++) if (!nonNull.contains(i)) allNull.add(driverCols.get(i - 1));
        if (!allNull.isEmpty()) md.append("- Columns NULL in all ").append(rows).append(" sampled row(s): ").append(String.join(", ", allNull)).append("\n");
        md.append("\n");
        System.out.println(label + ": rows=" + rows + (err.isEmpty() ? "" : " ERROR " + err));
    }

    static void list(StringBuilder md, String title, Map<String, String> a, Map<String, String> b) {
        List<String> d = new ArrayList<>();
        for (Map.Entry<String, String> e : a.entrySet()) if (!b.containsKey(e.getKey())) d.add(e.getValue());
        md.append("- ").append(title).append(": ").append(d.isEmpty() ? "none" : "**" + String.join(", ", d) + "**").append("\n");
    }

    static Map<String, String> norm(Collection<String> names) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String n : names) m.putIfAbsent(n.toLowerCase().replaceAll("[^a-z0-9]", ""), n);
        return m;
    }

    static final Set<String> NOT_FIELDS = new HashSet<>(Arrays.asList(
        "content-type", "authorization", "accept", "host", "user-agent", "connection", "content-length"));

    static Set<String> apiKeys(String text) {
        Set<String> keys = new LinkedHashSet<>();
        Matcher m = Pattern.compile("\"([A-Za-z_@][A-Za-z0-9_@.\\-]{0,60})\"\\s*:").matcher(text);
        while (m.find()) if (!NOT_FIELDS.contains(m.group(1).toLowerCase())) keys.add(m.group(1));
        if (text.contains("<?xml")) {
            Matcher x = Pattern.compile("<([A-Za-z_][A-Za-z0-9_.\\-]*(?::[A-Za-z0-9_.\\-]+)?)[\\s>/]").matcher(text);
            while (x.find()) keys.add(x.group(1));
        }
        return keys;
    }

    static String readFromQuiet(File f, long from) { try { return readFrom(f, from); } catch (Exception e) { return ""; } }

    static String readFrom(File f, long from) throws IOException {
        long len = Math.min(f.length() - from, 4L * 1024 * 1024);
        if (len <= 0) return "";
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(from);
            byte[] buf = new byte[(int) len];
            raf.readFully(buf);
            return new String(buf, StandardCharsets.UTF_8);
        }
    }
}
