# Contributing

zMyBatis is a public Apache-2.0 repository. This document covers contribution mechanics. [AGENTS.md](AGENTS.md) is the engineering/review contract, and [docs/test-contracts.md](docs/test-contracts.md) states what the internal `Test` job actually proves.

## Before you start

- Read [AGENTS.md](AGENTS.md) for the current enforced baseline, known product gaps, and exact-HEAD review rules.
- Read [SECURITY.md](SECURITY.md) for vulnerability reporting instead of opening a public PR.
- If a change touches `.github/workflows/`, `.github/workflow-policy/`, `.github/dependabot.yml`, or `.github/merge-gate-policy.yml`, treat the checked-in trust/release policy as executable governance, not documentation-only guidance.
- Do not fold product/Leap redesign into a repository-governance change merely because the same audit exposed both.

## Branching and PRs

- Branch from a freshly read `main` and record the base SHA for tracked hardening/architecture work.
- Keep one independently reviewable purpose per PR. Follow the repository-local [EG-AI-001 execution policy](docs/engineering/agent-execution-policy.md) and [agent recovery](docs/engineering/agent-recovery.md) for authorization, checkpoints, and exact evidence.
- `main` is squash-only. A prior PASS is invalid after any HEAD movement.
- Treat same-repository and fork PR source as untrusted input for workflow authority decisions.

## Required evidence before review

Run the narrowest evidence capable of falsifying the changed contract and record it in the PR description.

- Documentation-only changes: use the narrow syntactic scope in `AGENTS.md` and the actual `.github/workflows/build.yml`. The canonical `.github/merge-gate-policy.yml` owns the component set: nine non-E2E components must succeed (including dependency submission validation and scope checks), and Starter / Driver E2E must be skipped for this scope. Product Build/Test/Qodana/Plugin Verifier work is non-applicable; Lint workflows and Dependency Review still run. The single PR scope job uses immutable base/head and merge-parent identity, with both paths of renames represented as delete/add; unknown scope restores ordinary validation. Build, Test, Verify and E2E consume that one decision. Documentation review still must establish claim correctness.
- Product code: `./gradlew check`; `./gradlew buildPlugin`; `./gradlew verifyPlugin` when IntelliJ/Database API compatibility is plausibly affected.
- Workflow/policy changes: `python3 .github/workflow-policy/test_policy.py` and `python3 .github/workflow-policy/test_release_provenance.py` as applicable. The internal `Lint workflows` job additionally runs immutable-pin checks, trust-boundary checks, required-context/release-provenance checks, actionlint, and zizmor.
- Parsing/parameter/evaluation/rendering changes: add or update a falsifiable product contract test. See `docs/test-contracts.md`; the old template/debug tests were removed and must not be cited as evidence.
- Session/Database Tools lifecycle changes: distinguish pure automated evidence from real IDE/database platform evidence instead of claiming unit tests cover both.
- Every change: record E2E applicability under [docs/e2e-testing.md](docs/e2e-testing.md). When process-level evidence applies, run the maintained Starter/Driver scenario on the exact final PR HEAD; E2E is not an unconditional required context for lower-level-only changes.

CI green is necessary, not sufficient. UNKNOWN/UNVERIFIED evidence is not a PASS.

## Local IDE SDK

Build and test with the current Java LTS selected by CI. The default SDK is the vendor-distributed IDEA Ultimate
version in `gradle.properties` (2026.3.0.1). DataGrip 2026.3
runtime and verifier are separately pinned; the minimum supported build is 263. If a local environment cannot
mount the macOS installer, use an existing installation of that exact version:

```sh
./gradlew check buildPlugin -PlocalPlatformPath='/path/to/IntelliJ IDEA.app'
```

Record its `product-info.json` version/build and the JDK used with local evidence.
This developer override does not change the CI SDK, Plugin Verifier targets or
Starter/Driver IDE release; those checks still use the declared vendor versions.

## Changing CI/workflow policy

- Never weaken `.github/workflow-policy/check_trust_boundary.py`, `check_pins.py`, required-context/release-provenance checks, actionlint, or zizmor to make a finding disappear. Fix the underlying state.
- Repository-owned negative fixtures remain binding. Routine CI scans actual workflows; qualify changed actionlint/zizmor versions or invocation with `python3 .github/workflow-policy/test_policy.py --qualify-scanners` and record the result in that change's review evidence. Do not repeatedly test third-party scanner fixtures on unrelated PRs.
- If the required `Merge Gate` contract or one of its component jobs changes, update `.github/merge-gate-policy.yml` in the same PR.
- `release.yml` is part of the current hardened workflow review surface. It is checked for immutable action pins, permissions/credential boundaries, actionlint/zizmor findings, and the dedicated SemVer/tag/artifact publication-provenance contract.
- Do not add a manual UI-test workflow unless the repository also contains real UI tests whose result is meaningful evidence. Template IDE/robot-server startup alone is not a test contract.

## GitHub Actions lifecycle

Research and temporary workflows should stay off the protected default branch
where practical. If an exceptional ephemeral workflow is checked in under
`.github/workflows`, filenames beginning with `research-`, `temporary-`,
`tmp-`, or `experiment-` must include non-empty `# lifecycle-owner:` and
`# lifecycle-retire:` header comments.

Historical Actions runs/artifacts are not automatically evidence. Preserve them when a concrete issue, PR, R2A campaign, security/release decision, benchmark, or migration record consumes them as immutable proof. Orphaned temporary/research/one-off history with no such consumer may be deleted after exact workflow-ID/path/run-count validation; never delete evidence-bearing history solely for sidebar cosmetics. Old run history is not a reason to keep or recreate obsolete workflow source.

## Release changes

The active release policy is documented in AGENTS.md section 9 and enforced by `.github/workflow-policy/check_release_provenance.py`.

- Ordinary PR CI uses the deterministic non-publishing development path; merged main does not repeat the same product-validation suite.
- Publication tags follow protected `vMAJOR.MINOR.PATCH[-PRERELEASE]` identity; the supported publication line starts at `v1.0.0` and rejects `v0.x` tags.
- The plugin version is the validated tag with one leading `v` removed.
- Release tag ancestry, artifact version, signing, and Marketplace publication must stay bound to that one effective version.
- Production publication runs through the `jetbrains-marketplace` GitHub Environment and records a pending digest-bound identity before the irreversible Marketplace call; an ambiguous pending identity is a hard stop, not permission to republish.
- A completed identity is replay-safe only when the immutable tag/source and signed GitHub Release asset digest still match.
- Follow `docs/release-recovery.md` for any pending/ambiguous partial publication; do not infer Marketplace absence from a failed workflow.
- Do not reintroduce timestamp/CalVer publication identity or ordinary-main draft-release synthesis.

## Dependabot PRs

Gradle and GitHub Actions updates arrive grouped by `.github/dependabot.yml`. A GitHub Actions bump changes a pinned full SHA and its readable version comment together. Platform/IDE compatibility bumps require Plugin Verifier evidence, not only compilation/tests.
