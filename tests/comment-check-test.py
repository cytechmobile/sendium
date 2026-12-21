"""Run with Python 3 from any directory. Requires the same JDK as the checker."""

import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory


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
        subprocess.run(
            [str(bin_dir / "java"), "-cp", os.pathsep.join((directory, dependencies)),
             "gr.cytech.sendium.tools.CommentCheckInputTest"],
            cwd=root, check=True,
        )


if __name__ == "__main__":
    main()
