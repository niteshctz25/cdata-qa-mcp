package com.cdata.testfailure.providersetup;

import com.cdata.testfailure.providersetup.DebugSetupService.DebugSetupResult;
import com.cdata.testfailure.providersetup.UIHandler.SetupInput;


/**
 * Phase-2 entry point — Provider Debug Setup automation.
 * <p>
 * Shows a popup dialog for provider name + edition (jdbc/odbc), then delegates
 * to the external {@code debug-setup-tool} PowerShell project via
 * {@link DebugSetupService}.
 */
public final class SetupMain {

    private static String failedTestsFromReport(String provider, String version, String edition) {
        try {
            java.nio.file.Path f = java.nio.file.Paths.get("reports", "providers-report-" + version + ".html");
            System.out.println("Failed-test source: " + f.toAbsolutePath());
            if (!java.nio.file.Files.exists(f)) {
                System.out.println("  report not found for " + version);
                return "";
            }
            String html = new String(java.nio.file.Files.readAllBytes(f), java.nio.charset.StandardCharsets.UTF_8);
            String key = "data-product='" + provider.toLowerCase() + "'";
            int start = html.indexOf(key);
            if (start < 0) return "";
            int end = html.indexOf("</tr>", start);
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("<span class='ft-name'>([^<]+)</span>").matcher(html.substring(start, end));
            java.util.List<String> out = new java.util.ArrayList<>();
            while (m.find()) {
                String raw = m.group(1).replace("&amp;", "&").trim();
                String n = raw.startsWith("RSSBus.") ? raw.substring(7) : raw;
                int dot = n.lastIndexOf('.');
                if (dot <= 0 || !"jdbc".equalsIgnoreCase(edition)) { out.add(raw); continue; }
                String method = n.substring(dot + 1);
                if (method.startsWith("Test")) method = "test" + method.substring(4);
                out.add(n.substring(0, dot) + "#" + method);
            }
            return String.join(",", out);
        } catch (Exception e) {
            return "";
        }
    }

    public static void run() {
        System.out.println();
        System.out.println("╔══════════════════════════════════════════════╗");
        System.out.println("║   Phase-2 — Provider Debug Setup Automation  ║");
        System.out.println("╚══════════════════════════════════════════════╝");
        System.out.println();

        // 1. Prompt user for provider name + edition via popup dialog
        SetupInput input = UIHandler.promptSetupInput();
        if (input == null) {
            System.out.println("Setup cancelled — no provider name entered.");
            return;
        }
        System.out.println("Provider : " + input.providerName());
        System.out.println("Edition  : " + input.edition());
        System.out.println("Version  : " + input.version());
        if (input.skipUpdates()) {
            System.out.println("Updates  : ⚠ Environment updates skipped by user (SVN/Git)");
        } else {
            System.out.println("Updates  : Full (SVN + Git pull)");
        }
        System.out.println("IntelliJ : " + (input.openIntelliJ() ? "yes — open project" : "no"));
        System.out.println("Mode     : " + (input.openExistingOnly() ? "open existing project only" : "full debug setup"));

        // 2. Load configuration
        ConfigLoader config;
        try {
            config = new ConfigLoader();
        } catch (Exception e) {
            System.out.println("Configuration error: " + e.getMessage());
            return;
        }
        System.out.println("Tool path: " + config.getDebugSetupToolPath());
        System.out.println();

        // 3. Execute debug setup via external PowerShell tool
        CommandExecutor executor = new CommandExecutor();
        DebugSetupService service = new DebugSetupService(config, executor);

        if (input.sequential()) {
            runSequential(service, input);
            return;
        }

        if (!UIHandler.ACTION_SETUP.equals(input.action())) {
            String pattern = "";
            if (UIHandler.ACTION_TESTS.equals(input.action())) {
                String prefill = failedTestsFromReport(input.providerName(), input.version(), input.edition());
                String p = UIHandler.promptText(
                        "UNIT_TEST_PATTERN (comma-separated, e.g. tests.OfflineTests#testFoo; Class.Method is auto-converted to Class#Method).\n"
                                + "Pre-filled with failed tests from the report; clear it to run all tests:",
                        "Run tests", prefill);
                if (p != null) pattern = p;
            }
            DebugSetupResult r = service.executeBuildAction(
                    input.providerName(), input.edition(), input.version(), input.action(), pattern, input.alreadyBuilt(), input.skipUpdates());
            System.out.println(r.success()
                    ? "✓ " + input.action() + " launched in a new terminal window."
                    : "✗ " + input.action() + " failed: " + r.commandResult());
            return;
        }

        DebugSetupResult result = service.executeSetup(
                input.providerName(), input.edition(), input.version(),
                input.skipUpdates(), input.openIntelliJ(), input.openExistingOnly(),
                "");

        // 4. Final status
        System.out.println();
        System.out.println("═══════════════════════════════════════════════");
        if (result.success()) {
            System.out.println("✓ Provider setup launched in a new terminal window.");
            System.out.println("  Provider : " + input.providerName() + " (" + input.edition() + ")");
            if (input.openExistingOnly()) {
                System.out.println("  Running in OPEN-ONLY mode (setup commands skipped).");
            }
            System.out.println("  Watch the new window for step-by-step progress.");
            if (input.openIntelliJ()) {
                System.out.println("  IntelliJ will open automatically after all steps complete.");
            }
            System.out.println("  The window stays open — press Enter there when done.");
        } else {
            System.out.println("✗ Failed to launch provider setup: " + result.failedStep()
                    + " for " + input.providerName() + " (" + input.edition() + ")");
        }
        System.out.println("═══════════════════════════════════════════════");
    }

    /**
     * "Multiple providers, one after another": runs the chosen action for every provider in the list, one at a time.
     * Each provider's window is waited for and closes by itself (see {@link DebugSetupService#setSequentialBatch}); the
     * output of each is saved to Downloads\batch-&lt;provider&gt;-&lt;action&gt;-&lt;date&gt;.log. A failure does not stop the
     * batch. For "Run tests" the failed tests are taken from the report for each provider (no popup per provider).
     */
    /** Reads the batch transcript of a provider and returns the first failure line (e.g. "make data prod exited 2"), or null if none. */
    private static String scanBatchLog(String provider, String action) {
        try {
            String label = ("Setup".equals(action) ? "setup" : action).replaceAll("[^A-Za-z0-9]+", "-");
            java.nio.file.Path f = java.nio.file.Paths.get(System.getProperty("user.home"), "Downloads",
                    "batch-" + provider + "-" + label + "-" + java.time.LocalDate.now() + ".log");
            if (!java.nio.file.Files.exists(f)) return "no log found (" + f.getFileName() + ")";
            for (String l : java.nio.file.Files.readAllLines(f, java.nio.charset.StandardCharsets.UTF_8)) {
                String t = l.trim();
                if (t.contains("FAILED") || t.startsWith("✗") || t.contains("TerminatingError")) {
                    return t.length() > 120 ? t.substring(0, 120) : t;
                }
            }
        } catch (Exception e) {
            return "could not read log: " + e.getMessage();
        }
        return null;
    }

    /** True if the provider's batch log for this action contains the given text. */
    private static boolean logContains(String provider, String action, String text) {
        try {
            String label = ("Setup".equals(action) ? "setup" : action).replaceAll("[^A-Za-z0-9]+", "-");
            java.nio.file.Path f = java.nio.file.Paths.get(System.getProperty("user.home"), "Downloads",
                    "batch-" + provider + "-" + label + "-" + java.time.LocalDate.now() + ".log");
            return java.nio.file.Files.exists(f)
                    && java.nio.file.Files.readString(f, java.nio.charset.StandardCharsets.UTF_8).contains(text);
        } catch (Exception e) {
            return false;
        }
    }

    static void runSequential(DebugSetupService service, SetupInput input) {
        service.setSequentialBatch(true);
        java.util.List<String> providers = input.providerNames();
        System.out.println("Sequential batch: " + providers.size() + " providers — " + String.join(", ", providers));
        System.out.println("Action   : " + input.action());
        System.out.println("Each provider runs to completion before the next starts; windows close by themselves.");
        System.out.println("Logs     : " + System.getProperty("user.home") + "\\Downloads\\batch-<provider>-<action>-<date>.log");
        java.util.List<String> summary = new java.util.ArrayList<>();
        int n = 0;
        for (String provider : providers) {
            n++;
            System.out.println();
            System.out.println("──── [" + n + "/" + providers.size() + "] " + provider + " ────");
            long t0 = System.currentTimeMillis();
            DebugSetupResult r;
            if (UIHandler.ACTION_SETUP.equals(input.action())) {
                r = service.executeSetup(provider, input.edition(), input.version(),
                        input.skipUpdates(), input.openIntelliJ(), input.openExistingOnly(), "");
            } else {
                String pattern = "";
                if (UIHandler.ACTION_TESTS.equals(input.action())) {
                    pattern = failedTestsFromReport(provider, input.version(), input.edition());
                    if (pattern.isEmpty()) System.out.println("  (no failed tests found in the report for " + provider + " — running all tests)");
                }
                r = service.executeBuildAction(provider, input.edition(), input.version(), input.action(),
                        pattern, input.alreadyBuilt(), input.skipUpdates());
            }
            long mins = (System.currentTimeMillis() - t0) / 60000;
            String logProblem = r.success() ? scanBatchLog(provider, input.action()) : null;
            boolean ok = r.success() && logProblem == null;
            boolean testRun = UIHandler.ACTION_TESTS.equals(input.action());
            boolean passed = ok && testRun && logContains(provider, input.action(), "All tests passed");
            if (testRun && ok && !passed) ok = false; // finished but no explicit pass marker: don't claim success
            String line = (ok ? "✓ " : "✗ ") + provider + " — " + input.action()
                    + (passed ? ": all tests passed"
                       : ok ? " finished"
                       : r.success() && logProblem != null ? ": TESTS FAILED / PROBLEM — " + logProblem
                       : r.success() ? ": finished but no pass result found, check the log"
                       : " failed: " + r.failedStep())
                    + " (" + mins + " min)";
            System.out.println(line);
            summary.add(line);
        }
        System.out.println();
        System.out.println("═══════════════ Batch summary ═══════════════");
        summary.forEach(System.out::println);
        System.out.println("Logs are in Downloads (batch-<provider>-<action>-<date>.log); patches and Jira drafts, if any, are in Downloads too.");
        System.out.println("═══════════════════════════════════════════════");
    }
}
