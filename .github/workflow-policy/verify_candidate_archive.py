#!/usr/bin/env python3
"""Preserve merge-tree verification and authenticate the exact Build ZIP."""

from __future__ import annotations

import hashlib
import os
import re
import subprocess
import sys
from pathlib import Path


def require(condition: bool, message: str) -> None:
    if not condition:
        raise ValueError(message)


def git(*args: str) -> str:
    return subprocess.check_output(["git", *args], text=True).strip()


def validate_candidate_identity(env: dict[str, str]) -> None:
    sha = env["EXPECTED_CANDIDATE_SHA"]
    require(bool(re.fullmatch(r"[0-9a-f]{40}", sha)), "invalid candidate SHA")
    require(sha == env["EXPECTED_HEAD_SHA"], "Build candidate is not the expected HEAD")
    require(env["EXPECTED_CANDIDATE_VERSION"] == f"0.0.0-validation.sha{sha[:12]}",
            "invalid candidate version")
    require(env["EXPECTED_ARTIFACT_NAME"] == f"zmybatis-validation-candidate-{sha}",
            "invalid candidate artifact name")
    require(bool(re.fullmatch(r"[0-9a-f]{64}", env["EXPECTED_CANDIDATE_SHA256"])),
            "invalid candidate digest")


def select_mode(env: dict[str, str]) -> str:
    validate_candidate_identity(env)
    checked_out = git("rev-parse", "HEAD")
    require(checked_out == env["GITHUB_SHA"], "unexpected verifier checkout")
    sha = env["EXPECTED_CANDIDATE_SHA"]
    event = env["GITHUB_EVENT_NAME"]
    if event == "pull_request":
        base = env["EXPECTED_BASE_SHA"]
        require(bool(re.fullmatch(r"[0-9a-f]{40}", base)), "invalid base SHA")
        require(git("show", "-s", "--format=%P", "HEAD").split() == [base, sha],
                "unexpected synthetic merge parents")
    elif event in ("workflow_dispatch", "push"):
        require(checked_out == sha, "non-PR verifier checkout is not the Build candidate")
    else:
        raise ValueError(f"unsupported verifier event: {event}")
    return "reuse" if git("rev-parse", "HEAD^{tree}") == git("rev-parse", f"{sha}^{{tree}}") else "synthetic"


def verified_archive(root: Path, java_target: str, env: dict[str, str]) -> Path:
    validate_candidate_identity(env)
    expected_java = env["EXPECTED_JAVA_MAJOR"]
    require(bool(re.fullmatch(r"[1-9][0-9]*", expected_java)) and java_target == expected_java,
            "unexpected verifier Java major")
    require(root.is_dir() and not root.is_symlink(), "invalid artifact directory")
    entries = list(root.rglob("*"))
    require(not any(p.is_symlink() for p in entries), "symlink in artifact")
    files = [p for p in entries if p.is_file()]
    manifests = [p for p in files if p.name == "validation-candidate-manifest.txt"]
    archives = [p for p in files if p.suffix == ".zip"]
    require(len(files) == 2 and len(manifests) == len(archives) == 1,
            "expected exactly one manifest and one ZIP")
    manifest, archive = manifests[0], archives[0]
    fields = {}
    for line in manifest.read_text(encoding="utf-8").splitlines():
        key, separator, value = line.partition("=")
        require(bool(separator and key and key not in fields), "invalid or duplicate manifest key")
        fields[key] = value
    expected = {
        "candidate_sha": env["EXPECTED_CANDIDATE_SHA"],
        "candidate_version": env["EXPECTED_CANDIDATE_VERSION"],
        "java_target": expected_java,
        "plugin_artifact": archive.name,
        "plugin_sha256": env["EXPECTED_CANDIDATE_SHA256"],
        "workflow_run_id": env["GITHUB_RUN_ID"],
    }
    require(fields == expected, "artifact manifest mismatch")
    require(archive.name.endswith(f"-{expected['candidate_version']}.zip"),
            "ZIP filename does not include candidate version")
    with archive.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    require(digest == expected["plugin_sha256"], "artifact digest mismatch")
    return archive.resolve(strict=True)


def main() -> None:
    env = dict(os.environ)
    if sys.argv[1:] == ["select"]:
        print(select_mode(env))
    elif len(sys.argv) == 4 and sys.argv[1] == "archive":
        print(verified_archive(Path(sys.argv[2]), sys.argv[3], env))
    else:
        raise ValueError("usage: verify_candidate_archive.py select | archive <directory> <java-major>")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, OSError, subprocess.CalledProcessError) as exc:
        raise SystemExit(f"candidate verifier: {exc}") from exc
