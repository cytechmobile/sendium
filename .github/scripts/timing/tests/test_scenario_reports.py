"""Packaged timing records remain advisory and do not sum nested intervals."""

from pathlib import Path
import csv
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import scenario_reports


class ScenarioReportTests(unittest.TestCase):
    def test_durable_profiles_and_runtimes_do_not_collide(self):
        records = []
        for runtime in ("jvm", "native"):
            for profile in scenario_reports.STORAGE_PROFILES:
                records += [
                    f"{runtime}\tpostgresql\tpackaged\tstarted\t\t{profile}\n",
                    f"{runtime}\tpostgresql\tpending-replacement\tstarted\t\t{profile}\n",
                    f"{runtime}\tpostgresql\tpending-replacement\tpassed\t2.0\t{profile}\n",
                    f"{runtime}\tpostgresql\tpackaged\tpassed\t4.0\t{profile}\n",
                ]
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "durable.tsv"
            path.write_text("".join(records))
            data = scenario_reports.collect(path, [], scenario_reports.STORAGE_PROFILES)
        self.assertEqual(data["schema_version"], 2)
        self.assertEqual(data["issues"], [])
        self.assertEqual(len(data["scenarios"]), 32)
        self.assertEqual(len({(row["runtime"], row["storage_profile"], row["scenario"])
                              for row in data["scenarios"]}), 32)
        self.assertTrue(all(row["outcome"] == "passed" for row in data["scenarios"]))
        self.assertIn("Storage profile", scenario_reports.summary(data))
        self.assertIn("postgresql/postgresql/postgresql", scenario_reports.summary(data))

    def test_durable_failure_interruption_and_missing_profiles_are_visible(self):
        profiles = ["file/file/file", "postgresql/memory/memory", "postgresql/postgresql/postgresql"]
        content = ("jvm\tpostgresql\tpackaged\tstarted\t\tfile/file/file\n"
                   "jvm\tpostgresql\tpackaged\tfailed\t1.0\tfile/file/file\n"
                   "jvm\tpostgresql\tpackaged\tstarted\t\tpostgresql/memory/memory\n")
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "durable.tsv"
            path.write_text(content)
            data = scenario_reports.collect(path, [], profiles)
        self.assertEqual([row["outcome"] for row in data["scenarios"]], ["failed", "incomplete"])
        self.assertEqual({issue["reason"] for issue in data["issues"]}, {"unfinished_scenario", "missing_profile"})
        self.assertIsNone(data["scenarios"][1]["seconds"])
        self.assertIn({"source": profiles[2], "reason": "missing_profile"}, data["issues"])

    def test_invalid_profiles_are_not_echoed_or_accepted(self):
        for profile in ("", "file/postgresql/file", "memory/memory/memory", "SECRET_PAYLOAD", "=formula"):
            with self.subTest(profile=profile):
                data = self.collect(f"jvm\tpostgresql\tpackaged\tstarted\t\t{profile}\n")
                self.assertEqual(data["scenarios"], [])
                self.assertIn("invalid_record", [issue["reason"] for issue in data["issues"]])
                self.assertNotIn("SECRET_PAYLOAD", json.dumps(data))

    def test_legacy_and_profile_records_can_coexist(self):
        data = self.collect("jvm\tfile\tpackaged\tstarted\t\n"
                            "jvm\tfile\tpackaged\tpassed\t1\n"
                            "jvm\tfile\tpackaged\tstarted\t\tfile/file/file\n"
                            "jvm\tfile\tpackaged\tpassed\t2\tfile/file/file\n")
        self.assertEqual(len(data["scenarios"]), 2)
        self.assertEqual([row["storage_profile"] for row in data["scenarios"]], [None, "file/file/file"])
        self.assertNotIn("invalid_record", [issue["reason"] for issue in data["issues"]])

    def collect(self, content):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "scenarios.tsv"
            path.write_text(content, encoding="utf-8")
            return scenario_reports.collect(path, ["memory", "file"])

    def test_backend_identity_and_nested_intervals(self):
        data = self.collect(
            "jvm\tmemory\tpackaged\tstarted\t\n"
            "jvm\tmemory\tcapacity\tstarted\t\n"
            "jvm\tmemory\tcapacity\tpassed\t2.0\n"
            "jvm\tmemory\tpackaged\tpassed\t4.0\n"
            "jvm\tfile\tpackaged\tstarted\t\n"
            "jvm\tfile\tpackaged\tpassed\t3.0\n")
        self.assertEqual(data["issues"], [])
        self.assertEqual(len(data["scenarios"]), 3)
        self.assertEqual(data["scenarios"][0]["backend"], "memory")
        text = scenario_reports.summary(data)
        self.assertIn("overlap", text)
        self.assertNotIn("9.000", text)

    def test_failed_interrupted_and_unstarted_modes_are_not_passed(self):
        data = self.collect(
            "jvm\tmemory\tpackaged\tstarted\t\n"
            "jvm\tmemory\tcapacity\tstarted\t\n"
            "jvm\tmemory\tcapacity\tfailed\t2.0\n")
        self.assertEqual([row["outcome"] for row in data["scenarios"]], ["incomplete", "failed"])
        self.assertEqual({issue["reason"] for issue in data["issues"]},
                         {"unfinished_scenario", "missing_backend"})
        self.assertIsNone(data["scenarios"][0]["seconds"])

    def test_malformed_records_are_visible(self):
        for content in ("bad", "jvm\tmemory\tcapacity\tpassed\tNaN\n",
                        "jvm\tmemory\tcapacity\tstarted\t\njvm\tmemory\tcapacity\tpassed\t-1\n",
                        "jvm\tmemory\tcapacity\tpassed\t2\n"):
            with self.subTest(content=content):
                data = self.collect(content)
                self.assertTrue(data["issues"])
                self.assertNotIn("passed", [row["outcome"] for row in data["scenarios"]])

    def test_missing_report_is_not_zero_success(self):
        data = scenario_reports.collect(Path("not-present-scenario-report.tsv"), ["memory"])
        self.assertEqual(data["scenarios"], [])
        self.assertIn("missing_reports", [issue["reason"] for issue in data["issues"]])

    def test_cli_reconciles_outputs_without_publishing_untrusted_text(self):
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            source = root / "input.tsv"
            source.write_text("jvm\tmemory\tpackaged\tstarted\t\n"
                              "jvm\tmemory\tpackaged\tpassed\t4.0\n"
                              "SECRET_PAYLOAD\n", encoding="utf-8")
            output = root / "output"
            step_summary = root / "summary.md"
            result = subprocess.run(
                [sys.executable, "-B", str(Path(scenario_reports.__file__)),
                 "--input", str(source), "--output", str(output), "--expected-backend", "memory"],
                env={**os.environ, "GITHUB_STEP_SUMMARY": str(step_summary)},
                capture_output=True, text=True)
            self.assertEqual(result.returncode, 0)
            self.assertIn("::warning::", result.stdout)
            data = json.loads((output / "scenarios.json").read_text(encoding="utf-8"))
            rows = list(csv.DictReader(io.StringIO((output / "scenarios.csv").read_text(encoding="utf-8"))))
            self.assertEqual(len(rows), len(data["scenarios"]))
            self.assertEqual(float(rows[0]["seconds"]), data["scenarios"][0]["seconds"])
            self.assertEqual(step_summary.read_text(), (output / "scenarios.md").read_text())
            self.assertNotIn("SECRET_PAYLOAD", "".join(path.read_text() for path in output.iterdir()))
            self.assertIn("identity", data)

    def test_cli_output_failure_is_advisory(self):
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            output = root / "existing-file"
            output.write_text("existing", encoding="utf-8")
            result = subprocess.run(
                [sys.executable, "-B", str(Path(scenario_reports.__file__)),
                 "--input", str(root / "missing.tsv"), "--output", str(output)],
                capture_output=True, text=True)
            self.assertEqual(result.returncode, 0)
            self.assertIn("::warning::", result.stdout)
            self.assertNotIn("Traceback", result.stderr)

    def test_cli_publishes_profile_in_all_formats_and_marks_unstarted_profile(self):
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            source = root / "input.tsv"
            source.write_text("native\tpostgresql\tpackaged\tstarted\t\tpostgresql/memory/postgresql\n"
                              "native\tpostgresql\tpackaged\tpassed\t3.5\tpostgresql/memory/postgresql\n")
            output = root / "output"
            result = subprocess.run(
                [sys.executable, "-B", str(Path(scenario_reports.__file__)),
                 "--input", str(source), "--output", str(output),
                 "--expected-profile", "postgresql/memory/postgresql", "--expected-profile", "file/file/file"],
                capture_output=True, text=True)
            self.assertEqual(result.returncode, 0)
            self.assertIn("::warning::", result.stdout)
            data = json.loads((output / "scenarios.json").read_text())
            self.assertEqual(data["scenarios"][0]["storage_profile"], "postgresql/memory/postgresql")
            self.assertEqual(data["issues"], [{"source": "file/file/file", "reason": "missing_profile"}])
            rows = list(csv.DictReader(io.StringIO((output / "scenarios.csv").read_text())))
            self.assertEqual(rows[0]["storage_profile"], "postgresql/memory/postgresql")
            self.assertIn("postgresql/memory/postgresql", (output / "scenarios.md").read_text())


if __name__ == "__main__":
    unittest.main()
