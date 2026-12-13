#!/usr/bin/env python3
"""Deterministic controls for the workflow static-analysis gate.

The local policy checkers must reject checked-in bad fixtures and accept every
real workflow. actionlint and zizmor provide complementary schema/security
coverage; repository-specific fixtures may intentionally be local-checker-only
when those tools do not model the invariant.
"""
from __future__ import annotations

import re
import shutil
import subprocess
import tempfile
import sys
from pathlib import Path

from check_required_contexts import declared_components, required_entries

REPO_ROOT = Path(__file__).resolve().parents[2]
POLICY_DIR = Path(__file__).resolve().parent
WORKFLOWS_DIR = REPO_ROOT / ".github" / "workflows"

BAD_FIXTURES = sorted((POLICY_DIR / "fixtures" / "bad").glob("*.yml"))
GOOD_FIXTURES = sorted((POLICY_DIR / "fixtures" / "good").glob("*.yml"))
REQUIRED_CONTEXTS_BAD_FIXTURE = (
    POLICY_DIR / "fixtures" / "bad" / "required_contexts_missing_pull_request"
)
REAL_WORKFLOWS = sorted(
    [*WORKFLOWS_DIR.glob("*.yml"), *WORKFLOWS_DIR.glob("*.yaml")]
)

# Repository-specific controls that zizmor does not necessarily reject. The
# local checker is the authoritative oracle for these fixtures.
ZIZMOR_LOCAL_ONLY_FIXTURES = {
    "compound_pr_condition.yml",
    "missing_permissions.yml",
    "pwn_default_checkout.yml",
    "pwn_other_write_scope.yml",
}


def resolve_actionlint() -> str | None:
    return shutil.which("actionlint")


def run(cmd: list[str]) -> int:
    result = subprocess.run(
        cmd,
        cwd=REPO_ROOT,
        capture_output=True,
        text=True,
    )
    if result.returncode != 0:
        sys.stderr.write(result.stdout)
        sys.stderr.write(result.stderr)
    return result.returncode


def expect(label: str, condition: bool, failures: list[str]) -> None:
    print(f"{'ok  ' if condition else 'FAIL'} - {label}")
    if not condition:
        failures.append(label)


def merge_gate_components_line(policy_text: str) -> tuple[int, str]:
    lines = policy_text.splitlines()
    in_merge_gate = False
    for index, line in enumerate(lines):
        stripped = line.strip()
        if stripped == "- context: Merge Gate":
            in_merge_gate = True
            continue
        if in_merge_gate and stripped.startswith("- context:"):
            break
        if in_merge_gate and line and not line[0].isspace():
            break
        if in_merge_gate and stripped.startswith("components:"):
            return index, stripped[len("components:"):].strip()
    raise RuntimeError("Merge Gate components declaration not found")


def check_local_policy(failures: list[str]) -> None:
    for fixture in BAD_FIXTURES:
        pins_rc = run(
            ["python3", str(POLICY_DIR / "check_pins.py"), str(fixture)]
        )
        boundary_rc = run(
            [
                "python3",
                str(POLICY_DIR / "check_trust_boundary.py"),
                str(fixture),
            ]
        )
        expect(
            f"local checkers reject {fixture.relative_to(REPO_ROOT)}",
            pins_rc != 0 or boundary_rc != 0,
            failures,
        )

    for fixture in GOOD_FIXTURES:
        pins_rc = run(
            ["python3", str(POLICY_DIR / "check_pins.py"), str(fixture)]
        )
        boundary_rc = run(
            [
                "python3",
                str(POLICY_DIR / "check_trust_boundary.py"),
                str(fixture),
            ]
        )
        expect(
            f"check_pins.py accepts {fixture.relative_to(REPO_ROOT)}",
            pins_rc == 0,
            failures,
        )
        expect(
            f"check_trust_boundary.py accepts {fixture.relative_to(REPO_ROOT)}",
            boundary_rc == 0,
            failures,
        )

    # YAML permits trailing comments on scalar permission values. A valid
    # least-privilege declaration must not become UNKNOWN merely because it
    # documents why a write grant exists.
    with tempfile.TemporaryDirectory() as tmp:
        fixture = Path(tmp) / "commented-permissions.yml"
        fixture.write_text(
            """name: Commented permissions
on:
  issues:
    types: [opened]
permissions:
  contents: read # workflow default
jobs:
  reconcile:
    runs-on: ubuntu-latest
    permissions:
      contents: read
      issues: write # narrowly scoped metadata mutation
    steps:
      - run: echo metadata-only
""",
            encoding="utf-8",
        )
        commented_rc = run([
            "python3",
            str(POLICY_DIR / "check_trust_boundary.py"),
            str(fixture),
        ])
        expect(
            "check_trust_boundary.py accepts valid trailing permission comments",
            commented_rc == 0,
            failures,
        )

    lifecycle_fixture = """# lifecycle-owner: issue #419
# lifecycle-retire: delete after bounded workflow research is recorded
name: Research lifecycle fixture
on:
  workflow_dispatch:
permissions:
  contents: read
jobs:
  probe:
    runs-on: ubuntu-latest
    steps:
      - run: echo safe
"""
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        checker = str(POLICY_DIR / "check_trust_boundary.py")

        valid = root / "research-lifecycle-fixture.yml"
        valid.write_text(lifecycle_fixture, encoding="utf-8")
        expect(
            "ephemeral workflow with lifecycle metadata is accepted",
            run(["python3", checker, str(valid)]) == 0,
            failures,
        )

        missing_owner = root / "temporary-lifecycle-fixture.yml"
        missing_owner.write_text(
            lifecycle_fixture.replace("# lifecycle-owner: issue #419\n", "# lifecycle-owner: \n"),
            encoding="utf-8",
        )
        expect(
            "ephemeral workflow missing lifecycle owner is rejected",
            run(["python3", checker, str(missing_owner)]) != 0,
            failures,
        )

        missing_retire = root / "experiment-lifecycle-fixture.yaml"
        missing_retire.write_text(
            lifecycle_fixture.replace(
                "# lifecycle-retire: delete after bounded workflow research is recorded\n",
                "# lifecycle-retire: \n",
            ),
            encoding="utf-8",
        )
        expect(
            "ephemeral workflow missing lifecycle retirement condition is rejected",
            run(["python3", checker, str(missing_retire)]) != 0,
            failures,
        )

        maintained = root / "ci-fixture.yml"
        maintained.write_text(
            "\n".join(lifecycle_fixture.splitlines()[2:]) + "\n",
            encoding="utf-8",
        )
        expect(
            "maintained workflow filename needs no ephemeral lifecycle metadata",
            run(["python3", checker, str(maintained)]) == 0,
            failures,
        )

    # Immutable pinning applies to remote Actions/workflows. GitHub self-repository
    # references resolve to the exact running commit and do not have an
    # independent ref to pin; workspace-relative step actions remain rejected.
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        checker = str(POLICY_DIR / "check_pins.py")

        local_uses = root / "local-uses.yml"
        local_uses.write_text(
            """name: Local uses fixture
on:
  workflow_dispatch:
jobs:
  reusable:
    uses: ./.github/workflows/e2e.yml
  action:
    runs-on: ubuntu-latest
    steps:
      - uses: $/.github/actions/example
""",
            encoding="utf-8",
        )
        expect(
            "check_pins.py accepts self-repository action and reusable-workflow references",
            run(["python3", checker, str(local_uses)]) == 0,
            failures,
        )

        workspace_relative = root / "workspace-relative.yml"
        workspace_relative.write_text(
            """name: Workspace-relative fixture
on:
  workflow_dispatch:
jobs:
  probe:
    runs-on: ubuntu-latest
    steps:
      - uses: ./.github/actions/example
""",
            encoding="utf-8",
        )
        expect(
            "check_pins.py rejects workspace-relative same-repository references",
            run(["python3", checker, str(workspace_relative)]) != 0,
            failures,
        )

        remote_floating = root / "remote-floating.yml"
        remote_floating.write_text(
            """name: Remote floating fixture
on:
  workflow_dispatch:
jobs:
  probe:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
""",
            encoding="utf-8",
        )
        expect(
            "check_pins.py rejects a floating remote Action ref",
            run(["python3", checker, str(remote_floating)]) != 0,
            failures,
        )

        reusable_floating = root / "reusable-floating.yml"
        reusable_floating.write_text(
            """name: Floating reusable-workflow fixture
on:
  workflow_dispatch:
jobs:
  probe:
    uses: owner/repo/.github/workflows/example.yml@main
""",
            encoding="utf-8",
        )
        expect(
            "check_pins.py rejects a floating remote reusable-workflow ref",
            run(["python3", checker, str(reusable_floating)]) != 0,
            failures,
        )

        reusable_pinned = root / "reusable-pinned.yml"
        reusable_pinned.write_text(
            """name: Pinned reusable-workflow fixture
on:
  workflow_dispatch:
jobs:
  probe:
    uses: owner/repo/.github/workflows/example.yml@08c6903cd8c0fde910a37f88322edcfb5dd907a8
""",
            encoding="utf-8",
        )
        expect(
            "check_pins.py accepts an immutable remote reusable-workflow ref",
            run(["python3", checker, str(reusable_pinned)]) == 0,
            failures,
        )

        remote_pinned = root / "remote-pinned.yml"
        remote_pinned.write_text(
            """name: Remote pinned fixture
on:
  workflow_dispatch:
jobs:
  probe:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@08c6903cd8c0fde910a37f88322edcfb5dd907a8
""",
            encoding="utf-8",
        )
        expect(
            "check_pins.py accepts an immutable remote Action ref",
            run(["python3", checker, str(remote_pinned)]) == 0,
            failures,
        )

    pins_rc = run(
        [
            "python3",
            str(POLICY_DIR / "check_pins.py"),
            str(WORKFLOWS_DIR),
        ]
    )
    expect("check_pins.py accepts every real workflow", pins_rc == 0, failures)

    boundary_rc = run(
        [
            "python3",
            str(POLICY_DIR / "check_trust_boundary.py"),
            *[str(path) for path in REAL_WORKFLOWS],
        ]
    )
    expect(
        "check_trust_boundary.py accepts every real workflow",
        boundary_rc == 0,
        failures,
    )

    # CodeQL is never allowed on PR/push. An injected pull_request event
    # must not silently re-enable privileged checks of untrusted source.
    codeql_source = (WORKFLOWS_DIR / "codeql.yml").read_text(encoding="utf-8")
    expect("CodeQL has no PR or push trigger",
           "  pull_request:" not in codeql_source and "  push:" not in codeql_source,
           failures)
    expect("CodeQL preserves manual exact SHA, weekly cadence and manual JVM analysis",
           all(fragment in codeql_source for fragment in (
               "workflow_dispatch:", "candidate_sha:", 'cron: "47 3 * * 3"',
               "language: actions", "language: java-kotlin",
               "build-mode: manual", "java-version: ${{ needs.javaLts.outputs.major }}",
               "check_codeql_sarif.py", "retention-days: 90",
               "name: CodeQL schedule guard",
               'if [ "$GITHUB_EVENT_NAME" != "schedule" ]; then',
               '.head_sha == $sha',
               "needs: [ scan-guard, javaLts ]",
               "if: needs.scan-guard.outputs.should_scan == 'true'",
           )), failures)
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / "renamed-codeql.yml"
        path.write_text(
            codeql_source.replace("  schedule:", "  pull_request:\n  schedule:", 1),
            encoding="utf-8",
        )
        expect("PR-injected CodeQL is rejected by trust-boundary checker",
               run(["python3", str(POLICY_DIR / "check_trust_boundary.py"),
                    str(path)]) != 0, failures)

    qodana_full_source = (WORKFLOWS_DIR / "qodana-full.yml").read_text(encoding="utf-8")
    expect("trusted full Qodana has no PR or push trigger",
           "  pull_request:" not in qodana_full_source
           and "  push:" not in qodana_full_source,
           failures)
    expect("trusted full Qodana preserves reusable weekly/manual exact-source contract",
           all(fragment in qodana_full_source for fragment in (
               "run-name: Qodana source ${{ inputs.candidate_sha || github.sha }}",
               "workflow_dispatch:", "candidate_sha:", 'cron: "23 4 * * 4"',
               "name: Qodana schedule guard",
               'if [ "$GITHUB_EVENT_NAME" != "schedule" ]; then',
               'actions/workflows/qodana-full.yml/runs?event=schedule&status=success&branch=main',
               'expected_sarif="qodana-$GITHUB_SHA-sarif"',
               'expected_source="qodana-source-$GITHUB_SHA"',
               "needs: [ scan-guard, javaLts ]",
               "if: needs.scan-guard.outputs.should_scan == 'true'",
               'GITHUB_REF" != "refs/heads/main"',
               '^[0-9a-f]{40}$',
               'git merge-base --is-ancestor "$EXPECTED_SHA" origin/main',
               "path: .qodana-source",
               "ref: ${{ env.EXPECTED_SHA }}",
               'git -C .qodana-source rev-parse HEAD',
               "Qodana - Full Code Inspection",
               "qodana_action_at(",
               "--project-dir .qodana-source --repository-root .qodana-source --fail-threshold 0",
               "cache-default-branch-only: true",
               "pr-mode: false",
               "artifact-name: qodana-report",
               "check_qodana_sarif.py",
               "Retain verified original Qodana SARIF",
               "name: qodana-${{ env.EXPECTED_SHA }}-sarif",
               "name: qodana-source-${{ env.EXPECTED_SHA }}",
               "qodana-source-manifest.json",
               "retention-days: 90",
           )), failures)
    expect("trusted full Qodana source identity is distinct from workflow event identity",
           '"candidate_sha": source' in qodana_full_source
           and '"checkout_sha": checkout' in qodana_full_source
           and '"event_sha": os.environ["GITHUB_SHA"]' in qodana_full_source,
           failures)

    build_source = (WORKFLOWS_DIR / "build.yml").read_text(encoding="utf-8")
    candidate_step = build_source.split("      - name: Build exact validation candidate\n", 1)[-1].split("\n      - name: ", 1)[0]
    expect("Build candidate validates resolved Java via environment without shell interpolation",
           "EXPECTED_JAVA_MAJOR: ${{ needs.javaLts.outputs.major }}" in candidate_step.split("\n        run:", 1)[0]
           and '[[ "$EXPECTED_JAVA_MAJOR" =~ ^[1-9][0-9]*$ ]]' in candidate_step
           and 'test "$java_target" = "$EXPECTED_JAVA_MAJOR"' in candidate_step
           and "$" + "{{ needs.javaLts.outputs.major }}" not in candidate_step.split("\n        run:", 1)[-1],
           failures)
    idea_gradle = (REPO_ROOT / ".idea/gradle.xml").read_text(encoding="utf-8")
    expect("IDE Gradle JVM follows the environment rather than a machine-specific SDK name",
           re.findall(r'<option name="gradleJvm" value="([^"]+)"\s*/>', idea_gradle) == ["#JAVA_HOME"], failures)
    cache_lines = [
        [line.strip().replace("git -C .qodana-source ", "git -C . ")
         for line in source.splitlines() if line.strip().startswith('config_hash="$(git -C ')]
        for source in (build_source, qodana_full_source)
    ]
    expect("PR and protected-main Qodana cache family uses the same tracked build inputs",
           len(cache_lines[0]) == 1 and cache_lines[0] == cache_lines[1]
           and all(fragment in cache_lines[0][0] for fragment in (
               "qodana.yml", ".idea", "gradle.properties", "gradle",
               "**/*.gradle.kts", ".github/workflows/build.yml", ".github/workflows/qodana-full.yml",
           )), failures)
    expect("Qodana cache restores remain restricted to trusted main",
           all("cache-default-branch-only: true" in source
               and "additional-cache-key: " in source
               for source in (build_source, qodana_full_source)), failures)
    qodana_pins = re.findall(r"uses:\s*JetBrains/qodana-action@([0-9a-f]{40})", qodana_full_source)
    expect("PR and trusted Qodana use the same immutable action",
           len(qodana_pins) == 1 and qodana_pins == re.findall(r"uses:\s*JetBrains/qodana-action@([0-9a-f]{40})", build_source), failures)
    codeql_runtime_source = (
        POLICY_DIR / "trusted_codeql_runtime_validation.py"
    ).read_text(encoding="utf-8")
    expect(
        "read-only CodeQL PR runtime adapter remains fail-closed and production-pinned",
        all(fragment in build_source for fragment in (
            "Verify CodeQL PR runtime adapter policy",
            "Classify CodeQL runtime validation scope",
            "Initialize PR-only CodeQL runtime",
            "Analyze PR-only CodeQL runtime without upload",
            "Verify local PR-only CodeQL runtime SARIF and reject promotion",
            "upload: never",
        ))
        and all(fragment in codeql_runtime_source for fragment in (
            "production CodeQL init/analyze pins must match",
            "PR CodeQL runtime job gained write authority",
            "PR CodeQL runtime must never upload security evidence",
            "PR CodeQL runtime was admitted as trusted production evidence",
            '"production_evidence": False',
        )),
        failures,
    )
    expect(
        "workflow linters are native-managed without an actionlint version shim",
        (REPO_ROOT / ".github/tools/actionlint/go.mod").is_file()
        and (REPO_ROOT / ".github/tools/zizmor/requirements.txt").is_file()
        and not (POLICY_DIR / "actionlint_compat.py").exists()
        and "go build -mod=mod" in build_source
        and "pip install -r .github/tools/zizmor/requirements.txt" in build_source,
        failures,
    )
    e2e_source = (WORKFLOWS_DIR / "e2e.yml").read_text(encoding="utf-8")
    expect("E2E PR execution is reusable and has no independent PR trigger",
           "  workflow_call:" in e2e_source and "  pull_request:" not in e2e_source
           and "  push:" not in e2e_source and "  workflow_dispatch:" not in e2e_source
           and "      java_lts:\n        required: true\n        type: string" in e2e_source
           and e2e_source.count("java-version: ${{ inputs.java_lts }}") == 2
           and e2e_source.count("EXPECTED_JAVA_MAJOR: ${{ inputs.java_lts }}") == 2
           and e2e_source.count('test "$java_target" = "$EXPECTED_JAVA_MAJOR"') == 2,
           failures)
    expect("called E2E keeps a concurrency identity distinct from the Build caller",
           "group: zmybatis-e2e-" in e2e_source
           and "group: ${{ github.workflow }}-" not in e2e_source,
           failures)
    expect("Build is the canonical PR DAG for Starter / Driver E2E",
           all(fragment in build_source for fragment in (
               "\n  prScope:",
               "\n  starterDriver:",
               "needs: [ prScope, build, javaLts ]",
               "java_lts: ${{ needs.javaLts.outputs.major }}",
               "uses: ./.github/workflows/e2e.yml",
               "candidate_artifact_name: ${{ needs.build.outputs.candidate_artifact_name }}",
               "candidate_sha256: ${{ needs.build.outputs.candidate_sha256 }}",
               "needs: [ prScope, build, test, qodanaScope, inspectCode, dependencySubmissionValidation, verify, lint, dependencyReview, starterDriver ]",
               "E2E_RESULT: ${{ needs.starterDriver.result }}",
               "E2E_REQUIRED:",
           )), failures)
    idea_e2e_dir = REPO_ROOT / "src/integrationTest/kotlin/com/algorist/zMyBatis/e2e"
    idea_fixture_source = (idea_e2e_dir / "IdeaStarterFixture.kt").read_text(encoding="utf-8")
    idea_e2e_sources = [
        (idea_e2e_dir / name).read_text(encoding="utf-8")
        for name in ("ZMyBatisStarterDriverE2ETest.kt", "ZMyBatisSharedPostgreSqlE2ETest.kt")
    ]
    datagrip_e2e_source = (
        REPO_ROOT / "src/integrationTest/kotlin/com/algorist/zMyBatis/e2e/ZMyBatisDataGripStarterDriverE2ETest.kt"
    ).read_text(encoding="utf-8")
    expect("PR validation uses one uniquely versioned exact candidate across Build and both host E2E jobs",
           all(fragment in build_source for fragment in (
               'CANDIDATE_VERSION="0.0.0-validation.sha${CANDIDATE_SHA:0:12}"',
               'artifact_name="zmybatis-validation-candidate-$CANDIDATE_SHA"',
               "./build/distributions/*.zip",
               "./build/validation-candidate-manifest.txt",
               "candidate_sha256: ${{ steps.artifact.outputs.candidate_sha256 }}",
           ))
           and all(fragment in e2e_source for fragment in (
               "EXPECTED_CANDIDATE_SHA256: ${{ inputs.candidate_sha256 }}",
               'gh run download "$GITHUB_RUN_ID"',
               'test "$actual_sha256" = "$EXPECTED_CANDIDATE_SHA256"',
               'echo "ZMYBATIS_E2E_PLUGIN_ARCHIVE=$artifact" >> "$GITHUB_ENV"',
           ))
           and 'System.getenv("ZMYBATIS_E2E_PLUGIN_ARCHIVE")' in idea_fixture_source
           and "PluginConfigurator(this).installPluginFromPath(pluginArchive)" in idea_fixture_source
           and "fun starterContext(" in idea_fixture_source
           and all(
               "import com.algorist.zMyBatis.e2e.IdeaStarterFixture.starterContext" in source
               and "val context = starterContext(" in source
               and "installPluginFromPath(" not in source
               and "ZMYBATIS_E2E_PLUGIN_ARCHIVE" not in source
               for source in idea_e2e_sources
           )
           and "ZMYBATIS_E2E_PLUGIN_ARCHIVE" in datagrip_e2e_source,
           failures)
    classifier_source = (POLICY_DIR / "classify_qodana_scope.py").read_text(encoding="utf-8")
    expect("Qodana PR scope classifier self-test remains in lint",
           "Verify Qodana PR scope classifier policy" in build_source
           and "classify_qodana_scope.py --self-test" in build_source,
           failures)
    qodana_scope_section = build_source.split("\n  qodanaScope:", 1)[1].split("\n  inspectCode:", 1)[0]
    inspect_section = build_source.split("\n  inspectCode:", 1)[1].split("\n  verify:", 1)[0]
    expect("authoritative Qodana applicability uses trusted PR base policy",
           all(fragment in qodana_scope_section for fragment in (
               "ref: ${{ github.event.pull_request.base.sha }}",
               "path: .trusted-qodana-scope",
               'classifier=".trusted-qodana-scope/.github/workflow-policy/classify_qodana_scope.py"',
               'test "$(git -C .trusted-qodana-scope rev-parse HEAD)" = "$PR_BASE_SHA"',
               "--jq '.changed_files'",
               "gh api --paginate --slurp",
               'echo "qodana_required=true"',
           ))
           and "github.event.pull_request.head.sha" not in qodana_scope_section,
           failures)
    expect("Inspect code consumes the trusted scope result fail-closed",
           all(fragment in inspect_section for fragment in (
               "needs: [ qodanaScope, javaLts ]",
               "Require valid Qodana scope decision",
               "needs.qodanaScope.outputs.qodana_required == 'false'",
               'test "$QODANA_REASON" = "all-paths-proven-non-qodana"',
               "needs.qodanaScope.outputs.qodana_required == 'true'",
           )), failures)
    expect("Stage-C shadow authority is retired",
           "qodana_scope_shadow" not in build_source
           and "Shadow only: this decision does not yet authorize skipping Inspect code." not in build_source,
           failures)
    expect("Qodana classifier remains fail-closed on control files and incomplete metadata",
           all(fragment in classifier_source for fragment in (
               '"qodana.yml"',
               '".github/workflows/build.yml"',
               '".github/workflows/qodana-full.yml"',
               '".github/workflows/release.yml"',
               '".github/workflow-policy/classify_qodana_scope.py"',
               '"metadata-count-mismatch"',
               '"rename-identity-incomplete"',
               '"status-unknown"',
               'qodana-relevant:',
           )), failures)

    policy_text = (REPO_ROOT / ".github" / "merge-gate-policy.yml").read_text(
        encoding="utf-8"
    )
    merge_gate_entries = [
        entry for entry in required_entries(policy_text)
        if entry["context"] == "Merge Gate"
    ]
    expect(
        "required-context parser finds exactly one Merge Gate policy entry",
        len(merge_gate_entries) == 1,
        failures,
    )
    if len(merge_gate_entries) == 1:
        components, component_error = declared_components(merge_gate_entries[0])
        expect(
            "required-context parser reads a valid non-empty Merge Gate components declaration",
            component_error is None
            and components is not None
            and bool(components)
            and len(components) == len(set(components)),
            failures,
        )

    required_rc = run(
        [
            "python3",
            str(POLICY_DIR / "check_required_contexts.py"),
            str(REPO_ROOT / ".github" / "merge-gate-policy.yml"),
            str(REPO_ROOT),
        ]
    )
    expect(
        "check_required_contexts.py accepts merge-gate-policy.yml as-is",
        required_rc == 0,
        failures,
    )

    fixture_policy = REQUIRED_CONTEXTS_BAD_FIXTURE / "merge-gate-policy.yml"
    required_bad_rc = run(
        [
            "python3",
            str(POLICY_DIR / "check_required_contexts.py"),
            str(fixture_policy),
            str(REQUIRED_CONTEXTS_BAD_FIXTURE),
        ]
    )
    expect(
        "check_required_contexts.py rejects a producing workflow with no pull_request trigger",
        required_bad_rc != 0,
        failures,
    )

    with tempfile.TemporaryDirectory() as tmp:
        staged_root = Path(tmp) / "repo"
        shutil.copytree(REPO_ROOT, staged_root, ignore=shutil.ignore_patterns(".git", ".gradle", "build"))
        staged_policy = staged_root / ".github" / "merge-gate-policy.yml"
        text = staged_policy.read_text(encoding="utf-8")
        text = text.replace(
            "producedBy: .github/workflows/build.yml\n    job: mergeGate",
            "producedBy: .github/workflows/build.yml\n    job: missing-staged-job",
            1,
        )
        staged_policy.write_text(text, encoding="utf-8")
        staged_bad_rc = run([
            "python3",
            str(POLICY_DIR / "check_required_contexts.py"),
            str(staged_policy),
            str(staged_root),
        ])
        expect(
            "check_required_contexts.py rejects a missing required producer",
            staged_bad_rc != 0,
            failures,
        )

    with tempfile.TemporaryDirectory() as tmp:
        aggregate_root = Path(tmp) / "repo"
        shutil.copytree(REPO_ROOT, aggregate_root, ignore=shutil.ignore_patterns(".git", ".gradle", "build"))
        aggregate_policy = aggregate_root / ".github" / "merge-gate-policy.yml"
        text = aggregate_policy.read_text(encoding="utf-8")
        lines = text.splitlines()
        component_index, raw_components = merge_gate_components_line(text)
        if not (raw_components.startswith("[") and raw_components.endswith("]")):
            raise RuntimeError("Merge Gate components declaration is not an inline list")
        components = [
            item.strip()
            for item in raw_components[1:-1].split(",")
            if item.strip()
        ]
        components.remove("dependencySubmissionValidation")
        indent = lines[component_index][:-len(lines[component_index].lstrip())]
        lines[component_index] = (
            f"{indent}components: [ {', '.join(components)} ]"
        )
        aggregate_policy.write_text("\n".join(lines) + "\n", encoding="utf-8")
        aggregate_bad_rc = run([
            "python3",
            str(POLICY_DIR / "check_required_contexts.py"),
            str(aggregate_policy),
            str(aggregate_root),
        ])
        expect(
            "check_required_contexts.py rejects policy/workflow component drift",
            aggregate_bad_rc != 0,
            failures,
        )

    with tempfile.TemporaryDirectory() as tmp:
        missing_components_root = Path(tmp) / "repo"
        shutil.copytree(REPO_ROOT, missing_components_root, ignore=shutil.ignore_patterns(".git", ".gradle", "build"))
        missing_components_policy = missing_components_root / ".github" / "merge-gate-policy.yml"
        text = missing_components_policy.read_text(encoding="utf-8")
        lines = text.splitlines()
        component_index, _ = merge_gate_components_line(text)
        del lines[component_index]
        missing_components_policy.write_text("\n".join(lines) + "\n", encoding="utf-8")
        missing_components_rc = run([
            "python3",
            str(POLICY_DIR / "check_required_contexts.py"),
            str(missing_components_policy),
            str(missing_components_root),
        ])
        expect(
            "check_required_contexts.py fails closed when Merge Gate components are undeclared",
            missing_components_rc != 0,
            failures,
        )

    with tempfile.TemporaryDirectory() as tmp:
        malformed_components_root = Path(tmp) / "repo"
        shutil.copytree(REPO_ROOT, malformed_components_root, ignore=shutil.ignore_patterns(".git", ".gradle", "build"))
        malformed_components_policy = malformed_components_root / ".github" / "merge-gate-policy.yml"
        text = malformed_components_policy.read_text(encoding="utf-8")
        lines = text.splitlines()
        component_index, _ = merge_gate_components_line(text)
        indent = lines[component_index][:-len(lines[component_index].lstrip())]
        lines[component_index] = f"{indent}components: prScope, build"
        malformed_components_policy.write_text("\n".join(lines) + "\n", encoding="utf-8")
        malformed_components_rc = run([
            "python3",
            str(POLICY_DIR / "check_required_contexts.py"),
            str(malformed_components_policy),
            str(malformed_components_root),
        ])
        expect(
            "check_required_contexts.py fails closed on malformed components syntax",
            malformed_components_rc != 0,
            failures,
        )

    build = (REPO_ROOT / "build.gradle.kts").read_text(encoding="utf-8")
    expect(
        "template UI-test workflow is absent until real UI tests exist",
        not (WORKFLOWS_DIR / "run-ui-tests.yml").exists(),
        failures,
    )
    expect(
        "template robot-server Gradle scaffold is absent",
        "runIdeForUiTests" not in build and "robotServerPlugin" not in build,
        failures,
    )


def check_actionlint(failures: list[str], qualify_scanners: bool) -> None:
    actionlint = resolve_actionlint()
    if not actionlint:
        expect("actionlint is available", False, failures)
        return

    real_rc = run([actionlint, *[str(path) for path in REAL_WORKFLOWS]])
    expect("actionlint accepts every real workflow", real_rc == 0, failures)

    if not qualify_scanners:
        return
    good_rc = run([actionlint, *[str(path) for path in GOOD_FIXTURES]])
    expect("actionlint accepts the good fixtures", good_rc == 0, failures)

    with tempfile.TemporaryDirectory() as tmp:
        unrelated = Path(tmp) / "unrelated-workflow-call.yml"
        unrelated.write_text(
            """name: Unrelated workflow-call fixture
on:
  workflow_dispatch:
jobs:
  invalid:
    uses: not-a-valid-workflow-call
""",
            encoding="utf-8",
        )
        unrelated_rc = run([
            actionlint,
            str(unrelated),
        ])
        expect(
            "actionlint rejects unrelated invalid workflow-call syntax",
            unrelated_rc != 0,
            failures,
        )


def check_zizmor(failures: list[str], qualify_scanners: bool) -> None:
    if not shutil.which("zizmor"):
        expect("zizmor is available", False, failures)
        return

    real_rc = run(
        [
            "zizmor",
            "--offline",
            "--persona",
            "regular",
            *[str(path) for path in REAL_WORKFLOWS],
        ]
    )
    expect("zizmor accepts every real workflow", real_rc == 0, failures)

    if not qualify_scanners:
        return
    for fixture in BAD_FIXTURES:
        if fixture.name in ZIZMOR_LOCAL_ONLY_FIXTURES:
            continue
        rc = run(
            [
                "zizmor",
                "--offline",
                "--persona",
                "regular",
                str(fixture),
            ]
        )
        expect(
            f"zizmor rejects {fixture.relative_to(REPO_ROOT)}",
            rc != 0,
            failures,
        )

    for fixture in GOOD_FIXTURES:
        rc = run(
            [
                "zizmor",
                "--offline",
                "--persona",
                "regular",
                str(fixture),
            ]
        )
        expect(
            f"zizmor accepts {fixture.relative_to(REPO_ROOT)}",
            rc == 0,
            failures,
        )



def main_manual_dispatch_is_scoped(caller: str) -> bool:
    """Accept only the explicit, default-off diagnostic input in the canonical caller."""
    events = re.findall(r"(?ms)^on:\n(.*?)(?=^\S|\Z)", caller)
    if len(events) != 1:
        return False
    event_names = re.findall(r"(?m)^  (\S+):[^\n]*$", events[0])
    if sorted(event_names) != ["push", "workflow_dispatch"]:
        return False
    dispatch = re.findall(
        r"(?ms)^  workflow_dispatch:\n(.*?)(?=^  \S|\Z)", events[0]
    )
    return len(dispatch) == 1 and re.fullmatch(
        r"    inputs:\n"
        r"      idea_only:\n"
        r"        description: '[^'\n]+'\n"
        r"        type: boolean\n"
        r"        default: false\n*",
        dispatch[0],
    ) is not None


def check_main_e2e_cache_seed(failures: list[str]) -> None:
    """Guard dependency-only cache production without a second writer/job key."""
    workflow = (WORKFLOWS_DIR / "e2e.yml").read_text(encoding="utf-8")
    caller = (WORKFLOWS_DIR / "e2e-main.yml").read_text(encoding="utf-8")
    egl_installer = (REPO_ROOT / ".github" / "scripts" / "install-arm64-egl.sh").read_text(encoding="utf-8")
    trigger = re.search(
        r"(?m)^  push:\n    branches: \[main\]\n    paths:\n(?P<items>(?:      - '[^']+'\n)+)",
        caller,
    )
    expected = {
        "build.gradle.kts", "settings.gradle.kts", "gradle.properties",
        "gradle/**", "**/build.gradle.kts",
        "**/settings.gradle.kts", "**/gradle.properties",
        ".github/workflows/e2e.yml", ".github/workflows/e2e-main.yml",
        ".github/workflows/build.yml", ".github/workflows/java-lts.yml",
    }
    actual = (
        set(re.findall(r"(?m)^      - '([^']+)'$", trigger["items"]))
        if trigger else set()
    )
    expect("main push seed matches exact Gradle input allowlist", actual == expected, failures)
    expect("main/manual E2E uses a single isolated resolver without user version input",
           main_manual_dispatch_is_scoped(caller)
           and "  pull_request:" not in caller and "  workflow_call:" not in caller
           and caller.count("uses: ./.github/workflows/java-lts.yml") == 1
           and "    needs: javaLts" in caller
           and "    uses: ./.github/workflows/e2e.yml" in caller
           and "java_lts: ${{ needs.javaLts.outputs.major }}" in caller
           and all(f"      {key}: ''" in caller for key in (
               "candidate_artifact_name", "candidate_sha", "candidate_version", "candidate_sha256"
           )), failures)
    # Exercise the caller's exact event/input authority without changing
    # real workflow files. No user-controlled candidate or toolchain version.
    invalid_dispatches = {
        "extra input": caller.replace(
            "        default: false\n",
            "        default: false\n      java_lts:\n        type: string\n",
            1,
        ),
        "default-on": caller.replace("        default: false\n", "        default: true\n", 1),
        "nonboolean": caller.replace("        type: boolean\n", "        type: string\n", 1),
        "duplicate dispatch": caller.replace(
            "\npermissions:", "\n  workflow_dispatch:\n\npermissions:", 1
        ),
        "extra event": caller.replace(
            "\npermissions:", "\n  pull_request:\n\npermissions:", 1
        ),
        "missing dispatch": re.sub(
            r"(?ms)^  workflow_dispatch:\n.*?(?=^\S|\Z)", "", caller
        ),
    }
    for label, invalid_caller in invalid_dispatches.items():
        expect(
            f"main/manual E2E rejects {label}",
            invalid_caller != caller and not main_manual_dispatch_is_scoped(invalid_caller),
            failures,
        )
    expect("seed never gates on all-source, docs, or every push", not (
        {"src/**", "**", "docs/**", "**/*.kt", "**/*.java"} & actual
    ), failures)
    expect("launcher-only gradlew never triggers protected-main cache prime",
           "gradlew" not in actual, failures)
    expect("existing E2E cache job identity remains unchanged",
           "  starterDriver:" in workflow and "    name: Starter / Driver E2E" in workflow,
           failures)
    expect("DataGrip host evidence has a separately visible job",
           "  dataGripStarterDriver:" in workflow
           and "    name: Starter / Driver E2E (DataGrip)" in workflow
           and "dataGripIntegrationTest --stacktrace" in workflow
           and 'echo "host=DATAGRIP"' in workflow,
           failures)
    expect("DataGrip host evidence never becomes a second protected-main cache writer",
           "          cache-read-only: true" in workflow
           and "(github.event_name == 'workflow_dispatch' && !inputs.idea_only) || (github.event_name == 'pull_request' && github.event.pull_request.draft == false)" in workflow,
           failures)
    expect("IDEA-only is an explicit manual diagnostic, never a PR or push scope reduction",
           "      idea_only:\n        required: false\n        type: boolean\n        default: false" in workflow
           and "idea_only: ${{ github.event_name == 'workflow_dispatch' && inputs.idea_only }}" in caller
           and "idea_only:" not in (WORKFLOWS_DIR / "build.yml").read_text(encoding="utf-8")
           and "if: ${{ (github.event_name == 'workflow_dispatch' && !inputs.idea_only) || (github.event_name == 'pull_request' && github.event.pull_request.draft == false) }}" in workflow,
           failures)
    expect("DataGrip prepared XML evidence owns a pinned PostgreSQL service",
           "Start pinned PostgreSQL E2E service for DataGrip" in workflow
           and "zmybatis-postgres-datagrip-e2e" in workflow
           and len(set(re.findall(r"postgres@sha256:[0-9a-f]{64}", workflow))) == 1
           and len(re.findall(r"postgres@sha256:[0-9a-f]{64}", workflow)) == 2,
           failures)
    expect("DataGrip artifact manifest reports the maintained 2026.3 host",
           'echo "host=DATAGRIP"' in workflow
           and 'echo "ide_release=$ide_release"' in workflow,
           failures)
    expect("PRs are always read-only and main only may publish caches",
           "github.ref != 'refs/heads/main' || (github.event_name != 'push' && github.event_name != 'workflow_dispatch')" in workflow,
           failures)
    expect("main-only prime verifies exact checkout",
           'test "$(git rev-parse HEAD)" = "$GITHUB_SHA"' in workflow,
           failures)
    toolchain_envs = set(re.findall(
        r"-Dorg[.]gradle[.]java[.]installations[.]fromEnv=([A-Za-z0-9_]+)",
        workflow,
    ))
    expect("ARM64 E2E Gradle invocations use setup-java JAVA_HOME",
           toolchain_envs == {"JAVA_HOME"}, failures)
    expect("ARM64 E2E never references an x64 Java-home variable",
           "JAVA_HOME_25_X64" not in workflow, failures)
    expect("ARM64 EGL bootstrap is shared by both real IDE E2E jobs",
           workflow.count("bash .github/scripts/install-arm64-egl.sh") == 2
           and "apt-get" not in workflow,
           failures)
    expect("ARM64 EGL bootstrap has bounded retry and mirror fallback",
           "for attempt in 1 2 3; do" in egl_installer
           and "Acquire::Retries=0" in egl_installer
           and 'RES_OPTIONS="$resolver_options"' in egl_installer
           and 'resolver_options="attempts:1 timeout:2"' in egl_installer
           and "security.ports.ubuntu.com/ubuntu-ports" in egl_installer
           and 'sleep "$((attempt * 10))"' in egl_installer
           and "Unable to install libegl1 after bounded Ubuntu mirror retries." in egl_installer,
           failures)
    expect("postmerge seed skips real product IDE E2E",
           all(
               f"      - name: {step}\n        if: ${{{{ github.event_name != 'push' }}}}" in workflow
               for step in (
                   "Resolve exact validation candidate",
                   "Install ARM64 EGL runtime for IntelliJ Skiko",
                   "Run Starter / Driver E2E",
               )
           ), failures)

    expect("IDEA runtime proofs share one Gradle invocation without skipping either task",
           workflow.count("postgresMaterializationRuntimeTest --rerun integrationTest --rerun --stacktrace") == 1
           and workflow.count('ZMYBATIS_POSTGRES_MATERIALIZATION_RUNTIME: "1"') == 1
           and "Run PostgreSQL native materialization proof" not in workflow
           and 'for task in postgresMaterializationRuntimeTest integrationTest; do' in workflow
           and 'grep -Eq "^ZMYBATIS_E2E_TASK task=:${task} outcome=SUCCESS duration_ms=[0-9]+$" e2e.log' in workflow
           and "--continue" not in workflow
           and 'mustRunAfter("postgresMaterializationRuntimeTest")' in
               (REPO_ROOT / "build.gradle.kts").read_text(encoding="utf-8"),
           failures)
    expect("combined IDEA runtime log and independent reports remain in bounded diagnostics",
           "postgres-materialization.log" not in workflow
           and 'paths = [Path("e2e.log")]' in workflow
           and 'for task in ("integrationTest", "postgresMaterializationRuntimeTest")' in workflow
           and all(f"build/{kind}/{task}" in workflow
                   for kind in ("reports/tests", "test-results")
                   for task in ("integrationTest", "postgresMaterializationRuntimeTest")),
           failures)

    expect("E2E failure diagnostics never archive the full IDE test tree",
           "\n            out/ide-tests/tests\n" not in workflow, failures)
    expect("E2E failure diagnostics retain bounded IDE logs and screenshots",
           "out/ide-tests/tests/**/log/idea.log" in workflow
           and "out/ide-tests/tests/**/screenshots/**" in workflow,
           failures)



def check_dependency_submission_main_scope(failures: list[str]) -> None:
    """Guard dependency-scoped default-branch graph submission."""
    workflow = (WORKFLOWS_DIR / "dependency-submission.yml").read_text(
        encoding="utf-8"
    )
    trigger = re.search(
        r"(?m)^  push:\n    branches: \[main\]\n    paths:\n(?P<items>(?:      - '[^']+'\n)+)",
        workflow,
    )
    expected = {
        "**/*.gradle", "**/*.gradle.kts", "**/gradle.properties",
        "**/gradle.lockfile", "**/gradle/dependency-locks/**",
        "**/*.versions.toml", "gradle/**", "buildSrc/**", "build-logic/**",
        "gradlew", "gradlew.bat", ".github/workflows/dependency-submission.yml",
        ".github/workflows/java-lts.yml",
        ".github/workflow-policy/trusted_dependency_submission_validation.py",
    }
    actual = (
        set(re.findall(r"(?m)^      - '([^']+)'$", trigger["items"]))
        if trigger else set()
    )
    expect("dependency submission is limited to Gradle graph inputs",
           actual == expected, failures)
    expect("source and docs changes do not trigger graph submission",
           not ({"src/**", "docs/**", "**", "**/*.kt", "**/*.java"} & actual),
           failures)
    expect("manual submission stays main-only",
           "  workflow_dispatch:" in workflow
           and "github.ref == 'refs/heads/main'" in workflow, failures)
    expect("submission remains cutover-gated and cache read-only",
           "vars.ZMYBATIS_ADS_CUTOVER_DONE == 'true'" in workflow
           and "cache-read-only: true" in workflow
           and "dependency-graph: generate-and-submit" in workflow, failures)


def main() -> int:
    failures: list[str] = []
    check_local_policy(failures)
    check_main_e2e_cache_seed(failures)
    check_dependency_submission_main_scope(failures)
    qualify_scanners = "--qualify-scanners" in sys.argv[1:]
    check_actionlint(failures, qualify_scanners)
    check_zizmor(failures, qualify_scanners)

    if failures:
        print(f"\n{len(failures)} expectation(s) failed:")
        for failure in failures:
            print(f"  - {failure}")
        return 1

    print("\nAll negative/positive controls held.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
