package gr.cytech.sendium.tools;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.puppycrawl.tools.checkstyle.JavaParser;
import com.puppycrawl.tools.checkstyle.api.DetailAST;
import com.puppycrawl.tools.checkstyle.api.FileText;
import com.puppycrawl.tools.checkstyle.api.TokenTypes;
import com.puppycrawl.tools.checkstyle.utils.JavadocUtil;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class CommentCheck {

    private static final Pattern HUNK = Pattern.compile("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@");
    private static final Pattern TOOL_DIRECTIVE = Pattern.compile("CHECKSTYLE:(?:OFF|ON)|@formatter:(?:off|on)"
            + "|noinspection\\s+[\\w, ]+");
    private static final Pattern LICENSE = Pattern.compile("SPDX-License-Identifier:\\s+[\\w.()+ -]+");

    private CommentCheck() {
    }

    public static void main(String[] args) throws Exception {
        String baseline = git("rev-parse", "HEAD").strip();
        String staged = git("write-tree").strip();
        String statusOutput = git("diff", "--name-status", "-z", "--find-renames", "--diff-filter=AMR",
                baseline, staged, "--");
        int failures = 0;
        for (Change change : parseChanges(statusOutput)) {
            if (isJavaSource(change.newPath()) && !change.status().equals("R100")) {
                failures += checkFile(baseline, staged, change.oldPath(), change.newPath(), change.status().equals("A"));
            }
        }
        if (failures > 0) {
            throw new IllegalStateException("Fix the staged Java comments and stage the corrections.");
        }
    }

    static List<Change> parseChanges(String output) throws IOException {
        List<Change> changes = new ArrayList<>();
        if (output.isEmpty()) {
            return changes;
        }
        if (!output.endsWith("\u0000")) {
            throw new IOException("Incomplete Git name-status output: missing final NUL separator.");
        }
        String[] fields = output.substring(0, output.length() - 1).split("\u0000", -1);
        for (int i = 0; i < fields.length;) {
            String status = fields[i++];
            boolean rename = status.matches("R[0-9]{1,3}");
            if (!rename && !status.matches("[AM]")) {
                throw new IOException("Unexpected Git name-status code: " + status);
            }
            if (i >= fields.length || fields[i].isEmpty()) {
                throw new IOException("Git name-status record " + status + " is missing its path.");
            }
            String oldPath = fields[i++];
            String newPath = oldPath;
            if (rename) {
                if (i >= fields.length || fields[i].isEmpty()) {
                    throw new IOException("Git rename record for " + oldPath + " is missing its destination path.");
                }
                newPath = fields[i++];
            }
            changes.add(new Change(status, oldPath, newPath));
        }
        return changes;
    }

    private static boolean isJavaSource(String path) {
        return path.endsWith(".java") && (path.startsWith("sendium-core/") || path.startsWith("sendium-app/"));
    }

    private static int checkFile(String baseline, String staged, String oldPath, String newPath, boolean added)
            throws Exception {
        String patch = git("--literal-pathspecs", "diff", "--no-color", "--no-ext-diff", "--no-textconv",
                "--text", "--unified=0", "--diff-algorithm=myers", "--no-indent-heuristic", "--find-renames",
                baseline, staged, "--", oldPath, newPath);
        List<Hunk> hunks = parseHunks(newPath, patch);
        if (hunks.isEmpty()) {
            return 0;
        }

        List<Comment> stagedComments = comments(newPath, git("show", staged + ":" + newPath));
        List<Comment> invalid = stagedComments.stream()
                .filter(comment -> comment.javadocStyle() || (!hasReason(comment.text()) && !isException(newPath, comment)))
                .filter(comment -> hunks.stream().anyMatch(hunk -> hunk.after().touches(comment)))
                .toList();
        if (invalid.isEmpty()) {
            return 0;
        }

        List<Comment> previous = added ? List.of() : comments(oldPath, git("show", baseline + ":" + oldPath));
        Set<Comment> matched = new HashSet<>();
        int failures = 0;
        for (Comment comment : invalid) {
            Comment same = previous.stream()
                    .filter(candidate -> !matched.contains(candidate) && candidate.text().equals(comment.text()))
                    .filter(candidate -> candidate.javadocStyle() == comment.javadocStyle())
                    .filter(candidate -> hunks.stream()
                            .anyMatch(hunk -> hunk.before().touches(candidate) && hunk.after().touches(comment)))
                    .findFirst().orElse(null);
            if (same != null) {
                matched.add(same);
            } else {
                String diagnostic = comment.javadocStyle()
                        ? "Remove this Javadoc-style comment or use // WHY: followed by a concrete explanation."
                        : "Remove this comment or add WHY: followed by a concrete explanation.";
                System.err.printf("%s:%d: %s%n", newPath, comment.start(), diagnostic);
                failures++;
            }
        }
        return failures;
    }

    static List<Hunk> parseHunks(String path, String patch) throws IOException {
        List<Hunk> hunks = new ArrayList<>();
        for (String line : patch.lines().toList()) {
            Matcher matcher = HUNK.matcher(line);
            if (matcher.find()) {
                hunks.add(new Hunk(range(path, matcher, 1), range(path, matcher, 3)));
            }
        }
        return hunks;
    }

    private static Range range(String path, Matcher matcher, int firstGroup) throws IOException {
        try {
            String count = matcher.group(firstGroup + 1);
            return new Range(Integer.parseInt(matcher.group(firstGroup)), count == null ? 1 : Integer.parseInt(count));
        } catch (NumberFormatException exception) {
            throw new IOException("Git diff hunk line number or count is out of range for " + path
                    + ": " + matcher.group(), exception);
        }
    }

    private static List<Comment> comments(String path, String source) throws Exception {
        List<Comment> result = new ArrayList<>();
        List<String> lines = source.lines().toList();
        FileText file = new FileText(new File(path), lines);
        DetailAST node = JavaParser.parseFileText(file, JavaParser.Options.WITH_COMMENTS);
        while (node != null) {
            boolean block = node.getType() == TokenTypes.BLOCK_COMMENT_BEGIN;
            boolean line = node.getType() == TokenTypes.SINGLE_LINE_COMMENT;
            if (line || block) {
                int start = node.getLineNo();
                int end = block ? node.getLastChild().getLineNo() : start;
                String text = node.getFirstChild().getText().strip();
                boolean javadocStyle = line ? lines.get(start - 1).startsWith("///", node.getColumnNo())
                        : JavadocUtil.isJavadocComment(node);
                result.add(new Comment(start, end, text, javadocStyle));
            }
            if (node.getFirstChild() != null) {
                node = node.getFirstChild();
            } else {
                while (node != null && node.getNextSibling() == null) {
                    node = node.getParent();
                }
                node = node == null ? null : node.getNextSibling();
            }
        }
        return result;
    }

    private static boolean hasReason(String text) {
        String prose = text.replaceAll("(?m)^\\h*\\*\\h?", "").strip();
        return prose.startsWith("WHY:") && !prose.substring("WHY:".length()).isBlank();
    }

    private static boolean isException(String path, Comment comment) {
        String text = comment.text();
        return TOOL_DIRECTIVE.matcher(text).matches()
                || (comment.start() == 1 && LICENSE.matcher(text).matches())
                || (path.equals("sendium-core/src/main/java/gr/cytech/sendium/core/smpp/util/VFGRCharset.java")
                    && text.startsWith("* #%L\n") && text.contains("* Licensed under the Apache License, Version 2.0")
                    && text.endsWith("* #L%"));
    }

    private static String git(String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        String output = new String(process.getInputStream().readAllBytes(), UTF_8);
        if (process.waitFor() != 0) {
            throw new IOException("Git command failed: " + String.join(" ", command));
        }
        return output;
    }

    private record Comment(int start, int end, String text, boolean javadocStyle) {
    }

    record Change(String status, String oldPath, String newPath) {
    }

    record Range(int start, int count) {
        boolean touches(Comment comment) {
            return count == 0 ? comment.start() <= start && start < comment.end()
                    : comment.start() < (long) start + count && start <= comment.end();
        }
    }

    record Hunk(Range before, Range after) {
    }
}
