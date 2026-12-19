package analysis;

import java.io.*;
import java.net.URL;
import java.nio.file.*;
import java.util.Map;
import java.util.regex.*;

/**
 * Captures outgoing HTTP requests made by CData JDBC drivers via the driver's
 * built-in Logfile/Verbosity logging feature.
 *
 * Usage:
 *   String augConn = RequestCapture.augment(connStr, logPath);
 *   // connect with augConn
 *   capture.markStart();
 *   // run one JDBC query
 *   HttpRequestInfo req = capture.readSince();
 */
public class RequestCapture {

    private final Path logFile;
    private long markedPos = 0;

    public RequestCapture(Path logFile) { this.logFile = logFile; }

    /** Append Logfile + Verbosity=5 to a CData JDBC connection string. */
    public static String augment(String connStr, Path logFile) {
        if (connStr == null) connStr = "";
        connStr = connStr
            .replaceAll("(?i);?\\bLogfile=[^;]*", "")
            .replaceAll("(?i);?\\bVerbosity=[^;]*", "")
            .replaceAll("^;+|;+$", "");
        String extra = "Logfile=" + logFile.toAbsolutePath() + ";Verbosity=5";
        return connStr.isEmpty() ? extra : connStr + ";" + extra;
    }

    /** Record current log file position — call immediately before executing a JDBC query. */
    public void markStart() throws IOException {
        markedPos = Files.exists(logFile) ? Files.size(logFile) : 0;
    }

    /** Read log entries appended since the last markStart() and extract the HTTP request. */
    public HttpRequestInfo readSince() throws IOException {
        if (!Files.exists(logFile)) return null;
        long size = Files.size(logFile);
        if (size <= markedPos) return null;
        int len = (int) Math.min(size - markedPos, 128 * 1024);
        byte[] buf = new byte[len];
        try (RandomAccessFile raf = new RandomAccessFile(logFile.toFile(), "r")) {
            raf.seek(markedPos);
            raf.readFully(buf);
        }
        return parse(new String(buf, "UTF-8"));
    }

    // ─── Log parser ───────────────────────────────────────────────────────────

    static HttpRequestInfo parse(String log) {
        // CData drivers log HTTP requests in various formats depending on driver version.
        // Patterns listed most-specific first.
        Pattern[] patterns = {
            // "HTTP GET https://..."
            Pattern.compile("\\bHTTP\\s+(GET|POST|PUT|PATCH|DELETE)\\s+(https?://[^\\s\"'<>]+)",
                            Pattern.CASE_INSENSITIVE),
            // "Executing GET https://..." or "Sending GET ..."
            Pattern.compile("\\b(?:Executing|Sending)[^:]*[: ]+(GET|POST|PUT|PATCH|DELETE)\\s+(https?://[^\\s\"'<>]+)",
                            Pattern.CASE_INSENSITIVE),
            // "Request: GET https://..."
            Pattern.compile("\\bRequest[^:]*:\\s*(GET|POST|PUT|PATCH|DELETE)\\s+(https?://[^\\s\"'<>]+)",
                            Pattern.CASE_INSENSITIVE),
            // Any "METHOD https://..." on the same line
            Pattern.compile("\\b(GET|POST|PUT|PATCH|DELETE)\\s+(https?://[^\\s\"'<>]+)",
                            Pattern.CASE_INSENSITIVE),
            // URL alone (method unknown)
            Pattern.compile("(https?://[^\\s\"'<>]{20,})",
                            Pattern.CASE_INSENSITIVE),
        };

        // Try to extract a request body / POST payload from the log
        String body = null;
        Matcher bm = Pattern.compile("(?i)(?:body|payload|post[- ]?data)[ \\t]*[:=]?[ \\t]*\\r?\\n?([\\s\\S]{1,4000})").matcher(log);
        if (bm.find()) {
            StringBuilder sb = new StringBuilder();
            for (String line : bm.group(1).split("\\r?\\n")) {
                if (line.isBlank() && sb.length() > 0) break;
                if (line.matches("(?i)^\\s*(?:\\[\\d+\\]\\s*)?(?:authorization|content-type|content-length|accept[\\w-]*|user-agent|host|cookie|connection|x-[\\w-]+)\\s*:.*")) continue;
                if (line.matches("^\\s*(?:\\d{4}-\\d{2}-\\d{2}|\\[\\d+\\]\\s*(?:HTTP|Executing|Sending|Request|Response)).*")) break;
                if (sb.length() > 0) sb.append('\n');
                sb.append(line.stripTrailing());
            }
            String b = sb.toString().trim();
            if (!b.isEmpty()) body = b;
        }

        for (Pattern p : patterns) {
            Matcher m = p.matcher(log);
            if (!m.find()) continue;
            boolean twoGroups = m.groupCount() >= 2;
            String method  = twoGroups ? m.group(1).toUpperCase() : "GET";
            String rawUrl  = twoGroups ? m.group(2) : m.group(1);
            rawUrl = rawUrl.replaceAll("[,;\"'>)\\]]+$", "").trim();
            try {
                URL url = new URL(rawUrl);
                String base = url.getProtocol() + "://" + url.getHost()
                              + (url.getPort() > 0 ? ":" + url.getPort() : "")
                              + url.getPath();
                Map<String, String> params = HttpRequestInfo.parseQuery(url.getQuery());
                return new HttpRequestInfo(method, base, params, body, log.strip());
            } catch (Exception ignored) {
                return new HttpRequestInfo(method, rawUrl, Map.of(), body, log.strip());
            }
        }
        return null;
    }
}
