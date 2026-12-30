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
        for backend in ("memory", "file", "postgresql"):
            self.check_smoke_scripts(backend)

    def check_smoke_scripts(self, failed_backend):
        workflows = (
            (WORKFLOW, "Test packaged Accepted storage on JVM"),
            (ROOT / ".github/workflows/native_e2e.yml", "Run native E2E smoke tests"),
        )
        modes = ["memory", "file", "postgresql"]
        for workflow, name in workflows:
            with self.subTest(workflow=workflow.name, failed_backend=failed_backend), tempfile.TemporaryDirectory() as work:
                root = Path(work)
                match = re.search(r"(?ms)^      - name: " + re.escape(name) + r"\n(.*?)(?=^      - |\Z)",
                                  workflow.read_text(encoding="utf-8"))
                script = textwrap.dedent(match.group(1).split("run: |\n", 1)[1])
                executable = root / "mvnw"
                executable.write_text(
                    "#!/usr/bin/env python3\n"
                    "import json, os, shlex, sys\n"
                    "with open(os.environ['MAVEN_LOG'], 'a') as stream:\n"
                    "    stream.write(json.dumps(sys.argv[1:]) + '\\n')\n"
                    "args = next(arg.split('=', 1)[1] for arg in sys.argv if arg.startswith('-Dexec.args='))\n"
                    "runner, placeholder = shlex.split(args)\n"
                    "assert placeholder == '%classpath'\n"
                    "os.chdir('sendium-core')\n"
                    "os.execv(sys.executable, [sys.executable, runner, '/test classpath'])\n")
                executable.chmod(0o755)
                (root / "sendium-core").mkdir()
                scripts = root / ".github/scripts"
                scripts.mkdir(parents=True)
                shutil.copyfile(ROOT / ".github/scripts/run_packaged_smoke.py", scripts / "run_packaged_smoke.py")
                java_home = root / "selected java 25"
                (java_home / "bin").mkdir(parents=True)
                java = java_home / "bin/java"
                java.write_text(
                    "#!/usr/bin/env python3\n"
                    "import json, os, sys\n"
                    "backend = os.environ['SENDIUM_E2E_ACCEPTED_STORAGE']\n"
                    "with open(os.environ['COMMAND_LOG'], 'a') as stream:\n"
                    "    stream.write(json.dumps({'backend': backend, 'args': sys.argv[1:], 'pid': os.getpid()}) + '\\n')\n"
                    "raise SystemExit(37 if backend == os.environ.get('FAIL_BACKEND') else 0)\n")
                java.chmod(0o755)
                log = root / "commands.jsonl"
                maven_log = root / "maven.jsonl"
                env = {**os.environ, "JAVA_HOME": str(java_home), "COMMAND_LOG": str(log),
                       "MAVEN_LOG": str(maven_log), "FAIL_BACKEND": failed_backend or ""}
                env.pop("SENDIUM_E2E_ACCEPTED_STORAGE", None)
                result = subprocess.run(["bash", "-e", "-c", script], cwd=root,
                                        env=env, capture_output=True, text=True)
                self.assertEqual(result.returncode, 37 if failed_backend else 0, result.stdout + result.stderr)
                commands = [json.loads(line) for line in log.read_text().splitlines()]
                [arguments] = [json.loads(line) for line in maven_log.read_text().splitlines()]
                self.assertIn("test-compile", arguments)
                self.assertIn("org.codehaus.mojo:exec-maven-plugin:3.5.1:exec", arguments)
                self.assertIn("-Dexec.classpathScope=test", arguments)
                self.assertIn("-Dexec.executable=python3", arguments)
                expected = modes[:modes.index(failed_backend) + 1] if failed_backend else modes
                self.assertEqual([entry["backend"] for entry in commands], expected)
                self.assertEqual(len({entry["pid"] for entry in commands}), len(expected))
                for entry in commands:
                    self.assertEqual(entry["args"], ["-classpath", "/test classpath", "utils.NativeE2eSmoke"])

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

    def test_timing_includes_both_maven_test_phases_once_per_module(self):
        inputs = re.findall(r"--reports\s+(\S+)", step("Publish JVM timing summary"))
        self.assertCountEqual(inputs, [
            f"{module}/target/{phase}-reports"
            for module in ("sendium-core", "sendium-app")
            for phase in ("surefire", "failsafe")
        ])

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
        backend = job("backend")
        self.assertIn("needs: classify", backend)
        self.assertIn("if: needs.classify.outputs.backend-required == 'true'", backend)
        self.assertIn("runs-on: ubuntu-latest", backend)
        self.assertIn("docker build -t sendium:quick-start-test", step("Build quick-start test image"))
        startup = step("Test generated container startup")
        self.assertIn("SENDIUM_TEST_IMAGE: sendium:quick-start-test", startup)
        self.assertIn("run: sh tests/quick-start-test.sh", startup)
        smoke = step("Test packaged Accepted storage on JVM")
        self.assertIn("run_packaged_smoke.py %classpath", smoke)

    def test_quick_start_jobs_keep_linux_and_gate_macos(self):
        classify = job("classify")
        self.assertIn("macos-required: ${{ steps.classify.outputs.macos-required }}", classify)
        linux = job("quick-start")
        macos = job("quick-start-macos")
        self.assertIn("runs-on: ubuntu-latest", linux)
        self.assertIn("if: needs.classify.outputs.quick-start-required == 'true'", linux)
        self.assertIn("runs-on: macos-latest", macos)
        self.assertIn("if: needs.classify.outputs.macos-required == 'true'", macos)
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
        converter = {"filename": "sendium-kannel-converter/package-lock.json"}
        mixed = {**dependabot, "changed_files": 2}
        incomplete = (True, True, True, True, False)
        cases = [
            ("dependency only", "pull_request", dependabot, [pom], (True, True, False, False, False)),
            ("release only", "pull_request", release_bot, [pom], (True, False, False, False, True)),
            ("converter only", "pull_request", dependabot, [converter], (False, False, False, True, False)),
            ("converter workflow only", "pull_request", dependabot,
             [{"filename": ".github/workflows/kannel-converter-tests.yml"}], (False, False, False, True, False)),
            ("mixed", "pull_request", mixed, [converter, pom], (True, True, False, True, False)),
            ("move into converter", "pull_request", dependabot,
             [{**converter, "status": "renamed", "previous_filename": "package-lock.json"}],
             (True, True, False, True, False)),
            ("move out of converter", "pull_request", dependabot,
             [{"filename": "package-lock.json", "status": "renamed", "previous_filename": converter["filename"]}],
             (True, True, False, True, False)),
            ("move out of monitoring", "pull_request", dependabot,
             [{"filename": "archive/grafana.yml", "previous_filename": "monitoring/grafana.yml"}],
             (True, True, True, False, False)),
            ("missing rename source", "pull_request", dependabot, [{**converter, "status": "renamed"}], incomplete),
            ("truncated file list", "pull_request", mixed, [converter], incomplete),
            ("missing file count", "pull_request", {"number": 123, "user": dependabot["user"]}, [pom], incomplete),
            ("empty file list", "pull_request", dependabot, [], incomplete),
            ("file listing fails", "pull_request", dependabot, None, incomplete),
            ("missing PR payload", "pull_request", None, [], incomplete),
            ("manual dispatch", "workflow_dispatch", None, [], (True, True, True, False, False)),
            ("push to main", "push", None, [], (True, True, False, False, False)),
        ]
        for path in ("quick-start.sh", "tests/quick-start-test.sh", "monitoring/grafana/asset.yml",
                     ".github/workflows/run_tests.yml"):
            cases.append((path, "pull_request", dependabot, [{"filename": path}], (True, True, True, False, False)))
        for name, event, pr, files, expected in cases:
            with self.subTest(case=name):
                result = subprocess.run(
                    ["node", "-e", program], text=True, capture_output=True,
                    input=json.dumps({"eventName": event, "pr": pr, "files": files}),
                )
                self.assertEqual(result.returncode, 0, result.stderr)
                backend, linux, macos, converter_required, release = expected
                self.assertEqual(json.loads(result.stdout), {
                    "backend-required": str(backend).lower(),
                    "quick-start-required": str(linux).lower(),
                    "macos-required": str(macos).lower(),
                    "converter-required": str(converter_required).lower(),
                    "release-only": str(release).lower(),
                })

    def test_converter_prs_share_the_required_status(self):
        converter = job("converter")
        self.assertIn("needs: classify", converter)
        self.assertIn("if: needs.classify.outputs.converter-required == 'true'", converter)
        self.assertIn("uses: ./.github/workflows/kannel-converter-tests.yml", converter)
        reusable = (WORKFLOW.parent / "kannel-converter-tests.yml").read_text(encoding="utf-8")
        self.assertIn("  workflow_call:\n", reusable)
        self.assertIn("  workflow_dispatch:\n", reusable)
        self.assertIn("branches: [main]", reusable)
        self.assertNotIn("  pull_request:\n", reusable)
        self.assertNotIn("  tests:\n", reusable)
        self.assertIn("run: npm run check", reusable)
        self.assertIn("run: npm run test:e2e", reusable)

        tests = job("tests")
        self.assertIn("needs: [classify, backend, quick-start, quick-start-macos, converter]", tests)
        self.assertIn("if: always()", tests)
        for env, dependency, output in (
            ("BACKEND", "backend", "backend"),
            ("QUICK_START", "quick-start", "quick-start"),
            ("MACOS", "quick-start-macos", "macos"),
            ("CONVERTER", "converter", "converter"),
        ):
            self.assertIn(f"{env}_REQUIRED: ${{{{ needs.classify.outputs.{output}-required }}}}", tests)
            self.assertIn(f"{env}_RESULT: ${{{{ needs.{dependency}.result }}}}", tests)

        automerge = job("automerge-dependabot")
        self.assertIn("needs: tests", automerge)
        self.assertIn("if: success() && github.event_name == 'pull_request' && github.actor == 'dependabot[bot]'",
                      automerge)

    @unittest.skipUnless(os.name == "posix", "Execute the actual Actions bash script on POSIX")
    def test_required_status_rejects_failures_and_unexpected_skips(self):
        script = textwrap.dedent(job("tests").split("run: |\n", 1)[1])
        required_jobs = {
            "converter only": ("CONVERTER",),
            "backend only": ("BACKEND", "QUICK_START"),
            "all jobs": ("BACKEND", "QUICK_START", "MACOS", "CONVERTER"),
        }
        for route, required in required_jobs.items():
            env = {**os.environ, "CLASSIFY_RESULT": "success"}
            for name in ("BACKEND", "QUICK_START", "MACOS", "CONVERTER"):
                env[f"{name}_REQUIRED"] = "true" if name in required else "false"
                env[f"{name}_RESULT"] = "success" if name in required else "skipped"
            cases = [({}, 0), ({"CLASSIFY_RESULT": "failure"}, 1)]
            for name in required:
                cases.extend(({f"{name}_RESULT": outcome}, 1) for outcome in ("failure", "cancelled", "skipped"))
                cases.append(({f"{name}_REQUIRED": ""}, 1))
            for overrides, expected in cases:
                with self.subTest(route=route, overrides=overrides):
                    result = subprocess.run(["bash", "-e", "-c", script], env={**env, **overrides},
                                            capture_output=True, text=True)
                    self.assertEqual(result.returncode, expected, result.stdout + result.stderr)

    def test_scenario_reporting_is_advisory_and_uses_existing_artifact(self):
        smoke = step("Test packaged Accepted storage on JVM")
        self.assertIn("SENDIUM_E2E_TIMING_FILE: ${{ runner.temp }}/jvm-scenarios.tsv", smoke)
        self.assertIn("SENDIUM_E2E_TIMING_RUNTIME: jvm", smoke)
        publish = step("Publish packaged JVM scenario timings")
        self.assertIn("if: always() && needs.classify.outputs.release-only != 'true'", publish)
        self.assertIn("continue-on-error: true", publish)
        self.assertIn('--input "$RUNNER_TEMP/jvm-scenarios.tsv"', publish)
        self.assertIn('--output "$RUNNER_TEMP/jvm-timing"', publish)
        for backend in ("postgresql", "file", "memory"):
            self.assertIn(f"--expected-backend {backend}", publish)
        self.assertLess(WORKFLOW.read_text().index("Publish packaged JVM scenario timings"),
                        WORKFLOW.read_text().index("Upload JVM timing artifacts"))


if __name__ == "__main__":
    unittest.main()
