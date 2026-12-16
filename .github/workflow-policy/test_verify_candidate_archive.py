#!/usr/bin/env python3
"""Negative controls for candidate verifier source and artifact identity."""

import hashlib
import subprocess
import tempfile
import unittest
from contextlib import chdir
from pathlib import Path
from unittest.mock import patch

from verify_candidate_archive import select_mode, verified_archive


class CandidateVerifierTest(unittest.TestCase):
    def setUp(self):
        self.sha = "a" * 40
        self.base = "b" * 40
        self.merge = "c" * 40
        self.version = f"0.0.0-validation.sha{self.sha[:12]}"
        self.env = {
            "EXPECTED_HEAD_SHA": self.sha,
            "EXPECTED_BASE_SHA": self.base,
            "EXPECTED_CANDIDATE_SHA": self.sha,
            "EXPECTED_CANDIDATE_VERSION": self.version,
            "EXPECTED_ARTIFACT_NAME": f"zmybatis-validation-candidate-{self.sha}",
            "EXPECTED_CANDIDATE_SHA256": hashlib.sha256(b"archive").hexdigest(),
            "EXPECTED_JAVA_MAJOR": "25",
            "GITHUB_SHA": self.merge,
            "GITHUB_EVENT_NAME": "pull_request",
            "GITHUB_RUN_ID": "123",
        }

    def test_equal_merge_tree_reuses_candidate(self):
        with patch("verify_candidate_archive.git", side_effect=[
            self.merge, f"{self.base} {self.sha}", "tree-a", "tree-a"
        ]) as git:
            self.assertEqual(select_mode(self.env), "reuse")
            git.assert_any_call("rev-parse", f"{self.sha}^{{tree}}")

    def test_different_merge_tree_preserves_original_verifier(self):
        with patch("verify_candidate_archive.git", side_effect=[
            self.merge, f"{self.base} {self.sha}", "tree-b", "tree-a"
        ]):
            self.assertEqual(select_mode(self.env), "synthetic")

    def test_real_shallow_merge_checkout_selects_by_tree(self):
        for divergent in (False, True):
            with self.subTest(divergent=divergent), tempfile.TemporaryDirectory() as tmp:
                source = Path(tmp) / "source"
                checkout = Path(tmp) / "checkout"
                source.mkdir()

                def git(*args):
                    return subprocess.check_output(
                        ["git", "-c", "user.name=Candidate Test", "-c", "user.email=test@example.invalid",
                         "-c", "commit.gpgsign=false", *args],
                        cwd=source, text=True, stderr=subprocess.STDOUT,
                    ).strip()

                git("init", "--initial-branch=main")
                git("commit", "--allow-empty", "-m", "initial")
                git("switch", "-c", "candidate")
                (source / "candidate.txt").write_text("candidate", encoding="utf-8")
                git("add", "candidate.txt")
                git("commit", "-m", "candidate")
                head = git("rev-parse", "HEAD")
                git("switch", "main")
                if divergent:
                    (source / "base.txt").write_text("base", encoding="utf-8")
                    git("add", "base.txt")
                    git("commit", "-m", "advance base")
                base = git("rev-parse", "HEAD")
                git("merge", "--no-ff", "--no-edit", "candidate")
                merge = git("rev-parse", "HEAD")
                git("clone", "--depth", "2", "--branch", "main", source.as_uri(), str(checkout))
                env = {
                    **self.env,
                    "EXPECTED_HEAD_SHA": head,
                    "EXPECTED_BASE_SHA": base,
                    "EXPECTED_CANDIDATE_SHA": head,
                    "EXPECTED_CANDIDATE_VERSION": f"0.0.0-validation.sha{head[:12]}",
                    "EXPECTED_ARTIFACT_NAME": f"zmybatis-validation-candidate-{head}",
                    "GITHUB_SHA": merge,
                }
                with chdir(checkout):
                    self.assertEqual(select_mode(env), "synthetic" if divergent else "reuse")

    def test_bad_checkout_or_parents_rejected(self):
        for values in ([self.sha], [self.merge, f"{self.sha} {self.base}"]):
            with self.subTest(values=values), patch("verify_candidate_archive.git", side_effect=values):
                with self.assertRaises(ValueError):
                    select_mode(self.env)

    def test_wrong_candidate_identity_rejected(self):
        for key, value, message in (
            ("EXPECTED_CANDIDATE_SHA", self.base, "Build candidate is not the expected HEAD"),
            ("EXPECTED_CANDIDATE_VERSION", "0.0.0-dev", "invalid candidate version"),
            ("EXPECTED_ARTIFACT_NAME", "another-artifact", "invalid candidate artifact name"),
            ("EXPECTED_CANDIDATE_SHA256", "bad", "invalid candidate digest"),
        ):
            with self.subTest(key=key), patch("verify_candidate_archive.git") as git:
                with self.assertRaisesRegex(ValueError, message):
                    select_mode({**self.env, key: value})
                git.assert_not_called()

    def test_manual_requires_exact_checkout(self):
        for event in ("push", "workflow_dispatch"):
            env = {**self.env, "GITHUB_EVENT_NAME": event, "GITHUB_SHA": self.sha}
            with patch("verify_candidate_archive.git", side_effect=[self.sha, "tree-a", "tree-a"]):
                self.assertEqual(select_mode(env), "reuse")
            with patch("verify_candidate_archive.git", return_value=self.merge):
                with self.assertRaisesRegex(ValueError, "non-PR verifier checkout is not the Build candidate"):
                    select_mode({**env, "GITHUB_SHA": self.merge})

    def create_artifact(self, root):
        archive = root / f"plugin-{self.version}.zip"
        archive.write_bytes(b"archive")
        manifest = root / "validation-candidate-manifest.txt"
        manifest.write_text(
            f"candidate_sha={self.sha}\ncandidate_version={self.version}\njava_target=25\n"
            f"plugin_artifact={archive.name}\nplugin_sha256={self.env['EXPECTED_CANDIDATE_SHA256']}\n"
            "workflow_run_id=123\n", encoding="utf-8"
        )
        return archive, manifest

    def test_artifact_integrity(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            archive, manifest = self.create_artifact(root)
            self.assertEqual(verified_archive(root, "25", self.env), archive.resolve())
            with self.assertRaises(ValueError):
                verified_archive(root, "21", self.env)
            original = manifest.read_text()
            for changed in (
                original.replace("workflow_run_id=123", "workflow_run_id=124"),
                original + f"candidate_sha={self.sha}\n",
                original.replace("java_target=25", "java_target=21"),
                original.replace(archive.name, "wrong.zip"),
            ):
                manifest.write_text(changed)
                with self.assertRaises(ValueError):
                    verified_archive(root, "25", self.env)
            manifest.write_text(original)
            extra = root / "other.zip"
            extra.write_bytes(b"other")
            with self.assertRaises(ValueError):
                verified_archive(root, "25", self.env)
            extra.unlink()
            archive.write_bytes(b"tampered")
            with self.assertRaises(ValueError):
                verified_archive(root, "25", self.env)

    def test_symlink_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            archive, _ = self.create_artifact(root)
            (root / "link").symlink_to(archive)
            with self.assertRaises(ValueError):
                verified_archive(root, "25", self.env)


if __name__ == "__main__":
    unittest.main()
