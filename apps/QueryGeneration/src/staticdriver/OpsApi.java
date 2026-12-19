package staticdriver;

import com.sun.net.httpserver.HttpExchange;
import server.AppState;

import java.io.*;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** HTTP endpoints for the Procedures / Properties / CUD pages. Bodies and replies are urlencoded in, JSON out. */
public class OpsApi {

    static class Job {
        String id, mode, status = "running", error = "";
        List<TestRecord> recs = new CopyOnWriteArrayList<>();
    }
    static final Map<String, Job> JOBS = new ConcurrentHashMap<>();

    public static void handle(HttpExchange ex, String path) throws IOException {
        try {
            Map<String, String> p = params(ex);
            switch (path) {
                case "list": send(ex, 200, list(p)); break;
                case "start": send(ex, 200, start(p)); break;
                case "job": send(ex, 200, job(p)); break;
                case "export": export(ex, p); break;
                default: send(ex, 404, "{\"error\":\"unknown\"}");
            }
        } catch (Exception e) {
            send(ex, 500, "{\"error\":" + js(String.valueOf(e.getMessage())) + "}");
        }
    }

    static String list(Map<String, String> p) throws Exception {
        AppState s = AppState.get();
        if (!s.connected) return "{\"error\":\"Not connected\"}";
        String kind = p.getOrDefault("kind", "procs");
        StringBuilder sb = new StringBuilder("{\"items\":[");
        boolean first = true;
        if (kind.equals("props")) {
            String help = help(p, s);
            if (help.isEmpty()) return "{\"error\":\"help.htm not found next to the DB folder. Enter its path.\"}";
            Map<String, String[]> all = OpsRunner.docProperties(help);
            for (String name : OpsRunner.miscProperties(help)) {
                String[] v = all.get(name);
                if (!first) sb.append(","); first = false;
                sb.append("{\"name\":").append(js(name)).append(",\"info\":")
                  .append(js(v == null ? "" : "Type " + v[0] + ", default " + v[1])).append("}");
            }
        } else {
            File[] fs = new File(s.rsdPath).listFiles((d, n) -> n.toLowerCase().endsWith(".rsb"));
            if (fs != null) {
                Arrays.sort(fs);
                for (File f : fs) {
                    try {
                        OpsRunner.Proc pr = OpsRunner.parseRsb(f);
                        if (!first) sb.append(","); first = false;
                        sb.append("{\"name\":").append(js(pr.name)).append(",\"params\":[");
                        for (int i = 0; i < pr.inputs.size(); i++) {
                            OpsRunner.Param q = pr.inputs.get(i);
                            if (i > 0) sb.append(",");
                            sb.append("{\"name\":").append(js(q.name)).append(",\"type\":").append(js(q.type))
                              .append(",\"required\":").append(q.required).append("}");
                        }
                        sb.append("],\"outputs\":[");
                        for (int i = 0; i < pr.outputs.size(); i++) {
                            if (i > 0) sb.append(",");
                            sb.append(js(pr.outputs.get(i).name));
                        }
                        sb.append("]}");
                    } catch (Exception ignore) {}
                }
            }
        }
        return sb.append("],\"help\":").append(js(help(p, s))).append("}").toString();
    }

    static String help(Map<String, String> p, AppState s) {
        String h = p.getOrDefault("help", "").trim();
        return h.isEmpty() ? OpsRunner.findHelp(s.rsdPath) : h;
    }

    static String start(Map<String, String> p) {
        AppState s = AppState.get();
        if (!s.connected) return "{\"error\":\"Not connected\"}";
        String mode = p.getOrDefault("mode", "proc");
        if (mode.equals("cud") && p.getOrDefault("confirm", "").isBlank())
            return "{\"error\":\"CUD writes to the account. Type the TEST account name to confirm.\"}";
        if (!mode.equals("cud") && p.getOrDefault("items", "").isBlank())
            return "{\"error\":\"Select at least one item\"}";
        Job j = new Job();
        j.id = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        j.mode = mode;
        JOBS.put(j.id, j);
        final String conn = s.connectionString, rsd = s.rsdPath, help = help(p, s);
        Thread t = new Thread(() -> {
            File log = null;
            try {
                log = File.createTempFile("ops_", ".log");
                try (Connection c = DriverManager.getConnection(StaticDriverTester.withLogging(conn, log.getAbsolutePath()))) {
                    Map<String, String> a = new HashMap<>();
                    a.put("procs", p.getOrDefault("items", ""));
                    a.put("props", p.getOrDefault("items", ""));
                    a.put("tables", p.getOrDefault("items", ""));
                    a.put("include-auth", p.getOrDefault("auth", "false"));
                    a.put("proc-values", p.getOrDefault("values", ""));
                    a.put("cud-tag", p.getOrDefault("tag", "R1"));
                    a.put("cud-seed", p.getOrDefault("seed", ""));
                    a.put("cud-cleanup", p.getOrDefault("cleanup", "true"));
                    if (mode.equals("proc")) OpsRunner.procTests(c, rsd, help, a, log, 100, j.recs);
                    else if (mode.equals("props")) OpsRunner.propTests(c, conn, "", help, a, j.recs);
                    else OpsRunner.cudTests(c, rsd, a, log, 100, j.recs);
                }
                j.status = "done";
            } catch (Throwable e) {
                j.error = StaticDriverTester.msg(e); j.status = "error";
            } finally { if (log != null) log.delete(); }
        }, "ops-" + j.id);
        t.setDaemon(true);
        t.start();
        return "{\"jobId\":" + js(j.id) + "}";
    }

    static String job(Map<String, String> p) {
        Job j = JOBS.get(p.getOrDefault("id", ""));
        if (j == null) return "{\"error\":\"Job not found\"}";
        int from = 0;
        try { from = Integer.parseInt(p.getOrDefault("from", "0")); } catch (Exception ignore) {}
        List<TestRecord> all = j.recs;
        int upto = all.size();
        StringBuilder sb = new StringBuilder("{\"status\":").append(js(j.status)).append(",\"error\":").append(js(j.error))
                .append(",\"next\":").append(upto).append(",\"results\":[");
        for (int i = Math.max(0, from); i < upto; i++) {
            TestRecord r = all.get(i);
            if (i > Math.max(0, from)) sb.append(",");
            sb.append("{\"object\":").append(js(r.object)).append(",\"category\":").append(js(r.category))
              .append(",\"testCase\":").append(js(r.testCase)).append(",\"query\":").append(js(r.query))
              .append(",\"status\":").append(js(r.status)).append(",\"result\":").append(js(r.result))
              .append(",\"comments\":").append(js(r.comments)).append(",\"request\":").append(js(r.request)).append("}");
        }
        return sb.append("]}").toString();
    }

    static void export(HttpExchange ex, Map<String, String> p) throws IOException {
        Job j = JOBS.get(p.getOrDefault("id", ""));
        if (j == null) { send(ex, 404, "{\"error\":\"Job not found\"}"); return; }
        File tmp = File.createTempFile("QGOps_", ".xlsx");
        OpsRunner.write(tmp, j.mode, new ArrayList<>(j.recs));
        byte[] data = java.nio.file.Files.readAllBytes(tmp.toPath());
        tmp.delete();
        ex.getResponseHeaders().set("Content-Type", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + j.mode + "_report_" + j.id + ".xlsx\"");
        ex.sendResponseHeaders(200, data.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(data); }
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
