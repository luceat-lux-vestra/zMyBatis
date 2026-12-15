#!/usr/bin/env python3
"""Bind early E2E consumers to the independently successful Build artifact."""

from __future__ import annotations

import json
import os
import re
import sys
from pathlib import Path

from verify_candidate_archive import require, validate_candidate_identity, verified_archive


def read_fields(path: Path) -> dict[str, str]:
    require(path.is_file() and not path.is_symlink(), "invalid identity manifest")
    require(path.stat().st_size <= 8192, "oversized identity manifest")
    fields: dict[str, str] = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        key, separator, value = line.partition("=")
        require(bool(separator and key and value and key not in fields), "invalid identity manifest fields")
        fields[key] = value
    return fields


def positive_id(value: str) -> bool:
    return bool(re.fullmatch(r"[1-9][0-9]*", value))


def candidate_env(env: dict[str, str]) -> dict[str, str]:
    sha = env["EXPECTED_HEAD_SHA"]
    require(bool(re.fullmatch(r"[0-9a-f]{40}", sha)), "invalid expected HEAD")
    require(positive_id(env["GITHUB_RUN_ID"]), "invalid run ID")
    return {
        **env,
        "EXPECTED_CANDIDATE_SHA": sha,
        "EXPECTED_CANDIDATE_VERSION": f"0.0.0-validation.sha{sha[:12]}",
        "EXPECTED_ARTIFACT_NAME": f"zmybatis-validation-candidate-{sha}",
    }


def consume(root: Path, java_target: str, env: dict[str, str]) -> dict[str, str]:
    # The manifest digest is provisional until independent Build output is checked by Merge Gate.
    expected = candidate_env(env)
    require(positive_id(env["OBSERVED_CANDIDATE_ARTIFACT_ID"]), "invalid observed artifact ID")
    require(root.is_dir() and not root.is_symlink(), "invalid artifact directory")
    entries = list(root.rglob("*"))
    require(not any(p.is_symlink() for p in entries), "symlink in artifact")
    manifests = [p for p in entries if p.name == "validation-candidate-manifest.txt"]
    require(len(manifests) == 1, "expected one candidate manifest")
    expected["EXPECTED_CANDIDATE_SHA256"] = read_fields(manifests[0])["plugin_sha256"]
    archive = verified_archive(root, java_target, expected)
    return {
        "archive": str(archive),
        "candidate_sha": expected["EXPECTED_CANDIDATE_SHA"],
        "candidate_version": expected["EXPECTED_CANDIDATE_VERSION"],
        "candidate_artifact_name": expected["EXPECTED_ARTIFACT_NAME"],
        "candidate_artifact_id": env["OBSERVED_CANDIDATE_ARTIFACT_ID"],
        "plugin_sha256": expected["EXPECTED_CANDIDATE_SHA256"],
    }


class LaneIdentityError(ValueError):
    """Only constructed from fixed verifier lane/field names and reasons."""


LANES = {
    "e2e-artifact-identity-ordinary": ("e2e-artifact-manifest.txt", "IDEA", "ordinary"),
    "e2e-artifact-identity-restart": ("e2e-artifact-manifest.txt", "IDEA", "restart"),
    "datagrip-e2e-artifact-identity": ("datagrip-e2e-artifact-manifest.txt", "DATAGRIP", None),
}


def verify_gate(root: Path, env: dict[str, str]) -> None:
    expected = candidate_env(env)
    # Never replace these producer outputs with the consumer's observed values.
    for key in ("EXPECTED_CANDIDATE_SHA", "EXPECTED_CANDIDATE_VERSION", "EXPECTED_ARTIFACT_NAME"):
        require(env[key] == expected[key], "Build identity is not the expected HEAD")
    validate_candidate_identity(expected)
    require(positive_id(env["EXPECTED_CANDIDATE_ARTIFACT_ID"]), "invalid Build artifact ID")
    require(positive_id(env["EXPECTED_JAVA_MAJOR"]), "invalid Java major")
    require(bool(re.fullmatch(r"[0-9a-f]{40}", env["GITHUB_SHA"])), "invalid workflow SHA")
    require(root.is_dir() and not root.is_symlink(), "invalid identity directory")
    require({p.name for p in root.iterdir()} == set(LANES), "missing or extra identity lane")
    common = {
        "tested_commit": expected["EXPECTED_CANDIDATE_SHA"],
        "workflow_sha": env["GITHUB_SHA"],
        "workflow_run_id": env["GITHUB_RUN_ID"],
        "candidate_version": expected["EXPECTED_CANDIDATE_VERSION"],
        "candidate_artifact_name": expected["EXPECTED_ARTIFACT_NAME"],
        "candidate_artifact_id": env["EXPECTED_CANDIDATE_ARTIFACT_ID"],
        "java_target": env["EXPECTED_JAVA_MAJOR"],
        "plugin_sha256": env["EXPECTED_CANDIDATE_SHA256"],
    }
    archive_names: set[str] = set()
    for name, (filename, host, lane) in LANES.items():
        directory = root / name
        def lane_require(condition: bool, reason: str) -> None:
            if not condition:
                raise LaneIdentityError(f"{name}: {reason}")

        lane_require(directory.is_dir() and not directory.is_symlink(), "invalid lane directory")
        lane_require({p.name for p in directory.iterdir()} == {filename}, "invalid lane contents")
        try:
            fields = read_fields(directory / filename)
        except (ValueError, OSError, UnicodeError):
            raise LaneIdentityError(f"{name}: invalid identity manifest") from None
        observed = {**common, "host": host}
        if lane is not None:
            observed["idea_lane"] = lane
        lane_require(set(fields) == set(observed) | {"ide_release", "plugin_artifact"}, "unexpected identity fields")
        for key, value in observed.items():
            lane_require(fields[key] == value, f"mismatch in {key}")
        lane_require(bool(re.fullmatch(r"[0-9]+(?:\.[0-9]+)+", fields["ide_release"])), "invalid ide_release")
        artifact = fields["plugin_artifact"]
        lane_require(Path(artifact).name == artifact and artifact.endswith(f"-{common['candidate_version']}.zip"),
                     "invalid plugin_artifact")
        archive_names.add(artifact)
    require(len(archive_names) == 1, "lanes disagree on candidate ZIP filename")


def main() -> None:
    env = dict(os.environ)
    if len(sys.argv) == 4 and sys.argv[1] == "consume":
        print(json.dumps(consume(Path(sys.argv[2]), sys.argv[3], env)))
    elif len(sys.argv) == 3 and sys.argv[1] == "gate":
        verify_gate(Path(sys.argv[2]), env)
        print("E2E_OVERLAP_IDENTITY_PASS lanes=3")
    else:
        raise ValueError("usage: verify_e2e_overlap_identity.py consume <directory> <java-major> | gate <directory>")


if __name__ == "__main__":
    try:
        main()
    except LaneIdentityError as exc:
        # This exception contains only verifier-owned constants, never manifest values.
        raise SystemExit(f"E2E overlap identity rejected: {exc}") from None
    except (ValueError, KeyError, OSError, UnicodeError) as exc:
        # Manifest content is untrusted; do not echo arbitrary values into workflow logs.
        raise SystemExit(f"E2E overlap identity rejected: {type(exc).__name__}") from None
