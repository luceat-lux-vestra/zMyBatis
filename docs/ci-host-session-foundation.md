# CI-first host session foundation (zMyBatis #590)

Status: implementation candidate, local and manual targeted diagnostic route. No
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
IDEA method-scoped close behavior and ApplicationInfo remote calls passed
on the first exact targeted run. DataGrip initially failed host identification:
its actual distribution code is DB, not DG. The strict product-code mapper
now recognizes IU/DB only; unknown codes still fail. Both hosts now have exact-head representative scenario PASS on 9fbbd6ba; see
[CI tier and qualification contract](ci-e2e-tier-contract.md). IDEA uses the existing activation seed;
DataGrip uses its own Starter context and strict reporting. Both hash the exact
explicit archive before launch and after readback of the loaded version, and
verify actual product code and process identity. This checks archive provenance
and loaded version, not a digest of every installed binary.

IDEA copies the versioned manual-release Maven project source/pom and checks
the real dependency order entry plus annotation/mapper PSI; DataGrip uses an
XML-only disposable project. Each host starts with no datasource. The
target-discrimination candidate provisions two pinned real PostgreSQL
datasources with distinct disposable logins and one nondefault shared schema.
Read back live UUID, login, driver, schema and persisted UUID; both logins can
execute the sequence predicate, and independent JDBC controls confirm their
default public schema and accessibility of the nondefault schema. The native
result returns session_user and current_schema(), independently resolving the
actual execution datasource UUID via the unique login mapping, not the
requested datasource. A unique sequence proves exactly one invocation and
post-close verification; the exact visible matrix must match all columns.
Direct native console/session object identity, console reuse, normal editor
menu, realistic user data, unsaved Document and full coverage remain pending.
The first IDEA discrimination run (47668403235, exact HEAD 1a2be47) compiled,
passed cold refusal and introspected both sources, but stopped before native
execution because the second datasource was not yet present in the existing
XML at the first persistence check. The bounded save wait now distinguishes
missing entry/file (pending) from malformed, duplicate or wrong driver/UUID
(hard failure); strict post-save reads remain mandatory. IDEA run 47691580132
(exact HEAD cc717e2) proved both persisted UUIDs, remote login getters and
nondefault schema introspection, then timed out selecting the schema. Its
SHA-256-verified diagnostic archive 16006165086 contains a screenshot showing
the open chooser with underscore-containing schema labels rendered without
their first underscore (also informationschema and pgcatalog). The production
chooser passes raw schema names to AnAction(String), consistent with mnemonic
interpretation. This is a distinct product display regression, not evidence
of a missing schema or an SQL execution failure.

The representative execution-target probe uses a unique alphanumeric
nondefault schema to isolate actual connection/schema correctness from label
rendering. The schema remains different from the default public, both sources
remain selectable, and server-side exact target/schema/sequence assertions
are unchanged. Select the uniquely matching popup by its text, fail on typed
refusal, and bound the already-introspected schema wait to 30 seconds.
Underscore-containing datasource/schema/console labels must receive literal
display and selection regression coverage in #589; the observed label defect
is unresolved and cannot be considered covered by this probe. No shipping
code or required gate was changed. Exact HEAD 94aa5d7 passed both IDEA
(47700670500) and DataGrip (47703340662), same candidate archive digest;
both diagnostic artifacts independently hashed and manifest/JUnit verified.

The next candidate replaces the single-select diagnostic ID with the
self-contained native-select-repeat journey: two different statements in the
same saved mapper, two independent PostgreSQL sequence probes and distinct
exact results 731/732, explicit target selection once, no chooser on repeat,
exact preview and actual login/schema for each, both once-only after close.
No extra IDE start, datasource re-provision or mapper mutation. The direct
Database Tools session/client registry must be empty of live JDBC consoles
before the first execution, then contain exactly one valid console across both
sources on the selected datasource after each. Remote IdentityHashMap keeps
the first actual Session and JdbcConsole objects and checks reference identity
of the independently read second objects; Driver reference IDs and identity
hashes alone do not prove identity. The integration-only SDK owner generator
also resolves manager/session/console classes. The actual SDK signatures,
remote identity-map and two-invocation runtime passed on exact df3df7b:
IDEA 47712814003, DataGrip 47716128967, same candidate ZIP digest.
The user now directs IDEA-only intermediate targeted validation; keep the
DataGrip diagnostic route and existing mandatory DataGrip gate, and require
final applicable exact-candidate evidence before replacing existing gates.

IDEA replaces the synthetic repeat ID with customer-mapper-repeat, using
the actual shared Maven sample CustomerMapper resultMap and unchanged
SELECT * FROM customers. Two saved invocations from the real editor context
menu use the same selected nondefault schema and actual native Session and
Console, exact preview and full unordered two-column rows before/after an
independent DB update. Snapshot Document text, selection, caret, unsaved,
active/open files and disk at each boundary. The new shared seed is applied
within the unique schema, accessible to both disposable logins, absent in
their default public schema. Targeted IDEA preloads pg_stat_statements on the
existing pinned PostgreSQL service and creates the extension; routine service
and existing gate remain unchanged. Independent exact JDBC controls calibrate
one parsed query ID and one completed call per login before IDE launch; then
require target call deltas 0/1/2, decoy unchanged, same parsed query ID and
stats epoch/no evictions, no execution before approval, and final post-close
proof. The role/DB/query-ID association and full result witness do not depend
on the product's requested identity or log. No SQL rewrite, counter reset,
extra IDE launch or datasource provisioning. New runtime and actual
extension/counter behavior are unverified; this covers saved RJ02/RJ03,
not unsaved Document, all focus/console-state variants or full RJ01.
Exact IDEA 19e7b02 (47721972465) passed real PostgreSQL extension and
saved customer execution, fresh rows, completed counts and editor checks.
The next bound-xml-journeys scope explicitly requires customer-mapper-repeat
selected in the same run (reject before opening otherwise). The shared session
adds seven actual sample calls: Product qualified include and zero rows,
positive/negative conditional, foreach ordered [2,1], XML-only nested Fields
and JSON. New source selects target once; subsequent same-source invocations
reuse it, all use the prior sole valid native Session/Console. Parameter widgets,
nested generated template, approved SQL tokens and ordered binding metadata
are inspected, exact fresh native matrices and saved editor snapshots checked.
Zero rows require a newly visible actual empty grid with expected column count,
not an absent grid. Independent JDBC controls calibrate each expected literal
SQL on both logins in the explicit schema, demand one completed-call delta
and same parsed query identity, accumulate repeated normalized shapes, and
check calibrated counts and unchanged decoy/epoch before approval, after
execution and after close. Table-backed cases distinguish actual relation;
scalar nested/conditional cases prove login and console, not independent
schema identity. No SQL rewrite or new IDE start. whereIf multi-field,
other tag/type combinations, exact header labels and focus/unsaved behavior
remain pending. Exact IDEA 47731591640 on 4de3b8f compiled successfully and
started PostgreSQL, but the independent bound JDBC calibration failed before
IDE launch. pgjdbc 42.7.15 maps PostgreSQL bool to Types.BIT; the previous
Types.BOOLEAN branch was not appropriate. Read the actual Java object only
for bool, retain string results for all other fixture columns (including bit),
and preserve null rejection for these nonnull expected matrices. One real
admin-only SQL control distinguishes true, false, null, bit and text without
affecting tracked role counters. Add fixture-only expected/actual/type
diagnostics. No new generic JDBC type system, no weakened preview, grid,
binding or execution assertions; native grid renderer remains unchanged until
actual evidence. New PostgreSQL/IDE runtime is unverified. Production
parameter/type simplification is deferred to #593 after CI cutover.

Exact IDEA 47737540117 on 74f264b passed integration compilation and
advanced beyond the JDBC display control and first result comparison,
but failed before IDE launch: completedQueryId assumed only one
top-level counter would change across a JDBC query. Multiple counters
changed; the failure did not identify the other statements. PostgreSQL
17.11 EXPLAIN VERBOSE exposes the underlying planned statement's signed
Query Identifier (same representation as pg_stat_statements.queryid).
Obtain it using EXPLAIN without ANALYZE on the exact expected SQL in each
disposable role/schema, then require precisely one completed call of that
ID per calibration. Retain exact role-to-ID agreement, final calibrated
counts for every tracked ID, no decoy runtime increments, unchanged stats
epoch, and all subsequent cumulative and post-close assertions. Unrelated
driver activity does not decide the identity. No reset, no product hook,
no extra host or broad type validation. Exact IDEA run 47738861803 on
07f5275 passed all seven independent JDBC controls for both roles (five
distinct query IDs), full calibration, cold refusal and both saved customer
invocations in one ordinary host. The first bound case failed before the
parameter dialog: the failure screenshot shows ProductMapper open with the
target line below the editor viewport and a Services tool-window context
menu, not the editor menu. Driver JEditorUiComponent.clickOn(text) computes a
point but does not scroll. Use the already exercised clickOnPosition
navigation to the unique source anchor derived from the actual Document,
check actual active-file caret within that anchor before and after the
physical right click, then require the real Execute (zMyBatis) menu. No
registered-action bypass, screenshot coordinate hardcoding, window hiding,
new launch or weakened editor/result/DB assertions.

Exact IDEA 47741768928 on 9e577a6 reached the correct ProductMapper caret
(28:25), found the real menu item and then timed out awaiting the required
new-source target chooser. Actual idea.log shows late indexing after opening
ProductMapper; it does not establish action dispatch, cancellation or the
exact cause of the lost transition. The product source requires explicit
selection for a new source and the registered action is not DumbAware.
Audit the exact SDK tag idea/263.7307.353, not master: clickOn(text) uses
the visual line top, clickOnPosition uses its center, postClick explicitly
addresses a showing/enabled component without screen-position interception,
and JTextComponentUI.setText is EDT-dispatched. Use focus/smart readiness,
the actual visible caret point for right-click, exactly one enabled menu
item, a single addressed postClick and the captured menu component's
closure; closure alone never proves dispatch. Require the actual chooser
or expected stage and fail on an unexpected skipped chooser. The product's
parameter dialog populates widgets asynchronously; wait for the exact
visible field count, use the SDK EDT setter and read back values, preserve
the real Fields/JSON tab and template checks, then submit the actual enabled
OK button once. Add case/stage markers. No action ID fallback, retry,
hardcoded screen coordinates, production change or reduced assertions.
The precise cause of the prior no-chooser event remains unproven.

Exact IDEA 47745467464 on 82ea7d6 failed at compileIntegrationTestKotlin
before any fixture or IDE invocation: the pinned Driver SDK ScrollingModel
proxy exposes only scrollTo and scrollToCaret, not getVisibleArea.
The same idea/263.7307.353 platform ScrollingModel.java does declare
Rectangle getVisibleArea(), and Driver.kt exposes cast(instance, KClass)
for another remote interface on the same object. Explicitly map just
that platform method in FoundationScrollingViewport and cast the existing
remote scrolling model before checking its visible rectangle. No change
to the intended viewport/gesture behavior, input path, DB assertions or
other scenarios. New full Gradle/IDE runtime remains unverified.
#591 RED/#592 unsaved preservation, #573 and literal-label defect remain
independent; no release readiness claim.

## Bounded local diagnostic

Use an explicitly built exact candidate ZIP (version must match the installed
plugin), independently computed SHA-256, a disposable PostgreSQL fixture per
the existing E2E contract, and the appropriate GUI display/license environment.
Set absolute ZMYBATIS_E2E_PLUGIN_ARCHIVE, ZMYBATIS_E2E_CANDIDATE_VERSION,
ZMYBATIS_E2E_CANDIDATE_SHA256 and ZMYBATIS_FOUNDATION_SCENARIOS
(cold-refusal,customer-mapper-repeat,bound-xml-journeys for IDEA; cold-refusal,native-select-repeat
for DataGrip, or one explicit ID). The customer local diagnostic requires
a disposable PostgreSQL with pg_stat_statements preloaded, compute_query_id
enabled and the extension installed in public. Run either:

    ./gradlew -PzmybatisE2eTaskTiming=true ideaFoundationDiagnostic
    ./gradlew -PzmybatisE2eTaskTiming=true dataGripFoundationDiagnostic

Only these diagnostic tasks select the new class. They never use task-cache/up-to-date
results and are excluded from Kover's default check graph. GitHub Actions can
invoke them only from the explicit exact-SHA manual E2E dispatch route. The plugin Gradle
task graph may still invoke buildPlugin; measure and verify actual graph before
claiming reuse or excluding dependencies. The explicit archive—not a newly
built fallback—is installed by Starter. Logs separate context/activation,
launch, ready, Maven, target, scenario body and cleanup; targeted success
markers are separate from authoritative routine evidence.

## Bounded manual CI diagnostic

Use the existing non-publishing e2e-main.yml workflow on the candidate branch.
Select one host, explicit scenario IDs and the full branch commit SHA.
Example (from a checkout of the candidate branch):

    gh workflow run e2e-main.yml --ref "$(git branch --show-current)" \
      -f diagnostic_host=IDEA \
      -f diagnostic_scenarios=cold-refusal,customer-mapper-repeat,bound-xml-journeys \
      -f diagnostic_expected_sha="$(git rev-parse HEAD)"

Use DATAGRIP with native-select-repeat only for explicitly required
DataGrip qualification, not intermediate iteration. The route validator rejects
non-dispatch events, unexpected hosts/callers, stray routine inputs, invalid
or duplicate scenario IDs and mismatched dispatch/checkout/expected SHA.
The scenario registry rejects unknown IDs. The selected existing host job
builds its exact candidate, retains read-only Gradle cache behavior,
runs only the targeted host task, skips restart-only setup and legacy suite
work, and uploads separate foundation-targeted evidence with scope and hash.
The workflow validates the actual terminal report. Diagnostic failures retain full
Gradle exception causes and nested Starter log/screenshot paths; this avoids
losing the real error behind a DriverWithContextError wrapper. Routine/manual without
diagnostic inputs, PR validation and main cache prime retain existing routes.
Neither targeted result is authoritative Merge Gate or release evidence.
No claim that the platform Gradle plugin avoids a redundant build task until
its actual graph and timing are inspected.

## Pending cutover

Build already packages the PR artifact once; IDEA/DataGrip download it; unit,
verifier and analysis do not need Build. No change to that DAG in this slice.
E2E main/manual has distinct packaging/cache paths. Release has CodeQL/Qodana
preflight but no reusable exact-E2E publication gate. The adapter has representative cross-host console identity proof; before
routine/extended reclassification add #589 normal user journeys and lower-layer replacement evidence, and prove the trusted
scope/evidence collectors and exact release candidate qualification. Preserve #591 RED,
#573/#592 independent blockers and #561 NO-GO. Extended restart/SCRAM/scale
needs fail-closed applicable-change and exact-candidate release enforcement.
No new CI jobs, shards or release publication to test the architecture.
