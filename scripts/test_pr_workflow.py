"""Source contract for required checks; complements the executable CI helper tests."""

from pathlib import Path
import re
import unittest

WORKFLOW = Path(__file__).resolve().parents[1] / ".github/workflows/check.yml"


class PrWorkflowTest(unittest.TestCase):
    def setUp(self):
        self.source = WORKFLOW.read_text()

    def block(self, name, indent):
        match = re.search(
            rf"^{indent}{name}:\n(.*?)(?=^{indent}\S|\Z)", self.source, re.M | re.S
        )
        self.assertIsNotNone(match, f"missing {name} block")
        return match.group(1)

    # Required checks never arrive when an entire docs-only workflow is filtered out.
    def test_every_pr_starts_the_workflow(self):
        block = self.block("pull_request", "  ")
        self.assertNotIn("paths-ignore:", block)
        self.assertNotIn("paths:", block)

    def test_required_platform_jobs_report_detector_failures(self):
        for name in ["desktop", "android", "ios"]:
            with self.subTest(job=name):
                block = self.block(name, "  ")
                self.assertNotIn("continue-on-error:", block)
                self.assertIn("needs: changes", block)
                self.assertIn("!cancelled()", block)
                self.assertIn("needs.changes.result != 'success'", block)
                self.assertIn("needs.changes.outputs.build != 'false'", block)
                self.assertIn("name: Check change detection", block)
                self.assertIn("run: exit 1", block)

    # always() is true even for a cancelled run, so superseded runs built to the end and the
    # new push queued behind them in the concurrency group for five minutes.
    def test_superseded_runs_can_be_cancelled(self):
        conditions = re.findall(r"^\s+if: (.*)$", self.source, re.M)
        self.assertTrue(conditions)
        for condition in conditions:
            self.assertNotIn("always()", condition)

    # PRs only read caches written on main, and GitHub evicts any unused for seven days. With
    # releases weeks apart every PR started cold, so main must refresh them more often.
    def test_main_refreshes_caches_before_they_expire(self):
        cron = re.search(r"^  schedule:\n(?:    #.*\n)*    - cron: '(.*)'$", self.source, re.M)
        self.assertIsNotNone(cron, "missing schedule trigger")
        _, _, day, month, weekday = cron.group(1).split()
        step = re.fullmatch(r"\*/(\d+)", day)
        self.assertIsNotNone(step, "expected an every-N-days schedule")
        self.assertLess(int(step.group(1)), 7)
        self.assertEqual(("*", "*"), (month, weekday))

    def test_diff_includes_deletions_and_renames_as_nul_delimited_paths(self):
        block = self.block("changes", "  ")
        self.assertIn("fetch-depth: 0", block)
        self.assertIn("--no-renames", block)
        self.assertIn("--name-only -z", block)
        self.assertIn("shell: bash", block)
        self.assertIn("python3 scripts/ci_changes.py", block)

    def test_ios_builds_and_verifies_the_complete_unsigned_simulator_app(self):
        block = self.block("ios", "  ")
        for requirement in [
            "linkDebugFrameworkIosSimulatorArm64",
            "xcodebuild", "-project iosApp/iosApp.xcodeproj", "-scheme iosApp",
            "-sdk iphonesimulator", "generic/platform=iOS Simulator",
            "ARCHS=arm64",
            "CODE_SIGNING_ALLOWED=NO", "python3 scripts/verify_ios_app.py",
        ]:
            self.assertIn(requirement, block)
        self.assertNotIn("|| true", block)


if __name__ == "__main__":
    unittest.main()
