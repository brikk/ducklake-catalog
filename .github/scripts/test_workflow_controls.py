"""Source-level workflow graph invariants; no workflow dispatch or publication."""
import unittest
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]


def workflow(name):
    return yaml.load((ROOT / ".github/workflows" / name).read_text(), Loader=yaml.BaseLoader)


class WorkflowControlsTest(unittest.TestCase):
    def test_both_publishers_require_successful_exact_revision_verification(self):
        for file, job, channel in (
            ("publish-snapshot.yml", "publish-snapshot", "snapshot"),
            ("publish-release.yml", "publish-release", "release"),
        ):
            with self.subTest(workflow=file):
                data = workflow(file)
                verify = data["jobs"]["verify"]
                publish = data["jobs"][job]
                self.assertEqual("./.github/workflows/verify.yml", verify["uses"])
                self.assertEqual(channel, verify["with"]["publication_channel"])
                self.assertEqual("true", verify["with"]["full_corpus"])
                self.assertEqual("verify", publish["needs"])
                self.assertIn("needs.verify.result == 'success'", publish["if"])
                checkout = next(s for s in publish["steps"] if s.get("uses") == "actions/checkout@v7")
                self.assertEqual("${{ needs.verify.outputs.verified_sha }}", checkout["with"]["ref"])
                steps = publish["steps"]
                guard = next(i for i, s in enumerate(steps) if "Revalidate" in s.get("name", ""))
                upload = next(i for i, s in enumerate(steps) if "publishToMavenCentral" in s.get("run", ""))
                self.assertLess(guard, upload)
                self.assertIn('checkout --revision "$VERIFIED_SHA"', steps[guard]["run"])
                self.assertIn(f"--channel {channel}", steps[guard]["run"])
                self.assertEqual("${{ needs.verify.outputs.verified_sha }}", steps[guard]["env"]["VERIFIED_SHA"])
                self.assertNotIn("secrets", verify)
                self.assertEqual("false", data["concurrency"]["cancel-in-progress"])

    def test_release_manual_dispatch_requires_an_explicit_tag(self):
        data = workflow("publish-release.yml")
        self.assertEqual("true", data["on"]["workflow_dispatch"]["inputs"]["release_tag"]["required"])
        for name in ("revision", "publication_ref"):
            self.assertIn("refs/tags/{0}", data["jobs"]["verify"]["with"][name])
            self.assertIn("inputs.release_tag", data["jobs"]["verify"]["with"][name])
        self.assertTrue(data["jobs"]["verify"]["with"]["revision"].endswith("|| github.sha }}"))
        self.assertIn("inputs.release_tag", data["concurrency"]["group"])
        publish = data["jobs"]["publish-release"]
        checkout = next(s for s in publish["steps"] if s.get("uses") == "actions/checkout@v7")
        self.assertEqual("0", checkout["with"]["fetch-depth"])
        guard = next(s for s in publish["steps"] if "Revalidate" in s.get("name", ""))
        self.assertIn('checkout --revision "$PUBLICATION_REF" --actual "$VERIFIED_SHA"', guard["run"])

    def test_verification_checks_out_requested_revision_and_emits_only_after_checks(self):
        data = workflow("verify.yml")
        self.assertEqual("true", data["on"]["workflow_call"]["inputs"]["revision"]["required"])
        job = data["jobs"]["check"]
        steps = job["steps"]
        self.assertEqual("${{ inputs.revision }}", steps[0]["with"]["ref"])
        self.assertEqual("true", steps[0]["with"]["submodules"])
        proof = next(i for i, s in enumerate(steps) if s.get("id") == "verified")
        self.assertNotIn("if", steps[proof])  # Never emit proof on failure with always().
        for command in ("./gradlew check", "-Pducklake.quack.java=17", "-Pducklake.quack.java=25",
                        "-Dducklake.corpus.dirs=all"):
            self.assertLess(next(i for i, s in enumerate(steps) if command in s.get("run", "")), proof)
        self.assertEqual("${{ steps.verified.outputs.sha }}", job["outputs"]["verified_sha"])
        self.assertFalse(any("publishToMavenCentral" in s.get("run", "") for s in steps))
        self.assertEqual("read", data["permissions"]["contents"])

    def test_normal_ci_uses_the_same_required_verification(self):
        check = workflow("ci.yml")["jobs"]["check"]
        self.assertEqual("./.github/workflows/verify.yml", check["uses"])
        self.assertEqual("${{ github.sha }}", check["with"]["revision"])

    def test_time24_exception_is_only_for_the_019_release(self):
        steps = workflow("verify.yml")["jobs"]["check"]["steps"]
        full = next(s for s in steps if "-Dducklake.corpus.dirs=all" in s.get("run", ""))
        self.assertEqual("${{ inputs.publication_channel == 'release' && inputs.publication_ref == 'refs/tags/v0.19.0' }}",
                         full["env"]["TIME24_019"])
        self.assertIn('-Dducklake.release.time24="$TIME24_019"', full["run"])

    def test_pushes_cannot_cancel_nightly_or_manual_exhaustive_ci(self):
        concurrency = workflow("ci.yml")["concurrency"]
        self.assertIn("github.event_name", concurrency["group"])
        self.assertIn("inputs.full_corpus", concurrency["group"])
        self.assertEqual("${{ github.event_name == 'push' || github.event_name == 'pull_request' }}",
                         concurrency["cancel-in-progress"])

    def test_deployment_recovery_cannot_bypass_verification_by_id(self):
        data = workflow("publish-pending-deployment.yml")
        action = data["on"]["workflow_dispatch"]["inputs"]["action"]
        self.assertEqual("status", action["default"])
        self.assertEqual(["status", "drop"], action["options"])
        steps = data["jobs"]["drive-deployment"]["steps"]
        self.assertIn('status|drop)', steps[0]["run"])
        self.assertNotIn("secrets.", str(steps[0]))
        self.assertNotIn("publish)", steps[1]["run"])
        self.assertNotIn("sleep ", steps[1]["run"])


if __name__ == "__main__":
    unittest.main()
