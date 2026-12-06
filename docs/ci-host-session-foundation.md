# CI-first host session foundation (zMyBatis #590)

Status: implementation candidate, local diagnostic adapter source only. No
authoritative workflow or release cutover. The existing routine tasks and
required evidence remain unchanged until replacement proof is complete.

## Architecture

The shared test-only execution kernel owns explicit scenario selection,
cold-to-configured state transitions, mandatory/deferred observations, one
ordinary process, and LIFO cleanup. A successful report follows process close,
deferred observations and fixture cleanup. It is scope evidence, not a gate.

The new StarterHostSession diagnostic adapter uses one ordered JUnit method
for the entire selected plan, so Starter's native method ownership suffices:
no per-scenario JUnit process boundary, no global supervisor override.
Actual method-scoped close behavior and new ApplicationInfo remote signatures
still require runtime verification. IDEA uses the existing activation seed;
DataGrip uses its own Starter context and strict reporting. Both hash the exact
explicit archive before launch and after readback of the loaded version, and
verify actual product code and process identity. This checks archive provenance
and loaded version, not a digest of every installed binary.

IDEA copies the versioned manual-release Maven project source/pom and checks
the real dependency order entry plus annotation/mapper PSI; DataGrip uses an
XML-only disposable project. Each host starts with no datasource, then
configures one pinned real PostgreSQL datasource and reads its UUID, driver and
explicit schema. A unique real sequence guards the diagnostic query and
provides before/after execution counts and post-close verification; visible
native tables are matched by exact matrix, not any-cell matches. Actual
console UUID/schema, normal editor menu use, realistic user data, unsaved
Document, multiple/reused consoles, and full product coverage remain #589
migration obligations. Registry identity is not independent proof of console
identity. Neither the synthetic query nor a diagnostic pass proves release readiness.

## Bounded local diagnostic

Use an explicitly built exact candidate ZIP (version must match the installed
plugin), independently computed SHA-256, a disposable PostgreSQL fixture per
the existing E2E contract, and the appropriate GUI display/license environment.
Set absolute ZMYBATIS_E2E_PLUGIN_ARCHIVE, ZMYBATIS_E2E_CANDIDATE_VERSION,
ZMYBATIS_E2E_CANDIDATE_SHA256 and ZMYBATIS_FOUNDATION_SCENARIOS
(cold-refusal,native-select, or one explicit ID). Run either:

    ./gradlew -PzmybatisE2eTaskTiming=true ideaFoundationDiagnostic
    ./gradlew -PzmybatisE2eTaskTiming=true dataGripFoundationDiagnostic

Only these new local diagnostic tasks select the new class. They fail on
GitHub Actions, never use task-cache/up-to-date evidence, and are excluded
from Kover's default check graph. No workflow invokes them. The plugin Gradle
task graph may still invoke buildPlugin; measure and verify actual graph before
claiming reuse or excluding dependencies. The explicit archive—not a newly
built fallback—is installed by Starter. Logs separate context/activation,
launch, ready, Maven, target, scenario body and cleanup; targeted success
markers are separate from authoritative routine evidence.

## Pending cutover

Build already packages the PR artifact once; IDEA/DataGrip download it; unit,
verifier and analysis do not need Build. No change to that DAG in this slice.
E2E main/manual has distinct packaging/cache paths. Release has CodeQL/Qodana
preflight but no reusable exact-E2E publication gate. Before routine/extended
reclassification: validate the adapter against real configured SDKs, record
actual targeted diagnostic outcome and launch count, then add #589 normal
user journeys and lower-layer replacement evidence. Preserve #591 RED,
#573/#592 independent blockers and #561 NO-GO. Extended restart/SCRAM/scale
needs fail-closed applicable-change and exact-candidate release enforcement.
No new CI jobs, shards or release publication to test the architecture.
