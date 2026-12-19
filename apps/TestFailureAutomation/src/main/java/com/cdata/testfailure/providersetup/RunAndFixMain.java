package com.cdata.testfailure.providersetup;

import javax.swing.JOptionPane;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Triggered by CLI phrase "Run and fix".
 * <p>
 * Runs provider tests via {@code run-tests.ps1}, parses JUnit output,
 * shows a summary table (total / passed / failed / failing test names + reason),
 * then loops: user fixes code → re-run until all tests pass.
 */
public final class RunAndFixMain {

    public static final String TRIGGER_PHRASE = "Run and fix";
    private static final String RUN_TESTS_SCRIPT = "C:\\Dev\\v25\\drivers\\Release\\projects\\run-tests.ps1";

    // JUnit console patterns
    private static final Pattern TESTS_RUN     = Pattern.compile("Tests run:\\s*(\\d+)");
    private static final Pattern FAILURES_PAT  = Pattern.compile("Failures:\\s*(\\d+)");
    private static final Pattern ERRORS_PAT    = Pattern.compile("Errors:\\s*(\\d+)");
    // e.g.  1) testFoo(tests.SomeTests)
    private static final Pattern FAIL_HEADER   = Pattern.compile("^\\d+\\)\\s+(\\S+)\\(([^)]+)\\)");

    private RunAndFixMain() {}

    public static boolean isRunAndFixMode(String[] args) {
        if (args == null || args.length == 0) return false;
        return String.join(" ", args).trim().equalsIgnoreCase(TRIGGER_PHRASE);
    }

    public static void run() {
        System.out.println();
        System.out.println("╔══════════════════════════════════════════════╗");
        System.out.println("║    Phase-2 — Run & Fix (via run-tests.ps1)   ║");
        System.out.println("╚══════════════════════════════════════════════╝");
        System.out.println();

        String raw = UIHandler.promptText(
                "Enter Provider Name (e.g. Okta, MSTeams, Reckon):",
                "Run and Fix — Provider Tests", "");
        if (raw == null || raw.trim().isEmpty()) {
            System.out.println("Cancelled — no provider entered.");
            return;
        }

        // run-tests.ps1 expects short name (no "Provider" prefix)
        String shortName = raw.trim();
        if (shortName.toLowerCase(Locale.ROOT).startsWith("provider")) {
            shortName = shortName.substring(8);
        }

        System.out.println("Provider : " + shortName);
        System.out.println("Script   : " + RUN_TESTS_SCRIPT);
        System.out.println();

        if (!new File(RUN_TESTS_SCRIPT).isFile()) {
            System.out.println("✗ run-tests.ps1 not found at: " + RUN_TESTS_SCRIPT);
            return;
        }

        Scanner scanner = new Scanner(System.in);
        int iteration = 1;

        while (true) {
            System.out.println("═══════════════════════════════════════════════");
            System.out.println("  Iteration " + iteration + " — Running tests for " + shortName);
            System.out.println("═══════════════════════════════════════════════");
            System.out.println();

            TestRunResult result = executeTests(shortName);

            // Print summary
            printSummary(result, shortName, iteration);

            if (result.failures == 0 && result.errors == 0 && result.totalRun > 0) {
                System.out.println("✓ ALL TESTS PASSED — nothing to fix!");
                break;
            }

            if (result.totalRun == 0 && result.buildError) {
                System.out.println("✗ Project is not built — no compiled test classes found.");
                System.out.println("  Build the project in IntelliJ first, then retry.");
                break;
            }

            // Show failing tests with details
            if (!result.failingTests.isEmpty()) {
                System.out.println();
                System.out.println("─── Failing Tests ────────────────────────────");
                int idx = 1;
                for (FailingTest ft : result.failingTests) {
                    System.out.printf("  %d) %s.%s%n", idx++, ft.className, ft.methodName);
                    if (!ft.reason.isEmpty()) {
                        System.out.println("     → " + ft.reason);
                    }
                    if (!ft.location.isEmpty()) {
                        System.out.println("     @ " + ft.location);
                    }
                }
                System.out.println("──────────────────────────────────────────────");
            }

            System.out.println();
            System.out.print("Fix the code, then type 'r' to re-run or 'q' to quit: ");
            String input = scanner.nextLine().trim().toLowerCase(Locale.ROOT);
            if (input.equals("q") || input.equals("quit")) {
                System.out.println("Run and fix stopped by user.");
                break;
            }
            iteration++;
            System.out.println();
        }
    }

    // ── Test execution ──────────────────────────────────────────────────

    private static TestRunResult executeTests(String shortName) {
        TestRunResult result = new TestRunResult();
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    "powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass",
                    "-File", RUN_TESTS_SCRIPT,
                    "-Provider", shortName
            );
            pb.redirectErrorStream(true);
            Process proc = pb.start();

            List<String> lines = new ArrayList<>();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    lines.add(line);
                    System.out.println("  | " + line);  // stream output live
                }
            }
            proc.waitFor();
            result.exitCode = proc.exitValue();

            parseJUnitOutput(lines, result);
        } catch (Exception e) {
            System.out.println("✗ Failed to execute run-tests.ps1: " + e.getMessage());
            result.exitCode = -1;
        }
        return result;
    }

    // ── JUnit output parser ──────────────────────────────────────────────

    private static void parseJUnitOutput(List<String> lines, TestRunResult result) {
        Set<String> seenMethods = new LinkedHashSet<>();

        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);

            // Check for build/compile errors
            if (line.contains("No compiled") || line.contains("not found") || line.contains("not built")) {
                result.buildError = true;
            }

            // "Tests run: 42,  Failures: 3"
            Matcher runM = TESTS_RUN.matcher(line);
            if (runM.find()) result.totalRun = Integer.parseInt(runM.group(1));

            Matcher failM = FAILURES_PAT.matcher(line);
            if (failM.find()) result.failures = Integer.parseInt(failM.group(1));

            Matcher errM = ERRORS_PAT.matcher(line);
            if (errM.find()) result.errors = Integer.parseInt(errM.group(1));

            // Parse individual failure blocks: "1) testMethod(tests.ClassName)"
            Matcher hdr = FAIL_HEADER.matcher(line.trim());
            if (hdr.find()) {
                String method = hdr.group(1);
                String cls    = hdr.group(2);
                String key = cls + "#" + method;
                if (seenMethods.add(key)) {
                    FailingTest ft = new FailingTest();
                    ft.methodName = method;
                    ft.className  = cls;

                    // Next lines: reason + stack location
                    if (i + 1 < lines.size()) {
                        String reasonLine = lines.get(i + 1).trim();
                        ft.reason = reasonLine;
                    }
                    // Find first "at tests." line for location
                    for (int j = i + 1; j < Math.min(i + 10, lines.size()); j++) {
                        String sl = lines.get(j).trim();
                        if (sl.startsWith("at tests.")) {
                            ft.location = sl;
                            break;
                        }
                    }
                    result.failingTests.add(ft);
                }
            }
        }

        // Fallback: if we parsed 0 totalRun but exit code != 0, it's a build/setup error
        if (result.totalRun == 0 && result.exitCode != 0) {
            result.buildError = true;
        }
    }

    // ── Summary printer ──────────────────────────────────────────────────

    private static void printSummary(TestRunResult r, String provider, int iteration) {
        System.out.println();
        System.out.println("╔══════════════════════════════════════════════╗");
        System.out.printf( "║  Test Summary — %s (run #%d)%n", provider, iteration);
        System.out.println("╠══════════════════════════════════════════════╣");
        System.out.printf( "║  Total tests : %-5d                        ║%n", r.totalRun);
        int passed = r.totalRun - r.failures - r.errors;
        System.out.printf( "║  Passed      : %-5d                        ║%n", Math.max(passed, 0));
        System.out.printf( "║  Failures    : %-5d                        ║%n", r.failures);
        System.out.printf( "║  Errors      : %-5d                        ║%n", r.errors);
        System.out.printf( "║  Unique fail : %-5d                        ║%n", r.failingTests.size());
        System.out.println("╚══════════════════════════════════════════════╝");
    }

    // ── Data classes ────────────────────────────────────────────────────

    private static class TestRunResult {
        int totalRun;
        int failures;
        int errors;
        int exitCode;
        boolean buildError;
        List<FailingTest> failingTests = new ArrayList<>();
    }

    private static class FailingTest {
        String methodName = "";
        String className  = "";
        String reason     = "";
        String location   = "";
    }
}

