package com.cdata.testfailure.rootcauseanalysisreport;

import io.github.cdimascio.dotenv.Dotenv;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Phase-3 API enricher — fetches Jira ticket details in parallel to provide
 * rich root-cause context in the HTML report modal.
 *
 * <p>Credentials are loaded from the project-root {@code .env} file:
 * {@code JIRA_USERNAME} and {@code JIRA_API_TOKEN}.
 *
 * <p>All calls are best-effort — failures are silently swallowed and the enrichment
 * map is returned with whatever succeeded.
 *
 * <p>Azure DevOps PR descriptions are <b>not</b> fetched via API; the git commit
 * body (already retrieved locally by {@link GitLogService}) is used instead.
 */
public final class Phase3ApiEnricher {

    private static final String JIRA_BASE             = "https://cdatajira.atlassian.net";
    private static final int    JIRA_PARALLEL_THREADS  = 8;

    /** Detail for a single Jira ticket. */
    public record JiraTicketDetail(
            String key,
            String summary,
            String description,   // plain-text extracted from Atlassian Document Format
            String status,
            String assignee,
            String majorVersionAffected  // e.g. "v25", "v26", or "" if not set
    ) {}

    /** Enrichment data fetched via REST APIs. */
    public record EnrichmentData(
            Map<String, JiraTicketDetail> jiraDetails,    // key → detail
            Map<Integer, String>          azurePrDescs    // prNumber → description
    ) {
        public static EnrichmentData empty() {
            return new EnrichmentData(Map.of(), Map.of());
        }
    }

    private final HttpClient http;
    private final String     jiraAuth;   // base-64 "user:token"
    private final boolean    hasJira;

    // ── Constructor ──────────────────────────────────────────────────────────

    public Phase3ApiEnricher() {
        Dotenv env = Dotenv.configure().ignoreIfMissing().load();

        String jiraUser  = env.get("JIRA_USERNAME",  "");
        String jiraToken = env.get("JIRA_API_TOKEN", "");

        this.hasJira = !jiraUser.isEmpty() && !jiraToken.isEmpty();

        String creds = jiraUser + ":" + jiraToken;
        this.jiraAuth = "Basic " + Base64.getEncoder().encodeToString(creds.getBytes(StandardCharsets.UTF_8));

        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    // ── Public API ───────────────────────────────────────────────────────────

    /**
     * Enriches all PRs with Jira ticket details and Azure DevOps PR descriptions.
     *
     * @param commits  all merged-PR commits for the date range
     * @return enrichment data (empty maps if credentials not configured)
     */
    public EnrichmentData enrich(List<PRCommit> commits) {
        Set<String> jiraKeys = new LinkedHashSet<>();
        for (PRCommit c : commits) jiraKeys.addAll(c.jiraKeys());

        System.out.println("[Phase-3][Enrich] Jira keys: " + jiraKeys.size()
                + (hasJira ? "" : " (skipped — JIRA credentials not set)"));

        Map<String, JiraTicketDetail> jiraDetails = hasJira
                ? fetchJiraDetailsParallel(jiraKeys) : new LinkedHashMap<>();

        System.out.println("[Phase-3][Enrich] Fetched Jira details: " + jiraDetails.size());

        return new EnrichmentData(Collections.unmodifiableMap(jiraDetails), Collections.emptyMap());
    }

    // ── Jira fetching ────────────────────────────────────────────────────────

    /**
     * Fetches Jira issue details in parallel (up to {@value #JIRA_PARALLEL_THREADS} threads).
     * Uses GET /rest/api/3/issue/{key}?fields=summary,description,status,assignee,versions,fixVersions
     */
    private Map<String, JiraTicketDetail> fetchJiraDetailsParallel(Set<String> keys) {
        if (keys.isEmpty()) return new LinkedHashMap<>();

        ExecutorService pool = Executors.newFixedThreadPool(
                Math.min(JIRA_PARALLEL_THREADS, keys.size()));
        ConcurrentHashMap<String, JiraTicketDetail> results = new ConcurrentHashMap<>();
        List<Future<?>> futures = new ArrayList<>();

        for (String key : keys) {
            futures.add(pool.submit(() -> {
                try {
                    String url = JIRA_BASE + "/rest/api/3/issue/" + key
                            + "?fields=summary,description,status,assignee,versions,fixVersions";
                    String body = httpGet(url, jiraAuth);
                    if (body == null) return;

                    String summary     = extractJsonStr(body, "\"summary\"");
                    String status      = extractNestedStr(body, "\"status\"", "\"name\"");
                    String assignee    = extractNestedStr(body, "\"assignee\"", "\"displayName\"");
                    String descText    = extractAdfDescription(body);
                    String majorVersion = extractVersionNames(body, "\"versions\"");
                    if (majorVersion.isEmpty()) {
                        majorVersion = extractVersionNames(body, "\"fixVersions\"");
                    }
                    results.put(key, new JiraTicketDetail(key, summary, descText, status, assignee, majorVersion));
                } catch (Exception e) {
                    System.out.println("[Phase-3][Enrich] Jira fetch failed for " + key + ": " + e.getMessage());
                }
            }));
        }

        // Wait for all with a 2-minute overall cap
        pool.shutdown();
        try {
            pool.awaitTermination(120, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        // Preserve insertion order of the input set
        Map<String, JiraTicketDetail> out = new LinkedHashMap<>();
        for (String key : keys) {
            if (results.containsKey(key)) out.put(key, results.get(key));
        }
        return out;
    }

    /**
     * Extracts version names from a Jira JSON array field like "versions" or "fixVersions".
     * Returns comma-separated names, e.g. "v25, v26" or "25.0, 26.0".
     */
    private static String extractVersionNames(String json, String arrayKey) {
        int ki = json.indexOf(arrayKey);
        if (ki < 0) return "";
        int arrStart = json.indexOf("[", ki);
        if (arrStart < 0) return "";
        int arrEnd = json.indexOf("]", arrStart);
        if (arrEnd < 0) return "";
        String arr = json.substring(arrStart + 1, arrEnd);
        if (arr.isBlank()) return "";

        // Extract all "name":"..." values from this array slice
        StringBuilder result = new StringBuilder();
        Pattern p = Pattern.compile("\"name\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
        Matcher m = p.matcher(arr);
        while (m.find()) {
            if (!result.isEmpty()) result.append(", ");
            result.append(m.group(1));
        }
        return result.toString();
    }

    /**
     * Extracts plain text from Atlassian Document Format (ADF) JSON inside the
     * "description" field. Falls back to empty string on parse failure.
     */
    private static String extractAdfDescription(String json) {
        // Find the "description" block
        int idx = json.indexOf("\"description\"");
        if (idx < 0) return "";
        String sub = json.substring(idx);

        // ADF: look for "text" leaf nodes recursively (simple regex approach)
        Pattern textPattern = Pattern.compile("\"text\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
        Matcher m = textPattern.matcher(sub);
        StringBuilder sb = new StringBuilder();
        int count = 0;
        while (m.find() && count < 80) { // cap at 80 text nodes to avoid huge blobs
            String txt = m.group(1)
                    .replace("\\n", "\n")
                    .replace("\\t", "  ")
                    .replace("\\\"", "\"")
                    .replace("\\\\", "\\");
            if (!txt.isBlank()) {
                sb.append(txt);
                // Add space between nodes unless last char is whitespace/newline
                if (!txt.endsWith("\n") && !txt.endsWith(" ")) sb.append(" ");
            }
            count++;
        }
        return sb.toString().trim();
    }

    // ── HTTP helper ──────────────────────────────────────────────────────────

    private String httpGet(String url, String authHeader) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", authHeader)
                    .header("Accept", "application/json")
                    .GET()
                    .timeout(Duration.ofSeconds(15))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) return resp.body();
        } catch (IOException | InterruptedException ignored) {}
        return null;
    }

    // ── JSON mini-parser helpers ──────────────────────────────────────────────

    /** Extract a top-level string value: "key": "value" */
    private static String extractJsonStr(String json, String key) {
        int ki = json.indexOf(key);
        if (ki < 0) return "";
        int ci = json.indexOf(":", ki + key.length());
        if (ci < 0) return "";
        int q1 = json.indexOf('"', ci + 1);
        if (q1 < 0) return "";
        StringBuilder sb = new StringBuilder();
        int i = q1 + 1;
        while (i < json.length()) {
            char c = json.charAt(i);
            if (c == '"') break;
            if (c == '\\' && i + 1 < json.length()) {
                char next = json.charAt(i + 1);
                switch (next) {
                    case 'n' -> { sb.append('\n'); i += 2; continue; }
                    case 't' -> { sb.append('\t'); i += 2; continue; }
                    case 'r' -> { i += 2; continue; }
                    default  -> { sb.append(next); i += 2; continue; }
                }
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    /**
     * Extract a nested string: first find "parentKey" block, then "childKey":"value" inside.
     */
    private static String extractNestedStr(String json, String parentKey, String childKey) {
        int pi = json.indexOf(parentKey);
        if (pi < 0) return "";
        int blockStart = json.indexOf("{", pi);
        if (blockStart < 0) return "";
        // Find matching closing brace
        int depth = 0, blockEnd = blockStart;
        for (int i = blockStart; i < json.length() && i < blockStart + 4000; i++) {
            if (json.charAt(i) == '{') depth++;
            else if (json.charAt(i) == '}') { depth--; if (depth == 0) { blockEnd = i; break; } }
        }
        String block = json.substring(blockStart, blockEnd + 1);
        return extractJsonStr(block, childKey);
    }

    // ── .env loader ──────────────────────────────────────────────────────────

}

