"""Run with Python 3 from any directory. Requires Git and the same JDK as the checker."""

import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory


def test_staged_comments(directory, java, classpath):
    repo = Path(directory) / "repository"
    repo.mkdir()
    git = ["git", "-c", f"core.hooksPath={repo / 'no-hooks'}"]
    subprocess.run([*git, "init", "--quiet"], cwd=repo, check=True)
    source = repo / "sendium-core" / "Fixture.java"
    source.parent.mkdir()
    baseline = "/** Legacy class documentation. */\nclass Fixture {\n    int value = 1;\n}\n"
    source.write_text(baseline, encoding="utf-8", newline="\n")
    subprocess.run([*git, "add", "--", "."], cwd=repo, check=True)
    subprocess.run(
        [*git, "-c", "user.name=Comment Check Test", "-c", "user.email=comment-check@example.test",
         "commit", "--quiet", "--no-gpg-sign", "-m", "Add fixture"],
        cwd=repo, check=True,
    )

    def check(content, diagnostic=None):
        source.write_text(content, encoding="utf-8", newline="\n")
        subprocess.run([*git, "add", "--", "."], cwd=repo, check=True)
        result = subprocess.run(
            [str(java), "-cp", classpath, "gr.cytech.sendium.tools.CommentCheck"],
            cwd=repo, capture_output=True, text=True,
        )
        if diagnostic is None:
            assert result.returncode == 0, result.stderr
        else:
            assert result.returncode != 0 and diagnostic in result.stderr, result.stderr

    javadoc_error = "Remove this Javadoc-style comment"
    check(baseline.replace("value = 1", "value = 2"))
    check(baseline.removeprefix("/** Legacy class documentation. */\n"))
    check(baseline.replace("Legacy class documentation.", "Rewritten class documentation."), javadoc_error)

    for comment in ("/** New field documentation. */", "/// New field documentation.",
                    "/** WHY: Required by an old caller. */", "/// WHY: Required by an old caller."):
        check(baseline.replace("    int value", f"    {comment}\n    int value"), javadoc_error)
    check(baseline.replace("value = 1;", "value = 1; /// Trailing documentation."), javadoc_error)
    check(baseline.replace("    int value", "    // WHY: An old caller relies on this default.\n    int value"))
    check(baseline.replace("    int value", "    // Redundant comment.\n    int value"), "Remove this comment or add WHY:")
    check("// SPDX-License-Identifier: Apache-2.0\n" +
          baseline.replace("    int value", "    // CHECKSTYLE:OFF\n    int value"))


def main():
    root = Path(__file__).resolve().parents[1]
    wrapper = root / ("mvnw.cmd" if os.name == "nt" else "mvnw")
    checker = root / "tools/comment-check/src/main/java/gr/cytech/sendium/tools/CommentCheck.java"
    test = root / "tests/CommentCheckInputTest.java"
    java_home = os.environ.get("JAVA_HOME")
    bin_dir = Path(java_home) / "bin" if java_home else Path()

    with TemporaryDirectory(prefix="sendium-comment-check-test-") as directory:
        classpath_file = Path(directory) / "classpath"
        subprocess.run(
            [str(wrapper), "-q", "-N", "-Plocal-comment-check", "dependency:build-classpath",
             f"-Dmdep.outputFile={classpath_file}"],
            cwd=root, check=True,
        )
        dependencies = classpath_file.read_text(encoding="utf-8").strip()
        subprocess.run(
            [str(bin_dir / "javac"), "-cp", dependencies, "-d", directory, str(checker), str(test)],
            cwd=root, check=True,
        )
        java = bin_dir / "java"
        classpath = os.pathsep.join((directory, dependencies))
        subprocess.run([str(java), "-cp", classpath, "gr.cytech.sendium.tools.CommentCheckInputTest"], cwd=root, check=True)
        test_staged_comments(directory, java, classpath)
        print("Staged comment policy tests passed.")


if __name__ == "__main__":
    main()
