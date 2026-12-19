package staticdriver;

import com.sun.net.httpserver.HttpExchange;
import server.AppState;

import java.io.*;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Endpoints for the "Static Test" page. The page does not re-implement anything: it starts
 * {@link Suite} in a child JVM (same engine as the /static-driver-testing CLI scripts), streams its console
 * lines to the page and serves the finished four-sheet workbook.
 */
public class StaticApi {

    static class Job {
        String id, status = "running", error = "", report = "";
        final List<String> lines = new CopyOnWriteArrayList<>();
        volatile Process proc;
    }
    static final Map<String, Job> JOBS = new ConcurrentHashMap<>();

    public static void handle(HttpExchange ex, String path) throws IOException {
        try {
            Map<String, String> p = params(ex);
            switch (path) {
                case "start": send(ex, 200, start(p)); break;
                case "job": send(ex, 200, job(p)); break;
                case "cancel": send(ex, 200, cancel(p)); break;
                case "download": download(ex, p); break;
                default: send(ex, 404, "{\"error\":\"unknown\"}");
            }
        } catch (Exception e) {
            send(ex, 500, "{\"error\":" + js(String.valueOf(e.getMessage())) + "}");
        }
    }

    static String start(Map<String, String> p) {
        AppState s = AppState.get();
        if (!s.connected) return "{\"error\":\"Not connected. Configure and connect first.\"}";
        if (s.jarPath == null || s.jarPath.isBlank()) return "{\"error\":\"Driver JAR path is not set.\"}";
        Set<String> types = new LinkedHashSet<>(Arrays.asList(p.getOrDefault("types", "").split(",")));
        types.removeIf(String::isBlank);
        if (types.isEmpty()) return "{\"error\":\"Select at least one test type.\"}";
        if (types.contains("select") && p.getOrDefault("tables", "").isBlank()) return "{\"error\":\"SELECT: pick at least one table or view.\"}";
        if (types.contains("proc") && p.getOrDefault("procs", "").isBlank()) return "{\"error\":\"Stored procedures: pick at least one.\"}";
        if (types.contains("props") && p.getOrDefault("props", "").isBlank()) return "{\"error\":\"Properties: pick at least one.\"}";
        if (types.contains("cud")) {
            if (p.getOrDefault("cudTables", "").isBlank()) return "{\"error\":\"CUD: pick the tables to write to (never all).\"}";
            if (p.getOrDefault("confirm", "").isBlank()) return "{\"error\":\"CUD writes to the account. Type the TEST account name to confirm.\"}";
        }

        List<String> cmd = new ArrayList<>();
        cmd.add(Paths.javaBin());
        cmd.add("-Djdk.net.unixdomain.tmpdir=" + System.getProperty("java.io.tmpdir"));
        cmd.add("-cp"); cmd.add(System.getProperty("java.class.path"));
        cmd.add("staticdriver.Suite");
        add(cmd, "--conn", s.connectionString);
        add(cmd, "--jar", s.jarPath);
        if (s.driverClassName != null && !s.driverClassName.isBlank()) add(cmd, "--driver-class", s.driverClassName);
        if (s.rsdPath != null && !s.rsdPath.isBlank()) add(cmd, "--rsd", s.rsdPath);
        add(cmd, "--types", String.join(",", types));
        add(cmd, "--out", p.getOrDefault("out", "").isBlank()
                ? System.getProperty("user.home") + File.separator + "Downloads" : p.get("out"));
        if (types.contains("select")) add(cmd, "--tables", p.get("tables"));
        if (types.contains("proc")) { add(cmd, "--procs", p.get("procs")); add(cmd, "--proc-values", p.getOrDefault("values", "")); }
        if (types.contains("props")) add(cmd, "--props", p.get("props"));
        if (!p.getOrDefault("help", "").isBlank()) add(cmd, "--help", p.get("help"));
        add(cmd, "--include-auth", p.getOrDefault("auth", "false"));
        if (types.contains("cud")) {
            add(cmd, "--cud-tables", p.get("cudTables"));
            add(cmd, "--confirm-account", p.get("confirm"));
            add(cmd, "--cud-tag", p.getOrDefault("tag", "R1"));
            add(cmd, "--cud-seed", p.getOrDefault("seed", ""));
            add(cmd, "--cud-cleanup", p.getOrDefault("cleanup", "true"));
        }

        Job j = new Job();
        j.id = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        JOBS.put(j.id, j);
        Thread t = new Thread(() -> {
            try {
                ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
                j.proc = pb.start();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(j.proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        line = mask(line, s.connectionString);
                        if (line.startsWith("REPORT ")) j.report = line.substring(7).trim();
                        j.lines.add(line);
                    }
                }
                int rc = j.proc.waitFor();
                if (j.status.equals("cancelled")) return;
                j.status = rc == 0 && !j.report.isEmpty() ? "done" : "error";
                if (j.status.equals("error")) j.error = "Suite exited with code " + rc + (j.report.isEmpty() ? " and wrote no report." : ".");
            } catch (Throwable e) {
                j.error = String.valueOf(e.getMessage()); j.status = "error";
            }
        }, "static-" + j.id);
        t.setDaemon(true);
        t.start();
        return "{\"jobId\":" + js(j.id) + "}";
    }

    /** Never echo the connection string (it carries credentials) back to the page. */
    static String mask(String line, String conn) {
        if (conn == null || conn.isBlank()) return line;
        return line.replace(conn, "<connection string>");
    }

    static void add(List<String> cmd, String k, String v) { cmd.add(k); cmd.add(v == null ? "" : v); }

    static String job(Map<String, String> p) {
        Job j = JOBS.get(p.getOrDefault("id", ""));
        if (j == null) return "{\"error\":\"Job not found\"}";
        int from = 0;
        try { from = Integer.parseInt(p.getOrDefault("from", "0")); } catch (Exception ignore) {}
        List<String> all = j.lines;
        int upto = all.size();
        StringBuilder sb = new StringBuilder("{\"status\":").append(js(j.status)).append(",\"error\":").append(js(j.error))
                .append(",\"report\":").append(js(j.report)).append(",\"next\":").append(upto).append(",\"lines\":[");
        for (int i = Math.max(0, from); i < upto; i++) {
            if (i > Math.max(0, from)) sb.append(",");
            sb.append(js(all.get(i)));
        }
        return sb.append("]}").toString();
    }

    static String cancel(Map<String, String> p) {
        Job j = JOBS.get(p.getOrDefault("id", ""));
        if (j == null) return "{\"error\":\"Job not found\"}";
        if (j.proc != null && j.proc.isAlive()) { j.status = "cancelled"; j.proc.destroyForcibly(); }
        return "{\"ok\":true}";
    }

    static void download(HttpExchange ex, Map<String, String> p) throws IOException {
        Job j = JOBS.get(p.getOrDefault("id", ""));
        if (j == null || j.report.isEmpty()) { send(ex, 404, "{\"error\":\"No report for this job\"}"); return; }
        File f = new File(j.report);
        if (!f.isFile() || !f.getName().startsWith("StaticDriver_")) { send(ex, 404, "{\"error\":\"Report file not found\"}"); return; }
        byte[] data = Files.readAllBytes(f.toPath());
        ex.getResponseHeaders().set("Content-Type", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + f.getName() + "\"");
        ex.sendResponseHeaders(200, data.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(data); }
    }

    /** Small helper so the child JVM is the same Java the app runs on (bundled runtime in the .exe build). */
    static final class Paths {
        static String javaBin() {
            File b = new File(System.getProperty("java.home"), "bin" + File.separator + (File.separatorChar == '\\' ? "java.exe" : "java"));
            return b.isFile() ? b.getPath() : "java";
        }
    }

    static Map<String, String> params(HttpExchange ex) throws IOException {
        Map<String, String> m = new HashMap<>();
        String q = ex.getRequestURI().getRawQuery();
        String b = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        for (String s : new String[]{q, b}) {
            if (s == null || s.isEmpty()) continue;
            for (String kv : s.split("&")) {
                int i = kv.indexOf('=');
                if (i <= 0) continue;
                m.put(URLDecoder.decode(kv.substring(0, i), StandardCharsets.UTF_8),
                      URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8));
            }
        }
        return m;
    }

    static void send(HttpExchange ex, int code, String json) throws IOException {
        byte[] d = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json;charset=utf-8");
        ex.sendResponseHeaders(code, d.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(d); }
    }

    static String js(String s) {
        if (s == null) s = "";
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': break;
                case '\t': sb.append("\\t"); break;
                default: if (c < 0x20) sb.append(' '); else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }
}
