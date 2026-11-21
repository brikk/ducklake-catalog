import tempfile
import unittest
from pathlib import Path

from publication_guard import MODULES, PUBLISHED, read_versions, validate_checkout, validate_versions


def manifest(version="0.19.0-SNAPSHOT"):
    return {":": version, **{m: version for m in MODULES},
            **{f"{m}@maven": version for m in PUBLISHED}}


class PublicationGuardTest(unittest.TestCase):
    def test_matching_snapshot_and_stable_versions(self):
        self.assertEqual("0.19.0-SNAPSHOT", validate_versions(manifest(), "snapshot", "refs/heads/main"))
        self.assertEqual("0.19.0", validate_versions(manifest("0.19.0"), "release", "refs/tags/v0.19.0"))

    def test_verification_allows_either_version_family_without_publishing(self):
        for version in ("0.19.0-SNAPSHOT", "0.19.0"):
            self.assertEqual(version, validate_versions(manifest(version), "verify", "refs/pull/12/merge"))

    def test_every_module_and_publication_must_match_root(self):
        for key in manifest():
            if key == ":":
                continue
            with self.subTest(key=key):
                data = manifest()
                data[key] = "0.18.0"
                with self.assertRaisesRegex(ValueError, "mismatch"):
                    validate_versions(data, "snapshot", "refs/heads/main")

    def test_missing_or_extra_modules_and_publications_fail(self):
        for key in manifest():
            with self.subTest(missing=key):
                data = manifest()
                del data[key]
                with self.assertRaises(ValueError):
                    validate_versions(data, "snapshot", "refs/heads/main")
        for key in (":unknown", ":unknown@maven", ":jooq-custom-naming@maven", ":slt-format@"):
            data = manifest()
            data[key] = data[":"]
            with self.assertRaises(ValueError):
                validate_versions(data, "snapshot", "refs/heads/main")

    def test_wrong_channel_ref_or_release_tag_fails(self):
        for channel, version, ref in (
            ("release", "0.19.0-SNAPSHOT", "refs/tags/v0.19.0-SNAPSHOT"),
            ("release", "0.19.0", "refs/heads/main"),
            ("release", "0.19.0", "refs/tags/v0.18.0"),
            ("snapshot", "0.19.0", "refs/heads/main"),
            ("snapshot", "0.19.0-SNAPSHOT", "refs/heads/feature"),
            ("snapshot", "0.19.0-SNAPSHOT", "refs/tags/v0.19.0-SNAPSHOT"),
            ("unknown", "0.19.0", "refs/tags/v0.19.0"),
        ):
            with self.subTest(channel=channel, version=version, ref=ref), self.assertRaises(ValueError):
                validate_versions(manifest(version), channel, ref)

    def test_malformed_version_is_not_a_release(self):
        for version in ("", "unspecified", "0.19", "v0.19.0", "0.19.0 ", "00.19.0", "0.19.0-rc1"):
            with self.subTest(version=version), self.assertRaises(ValueError):
                validate_versions(manifest(version), "verify", "refs/heads/main")

    def test_exact_checkout_and_tag_resolution(self):
        sha = "a" * 40
        self.assertEqual(sha, validate_checkout(sha, sha))
        self.assertEqual(sha, validate_checkout("refs/tags/v0.19.0", sha, sha))
        for revision, actual, resolved in (
            (sha, "b" * 40, None), ("main", sha, None), (sha[:8], sha, None),
            ("refs/tags/v0.19.0", sha, "b" * 40), (sha, "", None),
        ):
            with self.subTest(revision=revision), self.assertRaises(ValueError):
                validate_checkout(revision, actual, resolved)

    def test_manifest_parser_rejects_duplicate_malformed_and_oversize_input(self):
        root = Path("/tmp/opencode")
        root.mkdir(exist_ok=True)
        with tempfile.TemporaryDirectory(dir=root) as directory:
            path = Path(directory) / "versions.tsv"
            for text in (":\t0.19.0\n:\t0.19.0\n", "bad line\n", "\t0.19.0\n", "x" * 65537):
                path.write_text(text)
                with self.assertRaises(ValueError):
                    read_versions(path)
            path.write_text(":\t0.19.0\n")
            self.assertEqual({":": "0.19.0"}, read_versions(path))


if __name__ == "__main__":
    unittest.main()
