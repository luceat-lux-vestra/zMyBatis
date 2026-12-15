"""Run the actual shell rendezvous with deterministic fake GitHub responses."""
import hashlib
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
SHA = "a" * 40
VERSION = f"0.0.0-validation.sha{SHA[:12]}"
NAME = f"zmybatis-validation-candidate-{SHA}"

FAKE_GH = """#!/usr/bin/env python3
import json, os, shutil, sys, time
from pathlib import Path
args = sys.argv[1:]
state = Path(os.environ["FAKE_STATE"])
mode = os.environ["FAKE_MODE"]
if args[0] == "api" and "/artifacts?" in args[-1]:
    count = int(state.read_text()) if state.exists() else 0
    state.write_text(str(count + 1))
    if mode == "blocked":
        time.sleep(30)
    available = mode in ("ready", "download-blocked") or (mode == "race" and count > 0)
    artifact = {"name": os.environ["FAKE_NAME"], "id": 123, "expired": False}
    print(json.dumps({"artifacts": [artifact] if available else []}))
elif args[0] == "api" and "/jobs?" in args[-1]:
    print(json.dumps({"jobs": [{"name": "Build", "status": "completed",
          "conclusion": "failure" if mode == "failed" else "success"}]}))
elif args[:2] == ["run", "download"]:
    if mode == "download-blocked":
        time.sleep(30)
    shutil.copytree(os.environ["FAKE_FIXTURE"], args[args.index("--dir") + 1], dirs_exist_ok=True)
else:
    raise SystemExit("unexpected fake gh request")
"""


class RendezvousTest(unittest.TestCase):
    def run_case(self, mode, budget):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            bin_dir = root / "bin"
            bin_dir.mkdir()
            gh = bin_dir / "gh"
            gh.write_text(FAKE_GH, encoding="utf-8")
            gh.chmod(0o755)
            git = bin_dir / "git"
            git.write_text(f"#!/bin/sh\nprintf '%s\\n' '{SHA}'\n", encoding="utf-8")
            git.chmod(0o755)
            policy = root / "policy"
            (policy / "scripts").mkdir(parents=True)
            (policy / "workflow-policy").mkdir()
            resolver = policy / "scripts/resolve-e2e-candidate.sh"
            shutil.copyfile(REPO / ".github/scripts/resolve-e2e-candidate.sh", resolver)
            for name in ("verify_candidate_archive.py", "verify_e2e_overlap_identity.py"):
                shutil.copyfile(REPO / ".github/workflow-policy" / name, policy / "workflow-policy" / name)
            product = root / "old-head-without-policy"
            product.mkdir()
            fixture = root / "fixture"
            fixture.mkdir()
            zipname = f"plugin-{VERSION}.zip"
            data = b"test candidate"
            (fixture / zipname).write_bytes(data)
            (fixture / "validation-candidate-manifest.txt").write_text(
                f"candidate_sha={SHA}\ncandidate_version={VERSION}\njava_target=25\n"
                f"plugin_artifact={zipname}\nplugin_sha256={hashlib.sha256(data).hexdigest()}\n"
                "workflow_run_id=456\n", encoding="utf-8",
            )
            env = {**os.environ, "PATH": f"{bin_dir}:{os.environ['PATH']}",
                   "RUNNER_TEMP": str(root), "EXPECTED_HEAD_SHA": SHA,
                   "EXPECTED_JAVA_MAJOR": "25", "GITHUB_REPOSITORY": "example/repo",
                   "GITHUB_RUN_ID": "456", "GITHUB_RUN_ATTEMPT": "1",
                   "FAKE_STATE": str(root / "state"), "FAKE_MODE": mode,
                   "FAKE_NAME": NAME, "FAKE_FIXTURE": str(fixture)}
            return subprocess.run(
                ["bash", "-c", 'set -euo pipefail; java_target=25; '
                 'source "$1" "$2"; '
                 'printf "RESOLVED=%s\\n" "$candidate_artifact_id"', "test", str(resolver), str(budget)],
                cwd=product, env=env, capture_output=True, text=True, timeout=15,
            )

    def test_ready_and_publication_race(self):
        for mode in ("ready", "race"):
            with self.subTest(mode=mode):
                result = self.run_case(mode, 10)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn("RESOLVED=123", result.stdout)

    def test_failed_build(self):
        result = self.run_case("failed", 10)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Build failed without publishing", result.stdout)

    def test_stalled_lookup_and_download_share_deadline(self):
        for mode in ("blocked", "download-blocked"):
            with self.subTest(mode=mode):
                result = self.run_case(mode, 2)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("request failed or timed out", result.stderr)


if __name__ == "__main__":
    unittest.main()
