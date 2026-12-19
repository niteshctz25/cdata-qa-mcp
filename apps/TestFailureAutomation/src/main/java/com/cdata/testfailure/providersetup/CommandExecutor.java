package com.cdata.testfailure.providersetup;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Executes shell commands sequentially in a specified working directory,
 * captures stdout/stderr, and reports success or failure.
 * <p>
 * Each command blocks until completion — no parallel execution.
 */
public final class CommandExecutor {

    /** Maximum time (minutes) to wait for a single command to finish. */
    private static final int TIMEOUT_MINUTES = 15;

    /**
     * Result of a single command execution.
     */
    public record CommandResult(
            int exitCode,
            String output,
            String error,
            boolean success
    ) {
        public static CommandResult ok(String output) {
            return new CommandResult(0, output, "", true);
        }

        public static CommandResult fail(int exitCode, String output, String error) {
            return new CommandResult(exitCode, output, error, false);
        }
    }


    /**
     * Runs a command specified as a full argument array (e.g. for PowerShell invocation).
     *
     * @param command          the command array (e.g. {@code {"powershell.exe", "-File", "script.ps1", ...}})
     * @param workingDirectory the directory to execute from
     * @return a {@link CommandResult} with captured output
     */
    public CommandResult execute(String[] command, File workingDirectory) {
        String displayCmd = String.join(" ", command);
        System.out.println("  ▸ Directory : " + workingDirectory.getAbsolutePath());
        System.out.println("  ▸ Command   : " + displayCmd);

        if (!workingDirectory.isDirectory()) {
            String msg = "Working directory does not exist: " + workingDirectory.getAbsolutePath();
            System.out.println("  ✗ " + msg);
            return CommandResult.fail(-1, "", msg);
        }

        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(workingDirectory);
            pb.redirectErrorStream(false);

            Process process = pb.start();

            // Read stdout
            String stdout;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line).append(System.lineSeparator());
                    System.out.println("    " + line);
                }
                stdout = sb.toString().trim();
            }

            // Read stderr
            String stderr;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line).append(System.lineSeparator());
                    if (!line.isBlank()) {
                        System.out.println("    [err] " + line);
                    }
                }
                stderr = sb.toString().trim();
            }

            boolean finished = process.waitFor(TIMEOUT_MINUTES, TimeUnit.MINUTES);
            if (!finished) {
                process.destroyForcibly();
                String msg = "Command timed out after " + TIMEOUT_MINUTES + " minutes.";
                System.out.println("  ✗ " + msg);
                return CommandResult.fail(-1, stdout, msg);
            }

            int exitCode = process.exitValue();
            if (exitCode == 0) {
                System.out.println("  ✓ Completed (exit 0)");
                return CommandResult.ok(stdout);
            } else {
                System.out.println("  ✗ Failed (exit " + exitCode + ")");
                return CommandResult.fail(exitCode, stdout, stderr);
            }

        } catch (Exception e) {
            String msg = "Exception running command: " + e.getMessage();
            System.out.println("  ✗ " + msg);
            return CommandResult.fail(-1, "", msg);
        }
    }
}

