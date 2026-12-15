"""Positive and negative controls for the independent early-consumer identity gate."""
import hashlib
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from verify_e2e_overlap_identity import LANES, consume, verify_gate


class E2EOverlapIdentityTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.sha = "a" * 40
        self.version = f"0.0.0-validation.sha{self.sha[:12]}"
        self.name = f"zmybatis-validation-candidate-{self.sha}"
        self.zipname = f"zMyBatis-{self.version}.zip"
        self.digest = hashlib.sha256(b"candidate bytes").hexdigest()
        self.env = {
            "EXPECTED_HEAD_SHA": self.sha, "EXPECTED_CANDIDATE_SHA": self.sha,
            "EXPECTED_CANDIDATE_VERSION": self.version,
            "EXPECTED_ARTIFACT_NAME": self.name,
            "EXPECTED_CANDIDATE_SHA256": self.digest,
            "EXPECTED_CANDIDATE_ARTIFACT_ID": "123", "OBSERVED_CANDIDATE_ARTIFACT_ID": "123",
            "GITHUB_RUN_ID": "456", "GITHUB_SHA": "b" * 40, "EXPECTED_JAVA_MAJOR": "25",
        }
        self.candidate = self.root / "candidate"
        self.candidate.mkdir()
        (self.candidate / self.zipname).write_bytes(b"candidate bytes")
        self.manifest = self.candidate / "validation-candidate-manifest.txt"
        self.fields = {
            "candidate_sha": self.sha, "candidate_version": self.version, "java_target": "25",
            "plugin_artifact": self.zipname, "plugin_sha256": self.digest, "workflow_run_id": "456",
        }
        self.write(self.manifest, self.fields)
        self.identities = self.root / "identities"
        self.identities.mkdir()
        self.lane_paths = {}
        self.lane_fields = {}
        for name, (filename, host, lane) in LANES.items():
            path = self.identities / name / filename
            path.parent.mkdir()
            fields = {
                "tested_commit": self.sha, "workflow_sha": self.env["GITHUB_SHA"], "workflow_run_id": "456",
                "candidate_version": self.version, "candidate_artifact_name": self.name,
                "candidate_artifact_id": "123", "java_target": "25", "plugin_sha256": self.digest,
                "host": host, "ide_release": "2026.3.0.1", "plugin_artifact": self.zipname,
            }
            if lane is not None:
                fields["idea_lane"] = lane
            self.lane_paths[name], self.lane_fields[name] = path, fields
            self.write(path, fields)

    @staticmethod
    def write(path, fields):
        path.write_text("".join(f"{k}={v}\n" for k, v in fields.items()), encoding="utf-8")

    def test_positive_consume_and_gate(self):
        result = consume(self.candidate, "25", self.env)
        self.assertEqual(result["plugin_sha256"], self.digest)
        self.assertEqual(result["candidate_artifact_id"], "123")
        verify_gate(self.identities, self.env)

    def test_reject_candidate_manifest_and_archive_mismatch(self):
        for key, value in (
            ("candidate_sha", "c" * 40), ("candidate_version", "0.0.0-dev"),
            ("java_target", "24"), ("workflow_run_id", "789"),
            ("plugin_sha256", "0" * 64), ("plugin_artifact", "other.zip"),
        ):
            with self.subTest(key=key):
                self.write(self.manifest, {**self.fields, key: value})
                with self.assertRaises(ValueError):
                    consume(self.candidate, "25", self.env)
        self.write(self.manifest, self.fields)
        (self.candidate / self.zipname).write_bytes(b"changed")
        with self.assertRaises(ValueError):
            consume(self.candidate, "25", self.env)

    def test_reject_lane_mismatch(self):
        name = "e2e-artifact-identity-restart"
        for key, value in (
            ("candidate_artifact_id", "999"), ("plugin_sha256", "0" * 64),
            ("tested_commit", "c" * 40), ("workflow_run_id", "789"),
            ("workflow_sha", "d" * 40), ("candidate_version", "0.0.0-dev"),
            ("candidate_artifact_name", "another"), ("java_target", "24"),
            ("host", "DATAGRIP"), ("idea_lane", "ordinary"), ("ide_release", "invalid"),
            ("plugin_artifact", "other-" + self.version + ".zip"),
        ):
            with self.subTest(key=key):
                self.write(self.lane_paths[name], {**self.lane_fields[name], key: value})
                with self.assertRaises(ValueError):
                    verify_gate(self.identities, self.env)
        self.write(self.lane_paths[name], self.lane_fields[name])
        verify_gate(self.identities, self.env)

    def test_cli_reports_safe_lane_and_field_without_value(self):
        lane = "e2e-artifact-identity-restart"
        untrusted = "UNTRUSTED-MANIFEST-VALUE"
        self.write(self.lane_paths[lane], {**self.lane_fields[lane], "plugin_sha256": untrusted})
        script = Path(__file__).with_name("verify_e2e_overlap_identity.py")
        result = subprocess.run(
            [sys.executable, str(script), "gate", str(self.identities)],
            env={**os.environ, **self.env}, capture_output=True, text=True, check=False,
        )
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(f"{lane}: mismatch in plugin_sha256", result.stderr)
        self.assertNotIn(untrusted, result.stdout + result.stderr)

    def test_reject_duplicate_and_missing_lane_fields(self):
        name = "e2e-artifact-identity-ordinary"
        path = self.lane_paths[name]
        path.write_text(path.read_text() + "host=IDEA\n", encoding="utf-8")
        with self.assertRaises(ValueError):
            verify_gate(self.identities, self.env)
        path.unlink()
        with self.assertRaises(ValueError):
            verify_gate(self.identities, self.env)

    def test_reject_producer_consumer_agreement_on_wrong_head(self):
        with self.assertRaises(ValueError):
            verify_gate(self.identities, {**self.env, "EXPECTED_CANDIDATE_SHA": "c" * 40})

    def test_reject_extra_identity_file_and_symlink(self):
        path = self.lane_paths["datagrip-e2e-artifact-identity"]
        extra = path.parent / "extra.txt"
        extra.write_text("unexpected")
        with self.assertRaises(ValueError):
            verify_gate(self.identities, self.env)
        extra.unlink()
        copy = self.root / "copied-manifest"
        copy.write_text(path.read_text())
        path.unlink()
        path.symlink_to(copy)
        with self.assertRaises(ValueError):
            verify_gate(self.identities, self.env)


if __name__ == "__main__":
    unittest.main()
