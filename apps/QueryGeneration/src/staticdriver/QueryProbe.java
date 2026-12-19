package staticdriver;

import db.DriverShimLoader;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Runs ONE read-only query with Verbosity=5 and prints the rows (or the full error) plus the
 * driver log for that query — i.e. the API request AND response — with secrets masked.
 * Used by the static-driver-bug-report skill to collect evidence for a bug.
 *
 *   java -cp out-static;lib/* staticdriver.QueryProbe --conn "..." --jar "..." --sql "SELECT ..." [--rows 10] [--max-log-lines 300]
 */
public class QueryProbe {

    private static final Pattern SECRET = Pattern.compile(
        "(?i)((?:access_token|refresh_token|token|secret|client_secret|apikey|api_key|password|pwd|signature|sig)(?:\"?\\s*[=:]\\s*\"?))[^&\\s\",}]+");
    private static final Pattern AUTH = Pattern.compile("(?i)^(\\s*(?:authorization|x-api-key|cookie|set-cookie)\\s*:).*$");

    public static void main(String[] args) throws Exception {
        Map<String, String> a = new LinkedHashMap<>();
        for (int i = 0; i < args.length - 1; i++) if (args[i].startsWith("--")) a.put(args[i].substring(2), args[++i]);
        String conn = req(a, "conn"), jar = req(a, "jar"), sql = req(a, "sql");
        int maxRows = Integer.parseInt(a.getOrDefault("rows", "10"));
        int maxLines = Integer.parseInt(a.getOrDefault("max-log-lines", "300"));
        String cls = a.getOrDefault("driver-class", StaticDriverTester.detectDriverClass(jar));
        if (cls == null) { System.err.println("Cannot detect driver class; pass --driver-class"); System.exit(2); }

        File log = File.createTempFile("probe_", ".log");
        StringBuilder cs = new StringBuilder();
        for (String p : conn.split(";")) {
            String lp = p.trim().toLowerCase();
            if (!lp.isEmpty() && !lp.startsWith("logfile=") && !lp.startsWith("verbosity=")) cs.append(p.trim()).append(';');
        }
        cs.append("Logfile=").append(log.getAbsolutePath()).append(";Verbosity=5;");

        DriverShimLoader loader = new DriverShimLoader();
        loader.loadDriver(jar, cls);
        long t0 = System.currentTimeMillis();
        System.out.println("=== QUERY ===\n" + sql);
        try (Connection c = loader.connect(cs.toString())) {
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                ResultSetMetaData m = rs.getMetaData();
                int cc = m.getColumnCount();
                StringBuilder h = new StringBuilder();
                for (int i = 1; i <= cc; i++) h.append(i > 1 ? " | " : "").append(m.getColumnName(i));
                System.out.println("=== RESULT ===\n" + h);
                int n = 0;
                while (rs.next()) {
                    if (n < maxRows) {
                        StringBuilder r = new StringBuilder();
                        for (int i = 1; i <= cc; i++) r.append(i > 1 ? " | " : "").append(rs.getString(i));
                        System.out.println(r);
                    }
                    n++;
                }
                System.out.println("(" + n + " row(s) returned in " + (System.currentTimeMillis() - t0) + " ms)");
            } catch (Exception e) {
                System.out.println("=== ERROR ===\n" + e.getMessage());
            }
        }
        // connection closed above -> log flushed
        System.out.println("=== DRIVER LOG (request / response, secrets masked) ===");
        List<String> lines = Files.readAllLines(log.toPath(), StandardCharsets.UTF_8);
        int shown = 0;
        for (String l : lines) {
            if (shown++ >= maxLines) { System.out.println("... (" + (lines.size() - maxLines) + " more lines)"); break; }
            String m = AUTH.matcher(l).replaceAll("$1 ***");
            System.out.println(SECRET.matcher(m).replaceAll("$1***"));
        }
        log.delete();
    }

    private static String req(Map<String, String> a, String k) {
        String v = a.get(k);
        if (v == null || v.isBlank()) { System.err.println("Missing --" + k); System.exit(2); }
        return v;
    }
}
