package com.cdata.testfailure.testfailurereport;

import io.github.cdimascio.dotenv.Dotenv;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.awt.Desktop;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class CheckFailures {

    // ── dotenv: loads values from .env in the working directory ────────────────
    private static final Dotenv DOTENV = Dotenv.configure()
            .ignoreIfMissing()
            .load();

    // ── Non-sensitive constants ───────────────────────────────────────────────
    private static final String AZURE_DEVOPS_ORG     = "cdatasoftware";
    private static final String AZURE_DEVOPS_PROJECT = "drivers";
    private static final String AZURE_DEVOPS_REPO    = "drivers";
    private static final String JIRA_URL             = "https://cdatajira.atlassian.net";
    private static final String JIRA_PROJECT         = "DRIVERS";
    private static final String BUILD_REPORT_BASE_URL = "https://cdatabuildrep.azurewebsites.net/";
    private static final int    DEFAULT_BUILD_VERSION  = 25;
    private static       int    BUILD_VERSION          = DEFAULT_BUILD_VERSION;
    private static final DateTimeFormatter URL_DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter UI_DATE_FORMAT  = DateTimeFormatter.ofPattern("MM/dd/yyyy");

    /**
     * Maps normalized provider name (lowercase, Provider prefix stripped) → exact Jira component.
     * Loaded from {@code provider-jira-map.csv} in the working directory at startup.
     * If the file is missing or empty, falls back to a small built-in default set.
     */
    private static final Map<String, String> JIRA_COMPONENT_MAP = loadJiraComponentMap();

    /**
     * PR authors to ignore when counting open Azure DevOps PRs.
     * Loaded from {@code pr-ignore-authors.txt} (one name per line, # comments).
     * Falls back to built-in defaults if the file is missing.
     */
    private static final Set<String> PR_IGNORE_AUTHORS = loadPrIgnoreAuthors();

    /**
     * Jira assignees to ignore when counting In Progress / Code Review tickets.
     * Loaded from {@code jira-ignore-assignees.txt} (one display name per line, # comments).
     * Names are used in a JQL {@code assignee NOT IN (...)} clause.
     */
    private static final List<String> JIRA_IGNORE_ASSIGNEES = loadJiraIgnoreAssignees();

    // ── Sensitive credentials – loaded from .env ─────────────────────────────
    // .trim() guards against stray leading/trailing whitespace in .env values,
    // which would otherwise be sent verbatim in auth headers and rejected (e.g. Azure 401).
    private static final String AZURE_DEVOPS_PAT     = DOTENV.get("AZURE_DEVOPS_PAT",     "").trim();
    private static final String JIRA_USERNAME         = DOTENV.get("JIRA_USERNAME",         "").trim();
    private static final String JIRA_API_TOKEN        = DOTENV.get("JIRA_API_TOKEN",        "").trim();
    private static final String BUILD_REPORT_USERNAME = DOTENV.get("BUILD_REPORT_USERNAME", "").trim();
    private static final String BUILD_REPORT_PASSWORD = DOTENV.get("BUILD_REPORT_PASSWORD", "").trim();

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();

    // ══════════════════════════════════════════════════════════════════════════
    //  MAIN
    // ══════════════════════════════════════════════════════════════════════════

    public static void main(String[] args) {
        long startTimeMs = System.currentTimeMillis();
        try {
            // 0. Resolve build version from args (e.g. "v26" or "26"), default 25
            BUILD_VERSION = DateUtil.resolveVersion(args);
            boolean isLatestMode = DateUtil.isLatestReportMode(args);
            LocalDate targetDate = DateUtil.resolveTargetDate(args);
            String dateForUrl = DateUtil.toUrlDate(targetDate);
            String dateDisplay = DateUtil.toUiDate(targetDate);

            System.out.println("=== NUnit Test Failure Report ===");
            System.out.println("Date   : " + dateDisplay + " (URL=" + dateForUrl + ")");
            System.out.println("Version: " + BUILD_VERSION);
            System.out.println();

            // 1. Fetch test results from the strict Test Results tab URL
            List<TestResult> testResults;
            try {
                testResults = fetchTestResults(dateForUrl, isLatestMode);
            } catch (Exception e) {
                if (isLatestMode) {
                    System.out.println("Fetch failed for " + dateDisplay + ": " + e.getMessage());
                    testResults = List.of(); // trigger fallback below
                } else {
                    throw e;
                }
            }
            System.out.println("Total test results extracted: " + testResults.size());

            // 1b. Auto-fallback: if "latest report" mode and today returned no results, try yesterday
            if (testResults.isEmpty() && isLatestMode) {
                LocalDate yesterday = targetDate.minusDays(1);
                String yDateForUrl = DateUtil.toUrlDate(yesterday);
                String yDateDisplay = DateUtil.toUiDate(yesterday);
                System.out.println();
                System.out.println("No test results found for Version " + BUILD_VERSION
                        + " on " + targetDate.format(DateTimeFormatter.ofPattern("MMMM d, yyyy"))
                        + ". Automatically falling back to " + yDateDisplay + "...");
                System.out.println();
                dateForUrl = yDateForUrl;
                dateDisplay = yDateDisplay;
                targetDate = yesterday;
                testResults = fetchTestResults(dateForUrl);
                System.out.println("Total test results extracted: " + testResults.size());
            }

            // 2. Filter failing NUnit providers (passed < total)
            List<ProviderFailure> failures = getFailingProviders(testResults);
            System.out.println("Failing NUnit providers    : " + failures.size());

            // 3. Parallel enrichment via 3 agents (Jira, PR, Failure History)
            boolean hasJiraCreds = !safe(JIRA_USERNAME).isEmpty()
                                && !safe(JIRA_API_TOKEN).isEmpty();
            boolean hasAzureCreds = !safe(AZURE_DEVOPS_PAT).isEmpty();
            EnrichmentOrchestrator.enrichAll(failures, dateForUrl, hasJiraCreds, hasAzureCreds);

            // 4. Sort: providers with NO ongoing work first, then longest-failing first
            //    Tier 0: No open PRs, no Jira In Progress, no Code Review, no Ticket Raised
            //    Tier 1: Ticket Raised only (New/Ready) — someone acknowledged but hasn't started
            //    Tier 2: Active work (In Progress / Code Review / Open PR)
            //    Within tiers: longest failure duration first (earliest date)
            //    Same date → most tests failing first
            //    Tiebreaker: alphabetical by provider name
            failures.sort((a, b) -> {
                int aTier = sortTier(a);
                int bTier = sortTier(b);
                if (aTier != bTier) return Integer.compare(aTier, bTier);
                // Within same group, sort by failure date (earliest = longest failing = first)
                int dateCmp = extractFailureDateForSort(a.failureSince)
                        .compareTo(extractFailureDateForSort(b.failureSince));
                if (dateCmp != 0) return dateCmp;
                // Same date → most tests failing first (higher failed count = higher priority)
                int failedCmp = Integer.compare(b.total - b.passed, a.total - a.passed);
                if (failedCmp != 0) return failedCmp;
                // Tiebreaker: alphabetical
                return String.CASE_INSENSITIVE_ORDER.compare(a.provider, b.provider);
            });

            // 5. Generate HTML report
            String html = generateHtmlReport(failures, dateDisplay, hasJiraCreds, hasAzureCreds, startTimeMs);
            Path reportsDir = Paths.get("reports");
            Files.createDirectories(reportsDir);
            Path reportPath = reportsDir.resolve("providers-report-v" + BUILD_VERSION + ".html").toAbsolutePath();
            Files.writeString(reportPath, html, StandardCharsets.UTF_8);
            System.out.println("\nReport saved: " + reportPath);

            // 6. Open in default browser
            openInBrowser(reportPath);

            // 7. Console summary
            System.out.println("\n--- Failing Providers ---");
            if (failures.isEmpty()) {
                System.out.println("All NUnit tests are passing!");
            } else {
                System.out.printf("%-40s %-15s %-10s %-30s%n", "Provider", "NUnit", "Pass %", "Failure Started");
                System.out.println("-".repeat(95));
                for (ProviderFailure f : failures) {
                    System.out.printf("%-40s %-15s %5.1f%% %-30s%n",
                            f.provider, f.nunitResult, f.passRate, f.failureSince);
                }
            }

        } catch (Exception e) {
            System.out.println("Error: " + e.getMessage());
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  DATA FETCHING
    // ══════════════════════════════════════════════════════════════════════════

    private static String buildReportUrl(String dateIso) {
        return BUILD_REPORT_BASE_URL
                + "?ActiveTab=tests"
                + "&SelectedTargets="
                + "&Version=" + BUILD_VERSION
                + "&Date=" + URLEncoder.encode(dateIso, StandardCharsets.UTF_8)
                + "&__Invariant=Date"
                + "&BuildRegion=US"
                + "&TargetFilter=Main";
    }

    private static List<TestResult> fetchTestResults(String dateIso) throws Exception {
        return fetchTestResults(dateIso, false);
    }

    private static List<TestResult> fetchTestResults(String dateIso, boolean quickProbe) throws Exception {
        String url = buildReportUrl(dateIso);
        System.out.println("Target URL: " + url);

        // Strategy 1: Edge CDP browser (handles Azure AD SSO + pagination)
        int maxAttempts = quickProbe ? 1 : 2;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                List<TestResult> results = fetchTestResultsFromBrowser(dateIso, quickProbe);
                if (!results.isEmpty()) return results;
            } catch (Exception e) {
                System.out.println("Browser fetch attempt " + attempt + " failed: " + e.getMessage());
                if (attempt < 2) Thread.sleep(1500);
            }
        }

        // Strategy 2: Direct HTTP fallback (if SSO is not required)
        try {
            org.jsoup.Connection conn = Jsoup.connect(url)
                    .userAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                    .timeout(30_000).maxBodySize(0).followRedirects(true);

            if (!safe(BUILD_REPORT_USERNAME).isEmpty() && !safe(BUILD_REPORT_PASSWORD).isEmpty()) {
                String cred = safe(BUILD_REPORT_USERNAME) + ":" + safe(BUILD_REPORT_PASSWORD);
                conn.header("Authorization", "Basic "
                        + Base64.getEncoder().encodeToString(cred.getBytes(StandardCharsets.UTF_8)));
            }
            Document doc = conn.get();
            List<TestResult> results = parseHtmlTable(doc);
            if (!results.isEmpty()) {
                System.out.println("Parsed " + results.size() + " results via direct HTTP.");
                return results;
            }
        } catch (Exception e) {
            System.out.println("Direct HTTP also failed: " + e.getMessage());
        }

        // In quick-probe mode, return empty rather than throwing — caller will fallback
        if (quickProbe) {
            System.out.println("Quick probe: no data found for this date.");
            return List.of();
        }

        throw new IOException(
            "Could not fetch test data from the build report website.\n"
          + "  • Ensure Microsoft Edge is installed and you have network access.\n"
          + "  • On first run the browser will ask you to sign in with your Microsoft account.");
    }

    // ── Edge CDP browser scraping (no msedgedriver needed) ────────────────────

    private static final int CDP_PORT = 9223;
    private static final int PAGE_REFRESH_RETRIES = 8;

    private static List<TestResult> fetchTestResultsFromBrowser(String dateIso, boolean quickProbe) throws Exception {
        System.out.println("Launching browser (Chrome preferred) via CDP (no driver needed)...");
        System.out.println("  (Sign in with your Microsoft account if prompted)");

        String edgePath = findEdgeBinary();
        Path profileDir = Paths.get(System.getProperty("user.home"), ".cdatabuildrep-session");
        Files.createDirectories(profileDir);
        clearEdgeLockfile(profileDir);

        Process edge = new ProcessBuilder(edgePath,
                "--remote-debugging-port=" + CDP_PORT,
                "--user-data-dir=" + profileDir,
                "--no-first-run", "--disable-default-apps",
                "--disable-extensions", "--disable-gpu",
                buildReportUrl(dateIso))
                .redirectErrorStream(true).start();

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (edge.isAlive()) edge.destroyForcibly();
        }));

        try {
            String wsUrl = waitForCdpEndpoint();
            System.out.println("  CDP connected.");

            try (CdpSession cdp = new CdpSession(wsUrl, HTTP_CLIENT)) {
                System.out.println("  Waiting for authentication...");
                for (int i = 0; i < 120; i++) {
                    String title = cdp.evaluate("document.title");
                    if (!title.isEmpty()
                            && !title.toLowerCase().contains("sign in")
                            && !title.toLowerCase().contains("login")) break;
                    Thread.sleep(1000);
                }
                System.out.println("  Authenticated. Waiting for page to render...");
                Thread.sleep(4000);

                stabilizeAndRefreshPage(cdp, quickProbe);

                return scrapeAllPages(cdp);
            }
        } finally {
            edge.destroyForcibly();
            edge.waitFor(5, TimeUnit.SECONDS);
            System.out.println("  Browser closed.");
        }
    }

    private static String findEdgeBinary() throws IOException {
        // Prefer Google Chrome (Edge has been unreliable); fall back to Edge if Chrome is absent.
        for (String p : List.of(
                "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe",
                "C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe",
                Paths.get(System.getProperty("user.home"),
                        "AppData", "Local", "Google", "Chrome", "Application", "chrome.exe").toString(),
                "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe",
                "C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe")) {
            if (Files.exists(Path.of(p))) return p;
        }
        throw new IOException("Neither Google Chrome nor Microsoft Edge was found.");
    }

    /** Removes Edge crash-recovery artifacts so the next launch skips the "Restore pages" dialog. */
    private static void clearEdgeLockfile(Path profileDir) {
        try {
            Files.deleteIfExists(profileDir.resolve("lockfile"));
            // Delete session files that trigger "Restore pages" after a force-kill
            Path def = profileDir.resolve("Default");
            for (String f : new String[]{"Last Session", "Current Session", "Last Tabs", "Current Tabs"}) {
                Files.deleteIfExists(def.resolve(f));
            }
        } catch (Exception ignored) {}
    }

    private static String waitForCdpEndpoint() throws Exception {
        String endpoint = "http://localhost:" + CDP_PORT + "/json";
        for (int i = 0; i < 30; i++) {
            Thread.sleep(1000);
            try {
                HttpResponse<String> r = HTTP_CLIENT.send(
                        HttpRequest.newBuilder().uri(URI.create(endpoint))
                                .timeout(Duration.ofSeconds(3)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                Matcher m = Pattern.compile("\"webSocketDebuggerUrl\"\\s*:\\s*\"([^\"]+)\"").matcher(r.body());
                if (m.find()) return m.group(1);
            } catch (Exception ignored) {}
        }
        throw new IOException("Edge CDP did not respond within 30 s.");
    }

    // JavaScript to extract test rows — finds Provider links directly (table-structure independent)
    // Returns one row per line: "ProductName|passed/total"
    private static final String SCRAPE_TABLE_JS =
        "(function(){"
      + "var lines=[];"
      + "var seen={};"
      // find every anchor whose text starts with "Provider"
      + "var anchors=document.querySelectorAll('a');"
      + "for(var i=0;i<anchors.length;i++){"
      +   "var name=(anchors[i].textContent||'').replace(/[\\n\\r\\t]+/g,' ').trim();"
      +   "if(!name||name.toLowerCase().indexOf('provider')!==0)continue;"
      +   "if(seen[name.toLowerCase()])continue;"
      // walk up to parent row — <tr>, <li>, or element with role=row
      +   "var row=anchors[i].parentElement;"
      +   "while(row){"
      +     "var tag=row.tagName;"
      +     "if(tag==='TR'||tag==='LI'||(row.getAttribute&&row.getAttribute('role')==='row'))break;"
      +     "row=row.parentElement;"
      +   "}"
      +   "if(!row)continue;"
      // collect all td/th/div children that could be data cells
      +   "var cells=row.querySelectorAll('td,th');"
      +   "if(cells.length<2){"
      // fallback: direct children divs/spans as cells
      +     "cells=row.children;"
      +   "}"
      +   "if(!cells||cells.length<2)continue;"
      // NUnit is typically the second cell — search first 4 cells for digits/digits
      +   "var nunit='';"
      +   "for(var j=1;j<Math.min(cells.length,5);j++){"
      +     "var nm=(cells[j].textContent||'').replace(/[\\s]+/g,'').match(/(\\d+)\\/(\\d+)/);"
      +     "if(nm){nunit=nm[1]+'/'+nm[2];break;}"
      +   "}"
      +   "if(!nunit)continue;"
      +   "seen[name.toLowerCase()]=true;"
      +   "lines.push(name+'|'+nunit);"
      + "}"
      + "return lines.join('\\n');"
      + "})()";

    // JavaScript to click "Next" page button
    private static final String CLICK_NEXT_JS =
        "(function(){var links=document.querySelectorAll('.pagination a,nav a,li a,[class*=page] a');"
      + "for(var i=0;i<links.length;i++){var txt=links[i].textContent.trim();"
      + "var aria=(links[i].getAttribute('aria-label')||'').toLowerCase();"
      + "var ok=txt==='\\u203A'||txt==='\\u00BB'||txt==='>'||txt.toLowerCase()==='next'||aria.indexOf('next')>=0;"
      + "if(ok&&links[i].offsetParent!==null){var p=links[i].parentElement;"
      + "if(p&&(p.className||'').indexOf('disabled')<0){links[i].click();return 'true';}}}return 'false';})()";

    private static final String ENSURE_TEST_RESULTS_TAB_JS =
        "(function(){var e=document.querySelector('[href*=\"ActiveTab=tests\"],a[data-tab*=\"test\"],button[data-tab*=\"test\"]');"
      + "if(e){e.click();return 'clicked';}"
      + "var nodes=document.querySelectorAll('a,button,li,span');"
      + "for(var i=0;i<nodes.length;i++){var t=(nodes[i].textContent||'').toLowerCase().trim();"
      + "if(t==='test results'){nodes[i].click();return 'clicked';}}return 'none';})()";

    private static final String APPLY_FAILED_ONLY_FILTER_JS =
        "(function(){var nodes=document.querySelectorAll('input,button,a,label,span');"
      + "for(var i=0;i<nodes.length;i++){var t=(nodes[i].textContent||nodes[i].value||'').toLowerCase();"
      + "if(t.indexOf('failed only')>=0||t==='failed'){if(nodes[i].click){nodes[i].click();return 'clicked';}}}"
      + "return 'none';})()";

    // JavaScript: find the first failed NUnit test row and click "When did this start failing"
    private static final String CLICK_FAILURE_HISTORY_JS =
        "(function(){"
      + "var rows=document.querySelectorAll('table tr');"
      + "for(var i=0;i<rows.length;i++){"
      +   "var cells=rows[i].querySelectorAll('td');"
      +   "if(cells.length<2)continue;"
      +   "var hasFailed=false;"
      +   "for(var j=0;j<cells.length;j++){"
      +     "var t=cells[j].textContent.trim().toLowerCase();"
      +     "if(t==='failed'||t==='fail'){hasFailed=true;break;}"
      +   "}"
      +   "if(!hasFailed)continue;"
      // Found a failed row — look for "When did this start failing" link
      +   "var links=rows[i].querySelectorAll('a,button,span');"
      +   "for(var k=0;k<links.length;k++){"
      +     "var lt=links[k].textContent.toLowerCase();"
      +     "if(lt.indexOf('when')>=0&&lt.indexOf('start')>=0){"
      +       "links[k].click();return 'clicked';}"
      +   "}"
      // Also check the next sibling row (details row pattern)
      +   "var next=rows[i].nextElementSibling;"
      +   "if(next){"
      +     "var nlinks=next.querySelectorAll('a,button,span');"
      +     "for(var k=0;k<nlinks.length;k++){"
      +       "var lt=nlinks[k].textContent.toLowerCase();"
      +       "if(lt.indexOf('when')>=0&&lt.indexOf('start')>=0){"
      +         "nlinks[k].click();return 'clicked';}"
      +     "}"
      +   "}"
      +   "return 'found-no-link';"
      + "}"
      // Broader: search entire page for the link
      + "var all=document.querySelectorAll('a,button,span');"
      + "for(var i=0;i<all.length;i++){"
      +   "var t=all[i].textContent.toLowerCase();"
      +   "if(t.indexOf('when')>=0&&t.indexOf('start')>=0&&t.indexOf('fail')>=0){"
      +     "all[i].click();return 'clicked-broad';}"
      + "}"
      + "return 'none';"
      + "})()";

    // JavaScript: collect failed rows (name + short details) from the visible test table.
    // Rows joined by ~~ROW~~, name/details by ~~COL~~ (no JSON library available).
    private static final String EXTRACT_FAILED_TESTS_JS =
        "(function(){var out=[];var rows=document.querySelectorAll('table tr');"
      + "for(var i=0;i<rows.length&&out.length<300;i++){var r=rows[i];if(r.offsetParent===null)continue;"
      + "var c=r.querySelectorAll('td');if(c.length<3)continue;"
      + "var res=(c[1].textContent||'').trim().toLowerCase();if(res.indexOf('fail')<0&&res.indexOf('error')<0)continue;"
      + "var nm=((c[0].innerText||c[0].textContent||'').split('\\n')[0]||'').trim();"
      + "var dt=(c[2].innerText||c[2].textContent||'').replace(/\\s+/g,' ').trim().substring(0,300);"
      + "if(nm)out.push(nm+'~~COL~~'+dt);}"
      + "return out.join('~~ROW~~');})()";

    private static void captureFailedTests(CdpSession cdp, ProviderFailure pf) {
        if (!pf.failedTests.isEmpty()) return;
        try {
            String raw = safe(cdp.evaluate(EXTRACT_FAILED_TESTS_JS));
            if (raw.isBlank()) return;
            List<String[]> tests = new ArrayList<>();
            for (String row : raw.split("~~ROW~~")) {
                String[] parts = row.split("~~COL~~", 2);
                if (!parts[0].isBlank()) tests.add(new String[]{parts[0].trim(), parts.length > 1 ? parts[1].trim() : ""});
            }
            pf.failedTests = tests;
        } catch (Exception ignored) {
            // failure list is best-effort; the report still renders without it
        }
    }

    // JavaScript: extract text content from the Failure History popup/modal.
    // IMPORTANT: only return text that actually contains a date (digits) and "ago" or "fail",
    // to prevent accidentally capturing the page title/nav ("Driver Build Reports...").
    private static final String EXTRACT_FAILURE_HISTORY_JS =
        "(function(){"
      + "var DATE_RE=/\\d{4}[-\\/]\\d{1,2}[-\\/]\\d{1,2}/;"
      + "var AGO_RE=/\\d+\\s*days?\\s*ago/i;"
      // 1. Known popup/modal selectors
      + "var sels='.modal,[role=dialog],[class*=modal],[class*=popup],[class*=dialog],.popover,[class*=history],[class*=tooltip]';"
      + "var els=document.querySelectorAll(sels);"
      + "for(var i=0;i<els.length;i++){"
      +   "var e=els[i];"
      +   "if(e.offsetParent===null||e.style.display==='none'||e.style.visibility==='hidden')continue;"
      +   "var t=(e.textContent||'').trim();"
      +   "if((DATE_RE.test(t)||AGO_RE.test(t))){"
      +     "return t.substring(0,Math.min(t.length,300));"
      +   "}"
      + "}"
      // 2. Any fixed/absolute element with z-index > 100 that appeared recently
      + "var all=document.querySelectorAll('div,section,span');"
      + "for(var i=all.length-1;i>=Math.max(0,all.length-80);i--){"
      +   "var e=all[i];var s=window.getComputedStyle(e);"
      +   "var z=parseInt(s.zIndex||0);"
      +   "if(z>100&&(s.position==='fixed'||s.position==='absolute')){"
      +     "var t=(e.textContent||'').trim();"
      +     "if((DATE_RE.test(t)||AGO_RE.test(t))){"
      +       "return t.substring(0,Math.min(t.length,300));"
      +     "}"
      +   "}"
      + "}"
      + "return 'none';"
      + "})()";

    // JavaScript: close the currently visible popup/modal
    private static final String CLOSE_POPUP_JS =
        "(function(){"
      + "var bs=document.querySelectorAll('[class*=close],button.close,[aria-label=Close],[class*=dismiss]');"
      + "for(var i=0;i<bs.length;i++){if(bs[i].offsetParent!==null){bs[i].click();return 'closed';}}"
      + "var all=document.querySelectorAll('button,span,a');"
      + "for(var i=0;i<all.length;i++){var t=all[i].textContent.trim();"
      + "if(t==='\\u00D7'||t==='X'||t==='\\u2715'||t.toLowerCase()==='close'){"
      + "all[i].click();return 'closed-text';}}"
      + "document.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape',code:'Escape',keyCode:27}));"
      + "return 'escape';"
      + "})()";

    private static void stabilizeAndRefreshPage(CdpSession cdp, boolean quickProbe) throws Exception {
        int maxRetries = quickProbe ? 1 : PAGE_REFRESH_RETRIES;
        int rowWaitSec = quickProbe ? 15 : 60;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            String pageTitle = safe(cdp.evaluate("document.title"));
            String tableCount = safe(cdp.evaluate("document.querySelectorAll('table').length"));
            String rowCount = safe(cdp.evaluate("document.querySelectorAll('table tbody tr').length"));

            System.out.println("  Page title: " + pageTitle);
            System.out.println("  Tables found: " + tableCount + ", rows: " + rowCount);

            // Ensure we are on the Test Results tab.
            cdp.evaluate(ENSURE_TEST_RESULTS_TAB_JS);

            // Click "Load Results" if present after each refresh cycle.
            String loadResult = cdp.evaluate("(function(){var bs=document.querySelectorAll('button');"
                + "for(var i=0;i<bs.length;i++){if(bs[i].textContent.toLowerCase().indexOf('load')>=0)"
                + "{bs[i].click();return 'clicked: '+bs[i].textContent;}}return 'none';})()");
            if (loadResult.startsWith("clicked")) {
                System.out.println("  Load Results: " + loadResult);
                Thread.sleep(8000);   // let async data fetch begin before polling
            }

            waitForRows(cdp, rowWaitSec);
            rowCount = safe(cdp.evaluate("document.querySelectorAll('table tbody tr').length"));
            if (parseIntOrZero(rowCount) > 0) return;

            // In quick-probe mode, bail out immediately — no point retrying
            if (quickProbe) return;

            if (!shouldForceRefresh(pageTitle) && attempt >= 3) return;

            System.out.println("  Refresh attempt " + attempt + "/" + maxRetries + " (no rows yet)...");
            cdp.evaluate("location.reload(); 'reloaded';");
            Thread.sleep(3000);
        }
    }

    private static boolean shouldForceRefresh(String pageTitle) {
        String t = safe(pageTitle).toLowerCase(Locale.ROOT);
        return t.contains("error")
                || t.contains("forbidden")
                || t.contains("unauthorized")
                || t.contains("sign in")
                || t.contains("login");
    }

    private static int parseIntOrZero(String value) {
        try {
            return Integer.parseInt(safe(value).trim());
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static List<TestResult> scrapeAllPages(CdpSession cdp) throws Exception {
        List<TestResult> all = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        int pageNum = 1;

        while (true) {
            System.out.println("  Scraping page " + pageNum + "...");

            String raw = cdp.evaluate(SCRAPE_TABLE_JS);

            int before = all.size();

            for (String line : raw.split("\n")) {
                line = line.trim();
                if (line.isEmpty()) continue;
                int pipe = line.indexOf('|');
                if (pipe < 0) continue;
                String product = line.substring(0, pipe).trim();
                String nunit   = line.substring(pipe + 1).trim();
                if (product.isEmpty() || nunit.isEmpty()) continue;

                String dedupeKey = normalizeProvider(product).toLowerCase(Locale.ROOT);
                if (dedupeKey.isEmpty() || !seen.add(dedupeKey)) continue;
                all.add(new TestResult(product, nunit, "", "", ""));
            }
            System.out.println("    new: " + (all.size() - before) + " | total: " + all.size());

            String hasNext = cdp.evaluate(CLICK_NEXT_JS);
            if (!"true".equals(hasNext)) break;
            waitForRows(cdp, 20);
            pageNum++;
        }
        return all;
    }

    private static void waitForRows(CdpSession cdp, int timeoutSeconds) throws Exception {
        String countJs =
            "(function(){var c=0,a=document.querySelectorAll('a');"
          + "for(var i=0;i<a.length;i++){if((a[i].textContent||'').trim().toLowerCase().indexOf('provider')===0)c++;}"
          + "return c;})()";

        int stable = 0, prev = -1;
        long end = System.currentTimeMillis() + (timeoutSeconds * 1000L);
        while (System.currentTimeMillis() < end) {
            int cur = parseIntOrZero(cdp.evaluate(countJs));
            if (cur > 0 && cur == prev) {
                stable++;
                if (stable >= 3) {
                    System.out.println("  Provider rows stabilized: " + cur);
                    return;
                }
            } else {
                stable = 0;
            }
            prev = cur;
            Thread.sleep(1000);
        }
        System.out.println("  Warning: provider rows did not stabilize after " + timeoutSeconds + "s (last count: " + prev + ").");
    }

    // ── HTML Table Parsing (Jsoup) ────────────────────────────────────────────

    private static List<TestResult> parseHtmlTable(Document doc) {
        List<TestResult> results = new ArrayList<>();

        for (Element table : doc.select("table")) {
            Elements headerRows = table.select("thead tr");
            if (headerRows.isEmpty()) headerRows = table.select("tr:first-child");
            if (headerRows.isEmpty()) continue;

            Elements headerCells = headerRows.first().select("th, td");
            Map<String, Integer> colIdx = new LinkedHashMap<>();

            for (int i = 0; i < headerCells.size(); i++) {
                String h = headerCells.get(i).text().trim().toLowerCase();
                if (h.contains("product"))                            colIdx.put("product", i);
                else if (h.contains("nunit"))                         colIdx.put("nunit", i);
                else if (h.contains("junit"))                         colIdx.put("junit", i);
                else if (h.contains("runtime") || h.contains("time")) colIdx.put("time", i);
                else if (h.contains("message"))                       colIdx.put("message", i);
            }

            if (!colIdx.containsKey("product") || !colIdx.containsKey("nunit")) continue;

            Elements rows = table.select("tbody tr");
            if (rows.isEmpty()) {
                rows = table.select("tr");
                if (rows.size() > 1) rows = new Elements(rows.subList(1, rows.size()));
            }

            for (Element row : rows) {
                Elements cells = row.select("td");
                if (cells.isEmpty()) continue;

                String product = cellText(cells, colIdx.getOrDefault("product", -1));
                product = product.replaceAll("\\s+\\d{4,}$", "").trim();

                String nunit   = cellText(cells, colIdx.getOrDefault("nunit", -1));
                String junit   = cellText(cells, colIdx.getOrDefault("junit", -1));
                String time    = cellText(cells, colIdx.getOrDefault("time", -1));
                String message = cellText(cells, colIdx.getOrDefault("message", -1));

                if (!product.isEmpty()) {
                    results.add(new TestResult(product, nunit, junit, time, message));
                }
            }
            if (!results.isEmpty()) break;
        }
        return results;
    }

    private static String cellText(Elements cells, int index) {
        if (index < 0 || index >= cells.size()) return "";
        return cells.get(index).text().trim();
    }


    // ══════════════════════════════════════════════════════════════════════════
    //  FAILURE DETECTION
    // ══════════════════════════════════════════════════════════════════════════

    private static List<ProviderFailure> getFailingProviders(List<TestResult> results) {
        Map<String, ProviderFailure> failuresByProvider = new LinkedHashMap<>();
        for (TestResult r : results) {
            String nunit = safe(r.nunit).trim();
            if (!nunit.contains("/")) continue;

            String[] parts = nunit.split("/", 2);
            try {
                int passed = Integer.parseInt(parts[0].trim());
                int total  = Integer.parseInt(parts[1].trim());
                if (total > 0 && passed < total) {
                    String key = normalizeProvider(r.product).toLowerCase(Locale.ROOT);
                    // Keep original name (with Provider prefix) for display
                    ProviderFailure candidate = new ProviderFailure(r.product, nunit, passed, total);
                    ProviderFailure existing = failuresByProvider.get(key);
                    if (existing == null || candidate.passRate < existing.passRate) {
                        failuresByProvider.put(key, candidate);
                    }
                }
            } catch (NumberFormatException ignored) {}
        }
        return new ArrayList<>(failuresByProvider.values());
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  PR / JIRA CHECKING (returns counts per the user spec)
    // ══════════════════════════════════════════════════════════════════════════

    /** Cached Azure PR response body — fetched once and reused for all providers. */
    private static volatile String cachedAzurePrBody = null;

    /**
     * Fetches all active Azure DevOps PRs in a single HTTP call.
     * Returns the raw JSON response body for PR matching.
     * Used by {@link PrEnrichmentAgent} in its pre-fetch phase.
     */
    static String fetchAllActivePrBody() throws IOException, InterruptedException {
        String url = String.format(
                "https://dev.azure.com/%s/%s/_apis/git/repositories/%s/pullRequests"
                        + "?searchCriteria.status=active&$top=1000&api-version=7.1",
                AZURE_DEVOPS_ORG, AZURE_DEVOPS_PROJECT, AZURE_DEVOPS_REPO);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                        (":" + safe(AZURE_DEVOPS_PAT)).getBytes(StandardCharsets.UTF_8)))
                .header("Accept", "application/json")
                .GET().build();

        HttpResponse<String> response = HTTP_CLIENT.send(request,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        if (response.statusCode() >= 400) {
            System.out.printf("%n    [Azure WARN] HTTP %d%n", response.statusCode());
            return "";
        }
        String body = response.body();
        List<String> blocks = splitPrBlocks(body);
        System.out.printf("    [Azure] Fetched %d active PRs ($top=1000)%n", blocks.size());
        return body;
    }

    /** Find active Azure DevOps PRs matching the provider (uses cached body — backward compatible). */
    private static List<Integer> findMatchingPrIds(String provider, Collection<String> jiraKeys) throws IOException, InterruptedException {
        if (cachedAzurePrBody == null) {
            cachedAzurePrBody = fetchAllActivePrBody();
            if (cachedAzurePrBody.isEmpty()) return List.of();
        }
        return findMatchingPrIds(provider, jiraKeys, cachedAzurePrBody);
    }

    /**
     * Find active Azure DevOps PRs matching the provider, using a pre-fetched PR body.
     * Used by {@link PrEnrichmentAgent} when the body was pre-fetched in parallel.
     */
    static List<Integer> findMatchingPrIds(String provider, Collection<String> jiraKeys, String prBody) {
        String searchName = normalizeProvider(provider);
        if (searchName.isEmpty() || prBody == null || prBody.isEmpty()) return List.of();

        // Build all useful search variants for the provider name.
        String lowerRaw   = searchName.toLowerCase(Locale.ROOT);
        String lowerSplit = splitCamelCase(searchName).toLowerCase(Locale.ROOT);
        String lowerShortSpace = "";
        String lowerShortJoin  = "";
        if (lowerSplit.contains(" ")) {
            lowerShortSpace = lowerSplit.substring(0, lowerSplit.lastIndexOf(' ')).trim();
            lowerShortJoin  = lowerShortSpace.replace(" ", "");
        }

        Set<String> searchTerms = new LinkedHashSet<>();
        // "provider" prefix term is highly specific — e.g. "providerazure", "providergithub"
        searchTerms.add("provider" + lowerRaw);
        searchTerms.add(lowerRaw);
        searchTerms.add(lowerSplit);
        // Only add short terms when they still contain 2+ words (i.e., original
        // split had 3+ words).  Single-word shorts like "fresh" or "sugar" are
        // too broad and cause false-positive PR matches.
        if (lowerShortSpace.contains(" ")) {
            searchTerms.add(lowerShortSpace);
            if (!lowerShortJoin.equals(lowerRaw))
                searchTerms.add(lowerShortJoin);
        }

        // Add Jira ticket keys as search terms — PRs often reference DRIVERS-NNNNN
        if (jiraKeys != null) {
            for (String key : jiraKeys) {
                if (key != null && !key.isEmpty()) {
                    searchTerms.add(key.toLowerCase(Locale.ROOT));
                }
            }
        }

        // Detect "generic single-word" provider names that need stricter matching
        // (e.g., "azure", "exchange") — the raw name equals the camelCase split
        boolean isGenericSingleWord = lowerRaw.equals(lowerSplit) && !lowerRaw.contains(" ");

        // Pre-compile a word-boundary pattern per term. Substring matching (String.contains)
        // produced false positives — e.g. the short term "esales" (from "E Sales Manager")
        // matched inside unrelated text in a ProviderQuickBase PR. Word boundaries ensure a
        // term only matches as a whole token.
        Map<String, Pattern> termPatterns = new LinkedHashMap<>();
        for (String term : searchTerms) {
            termPatterns.put(term,
                    Pattern.compile("\\b" + Pattern.quote(term) + "\\b"));
        }

        List<String> prBlocks = splitPrBlocks(prBody);

        List<Integer> matchedIds = new ArrayList<>();
        String versionTag = "v" + BUILD_VERSION;  // e.g. "v25"
        for (String block : prBlocks) {
            // Skip PRs that explicitly target a DIFFERENT version branch (e.g. v26 when checking v25).
            // PRs targeting main/master/develop/hotfix etc. are accepted — they are not version-specific.
            String targetBranch = firstFieldValue(block, "targetRefName").toLowerCase(Locale.ROOT);
            boolean targetsDifferentVersion = Pattern.compile("v\\d+").matcher(targetBranch).find()
                    && !targetBranch.contains(versionTag);
            if (targetsDifferentVersion) continue;

            String author = extractCreatedByAuthor(block);
            if (isIgnoredAuthor(author)) continue;

            String title  = firstFieldValue(block, "title").toLowerCase(Locale.ROOT);

            // Skip "API Profile" PRs — they are a separate task, not provider bug-fixes
            if (title.contains("api profile")) continue;

            // Skip Changelog / Doc PRs — not provider bug-fixes
            if (title.contains("changelog") || Pattern.compile("\\bdocs?\\b").matcher(title).find()) continue;

            String desc   = firstFieldValue(block, "description").toLowerCase(Locale.ROOT);
            String branch = firstFieldValue(block, "sourceRefName").toLowerCase(Locale.ROOT);
            String combined = title + " " + desc + " " + branch;
            String titleAndBranch = title + " " + branch;

            // ── Declared-provider check ────────────────────────────────────────────
            // Extract the provider name explicitly declared at the start of the title
            // (e.g. "ProviderD365BusinessCentral: ..." → "d365businesscentral").
            // If the declared name matches the CURRENT provider → force-match.
            // If the declared name matches a DIFFERENT provider → skip (prevents false positives
            // like "Access" matching a D365BusinessCentral PR that mentions "data-access").
            String declaredProvider = extractDeclaredProvider(title);
            if (!declaredProvider.isEmpty()) {
                boolean declaredMatchesSelf = providerNameMatches(declaredProvider, lowerRaw, lowerSplit);
                if (declaredMatchesSelf) {
                    int prId = extractPrId(block);
                    if (prId > 0) matchedIds.add(prId);
                    continue;
                }
                // Declared provider is something else — only proceed with text search
                // for Jira-key terms (very specific), skip broad name-based text matching.
                boolean matchedByJiraKey = false;
                if (jiraKeys != null) {
                    for (String key : jiraKeys) {
                        if (key != null && !key.isEmpty() && combined.contains(key.toLowerCase(Locale.ROOT))) {
                            matchedByJiraKey = true;
                            break;
                        }
                    }
                }
                if (matchedByJiraKey) {
                    int prId = extractPrId(block);
                    if (prId > 0) matchedIds.add(prId);
                }
                continue;
            }
            // ── End declared-provider check ────────────────────────────────────────

            boolean matched = false;
            for (String term : searchTerms) {
                // "provider" prefix terms and Jira keys → search everywhere (very specific)
                // Multi-word terms → search everywhere
                // Single-word raw name for a "generic" provider (azure, exchange) →
                //   search only title + branch to avoid false positives from descriptions
                boolean isGenericRawTerm = isGenericSingleWord && term.equals(lowerRaw);
                String searchIn = isGenericRawTerm ? titleAndBranch : combined;
                if (termPatterns.get(term).matcher(searchIn).find()) { matched = true; break; }
            }
            if (matched) {
                int prId = extractPrId(block);
                if (prId > 0) matchedIds.add(prId);
            }
        }
        System.out.printf("    [Azure] %-40s → %d PR(s)  (terms: %s)%n",
                "\"" + searchName + "\"", matchedIds.size(), searchTerms);
        return matchedIds;
    }

    /**
     * Extracts the provider name explicitly declared at the START of a PR title.
     * <p>
     * Handles these common patterns (case-insensitive):
     * <ul>
     *   <li>{@code [DRIVERS-NNN] ProviderFoo: description}  → "providerfoo"</li>
     *   <li>{@code ProviderFoo: description}                → "providerfoo"</li>
     *   <li>{@code Salesforce - description}                → "salesforce"</li>
     *   <li>{@code TDS: description}                        → "tds"</li>
     *   <li>{@code DRIVERS-NNN: TDS: description}           → "tds"</li>
     * </ul>
     * Returns empty string when no clear provider prefix is found.
     */
    private static String extractDeclaredProvider(String lowerTitle) {
        if (lowerTitle == null || lowerTitle.isEmpty()) return "";
        // Strip leading Jira ticket patterns: [DRIVERS-NNN] or DRIVERS-NNN:
        String cleaned = lowerTitle.replaceAll("^(\\[drivers-\\d+\\]\\s*)+", "").trim();
        cleaned = cleaned.replaceAll("^drivers-\\d+:\\s*", "").trim();

        // Pattern 1: "SomeName: description"
        int colonIdx = cleaned.indexOf(':');
        if (colonIdx > 0) {
            String prefix = cleaned.substring(0, colonIdx).trim();
            // Must look like a provider name: no spaces (or "Provider" prefixed), reasonable length
            if (!prefix.isEmpty() && prefix.length() <= 60 && !prefix.contains(" ") || prefix.startsWith("provider")) {
                return prefix.replaceAll("\\s+", "");
            }
        }

        // Pattern 2: "SomeName - description"
        int dashIdx = cleaned.indexOf(" - ");
        if (dashIdx > 0) {
            String prefix = cleaned.substring(0, dashIdx).trim();
            if (!prefix.isEmpty() && prefix.length() <= 60 && !prefix.contains(" ")) {
                return prefix;
            }
        }

        return "";
    }

    /**
     * Checks whether a declared provider token (from PR title) matches the given provider
     * name variants. Handles "Provider" prefix, CamelCase, Jira component aliases, and
     * reverse-lookup of provider-jira-map entries.
     */
    private static boolean providerNameMatches(String declared, String lowerRaw, String lowerSplit) {
        // Strip "provider" prefix from declared name for comparison
        String declNorm = declared.startsWith("provider") ? declared.substring("provider".length()) : declared;

        if (declNorm.equals(lowerRaw) || declNorm.equals(lowerSplit.replace(" ", ""))) return true;
        if (declared.equals(lowerRaw) || declared.equals(lowerSplit.replace(" ", ""))) return true;
        if (lowerSplit.replace(" ", "").equals(declNorm)) return true;

        // Also check via JIRA_COMPONENT_MAP aliases — e.g. "TDS" declared → "SQL (TDS)" component
        // which maps back to lowerRaw "tds"
        for (Map.Entry<String, String> entry : JIRA_COMPONENT_MAP.entrySet()) {
            String mapKey = entry.getKey();      // e.g. "tds"
            String mapVal = entry.getValue().toLowerCase(Locale.ROOT); // e.g. "sql (tds)"
            if (mapKey.equals(lowerRaw) || mapVal.replace(" ", "").equals(lowerRaw)) {
                if (declNorm.equals(mapKey) || declared.equals(mapKey)) return true;
            }
        }
        return false;
    }

    /** Extract the pullRequestId (numeric) from the beginning of a PR block. */
    private static int extractPrId(String block) {
        Matcher m = Pattern.compile("\"pullRequestId\"\\s*:\\s*(\\d+)").matcher(block);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    /** Split the Azure PR JSON response into individual PR blocks. */
    private static List<String> splitPrBlocks(String json) {
        List<String> blocks = new ArrayList<>();
        String marker = "\"pullRequestId\"";
        int pos = 0;
        List<Integer> starts = new ArrayList<>();
        while (true) {
            int idx = json.indexOf(marker, pos);
            if (idx < 0) break;
            starts.add(idx);
            pos = idx + marker.length();
        }
        for (int i = 0; i < starts.size(); i++) {
            int from = starts.get(i);
            int to   = (i + 1 < starts.size()) ? starts.get(i + 1) : json.length();
            blocks.add(json.substring(from, to));
        }
        return blocks;
    }

    /** Extract the displayName from the createdBy object within a PR block. */
    private static String extractCreatedByAuthor(String block) {
        int cbIdx = block.indexOf("\"createdBy\"");
        if (cbIdx < 0) return "";
        // Find the first "displayName" after "createdBy"
        int dnIdx = block.indexOf("\"displayName\"", cbIdx);
        if (dnIdx < 0) return "";
        return extractQuotedValueAfter(block, dnIdx + "\"displayName\"".length());
    }

    /** Extract the first value of a JSON field within a block. */
    private static String firstFieldValue(String block, String fieldName) {
        String key = "\"" + fieldName + "\"";
        int idx = block.indexOf(key);
        if (idx < 0) return "";
        return extractQuotedValueAfter(block, idx + key.length());
    }

    /** Starting after a field key, skip to the colon and extract the quoted string value. */
    private static String extractQuotedValueAfter(String text, int fromIndex) {
        int colon = text.indexOf(':', fromIndex);
        if (colon < 0) return "";
        // find opening quote
        int q1 = text.indexOf('"', colon + 1);
        if (q1 < 0) return "";
        // find closing quote (handle escaped quotes)
        StringBuilder sb = new StringBuilder();
        for (int i = q1 + 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < text.length()) { sb.append(text.charAt(++i)); continue; }
            if (c == '"') break;
            sb.append(c);
        }
        return sb.toString();
    }

    /** Splits a camelCase string into space-separated words: "MoneyForwardExpense" → "Money Forward Expense" */
    private static String splitCamelCase(String s) {
        return s.replaceAll("([a-z])([A-Z])", "$1 $2")
                .replaceAll("([A-Z]+)([A-Z][a-z])", "$1 $2");
    }

    /** Returns true if the given author display name is in the ignore list. */
    private static boolean isIgnoredAuthor(String displayName) {
        if (displayName == null || displayName.isEmpty()) return false;
        String lower = displayName.toLowerCase(Locale.ROOT).trim();
        for (String ignored : PR_IGNORE_AUTHORS) {
            if (lower.contains(ignored)) return true;
        }
        return false;
    }

    /** Result holder for Jira status query — count, issue keys, and key→numericId map. */
    record JiraStatusResult(int count, List<String> keys, Map<String, String> keyToId) {}

    /** Query Jira for tickets matching a specific status for this provider's component. */
    static JiraStatusResult queryJiraByStatus(String provider, String status) throws IOException, InterruptedException {
        return queryJiraByStatus(provider, status, null);
    }

    /** Builds " AND (summary ~ "a" OR summary ~ "b")" from a '|'-separated term list; empty if none. */
    static String summaryFilterClause(String summaryFilter) {
        if (summaryFilter == null || summaryFilter.isBlank()) return "";
        List<String> clauses = new ArrayList<>();
        for (String term : summaryFilter.split("\\|")) {
            String t = term.replace("\"", "").trim();
            // Exact phrase (escaped inner quotes): unquoted, "fails in" is split into fail AND in, which matched any bug saying "fails".
            if (!t.isEmpty()) {
                clauses.add("summary ~ \"\\\"" + t + "\\\"\"");
                clauses.add("description ~ \"\\\"" + t + "\\\"\"");
            }
        }
        // A summary filter means "test-failure ticket": product Bugs (e.g. "X fails with HTTP 400") are never those.
        return clauses.isEmpty() ? "" : " AND issuetype != \"Bug\""
                + " AND summary !~ \"\\\"Doc Change Review\\\"\" AND summary !~ \"\\\"Doc Review\\\"\" AND summary !~ \"\\\"Documentation Review\\\"\""
                + " AND (" + String.join(" OR ", clauses) + ")";
    }

    /** Query Jira for tickets matching a specific status, with optional summary text filter. */
    static JiraStatusResult queryJiraByStatus(String provider, String status, String summaryFilter) throws IOException, InterruptedException {
        String component = toJiraComponent(provider);
        String jql = "project = \"" + JIRA_PROJECT + "\""
                   + " AND component = \"" + component.replace("\"", "") + "\""
                   + " AND status = \"" + status + "\""
                   + " AND issuetype NOT IN (\"QA Task\", \"QA Test Plan\", \"API Review\", \"Changelog\")";

        // Optional summary text filter (e.g., "Fix failing test" for Ticket Raised)
        jql += summaryFilterClause(summaryFilter);

        // Exclude tickets assigned to ignored assignees (loaded from jira-ignore-assignees.txt)
        if (!JIRA_IGNORE_ASSIGNEES.isEmpty()) {
            StringBuilder assigneeExclusion = new StringBuilder(" AND assignee NOT IN (");
            for (int i = 0; i < JIRA_IGNORE_ASSIGNEES.size(); i++) {
                if (i > 0) assigneeExclusion.append(", ");
                assigneeExclusion.append("\"").append(JIRA_IGNORE_ASSIGNEES.get(i).replace("\"", "")).append("\"");
            }
            assigneeExclusion.append(")");
            jql += assigneeExclusion.toString();
        }

        String basicAuth = Base64.getEncoder().encodeToString(
                (safe(JIRA_USERNAME) + ":" + safe(JIRA_API_TOKEN))
                        .getBytes(StandardCharsets.UTF_8));

        List<String> allKeys = new ArrayList<>();
        Map<String, String> keyToId = new LinkedHashMap<>();
        String nextPageToken = null;
        do {
            StringBuilder bodyBuilder = new StringBuilder();
            bodyBuilder.append("{\"jql\":\"").append(jql.replace("\\", "\\\\").replace("\"", "\\\"")).append("\"");
            bodyBuilder.append(",\"maxResults\":100");
            bodyBuilder.append(",\"fields\":[\"summary\"]");
            if (nextPageToken != null) {
                bodyBuilder.append(",\"nextPageToken\":\"").append(nextPageToken).append("\"");
            }
            bodyBuilder.append("}");

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(JIRA_URL + "/rest/api/3/search/jql"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Authorization", "Basic " + basicAuth)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(bodyBuilder.toString(), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = HTTP_CLIENT.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            if (response.statusCode() >= 400) {
                System.out.printf("%n    [Jira WARN] HTTP %d | component=\"%s\" status=\"%s\"%n",
                        response.statusCode(), component, status);
                break;
            }

            String rb = response.body();

            // Extract all issue keys (e.g., "DRIVERS-54785") and their numeric IDs
            Matcher km = Pattern.compile("\"key\"\\s*:\\s*\"([A-Z]+-\\d+)\"").matcher(rb);
            while (km.find()) {
                String key = km.group(1);
                allKeys.add(key);
                // Find the nearest numeric "id" before this "key" in the JSON
                String preceding = rb.substring(0, km.start());
                Matcher im = Pattern.compile("\"id\"\\s*:\\s*\"(\\d+)\"").matcher(preceding);
                String numId = "";
                while (im.find()) numId = im.group(1); // last match = closest
                if (!numId.isEmpty()) keyToId.put(key, numId);
            }

            // Check if there are more pages
            if (rb.contains("\"isLast\":true") || !rb.contains("\"nextPageToken\"")) break;
            Matcher npm = Pattern.compile("\"nextPageToken\"\\s*:\\s*\"([^\"]+)\"").matcher(rb);
            nextPageToken = npm.find() ? npm.group(1) : null;
        } while (nextPageToken != null);

        System.out.printf("    [Jira] %-40s %-15s → %d%n", "\"" + component + "\"", "\"" + status + "\"", allKeys.size());
        return new JiraStatusResult(allKeys.size(), allKeys, keyToId);
    }

    // ── Batch Jira query (all providers at once per status) ─────────────────

    /**
     * Batch-queries Jira for ALL failing providers at once using {@code component IN (...)}.
     * Returns a map: Jira component name → JiraStatusResult.
     * This replaces N sequential calls with a single paginated API call per status.
     */
    static Map<String, JiraStatusResult> queryJiraByStatusBatch(
            List<String> components, String status, String summaryFilter) throws IOException, InterruptedException {
        return queryJiraByStatusBatch(components, status, summaryFilter, "");
    }

    /** Same as above, with an extra JQL clause (e.g. {@code " AND updated >= -2d"}) appended to the query. */
    static Map<String, JiraStatusResult> queryJiraByStatusBatch(
            List<String> components, String status, String summaryFilter, String extraJql) throws IOException, InterruptedException {

        Map<String, JiraStatusResult> resultsByComponent = new LinkedHashMap<>();
        if (components.isEmpty()) return resultsByComponent;

        // Build component IN (...) clause
        StringBuilder compIn = new StringBuilder("component IN (");
        for (int i = 0; i < components.size(); i++) {
            if (i > 0) compIn.append(", ");
            compIn.append("\"").append(components.get(i).replace("\"", "")).append("\"");
        }
        compIn.append(")");

        String jql = "project = \"" + JIRA_PROJECT + "\""
                + " AND " + compIn
                + " AND status = \"" + status + "\""
                + " AND issuetype NOT IN (\"QA Task\", \"QA Test Plan\", \"API Review\", \"Changelog\")";

        // Note: Jira status queries intentionally span ALL versions (v25 and v26).
        // An open ticket is relevant regardless of the "Major Version Affected" tag,
        // so no version filter is applied here.

        jql += summaryFilterClause(summaryFilter);
        if (extraJql != null && !extraJql.isBlank()) jql += extraJql;

        if (!JIRA_IGNORE_ASSIGNEES.isEmpty()) {
            StringBuilder assigneeExclusion = new StringBuilder(" AND assignee NOT IN (");
            for (int i = 0; i < JIRA_IGNORE_ASSIGNEES.size(); i++) {
                if (i > 0) assigneeExclusion.append(", ");
                assigneeExclusion.append("\"").append(JIRA_IGNORE_ASSIGNEES.get(i).replace("\"", "")).append("\"");
            }
            assigneeExclusion.append(")");
            jql += assigneeExclusion.toString();
        }

        String basicAuth = Base64.getEncoder().encodeToString(
                (safe(JIRA_USERNAME) + ":" + safe(JIRA_API_TOKEN))
                        .getBytes(StandardCharsets.UTF_8));

        // Collect all keys grouped by component
        Map<String, List<String>> keysByComponent = new LinkedHashMap<>();
        Map<String, Map<String, String>> keyToIdByComponent = new LinkedHashMap<>();

        String nextPageToken = null;
        do {
            StringBuilder bodyBuilder = new StringBuilder();
            bodyBuilder.append("{\"jql\":\"").append(jql.replace("\\", "\\\\").replace("\"", "\\\"")).append("\"");
            bodyBuilder.append(",\"maxResults\":100");
            bodyBuilder.append(",\"fields\":[\"summary\",\"components\"]");
            if (nextPageToken != null) {
                bodyBuilder.append(",\"nextPageToken\":\"").append(nextPageToken).append("\"");
            }
            bodyBuilder.append("}");

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(JIRA_URL + "/rest/api/3/search/jql"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Authorization", "Basic " + basicAuth)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(bodyBuilder.toString(), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = HTTP_CLIENT.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            if (response.statusCode() >= 400) {
                System.out.printf("    [Jira Batch WARN] HTTP %d for status=\"%s\"%n",
                        response.statusCode(), status);
                break;
            }

            String rb = response.body();

            // Parse each issue: extract key, id, and component name
            Matcher km = Pattern.compile("\"key\"\\s*:\\s*\"([A-Z]+-\\d+)\"").matcher(rb);
            while (km.find()) {
                String key = km.group(1);

                // Find numeric id before this key
                String preceding = rb.substring(0, km.start());
                Matcher im = Pattern.compile("\"id\"\\s*:\\s*\"(\\d+)\"").matcher(preceding);
                String numId = "";
                while (im.find()) numId = im.group(1);

                // Find ALL component names after this key (tickets can have multiple components)
                int afterKey = km.end();
                int searchEnd = Math.min(rb.length(), afterKey + 2000);
                String afterText = rb.substring(afterKey, searchEnd);

                List<String> compNames = new ArrayList<>();
                Matcher compArrayMatcher = Pattern.compile(
                        "\"components\"\\s*:\\s*\\[(.*?)\\]", Pattern.DOTALL).matcher(afterText);
                if (compArrayMatcher.find()) {
                    String compArray = compArrayMatcher.group(1);
                    Matcher nameMatcher = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"").matcher(compArray);
                    while (nameMatcher.find()) {
                        compNames.add(nameMatcher.group(1));
                    }
                }

                for (String compName : compNames) {
                    keysByComponent.computeIfAbsent(compName, k -> new ArrayList<>()).add(key);
                    if (!numId.isEmpty()) {
                        keyToIdByComponent.computeIfAbsent(compName, k -> new LinkedHashMap<>()).put(key, numId);
                    }
                }
            }

            if (rb.contains("\"isLast\":true") || !rb.contains("\"nextPageToken\"")) break;
            Matcher npm = Pattern.compile("\"nextPageToken\"\\s*:\\s*\"([^\"]+)\"").matcher(rb);
            nextPageToken = npm.find() ? npm.group(1) : null;
        } while (nextPageToken != null);

        // Build result per component. Jira component names can differ in case from the
        // provider-derived name (e.g. provider "SalesLoft" vs Jira component "Salesloft"),
        // so match case-insensitively rather than by exact key.
        for (String comp : components) {
            List<String> keys = new ArrayList<>();
            Map<String, String> kid = new LinkedHashMap<>();
            for (Map.Entry<String, List<String>> e : keysByComponent.entrySet()) {
                if (e.getKey().equalsIgnoreCase(comp)) {
                    keys.addAll(e.getValue());
                    kid.putAll(keyToIdByComponent.getOrDefault(e.getKey(), Map.of()));
                }
            }
            resultsByComponent.put(comp, new JiraStatusResult(keys.size(), keys, kid));
        }

        int totalIssues = resultsByComponent.values().stream().mapToInt(JiraStatusResult::count).sum();
        System.out.printf("    [Jira Batch] status=%-15s → %d issues across %d components%n",
                "\"" + status + "\"", totalIssues, components.size());
        return resultsByComponent;
    }

    // ── Jira dev-status REST API for PR extraction (no browser, no CAPTCHA) ──

    /**
     * PRIMARY: Fetches open PRs linked to Jira issues via the dev-status REST API.
     * Tries multiple endpoint variants and applicationTypes until one works.
     * No browser needed — pure HTTP calls, avoids CAPTCHA issues.
     *
     * @param keyToId map of Jira issue key → numeric issue ID
     * @return map of issue key → set of OPEN Azure DevOps PR IDs
     */
    static Map<String, Set<Integer>> fetchJiraLinkedOpenPrs(Map<String, String> keyToId) {
        Map<String, Set<Integer>> results = new java.util.concurrent.ConcurrentHashMap<>();
        if (keyToId == null || keyToId.isEmpty()) return results;

        String basicAuth = Base64.getEncoder().encodeToString(
                (safe(JIRA_USERNAME) + ":" + safe(JIRA_API_TOKEN))
                        .getBytes(StandardCharsets.UTF_8));

        System.out.printf("  Extracting PRs from %d Jira ticket(s) via dev-status API (parallel)...%n", keyToId.size());
        long start = System.currentTimeMillis();

        // Use virtual threads with a semaphore to limit concurrency to 8
        java.util.concurrent.Semaphore throttle = new java.util.concurrent.Semaphore(8);
        List<java.util.concurrent.CompletableFuture<Void>> futures = new ArrayList<>();

        for (Map.Entry<String, String> entry : keyToId.entrySet()) {
            String issueKey = entry.getKey();
            String issueId  = entry.getValue();
            if (issueId == null || issueId.isEmpty()) continue;

            futures.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                try {
                    throttle.acquire();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                try {
                    Set<Integer> openPrIds = fetchSingleTicketPrs(issueId, issueKey, basicAuth);
                    if (!openPrIds.isEmpty()) {
                        results.put(issueKey, openPrIds);
                    }
                    System.out.printf("    [API-PR] %-20s → %d OPEN PR(s)%s%n",
                            issueKey, openPrIds.size(), openPrIds.isEmpty() ? "" : " " + openPrIds);
                } finally {
                    throttle.release();
                }
            }));
        }

        // Wait for all to complete (max 2 minutes)
        try {
            java.util.concurrent.CompletableFuture.allOf(futures.toArray(new java.util.concurrent.CompletableFuture[0]))
                    .orTimeout(2, TimeUnit.MINUTES)
                    .join();
        } catch (Exception e) {
            System.out.println("  ⚠ Some dev-status lookups timed out or failed");
        }

        int totalPrs = results.values().stream().mapToInt(Set::size).sum();
        long elapsed = (System.currentTimeMillis() - start) / 1000;
        System.out.printf("  Found %d unique OPEN PR(s) across %d ticket(s) via API (%ds)%n", totalPrs, results.size(), elapsed);
        return results;
    }

    /**
     * Fetches open PRs for a single Jira ticket via the dev-status API.
     * Tries multiple endpoint variants until one succeeds.
     */
    private static Set<Integer> fetchSingleTicketPrs(String issueId, String issueKey, String basicAuth) {
        Set<Integer> openPrIds = new LinkedHashSet<>();

        String[][] urlVariants = {
            {JIRA_URL + "/rest/dev-status/latest/issue/detail?issueId=" + issueId + "&applicationType=GitHub&dataType=pullrequest"},
            {JIRA_URL + "/rest/dev-status/latest/issue/detail?issueId=" + issueId + "&applicationType=stash&dataType=pullrequest"},
            {JIRA_URL + "/rest/dev-status/latest/issue/detail?issueId=" + issueId + "&applicationType=bitbucket&dataType=pullrequest"},
            {JIRA_URL + "/rest/dev-status/1.0/issue/detail?issueId=" + issueId + "&applicationType=GitHub&dataType=pullrequest"},
            {JIRA_URL + "/rest/dev-status/1.0/issue/detail?issueId=" + issueId + "&applicationType=stash&dataType=pullrequest"},
            {JIRA_URL + "/rest/dev-status/1.0/issue/detail?issueId=" + issueId + "&applicationType=bitbucket&dataType=pullrequest"},
        };

        for (String[] variant : urlVariants) {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(variant[0]))
                        .timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Basic " + basicAuth)
                        .header("Accept", "application/json")
                        .GET()
                        .build();

                HttpResponse<String> resp = HTTP_CLIENT.send(req,
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

                if (resp.statusCode() >= 400) continue;

                String body = resp.body();
                if (!body.contains("\"pullRequests\"") && !body.contains("\"pullrequest\"")) continue;

                openPrIds = extractOpenPrIdsFromDevStatus(body, issueKey);
                break;

            } catch (Exception ignored) {}
        }
        return openPrIds;
    }

    /**
     * Parses the Jira dev-status API response to extract OPEN PR IDs.
     * Filters out Changelog / Doc PRs by title.
     */
    private static Set<Integer> extractOpenPrIdsFromDevStatus(String json, String issueKey) {
        Set<Integer> prIds = new LinkedHashSet<>();

        // Find all PR blocks — look for "id" + "status" + "url" patterns within pullRequests arrays
        // The response structure is: { detail: [{ pullRequests: [{ id, name, status, url, ... }] }] }
        // We parse it with simple string scanning (no JSON library dependency)

        // Strategy: find each "url" that contains "pullrequest/" and extract PR ID + status
        Pattern prUrlPat = Pattern.compile("\"url\"\\s*:\\s*\"([^\"]*pullrequest[/\\\\]+(\\d+)[^\"]*)\"");
        Pattern statusPat = Pattern.compile("\"status\"\\s*:\\s*\"([^\"]+)\"");
        Pattern namePat = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"");

        // Split by PR entries — each PR has an "id" field
        // Find pullrequest URLs and their surrounding context for status
        Matcher urlMatcher = prUrlPat.matcher(json);
        while (urlMatcher.find()) {
            int prId;
            try { prId = Integer.parseInt(urlMatcher.group(2)); }
            catch (NumberFormatException e) { continue; }

            // Look for status near this URL match (within ~500 chars before/after)
            int searchStart = Math.max(0, urlMatcher.start() - 500);
            int searchEnd   = Math.min(json.length(), urlMatcher.end() + 500);
            String context  = json.substring(searchStart, searchEnd);

            Matcher sm = statusPat.matcher(context);
            String status = "";
            while (sm.find()) status = sm.group(1); // take last match (closest to url)

            // Only include OPEN PRs (case-insensitive)
            if (!status.equalsIgnoreCase("OPEN")) continue;

            // Check for Changelog / Doc PR title and skip
            Matcher nm = namePat.matcher(context);
            String prName = "";
            while (nm.find()) prName = nm.group(1);
            String lowerName = prName.toLowerCase(Locale.ROOT);
            if (lowerName.contains("changelog") || Pattern.compile("\\bdocs?\\b").matcher(lowerName).find()) {
                System.out.printf("    [API-PR] %-20s → skipped (Changelog/Doc): PR #%d%n", issueKey, prId);
                continue;
            }

            prIds.add(prId);
        }
        return prIds;
    }

    // ── JS Constants for Jira Development section PR extraction ─────────────

    /** Click "N pull request(s)" link in the Development section of a Jira ticket page. */
    private static final String CLICK_JIRA_PR_LINK_JS =
        "(function(){"
      + "var elems=document.querySelectorAll('button,a,span,[role=\"button\"]');"
      + "for(var i=0;i<elems.length;i++){"
      +   "var t=(elems[i].textContent||'').trim();"
      +   "if(/^\\d+\\s+pull\\s+request/i.test(t)&&elems[i].offsetParent!==null){"
      +     "elems[i].click();return 'clicked:'+t;"
      +   "}"
      + "}"
      + "return 'none';"
      + "})()";

    /** Extract PR IDs + statuses from the Jira Development popup/dialog.
     *  Returns "prId|STATUS" per line (e.g., "78416|OPEN"). */
    private static final String EXTRACT_JIRA_PR_JS =
        "(function(){"
      + "var dialog=null;"
      + "var ds=document.querySelectorAll('[role=\"dialog\"],div[class*=\"popup\"],div[class*=\"layer\"],section');"
      + "for(var i=ds.length-1;i>=0;i--){"
      +   "if(ds[i].offsetParent!==null&&ds[i].querySelector&&ds[i].querySelector('a[href*=\"pullrequest\"]')){"
      +     "dialog=ds[i];break;"
      +   "}"
      + "}"
      + "if(!dialog)return 'no-dialog';"
      + "var results=[];var seen={};"
      + "var links=dialog.querySelectorAll('a[href*=\"pullrequest\"]');"
      + "for(var i=0;i<links.length;i++){"
      +   "var href=links[i].href||'';"
      +   "var m=href.match(/pullrequest\\/(\\d+)/);"
      +   "if(!m||seen[m[1]])continue;"
      +   "seen[m[1]]=true;"
      +   "var c=links[i].closest('li,tr,[class*=\"item\"],[class*=\"row\"]')||links[i].parentElement;"
      +   "var txt=c?(c.textContent||'').toLowerCase():'';"
      +   "var title=(links[i].textContent||'').trim().replace(/\\|/g,' ');"
      +   "var s='OPEN';"
      +   "if(/\\bmerged\\b/.test(txt))s='MERGED';"
      +   "else if(/\\bdeclined\\b/.test(txt)||/\\bclosed\\b/.test(txt))s='DECLINED';"
      +   "results.push(m[1]+'|'+s+'|'+title);"
      + "}"
      + "return results.length>0?results.join('\\n'):'no-prs';"
      + "})()";

    /** Close the Jira Development popup/dialog. */
    private static final String CLOSE_JIRA_DIALOG_JS =
        "(function(){"
      + "var b=document.querySelector('[role=\"dialog\"] button[aria-label*=\"lose\"]');"
      + "if(b){b.click();return 'closed';}"
      + "document.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape',code:'Escape',keyCode:27}));"
      + "return 'escape';"
      + "})()";

    /**
     * PRIMARY: Extracts open PRs by navigating to Jira ticket pages in the browser
     * and reading the Development section popup. Uses multi-tab optimization:
     * opens batches of tickets in parallel tabs for faster loading.
     *
     * @param issueKeys Jira issue keys to check (e.g., "DRIVERS-53234")
     * @return map of issue key → set of OPEN Azure DevOps PR IDs
     */
    private static Map<String, Set<Integer>> fetchJiraLinkedPrsByBrowser(Collection<String> issueKeys) {
        Map<String, Set<Integer>> results = new LinkedHashMap<>();
        if (issueKeys == null || issueKeys.isEmpty()) return results;

        List<String> keys = new ArrayList<>(new LinkedHashSet<>(issueKeys)); // dedupe
        System.out.printf("  Extracting PRs from %d Jira ticket(s) via browser (multi-tab)...%n", keys.size());

        try {
            Thread.sleep(3000); // ensure CDP port is free from previous browser session

            String edgePath = findEdgeBinary();
            Path profileDir = Paths.get(System.getProperty("user.home"), ".cdatabuildrep-session");
            Files.createDirectories(profileDir);
            clearEdgeLockfile(profileDir);

            // Launch browser with first ticket URL (persistent profile handles SSO auth)
            Process edge = new ProcessBuilder(edgePath,
                    "--remote-debugging-port=" + CDP_PORT,
                    "--user-data-dir=" + profileDir,
                    "--no-first-run", "--disable-default-apps",
                    "--disable-extensions", "--disable-popup-blocking", "--disable-gpu",
                    JIRA_URL + "/browse/" + keys.get(0))
                    .redirectErrorStream(true).start();

            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                if (edge.isAlive()) edge.destroyForcibly();
            }));

            try {
                String wsUrl = waitForCdpEndpoint();
                try (CdpSession mainCdp = new CdpSession(wsUrl, HTTP_CLIENT)) {
                    // Wait for Jira authentication (SSO)
                    System.out.println("    Waiting for Jira authentication...");
                    for (int w = 0; w < 60; w++) {
                        String title = safe(mainCdp.evaluate("document.title")).toLowerCase();
                        if (!title.isEmpty() && !title.contains("sign in")
                                && !title.contains("login") && !title.contains("redirect")) break;
                        Thread.sleep(1000);
                    }
                    Thread.sleep(4000); // let first page fully render
                    System.out.println("    Jira authenticated. Processing tickets...");

                    // ── Extract from first tab (already loaded) ──
                    Set<Integer> firstPrs = extractPrsFromCurrentTab(mainCdp, keys.get(0));
                    if (!firstPrs.isEmpty()) results.put(keys.get(0), firstPrs);

                    // ── Multi-tab: open remaining tickets in batches ──
                    Set<String> processed = new HashSet<>();
                    processed.add(keys.get(0));
                    int BATCH = 8;

                    for (int bs = 1; bs < keys.size(); bs += BATCH) {
                        int be = Math.min(bs + BATCH, keys.size());

                        // Open batch of tickets in new tabs (parallel loading)
                        for (int i = bs; i < be; i++) {
                            String url = JIRA_URL + "/browse/" + keys.get(i);
                            mainCdp.evaluate("window.open('" + url.replace("'", "\\'") + "')");
                            Thread.sleep(300);
                        }

                        // Wait for all tabs to load in parallel
                        Thread.sleep(Math.min((be - bs) * 2000, 15000));

                        // Get all Jira tab targets from CDP /json endpoint
                        List<String[]> tabs = getJiraCdpTargets();

                        for (String[] tab : tabs) {
                            Matcher km = Pattern.compile("/browse/([A-Z]+-\\d+)").matcher(tab[3]);
                            if (!km.find()) continue;
                            String issueKey = km.group(1);
                            if (processed.contains(issueKey)) continue;
                            processed.add(issueKey);

                            try (CdpSession tabCdp = new CdpSession(tab[1], HTTP_CLIENT)) {
                                Thread.sleep(1000);
                                Set<Integer> prs = extractPrsFromCurrentTab(tabCdp, issueKey);
                                if (!prs.isEmpty()) results.put(issueKey, prs);
                            } catch (Exception e) {
                                System.out.printf("    [PR] %-20s → tab error: %s%n", issueKey, e.getMessage());
                            }
                        }
                    }

                    // ── Sequential fallback for any keys that multi-tab missed ──
                    for (String key : keys) {
                        if (processed.contains(key)) continue;
                        try {
                            mainCdp.evaluate("window.location.href='"
                                    + JIRA_URL + "/browse/" + key + "'");
                            Thread.sleep(5000);
                            Set<Integer> prs = extractPrsFromCurrentTab(mainCdp, key);
                            if (!prs.isEmpty()) results.put(key, prs);
                            processed.add(key);
                        } catch (Exception e) {
                            System.out.printf("    [PR] %-20s → fallback error: %s%n", key, e.getMessage());
                        }
                    }
                }
            } finally {
                edge.destroyForcibly();
                edge.waitFor(5, TimeUnit.SECONDS);
                System.out.println("  PR extraction browser closed.");
            }
        } catch (Exception e) {
            System.out.println("  Browser PR extraction failed: " + e.getMessage());
        }

        int totalPrs = results.values().stream().mapToInt(Set::size).sum();
        System.out.printf("  Found %d unique OPEN PR(s) across %d ticket(s)%n", totalPrs, results.size());
        return results;
    }

    /**
     * Extracts OPEN PR IDs from the currently loaded Jira ticket page by clicking
     * "N pull request(s)" in the Development section and parsing the popup dialog.
     */
    private static Set<Integer> extractPrsFromCurrentTab(CdpSession cdp, String issueKey) {
        Set<Integer> prIds = new LinkedHashSet<>();
        try {
            // Retry clicking "N pull request" — Development section may take time to render
            String clickResult = "none";
            for (int attempt = 0; attempt < 5; attempt++) {
                clickResult = safe(cdp.evaluate(CLICK_JIRA_PR_LINK_JS));
                if (clickResult.startsWith("clicked")) break;
                Thread.sleep(1500);
            }
            if (!clickResult.startsWith("clicked")) {
                System.out.printf("    [PR] %-20s → no PR link found%n", issueKey);
                return prIds;
            }

            // Wait for popup dialog to render
            Thread.sleep(2500);

            // Extract PR data from popup (retry up to 3 times if dialog not yet visible)
            for (int retry = 0; retry < 3; retry++) {
                String prData = safe(cdp.evaluate(EXTRACT_JIRA_PR_JS));
                if ("no-dialog".equals(prData)) {
                    Thread.sleep(1500);
                    continue;
                }
                if ("no-prs".equals(prData) || prData.isEmpty()) break;

                // Parse "prId|STATUS|TITLE" lines
                for (String line : prData.split("\\n")) {
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    String[] parts = line.split("\\|", 3);
                    if (parts.length < 2) continue;
                    if ("OPEN".equals(parts[1].trim())) {
                        // Skip Changelog / Doc PRs — not provider bug-fixes
                        if (parts.length >= 3) {
                            String prTitle = parts[2].trim().toLowerCase(Locale.ROOT);
                            if (prTitle.contains("changelog")
                                    || Pattern.compile("\\bdocs?\\b").matcher(prTitle).find()) {
                                System.out.printf("    [PR] %-20s → skipped (Changelog/Doc): PR #%s%n", issueKey, parts[0].trim());
                                continue;
                            }
                        }
                        try { prIds.add(Integer.parseInt(parts[0].trim())); }
                        catch (NumberFormatException ignored) {}
                    }
                }
                break; // extraction done
            }

            // Close the popup
            cdp.evaluate(CLOSE_JIRA_DIALOG_JS);
            Thread.sleep(300);

            System.out.printf("    [PR] %-20s → %d OPEN PR(s)%s%n",
                    issueKey, prIds.size(), prIds.isEmpty() ? "" : " " + prIds);
        } catch (Exception e) {
            System.out.printf("    [PR] %-20s → error: %s%n", issueKey, e.getMessage());
        }
        return prIds;
    }

    /**
     * Queries the CDP HTTP endpoint to discover all browser tabs that are Jira ticket pages.
     * Returns list of [targetId, webSocketUrl, title, pageUrl] for each Jira tab.
     */
    private static List<String[]> getJiraCdpTargets() throws Exception {
        HttpResponse<String> resp = HTTP_CLIENT.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + CDP_PORT + "/json"))
                        .timeout(Duration.ofSeconds(5))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        List<String[]> targets = new ArrayList<>();
        String body = resp.body();

        // Parse JSON array — find each target object block
        int pos = 0;
        while (true) {
            int start = body.indexOf('{', pos);
            if (start < 0) break;
            int depth = 1, end = start + 1;
            while (end < body.length() && depth > 0) {
                char c = body.charAt(end);
                if (c == '{') depth++;
                else if (c == '}') depth--;
                end++;
            }
            if (depth != 0) break;
            String block = body.substring(start, end);
            pos = end;

            // Only include Jira ticket pages with available WebSocket
            if (!block.contains("cdatajira.atlassian.net/browse/")) continue;
            if (!block.contains("webSocketDebuggerUrl")) continue;

            String id    = extractSimpleJsonField(block, "id");
            String wsUrl = extractSimpleJsonField(block, "webSocketDebuggerUrl");
            String title = extractSimpleJsonField(block, "title");
            String url   = extractSimpleJsonField(block, "url");

            if (!wsUrl.isEmpty()) {
                targets.add(new String[]{id, wsUrl, title, url});
            }
        }
        return targets;
    }

    /** Extract a simple string field value from a flat JSON object. */
    private static String extractSimpleJsonField(String json, String field) {
        String key = "\"" + field + "\"";
        int idx = json.indexOf(key);
        if (idx < 0) return "";
        int colon = json.indexOf(':', idx + key.length());
        if (colon < 0) return "";
        int q1 = json.indexOf('"', colon + 1);
        if (q1 < 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = q1 + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) { sb.append(json.charAt(++i)); continue; }
            if (c == '"') break;
            sb.append(c);
        }
        return sb.toString();
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  FAILURE HISTORY (per-provider browser navigation)
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * Opens a browser session and fetches "Failure Since" for each failing provider.
     * Navigates to each provider's detail page, finds the first failed NUnit test,
     * clicks "When did this start failing", and extracts the popup text.
     */
    static void fetchFailureHistory(List<ProviderFailure> failures, String dateIso) {
        if (failures.isEmpty()) return;
        System.out.println("\nFetching failure history for " + failures.size() + " providers...");

        try {
            // Small pause to ensure the previous browser released the CDP port
            Thread.sleep(2000);

            String edgePath = findEdgeBinary();
            Path profileDir = Paths.get(System.getProperty("user.home"), ".cdatabuildrep-session");
            Files.createDirectories(profileDir);
            clearEdgeLockfile(profileDir);

            Process edge = new ProcessBuilder(edgePath,
                    "--remote-debugging-port=" + CDP_PORT,
                    "--user-data-dir=" + profileDir,
                    "--no-first-run", "--disable-default-apps",
                    "--disable-extensions", "--disable-gpu",
                    "about:blank")
                    .redirectErrorStream(true).start();

            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                if (edge.isAlive()) edge.destroyForcibly();
            }));

            try {
                String wsUrl = waitForCdpEndpoint();
                try (CdpSession cdp = new CdpSession(wsUrl, HTTP_CLIENT)) {
                    Thread.sleep(2000); // let browser fully initialize

                    for (ProviderFailure f : failures) {
                        System.out.printf("  [History] %-40s ", f.provider);
                        try {
                            f.failureSince = fetchSingleFailureHistory(cdp, f, dateIso);
                            System.out.println("→ " + f.failureSince);
                        } catch (Exception e) {
                            f.failureSince = "Error while loading";
                            System.out.println("→ Error: " + e.getMessage());
                        }
                    }

                    // Quick retry pass: single fast attempt for providers that errored
                    List<ProviderFailure> errorProviders = failures.stream()
                            .filter(f -> f.failureSince != null && f.failureSince.contains("Error"))
                            .toList();
                    if (!errorProviders.isEmpty()) {
                        System.out.println("  Quick-retrying " + errorProviders.size() + " provider(s) with errors...");
                        Thread.sleep(2000);
                        for (ProviderFailure f : errorProviders) {
                            System.out.printf("  [Retry]   %-40s ", f.provider);
                            try {
                                String result = fetchSingleFailureHistoryQuick(cdp, f, dateIso);
                                if (result != null && !result.contains("Error")) {
                                    f.failureSince = result;
                                }
                                System.out.println("→ " + f.failureSince);
                            } catch (Exception e) {
                                System.out.println("→ Still error: " + e.getMessage());
                            }
                        }
                    }
                }
            } finally {
                edge.destroyForcibly();
                edge.waitFor(5, TimeUnit.SECONDS);
                System.out.println("  Failure history browser closed.");
            }
        } catch (Exception e) {
            System.out.println("Could not fetch failure history: " + e.getMessage());
            for (ProviderFailure f : failures) {
                if (f.failureSince == null || f.failureSince.isEmpty()) {
                    f.failureSince = "N/A";
                }
            }
        }
    }

    /**
     * Navigates to a single provider's detail page, finds the first failed NUnit test,
     * clicks "When did this start failing", and extracts the result from the popup.
     * <p>
     * Retry strategy:
     * <ul>
     *   <li><b>Page-level</b>: Up to 3 full navigation attempts (reload page from scratch)</li>
     *   <li><b>Popup-level</b>: Up to 2 click-extract retries per page attempt</li>
     *   <li><b>Table wait</b>: 25 seconds per page attempt</li>
     * </ul>
     */
    private static String fetchSingleFailureHistory(CdpSession cdp, ProviderFailure pf,
                                                     String dateIso) throws Exception {
        String providerName = pf.provider;
        String providerUrl = BUILD_REPORT_BASE_URL + "Product?provider="
                + URLEncoder.encode(providerName, StandardCharsets.UTF_8)
                + "&version=" + BUILD_VERSION
                + "&date=" + URLEncoder.encode(dateIso, StandardCharsets.UTF_8);

        // ── Page-level retry loop (full re-navigation) ──
        for (int pageAttempt = 0; pageAttempt < 3; pageAttempt++) {
            if (pageAttempt > 0) {
                System.out.printf("    [Retry %d/3] Reloading page for %s%n", pageAttempt + 1, providerName);
                Thread.sleep(3000); // cooldown before retry
            }

            // Navigate to provider detail page
            String navJs = "window.location.href='" + providerUrl.replace("'", "\\'") + "';'nav'";
            cdp.evaluate(navJs);
            // Initial page load wait (warmed SSO session loads in 2-3s)
            Thread.sleep(4000);

            // Wait for auth / page content — up to 10 checks × 1.5s = 15s max
            for (int w = 0; w < 10; w++) {
                String title = safe(cdp.evaluate("document.title"));
                if (title.toLowerCase().contains("sign in") || title.toLowerCase().contains("login")
                        || title.toLowerCase().contains("error")) {
                    Thread.sleep(1500);
                    continue;
                }
                break;
            }

            // Check if page title still indicates an error — retry the whole page
            String pageTitle = safe(cdp.evaluate("document.title")).toLowerCase();
            if (pageTitle.contains("error")) {
                continue; // next page attempt
            }

            // Wait for table rows to appear — up to 25 seconds
            boolean tableLoaded = false;
            long waitEnd = System.currentTimeMillis() + 25_000;
            while (System.currentTimeMillis() < waitEnd) {
                String rowCount = safe(cdp.evaluate("document.querySelectorAll('table tr').length"));
                if (parseIntOrZero(rowCount) > 2) { tableLoaded = true; break; }
                Thread.sleep(1200);
            }

            if (!tableLoaded) {
                System.out.printf("    [Warning] Table rows did not appear for %s — retrying page%n", providerName);
                continue; // next page attempt
            }

            // Brief settle after table loads
            Thread.sleep(1000);
            captureFailedTests(cdp, pf);

            // ── Popup-level retry loop (2 attempts per page load) ──
            for (int retry = 0; retry < 2; retry++) {
                if (retry > 0) {
                    cdp.evaluate(CLOSE_POPUP_JS);
                    Thread.sleep(1500);
                }

                String clickResult = safe(cdp.evaluate(CLICK_FAILURE_HISTORY_JS));

                if (clickResult.startsWith("clicked")) {
                    // Poll for popup text — wait up to 4 seconds
                    String popupText = "";
                    long popupDeadline = System.currentTimeMillis() + 4_000;
                    while (System.currentTimeMillis() < popupDeadline) {
                        Thread.sleep(1200);
                        popupText = safe(cdp.evaluate(EXTRACT_FAILURE_HISTORY_JS));
                        if (!popupText.isEmpty() && !"none".equals(popupText)) {
                            break;
                        }
                    }

                    // If popup still empty, try reading raw text (may contain "could not determine")
                    if (popupText.isEmpty() || "none".equals(popupText)) {
                        String rawPopup = safe(cdp.evaluate(
                                "(() => { let d = document.querySelector('[role=dialog],[class*=popup],[class*=modal]'); return d ? d.innerText : ''; })()"));
                        if (rawPopup.toLowerCase().contains("could not determine")) {
                            cdp.evaluate(CLOSE_POPUP_JS);
                            return "N/A";
                        }
                    }

                    if (!popupText.isEmpty() && !"none".equals(popupText)) {
                        if (popupText.toLowerCase().contains("could not determine")) {
                            cdp.evaluate(CLOSE_POPUP_JS);
                            return "N/A";
                        }
                        String parsed = parseFailureDate(popupText);
                        cdp.evaluate(CLOSE_POPUP_JS);
                        Thread.sleep(300);
                        if (!parsed.isEmpty()) {
                            return parsed;
                        }
                    }
                    cdp.evaluate(CLOSE_POPUP_JS);
                    Thread.sleep(800);

                } else if ("found-no-link".equals(clickResult)) {
                    return "N/A (no history link)";
                } else {
                    Thread.sleep(1500);
                }
            }
            // All popup retries exhausted for this page load — try reloading page
        }
        return "Error while loading";
    }

    /**
     * Quick single-attempt failure history fetch for retry pass.
     * Uses tighter timeouts (1 page attempt, 1 popup attempt) to avoid wasting time
     * on providers that already failed with the full retry strategy.
     */
    private static String fetchSingleFailureHistoryQuick(CdpSession cdp, ProviderFailure pf,
                                                          String dateIso) throws Exception {
        String providerName = pf.provider;
        String providerUrl = BUILD_REPORT_BASE_URL + "Product?provider="
                + URLEncoder.encode(providerName, StandardCharsets.UTF_8)
                + "&version=" + BUILD_VERSION
                + "&date=" + URLEncoder.encode(dateIso, StandardCharsets.UTF_8);

        String navJs = "window.location.href='" + providerUrl.replace("'", "\\'") + "';'nav'";
        cdp.evaluate(navJs);
        Thread.sleep(4000);

        // Quick auth check — 5 polls × 1.5s = 7.5s max
        for (int w = 0; w < 5; w++) {
            String title = safe(cdp.evaluate("document.title"));
            if (title.toLowerCase().contains("sign in") || title.toLowerCase().contains("login")
                    || title.toLowerCase().contains("error")) {
                Thread.sleep(1500);
                continue;
            }
            break;
        }

        String pageTitle = safe(cdp.evaluate("document.title")).toLowerCase();
        if (pageTitle.contains("error")) return "Error while loading";

        // Quick table wait — 15s
        boolean tableLoaded = false;
        long waitEnd = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < waitEnd) {
            String rowCount = safe(cdp.evaluate("document.querySelectorAll('table tr').length"));
            if (parseIntOrZero(rowCount) > 2) { tableLoaded = true; break; }
            Thread.sleep(1200);
        }
        if (!tableLoaded) return "Error while loading";

        Thread.sleep(800);
        captureFailedTests(cdp, pf);

        // Single popup attempt
        String clickResult = safe(cdp.evaluate(CLICK_FAILURE_HISTORY_JS));
        if (clickResult.startsWith("clicked")) {
            String popupText = "";
            long popupDeadline = System.currentTimeMillis() + 4_000;
            while (System.currentTimeMillis() < popupDeadline) {
                Thread.sleep(1200);
                popupText = safe(cdp.evaluate(EXTRACT_FAILURE_HISTORY_JS));
                if (!popupText.isEmpty() && !"none".equals(popupText)) break;
            }
            if (!popupText.isEmpty() && !"none".equals(popupText)) {
                if (popupText.toLowerCase().contains("could not determine")) {
                    cdp.evaluate(CLOSE_POPUP_JS);
                    return "N/A";
                }
                String parsed = parseFailureDate(popupText);
                cdp.evaluate(CLOSE_POPUP_JS);
                if (!parsed.isEmpty()) return parsed;
            }
            cdp.evaluate(CLOSE_POPUP_JS);
        } else if ("found-no-link".equals(clickResult)) {
            return "N/A (no history link)";
        }
        return "Error while loading";
    }

    /**
     * Parses the popup text to extract a clean "date (N days ago)" string.
     * Returns empty string if no recognisable date/duration pattern is found —
     * callers must treat empty return as "N/A" so raw garbage is never displayed.
     */
    private static String parseFailureDate(String popupText) {
        if (popupText == null || popupText.isEmpty()) return "";

        // Pattern: yyyy-MM-dd (N days ago)
        Matcher m = Pattern.compile("(\\d{4}[-/]\\d{1,2}[-/]\\d{1,2})\\s*\\((\\d+\\s*days?\\s*ago)\\)")
                .matcher(popupText);
        if (m.find()) return m.group(1) + " (" + m.group(2) + ")";

        // Pattern: MM/dd/yyyy (N days ago)
        m = Pattern.compile("(\\d{1,2}/\\d{1,2}/\\d{4})\\s*\\((\\d+\\s*days?\\s*ago)\\)")
                .matcher(popupText);
        if (m.find()) return m.group(1) + " (" + m.group(2) + ")";

        // Pattern: "started failing on <date>" + optional "N days ago" elsewhere
        m = Pattern.compile("started failing.*?(\\d{4}[-/]\\d{1,2}[-/]\\d{1,2})").matcher(popupText);
        if (m.find()) {
            String date = m.group(1);
            Matcher dm = Pattern.compile("(\\d+\\s*days?\\s*ago)").matcher(popupText);
            return date + (dm.find() ? " (" + dm.group(1) + ")" : "");
        }

        // Pattern: date + "N days ago" anywhere (not necessarily adjacent)
        Matcher dateMatcher = Pattern.compile("(\\d{4}[-/]\\d{1,2}[-/]\\d{1,2})").matcher(popupText);
        Matcher agoMatcher  = Pattern.compile("(\\d+\\s*days?\\s*ago)").matcher(popupText);
        if (dateMatcher.find() && agoMatcher.find()) {
            return dateMatcher.group(1) + " (" + agoMatcher.group(1) + ")";
        }

        // Pattern: just a date with no "days ago"
        dateMatcher.reset();
        if (dateMatcher.find()) return dateMatcher.group(1);

        // Pattern: just "N days ago" with no date
        agoMatcher.reset();
        if (agoMatcher.find()) return agoMatcher.group(1);

        // Nothing recognisable — return empty so caller shows N/A
        return "";
    }

    /**
     * Extracts a sortable date string from the {@code failureSince} field for sorting.
     * Returns the date portion (e.g. "2026-03-20"), or special sentinel values:
     * <ul>
     *   <li>"0000-00-00" for Error/unknown — sorts FIRST (unknown duration = assume worst)</li>
     *   <li>"9999-12-31" for N/A — sorts last within group</li>
     * </ul>
     */
    /** Sort tier: 0 = no work at all (highest pickup priority), 1 = ticket raised (New/Ready),
     *  2 = active work (In Progress/Code Review/Open PR). */
    private static int sortTier(ProviderFailure f) {
        if (f.openPrCount > 0 || f.jiraInProgress > 0 || f.jiraCodeReview > 0 || !f.jiraKeysFixed.isEmpty()) return 2;
        if (f.jiraTicketRaised > 0) return 1;
        return 0;
    }

    private static String extractFailureDateForSort(String failureSince) {
        if (failureSince == null || failureSince.isEmpty()) return "9999-12-31";
        // Error while loading → unknown duration, could be failing for a long time → sort first
        if (failureSince.toLowerCase(Locale.ROOT).contains("error")) return "0000-00-00";
        // Try yyyy-MM-dd or yyyy/MM/dd
        Matcher m = Pattern.compile("(\\d{4}[-/]\\d{1,2}[-/]\\d{1,2})").matcher(failureSince);
        if (m.find()) {
            return m.group(1).replace('/', '-');
        }
        // Try "N days ago" — compute approximate date
        Matcher dm = Pattern.compile("(\\d+)\\s*days?\\s*ago").matcher(failureSince);
        if (dm.find()) {
            int daysAgo = Integer.parseInt(dm.group(1));
            return LocalDate.now().minusDays(daysAgo).format(URL_DATE_FORMAT);
        }
        return "9999-12-31"; // N/A → sort last
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  HTML REPORT GENERATION
    // ══════════════════════════════════════════════════════════════════════════

    private static String generateHtmlReport(List<ProviderFailure> failures,
                                              String dateDisplay,
                                              boolean hasJiraCreds,
                                              boolean hasAzureCreds,
                                              long startTimeMs) {
        StringBuilder rows = new StringBuilder();
        // +1 for # column, +1 for Action Recommendation column (always shown)
        // Jira adds 3 columns when present: In Progress, Code Review, Ticket Raised
        int totalCols = 4 + (hasJiraCreds ? 3 : 0) + (hasAzureCreds ? 1 : 0) + 1;

        if (failures.isEmpty()) {
            rows.append("<tr><td colspan='").append(totalCols).append("' class='empty-state'>")
                .append("\uD83C\uDF89 All NUnit tests are passing! No failures found.")
                .append("</td></tr>");
        } else {
            // Pre-compute pickup priority numbers for providers with NO ongoing work.
            // The failures list is already sorted: no-work first → longest-failing → most-failed → alpha.
            // We assign Priority-1 (highest) to the longest-failing with most failures, incrementing.
            Map<String, Integer> pickupPriority = computePickupPriorities(failures);

            int rowNum = 0;
            for (ProviderFailure f : failures) {
                rowNum++;
                String severity;
                if      (f.passRate < 50) severity = "critical";
                else if (f.passRate < 80) severity = "warning";
                else if (f.passRate < 95) severity = "moderate";
                else                      severity = "";

                int failed = f.total - f.passed;

                String jiraIp = "";
                String jiraCr = "";
                String jiraRaised = "";
                String prCol  = "";
                if (hasJiraCreds) {
                    jiraIp = buildJiraBadgeCell(f.jiraKeysIp, "In Progress Jira tickets");
                    jiraCr = buildJiraBadgeCell(f.jiraKeysCr, "Code Review Jira tickets");
                    jiraRaised = buildTicketRaisedCell(f.jiraKeysRaised, "Ticket Raised (New/Ready)");
                }
                if (hasAzureCreds) {
                    prCol = buildPrBadgeCell(f.prIds, "active Pull Requests");
                }

                // Failure Started cell — two-line output: date + "N days ago"
                String failureStartedCell = buildFailureStartedCell(f.failureSince);

                // Action Recommendation cell (with dynamic priority number for pickup providers)
                int priority = pickupPriority.getOrDefault(f.provider, 0);
                String actionCell = buildActionRecommendationCell(
                        f.openPrCount, f.jiraCodeReview, f.jiraInProgress, f.jiraTicketRaised, f.jiraKeysFixed, priority);

                rows.append(String.format(
                        "<tr class='%s' data-product='%s' data-rate='%.2f'>"
                        + "<td class='row-num'>%d</td>"
                        + "<td class='product-name'>%s</td>"
                        + "<td class='nunit-result'>"
                        +   "<span class='result-badge'>%s</span>"
                        +   "<span class='failed-count'>(%d failed)</span>"
                        + "</td>"
                        + "%s"
                        + "%s%s%s%s"
                        + "%s"
                        + "</tr>\n",
                        severity,
                        escapeHtml(f.provider.toLowerCase()),
                        f.passRate,
                        rowNum,
                        escapeHtml(f.provider) + buildFailedTestsBlock(f.failedTests),
                        escapeHtml(f.nunitResult),
                        failed,
                        failureStartedCell,
                        jiraIp, jiraCr, jiraRaised, prCol,
                        actionCell));
            }
        }

        long criticalCount = failures.stream().filter(f -> f.passRate < 80).count();
        String timestamp   = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));

        int colIdx = 4;
        String jiraHeaders = "";
        if (hasJiraCreds) {
            jiraHeaders = "<th onclick=\"sortTable(" + colIdx + ")\">Jira In Progress <span class=\"sort-icon\">&#x21C5;</span></th>"
                        + "<th onclick=\"sortTable(" + (colIdx + 1) + ")\">Jira Code Review <span class=\"sort-icon\">&#x21C5;</span></th>"
                        + "<th onclick=\"sortTable(" + (colIdx + 2) + ")\">Ticket Raised <span class=\"sort-icon\">&#x21C5;</span></th>";
            colIdx += 3;
        }
        String azureHeader = hasAzureCreds
                ? "<th onclick=\"sortTable(" + colIdx + ")\">Open PRs (Azure) <span class=\"sort-icon\">&#x21C5;</span></th>"
                : "";
        if (hasAzureCreds) colIdx++;
        String actionHeader = "<th onclick=\"sortTable(" + colIdx + ")\">Action Recommendation <span class=\"sort-icon\">&#x21C5;</span></th>";

        String monthYear = LocalDateTime.now().format(DateTimeFormatter.ofPattern("MMMM yyyy"));

        // Compute elapsed generation time
        long elapsedMs = System.currentTimeMillis() - startTimeMs;
        long totalSec  = elapsedMs / 1000;
        long mins = totalSec / 60;
        long secs = totalSec % 60;
        String generationTime = (mins > 0)
                ? String.format("%d min %d sec", mins, secs)
                : String.format("%d sec", secs);

        return HTML_TEMPLATE
                .replace("{{DATE}}", escapeHtml(dateDisplay))
                .replace("{{VERSION}}", String.valueOf(BUILD_VERSION))
                .replace("{{TOTAL_FAILING}}", String.valueOf(failures.size()))
                .replace("{{CRITICAL_COUNT}}", String.valueOf(criticalCount))
                .replace("{{TIMESTAMP}}", timestamp)
                .replace("{{MONTH_YEAR}}", monthYear)
                .replace("{{GENERATION_TIME}}", generationTime)
                .replace("{{JIRA_HEADERS}}", jiraHeaders)
                .replace("{{AZURE_HEADER}}", azureHeader)
                .replace("{{ACTION_HEADER}}", actionHeader)
                .replace("{{TABLE_ROWS}}", rows.toString());
    }

    // ── Action Recommendation logic ─────────────────────────────────────────

    /**
     * Pre-computes pickup priority numbers for providers with NO ongoing work.
     * The failures list must already be sorted (no-work first → longest-failing → most-failed → alpha).
     * Returns a map: providerName → priority number (1 = highest priority).
     */
    private static Map<String, Integer> computePickupPriorities(List<ProviderFailure> failures) {
        Map<String, Integer> priorities = new LinkedHashMap<>();
        int priority = 1;
        for (ProviderFailure f : failures) {
            boolean hasWork = f.openPrCount > 0 || f.jiraInProgress > 0 || f.jiraCodeReview > 0
                           || f.jiraTicketRaised > 0 || !f.jiraKeysFixed.isEmpty();
            if (!hasWork) {
                priorities.put(f.provider, priority++);
            }
        }
        return priorities;
    }

    /**
     * Determines the action recommendation text based on strict priority order:
     * <ol>
     *   <li>Open PR exists → "Waiting for PR to be merged"</li>
     *   <li>Jira Code Review → "Task is in Code Review"</li>
     *   <li>Jira In Progress → "Task is in Progress"</li>
     *   <li>Jira Ticket Raised (New/Ready) → "Ticket Raised"</li>
     *   <li>None → "Pickup Priority-N" (N = dynamic rank)</li>
     * </ol>
     */
    private static String getActionRecommendation(int prCount, int codeReviewCount, int inProgressCount, int ticketRaisedCount,
                                                  List<String> fixedKeys, int pickupPriority) {
        if (prCount > 0)            return "Waiting for PR to be merged";
        if (codeReviewCount > 0)    return "Task is in Code Review";
        if (inProgressCount > 0)    return "Task is in Progress";
        if (ticketRaisedCount > 0)  return "Ticket Raised";
        if (!fixedKeys.isEmpty())   return "Fixed today (" + String.join(", ", fixedKeys) + ") - verify on next build";
        return "Pickup Priority-" + Math.max(pickupPriority, 1);
    }

    /** Returns the CSS class for the action recommendation badge. */
    private static String getActionBadgeClass(int prCount, int codeReviewCount, int inProgressCount, int ticketRaisedCount,
                                              List<String> fixedKeys) {
        if (prCount > 0)            return "action-pr";
        if (codeReviewCount > 0)    return "action-review";
        if (inProgressCount > 0)    return "action-progress";
        if (ticketRaisedCount > 0)  return "action-raised";
        if (!fixedKeys.isEmpty())   return "action-fixed";
        return "action-pickup";
    }

    /** Render an Action Recommendation table cell with dynamic priority number. */
    private static String buildActionRecommendationCell(int prCount, int codeReviewCount, int inProgressCount, int ticketRaisedCount,
                                                        List<String> fixedKeys, int pickupPriority) {
        String text = getActionRecommendation(prCount, codeReviewCount, inProgressCount, ticketRaisedCount, fixedKeys, pickupPriority);
        String css  = getActionBadgeClass(prCount, codeReviewCount, inProgressCount, ticketRaisedCount, fixedKeys);
        return "<td><div class='cell-v'><span class='action-badge " + css + "'>"
             + escapeHtml(text) + "</span></div></td>";
    }

    /** Collapsible list of failed test names (names only). */
    private static String buildFailedTestsBlock(List<String[]> tests) {
        if (tests == null || tests.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("<details class='ft'><summary>Failed tests (")
                .append(tests.size()).append(")</summary><ul>");
        for (String[] t : tests) {
            sb.append("<li><span class='ft-name'>").append(escapeHtml(t[0])).append("</span></li>");
        }
        return sb.append("</ul></details>").toString();
    }

    /** Render a Failure Started cell: date on line 1, "N days ago" on line 2. */
    private static String buildFailureStartedCell(String raw) {
        String text = safe(raw).trim();
        if (text.isEmpty() || "N/A".equals(text) || text.startsWith("N/A") || text.startsWith("Error")) {
            return "<td><div class='cell-v muted'>" + (text.isEmpty() ? "N/A" : escapeHtml(text)) + "</div></td>";
        }

        // Pattern: yyyy-MM-dd (N days ago)
        Matcher m = Pattern.compile("(\\d{4}[-/]\\d{1,2}[-/]\\d{1,2})\\s*\\((.+?ago)\\)").matcher(text);
        if (m.find()) {
            return "<td><div class='cell-v failure-started'>"
                 + "<span class='fs-date'>" + escapeHtml(m.group(1)) + "</span>"
                 + "<span class='fs-ago'>" + escapeHtml(m.group(2).trim()) + "</span>"
                 + "</div></td>";
        }
        // Pattern: MM/dd/yyyy (N days ago)
        m = Pattern.compile("(\\d{1,2}/\\d{1,2}/\\d{4})\\s*\\((.+?ago)\\)").matcher(text);
        if (m.find()) {
            return "<td><div class='cell-v failure-started'>"
                 + "<span class='fs-date'>" + escapeHtml(m.group(1)) + "</span>"
                 + "<span class='fs-ago'>" + escapeHtml(m.group(2).trim()) + "</span>"
                 + "</div></td>";
        }
        // Pattern: just a date anywhere in text + optional "N days ago"
        m = Pattern.compile("(\\d{4}[-/]\\d{1,2}[-/]\\d{1,2})").matcher(text);
        if (m.find()) {
            String date = m.group(1);
            Matcher dm = Pattern.compile("(\\d+\\s*days?\\s*ago)").matcher(text);
            if (dm.find()) {
                return "<td><div class='cell-v failure-started'>"
                     + "<span class='fs-date'>" + escapeHtml(date) + "</span>"
                     + "<span class='fs-ago'>" + escapeHtml(dm.group(1).trim()) + "</span>"
                     + "</div></td>";
            }
            return "<td><div class='cell-v failure-started'>"
                 + "<span class='fs-date'>" + escapeHtml(date) + "</span>"
                 + "</div></td>";
        }
        // Pattern: just "N days ago"
        m = Pattern.compile("(\\d+\\s*days?\\s*ago)").matcher(text);
        if (m.find()) {
            return "<td><div class='cell-v failure-started'>"
                 + "<span class='fs-ago'>" + escapeHtml(m.group(1).trim()) + "</span>"
                 + "</div></td>";
        }

        // Nothing useful — show N/A
        return "<td><div class='cell-v muted'>N/A</div></td>";
    }

    /** Max items to show before collapsing with a "+N more" toggle. Only 1 link shown; rest hidden. */
    private static final int COLLAPSE_THRESHOLD = 1;

    /** Render a table cell with vertical layout: "Yes" badge + individual Jira links. Collapses when > COLLAPSE_THRESHOLD. */
    /** Render a table cell with vertical layout: "Yes" badge + individual Jira links. Collapses when > COLLAPSE_THRESHOLD. */
    private static String buildJiraBadgeCell(List<String> keys, String tooltip) {
        if (keys == null || keys.isEmpty()) {
            return "<td><div class='cell-v'><span class='badge-no'>No</span></div></td>";
        }
        StringBuilder sb = new StringBuilder("<td><div class='cell-v'>");
        sb.append("<span class='badge-yes'>Yes</span>");
        int visible = Math.min(keys.size(), COLLAPSE_THRESHOLD);
        for (int i = 0; i < visible; i++) {
            String key = keys.get(i);
            String url = JIRA_URL + "/browse/" + URLEncoder.encode(key, StandardCharsets.UTF_8);
            sb.append("<a href='").append(escapeHtml(url)).append("' target='_blank' rel='noopener' ")
              .append("class='item-link' title='").append(escapeHtml(tooltip)).append("'>")
              .append(escapeHtml(key)).append("</a>");
        }
        if (keys.size() > COLLAPSE_THRESHOLD) {
            String uid = "jira_" + System.nanoTime() + "_" + keys.hashCode();
            sb.append("<div class='collapse-items' id='").append(uid).append("'>");
            for (int i = COLLAPSE_THRESHOLD; i < keys.size(); i++) {
                String key = keys.get(i);
                String url = JIRA_URL + "/browse/" + URLEncoder.encode(key, StandardCharsets.UTF_8);
                sb.append("<a href='").append(escapeHtml(url)).append("' target='_blank' rel='noopener' ")
                  .append("class='item-link' title='").append(escapeHtml(tooltip)).append("'>")
                  .append(escapeHtml(key)).append("</a>");
            }
            sb.append("</div>");
            sb.append("<span class='toggle-more' onclick=\"toggleMore('").append(uid).append("',this)\">")
              .append("+").append(keys.size() - COLLAPSE_THRESHOLD).append(" more</span>");
        }
        sb.append("</div></td>");
        return sb.toString();
    }

    /** Render a Ticket Raised cell: "Raised" (sky-blue) / "Not Raised" (grey) + clickable links. */
    private static String buildTicketRaisedCell(List<String> keys, String tooltip) {
        if (keys == null || keys.isEmpty()) {
            return "<td><div class='cell-v'><span class='badge-not-raised'>Not Raised</span></div></td>";
        }
        StringBuilder sb = new StringBuilder("<td><div class='cell-v'>");
        sb.append("<span class='badge-raised'>Raised</span>");
        int visible = Math.min(keys.size(), COLLAPSE_THRESHOLD);
        for (int i = 0; i < visible; i++) {
            String key = keys.get(i);
            String url = JIRA_URL + "/browse/" + URLEncoder.encode(key, StandardCharsets.UTF_8);
            sb.append("<a href='").append(escapeHtml(url)).append("' target='_blank' rel='noopener' ")
              .append("class='item-link' title='").append(escapeHtml(tooltip)).append("'>")
              .append(escapeHtml(key)).append("</a>");
        }
        if (keys.size() > COLLAPSE_THRESHOLD) {
            String uid = "raised_" + System.nanoTime() + "_" + keys.hashCode();
            sb.append("<div class='collapse-items' id='").append(uid).append("'>");
            for (int i = COLLAPSE_THRESHOLD; i < keys.size(); i++) {
                String key = keys.get(i);
                String url = JIRA_URL + "/browse/" + URLEncoder.encode(key, StandardCharsets.UTF_8);
                sb.append("<a href='").append(escapeHtml(url)).append("' target='_blank' rel='noopener' ")
                  .append("class='item-link' title='").append(escapeHtml(tooltip)).append("'>")
                  .append(escapeHtml(key)).append("</a>");
            }
            sb.append("</div>");
            sb.append("<span class='toggle-more' onclick=\"toggleMore('").append(uid).append("',this)\">")
              .append("+").append(keys.size() - COLLAPSE_THRESHOLD).append(" more</span>");
        }
        sb.append("</div></td>");
        return sb.toString();
    }

    /** Render a table cell with vertical layout: "Yes" badge + individual PR links. Collapses when > COLLAPSE_THRESHOLD. */
    private static String buildPrBadgeCell(List<Integer> prIds, String tooltip) {
        if (prIds == null || prIds.isEmpty()) {
            return "<td><div class='cell-v'><span class='badge-no'>No</span></div></td>";
        }
        StringBuilder sb = new StringBuilder("<td><div class='cell-v'>");
        sb.append("<span class='badge-yes'>Yes</span>");
        int visible = Math.min(prIds.size(), COLLAPSE_THRESHOLD);
        for (int i = 0; i < visible; i++) {
            int id = prIds.get(i);
            String url = "https://dev.azure.com/" + AZURE_DEVOPS_ORG + "/" + AZURE_DEVOPS_PROJECT
                       + "/_git/" + AZURE_DEVOPS_REPO + "/pullrequest/" + id;
            sb.append("<a href='").append(escapeHtml(url)).append("' target='_blank' rel='noopener' ")
              .append("class='item-link' title='").append(escapeHtml(tooltip)).append("'>")
              .append("PR #").append(id).append("</a>");
        }
        if (prIds.size() > COLLAPSE_THRESHOLD) {
            String uid = "pr_" + System.nanoTime() + "_" + prIds.hashCode();
            sb.append("<div class='collapse-items' id='").append(uid).append("'>");
            for (int i = COLLAPSE_THRESHOLD; i < prIds.size(); i++) {
                int id = prIds.get(i);
                String url = "https://dev.azure.com/" + AZURE_DEVOPS_ORG + "/" + AZURE_DEVOPS_PROJECT
                           + "/_git/" + AZURE_DEVOPS_REPO + "/pullrequest/" + id;
                sb.append("<a href='").append(escapeHtml(url)).append("' target='_blank' rel='noopener' ")
                  .append("class='item-link' title='").append(escapeHtml(tooltip)).append("'>")
                  .append("PR #").append(id).append("</a>");
            }
            sb.append("</div>");
            sb.append("<span class='toggle-more' onclick=\"toggleMore('").append(uid).append("',this)\">")
              .append("+").append(prIds.size() - COLLAPSE_THRESHOLD).append(" more</span>");
        }
        sb.append("</div></td>");
        return sb.toString();
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  UTILITIES
    // ══════════════════════════════════════════════════════════════════════════

    private static String normalizeProvider(String provider) {
        if (provider == null) return "";
        String cleaned = provider.trim();
        if (cleaned.toLowerCase(Locale.ROOT).startsWith("provider")) {
            cleaned = cleaned.substring("provider".length()).trim();
        }
        return cleaned;
    }

    /**
     * Returns the exact Jira component name for JQL queries.
     * Falls back to the normalizeProvider() result if no override is defined.
     */
    static String toJiraComponent(String provider) {
        String normalized = normalizeProvider(provider);
        String key = normalized.toLowerCase(Locale.ROOT);
        return JIRA_COMPONENT_MAP.getOrDefault(key, normalized);
    }

    /**
     * Loads provider→Jira-component mappings from {@code provider-jira-map.csv}.
     * File format: {@code NormalizedProviderName,ExactJiraComponentName} (# comments, blank lines ignored).
     * Falls back to built-in defaults if the file is missing.
     */
    private static Map<String, String> loadJiraComponentMap() {
        Map<String, String> map = new HashMap<>();

        // Built-in defaults (used if the file is missing or doesn't cover these)
        map.put("apachekafka",                  "Apache Kafka");
        map.put("moneyforwardexpense",          "MFExpense");
        map.put("dynamics365businesscentral",   "Dynamics 365 Business Central");
        map.put("activedirectory",              "Active Directory");

        Path csvPath = Paths.get("config/provider-jira-map.csv");
        if (Files.exists(csvPath)) {
            try {
                int loaded = 0;
                for (String line : Files.readAllLines(csvPath, StandardCharsets.UTF_8)) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    int comma = line.indexOf(',');
                    if (comma < 0) continue;
                    String providerKey    = line.substring(0, comma).trim().toLowerCase(Locale.ROOT);
                    String jiraComponent  = line.substring(comma + 1).trim();
                    if (!providerKey.isEmpty() && !jiraComponent.isEmpty()) {
                        map.put(providerKey, jiraComponent);
                        loaded++;
                    }
                }
                System.out.println("Loaded " + loaded + " entries from provider-jira-map.csv");
            } catch (IOException e) {
                System.out.println("Warning: could not read provider-jira-map.csv: " + e.getMessage());
            }
        } else {
            System.out.println("provider-jira-map.csv not found — using built-in defaults only.");
        }
        return map;
    }

    /**
     * Loads PR author names to ignore from {@code pr-ignore-authors.txt}.
     * File format: one display name per line (# comments, blank lines ignored).
     * All comparisons are case-insensitive substring matches.
     */
    private static Set<String> loadPrIgnoreAuthors() {
        Set<String> authors = new LinkedHashSet<>();

        // Built-in defaults
        authors.add("erika furukawa");

        Path path = Paths.get("config/pr-ignore-authors.txt");
        if (Files.exists(path)) {
            try {
                int loaded = 0;
                for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    authors.add(line.toLowerCase(Locale.ROOT));
                    loaded++;
                }
                System.out.println("Loaded " + loaded + " entries from config/pr-ignore-authors.txt");
            } catch (IOException e) {
                System.out.println("Warning: could not read pr-ignore-authors.txt: " + e.getMessage());
            }
        }
        return authors;
    }

    /**
     * Loads Jira assignee names to ignore from {@code jira-ignore-assignees.txt}.
     * File format: one display name per line (# comments, blank lines ignored).
     * Names are used as-is in JQL {@code assignee NOT IN (...)}.
     */
    private static List<String> loadJiraIgnoreAssignees() {
        List<String> assignees = new ArrayList<>();
        Path path = Paths.get("config/jira-ignore-assignees.txt");
        if (Files.exists(path)) {
            try {
                int loaded = 0;
                for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    assignees.add(line);
                    loaded++;
                }
                System.out.println("Loaded " + loaded + " entries from jira-ignore-assignees.txt");
            } catch (IOException e) {
                System.out.println("Warning: could not read jira-ignore-assignees.txt: " + e.getMessage());
            }
        }
        return assignees;
    }

    private static class DateUtil {

        /** Regex matching version tokens like "v26", "V25", or plain "26". */
        private static final Pattern VERSION_PATTERN = Pattern.compile("(?i)\\bv?(\\d{2,3})\\b");

        /**
         * Extracts a build version from args (e.g. "v26", "26").
         * Returns {@link #DEFAULT_BUILD_VERSION} when no version token is found.
         */
        static int resolveVersion(String[] args) {
            for (String arg : (args == null ? new String[0] : args)) {
                String token = arg.trim();
                // Skip date-like tokens (yyyy-MM-dd or MM/dd/yyyy)
                if (token.contains("-") && token.length() >= 8) continue;
                if (token.contains("/") && token.length() >= 8) continue;
                // Skip known phrases
                if (token.equalsIgnoreCase("Generate") || token.equalsIgnoreCase("the")
                        || token.equalsIgnoreCase("latest") || token.equalsIgnoreCase("report")) continue;

                Matcher m = VERSION_PATTERN.matcher(token);
                if (m.matches()) {
                    return Integer.parseInt(m.group(1));
                }
            }
            return DEFAULT_BUILD_VERSION;
        }

        /**
         * Returns the args string with any version token (e.g. "v26") removed,
         * so the remainder can be parsed as a date or trigger phrase.
         */
        private static String stripVersionToken(String[] args) {
            StringBuilder sb = new StringBuilder();
            for (String arg : (args == null ? new String[0] : args)) {
                String token = arg.trim();
                if (token.isEmpty()) continue;
                // Skip version-only tokens
                if (token.contains("-") || token.contains("/") || token.length() > 5) {
                    // Likely a date or phrase — keep it
                    sb.append(token).append(" ");
                    continue;
                }
                Matcher m = VERSION_PATTERN.matcher(token);
                if (m.matches()) continue; // strip version token
                sb.append(token).append(" ");
            }
            return sb.toString().trim();
        }

        static boolean isLatestReportMode(String[] args) {
            String input = stripVersionToken(args);
            return input.isEmpty() || input.equalsIgnoreCase("Generate the latest report");
        }

        static LocalDate resolveTargetDate(String[] args) {
            String input = stripVersionToken(args);
            if (input.isEmpty() || input.equalsIgnoreCase("Generate the latest report")) {
                return LocalDate.now();
            }
            try {
                return LocalDate.parse(input, URL_DATE_FORMAT);
            } catch (Exception ignored) {
            }
            try {
                return LocalDate.parse(input, UI_DATE_FORMAT);
            } catch (Exception ignored) {
            }
            throw new IllegalArgumentException("Invalid date input. Use yyyy-MM-dd or MM/dd/yyyy, or pass 'Generate the latest report'. Version: v25, v26, etc.");
        }

        static String toUrlDate(LocalDate date) {
            return date.format(URL_DATE_FORMAT);
        }

        static String toUiDate(LocalDate date) {
            return date.format(UI_DATE_FORMAT);
        }
    }

    private static List<String> extractJsonStringField(String json, String fieldName) {
        List<String> values = new ArrayList<>();
        Pattern pattern = Pattern.compile(
                "\"" + Pattern.quote(fieldName) + "\"\\s*:\\s*\"((?:\\\\\"|[^\"])*)\"");
        Matcher matcher = pattern.matcher(json);
        while (matcher.find()) {
            values.add(matcher.group(1)
                    .replace("\\\\", "\\")
                    .replace("\\\"", "\"")
                    .replace("\\/", "/")
                    .replace("\\n", "\n")
                    .replace("\\r", "\r")
                    .replace("\\t", "\t"));
        }
        return values;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String escapeHtml(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;")
                   .replace("<", "&lt;")
                   .replace(">", "&gt;")
                   .replace("\"", "&quot;");
    }

    private static void openInBrowser(Path filePath) {
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(filePath.toUri());
                System.out.println("Opened in default browser.");
            } else {
                Runtime.getRuntime().exec(new String[]{"cmd", "/c", "start", "", filePath.toString()});
                System.out.println("Opened via cmd /c start.");
            }
        } catch (Exception e) {
            System.out.println("Could not open browser: " + e.getMessage());
            System.out.println("Open manually: " + filePath.toUri());
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  INNER CLASSES
    // ══════════════════════════════════════════════════════════════════════════

    private static class TestResult {
        final String product, nunit, junit, totalTime, message;
        TestResult(String product, String nunit, String junit, String totalTime, String message) {
            this.product   = safe(product);
            this.nunit     = safe(nunit);
            this.junit     = safe(junit);
            this.totalTime = safe(totalTime);
            this.message   = safe(message);
        }
    }

    static class ProviderFailure {
        final String provider;
        final String nunitResult;
        final int    passed;
        final int    total;
        final double passRate;
        int jiraInProgress = 0;           // count of "In Progress" Jira tickets
        int jiraCodeReview = 0;           // count of "Code Review" Jira tickets
        int jiraTicketRaised = 0;         // count of "New"/"Ready" Jira tickets (raised but not started)
        int openPrCount    = 0;           // count of active Azure DevOps PRs
        List<Integer> prIds = List.of();  // actual PR IDs for direct links
        List<String> jiraKeysIp = List.of();  // all issue keys for "In Progress"
        List<String> jiraKeysCr = List.of();  // all issue keys for "Code Review"
        List<String> jiraKeysRaised = List.of(); // all issue keys for "New"/"Ready"
        List<String> jiraKeysFixed = List.of();  // failure tickets Closed/Resolved in the last 2 days ("fixed today", waiting for next build)
        Map<String, String> jiraKeyToIdIp = Map.of();  // key→numericId for In Progress
        Map<String, String> jiraKeyToIdCr = Map.of();  // key→numericId for Code Review
        String failureSince = "";              // e.g., "2026-03-20 (9 days ago)"
        List<String[]> failedTests = List.of(); // {testName, details} from the build report's failed NUnit rows

        ProviderFailure(String provider, String nunitResult, int passed, int total) {
            this.provider    = provider;
            this.nunitResult = nunitResult;
            this.passed      = passed;
            this.total       = total;
            this.passRate    = total > 0 ? (passed * 100.0 / total) : 0;
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  HTML TEMPLATE
    // ══════════════════════════════════════════════════════════════════════════

    private static final String HTML_TEMPLATE = loadTemplate("providers-report-template.html");

    private static String loadTemplate(String name) {
        try (java.io.InputStream in = CheckFailures.class.getResourceAsStream("/" + name)) {
            if (in == null) throw new IllegalStateException("Missing classpath resource: " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load template: " + name, e);
        }
    }
}
