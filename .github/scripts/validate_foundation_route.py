#!/usr/bin/env python3
"""Fail closed before expensive E2E setup; only manual diagnostics can select a host."""
import os
import re
import subprocess
import sys
import unittest
from pathlib import Path


def validate(event, caller, host, scenarios, expected_sha, actual_sha, workflow_sha):
    if not host:
        if scenarios or expected_sha:
            raise ValueError("Routine execution cannot accept diagnostic selection or SHA")
        return
    if event != "workflow_dispatch" or not re.fullmatch(r"[^/]+/[^/]+/\.github/workflows/e2e-main\.yml@refs/heads/.+", caller):
        raise ValueError("Targeted execution requires the manual E2E branch workflow")
    if host not in {"IDEA", "DATAGRIP"}:
        raise ValueError("Invalid diagnostic host")
    if not re.fullmatch(r"[0-9a-f]{40}", expected_sha) or expected_sha != actual_sha or expected_sha != workflow_sha:
        raise ValueError("Targeted execution requires matching expected, checkout and dispatch SHA")
    ids = scenarios.split(",")
    if not all(re.fullmatch(r"[a-z][a-z0-9-]*", item) for item in ids) or len(ids) != len(set(ids)):
        raise ValueError("Explicit unique comma-separated scenario IDs required")


def verify_report(log, host, scenarios, version, archive_sha):
    prefix = "ZMYBATIS_FOUNDATION_DIAGNOSTIC "
    lines = [line.strip() for line in log.splitlines() if line.strip().startswith(prefix)]
    if len(lines) != 1:
        raise ValueError("Missing or duplicate targeted terminal report")
    pairs = [part.split("=", 1) for part in lines[0][len(prefix):].split()]
    fields = dict(pairs)
    if len(fields) != len(pairs) or set(fields) != {"host", "mode", "candidate", "archive_sha256", "scenarios", "result"}:
        raise ValueError("Malformed targeted terminal report")
    observed = fields["scenarios"].split(",")
    if (fields["host"] != host or fields["mode"] != "TARGETED" or fields["result"] != "PASS"
            or fields["candidate"] != version or fields["archive_sha256"] != archive_sha
            or len(observed) != len(set(observed)) or set(observed) != set(scenarios.split(","))):
        raise ValueError("Targeted terminal report does not match expected scope and candidate")


class RouteTests(unittest.TestCase):
    sha = "a" * 40
    caller = "owner/repo/.github/workflows/e2e-main.yml@refs/heads/topic"

    def test_routine_routes(self):
        for event in ("pull_request", "push", "workflow_dispatch"):
            validate(event, "", "", "", "", "", "")

    def test_targeted_hosts(self):
        for host in ("IDEA", "DATAGRIP"):
            validate("workflow_dispatch", self.caller, host, "cold-refusal,native-select", self.sha, self.sha, self.sha)

    def test_reject_invalid_routes(self):
        valid = ["workflow_dispatch", self.caller, "IDEA", "native-select", self.sha, self.sha, self.sha]
        for index, value in ((0, "pull_request"), (0, "push"), (0, "release"),
                             (1, "owner/repo/.github/workflows/build.yml@refs/heads/topic"),
                             (1, "owner/repo/.github/workflows/e2e-main.yml@refs/tags/v1"),
                             (2, "OTHER"), (3, ""), (3, "native-select,native-select"),
                             (3, "a;echo bad"), (4, ""), (4, "b" * 40),
                             (5, "b" * 40), (6, "b" * 40)):
            args = valid.copy()
            args[index] = value
            with self.subTest(index=index, value=value), self.assertRaises(ValueError):
                validate(*args)

    def test_reject_stray_routine_inputs(self):
        for scenarios, sha in (("native-select", ""), ("", self.sha)):
            with self.assertRaises(ValueError):
                validate("workflow_dispatch", self.caller, "", scenarios, sha, self.sha, self.sha)


    def test_terminal_report(self):
        digest = "b" * 64
        line = f"ZMYBATIS_FOUNDATION_DIAGNOSTIC host=IDEA mode=TARGETED candidate=v archive_sha256={digest} scenarios=cold-refusal,native-select result=PASS"
        args = ("IDEA", "native-select,cold-refusal", "v", digest)
        verify_report(line, *args)
        for bad in ("", line + "\n" + line, line.replace("IDEA", "DATAGRIP"),
                    line.replace("TARGETED", "ROUTINE"), line.replace("result=PASS", "result=FAIL"),
                    line.replace("candidate=v", "candidate=w"), line.replace(digest, "c" * 64),
                    line.replace("cold-refusal,native-select", "native-select"),
                    line.replace("cold-refusal,native-select", "cold-refusal,native-select,native-select"),
                    line + " result=PASS"):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                verify_report(bad, *args)


def main():
    if sys.argv[1:] == ["--self-test"]:
        unittest.main(argv=[sys.argv[0]])
        return
    if sys.argv[1:] == ["--verify-report"]:
        verify_report(Path("foundation-diagnostic.log").read_text(encoding="utf-8"),
                      os.environ["DIAGNOSTIC_HOST"], os.environ["ZMYBATIS_FOUNDATION_SCENARIOS"],
                      os.environ["ZMYBATIS_E2E_CANDIDATE_VERSION"], os.environ["ZMYBATIS_E2E_CANDIDATE_SHA256"])
        print("Targeted terminal report matches expected scope and candidate")
        return
    if sys.argv[1:]:
        raise ValueError("Unknown command")
    validate(os.environ["GITHUB_EVENT_NAME"], os.environ["GITHUB_WORKFLOW_REF"],
             os.environ["DIAGNOSTIC_HOST"], os.environ["DIAGNOSTIC_SCENARIOS"],
             os.environ["DIAGNOSTIC_EXPECTED_SHA"],
             subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip(),
             os.environ["GITHUB_SHA"])
    print("E2E route validated (not runtime evidence)")


if __name__ == "__main__":
    main()
