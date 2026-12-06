#!/usr/bin/env python3
"""Shadow policy only. Callers must supply independently trusted metadata/evidence.

Never use these decisions to skip an existing required job until cutover.
"""
from __future__ import annotations

import re
from dataclasses import dataclass

SHA = re.compile(r"[0-9a-f]{40}")
DIGEST = re.compile(r"[0-9a-f]{64}")
EXTENDED = frozenset({"idea-restart-scram", "idea-large-project"})
# Explicitly isolated, non-packaged test source roots; not shared E2E fixtures.
TEST_ROOTS = ("core/src/test/kotlin/", "mybatis-engine/src/test/kotlin/")


@dataclass(frozen=True)
class Scope:
    required: frozenset[str]
    reason: str


def safe_path(path: object) -> bool:
    if not isinstance(path, str) or not re.fullmatch(r"[A-Za-z0-9_. /-]+", path):
        return False
    if any(part in {"", ".", ".."} for part in path.split("/")):
        return False
    return path == "README.md" or (path.endswith(".kt") and path.startswith(TEST_ROOTS))


def classify(*, event: str, trusted_complete: bool, expected_count: int,
             files: object) -> Scope:
    if event != "pull_request":
        return Scope(EXTENDED, "non-pr-requires-all")
    if (trusted_complete is not True or type(expected_count) is not int or expected_count <= 0
            or not isinstance(files, list) or len(files) != expected_count):
        return Scope(EXTENDED, "unknown-or-incomplete-change-set")
    seen = set()
    for record in files:
        if not isinstance(record, dict):
            return Scope(EXTENDED, "malformed-change")
        status, path = record.get("status"), record.get("filename")
        if status not in ("added", "modified", "removed", "renamed") or not safe_path(path):
            return Scope(EXTENDED, "unproven-isolation")
        if path in seen:
            return Scope(EXTENDED, "duplicate-path")
        seen.add(path)
        if status == "renamed":
            old = record.get("previous_filename")
            if not safe_path(old) or old in seen:
                return Scope(EXTENDED, "unproven-rename")
            seen.add(old)
        elif "previous_filename" in record:
            return Scope(EXTENDED, "unexpected-rename-metadata")
    return Scope(frozenset(), "isolated-nonpackaged-test-or-readme")


def require_extended_evidence(*, expected_sha: str, expected_version: str,
                              expected_digest: str, required: frozenset[str],
                              trusted_run_ids: frozenset[int], records: object) -> None:
    """Validate normalized records only after independent run/artifact attestation.

    trusted_run_ids is provided by the eventual trusted collector, not by the
    candidate. This function does not attest GitHub runs or artifact bytes.
    """
    if (not isinstance(expected_sha, str) or not SHA.fullmatch(expected_sha)
            or not isinstance(expected_version, str) or not expected_version.strip()
            or not isinstance(expected_digest, str) or not DIGEST.fullmatch(expected_digest)
            or not isinstance(required, frozenset) or not required <= EXTENDED
            or not isinstance(records, list) or not isinstance(trusted_run_ids, frozenset)):
        raise ValueError("invalid qualification expectation")
    observed = set()
    for item in records:
        if not isinstance(item, dict):
            raise ValueError("malformed qualification record")
        claim, run_id = item.get("claim"), item.get("run_id")
        if (not isinstance(claim, str) or claim not in required or claim in observed
                or type(run_id) is not int or run_id <= 0 or run_id not in trusted_run_ids
                or item.get("mode") != "EXTENDED" or item.get("host") != "IDEA"
                or item.get("source_sha") != expected_sha or item.get("version") != expected_version
                or item.get("archive_sha256") != expected_digest or item.get("result") != "PASS"):
            raise ValueError("invalid, duplicate or wrong-candidate qualification")
        observed.add(claim)
    if observed != required:
        raise ValueError("missing required qualification")
