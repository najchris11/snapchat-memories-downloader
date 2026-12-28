"""Source contracts for a release commit validated before protected-main publication."""

from pathlib import Path
import re
import unittest


WORKFLOWS = Path(__file__).resolve().parents[1] / ".github/workflows"


def job(source, name):
    match = re.search(rf"^  {re.escape(name)}:\n(.*?)(?=^  [\w-]+:\n|\Z)", source, re.M | re.S)
    if match is None:
        raise AssertionError(f"missing {name} job")
    return match.group(1)


class ReleaseWorkflowTest(unittest.TestCase):
    def setUp(self):
        self.release = (WORKFLOWS / "release.yml").read_text()
        self.check = (WORKFLOWS / "check.yml").read_text()

    def test_required_desktop_check_can_be_dispatched_on_staging_branch(self):
        self.assertRegex(self.check, r"(?m)^  workflow_dispatch:\s*$")
        self.assertIn("  desktop:\n", self.check)

    # GH006 rejected the old publish job because its version commit had no required check.
    def test_version_commit_is_staged_after_all_builds_with_scoped_permissions(self):
        staged = job(self.release, "stage-version")
        self.assertIn("needs: [prepare, build]", staged)
        self.assertIn("if: ${{ !inputs.dry_run }}", staged)
        self.assertRegex(staged, r"permissions:\n\s+contents: write\n\s+actions: write")
        self.assertIn("ref: ${{ needs.prepare.outputs.sha }}", staged)
        self.assertIn('python3 scripts/release_version.py apply "$VERSION"', staged)
        self.assertIn("git push origin", staged)
        self.assertIn("$GITHUB_RUN_ID", staged)
        self.assertNotIn("[skip ci]", staged)

    def test_dispatched_check_is_correlated_to_exact_commit_and_bounded(self):
        staged = job(self.release, "stage-version")
        self.assertIn("gh workflow run check.yml --ref", staged)
        self.assertIn("gh run list", staged)
        self.assertIn("--workflow check.yml", staged)
        self.assertIn("--event workflow_dispatch", staged)
        self.assertIn("--branch", staged)
        self.assertIn("headSha", staged)
        self.assertRegex(staged, r"\.headSha\s*==")
        self.assertRegex(staged, r"for attempt in \{1\.\.[0-9]+\}")
        self.assertIn("if [[ -z \"$run_id\" ]]", staged)
        self.assertIn("exit 1", staged)
        self.assertIn("gh run watch \"$run_id\" --exit-status", staged)
        self.assertIn("commit: ${{ steps.stage.outputs.commit }}", staged)
        self.assertIn("branch: ${{ steps.stage.outputs.branch }}", staged)

    # workflow_dispatch jobs do not satisfy protected-main's required desktop check.
    # Report the verified result only after the exact dispatched run succeeds.
    def test_verified_desktop_status_is_scoped_and_follows_watch(self):
        staged = job(self.release, "stage-version")
        self.assertRegex(staged, r"permissions:\n\s+contents: write\n\s+actions: write\n\s+statuses: write")
        self.assertNotIn("statuses: write", self.release.split("jobs:", 1)[0])
        for name in ("prepare", "build", "publish", "dry-run-summary"):
            self.assertNotIn("statuses: write", job(self.release, name))
        watch = 'gh run watch "$run_id" --exit-status'
        report = 'python3 scripts/report_release_status.py --run-id "$run_id" --sha "$COMMIT" --branch "$BRANCH"'
        self.assertIn(report, staged)
        self.assertLess(staged.index(watch), staged.index(report))

    def test_failed_validation_prevents_publish_and_main_movement_is_refused(self):
        published = job(self.release, "publish")
        self.assertIn("needs: [prepare, build, stage-version]", published)
        self.assertIn("if: ${{ !inputs.dry_run }}", published)
        self.assertIn('"$(git rev-parse HEAD)" != "${{ needs.prepare.outputs.sha }}"', published)
        self.assertIn("exit 1", published)

    def test_publish_pushes_only_the_checked_commit_then_tags_it(self):
        published = job(self.release, "publish")
        self.assertIn("needs.stage-version.outputs.commit", published)
        self.assertIn("needs.stage-version.outputs.branch", published)
        self.assertIn("git fetch origin", published)
        self.assertIn('git rev-parse "refs/remotes/origin/$BRANCH")" != "$COMMIT"', published)
        self.assertIn('git rev-parse "$COMMIT^', published)
        self.assertIn("git merge --ff-only", published)
        self.assertIn("git push origin HEAD:main", published)
        self.assertIn('git tag "$TAG"', published)
        self.assertIn('git push origin "$TAG"', published)
        self.assertIn("git push origin --delete", published)
        self.assertLess(published.index("git push origin HEAD:main"), published.index('git tag "$TAG"'))
        self.assertNotIn("release_version.py apply", published)
        self.assertNotIn("git commit", published)

    def test_dry_run_has_no_staging_or_dispatch_dependency(self):
        summary = job(self.release, "dry-run-summary")
        staged = job(self.release, "stage-version")
        self.assertRegex(self.release, r"dry_run:\n(?:.*\n){0,3}\s+default: true")
        self.assertIn("needs: [prepare, build]", summary)
        self.assertIn("if: ${{ inputs.dry_run }}", summary)
        self.assertNotIn("stage-version", summary)
        self.assertIn("if: ${{ !inputs.dry_run }}", staged)
        self.assertIn("if: ${{ !inputs.dry_run }}", job(self.release, "publish"))

    def test_packaging_filters_foreign_os_binaries_while_desktop_test_keeps_all(self):
        build = job(self.release, "build")
        for expected_bin in ("darwin-arm64", "darwin-x64", "windows-x64", "linux-x64"):
            self.assertIn(f"bin_platform: {expected_bin}", build)
        test_line = next(
            line for line in build.splitlines() if ":composeApp:desktopTest" in line
        )
        package_line = next(
            line
            for line in build.splitlines()
            if "packageReleaseDistributionForCurrentOS" in line
        )
        self.assertNotIn("bundleTargetPlatform", test_line)
        self.assertIn("-PbundleTargetPlatform=", package_line)

    # Regression for v1.0.12, v1.0.13, and v1.0.15 publishing with `body: null`.
    # Notes must live outside `dist/` so `dist/*` uploads and SHA256SUMS.txt only include
    # installers and the tool manifest.
    def test_publish_attaches_generated_release_notes_outside_dist(self):
        published = job(self.release, "publish")
        self.assertIn("python3 scripts/release_notes.py", published)
        self.assertIn("--notes-file", published)
        self.assertNotIn("dist/RELEASE_NOTES", published)
        self.assertIn('RUNNER_TEMP', published)

    # This job has no JDK. It used to run every script test, so once one of them started Gradle
    # (test_gradle_git_hooks) no release could get past it. check.yml runs the full set.
    def test_prepare_runs_only_release_script_tests(self):
        prepare = job(self.release, "prepare")
        patterns = re.findall(r"discover -s scripts -p '([^']+)'", prepare)
        self.assertEqual(patterns, ["test_release_*.py"])
        for path in Path(__file__).parent.glob(patterns[0]):
            if path.name != Path(__file__).name:
                self.assertNotIn("gradlew", path.read_text(), path.name)
        self.assertIn("-p 'test_*.py'", job(self.check, "desktop"))

    def step(self, job_name, name):
        steps = job(self.release, job_name).split("\n      - ")
        return next(step for step in steps if step.startswith(f"name: {name}\n"))

    # The credentials are optional only for dry runs. Any other condition here could publish
    # an unsigned app that macOS refuses to open.
    def test_real_releases_always_sign_macos_and_dry_runs_only_on_request(self):
        build = job(self.release, "build")
        condition = "startsWith(matrix.target, 'macos-') && (!inputs.dry_run || inputs.sign_macos)"
        self.assertIn(f"SIGN_MACOS: ${{{{ {condition} }}}}", build)
        self.assertIn(f"environment: ${{{{ {condition} && 'release-signing' || '' }}}}", build)
        self.assertRegex(self.release, r"sign_macos:\n(?:.*\n){0,3}\s+default: false")
        for name in ("Load the signing certificate", "Sign the bundled FFmpeg",
                     "Sign and check the DMG", "Notarize the DMG"):
            step = self.step("build", name)
            self.assertIn("if: ${{ env.SIGN_MACOS == 'true' }}", step)
            self.assertNotIn("continue-on-error", step)

    def test_signing_steps_run_in_the_only_order_that_works(self):
        build = job(self.release, "build")
        order = [build.index(text) for text in (
            ":composeApp:desktopTest", "keychain-create", "sign-tools",
            "packageReleaseDistributionForCurrentOS", "sign-dmg", "macos_signing.py verify",
            "keychain-delete", "macos_signing.py notarize", "- name: Name the installer",
        )]
        self.assertEqual(order, sorted(order))

    def test_apple_secrets_reach_only_the_steps_that_use_them(self):
        load = self.step("build", "Load the signing certificate")
        notarize = self.step("build", "Notarize the DMG")
        used = set(re.findall(r"secrets\.(\w+)", self.release)) - {"GITHUB_TOKEN"}
        self.assertEqual(used, set(re.findall(r"secrets\.(\w+)", load + notarize)))
        for name in used:
            self.assertEqual(self.release.count(f"secrets.{name}"), 1, name)

    def test_certificate_is_removed_and_log_kept_even_after_a_failure(self):
        for name in ("Remove the signing certificate", "Keep Apple's notarization log"):
            self.assertIn("always() && env.SIGN_MACOS == 'true'", self.step("build", name))

    # The committed manifest has the upstream FFmpeg hashes, not those of the signed copies.
    def test_published_manifest_comes_from_the_signed_builds(self):
        published = job(self.release, "publish")
        self.assertIn("macos_signing.py merge-manifest", published)
        self.assertIn("pattern: signed-tools-*", published)
        self.assertNotIn("cp composeApp/src/desktopMain/resources/bin/manifest.json", published)


if __name__ == "__main__":
    unittest.main()
