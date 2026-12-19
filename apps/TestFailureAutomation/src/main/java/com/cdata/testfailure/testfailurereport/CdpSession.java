package com.cdata.testfailure.testfailurereport;

import java.net.URI;
import java.net.http.HttpClient;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal CDP (Chrome DevTools Protocol) WebSocket client.
 * Sends Runtime.evaluate commands and reads back the result value.
 * Package-private — only used by {@link CheckFailures}.
 */
final class CdpSession implements AutoCloseable {

    private final java.net.http.WebSocket ws;
    private final LinkedBlockingQueue<String> inbox = new LinkedBlockingQueue<>();
    private int nextId = 1;

    CdpSession(String wsUrl, HttpClient httpClient) throws Exception {
        ws = httpClient.newWebSocketBuilder()
            .buildAsync(URI.create(wsUrl), new java.net.http.WebSocket.Listener() {
                final StringBuilder buf = new StringBuilder();
                @Override
                public CompletionStage<?> onText(java.net.http.WebSocket webSocket,
                                                 CharSequence data, boolean last) {
                    buf.append(data);
                    if (last) { inbox.offer(buf.toString()); buf.setLength(0); }
                    webSocket.request(1);
                    return null;
                }
            }).join();
    }

    String evaluate(String js) throws Exception {
        int id = nextId++;
        String esc = js.replace("\\", "\\\\").replace("\"", "\\\"")
                       .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
        ws.sendText("{\"id\":" + id
                + ",\"method\":\"Runtime.evaluate\""
                + ",\"params\":{\"expression\":\"" + esc + "\""
                + ",\"returnByValue\":true}}", true).join();

        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            String msg = inbox.poll(1, TimeUnit.SECONDS);
            if (msg != null && msg.contains("\"id\":" + id)) return extractCdpValue(msg);
        }
        return "";
    }

    @Override public void close() {
        try { ws.sendClose(java.net.http.WebSocket.NORMAL_CLOSURE, "").join(); }
        catch (Exception ignored) {}
    }

    private static String extractCdpValue(String resp) {
        // Simple numeric/boolean/null value — safe, no backtracking
        Matcher m = Pattern.compile("\"value\"\\s*:\\s*(true|false|null|-?\\d+(?:\\.\\d+)?)").matcher(resp);
        if (m.find()) return m.group(1);

        // String value — scan character by character (O(n), no backtracking)
        int vi = resp.indexOf("\"value\"");
        if (vi < 0) return "";
        int ci = resp.indexOf(':', vi + 7);
        if (ci < 0) return "";
        // skip whitespace to find opening quote
        int qi = ci + 1;
        while (qi < resp.length() && resp.charAt(qi) != '"') qi++;
        if (qi >= resp.length()) return "";

        StringBuilder sb = new StringBuilder();
        boolean escaped = false;
        for (int i = qi + 1; i < resp.length(); i++) {
            char c = resp.charAt(i);
            if (escaped) {
                switch (c) {
                    case '"':  sb.append('"');  break;
                    case '\\': sb.append('\\'); break;
                    case 'n':  sb.append('\n'); break;
                    case 'r':  sb.append('\r'); break;
                    case 't':  sb.append('\t'); break;
                    default:   sb.append('\\'); sb.append(c); break;
                }
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                break;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
