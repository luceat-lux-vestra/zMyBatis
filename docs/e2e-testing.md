# Starter / Driver process-level testing

Completed issue #130 established the repository-wide process-level integration/E2E boundary for zMyBatis. This document is the maintained operating contract for that harness.

The target proof path is:

`real IDE process -> exact packaged plugin -> controlled real project -> production service/action wiring -> observable result or refusal`

This layer complements, rather than replaces, core/unit tests and IntelliJ project fixtures. Detailed semantic edge cases remain at the lowest test layer that can prove them reliably.

## Maintained process scenarios

`ZMyBatisStarterDriverE2ETest` and `ZMyBatisSharedPostgreSqlE2ETest` target the **actual IntelliJ IDEA Ultimate 2026.3** process on the current Java LTS. The exact packaged plugin must complete these maintained PostgreSQL scenarios before 2026.3 runtime support can be claimed:

1. **Packaged-plugin / production-service happy path** (first claim of the combined no-database scenario in item 10)
   - installs the exact `buildPlugin` archive into a fresh scenario IDE process;
   - copies the versioned sample project into a fresh temporary directory;
   - opens the project and waits for supported background-indicator readiness;
   - reaches the shipping `ZMyBatisSettings` application service over Driver JMX/RMI and asserts its typed production result.
2. **Registered-action / PostgreSQL zero-binding golden path**
   - creates a real PostgreSQL datasource through Database Tools using the pinned pgJDBC fixture;
   - opens the canonical zero-binding mapper and invokes the registered `zMyBatis.Execute` action;
   - selects the exact datasource plus explicit `public` schema through the shipping chooser;
   - observes the real `SqlPreviewDialog` and requires its SQL to equal the exact DB-neutral zero-binding artifact text;
   - clicks `Execute` and waits for a real Database Tools `TableResultView` cell containing the expected value.
3. **Registered-action / multi-binding materialized-native golden path**
   - reuses the maintained PostgreSQL datasource creation boundary;
   - invokes `zMyBatis.Execute` for a mapper whose input expands to two ordered BIGINT bindings;
   - selects the exact datasource + explicit `public` schema and verifies ordered binding/approved artifact authority;
   - materializes the supported plan with no unconsumed binding markers;
   - describes the exact approved SQL using independent pinned pgJDBC metadata and checks ordered PostgreSQL column labels (`result_value`, `second_value`) without executing it; requires a fresh native Database Tools `TableResultView` with exactly one indexed row and two ordered values `7`, `8`, and one evaluation of a unique PostgreSQL sequence predicate in the isolated target database; the JDBC labels do not establish the visible UI header renderer contract;
   - rejects a separate `zMyBatis: Query Result` modal.
4. **Promoted ordinary-mapper metadata / built-in parameterType path**
   - carries the historical #510 R05 claim into the exact packaged registered action;
   - declares `parameterType="long"` on the XML statement rather than stripping or rejecting it during whole-document preflight;
   - enters one scalar through the normal contract dialog and requires placeholder SQL plus Long/BIGINT/LongTypeHandler binding metadata;
   - materializes the supported bound plan and observes the value in the native Database Tools result grid; a separate prepared-result modal is rejected.
5. **Target-derived databaseId selection path**
   - declares both PostgreSQL-specific and default variants for one XML statement id;
   - selects the real PostgreSQL datasource + explicit `public` schema through production UI;
   - requires preview/result `2620` from the PostgreSQL variant and rejects the default `2600` result.
6. **Mutation-declaration approval path**
   - declares an XML `<update>` while ordinary SQL Preview is disabled;
   - requires the final-plan preview anyway because statement kind is mutation evidence;
   - cancels a real disposable UPDATE and requires no result grid, an unchanged independent PostgreSQL sequence sentinel and unchanged row state, including after IDE shutdown; then executes the exact SQL via independent auto-commit JDBC to prove both observation channels respond.
7. **Unsupported Provider annotation path** (last claim of the combined no-database scenario in item 10)
   - opens a real direct Java `@SelectProvider` method in the packaged IDE;
   - invokes the registered action and requires the explicit `zMyBatis: Provider Not Supported` notice;
   - no datasource or alternate execution route is involved.
8. **Registered XML raw-interpolation confirmation path**
   - declares `${}` in the XML mapper while using a real Java mapper method for caller-input authority;
   - reuses the maintained PostgreSQL datasource/explicit-schema path;
   - verifies raw interpolation forces final-SQL preview even when the ordinary preview setting is disabled;
   - cancels at approval, requires no native result grid and an unchanged nontransactional PostgreSQL sequence through IDE shutdown; an independent JDBC execution of the same SQL then proves the sentinel responds.
9. **Registered direct-Java-annotation raw-interpolation path**
   - opens a real Java mapper method with direct `@Select` plus explicit `@Param` provenance and invokes the registered `zMyBatis.Execute` action from that source;
   - uses the same maintained PostgreSQL datasource/explicit-schema lifecycle and keeps `sqlPreview=false` so raw interpolation itself must force approval;
   - cancels one exact raw artifact and checks that it creates neither a native result grid nor native query-history entry and does not advance the server sequence;
   - invokes the same method again, proves the prior raw value was not retained, approves a different exact SQL artifact, observes its native result value, verifies exactly one server-side sequence increment after IDE shutdown, and verifies literal executed SQL bytes exist and cancelled SQL bytes do not exist across every regular history file (read errors fail the test). If Database Tools leaves Output foregrounded, the fixture may select the uniquely rendered `RESULT_VALUE:integer` tab when no native grid is visible, with at most three attempts spaced at least two seconds apart; the actual fresh single-cell grid and execution count remain required. The log distinguishes observation without a test click from attempted explicit tab selection and records the attempt count; executable decision controls cover first click, cooldown, retry limit, visible grid and ambiguous label. Driver lookup timeouts leave the observation unknown, never prove an empty grid, and a click with uncertain delivery consumes one attempt and the same cooldown. This does not establish automatic result-tab activation or permit SQL retry/output-text substitution;
   - the build-tool-free Starter sample supplies minimal source stubs for the MyBatis annotation FQNs so Java PSI can resolve the direct annotation; real MyBatis 3.6.0 annotation resolution remains independently covered by the Java source-adapter project fixture.
10. **Combined packaged-service and registered-action fail-closed no-datasource path** (#585)
   - opens the mapper fixture in a fresh IDE process without any datasource, with the independent Java Provider source prepared before startup;
   - verifies the shipping service/default setting (item 1), then invokes the real production action from the supported XML statement context;
   - requires the typed `zMyBatis: Execution Target Unavailable` refusal instead of preparation or execution;
   - after dismissal, requires no datasource, no native result grid and unchanged default setting, then exercises the independent Java Provider method and explicit Provider refusal (item 7);
   - checks the same clean observable boundary before, between and after the actions; logs separate fixed claim markers. These are the first claims of the class-owned ordinary process, before any datasource registration or setting writes. Provider is exercised after a refused XML action, not an independent cold IDE launch.
11. **Large multi-mapper / persisted-target registered-action regression**
   - generates 256 inert mapper XML documents across eight module-shaped resource trees plus one root mapper and one shared-fragment mapper, and writes the `resultMap`-bearing `CustomerMapper.xml` (`SELECT * FROM customers`);
   - immediately after switching to the fresh project/datasource with no prior native grid and `sqlPreview=false`, asserts zero valid native JDBC consoles and then invokes `Execute (zMyBatis)` from the real editor context menu on `CustomerMapper.xml`, selects PostgreSQL + explicit `public`, and requires the fresh visible native `customers` grid without any test-side result-tab click while preserving editor text, revision, caret, selection, open files, and disk state (`ZMYBATIS_573_COLD_CUSTOMER`);
   - uses qualified cross-document `<include>` references so the shipping action must traverse the real lazy project-expansion/source-selection boundary instead of the root-only fast path;
   - runs the zero-binding statement with ordinary SQL Preview disabled, selects PostgreSQL + explicit `public`, and requires native result value `7007`;
   - invokes a bound statement from the **same mapper file** so the exact persisted target must be reused with no datasource/schema chooser;
   - requires the parameter dialog to become reachable under that real-project mapper load, submits `41`, and requires native Database Tools result value `42`;
   - emits `ZMYBATIS_E2E_REAL_PROJECT_SCALE` observations for generated mapper count and visible-action phases. The bounded waits are liveness guards, not latency SLAs.

No production method exists solely for this harness. The process database stack uses only pinned pgJDBC on the `integrationTestImplementation` graph; before IDE startup, the test copies that JAR into the isolated Starter config and records it as a local Driver Files library. The ordinary IDEA and DataGrip database scenarios use `PostgreSqlStarterFixture` to register the pinned driver and a real datasource through Database Tools APIs, perform initial introspection, require the live explicit `public` schema, and verify the persisted driver reference and datasource UUID. The IDEA restart scenario uses the same API fixture with an explicitly persistent Database Tools credential and a disposable non-superuser PostgreSQL role whose host authentication requires SCRAM. It independently rejects wrong and missing passwords, checks correct-role queries before and after IDE restart, and verifies both persistent credential readback and the exact datasource identity. The ordinary trust-backed no-auth fixture does not prove credential persistence. The shipping datasource/schema chooser and downstream native result/history assertions remain product evidence, not fixture setup substitutes. No H2-specific cold-datasource/introspection harness participates in #448 evidence.

### Separate DataGrip host scenarios

`ZMyBatisDataGripStarterDriverE2ETest` is a separate host proof against DataGrip 2026.3. It never treats the IDEA Ultimate suite as DataGrip evidence.

It installs the exact same packaged plugin ZIP and proves three bounded claims:

1. **Packaged plugin/service smoke** — DataGrip starts under a strict Starter `CIServer` failure boundary with no IDEA-only exception exemption, the zMyBatis plugin loads, and the shipping `ZMyBatisSettings` service is callable.
2. **Registered XML action fail-closed path** — a real XML mapper is opened in DataGrip, the registered `zMyBatis.Execute` action is invoked, and with no datasource configured the shipping path reaches the typed `zMyBatis: Execution Target Unavailable` refusal without an IDE fatal error or stale dialog.
3. **Bounded XML materialized-native PostgreSQL path** — the DataGrip job starts the pinned PostgreSQL image, registers its pgJDBC driver through Database Tools, selects `public`, and executes the XML-only `<bind>`-generated BIGINT binding after approved-plan materialization. The native `TableResultView` must contain `41`; a separate zMyBatis result modal must not appear.

Each scenario closes its DataGrip process through `useDriverAndCloseIde` and emits a `ZMYBATIS_HOST_EVIDENCE host=DATAGRIP` record with release, scenario, result, shutdown state and observed duration. These durations are observations, not latency SLAs.

This host proof deliberately does **not** claim Java-annotation parity, every DBMS/dialect, or IDEA's broader PostgreSQL matrix. The supported bound case is XML-only and proves native Database Tools result presentation. Java PSI availability is not inferred from IDEA Ultimate, and the IDEA Ultimate PostgreSQL golden path remains the fuller host authority. DataGrip 2026.3 Plugin Verifier evidence is required alongside this process proof; the minimum IDE build is 263.

## Local execution

Run each host suite separately from the normal fixture suite:

```bash
./gradlew integrationTest
./gradlew dataGripIntegrationTest
```

`integrationTest` is the IntelliJ IDEA Ultimate suite. `dataGripIntegrationTest` targets DataGrip 2026.3 and filters to the DataGrip-specific process class.

For local runs, the IntelliJ Platform Gradle Plugin's `testIdeUi` task still supplies `path.to.build.plugin` from `buildPlugin`. In PR CI, however, the canonical `Build` job checks out the exact PR head, builds one uniquely versioned `0.0.0-validation.sha<HEAD>` distribution, uploads that ZIP without unpacking it, and records its SHA-256 in `validation-candidate-manifest.txt`. IDEA and DataGrip download that same artifact, verify the manifest/hash, and set `ZMYBATIS_E2E_PLUGIN_ARCHIVE`; Starter installs that exact ZIP. PR runtime also sets the UI task archiveFile input directly to the verified ZIP using the workflow-revision init adapter, so it does not run buildPlugin or searchable-options producer tasks. The runtime log is checked for unexpected producer packaging tasks. Restart preflight uses root :testClasses rather than selecting every subproject's tests. Local/manual defaults and full Build packaging remain unchanged. For ready extended PRs with independently validated identical PR HEAD and synthetic merge trees, full Plugin Verifier runs after immutable ZIP publication on the Build runner, reusing its environment. Both host report trees and exact candidate identity are required, and Merge Gate verifies the successful colocated proof against Build outputs. If the trees differ or equivalence cannot be established, the original independent verifier route remains authoritative. The colocated verifier uses a fresh exact-HEAD worktree and checks tracked and non-ignored untracked source before and after execution and rejects any newly created build/distributions directory or unexpected producer task; its Gradle home and runner are shared, not a security isolation boundary. The full verifier has its own 60-minute step deadline within a 135-minute combined job budget (including the 45-minute candidate step and 30 minutes of other-step headroom). If a verifier failure follows immutable ZIP publication, start a new workflow run rather than republishing within a partial or full rerun. On disposable ARM64 PR runners, heads containing the local distribution adapter resolve the actual UI task's Gradle IDE distribution, validate its configured release, host, build, Linux ARM64 executables and contained symlinks, and bind it read-only at a fresh runner-local path. Starter still creates independent mutable config, system and activation/restart contexts and installs the verified ZIP. The mount must reject writes, provide the expected per-host installer evidence, and unmount on success or failure; no writable or silent failure fallback. Only heads with a validated pre-adoption merge base and no mount capability marker in either HEAD or merge base retain the complete stock Starter path. Descendants cannot silently fall back by renaming the Kotlin adapter. IDEA requires two installer records (activation seed and scenario context), and DataGrip requires three independent scenario contexts; any change to that proof topology must update the contract. The read-only bind mount protects Starter's installation path, not the backing cache against other same-user processes on the disposable runner. The artifact from that Build run is therefore also the only valid human-smoke candidate. A standalone `workflow_dispatch` may build its own local validation candidate, but that standalone build is not a P5 human-handoff artifact.

The first local run can download IDE/Starter artifacts. Semantic correctness of the scenarios does not depend on network access after required artifacts are provisioned. The IDEA restart test requires an isolated disposable PostgreSQL service matching the IDEA E2E workflow: the ordinary `zmybatis` administration connection is trust-backed, and a first-match `host zmybatis zmybatis_restart all scram-sha-256` HBA rule requires password authentication for the test-created restart role. The test creates and drops that role and generates a disposable password (CI supplies a masked random value). Do not run the fixture against a shared or production database. Before each local restart-test run or rerun, provision a fresh disposable PostgreSQL service (including a fresh database volume and the scoped SCRAM rule). An interrupted run can leave the fixed restart role behind; do not reuse that service or automatically drop a pre-existing role. The CI job already provisions a fresh service. To isolate the restart proof, use `./gradlew integrationTest --tests "*restartedIdeReusesSameStarterConfigAndExactCandidateForPersistedExecution"`.

## Isolation and readiness

- the restart scenario receives its own JUnit temporary directory; the ordinary cohort receives one class-owned temporary directory with separate small and large fixture projects;
- the checked-in `src/integrationTest/testProject` sample is copied into that directory before IDE startup, so IDE metadata cannot mutate the repository fixture or a later scenario;
- the ordinary cohort uses one serial class-owned `BackgroundRun` (`@BeforeAll` / `@AfterAll`) with independently selectable methods and per-method Driver contexts. Refusal precedes database registration; cancellation-only claims precede positive results. A distinct large fixture project is opened as the sole project in the same process, with a newly registered datasource; restart keeps its two independent `runIdeWithDriver().useDriverAndCloseIde` launches;
- IDEA Ultimate uses the isolated no-project activation seed and persists `idea.key` before project-tree reads begin; DataGrip uses Starter-managed licensing/bootstrap directly and explicitly verifies that the IDEA-specific `StartTrial` action is not a valid bootstrap assumption;
- the database scenarios create PostgreSQL datasource state only inside each temporary Starter project (one registration per ordinary fixture project); all scenarios use the shared Database Tools API fixture, with an explicit persistent credential mode for the restart scenario; pinned pgJDBC is copied only into the isolated Starter IDE config and registered as a local Database Tools driver library, while the exact normal plugin ZIP remains unchanged;
- datasource choice, parameter input, preview confirmation, and result-table observation use maintained Driver component APIs rather than screen coordinates or correctness sleeps;
- readiness uses Driver `waitForIndicators` / bounded component waits, not correctness sleeps;
- Starter's `CIServer` integration is overridden so IDE-side exceptions/freezes reported by Starter fail the JUnit process instead of producing a false green;
- IDE startup failure, Driver communication loss, assertion failure, or process failure therefore fails the task.

## E2E performance diagnostics (#578)

The existing IDEA integrationTest invocation emits two diagnostic record types in
its normal private CI log:

- `ZMYBATIS_E2E_PHASE`: scenario method, launch ordinal, fixed phase identifier,
  elapsed milliseconds since the scenario began (monotonic clock). Use adjacent
  boundaries within one scenario to measure disjoint intervals. Launch ordinal
  zero is pre-launch setup, including the one-time activation seed if applicable;
  `launch_begin` to `driver_connected` includes Starter provisioning/startup;
  `driver_connected` to `indicators_ready` measures the readiness wait.
  Datasource markers bracket the maintained UI creation/refresh helper;
  `body_complete` to `ide_closed` measures normal close. The second launch of
  the restart scenario has a separate ordinal; intervening persistence assertions
  are not IDE startup. Other intervals include settings/actions/assertions and
  must not be labeled pure product runtime. Existing activation and per-case
  markers are nested evidence, not additive. Missing markers on failure are
  incomplete measurements; the JUnit/strict Starter verdict remains authoritative.
- `ZMYBATIS_E2E_TASK`: Gradle task path, outcome, and actual task-event elapsed
  milliseconds, enabled by `-PzmybatisE2eTaskTiming=true` in the IDEA CI command.
  These are completion events (including cached/up-to-date/skipped outcomes),
  not dependency edges or additive wall time. Use them to determine whether
  buildPlugin really executes and how much elapsed task time it consumes before
  considering any exclusion. No extra dry-run build, new cache writer or job.

No new data-source contents, SQL, license values or filesystem paths are printed
by these markers. Neither diagnostic stream substitutes for exact packaged
artifact identity, required tests, or Merge Gate. No task exclusion or performance benefit is claimed by instrumentation alone. #590 grouped the original 12 IDEA methods into one ordinary class-owned process (ten methods) plus the independent two-launch SCRAM restart and the non-process strict theme reporter. #573 adds one independently selectable saved CustomerMapper claim to that same ordinary process, without an additional IDE launch. The ordinary process starts with the real default setting and no datasource or result grid. The three approval claims precede positive read-only and editor-popup claims; distinct mapper namespaces avoid authority collisions. Probe SQL names are reserved before project indexing without JDBC access; only selected database-backed claims provision their own real PostgreSQL probes. Standalone refusal needs no running PostgreSQL. Ten database-backed claims require normal shutdown and actual deferred controls/history (including separate probes for both popup and both large-project executions); refusal requires its body and normal shutdown and logs BODY_AND_NORMAL_CLOSE with deferred_proof=NONE, not a deferred PASS. The saved CustomerMapper claim preserves the literal resultMap-bearing SELECT, requires two independently refreshed real PostgreSQL row matrices in visible native grids, exact approval, saved editor text/revision/caret/selection and open-file preservation, and literal native history after normal close. The full cohort exercises an existing console; a standalone selected claim can exercise cold acquisition. This does not count identical SQL executions, prove the full Maven acceptance project or waive #591/#592's unsaved-disk regression. The 258-generated-mapper scenario retains a separate copied project and requires a same-process switch to the sole active project, no inherited datasource or native grid, exact loaded plugin identity, a new datasource UUID, and fresh result grids. The ordinary sandbox trusts exactly the two generated sibling fixture paths in Starter's isolated config at the final command-line boundary, verifies the written entries and rechecks them before switching; no all-project trust override. A separate 90-second watchdog encloses the synchronous project-open RPC, not just subsequent readiness polling; a monotonic elapsed-time check also rejects late returns even if the watchdog callback has not been scheduled. On expiry it terminates only the owned disposable process and prevents normal-close/deferred-proof PASS; no dialog dismissal or retry. The independent activation seed remains because project startup must not race activation. Any shared claim failure quarantines all later selected methods before Driver access; no blind dialog dismissal, approval, retry or extra launch. Normal shutdown and reverse probe cleanup remain class-owned; no forced-exit PASS. Three ordinary launches plus activation is the candidate source topology, not measured runtime or speedup.

## CI evidence

For pull requests, the canonical `.github/workflows/build.yml` DAG invokes `.github/workflows/e2e.yml` as the reusable `Starter / Driver E2E` job and aggregates its applicable result into `Merge Gate`. The Build and reusable E2E jobs start independently after PR scope and Java LTS resolution. Each applicable E2E lane prepares its own Gradle classes, dependency/security graph and sandbox before waiting for the immutable same-run Build ZIP. It may begin runtime only after the exact PR HEAD, run ID, version, Java major, file inventory and ZIP digest are validated. E2E validation helpers are extracted from the exact workflow revision into runner-local storage, independently of the product checkout, so an older PR head need not contain newly introduced helpers. The manifest digest is provisional until the existing Merge Gate independently compares every successful IDEA ordinary/restart and DataGrip identity manifest with the successful Build outputs, including the immutable artifact ID and SHA-256. Missing, duplicate or mismatched identities close the gate; no local PR candidate fallback is permitted. Artifact discovery and download share a ten-minute budget; a failed Build without publication fails closed after a fresh artifact lookup, and successful Build publication visibility is allowed to settle within that budget. Lane identity and failure diagnostics may be overwritten on retry; the Build ZIP itself remains immutable. A failed-lane retry can reuse the same run's successful Build artifact; a full rerun attempting to upload a second Build artifact under the same name fails closed (start a new workflow run rather than overwrite the candidate). Trusted-main cache seeding and explicit manual recovery enter through `.github/workflows/e2e-main.yml`. Both callers resolve Java LTS once and forward the same verified major to the reusable E2E workflow; manual dispatch exposes no version override.

Each host manifest records:

- the actual checked-out commit (`git rev-parse HEAD`);
- the workflow SHA supplied by GitHub;
- the exact plugin distribution path;
- the SHA-256 digest of that plugin ZIP;
- the exact IDE release and host; the IDEA manifests additionally record `idea_lane`.

IDEA runs two independent required class-level lanes concurrently on isolated
runners. The ordinary lane selects all of `ZMyBatisSharedPostgreSqlE2ETest`;
#592 extends the required ordinary inventory to 13 named claims, including the
schema A/B/A journey and complete multi-statement script execution; neither can
be omitted merely because the Gradle task exits successfully. The restart lane additionally
requires the real PostgreSQL console post-preflight invalidation case (six named cases total).
The case exercises the existing authority callback after successful native preflight,
requires no dispatch callback, restored document and lease ownership, disposal of the exact
invocation-owned transient editor, and an unchanged independent server sequence before and
after console disposal. The pinned SDK creates its own client-view editors during preflight;
the test compares their editor creation and retention counts with a matched SDK-only
preflight control on a distinct cold console. It rejects additional
adapter retention and reports SDK retention explicitly. Earlier exact-head heavy and light
fixtures both reproduced retention after raw console disposal, and failed framework teardown.
The bounded preflight case now compares both paths before explicit fixture view closure,
uses the SDK view owner API (observed in the native SESSION_SWITCH detach path) on its
own test-created consoles, and requires disposal of exact document/history editor references
and preservation of the original project editor set. No direct release of SDK-owned editors
or leak-check suppression. This is explicit test fixture cleanup, NOT proof that ordinary
project close releases SDK views. That lifecycle remains unresolved; the previous failing
evidence is retained in #592. JUnit must pass teardown and the restart inventory remains six.
The ordinary large-project transition additionally exercises packaged-host in-flight
termination: approve an exact native PostgreSQL SELECT whose projection advances an
independent sequence only after an advisory lock is acquired. A separate connection
holds the lock; pg_stat_activity and pg_blocking_pids must identify exactly one native
backend waiting on that holder, with the sequence still untouched. Keep the lock held
through the existing normal same-window project switch, record the original backend's
automatic termination or continued blocking, and require the sequence to remain unchanged.
After the matched observation and any admitted fixture-only cleanup, repeat the negative server check
after normal IDE shutdown and execute the exact SQL as a JDBC positive control. No new
IDE launch or named JUnit case; no forced-exit PASS. This is a bounded in-flight query
termination test, not proof of automatic SDK document/history editor disposal after
pre-dispatch invalidation, universal native cancellation, or schema change inside preflight.
Actual host behavior must be established by the exact candidate CI. The original
experimental default server-setting native gate required unconditional termination;
CI49434077707 observed real project
switch and JDBC remote-process termination request, but the server query remained
active beyond the deadline. PostgreSQL's documented client_connection_check_interval
may affect disconnect detection during a running query. Before the native case,
two separately provisioned JDBC-only controls now measure transport abort at the
actual default setting and at 1000 ms, with live server readback, independent lock,
bounded polling and unchanged sequences. Any control cancellation is explicitly
fixture cleanup after the observation; it is not a native cancellation result.
CI49445668867 reproduced lingering backend at interval 0 and termination at
1000 ms in the independent JDBC controls; its original default native backend
remained blocked after real project switch. The next paired experiment registers
a second, separately named test-only datasource with a startup connection-check
interval of 1000 ms at the final project switch. The checked SQL can wait on its
unique advisory lock only if its own session reports the expected setting.
Both registered-action queries must be independently blocked on distinct holders
immediately before the same normal switch, and both locks stay held through the
original 30-second post-switch deadline. Record both actual backend states even
if either fails. Under the original strict experiment both plugin arms had to stop,
with unchanged sentinels and deferred positive controls after normal IDE shutdown.
No global setting change or claim of stock wrapper equivalence.
CI49451033359 observed the default plugin backend still blocked and
the checked plugin backend stopped after the same project switch; the strict gate
remained RED. The matched comparator candidate adds two independently named stock
Database Tools datasources, each with its own sequence, advisory-lock holder and
backend PID. The actual stock UI path selects a unique datasource row, opens its
query console (F4), verifies a distinct blank selected editor and executes the
exact selected SQL with the default Execute shortcut (Ctrl+Enter on the pinned
Linux host). All four queries use the same SQL shape with per-arm identifiers
and live interval/public-schema guards. All four must be blocked simultaneously
before the same normal switch; collect both plugin and stock states within the
same bounded window, starting immediately after the old project is confirmed
closed (before replacement-project indexing, readiness or datasource registration).
This bounds observation from confirmed close, not the unobserved instant of
SDK disposal during the open RPC. [CI49508842267](https://github.com/luceat-lux-vestra/zMyBatis/actions/runs/49508842267)
observed all four blocked before close: both default backends remained blocked
and both 1000 ms backends stopped. The original strict default gate was RED.
Following maintainer approval of bounded stock nonregression (recorded in
[#592 checkpoint](https://github.com/luceat-lux-vestra/zMyBatis/issues/592#issuecomment-7733320983)), the acceptance
criterion is now: both checked arms must stop automatically within 30 seconds;
the plugin default must stop or remain blocked only when its stock default
counterpart also remains blocked. Any replacement/extra backend, loss of the
holder-specific wait while active, or sampled restart after termination fails.
The observation uses per-arm active/blocked snapshots and a monotonic deadline;
the decision table checks all 81 state combinations (three admitted).
A both-lingering decision also requires a fresh post-cutoff sample with both
original default waiters and both checked arms stopped, before any cancellation.
A transition between the last in-window sample and this confirmation cannot
certify both-lingering; reject rather than infer when the transition occurred.
Only after recording the automatic outcome and unchanged sentinels may fixture
cleanup cancel an exact still-blocked stock backend, or the plugin default
backend in the admitted both-lingering case. It must match its original PID,
unique sequence, advisory lock and holder again; no production cancellation,
checked-plugin cancellation, datasource default change or SQL re-execution.
Cleanup is separately logged and cannot contribute to the automatic outcome.
All four queries must be inactive before lock release, all four sentinels must
remain untouched through normal IDE shutdown, and all four exact JDBC positive
controls remain required on a passing run. No additional IDE launch or named
JUnit case. This is bounded nonregression for the measured PostgreSQL/IDE
configuration, not a guarantee of universal post-dispatch cancellation, exact
termination timing, or automatic SDK editor disposal. The prior strict RED
and default-policy save attribution uncertainty are retained in #592.
The restart lane also has independent borrowed-editor refusal
diagnostics for same-text original/independent position and replaced-text
original position. CI49448151150 confirmed original position lost in both
unmodified and replaced-text cases, independent position preserved and all
three SQL refusals left the server untouched. The candidate repair tracks
borrowed caret/selection events separately from document revisions, snapshots
the prepared state, and restores the original all-caret snapshot only inside
an owned pre-dispatch rollback when no subsequent position event occurred.
A light IDE fixture also checks that a position ABA does not restore ownership.
Independent position mapping across replaced SQL, nested callbacks during
synchronous document rollback, and complex editor state remain separate
qualification concerns; no SDK-owned editor release or post-dispatch rewrite.
The restart lane runs `postgresMaterializationRuntimeTest --rerun` followed by
all of `ZMyBatisStarterDriverE2ETest` in one Gradle invocation. The restart
class retains both deliberate launches and the strict theme reporter. Never
split the ordered ordinary methods across processes. Both lanes use task-local
`--rerun`, require actual successful task timing and every named baseline
case exactly once in passing JUnit reports, including native materialization.
Additional passing cases in the selected classes are allowed. Each PR lane downloads the same exact
Build ZIP and validates its manifest and hash; both lanes and DataGrip must
succeed for the reusable workflow to succeed. The restart lane uses its own
disposable PostgreSQL service, config and activation seed; no state is shared
with the ordinary lane. Independent artifacts identify the IDEA lane
(`e2e-artifact-identity-ordinary` / `e2e-artifact-identity-restart`); failure
diagnostics also have distinct lane names. Manual `idea_only=true` still runs
both IDEA lanes but omits DataGrip, so it is not full PR evidence.

The separate e2e-main.yml seed starts only the ordinary lane and no runtime tests. Only
ordinary trusted-main push/manual execution may write the Gradle cache; restart,
DataGrip and all PR lanes are read-only. The extra runtime runner trades
duplicated preparation/activation for reduced critical-path time. Adopt only
after measuring actual full-gate latency, proof completeness and aggregate cost.

On failure it archives the Gradle/JUnit result plus bounded per-test IDE diagnostics (`log/idea.log` and screenshots when present); it deliberately does not archive the entire Starter test tree. For pull requests, the canonical Build DAG feeds the applicable reusable Starter/Driver E2E result into `Merge Gate` alongside Build, Test, Plugin Verifier, workflow-policy, dependency-submission validation, and Dependency Review.

Issue #130 completed the harness and its initial repeatability rollout. The intended required-check configuration in `.github/merge-gate-policy.yml` specifies the aggregate `Merge Gate` context rather than an unconditional standalone E2E status. Main pushes, Build dispatches and ready PRs with the `run-full-e2e` label run all three E2E lanes against the same Build ZIP. Apply the label to request full validation before merge. Keep it on the PR for later commits. Uncertain change classification selects full validation. Ordinary PRs retain headless checks without Kover. The core and engine JUnit 4 tests may use two Gradle forks. IDE fixture tasks stay serial. Qodana remains scheduled and required for release. A fast result does not qualify an artifact for release.

## E2E applicability for future work

Choose relevant process-level evidence for substantive changes. Existing scenarios may be used, or updated when the changed behavior lacks coverage; lower-level-only changes need no separate applicability report. Do not claim an omitted runtime test passed.

Process-level consideration is normally required for action registration/wiring, service/plugin registration, installed-IDE lifecycle or threading behavior, compatibility that can differ from fixtures, Database Tools integration, packaging/resource changes, and user-visible execution/refusal workflows.

Pure value objects, deterministic source-graph algorithms, isolated parser semantics, and detailed parameter matrices normally remain lower-level unless evidence shows that installed-plugin wiring changes the relevant invariant.

## Scope discipline

Do not move stable semantic matrices into this suite merely to label them E2E. Prefer Driver API/service interaction to Swing traversal. UI interaction is used only when registration or visible product behavior is itself the claim.

The maintained IU registered-action suite uses one PostgreSQL Database Tools stack for complementary
production paths through the same execution-plan authority: the DB-neutral zero-binding plan executes
through the explicit native text backend, the multi-binding case proves supported bound-plan
materialization and exact indexed native Database Tools result delivery, and raw-interpolation
scenarios prove mandatory approval/non-retention without weakening exact-text safety.
The bounded PostgreSQL differential corpus remains in the lower-level runtime task, not the UI suite.

That IU proof does not automatically generalize to DataGrip. The separate DataGrip suite currently
owns packaged-plugin/service loading, typed XML refusal, and one XML materialized-native
PostgreSQL result case. Java-source parity, broad history/lifecycle parity, every DBMS/dialect,
and IDEA-only UX are not inferred from that host.

### Optional trusted-main E2E metadata reuse (#596)

The existing protected-main dependency prime may publish a small, fingerprinted
metadata/layout-index artifact for compatible PR E2E jobs. It expires after
seven days. A quiet period with no qualifying main push, changed inputs, an
unavailable artifact, or incompatible destination is an expected online
preparation path, not a skipped runtime check. Manual E2E runs do not refresh
the seed; do not add periodic producers or PR cache writers to avoid a miss.
Reassess retention or refresh only with observed hit frequency, freshness and
marginal producer cost. A cold miss retains the normal online Gradle path.

### Native-console investigation feedback (#596)

For interim #592 SDK binary/selection diagnostics, use the manual-only
`Native console diagnostic` workflow on a `diagnostic/*` branch containing the
workflow and tests, with the full branch-head SHA. Keep this branch without an
open PR for intermediate runs; preserve existing frozen experiment PRs.
The workflow requires the dispatched branch SHA to equal the requested SHA,
checks out the event SHA directly (not the input), resolves current Java LTS,
uses a read-only Gradle cache, runs both named headless test classes, and requires
the seven maintained binary and selector cases to actually pass, including target API inventory and multi-statement comparison, and checking captured test output
for hidden harness failures. It never launches Starter, publishes a
plugin, or emits Merge Gate. It is not an alternate path to merge or release.

After the workflow is adopted on main, dispatch with:

```bash
gh workflow run native-console-diagnostic.yml --ref diagnostic/native-console -f candidate_sha=<full-commit-sha>
```

The workflow runs in the diagnostic branch cache scope, never with arbitrary
candidate code checked out under the protected-main ref. Verify the tested_commit
in its log and the diagnostic verdict. On a warm local
checkout of the exact candidate, the equivalent targeted command is:

```bash
./gradlew :test --rerun \
  --tests 'com.algorist.zMyBatis.execution.NativeConsoleBinaryAdmissionProbeTest' \
  --tests 'com.algorist.zMyBatis.execution.NativeConsoleSelectionDifferentialProbeTest'
```

These classes exist on the diagnostic candidate, not necessarily main. Missing,
skipped, or failing cases are not successful feedback. Do not use this lane for
actual Database Tools result delivery, unsaved-disk behavior, or runtime/restart
proof. The complete ordinary PR checks and exact packaged IDEA/DataGrip evidence
remain required for the production candidate. No license, publication token,
write permission, or new trusted cache writer is provided to this lane.
