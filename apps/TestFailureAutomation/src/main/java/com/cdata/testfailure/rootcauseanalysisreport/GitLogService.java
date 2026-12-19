package com.cdata.testfailure.rootcauseanalysisreport;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;

/**
 * Executes {@code git log} in the drivers repository to retrieve commit subjects
 * and changed file paths for commits containing "Merged PR" between the given date range.
 * <p>
 * <b>Phase-3 only — no dependency on Phase-1 or Phase-2 classes.</b>
 */
public final class GitLogService {

    /**
     * Format: {@code <hash>|||<author-date>|||<committer-date>|||<author-name>|||<subject>}
     */
    static final String SEP = "|||";

    private GitLogService() {}

    /**
     * A raw commit block: the header line (format string) + list of changed file paths.
     */
    public record RawCommitBlock(String headerLine, List<String> changedFiles) {}

    /**
     * Returns raw git-log blocks for all "Merged PR" commits between {@code since} and {@code until}.
     * Each block contains the header line and changed file paths extracted via {@code --name-only}.
     *
     * @param driversPath absolute path to the drivers git repository root
     * @param since       start date inclusive, {@code yyyy-MM-dd}
     * @param until       end date inclusive, {@code yyyy-MM-dd}
     * @return list of commit blocks; empty list on error or no matches
     */
    public static List<RawCommitBlock> fetchMergedPRCommitBlocks(String driversPath,
                                                                  String since,
                                                                  String until) {
        List<RawCommitBlock> blocks = new ArrayList<>();
        String untilExclusive = addOneDay(until);

        String[] cmd = {
                "git", "log",
                "--all",
                "--since=" + since,
                "--until=" + untilExclusive,
                "--grep=Merged PR",
                "-m",                                // show files changed in merge commits
                "--first-parent",                    // diff against first parent only (avoids duplicate files)
                "--format=%H" + SEP + "%ai" + SEP + "%ci" + SEP + "%an" + SEP + "%s",
                "--name-only",
                "--"
        };

        try {
            Process process = new ProcessBuilder(cmd)
                    .directory(new File(driversPath))
                    .redirectErrorStream(false)
                    .start();

            List<String> allLines = new ArrayList<>();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    allLines.add(line);
                }
            }

            // Collect stderr for diagnostics
            StringBuilder err = new StringBuilder();
            try (BufferedReader errReader = new BufferedReader(
                    new InputStreamReader(process.getErrorStream()))) {
                String line;
                while ((line = errReader.readLine()) != null) {
                    err.append(line).append("\n");
                }
            }

            int exitCode = process.waitFor();
            if (exitCode != 0 && allLines.isEmpty()) {
                System.err.println("[GitLogService] git log exited with code " + exitCode);
                if (!err.isEmpty()) {
                    System.err.println("[GitLogService] stderr: " + err);
                }
            }

            // Parse blocks: header line (contains |||) followed by file lines until next blank/header
            blocks = parseBlocks(allLines);

        } catch (Exception e) {
            System.err.println("[GitLogService] Failed to run git log: " + e.getMessage());
            System.err.println("[GitLogService] Ensure git is on PATH and driversPath is valid: " + driversPath);
        }

        return blocks;
    }

    /**
     * Legacy method — returns just header lines (no changed files).
     */
    public static List<String> fetchMergedPRCommits(String driversPath, String since, String until) {
        List<RawCommitBlock> blocks = fetchMergedPRCommitBlocks(driversPath, since, until);
        List<String> lines = new ArrayList<>(blocks.size());
        for (RawCommitBlock b : blocks) {
            lines.add(b.headerLine());
        }
        return lines;
    }

    /**
     * Parses raw output lines from {@code git log --name-only} into commit blocks.
     * A header line contains {@code |||} (our separator). Lines after a header
     * until the next blank line or next header are changed file paths.
     */
    static List<RawCommitBlock> parseBlocks(List<String> allLines) {
        List<RawCommitBlock> blocks = new ArrayList<>();
        // Use LinkedHashMap to deduplicate by hash (merge of files across multiple diff passes)
        java.util.Map<String, List<String>> hashToFiles = new java.util.LinkedHashMap<>();
        java.util.Map<String, String> hashToHeader = new java.util.LinkedHashMap<>();

        String currentHash = null;
        String currentHeader = null;

        for (String line : allLines) {
            if (line.contains(SEP)) {
                // Header line — extract hash (first token before first |||)
                String hash = line.split("\\|\\|\\|")[0].trim();
                currentHash = hash;
                currentHeader = line;
                // Only store header if not seen yet (first occurrence wins)
                hashToHeader.putIfAbsent(hash, currentHeader);
                hashToFiles.computeIfAbsent(hash, k -> new ArrayList<>());
            } else if (!line.isBlank() && currentHash != null) {
                // File path line — accumulate (deduplication of files per hash)
                List<String> fileList = hashToFiles.get(currentHash);
                String trimmed = line.trim();
                if (!fileList.contains(trimmed)) {
                    fileList.add(trimmed);
                }
            }
        }

        // Build final blocks in insertion order
        for (String hash : hashToHeader.keySet()) {
            blocks.add(new RawCommitBlock(hashToHeader.get(hash), List.copyOf(hashToFiles.get(hash))));
        }

        return blocks;
    }

    /**
     * Fetches changed file paths for a set of commit hashes using {@code git diff-tree}.
     * Used as a fallback for merge commits where {@code git log --name-only} returned no files.
     *
     * @return map of commitHash → list of changed file paths
     */
    public static java.util.Map<String, List<String>> fetchFilesForCommits(
            String driversPath, List<String> hashes) {
        java.util.Map<String, List<String>> result = new java.util.LinkedHashMap<>();
        if (hashes == null || hashes.isEmpty()) return result;

        for (String hash : hashes) {
            // git diff-tree -r --name-only --no-commit-id -m --first-parent <hash>
            // Shows files changed in a merge commit relative to its first parent
            String[] cmd = {
                    "git", "diff-tree",
                    "-r",
                    "--name-only",
                    "--no-commit-id",
                    "-m",
                    "--first-parent",
                    hash
            };
            try {
                Process p = new ProcessBuilder(cmd)
                        .directory(new File(driversPath))
                        .redirectErrorStream(true)
                        .start();
                List<String> files = new ArrayList<>();
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        String trimmed = line.trim();
                        if (!trimmed.isEmpty() && !files.contains(trimmed)) {
                            files.add(trimmed);
                        }
                    }
                }
                p.waitFor();
                result.put(hash, files);
            } catch (Exception e) {
                System.err.println("[GitLogService] diff-tree failed for " + hash + ": " + e.getMessage());
                result.put(hash, List.of());
            }
        }
        System.out.println("[GitLogService] diff-tree fallback resolved files for "
                + result.values().stream().filter(f -> !f.isEmpty()).count() + "/" + hashes.size() + " commits");
        return result;
    }

    /**
     * Fetches commit bodies (PR descriptions) for a list of commit hashes in ONE git call.
     * Uses a unique record separator to handle multi-line bodies.
     *
     * @return map of commitHash → body text
     */
    public static java.util.Map<String, String> fetchCommitBodies(String driversPath, List<String> hashes) {
        java.util.Map<String, String> bodies = new java.util.LinkedHashMap<>();
        if (hashes == null || hashes.isEmpty()) return bodies;

        // Use a unique marker to separate records since %B can contain newlines
        String recordSep = "<<COMMIT_RECORD_SEP>>";

        // Build command: git log --no-walk --stdin --format="<sep><hash>|||<body>"
        String[] cmd = {
                "git", "log", "--no-walk", "--stdin",
                "--format=" + recordSep + "%H" + SEP + "%B"
        };

        try {
            ProcessBuilder pb = new ProcessBuilder(cmd)
                    .directory(new File(driversPath))
                    .redirectErrorStream(false);
            Process process = pb.start();

            // Write hashes to stdin
            try (var writer = process.getOutputStream()) {
                for (String hash : hashes) {
                    writer.write((hash + "\n").getBytes());
                }
                writer.flush();
            }

            // Read all output
            StringBuilder output = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    output.append(line).append("\n");
                }
            }

            process.waitFor();

            // Parse: split by recordSep, each record is "hash|||body..."
            String[] records = output.toString().split(java.util.regex.Pattern.quote(recordSep));
            for (String record : records) {
                if (record.isBlank()) continue;
                int sepIdx = record.indexOf(SEP);
                if (sepIdx < 0) continue;
                String hash = record.substring(0, sepIdx).trim();
                String body = record.substring(sepIdx + SEP.length()).trim();
                // Clean up: remove trailing whitespace, limit length
                if (body.length() > 2000) body = body.substring(0, 2000) + "...";
                if (!hash.isEmpty()) {
                    bodies.put(hash, body);
                }
            }

        } catch (Exception e) {
            System.err.println("[GitLogService] Failed to fetch commit bodies: " + e.getMessage());
        }

        System.out.println("[GitLogService] Fetched " + bodies.size() + " commit bodies out of " + hashes.size() + " hashes");
        return bodies;
    }

    /**
     * Adds one calendar day to a {@code yyyy-MM-dd} date string.
     */
    private static String addOneDay(String date) {
        try {
            java.time.LocalDate d = java.time.LocalDate.parse(date);
            return d.plusDays(1).toString();
        } catch (Exception e) {
            return date;
        }
    }
}
