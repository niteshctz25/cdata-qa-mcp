package com.cdata.testfailure.providersetup;

import com.cdata.testfailure.providersetup.CommandExecutor.CommandResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Executes the provider debug setup workflow by building a PowerShell script
 * and launching it in a <b>new terminal window</b>.
 * <p>
 * Steps (when updates are NOT skipped):
 * <ol>
 *   <li>0a – {@code git pull}  in {@code drivers.path}</li>
 *   <li>0b – {@code svn update} in {@code libs.path}</li>
 *   <li>0c – {@code svn update} in {@code tests.path}</li>
 *   <li>1 – {@code make data prod=Provider<Name>}  in {@code drivers.path\Release}</li>
 *   <li>2 – {@code make data _urls _jdbc|_odbc}    in {@code drivers.path\Release\Provider<Name>}</li>
 *   <li>3 – {@code tcl jdbcproj|odbcproj.tcl Provider<Name>} in {@code drivers.path}</li>
 * </ol>
 * All paths are read from {@code config.properties}.
 */
public final class DebugSetupService {

    private final ConfigLoader config;

    public DebugSetupService(ConfigLoader config, CommandExecutor executor) {
        this.config = config;
        // executor kept in signature for API compatibility but not used (new-window approach)
    }

    /**
     * Sequential batch mode: each window is waited for (Start-Process -Wait), has no -NoExit, auto-answers every
     * Read-Host prompt and records its output with Start-Transcript, so several providers can run one after another
     * without anyone pressing Enter.
     */
    private boolean sequentialBatch = false;
    /** Batch only: set once the first provider's script includes the ProviderBase build, so later ones skip it. */
    private boolean providerBaseBuiltInBatch = false;

    public void setSequentialBatch(boolean sequentialBatch) {
        this.sequentialBatch = sequentialBatch;
    }

    private String batchPrefix(String providerName, String label) {
        if (!sequentialBatch) return "";
        String safeLabel = label.replaceAll("[^A-Za-z0-9]+", "-");
        return "function Read-Host { param($Prompt) Write-Host \"[batch] auto-continuing: $Prompt\" -ForegroundColor DarkGray }\n"
                + "$batchLog = Join-Path $env:USERPROFILE ('Downloads\\batch-" + providerName + "-" + safeLabel
                + "-' + (Get-Date -Format 'yyyy-MM-dd') + '.log')\n"
                + "try { Start-Transcript -Path $batchLog -Force | Out-Null } catch {}\n";
    }

    /** Launches the generated script in a new PowerShell window; in batch mode waits until that window has finished. */
    private void launchWindow(Path tempScript) throws IOException {
        String path = tempScript.toAbsolutePath().toString().replace("'", "''");
        String command = sequentialBatch
                ? "Start-Process powershell.exe -Wait -ArgumentList @('-NoProfile','-ExecutionPolicy','Bypass','-File','" + path + "')"
                : "Start-Process powershell.exe -ArgumentList @('-NoProfile','-ExecutionPolicy','Bypass','-NoExit','-File','" + path + "')";
        Process launcher = new ProcessBuilder(
                "powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass",
                "-WindowStyle", "Hidden", "-Command", command).start();
        if (sequentialBatch) {
            try {
                launcher.waitFor();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for the provider window", ie);
            }
        }
    }

    /** Overall result of the debug setup invocation. */
    public record DebugSetupResult(
            String providerName,
            String edition,
            boolean success,
            String failedStep,
            CommandResult commandResult
    ) {}

    /**
     * Builds a PowerShell script with all setup steps and launches it in a new terminal window.
     *
     * @param providerName normalised name with Provider prefix
     * @param edition      "jdbc" or "odbc"
     * @param skipUpdates  if true, skips git pull + SVN update steps
     * @param openIntelliJ if true, opens the generated .ipr project in IntelliJ after setup
     * @return result — success means the window was launched, not that all steps passed
     */
    public DebugSetupResult executeSetup(String providerName, String edition,
                                         boolean skipUpdates, boolean openIntelliJ,
                                         boolean openExistingOnly, String runtimeGuidePathOverride) {
        return executeSetup(providerName, edition, "v25", skipUpdates, openIntelliJ, openExistingOnly, runtimeGuidePathOverride);
    }

    /**
     * Builds a PowerShell script with all setup steps and launches it in a new terminal window.
     *
     * @param version      "v25", "v26" or "v27" — replaces "v25" in all configured paths
     */
    public DebugSetupResult executeSetup(String providerName, String edition, String version,
                                         boolean skipUpdates, boolean openIntelliJ,
                                         boolean openExistingOnly, String runtimeGuidePathOverride) {
        // Apply version substitution — replace v25 with selected version in all paths
        String driversPath    = toWin(applyVersion(config.getDriversPath(), version));
        String libsPath       = toWin(applyVersion(config.getLibsPath(), version));
        String testsPath      = toWin(applyVersion(config.getTestsPath(), version));
        String svnPath        = toWin(config.getSvnExecutablePath());
        String fixMdPath      = toWin(config.getIssueFixMdPath());
        if (runtimeGuidePathOverride != null && !runtimeGuidePathOverride.isBlank()) {
            fixMdPath = toWin(runtimeGuidePathOverride);
        }
        String intellijPath   = toWin(config.getIntelliJPath());
        String driversRelease = driversPath + "\\Release";
        String providerRelease = driversRelease + "\\" + providerName;
        boolean ideEdition    = edition.equalsIgnoreCase("jdbc") || edition.equalsIgnoreCase("odbc");
        String projScript     = !ideEdition ? null
                : edition.equalsIgnoreCase("odbc") ? "odbcproj.tcl" : "jdbcproj.tcl";
        if (!ideEdition) {
            openIntelliJ = false;
            openExistingOnly = false;
        }
        String projectDir     = driversRelease + "\\projects\\" + providerName + "_" + edition;
        String iprPath        = projectDir + "\\" + providerName + ".ipr";

        System.out.println();
        System.out.println("═══ Provider Setup — " + providerName + " (" + edition + ") ═══");
        System.out.println("  Drivers path  : " + driversPath);
        System.out.println("  Libs path     : " + libsPath);
        System.out.println("  Tests path    : " + testsPath);
        System.out.println("  SVN exe path  : " + (svnPath.isEmpty() ? "(auto-detect)" : svnPath));
        System.out.println("  Skip updates  : " + (skipUpdates ? "yes (SVN/Git skipped)" : "no (full update)"));
        boolean effectiveOpenIntelliJ = openIntelliJ || openExistingOnly;
        System.out.println("  Open IntelliJ : " + (effectiveOpenIntelliJ ? "yes" : "no"));
        System.out.println("  Mode          : " + (openExistingOnly ? "open-existing-only" : "full-setup"));
        if (effectiveOpenIntelliJ) {
            System.out.println("  IntelliJ path : " + (intellijPath.isEmpty() ? "(not configured)" : intellijPath));
            System.out.println("  .ipr path     : " + iprPath);
            System.out.println("  Fix MD path   : " + (fixMdPath.isEmpty() ? "AGENTS.md (default)" : fixMdPath));
        }
        System.out.println();

        // If user asked to open existing project but .ipr is missing, auto-fallback
        // to full setup so the project gets generated automatically.
        if (openExistingOnly && !Files.isRegularFile(Paths.get(iprPath))) {
            System.out.println("  ⚠ Existing project not found at .ipr path.");
            System.out.println("  → Auto-fallback: switching to full setup to create the project.");
            openExistingOnly = false;
            effectiveOpenIntelliJ = true;
        }

        // ── Build PowerShell script ────────────────────────────────────────
        String script;
        if (openExistingOnly) {
            script = buildOpenProjectOnlyScript(providerName, edition, intellijPath, iprPath, fixMdPath, testsPath);
        } else {
            script = buildScript(providerName, edition, skipUpdates,
                    driversPath, libsPath, testsPath,
                    driversRelease, providerRelease, projScript,
                    effectiveOpenIntelliJ, intellijPath, iprPath, svnPath, fixMdPath);
        }

        script = batchPrefix(providerName, "setup") + script;

        // ── Copy skill files + generate .github/copilot-instructions.md ───
        if (ideEdition) {
            generateCopilotInstructionsAndCopySkills(projectDir, providerName, edition, version, testsPath, driversPath);
        }

        // ── Write to temp .ps1 file ────────────────────────────────────────
        Path tempScript;
        try {
            tempScript = Files.createTempFile("provider-setup-", ".ps1");
            // Write UTF-8 WITH BOM — PowerShell 5.1 reads files as Windows-1252 by default.
            // Without BOM, Unicode chars (e.g. box-drawing, check marks) cause parse errors.
            byte[] bom     = { (byte) 0xEF, (byte) 0xBB, (byte) 0xBF };
            byte[] content = script.getBytes(StandardCharsets.UTF_8);
            byte[] withBom = new byte[bom.length + content.length];
            System.arraycopy(bom,     0, withBom, 0,           bom.length);
            System.arraycopy(content, 0, withBom, bom.length,  content.length);
            Files.write(tempScript, withBom);
        } catch (IOException e) {
            String msg = "Failed to write setup script: " + e.getMessage();
            System.out.println("  ✗ " + msg);
            return fail(providerName, edition, "Script generation", msg);
        }

        // ── Launch in a NEW PowerShell window ─────────────────────────────
        System.out.println("  → Launching provider setup in a new terminal window...");
        System.out.println("    Watch the new window for step-by-step progress.");
        System.out.println();

        try {
            // Use Start-Process via a hidden launcher so -NoExit applies to the new window
            // This keeps the window open even if the script errors before Read-Host
            // (in sequential batch mode the window is waited for and closes by itself)
            launchWindow(tempScript);
            return new DebugSetupResult(providerName, edition, true, null,
                    CommandResult.ok("Launched in new terminal window"));
        } catch (IOException e) {
            String msg = "Failed to launch terminal window: " + e.getMessage();
            System.out.println("  ✗ " + msg);
            return fail(providerName, edition, "Launch", msg);
        }
    }

    /**
     * Runs a build-skill action (tests / docs / compile check) in a new terminal window.
     *
     * @param action      one of the UIHandler.ACTION_* constants (not Setup)
     * @param testPattern optional UNIT_TEST_PATTERN for the test action; may be blank
     */
    public DebugSetupResult executeBuildAction(String providerName, String edition, String version,
                                               String action, String testPattern, boolean alreadyBuilt,
                                               boolean skipUpdates) {
        String driversPath = toWin(applyVersion(config.getDriversPath(), version));
        String libsPath    = toWin(applyVersion(config.getLibsPath(), version));
        String testsPath   = toWin(applyVersion(config.getTestsPath(), version));
        String svnCfg      = toWin(config.getSvnExecutablePath());
        String release     = driversPath + "\\Release";
        String providerDir = release + "\\" + providerName;
        String editionDir  = providerDir + "\\" + edition;
        String pattern     = testPattern == null ? "" : testPattern.trim().replaceAll("[\\s,]+", ",");
        if (!pattern.matches("[A-Za-z0-9_.*#,]*")) {
            return fail(providerName, edition, action, "Invalid test pattern: " + pattern);
        }

        StringBuilder cmds = new StringBuilder();
        boolean setupRuns = action.equals(UIHandler.ACTION_DOCS) || !alreadyBuilt;
        if (!skipUpdates && setupRuns) {
            cmds.append("Write-Host 'Updating git + svn...' -ForegroundColor Yellow\n");
            cmds.append("Set-Location '").append(driversPath).append("'\n");
            cmds.append("git pull\n");
            String svnCandidates = svnCfg.isBlank() ? "" : "'" + svnCfg.replace("'", "''") + "',";
            cmds.append("$svn = $null\n");
            cmds.append("foreach ($c in @(").append(svnCandidates)
                .append("'C:\\Program Files\\TortoiseSVN\\bin\\svn.exe','C:\\Program Files (x86)\\TortoiseSVN\\bin\\svn.exe')) ")
                .append("{ if (Test-Path $c) { $svn = $c; break } }\n");
            cmds.append("if (-not $svn) { $g = Get-Command svn -ErrorAction SilentlyContinue; if ($g) { $svn = $g.Source } }\n");
            for (String p : new String[]{libsPath, testsPath}) {
                cmds.append("if ($svn) { Set-Location '").append(p.replace("'", "''"))
                    .append("'; & $svn update } else { Write-Host 'svn not found - skipping' -ForegroundColor Yellow }\n");
            }
        }
        boolean needsBuild = !alreadyBuilt
                && (action.equals(UIHandler.ACTION_TESTS) || action.equals(UIHandler.ACTION_COMPILE));
        if (needsBuild) {
            String stop = "if ($LASTEXITCODE -ne 0) { Write-Host \"  ✗ Build failed (exit $LASTEXITCODE)\" -ForegroundColor Red; "
                    + "Read-Host 'Press Enter to close'; exit 1 }\n";
            cmds.append("Write-Host 'Building first (tick \"Provider already built\" to skip)...' -ForegroundColor Yellow\n");
            cmds.append("Set-Location '").append(release).append("'\n");
            if (!(sequentialBatch && providerBaseBuiltInBatch)) {
                cmds.append("make data prod=ProviderBase\n").append(stop);
                if (sequentialBatch) providerBaseBuiltInBatch = true;
            }
            cmds.append("make data prod=").append(providerName).append("\n").append(stop);
            cmds.append("Set-Location '").append(providerDir).append("'\n");
            cmds.append("make urls\n").append(stop);
            cmds.append("make _").append(edition).append("\n").append(stop);
            String tcl = tclFor(edition);
            if (tcl != null) {
                cmds.append("Write-Host 'Creating IntelliJ project (").append(tcl).append(")...' -ForegroundColor Yellow\n");
                cmds.append("Set-Location '").append(driversPath).append("'\n");
                cmds.append("tcl ").append(tcl).append(" ").append(providerName).append("\n").append(stop);
            }
        }
        if (needsBuild && (edition.equalsIgnoreCase("jdbc") || edition.equalsIgnoreCase("odbc"))) {
            generateCopilotInstructionsAndCopySkills(release + "\\projects\\" + providerName + "_" + edition,
                    providerName, edition, version, testsPath, driversPath);
        }
        switch (action) {
            case UIHandler.ACTION_TESTS -> {
                if (!edition.equalsIgnoreCase("jdbc") && !edition.equalsIgnoreCase("ado")) {
                    return fail(providerName, edition, action, "Unit tests are supported for jdbc and ado only");
                }
                cmds.append("Set-Location '").append(editionDir).append("'\n");
                if (edition.equalsIgnoreCase("jdbc")) {
                    // Tests run in UTC-06:00 (US and Canada Central); force it for every Java process started from here
                    // (make, the test runner and the auto-fix Claude's own runs) so results do not depend on the Windows time zone.
                    cmds.append("$env:JAVA_TOOL_OPTIONS = ('-Duser.timezone=America/Chicago ' + $env:JAVA_TOOL_OPTIONS).Trim()\n");
                    cmds.append("Write-Host 'Java time zone forced to America/Chicago (UTC-06:00, US and Canada Central)' -ForegroundColor Yellow\n");
                }
                cmds.append("$log = Join-Path $env:TEMP 'run-tests-").append(providerName).append(".log'\n");
                // cdbuild prints only a target trace, so results are read from tests\AntReport.xml after each run.
                cmds.append("$ant = Join-Path (Get-Location) 'tests\\AntReport.xml'; $ran = 0; $antFail = 0\n");
                boolean jdbcEd = edition.equalsIgnoreCase("jdbc");
                if (jdbcEd) {
                    // run_tests runs the existing tests jar; rebuild it so a stale jar (older than the test source) never gives wrong results.
                    cmds.append("Write-Host 'Rebuilding tests jar (cdbuild build_tests)...' -ForegroundColor Yellow\n");
                    cmds.append("cdbuild build_tests\n");
                    cmds.append("if ($LASTEXITCODE -ne 0) { Write-Host \"  ✗ build_tests failed (exit $LASTEXITCODE)\" -ForegroundColor Red; Read-Host 'Press Enter to close'; exit 1 }\n");
                }
                // TestRunnerMain accepts ONE class#methodGlob pattern, never a comma list, so run each test separately.
                java.util.List<String> patterns = new java.util.ArrayList<>();
                if (jdbcEd) {
                    for (String t : pattern.split(",")) {
                        String p = t.trim();
                        if (p.isEmpty()) continue;
                        // The runner needs class#method; a report-style Class.Method matches nothing ("No tests executed").
                        if (!p.contains("#") && p.indexOf('.') > 0 && !p.endsWith(".")) {
                            int d = p.lastIndexOf('.');
                            p = p.substring(0, d) + "#" + p.substring(d + 1);
                        }
                        patterns.add(p);
                    }
                }
                if (patterns.size() > 1) {
                    cmds.append("if (Test-Path $log) { Remove-Item $log }\n");
                    cmds.append("$testExit = 0\n");
                    cmds.append("$patterns = @(");
                    for (int i = 0; i < patterns.size(); i++) {
                        cmds.append(i > 0 ? "," : "").append("'").append(patterns.get(i)).append("'");
                    }
                    cmds.append(")\n");
                    cmds.append("$n = 0\n");
                    cmds.append("foreach ($t in $patterns) {\n");
                    cmds.append("  $n++; Write-Host \"[$n/$($patterns.Count)] $t\" -ForegroundColor Cyan\n");
                    cmds.append("  $t0 = Get-Date\n");
                    cmds.append("  make run_tests -D UNIT_TEST_PATTERN=$t 2>&1 | Out-File -FilePath $log -Append -Encoding utf8\n");
                    cmds.append("  if ($LASTEXITCODE -ne 0) { $testExit = $LASTEXITCODE }\n");
                    cmds.append(ANT_COLLECT);
                    cmds.append("}\n");
                } else {
                    cmds.append("$t0 = Get-Date\n");
                    cmds.append("make run_tests");
                    if (patterns.size() == 1) cmds.append(" -D UNIT_TEST_PATTERN=").append(patterns.get(0));
                    cmds.append(" 2>&1 | Out-File -FilePath $log -Encoding utf8\n");
                    cmds.append("$testExit = $LASTEXITCODE\n");
                    cmds.append(ANT_COLLECT);
                }
                cmds.append(buildAutoFixCommands(providerName, edition, version, driversPath, testsPath, editionDir,
                        jdbcEd ? "" : pattern));
            }
            case UIHandler.ACTION_DOCS -> {
                cmds.append("Set-Location '").append(release).append("'\n");
                if (!(sequentialBatch && providerBaseBuiltInBatch)) {
                    cmds.append("make data prod=ProviderBase\n");
                    if (sequentialBatch) providerBaseBuiltInBatch = true;
                }
                cmds.append("make data prod=").append(providerName).append("\n");
                cmds.append("Set-Location '").append(providerDir).append("'\n");
                cmds.append("make suburls sub=help\n");
                cmds.append("make suburls sub=help/").append(edition).append("\n");
                cmds.append("Set-Location '").append(providerDir).append("\\help'\n");
                cmds.append("make ").append(edition).append("_help\n");
            }
            case UIHandler.ACTION_COMPILE -> {
                cmds.append("Set-Location '").append(editionDir).append("'\n");
                cmds.append("make commit_checker_minimum_compile\n");
            }
            default -> {
                return fail(providerName, edition, action, "Unknown action: " + action);
            }
        }

        String script = batchPrefix(providerName, action)
                + "$host.UI.RawUI.WindowTitle = '" + action + " — " + providerName + " (" + edition + ")'\n"
                + "Write-Host '" + action + " — " + providerName + " (" + edition + ")' -ForegroundColor Cyan\n"
                + cmds.toString().replaceAll("(?m)^(Set-Location '[^']*')$", "$1 -ErrorAction Stop")
                + "Write-Host ''\n"
                + "if ($LASTEXITCODE -eq 0) { Write-Host '  ✓ Done' -ForegroundColor Green } "
                + "else { Write-Host \"  ✗ exited $LASTEXITCODE\" -ForegroundColor Red }\n"
                + "Read-Host 'Press Enter to close'\n";

        try {
            Path tempScript = Files.createTempFile("provider-action-", ".ps1");
            byte[] bom     = { (byte) 0xEF, (byte) 0xBB, (byte) 0xBF };
            byte[] content = script.getBytes(StandardCharsets.UTF_8);
            byte[] withBom = new byte[bom.length + content.length];
            System.arraycopy(bom, 0, withBom, 0, bom.length);
            System.arraycopy(content, 0, withBom, bom.length, content.length);
            Files.write(tempScript, withBom);
            launchWindow(tempScript);
            return new DebugSetupResult(providerName, edition, true, null,
                    CommandResult.ok("Launched in new terminal window"));
        } catch (IOException e) {
            return fail(providerName, edition, "Launch", "Failed to launch terminal window: " + e.getMessage());
        }
    }

    /** PowerShell run after each make run_tests: add this run's testcases/failures from a fresh AntReport.xml. */
    private static final String ANT_COLLECT =
            "if ((Test-Path $ant) -and ((Get-Item $ant).LastWriteTime -ge $t0)) { "
            + "$x = [xml](Get-Content $ant -Raw); "
            + "$ran += @($x.SelectNodes('//testcase')).Count; "
            + "$antFail += @($x.SelectNodes('//testcase[failure or error]')).Count; "
            + "foreach ($c in @($x.SelectNodes('//testcase'))) { $tcName = $c.classname + '#' + $c.name; "
            + "if ($c.failure -or $c.error) { $tcMsg = if ($c.failure) { $c.failure.message } else { $c.error.message }; "
            + "$tcLine = '  FAIL ' + $tcName + ' : ' + $tcMsg; Write-Host $tcLine -ForegroundColor Red; Add-Content -Path $log -Value $tcLine } "
            + "else { Write-Host ('  PASS ' + $tcName) -ForegroundColor Green } } }\n";

    /** Project-generator tcl script in the drivers root for an edition; null if none exists (tableau). */
    private static String tclFor(String edition) {
        return switch (edition.toLowerCase()) {
            case "jdbc" -> "jdbcproj.tcl";
            case "odbc" -> "odbcproj.tcl";
            case "ado" -> "adoproj.tcl";
            case "powerbi" -> "pbiproj.tcl";
            default -> null;
        };
    }

    /** PowerShell that, when tests failed, runs headless Claude with the fix skill, then writes patch + Jira draft to Downloads. */
    private static String buildAutoFixCommands(String providerName, String edition, String version,
                                               String driversPath, String testsPath, String editionDir,
                                               String nunitTests) {
        String qaWorkspace = Paths.get("").toAbsolutePath().toString();
        String skill = qaWorkspace + "\\skills\\SKILL.md";
        String testsDir = driversPath + "\\" + providerName + "\\tests";

        StringBuilder s = new StringBuilder();
        boolean jdbc = edition.equalsIgnoreCase("jdbc");
        // JDBC: cdbuild prints only a target trace, so failures and "did anything run" come from tests\AntReport.xml
        // ($antFail / $ran, filled after each run). The console text is still scanned for ADO and for build errors.
        s.append("$failed = ($testExit -ne 0) -or (Select-String -Path $log -Pattern 'Failures:\\s*[1-9]|Errors:\\s*[1-9]|FAILED|\\d\\)Failure:' -Quiet)")
         .append(jdbc ? " -or ($antFail -gt 0)\n" : "\n");
        // A pass needs proof that tests ran (the "target does not exist" line from make is harmless noise).
        s.append("$notRun = ").append(jdbc ? "(-not $failed) -and ($ran -eq 0)" : "$false").append("\n");
        s.append("if ($notRun) { Write-Host '  ✗ No tests executed (no fresh tests\\AntReport.xml with test cases) - NOT a pass' -ForegroundColor Red }\n");
        s.append("elseif (-not $failed) { Write-Host '  ✓ All tests passed - nothing to fix' -ForegroundColor Green }\n");
        s.append("else {\n");
        s.append("  if (-not (Get-Command claude -ErrorAction SilentlyContinue)) { Write-Host '  ✗ claude CLI not found - cannot auto-fix' -ForegroundColor Red }\n");
        s.append("  else {\n");
        s.append("    $dl = Join-Path $env:USERPROFILE 'Downloads'; $d = Get-Date -Format 'yyyy-MM-dd'\n");
        s.append("    $patch = Join-Path $dl \"").append(providerName).append("-fix-$d.patch\"\n");
        s.append("    $jira  = Join-Path $dl \"jira-ticket-").append(providerName).append("-$d.txt\"\n");
        s.append("    $prompt = @\"\n");
        s.append("Some unit tests failed for ").append(providerName).append(" (").append(edition).append(", ").append(version).append(").\n");
        s.append("1. Read the skill at ").append(skill).append(" and follow its pipeline, including STEP 2B (check open PRs for the same or an alternate fix BEFORE editing; if an open PR already has the same fix, tell the user, apply that PR's changes locally instead of writing your own, re-run the failing tests, and if they all pass write a short NO TICKET NEEDED note instead of a Jira ticket and patch) and then its Universal Fix-Flow.\n");
        s.append("2. The test output is in $log. Identify the failing tests from it and fix them with minimal targeted edits (provider repo: ")
         .append(driversPath).append("\\").append(providerName).append(", tests: ").append(testsPath).append(").\n");
        if (!nunitTests.isEmpty()) {
            s.append("These are NUnit (ADO.NET) tests from the failure report: ").append(nunitTests).append(". Focus only on them.\n");
        }
        s.append("3. Re-run with make run_tests from ").append(editionDir)
         .append(edition.equalsIgnoreCase("jdbc")
                 ? " -D UNIT_TEST_PATTERN=<class>#<method> ONE test per run (no comma lists, the runner takes a single pattern; loop over the failing tests)"
                 : "")
         .append(" and iterate until they pass (max 3 attempts). In this automated run, command-line test runs are allowed (this overrides the skill's \"never run tests from the command line\" rule); also read any IntelliJ test history XML if present.\n");
        s.append("4. Save all changes as a patch to $patch (git diff in ").append(driversPath).append("; append svn diff of ")
         .append(testsPath).append(" if changed).\n");
        s.append("5. Write a Jira ticket draft per the ticket section of the skill to $jira.\n");
        s.append("Do not commit or push anything. Finish with a 3-line summary.\n");
        s.append("\"@\n");
        s.append("    Write-Host 'Tests failed - starting AI fix (claude)...' -ForegroundColor Yellow\n");
        s.append("    $wd = '").append(testsDir.replace("'", "''")).append("'; if (-not (Test-Path $wd)) { $wd = '")
         .append(driversPath).append("\\").append(providerName).append("' }\n");
        s.append("    Set-Location $wd -ErrorAction Stop\n");
        // Headless claude -p prints nothing until it ends. Stream events so the window shows Claude's text and every tool call live,
        // and keep the raw stream in Downloads for later.
        s.append("    $aiLog = Join-Path $dl \"ai-fix-").append(providerName).append("-$d.jsonl\"\n");
        s.append("    Write-Host \"  Live stream (raw log: $aiLog)\" -ForegroundColor DarkGray\n");
        s.append("    $prompt | claude -p --output-format stream-json --verbose --permission-mode acceptEdits --allowedTools 'Read,Edit,Write,Glob,Grep,Bash' --add-dir '")
         .append(qaWorkspace).append("' --add-dir '").append(testsPath).append("' 2>&1 | Tee-Object -FilePath $aiLog | ForEach-Object {\n");
        s.append("      $line = $_; try { $e = $line | ConvertFrom-Json -ErrorAction Stop } catch { Write-Host $line; return }\n");
        s.append("      if ($e.type -eq 'assistant') { foreach ($c in $e.message.content) {\n");
        s.append("        if ($c.type -eq 'text') { Write-Host $c.text -ForegroundColor White }\n");
        s.append("        elseif ($c.type -eq 'tool_use') { $in = ($c.input | ConvertTo-Json -Compress -Depth 5); if ($in.Length -gt 220) { $in = $in.Substring(0,220) + '...' }; Write-Host ('  > ' + $c.name + ' ' + $in) -ForegroundColor DarkCyan } } }\n");
        s.append("      elseif ($e.type -eq 'result') { Write-Host ''; Write-Host $e.result -ForegroundColor Green }\n");
        s.append("    }\n");
        s.append("    if ((Test-Path $patch) -and (Get-Item $patch).Length -eq 0) { Remove-Item $patch; Write-Host '  No code changes were made - no patch written (see Jira draft)' -ForegroundColor Yellow }\n");
        s.append("    if (Test-Path $patch) { Write-Host \"  Patch : $patch\" -ForegroundColor Green }\n");
        s.append("    if (Test-Path $jira)  { Write-Host \"  Jira  : $jira\" -ForegroundColor Green }\n");
        s.append("  }\n}\n");
        return s.toString();
    }

    // ──────────────────────────────────────────────────────────────────────
    // CLAUDE.md Generator (single self-contained file for all agents)
    // ──────────────────────────────────────────────────────────────────────

    /**
     * Writes one CLAUDE.md into each provider directory.
     * The file contains the Provider Context table plus the full SKILL.md content inlined —
     * no separate skills/ folder, no .github/ folder needed.
     */
    private static void generateCopilotInstructionsAndCopySkills(
            String projectDir, String providerName, String edition,
            String version, String testsPath, String driversPath) {
        String qaWorkspace = Paths.get("").toAbsolutePath().toString();

        // 1. IntelliJ project dir
        cleanupOldFiles(projectDir);
        writeClaudeMd(projectDir, projectDir, providerName, edition, version, driversPath, qaWorkspace);

        // 2. Driver tests dir (e.g. C:\Dev\v25\drivers\ProviderExchange\tests)
        String driverTestsDir = driversPath + "\\" + providerName + "\\tests";
        if (Files.isDirectory(Paths.get(driverTestsDir))) {
            cleanupOldFiles(driverTestsDir);
            writeClaudeMd(driverTestsDir, projectDir, providerName, edition, version, driversPath, qaWorkspace);
        } else {
            System.out.println("  ⚠ Driver tests dir not found — skipping: " + driverTestsDir);
        }
    }

    /** Writes a single self-contained CLAUDE.md into {@code writeDir}. */
    private static void writeClaudeMd(String writeDir, String intellijProjectDir,
                                       String providerName, String edition,
                                       String version, String driversPath,
                                       String qaWorkspace) {
        try {
            String content = buildClaudeMdContent(
                    qaWorkspace, writeDir, intellijProjectDir, providerName, edition, version, driversPath);
            if (content == null) return;
            Path outFile = Paths.get(writeDir, "CLAUDE.md");
            Files.createDirectories(outFile.getParent());
            Files.writeString(outFile, content, StandardCharsets.UTF_8);
            System.out.println("  ✓ CLAUDE.md written → " + outFile);
        } catch (Exception e) {
            System.out.println("  ⚠ Could not write CLAUDE.md: " + e.getMessage());
        }
    }

    /**
     * Loads the template, reads SKILL.md, inlines its content, and substitutes all tokens.
     * Returns {@code null} if either file is missing.
     */
    private static String buildClaudeMdContent(String qaWorkspace, String writeDir,
                                                String intellijProjectDir,
                                                String providerName, String edition,
                                                String version, String driversPath) throws Exception {
        Path templatePath = Paths.get(qaWorkspace, "skills", "copilot-instructions-template.md");
        if (!Files.isRegularFile(templatePath)) {
            System.out.println("  ⚠ Template not found — skipping: " + templatePath);
            return null;
        }
        Path skillPath = Paths.get(qaWorkspace, "skills", "SKILL.md");
        if (!Files.isRegularFile(skillPath)) {
            System.out.println("  ⚠ SKILL.md not found — skipping: " + skillPath);
            return null;
        }

        String template     = Files.readString(templatePath, StandardCharsets.UTF_8);
        String skillContent = Files.readString(skillPath, StandardCharsets.UTF_8);

        String shortName      = providerName.startsWith("Provider")
                ? providerName.substring("Provider".length()) : providerName;
        String driverTestsDir = driversPath + "\\" + providerName + "\\tests";
        String scriptsDir     = driversPath + "\\" + providerName + "\\scripts";
        String testHistoryDir = findTestHistoryDir(providerName);

        return template
            .replace("{{PROVIDER_NAME}}",       providerName)
            .replace("{{SHORT_NAME}}",           shortName)
            .replace("{{EDITION}}",              edition)
            .replace("{{EDITION_UPPER}}",        edition.toUpperCase())
            .replace("{{VERSION}}",              version)
            .replace("{{VERSION_UPPER}}",        version.toUpperCase())
            .replace("{{DRIVER_TESTS_DIR}}",     driverTestsDir)
            .replace("{{SCRIPTS_DIR}}",          scriptsDir)
            .replace("{{DRIVERS_PATH}}",         driversPath)
            .replace("{{INTELLIJ_PROJECT_DIR}}", intellijProjectDir)
            .replace("{{QA_WORKSPACE}}",         qaWorkspace)
            .replace("{{TEST_HISTORY_DIR}}",     testHistoryDir)
            .replace("{{SKILL_CONTENT}}",        skillContent);
    }

    /** Removes old multi-file artefacts left by previous provider setup runs. */
    private static void cleanupOldFiles(String projectDir) {
        String[] toDelete = { "skills", ".github", ".claude" };
        for (String rel : toDelete) {
            Path target = Paths.get(projectDir, rel);
            if (!Files.exists(target)) continue;
            try {
                deleteRecursive(target);
                System.out.println("  ✓ Removed old dir → " + target);
            } catch (IOException e) {
                System.out.println("  ⚠ Could not remove " + target + ": " + e.getMessage());
            }
        }
    }

    /** Deletes a file or directory tree. */
    private static void deleteRecursive(Path path) throws IOException {
        if (Files.isDirectory(path)) {
            java.io.File[] children = path.toFile().listFiles();
            if (children != null) {
                for (java.io.File child : children) deleteRecursive(child.toPath());
            }
        }
        Files.deleteIfExists(path);
    }

    /**
     * Tries to locate the IntelliJ test history subfolder for the given provider by scanning
     * {@code %LOCALAPPDATA%\JetBrains\IdeaIC*\testHistory\{providerName}*}.
     * Returns the full path with trailing backslash, or a pattern hint if not found.
     */
    private static String findTestHistoryDir(String providerName) {
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData == null) localAppData = System.getProperty("user.home") + "\\AppData\\Local";

        Path jetBrainsDir = Paths.get(localAppData, "JetBrains");
        if (!Files.isDirectory(jetBrainsDir)) {
            return localAppData + "\\JetBrains\\IdeaIC\\testHistory\\" + providerName + "<hash>\\";
        }
        java.io.File[] ideaDirs = jetBrainsDir.toFile().listFiles(
                f -> f.isDirectory() && f.getName().startsWith("IdeaIC"));
        if (ideaDirs == null || ideaDirs.length == 0) {
            return jetBrainsDir + "\\IdeaIC\\testHistory\\" + providerName + "<hash>\\";
        }
        java.util.Arrays.sort(ideaDirs, (a, b) -> b.getName().compareTo(a.getName()));
        Path testHistoryBase = ideaDirs[0].toPath().resolve("testHistory");

        if (Files.isDirectory(testHistoryBase)) {
            java.io.File[] matches = testHistoryBase.toFile().listFiles(
                    f -> f.isDirectory() && f.getName().startsWith(providerName));
            if (matches != null && matches.length > 0) {
                java.util.Arrays.sort(matches, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                return matches[0].getAbsolutePath() + "\\";
            }
        }
        return testHistoryBase + "\\" + providerName + "<hash>\\";
    }

    // ──────────────────────────────────────────────────────────────────────

    private static String buildOpenProjectOnlyScript(String provider, String edition,
                                                     String intellijPath, String iprPath, String fixMdPath,
                                                     String testsPath) {
        StringBuilder s = new StringBuilder(1024);
        s.append("$ErrorActionPreference = 'Continue'\n");
        s.append("$ProgressPreference = 'SilentlyContinue'\n");
        s.append("$host.UI.RawUI.WindowTitle = 'Provider Setup — Open Existing: ").append(provider)
                .append(" (").append(edition).append(")'\n\n");

        s.append("function Write-Warn($m) { Write-Host \"  ⚠ $m\" -ForegroundColor Yellow }\n");
        s.append("function Write-OK   { Write-Host '  ✓ Done' -ForegroundColor Green }\n\n");

        s.append("Write-Host ''\n");
        s.append("Write-Host '═══════════════════════════════════════════════════' -ForegroundColor White\n");
        s.append("Write-Host '  OPEN EXISTING PROJECT MODE' -ForegroundColor Cyan\n");
        s.append("Write-Host '═══════════════════════════════════════════════════' -ForegroundColor White\n");
        s.append("$iprPath = '").append(iprPath).append("'\n");
        s.append("Write-Host '  .ipr : ' -ForegroundColor DarkGray -NoNewline\n");
        s.append("Write-Host $iprPath -ForegroundColor Gray\n");

        if (intellijPath.isBlank()) {
            s.append("Write-Warn 'intellij.path is not set in config.properties'\n");
        } else {
            s.append("$ideaExe = '").append(intellijPath).append("'\n");
            s.append("if (-not (Test-Path $ideaExe)) { Write-Warn \"IntelliJ not found at: $ideaExe\" }\n");
            s.append("elseif (-not (Test-Path $iprPath)) { Write-Warn \"Project file not found: $iprPath\" }\n");
            s.append("else {\n");
            s.append("    Start-Process $ideaExe -ArgumentList \"`\"$iprPath`\"\"\n");
            s.append("    Write-Host '  Opened project' -ForegroundColor DarkGray\n");
            s.append("    Write-OK\n");
            s.append("}\n");
        }

        s.append("Write-Host ''\n");

        s.append("Read-Host 'Press Enter to close'\n");
        s.append("exit 0\n");
        return s.toString();
    }

    private String buildScript(String provider, String edition, boolean skipUpdates,
                                      String driversPath, String libsPath, String testsPath,
                                      String driversRelease, String providerRelease, String projScript,
                                      boolean openIntelliJ, String intellijPath, String iprPath,
                                      String svnPath, String fixMdPath) {
        StringBuilder s = new StringBuilder(2048);

        // ── Preamble ──────────────────────────────────────────────────────
        s.append("$ErrorActionPreference = 'Continue'\n");
        s.append("$ProgressPreference = 'SilentlyContinue'\n");
        s.append("$host.UI.RawUI.WindowTitle = 'Provider Setup — ").append(provider)
                .append(" (").append(edition).append(")'\n\n");

        // ── Helper functions ──────────────────────────────────────────────
        s.append("function Write-Step($lbl, $msg) {\n");
        s.append("    Write-Host ''\n");
        s.append("    Write-Host '─────────────────────────────────────────────────' -ForegroundColor DarkGray\n");
        s.append("    Write-Host \"  [$lbl] $msg\" -ForegroundColor Cyan\n");
        s.append("}\n");
        s.append("function Write-OK   { Write-Host '  ✓ Done' -ForegroundColor Green }\n");
        s.append("function Write-Warn($m) { Write-Host \"  ⚠ $m\" -ForegroundColor Yellow }\n");
        s.append("function Write-Fail($m) { Write-Host \"  ✗ FAILED: $m\" -ForegroundColor Red }\n\n");

        s.append("$svnCmd = $null\n");
        s.append("function Resolve-SvnCmd {\n");
        s.append("    if ($svnCmd) { return $svnCmd }\n");
        if (svnPath == null || svnPath.isBlank()) {
            s.append("    $candidates = @(\n");
            s.append("        'C:\\Program Files\\TortoiseSVN\\bin\\svn.exe',\n");
            s.append("        'C:\\Program Files (x86)\\TortoiseSVN\\bin\\svn.exe'\n");
            s.append("    )\n");
        } else {
            s.append("    $candidates = @('").append(svnPath.replace("\\", "\\\\")).append("')\n");
        }
        s.append("    foreach ($c in $candidates) { if ($c -and (Test-Path $c)) { $svnCmd = $c; return $svnCmd } }\n");
        s.append("    $cmd = Get-Command svn -ErrorAction SilentlyContinue\n");
        s.append("    if ($cmd) { $svnCmd = $cmd.Source; return $svnCmd }\n");
        s.append("    return $null\n");
        s.append("}\n");
        s.append("function Invoke-SvnUpdate($path, $label) {\n");
        s.append("    Write-Step $label \"svn update  ->  $path\"\n");
        s.append("    try {\n");
        s.append("        Set-Location $path -ErrorAction Stop\n");
        s.append("        $exe = Resolve-SvnCmd\n");
        s.append("        if (-not $exe) { Write-Warn 'svn.exe/TortoiseProc.exe not found. Skipping.'; return }\n");
        s.append("        if ($exe -match '(?i)TortoiseProc\\.exe$') {\n");
        s.append("            & $exe /command:update /path:$path /closeonend:1\n");
        s.append("        } else {\n");
        s.append("            & $exe update\n");
        s.append("        }\n");
        s.append("        if ($LASTEXITCODE -ne 0) { Write-Warn \"svn update returned $LASTEXITCODE (continuing)\" }\n");
        s.append("        else { Write-OK }\n");
        s.append("    } catch { Write-Warn \"svn update: $($_.Exception.Message) (continuing)\" }\n");
        s.append("}\n\n");

        // ── Title banner ─────────────────────────────────────────────────
        s.append("$failed = $false\n");
        s.append("Write-Host ''\n");
        s.append("Write-Host '═══════════════════════════════════════════════════' -ForegroundColor White\n");
        s.append("Write-Host '  Provider Setup — ").append(provider)
                .append(" (").append(edition).append(")' -ForegroundColor Cyan\n");
        s.append("Write-Host '═══════════════════════════════════════════════════' -ForegroundColor White\n");
        s.append("Write-Host '  Drivers : ").append(driversPath).append("' -ForegroundColor DarkGray\n");
        s.append("Write-Host '  Libs    : ").append(libsPath).append("' -ForegroundColor DarkGray\n");
        s.append("Write-Host '  Tests   : ").append(testsPath).append("' -ForegroundColor DarkGray\n");
        s.append("Write-Host ''\n\n");


        // ── Environment updates ──────────────────────────────────────────
        if (skipUpdates) {
            s.append("Write-Host '  ⚠ Environment updates skipped by user (SVN/Git)' -ForegroundColor Yellow\n");
            s.append("Write-Host ''\n\n");
        } else {
            // Git pull — drivers
            s.append("Write-Step '0a/3' 'git pull  →  ").append(driversPath).append("'\n");
            s.append("try {\n");
            s.append("    Set-Location '").append(driversPath).append("' -ErrorAction Stop\n");
            s.append("    git pull\n");
            s.append("    if ($LASTEXITCODE -ne 0) { Write-Warn \"git pull returned $LASTEXITCODE (continuing)\" }\n");
            s.append("    else { Write-OK }\n");
            s.append("} catch { Write-Warn \"git pull: $($_.Exception.Message) (continuing)\" }\n\n");

            // SVN update — libs + tests (with svn.exe auto-detection)
            s.append("Invoke-SvnUpdate '").append(libsPath).append("' '0b/3'\n\n");
            s.append("Invoke-SvnUpdate '").append(testsPath).append("' '0c/3'\n\n");
        }

        // ── Step 1/3 — make data prod ────────────────────────────────────
        s.append("if (-not $failed) {\n");
        s.append("    Write-Step '1/3' 'make data prod=").append(provider).append("'\n");
        s.append("    Write-Host '  Path: ").append(driversRelease).append("' -ForegroundColor DarkGray\n");
        s.append("    try {\n");
        s.append("        Set-Location '").append(driversRelease).append("' -ErrorAction Stop\n");
        // ProviderBase must be built first (its help entities/maps are used by every provider's make data);
        // without it make data fails in nsgmls with "general entity ... not defined". In a sequential batch it is
        // built once, by the first provider.
        boolean needProviderBase = !(sequentialBatch && providerBaseBuiltInBatch);
        if (needProviderBase) {
            s.append("        Write-Host '  make data prod=ProviderBase (required first)' -ForegroundColor DarkGray\n");
            s.append("        make data prod=ProviderBase\n");
            s.append("        if ($LASTEXITCODE -ne 0) { $failed = $true; Write-Fail \"make data prod=ProviderBase exited $LASTEXITCODE\" }\n");
            if (sequentialBatch) providerBaseBuiltInBatch = true;
        }
        s.append("        if (-not $failed) {\n");
        s.append("        make data prod=").append(provider).append("\n");
        s.append("        if ($LASTEXITCODE -ne 0) { $failed = $true; Write-Fail \"make data prod exited $LASTEXITCODE\" }\n");
        s.append("        else { Write-OK }\n");
        s.append("        }\n");
        s.append("    } catch { $failed = $true; Write-Fail $_.Exception.Message }\n");
        s.append("}\n\n");

        // ── Step 2/3 — make data _urls ────────────────────────────────────
        s.append("if (-not $failed) {\n");
        boolean ideEdition = projScript != null;
        String step2Cmd = ideEdition ? "make data _urls _" + edition
                : "make urls; if ($LASTEXITCODE -eq 0) { make _" + edition + " }";
        s.append("    Write-Step '2/3' '").append(step2Cmd.replace("'", "''")).append("'\n");
        s.append("    Write-Host '  Path: ").append(providerRelease).append("' -ForegroundColor DarkGray\n");
        s.append("    try {\n");
        s.append("        Set-Location '").append(providerRelease).append("' -ErrorAction Stop\n");
        s.append("        ").append(step2Cmd).append("\n");
        s.append("        if ($LASTEXITCODE -ne 0) { $failed = $true; Write-Fail \"").append(ideEdition ? "make data _urls" : "make _" + edition).append(" exited $LASTEXITCODE\" }\n");
        s.append("        else { Write-OK }\n");
        s.append("    } catch { $failed = $true; Write-Fail $_.Exception.Message }\n");
        s.append("}\n\n");

        // ── Step 3/3 — tcl project gen ────────────────────────────────────
        String tclScript = tclFor(edition);
        if (tclScript != null) {
        s.append("if (-not $failed) {\n");
        s.append("    Write-Step '3/3' 'tcl ").append(tclScript).append(" ").append(provider).append("'\n");
        s.append("    Write-Host '  Path: ").append(driversPath).append("' -ForegroundColor DarkGray\n");
        s.append("    try {\n");
        s.append("        Set-Location '").append(driversPath).append("' -ErrorAction Stop\n");
        s.append("        tcl ").append(tclScript).append(" ").append(provider).append("\n");
        s.append("        if ($LASTEXITCODE -ne 0) { $failed = $true; Write-Fail \"tcl exited $LASTEXITCODE\" }\n");
        s.append("        else { Write-OK }\n");
        s.append("    } catch { $failed = $true; Write-Fail $_.Exception.Message }\n");
        s.append("}\n\n");
        }

        // ── Step 4: Open IntelliJ project (optional) ─────────────────────
        if (openIntelliJ) {
            s.append("if (-not $failed) {\n");
            s.append("    Write-Step '4' 'Open IntelliJ project'\n");
            s.append("    $iprPath = '").append(iprPath).append("'\n");
            s.append("    Write-Host '  .ipr : ' -ForegroundColor DarkGray -NoNewline\n");
            s.append("    Write-Host $iprPath -ForegroundColor Gray\n");
            s.append("    if (Test-Path $iprPath) {\n");

            if (intellijPath.isEmpty()) {
                s.append("        Write-Warn 'intellij.path is not set in config.properties -- skipping auto-open'\n");
                s.append("        Write-Host '  Set intellij.path in config.properties to enable auto-open' -ForegroundColor DarkGray\n");
            } else {
                s.append("        $ideaExe = '").append(intellijPath).append("'\n");
                s.append("        if (Test-Path $ideaExe) {\n");
                s.append("            try {\n");
                s.append("                Start-Process $ideaExe -ArgumentList \"`\"$iprPath`\"\"\n");
                s.append("                Write-Host '  Opened project' -ForegroundColor DarkGray\n");
                s.append("                Write-OK\n");
                s.append("            } catch {\n");
                s.append("                Write-Warn \"IntelliJ launch failed: $($_.Exception.Message)\"\n");
                s.append("            }\n");
                s.append("        } else {\n");
                s.append("            Write-Warn \"IntelliJ not found at: $ideaExe\"\n");
                s.append("            Write-Host '  Update intellij.path in config.properties' -ForegroundColor DarkGray\n");
                s.append("        }\n");
            }

            s.append("    } else {\n");
            s.append("        Write-Warn \"Project file not found: $iprPath\"\n");
            s.append("        Write-Warn 'Make sure all 3 setup steps completed successfully'\n");
            s.append("    }\n");
            s.append("}\n\n");
        }


        // ── Final status ─────────────────────────────────────────────────
        s.append("Write-Host ''\n");
        s.append("Write-Host '═══════════════════════════════════════════════════' -ForegroundColor White\n");
        s.append("if ($failed) {\n");
        s.append("    Write-Host '  ✗ Setup FAILED — see above for details' -ForegroundColor Red\n");
        s.append("    $ec = 1\n");
        s.append("} else {\n");
        s.append("    Write-Host '  ✓ Setup completed successfully!' -ForegroundColor Green\n");
        s.append("    $ec = 0\n");
        s.append("}\n");
        s.append("Write-Host '═══════════════════════════════════════════════════' -ForegroundColor White\n");
        s.append("Write-Host ''\n");
        s.append("Read-Host 'Press Enter to close'\n");
        s.append("exit $ec\n");

        return s.toString();
    }

    // ──────────────────────────────────────────────────────────────────────
    // Helpers
    // ──────────────────────────────────────────────────────────────────────


    /** Convert forward slashes to Windows backslashes. */
    private static String toWin(String path) {
        return path.replace("/", "\\");
    }

    /**
     * Replaces the version segment in a path (e.g. "v25" → "v26").
     * Supports both "v25" and "25" patterns.
     */
    private static String applyVersion(String path, String version) {
        if (version == null || version.isBlank() || version.equalsIgnoreCase("v25")) return path;
        // Replace vNN or /NN/ style version tokens
        String num = version.replaceAll("[^0-9]", "");
        return path.replaceAll("(?i)v25", "v" + num)
                   .replaceAll("(?<=[/\\\\])25(?=[/\\\\]|$)", num);
    }


    private static DebugSetupResult fail(String name, String ed, String step, String msg) {
        return new DebugSetupResult(name, ed, false, step,
                CommandResult.fail(-1, "", msg));
    }
}
