#!/usr/bin/env python3
import unittest

from e2e_scope import EXTENDED, classify, require_extended_evidence


class ScopeTests(unittest.TestCase):
    def decide(self, files, **kwargs):
        return classify(**({"event": "pull_request", "trusted_complete": True,
                            "expected_count": len(files), "files": files} | kwargs)).required

    def test_only_isolated_paths(self):
        for path in ("README.md", "core/src/test/kotlin/ExampleTest.kt",
                     "mybatis-engine/src/test/kotlin/ExampleTest.kt"):
            self.assertEqual(self.decide([{"filename": path, "status": "modified"}]), frozenset())

    def test_risk_and_unknown_require_all(self):
        for path in ("src/main/kotlin/App.kt", "core/src/main/kotlin/Engine.kt", "build.gradle.kts",
                     ".github/workflows/e2e.yml", ".github/workflow-policy/e2e_scope.py",
                     "src/test/kotlin/Test.kt", "src/integrationTest/kotlin/Test.kt",
                     "core/src/test/resources/fixture.xml", "docs/product-contract.md", "unknown",
                     "core/src/test/kotlin/../../main/A.kt"):
            self.assertEqual(self.decide([{"filename": path, "status": "modified"}]), EXTENDED)
        safe = [{"filename": "README.md", "status": "modified"}]
        for override in ({"expected_count": 2}, {"trusted_complete": False}, {"event": "release"},
                         {"event": "workflow_dispatch"}, {"expected_count": True}):
            self.assertEqual(self.decide(safe, **override), EXTENDED)
        self.assertEqual(self.decide([]), EXTENDED)
        self.assertEqual(self.decide(safe * 2), EXTENDED)
        self.assertEqual(self.decide([{"filename": "README.md", "status": "copied"}]), EXTENDED)

    def test_rename_checks_both_ends(self):
        item = {"filename": "README.md", "status": "renamed"}
        self.assertEqual(self.decide([item]), EXTENDED)
        self.assertEqual(self.decide([item | {"previous_filename": "build.gradle.kts"}]), EXTENDED)
        self.assertEqual(self.decide([item | {"previous_filename": "core/src/test/kotlin/A.kt"}]), frozenset())


class EvidenceTests(unittest.TestCase):
    def setUp(self):
        self.expect = dict(expected_sha="a" * 40, expected_version="v", expected_digest="b" * 64,
                           required=EXTENDED, trusted_run_ids=frozenset({123}))
        self.records = [dict(claim=claim, run_id=123, mode="EXTENDED", host="IDEA", source_sha="a" * 40,
                             version="v", archive_sha256="b" * 64, result="PASS") for claim in sorted(EXTENDED)]

    def test_exact_complete_evidence(self):
        require_extended_evidence(**self.expect, records=self.records)
        require_extended_evidence(**(self.expect | {"required": frozenset()}), records=[])

    def test_missing_duplicate_or_untrusted(self):
        for records in ([], self.records[:1], self.records + self.records[:1],
                        [self.records[0] | {"run_id": 456}, self.records[1]]):
            with self.assertRaises(ValueError):
                require_extended_evidence(**self.expect, records=records)

    def test_wrong_candidate_mode_host_or_result(self):
        for field, value in (("mode", "TARGETED"), ("mode", "ROUTINE"), ("host", "DATAGRIP"),
                             ("source_sha", "c" * 40), ("version", "other"),
                             ("archive_sha256", "d" * 64), ("result", "SKIPPED"),
                             ("claim", "unknown"), ("run_id", True)):
            with self.assertRaises(ValueError):
                require_extended_evidence(**self.expect, records=[self.records[0] | {field: value}, self.records[1]])


if __name__ == "__main__":
    unittest.main()
