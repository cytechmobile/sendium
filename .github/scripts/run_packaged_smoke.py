import os
from pathlib import Path
import subprocess
import sys


if __name__ == "__main__":
    java = Path(os.environ["JAVA_HOME"]) / "bin" / ("java.exe" if os.name == "nt" else "java")
    command = [str(java), "-classpath", sys.argv[1], "utils.NativeE2eSmoke"]
    selected_backend = os.environ.get("SENDIUM_E2E_ACCEPTED_STORAGE")
    backends = (selected_backend,) if selected_backend else ("memory", "file", "postgresql")
    for backend in backends:
        result = subprocess.run(command, env={**os.environ, "SENDIUM_E2E_ACCEPTED_STORAGE": backend})
        if result.returncode:
            sys.exit(result.returncode if result.returncode > 0 else 128 - result.returncode)
