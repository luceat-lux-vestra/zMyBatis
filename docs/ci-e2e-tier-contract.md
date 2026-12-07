# CI tier and candidate qualification contract (#590)

Status: shadow policy and architecture decision; no authoritative cutover.
The existing Build DAG, routine E2E tasks, merge policy and release publication
remain unchanged. Targeted diagnostics cannot authorize routine or release.

## Verified foundation

Exact source 9fbbd6ba031427bd75c924af63a978d8d0c873d6:
- IDEA [47665511354](https://github.com/luceat-lux-vestra/zMyBatis/actions/runs/47665511354):
  267s workflow, 88.420s diagnostic task, 87.538s session, one ordinary IDE
  PID4155 plus activation PID3868; host IU-263.7307.353.
- DataGrip [47661617602](https://github.com/luceat-lux-vestra/zMyBatis/actions/runs/47661617602):
  345s workflow, 73.168s task, 71.447s session, one ordinary IDE PID4088;
  host DB-263.7307.336.
- Both terminal reports PASS for cold-refusal/native-select, exact candidate
  version 0.0.0-validation.sha9fbbd6ba0314 and same archive SHA-256
  4af30ff5268597c70ab7dec46e688c28c2950b1a0b797546e52ea2dee26c08c4.
- Raw job logs and artifact metadata verified. New successful artifact ZIP
  bytes not independently hashed. Old DataGrip RED evidence is retained.
  Neither timing establishes a comparable complete routine-CI improvement.

## Target execution graph

    PR scope / Java resolver
      |-- deterministic unit + fixture + analysis + verifier (no ZIP dependency)
      |-- package exact candidate once
            |-- IDEA routine session
            |-- DataGrip routine session
      |-- workflow policy / dependency review
      +-- Merge Gate: required jobs and applicable qualification evidence

Use existing two host jobs. Routine host setup/provisioning occurs once,
then ordered scenarios assert real user outcomes and independent DB proofs.
A justified two-process extended restart is a separate lifecycle, not a
routine scenario launch. Do not fan out one runner per claim. Existing
parallel independent jobs should not acquire a dependency on packaging.
The exact-candidate handoff remains one archive with source SHA, version,
digest, toolchain and platform identity. Avoid adding a second cache writer.
For targeted feedback keep the proven selected-host manual route; it is
non-publishing, read-only cache and scope-specific evidence.

| Tier | Proof | Trigger |
| --- | --- | --- |
| Local contracts | Semantic/safety/fixture/state/qualification controls | Every applicable PR |
| Routine IDEA and DataGrip | #589 normal user journeys, cold refusal, native target/result, editor invariants | Every ready product PR |
| Extended IDEA restart/SCRAM | Actual cross-process persisted target and credentials | Relevant or unknown PR scope; always before new release |
| Extended IDEA large project | Actual qualified mapper expansion and bounded liveness | Relevant or unknown PR scope; always before new release |
| Targeted | Explicit diagnostic IDs and exact archive | Developer request only |

Cold host evidence remains in routine; no third-party or other specialized
claim is removed or reclassified by this document. The ledger must prove
replacement coverage before removing any current required evidence.
The connection/schema discriminator candidate uses distinct datasource logins,
a nondefault schema and server-side session_user/current_schema() readback.
Both exact 94aa5d7 host runs proved representative execution target
discrimination. The follow-up native-select-repeat candidate independently
enumerates live Database Tools sessions/consoles and compares actual object
identity with a remote identity map, with two per-invocation DB witnesses.
Both IDEA and DataGrip repeated-invocation exact-head df3df7b runs passed. Intermediate targeted checks are now IDEA-only by user direction; final mandatory cross-host evidence remains required before gate replacement. The IDEA customer-mapper-repeat candidate migrates the literal ordinary resultMap journey with independent completed query counts and saved editor snapshot; exact IDEA 19e7b02 passed. The next candidate adds seven bound/dynamic/nested UI invocations on the explicit customer prerequisite with independent query-ID cumulative witnesses and zero-row native grid evidence; actual new runtime unverified. #591 RED
(unsaved Document/disk mutation) remains a required regression, #573/#592
remain independent blockers and #561 is NO-GO.

## Fail-closed applicability, shadow only

e2e_scope.py models two initial extended claims. A complete trusted changed
file set is required, including both ends of renames and expected count.
The only proposed exemptions are README and isolated Kotlin unit test
sources in core/mybatis-engine; no root tests, shared E2E fixtures, resource
files, product, Gradle, workflows, policies or unfamiliar paths. Manual and
release qualification require both. Review actual Git mode/symlink changes,
packaging/source-set isolation and trusted metadata collection before using
any exemption; the current function has no Git mode/provenance information
and is NOT allowed to authorize a skip. A candidate must not classify its
own policy change. Future collector executes policy from a trusted base
and verifies the full diff against immutable base/head, including pagination,
file modes and merge-base semantics. Unknown or incomplete => both extended
claims required. Keep current mandatory E2E until actual replacement and
collector negative controls pass.

## Exact candidate qualification, shadow only

The normalized evidence validator requires all applicable claims exactly
once with EXTENDED mode, IDEA host, exact source SHA, version and archive
digest, PASS and independently trusted run IDs. It rejects targeted and
routine scope, missing/duplicate claims and mismatches. A successful
normalized record is not an attestation of its provenance. The later
collector must validate repository/workflow/ref identity, trusted policy
version, exact run/attempt, required successful job/step attestations,
complete nonexpired artifact listing, downloaded bytes/digest, claim report
and candidate manifest, before passing normalized data to this validator.
Never trust a run ID or PASS field from a candidate-produced JSON alone.

Release currently checks exact-source CodeQL and Qodana, then builds and
signs the release version. For a new release, use the actual release-version
unsigned ZIP and its digest, not the differently versioned PR validation
archive. Qualify that identical immutable archive for routine plus all
extended claims before signing, publication or Marketplace mutation; then
verify signing provenance links the signed bytes to that qualified input.
Preserve idempotent completed-publication recovery without treating recovery
as new qualification. If exact evidence is missing, fail closed; no tag or
release creation to exercise the design. Integration with protected-main
trust and the release recovery policy remains a separate implementation.
Human GO and unresolved product blockers are independent constraints.

## Work order / measurement

1. Finish native console identity oracle and routine scenario registry on
   the verified host lifecycle. Allocate #589 journeys by proof, not legacy
   methods/count. Keep restart and scale proof in the current gate.
2. Implement trusted diff/evidence collectors and extended execution on the
   same candidate. Wire non-publishing shadow observations first; prove
   invalid/absent/expired/incorrect evidence fails and no skip is authorized.
3. Implement exact release qualification and required gate integration;
   validate before removing the legacy mandatory tasks.
4. Measure complete comparable warm routine PR DAG critical path, queue,
   runner minutes, setup, build, activation, import, provisioning, scenario
   and cleanup. Desired <=10m toward8m is a hypothesis, not a release gate.
   Latest IDEA packaging44s, diagnostic Gradle145s, integration compile11.532s,
   second buildPlugin95ms; DataGrip packaging77s, diagnostic Gradle188s,
   compile21.074s, second buildPlugin85ms. Prioritize actual IDE lifecycle
   duplication and measured initialization, not presumed duplicate packaging.
