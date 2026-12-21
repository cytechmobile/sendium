package gr.cytech.sendium.tools;

import java.io.IOException;
import java.util.List;

public final class CommentCheckInputTest {

    public static void main(String[] args) throws IOException {
        expectEqual(List.of(), CommentCheck.parseChanges(""));
        expectEqual(List.of(
                new CommentCheck.Change("M", "old file.java", "old file.java"),
                new CommentCheck.Change("R075", "before.java", "after.java"),
                new CommentCheck.Change("A", "new.java", "new.java")),
                CommentCheck.parseChanges("M\0old file.java\0R075\0before.java\0after.java\0A\0new.java\0"));
        expectFailure("missing final NUL", () -> CommentCheck.parseChanges("M\0file.java"));
        expectFailure("missing its path", () -> CommentCheck.parseChanges("M\0"));
        expectFailure("missing its path", () -> CommentCheck.parseChanges("A\0\0"));
        expectFailure("before.java is missing its destination path",
                () -> CommentCheck.parseChanges("R075\0before.java\0"));
        expectFailure("Unexpected Git name-status code", () -> CommentCheck.parseChanges("C075\0from.java\0to.java\0"));

        expectEqual(List.of(new CommentCheck.Hunk(new CommentCheck.Range(2, 1), new CommentCheck.Range(4, 0))),
                CommentCheck.parseHunks("Fixture.java", "@@ -2 +4,0 @@\n-old comment\n"));
        expectFailure("out of range for Fixture.java",
                () -> CommentCheck.parseHunks("Fixture.java", "@@ -1 +2147483648 @@"));
        expectFailure("out of range for Fixture.java",
                () -> CommentCheck.parseHunks("Fixture.java", "@@ -1,2147483648 +1 @@"));
        System.out.println("Comment check input tests passed.");
    }

    private static void expectEqual(Object expected, Object actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError("Expected " + expected + ", got " + actual);
        }
    }

    private static void expectFailure(String diagnostic, CheckedAction action) {
        try {
            action.run();
            throw new AssertionError("Expected an IOException containing: " + diagnostic);
        } catch (IOException exception) {
            if (!exception.getMessage().contains(diagnostic)) {
                throw new AssertionError("Expected diagnostic: " + diagnostic, exception);
            }
        }
    }

    @FunctionalInterface
    private interface CheckedAction {
        void run() throws IOException;
    }
}
