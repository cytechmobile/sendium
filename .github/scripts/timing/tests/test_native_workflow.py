"""Native timing hooks preserve the original execution and security boundary."""

import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import textwrap
import unittest

ROOT = Path(__file__).resolve().parents[4]
WORKFLOW = ROOT / ".github/workflows/native_e2e.yml"


def step(name):
    match = re.search(r"(?ms)^      - name: " + re.escape(name) + r"\n(.*?)(?=^      - |\Z)",
                      WORKFLOW.read_text(encoding="utf-8"))
    if not match:
        raise AssertionError(f"Missing step: {name}")
    return match.group(1)


def script(name):
    return textwrap.dedent(step(name).split("run: |\n", 1)[1])


class NativeWorkflowTests(unittest.TestCase):
    def test_native_build_and_scenario_categories(self):
        self.assertIn("id: native_build", step("Build native application"))
        self.assertIn("id: native_image", step("Build native Docker image"))
        build = step("Publish native build timings")
        self.assertIn("steps.native_build.outputs.elapsed-seconds", build)
        self.assertIn("steps.native_image.outputs.elapsed-seconds", build)
        self.assertIn("Native package elapsed", build)
        self.assertIn("Docker image packaging", build)
        self.assertIn("not isolated compiler time", build)
        scenarios = step("Publish native scenario timings")
        self.assertIn("scenario_reports.py", scenarios)
        for backend in ("postgresql", "file", "memory", "disabled"):
            self.assertIn(f"--expected-backend {backend}", scenarios)
        smoke = step("Run native E2E smoke tests")
        self.assertIn("SENDIUM_E2E_TIMING_RUNTIME: native", smoke)
        self.assertIn("SENDIUM_E2E_TIMING_FILE:", smoke)
        for name in ("Publish native build timings", "Publish native scenario timings", "Upload native timing artifacts"):
            self.assertIn("if: always()", step(name))
            self.assertIn("continue-on-error: true", step(name))
        self.assertIn("retention-days: 30", step("Upload native timing artifacts"))
        renderer = (ROOT / ".github/scripts/timing/scenario_reports.py").read_text()
        self.assertIn("## Packaged scenario timings", renderer)
        self.assertNotIn("## Packaged JVM scenario timings", renderer)

    def test_native_policy_and_permissions_unchanged(self):
        workflow = WORKFLOW.read_text()
        self.assertIn("permissions:\n  contents: read", workflow)
        self.assertNotIn("contents: write", workflow)
        self.assertNotIn("pull_request_target", workflow)
        self.assertNotIn("workflow_run:", workflow)
        self.assertIn("timeout-minutes: 60", workflow)
        self.assertIn("cancel-in-progress: true", workflow)
        self.assertIn("startsWith(github.head_ref, 'release-please--')", workflow)
        self.assertIn("./mvnw -B package -pl sendium-app -am -Pnative -DskipTests -Dmaven.test.skip=true",
                      step("Build native application"))
        smoke = step("Run native E2E smoke tests")
        self.assertIn("for backend in memory disabled; do", smoke)
        self.assertIn("SENDIUM_E2E_DLR_BACKEND='file'", smoke)
        self.assertEqual(smoke.count("-Dexec.args=-classpath %classpath utils.NativeE2eSmoke"), 3)
        self.assertNotIn("max-parallel", workflow)

    def test_build_reports_stay_with_the_shared_image_producer(self):
        workflow = WORKFLOW.read_text()
        producer = workflow.split("  build-native:\n", 1)[1].split("\n  native-e2e:\n", 1)[0]
        consumer = workflow.split("  native-e2e:\n", 1)[1].split("\n  durable-storage-native:\n", 1)[0]
        self.assertIn("Publish native build timings", producer)
        self.assertIn("Upload native build timing artifacts", producer)
        self.assertIn("name: timing-native-build-", producer)
        self.assertIn("retention-days: 30", step("Upload native build timing artifacts"))
        self.assertNotIn("steps.native_build.", consumer)
        self.assertNotIn("steps.native_image.", consumer)
        self.assertIn("Publish native scenario timings", consumer)
        durable = workflow.split("  durable-storage-native:\n", 1)[1]
        self.assertIn("needs: build-native", durable)
        self.assertIn("org.codehaus.mojo:exec-maven-plugin:3.5.1:exec", durable)
        self.assertIn('"-Dexec.executable=$JAVA_HOME/bin/java"', durable)
        self.assertNotIn(":3.5.1:java", durable)

    @unittest.skipUnless(os.name == "posix", "Execute Actions bash on POSIX")
    def test_native_exit_status_survives_timing_write_failure(self):
        for name, command in (("Build native application", "mvnw"), ("Build native Docker image", "docker")):
            with self.subTest(step=name), tempfile.TemporaryDirectory() as work:
                root = Path(work)
                executable = root / command
                executable.write_text("#!/bin/sh\nexit 37\n")
                executable.chmod(0o755)
                result = subprocess.run(["bash", "-e", "-c", script(name)], cwd=root,
                                        env={**os.environ, "PATH": str(root) + ":" + os.environ["PATH"],
                                             "GITHUB_OUTPUT": str(root)},
                                        capture_output=True, text=True)
                self.assertEqual(result.returncode, 37, result.stdout + result.stderr)
                self.assertIn("::warning::", result.stdout)

    @unittest.skipUnless(os.name == "posix", "Execute Actions bash on POSIX")
    def test_native_build_report_separates_categories_and_marks_missing_data(self):
        for seconds in ("120", ""):
            with self.subTest(seconds=seconds), tempfile.TemporaryDirectory() as work:
                result = subprocess.run(["bash", "-e", "-c", script("Publish native build timings")], cwd=ROOT,
                                        env={**os.environ, "RUNNER_TEMP": work,
                                             "GITHUB_STEP_SUMMARY": str(Path(work) / "summary.md"),
                                             "TIMING_NATIVE_SECONDS": seconds, "TIMING_NATIVE_OUTCOME": "success",
                                             "TIMING_IMAGE_SECONDS": "3", "TIMING_IMAGE_OUTCOME": "success",
                                             "PYTHONDONTWRITEBYTECODE": "1"},
                                        capture_output=True, text=True)
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                data = json.loads((Path(work) / "native-timing/native-build.json").read_text())
                self.assertEqual(data["steps"][0]["elapsed_seconds"], 120 if seconds else None)
                self.assertEqual(data["steps"][1]["elapsed_seconds"], 3)
                self.assertEqual(bool(data["issues"]), not bool(seconds))
                self.assertIn("partial", (Path(work) / "summary.md").read_text())


if __name__ == "__main__":
    unittest.main()
