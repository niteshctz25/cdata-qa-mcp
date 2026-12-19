package analysis;

import java.net.URLDecoder;
import java.util.*;

public class HttpRequestInfo {
    public final String method;
    public final String baseUrl;
    public final Map<String, String> params;
    public final String body;
    public final String raw;

    public HttpRequestInfo(String method, String baseUrl,
                           Map<String, String> params, String body, String raw) {
        this.method  = method;
        this.baseUrl = baseUrl;
        this.params  = params != null ? Collections.unmodifiableMap(new LinkedHashMap<>(params)) : Map.of();
        this.body    = body;
        this.raw     = raw;
    }

    private static final Set<String> SKIP = Set.of(
        "access_token","token","oauth_token","auth","signature",
        "timestamp","nonce","_","t","session","sessionid","request_token"
    );

    public boolean isSameAs(HttpRequestInfo o) {
        if (o == null) return false;
        if (!Objects.equals(method,  o.method))  return false;
        if (!Objects.equals(baseUrl, o.baseUrl)) return false;
        return meaningful(params).equals(meaningful(o.params))
            && norm(body).equals(norm(o.body));
    }

    private static Map<String, String> meaningful(Map<String, String> p) {
        Map<String, String> r = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (p != null) p.forEach((k, v) -> {
            if (!SKIP.contains(k.toLowerCase())) r.put(k.toLowerCase(), v);
        });
        return r;
    }

    private static String norm(String s) { return s == null ? "" : s.trim(); }

    @Override public String toString() {
        StringBuilder q = new StringBuilder();
        params.forEach((k, v) -> {
            if (SKIP.contains(k.toLowerCase())) return;
            if (q.length() > 0) q.append('&');
            q.append(k);
            if (!v.isEmpty()) q.append('=').append(v);
        });
        String url = baseUrl + (q.length() == 0 ? "" : "?" + q);
        boolean hasBody = body != null && !body.isBlank();
        if ("GET".equals(method) || !hasBody) return method + " " + url;
        return method + " " + url + "\n" + body.strip();
    }

    public static Map<String, String> parseQuery(String q) {
        if (q == null || q.isBlank()) return Map.of();
        Map<String, String> m = new LinkedHashMap<>();
        for (String pair : q.split("&")) {
            int eq = pair.indexOf('=');
            try {
                if (eq > 0)
                    m.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                          URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                else if (!pair.isBlank())
                    m.put(URLDecoder.decode(pair, "UTF-8"), "");
            } catch (Exception ignored) {
                if (eq > 0) m.put(pair.substring(0, eq), pair.substring(eq + 1));
            }
        }
        return m;
    }
}
