"""Guard reporting integration without adding a YAML dependency to CI."""

import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import tempfile
import textwrap
import unittest

ROOT = Path(__file__).resolve().parents[4]
WORKFLOW = ROOT / ".github/workflows/run_tests.yml"


def step(name):
    match = re.search(r"(?ms)^      - name: " + re.escape(name) + r"\n(.*?)(?=^      - |\Z)",
                      WORKFLOW.read_text(encoding="utf-8"))
    if not match:
        raise AssertionError(f"Missing step: {name}")
    return match.group(1)


class JvmWorkflowTests(unittest.TestCase):
    def test_durable_reporting_is_advisory_and_covers_each_loop_profile(self):
        for runtime, filename, label in (("jvm", "run_tests.yml", "JVM"),
                                         ("native", "native_e2e.yml", "native")):
            with self.subTest(runtime=runtime):
                workflow = (WORKFLOW.parent / filename).read_text()
                body = workflow.split(f"  durable-storage-{runtime}:\n", 1)[1].split("\n  automerge-dependabot:", 1)[0]
                self.assertIn(f"SENDIUM_E2E_TIMING_RUNTIME: {runtime}", body)
                self.assertIn(f"SENDIUM_E2E_TIMING_FILE: ${{{{ runner.temp }}}}/durable-{runtime}-scenarios.tsv", body)
                profiles = shlex.split(body.split("for profile in ", 1)[1].split("; do", 1)[0].replace("\\\n", " "))
                self.assertEqual(len(profiles), 8)
                for name in (f"Publish durable {label} scenario timings", f"Upload durable {label} timing artifacts"):
                    reporting = re.search(r"(?ms)^      - name: " + re.escape(name) + r"\n(.*?)(?=^      - |\Z)", body).group(1)
                    self.assertIn("if: always()", reporting)
                    self.assertIn("continue-on-error: true", reporting)
                self.assertEqual(re.findall(r"--expected-profile (\S+)", body), profiles)
                self.assertIn(f'--input "$RUNNER_TEMP/durable-{runtime}-scenarios.tsv"', body)
                self.assertIn(f'--output "$RUNNER_TEMP/durable-{runtime}-timing"', body)
                self.assertIn(f"name: timing-durable-{runtime}-${{{{ github.run_id }}}}-${{{{ github.run_attempt }}}}", body)
                self.assertIn("retention-days: 30", body)

    @unittest.skipUnless(os.name == "posix", "Execute Actions bash on POSIX")
    def test_durable_loop_preserves_all_profiles_and_stops_on_failure(self):
        for runtime, filename, name in (("jvm", "run_tests.yml", "Test durable storage profiles on JVM"),
                                         ("native", "native_e2e.yml", "Test durable storage profiles on native")):
            workflow = (WORKFLOW.parent / filename).read_text()
            body = re.search(r"(?ms)^      - name: " + re.escape(name) + r"\n(.*?)(?=^      - |\Z)", workflow).group(1)
            script = textwrap.dedent(body.split("run: |\n", 1)[1])
            profiles = shlex.split(script.split("for profile in ", 1)[1].split("; do", 1)[0].replace("\\\n", " "))
            for failed in ("", profiles[2]):
                with self.subTest(runtime=runtime, failed=failed), tempfile.TemporaryDirectory() as work:
                    root = Path(work)
                    executable = root / "mvnw"
                    executable.write_text(
                        "#!/usr/bin/env python3\n"
                        "import json, os, sys\n"
                        "profile = os.environ['SENDIUM_E2E_STORAGE_PROFILE']\n"
                        "assert os.environ['SENDIUM_E2E_PENDING_RESTART'] == 'true'\n"
                        "with open(os.environ['COMMAND_LOG'], 'a') as stream:\n"
                        "    stream.write(json.dumps({'profile': profile, 'args': sys.argv[1:]}) + '\\n')\n"
                        "raise SystemExit(37 if profile == os.environ['FAIL_PROFILE'] else 0)\n")
                    executable.chmod(0o755)
                    log = root / "commands.jsonl"
                    result = subprocess.run(["bash", "-e", "-c", script], cwd=root,
                                            env={**os.environ, "JAVA_HOME": "/selected java 25",
                                                 "COMMAND_LOG": str(log), "FAIL_PROFILE": failed},
                                            capture_output=True, text=True)
                    self.assertEqual(result.returncode, 37 if failed else 0, result.stdout + result.stderr)
                    commands = [json.loads(line) for line in log.read_text().splitlines()]
                    self.assertEqual([row["profile"] for row in commands], profiles[:3] if failed else profiles)
                    for row in commands:
                        self.assertIn("org.codehaus.mojo:exec-maven-plugin:3.5.1:exec", row["args"])
                        self.assertIn("-Dexec.executable=/selected java 25/bin/java", row["args"])
                        self.assertIn("-Dexec.args=-classpath %classpath utils.NativeE2eSmoke", row["args"])

    @unittest.skipUnless(os.name == "posix", "Execute Actions bash on POSIX")
    def test_isolated_smoke_commands_preserve_modes_and_arguments(self):
        self.check_smoke_scripts(None)

    @unittest.skipUnless(os.name == "posix", "Execute Actions bash on POSIX")
    def test_isolated_smoke_failure_stops_later_modes(self):
        for backend in ("postgresql", "file", "memory", "disabled"):
            self.check_smoke_scripts(backend)

    def check_smoke_scripts(self, failed_backend):
        workflows = (
            (WORKFLOW, "Test packaged DLR modes and default memory capacity on JVM", 4),
            (ROOT / ".github/workflows/native_e2e.yml", "Run native E2E smoke tests", 3),
        )
        modes = ["postgresql", "file", "memory", "disabled"]
        for workflow, name, compile_count in workflows:
            with self.subTest(workflow=workflow.name, failed_backend=failed_backend), tempfile.TemporaryDirectory() as work:
                root = Path(work)
                match = re.search(r"(?ms)^      - name: " + re.escape(name) + r"\n(.*?)(?=^      - |\Z)",
                                  workflow.read_text(encoding="utf-8"))
                script = textwrap.dedent(match.group(1).split("run: |\n", 1)[1])
                executable = root / "mvnw"
                executable.write_text(
                    "#!/usr/bin/env python3\n"
                    "import json, os, sys\n"
                    "backend = os.environ.get('SENDIUM_E2E_DLR_BACKEND', 'postgresql')\n"
                    "with open(os.environ['COMMAND_LOG'], 'a') as stream:\n"
                    "    stream.write(json.dumps({'backend': backend, 'args': sys.argv[1:]}) + '\\n')\n"
                    "raise SystemExit(37 if backend == os.environ.get('FAIL_BACKEND') else 0)\n")
                executable.chmod(0o755)
                log = root / "commands.jsonl"
                result = subprocess.run(["bash", "-e", "-c", script], cwd=root,
                                        env={**os.environ, "JAVA_HOME": "/selected java 25",
                                             "COMMAND_LOG": str(log), "FAIL_BACKEND": failed_backend or "",
                                             "SENDIUM_E2E_DLR_BACKEND": "postgresql"},
                                        capture_output=True, text=True)
                self.assertEqual(result.returncode, 37 if failed_backend else 0, result.stdout + result.stderr)
                commands = [json.loads(line) for line in log.read_text().splitlines()]
                expected = modes[:modes.index(failed_backend) + 1] if failed_backend else modes
                self.assertEqual([entry["backend"] for entry in commands], expected)
                for entry in commands:
                    arguments = entry["args"]
                    self.assertIn("org.codehaus.mojo:exec-maven-plugin:3.5.1:exec", arguments)
                    self.assertIn("-Dexec.executable=/selected java 25/bin/java", arguments)
                    self.assertIn("-Dexec.args=-classpath %classpath utils.NativeE2eSmoke", arguments)
                    self.assertIn("-Dexec.classpathScope=test", arguments)
                    self.assertNotIn("-Dexec.cleanupDaemonThreads=false", arguments)
                if not failed_backend:
                    self.assertEqual(sum("test-compile" in entry["args"] for entry in commands), compile_count)

    def test_reporting_failure_preserves_verification_and_diagnostics(self):
        for name in ("Publish JVM timing summary", "Upload JVM timing artifacts"):
            body = step(name)
            self.assertIn("if: always()", body)
            self.assertIn("continue-on-error: true", body)
        diagnostics = step("Upload backend failure diagnostics")
        self.assertIn("if: failure()", diagnostics)
        self.assertIn("retention-days: 7", diagnostics)
        self.assertIn("sendium-core/target/failsafe-reports/", diagnostics)
        self.assertLess(WORKFLOW.read_text().index("Upload backend failure diagnostics"),
                        WORKFLOW.read_text().index("Publish JVM timing summary"))
        self.assertIn("./mvnw -B -ntp -V -e verify", step("Build Backend"))

    def test_identity_and_retention(self):
        artifact = step("Upload JVM timing artifacts")
        self.assertIn("retention-days: 30", artifact)
        self.assertIn("github.run_id", artifact)
        self.assertIn("github.run_attempt", artifact)
        self.assertIn("steps.backend_build.outputs.elapsed-seconds", step("Publish JVM timing summary"))
        workflow = WORKFLOW.read_text()
        self.assertNotIn("pull_request_target", workflow)
        self.assertNotIn("actions: write", workflow)
        self.assertIn("python3 -m unittest discover", workflow)

    @unittest.skipUnless(os.name == "posix", "Execute the actual Actions bash script on POSIX")
    def test_verify_exit_survives_timing_output_failure(self):
        body = step("Build Backend")
        script = textwrap.dedent(body.split("run: |\n", 1)[1])
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            (root / "mvnw").write_text("#!/bin/sh\nexit 37\n")
            result = subprocess.run(["bash", "-e", "-c", script], cwd=root,
                                    env={**os.environ, "GITHUB_OUTPUT": str(root)},
                                    capture_output=True, text=True)
            self.assertEqual(result.returncode, 37, result.stdout + result.stderr)
            self.assertIn("::warning::", result.stdout)

    def test_existing_modes_and_policy_are_preserved(self):
        workflow = WORKFLOW.read_text()
        self.assertIn("os: [ubuntu-latest, macos-latest]", workflow)
        self.assertIn("needs: [quick-start, tests, durable-storage-jvm]", workflow)
        self.assertIn("branches: [main]", workflow)
        smoke = step("Test packaged DLR modes and default memory capacity on JVM")
        self.assertIn("for backend in memory disabled; do", smoke)
        self.assertIn("SENDIUM_E2E_DLR_BACKEND='file'", smoke)
        self.assertIn("100,000-entry", smoke)

    def test_scenario_reporting_is_advisory_and_uses_existing_artifact(self):
        smoke = step("Test packaged DLR modes and default memory capacity on JVM")
        self.assertIn("SENDIUM_E2E_TIMING_FILE: ${{ runner.temp }}/jvm-scenarios.tsv", smoke)
        self.assertIn("SENDIUM_E2E_TIMING_RUNTIME: jvm", smoke)
        publish = step("Publish packaged JVM scenario timings")
        self.assertIn("if: always() && needs.classify.outputs.release-only != 'true'", publish)
        self.assertIn("continue-on-error: true", publish)
        self.assertIn('--input "$RUNNER_TEMP/jvm-scenarios.tsv"', publish)
        self.assertIn('--output "$RUNNER_TEMP/jvm-timing"', publish)
        for backend in ("postgresql", "file", "memory", "disabled"):
            self.assertIn(f"--expected-backend {backend}", publish)
        self.assertLess(WORKFLOW.read_text().index("Publish packaged JVM scenario timings"),
                        WORKFLOW.read_text().index("Upload JVM scenario timing artifacts"))

    def test_build_and_scenario_reports_stay_with_their_producing_jobs(self):
        workflow = WORKFLOW.read_text()
        producer = workflow.split("  build-jvm:\n", 1)[1].split("\n  tests:\n", 1)[0]
        consumer = workflow.split("  tests:\n", 1)[1].split("\n  durable-storage-jvm:\n", 1)[0]
        self.assertIn("Publish JVM timing summary", producer)
        self.assertIn("Upload JVM timing artifacts", producer)
        self.assertNotIn("steps.backend_build.", consumer)
        self.assertNotIn("Publish packaged JVM scenario timings", producer)
        self.assertIn("Publish packaged JVM scenario timings", consumer)
        self.assertIn("name: timing-jvm-scenarios-", consumer)
        self.assertIn("retention-days: 30", step("Upload JVM scenario timing artifacts"))
        durable = workflow.split("  durable-storage-jvm:\n", 1)[1].split("\n  automerge-dependabot:\n", 1)[0]
        self.assertIn("needs: [classify, build-jvm]", durable)
        self.assertIn("org.codehaus.mojo:exec-maven-plugin:3.5.1:exec", durable)
        self.assertIn('"-Dexec.executable=$JAVA_HOME/bin/java"', durable)
        self.assertNotIn(":3.5.1:java", durable)


if __name__ == "__main__":
    unittest.main()
