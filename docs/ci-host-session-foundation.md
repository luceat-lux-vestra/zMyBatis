# CI-first host session foundation (zMyBatis #590)

Status: implementation candidate; not an authoritative CI cutover. See #590 for
architecture and #589 for user-journey obligations. Existing mandatory workflows,
test filters, native gate and release publication remain unchanged.

The ordinary execution kernel is test-only, shared by unit controls and future
Starter host adapters. A host plan owns one ordinary process and a disposable
fixture. A cold prerequisite runs before provisioning; targeted selection
provisions its own prerequisites and cannot stand for the complete routine plan.
The host adapter must observe actual state, loaded candidate version, archive
digest, process identity and target identity; no production hook or fake oracle
is permitted. Scenario implementations declare mandatory observations and
post-close checks, register acquired resources immediately, and verify actual
UI and independent database evidence. No success report is emitted until the
process closes, all required deferred checks pass and fixtures close.

This kernel deliberately does not implement Starter API ownership, native UI
locators, Maven provisioning, restart qualification, changed-path classification,
artifact publication, or Merge Gate / release authority. A complete routine
registry and real adapter evidence are required before existing tests move or
are retired. Extended restart/SCRAM/scale qualification needs a separate
fail-closed applicable-change and exact-candidate release contract before
displacing required checks. Preserve #591's actual unsaved-file failure and
#573/#592 as independent open product blockers.

Current DAG audit: Build packages PR candidate once; IDEA and DataGrip already
download its artifact. Test, verifier, and analysis are independent of Build.
E2E main/manual has separate packaging/cache paths. Gradle currently selects
legacy test classes explicitly. Release has CodeQL/Qodana preflight but no
reusable exact-E2E publication gate. No new job, shard, workflow dispatch,
or cache-policy change is introduced by this kernel. Optimize the actual
host lifecycle first and re-audit the end-to-end gate before switching.

Next: implement Starter-backed ordinary host adapters, actual fixture/provision
and candidate observation; add representative cold/positive user journeys
and independent DB/UI observations. Migrate requirements rather than JUnit
names, then prove full routine and extended enforcement before cutover.
