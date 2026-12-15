"""Guard JVM workflow integration without adding a YAML dependency to CI."""

import json
import os
from pathlib import Path
import re
import shutil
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


def job(name):
    match = re.search(r"(?ms)^  " + re.escape(name) + r":\n(.*?)(?=^  \S|\Z)",
                      WORKFLOW.read_text(encoding="utf-8"))
    if not match:
        raise AssertionError(f"Missing job: {name}")
    return match.group(1)


class JvmWorkflowTests(unittest.TestCase):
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
        self.assertIn("branches: [main]", workflow)
        self.assertIn("  pull_request:\n", workflow)
        self.assertIn("  workflow_dispatch:\n", workflow)
        tests = job("tests")
        self.assertNotRegex(tests, r"(?m)^    if:")
        self.assertIn("needs: classify", tests)
        self.assertIn("runs-on: ubuntu-latest", tests)
        self.assertIn("docker build -t sendium:quick-start-test", step("Build quick-start test image"))
        startup = step("Test generated container startup")
        self.assertIn("SENDIUM_TEST_IMAGE: sendium:quick-start-test", startup)
        self.assertIn("run: sh tests/quick-start-test.sh", startup)
        smoke = step("Test packaged DLR modes and default memory capacity on JVM")
        self.assertIn("for backend in memory disabled; do", smoke)
        self.assertIn("SENDIUM_E2E_DLR_BACKEND=file", smoke)
        self.assertIn("100,000-entry", smoke)

    def test_quick_start_jobs_keep_linux_and_gate_macos(self):
        classify = job("classify")
        self.assertIn("macos-required: ${{ steps.classify.outputs.macos-required }}", classify)
        linux = job("quick-start")
        macos = job("quick-start-macos")
        self.assertIn("runs-on: ubuntu-latest", linux)
        self.assertIn("if: needs.classify.outputs.release-only != 'true'", linux)
        self.assertIn("runs-on: macos-latest", macos)
        self.assertIn("if: needs.classify.outputs.macos-required != 'false'", macos)
        for body in (linux, macos):
            self.assertIn("needs: classify", body)
            self.assertIn("run: sh tests/quick-start-test.sh", body)

    @unittest.skipUnless(shutil.which("node"), "Execute the classifier JavaScript with Node.js")
    def test_changed_files_classification(self):
        script = textwrap.dedent(job("classify").split("script: |\n", 1)[1])
        harness = """
            const { files, pr, eventName } = JSON.parse(require('node:fs').readFileSync(0, 'utf8'));
            const context = {
              eventName,
              payload: { pull_request: pr, repository: { full_name: 'example/sendium' } },
            };
            const github = {
              rest: { pulls: { listFiles: Symbol() } },
              async paginate(endpoint, options) {
                if (endpoint !== this.rest.pulls.listFiles || options.pull_number !== pr?.number) {
                  throw new Error('Unexpected changed files request');
                }
                if (files === null) throw new Error('List files unavailable');
                return files;
              },
            };
            const outputs = {};
            const core = { setOutput: (key, value) => { outputs[key] = value; }, warning() {} };
        """
        program = (
            textwrap.dedent(harness) + "\n(async () => {\n" + script
            + "\nconsole.log(JSON.stringify(outputs));\n})();"
        )
        dependabot = {"number": 123, "changed_files": 1, "user": {"login": "dependabot[bot]"}}
        release_bot = {
            **dependabot,
            "user": {"login": "cytech-release-bot[bot]"},
            "head": {"repo": {"full_name": "example/sendium"}, "ref": "release-please--branches--main"},
            "base": {"ref": "main"},
        }
        pom = {
            "filename": "pom.xml",
            "status": "modified",
            "patch": "-  <version>1.0.0</version>\n+  <version>1.1.0</version>",
        }
        cases = [
            ("dependency only", "pull_request", dependabot, [pom], False, False),
            ("release only", "pull_request", release_bot, [pom], False, True),
            ("rename out of scope", "pull_request", dependabot,
             [{"filename": "archive/grafana.yml", "previous_filename": "monitoring/grafana.yml"}], True, False),
            ("truncated file list", "pull_request", {**dependabot, "changed_files": 2}, [pom], True, False),
            ("missing file count", "pull_request", {"number": 123, "user": dependabot["user"]}, [pom], True, False),
            ("empty file list", "pull_request", dependabot, [], True, False),
            ("file listing fails", "pull_request", dependabot, None, True, False),
            ("missing PR payload", "pull_request", None, [], True, False),
            ("manual dispatch", "workflow_dispatch", None, [], True, False),
            ("push to main", "push", None, [], False, False),
        ]
        for path in ("quick-start.sh", "tests/quick-start-test.sh", "monitoring/grafana/asset.yml",
                     ".github/workflows/run_tests.yml"):
            cases.append((path, "pull_request", dependabot, [{"filename": path}], True, False))
        for name, event, pr, files, macos, release in cases:
            with self.subTest(case=name):
                result = subprocess.run(
                    ["node", "-e", program], text=True, capture_output=True,
                    input=json.dumps({"eventName": event, "pr": pr, "files": files}),
                )
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(json.loads(result.stdout), {
                    "macos-required": str(macos).lower(),
                    "release-only": str(release).lower(),
                })

    def test_automerge_accepts_only_success_or_an_intentional_macos_skip(self):
        automerge = job("automerge-dependabot")
        self.assertIn("needs: [classify, quick-start, quick-start-macos, tests]", automerge)
        condition = automerge.split("if: >-\n", 1)[1].split("\n    runs-on:", 1)[0]
        self.assertEqual(" ".join(condition.split()), (
            "!cancelled() && github.event_name == 'pull_request' && github.actor == 'dependabot[bot]' && "
            "needs.quick-start.result == 'success' && needs.tests.result == 'success' && "
            "(needs.quick-start-macos.result == 'success' || "
            "(needs.quick-start-macos.result == 'skipped' && needs.classify.outputs.macos-required == 'false'))"
        ))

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
                        WORKFLOW.read_text().index("Upload JVM timing artifacts"))


if __name__ == "__main__":
    unittest.main()
