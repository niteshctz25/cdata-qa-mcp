package com.cdata.testfailure.providersetup;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;

/**
 * Loads configuration from {@code config.properties} in the project root.
 * Provides typed accessors for driver, test, and lib paths used during
 * provider setup command execution.
 */
public final class ConfigLoader {

    private static final String CONFIG_FILE = "config/config.properties";

    private final Properties properties;

    public ConfigLoader() {
        this.properties = new Properties();
        load();
    }

    // ── Loading ─────────────────────────────────────────────────────────────

    private void load() {
        Path configPath = Paths.get(CONFIG_FILE).toAbsolutePath();
        if (!Files.exists(configPath)) {
            throw new RuntimeException(
                    "Configuration file not found: " + configPath
                            + "\nPlease create config/config.properties in the project root. See config/config.properties.template.");
        }
        try (InputStream in = Files.newInputStream(configPath)) {
            properties.load(in);
        } catch (IOException e) {
            throw new RuntimeException("Failed to load " + CONFIG_FILE + ": " + e.getMessage(), e);
        }
        // All keys are now optional — no requireKey calls
    }

    // ── Accessors ───────────────────────────────────────────────────────────

    /** Path to the debug-setup-tool project root (legacy/optional). */
    public String getDebugSetupToolPath() {
        return get("debug.setup.tool.path");
    }

    /** Root of the drivers Git repository (git pull runs here). */
    public String getDriversPath() {
        String v = get("drivers.path");
        return v.isEmpty() ? "C:/Dev/v25/drivers" : v;
    }

    /** SVN-managed libs root (svn update runs here). */
    public String getLibsPath() {
        String v = get("libs.path");
        return v.isEmpty() ? "C:/libs" : v;
    }

    /** SVN-managed tests root (svn update runs here). */
    public String getTestsPath() {
        String v = get("tests.path");
        return v.isEmpty() ? "C:/Dev/Tests/v25" : v;
    }

    /**
     * Optional absolute path to svn.exe (for environments where svn is not in PATH).
     * Example: C:/Program Files/TortoiseSVN/bin/svn.exe
     */
    public String getSvnExecutablePath() {
        return get("svn.executable.path");
    }

    /**
     * Default markdown template path used to generate provider-specific runtime guides.
     */
    public String getIssueFixTemplatePath() {
        String v = get("issue.fix.template.path");
        return v.isEmpty() ? "default-test-template.md" : v;
    }

    /**
     * Output directory where runtime markdown guides are generated.
     */
    public String getIssueFixRuntimeOutputDir() {
        String v = get("issue.fix.runtime.output.dir");
        return v.isEmpty() ? "runtime-guides" : v;
    }

    /** IntelliJ run configuration name to trigger automatic test run. */
    public String getIssueFixRunConfigName() {
        String v = get("issue.fix.run.config.name");
        return v.isEmpty() ? "Tests in 'tests'" : v;
    }

    /**
     * Optional markdown guide path opened with the debug project.
     * Defaults to AGENTS.md in project root when empty.
     */
    public String getIssueFixMdPath() {
        return get("issue.fix.md.path");
    }

    /**
     * Full path to {@code idea64.exe} for auto-opening the generated IntelliJ project.
     * <p>Uses the configured {@code intellij.path} when it points at an existing file;
     * otherwise auto-discovers idea64.exe (the install folder embeds an IDE version that
     * changes on every update). Returns empty string only when nothing is found — callers
     * must skip the IntelliJ step when empty.
     */
    public String getIntelliJPath() {
        String configured = get("intellij.path");
        if (!configured.isEmpty() && Files.exists(Paths.get(configured))) {
            return configured;
        }
        String discovered = discoverIdea64();
        return discovered != null ? discovered : configured;
    }

    /**
     * Searches known JetBrains install locations for the newest {@code idea64.exe}.
     * Covers standalone (Program Files, Community or Ultimate) and Toolbox (per-user)
     * installs. Returns {@code null} if none is found.
     */
    private static String discoverIdea64() {
        java.util.List<Path> roots = new java.util.ArrayList<>();
        String pf   = System.getenv("ProgramFiles");
        String pf86 = System.getenv("ProgramFiles(x86)");
        String local = System.getenv("LOCALAPPDATA");
        if (pf   != null) roots.add(Paths.get(pf,   "JetBrains"));
        if (pf86 != null) roots.add(Paths.get(pf86, "JetBrains"));
        if (local != null) {
            roots.add(Paths.get(local, "JetBrains", "Toolbox", "apps"));
            roots.add(Paths.get(local, "Programs"));
        }

        Path best = null;
        long bestTime = Long.MIN_VALUE;
        for (Path root : roots) {
            if (!Files.isDirectory(root)) continue;
            try (java.util.stream.Stream<Path> walk = Files.walk(root, 6)) {
                for (Path p : (Iterable<Path>) walk::iterator) {
                    if (p.getFileName() != null
                            && p.getFileName().toString().equalsIgnoreCase("idea64.exe")
                            && p.getParent() != null
                            && p.getParent().getFileName().toString().equalsIgnoreCase("bin")
                            && Files.isRegularFile(p)) {
                        long t = Files.getLastModifiedTime(p).toMillis();
                        if (t > bestTime) { bestTime = t; best = p; }
                    }
                }
            } catch (IOException ignored) {}
        }
        return best != null ? best.toString() : null;
    }

    /** Generic property access with empty-string default. */
    public String get(String key) {
        return properties.getProperty(key, "").trim();
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    @SuppressWarnings("unused")
    private void requireKey(String key) {
        String value = properties.getProperty(key, "").trim();
        if (value.isEmpty()) {
            throw new RuntimeException(
                    "Required configuration key '" + key + "' is missing or empty in " + CONFIG_FILE);
        }
    }
}
