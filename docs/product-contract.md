# zMyBatis 1.0 product capability and safety contract

**Pre-1.0 parity baseline (#512):** [MyBatis-compatibility architecture](mybatis-compatibility-architecture.md)
is the architecture authority. It supersedes the earlier bounded #391 target wherever they conflict.
#251 remains historical API evidence. P5 established native-result delivery for the supported
envelope; P6 removes superseded migration code without widening that envelope.

This document is the **1.0 product-policy authority**. Architecture is defined by
[mybatis-compatibility-architecture.md](mybatis-compatibility-architecture.md). The current Leap
implementation is migration evidence, not a preservation constraint.

Baseline recorded from protected `main` `402ee67d48123235828a2ef2bc1642c7000e53a2`.

## 1. Status vocabulary

- **REQUIRED** — must be supported before 1.0 release.
- **UNSUPPORTED-1.0** — deliberately outside 1.0 and must fail visibly before execution.
- **CURRENTLY-BOUNDED** — current Leap implementation supports only a narrower slice; this is not the
  target product contract.
- **UNKNOWN** — required semantics cannot be proven. UNKNOWN blocks execution.

**Invariant:** unsupported, unknown, ambiguous, stale, or failed preparation can never become
plausible executable SQL.

## 2. zMyBatis 1.0 capability matrix

| Area | 1.0 decision | Target owner |
| --- | --- | --- |
| XML `<select>/<insert>/<update>/<delete>` | **REQUIRED** | source + stock-MyBatis preparation |
| Ordinary `resultMap/resultType/parameterType` mapper declarations | **REQUIRED** when they do not require arbitrary application-runtime execution; harmless result/cache metadata must not block unrelated SQL generation | statement-scoped preparation projection |
| XML `<sql>/<include>` | **REQUIRED**, including same/cross-namespace and parameterized dependency graphs | source graph + preparation projection |
| Standard dynamic tags (`if`, `choose/when/otherwise`, `foreach`, `where`, `set`, `trim`, `bind`) | **REQUIRED** through stock MyBatis semantics; zMyBatis must not define a second dynamic grammar | isolated MyBatis engine |
| Mapper-method-backed XML input | **REQUIRED** for `@Param`, multi-argument, scalar/container/map/object shapes | invocation contract |
| XML-only mapper input | **REQUIRED** through one explicit parameter-object/environment; Java mapper method is not mandatory | invocation contract |
| Java `@Select/@Insert/@Update/@Delete` | **REQUIRED** with the same stock-MyBatis/execution-plan architecture | source + invocation + preparation |
| Kotlin direct statement annotations | **UNSUPPORTED-1.0** | future explicit capability |
| Provider annotations | **UNSUPPORTED-1.0** | future explicit capability |
| `databaseId` selection | **REQUIRED** when effective authority is proven from the target/configuration evidence | source/preparation/target |
| Custom LanguageDriver / arbitrary runtime mapper extension | **UNSUPPORTED-1.0** unless separately promoted | explicit application-runtime capability |
| `#{}` ordered bindings | **REQUIRED** through immutable stock-MyBatis-derived execution plans, proven executable-SQL materialization, and native Database Tools delivery | preparation + materialization + native backend |
| Multiple bindings and foreach/bind additional parameters | **REQUIRED** with exact mapping order preserved through materialization | stock MyBatis + materialization |
| Common stock scalar/JDBC binding | **REQUIRED** for integral/floating/decimal/boolean/string/binary/date/time/timestamp and typed null, with explicit tested SQL-text representations for admitted targets | stock MyBatis + materialization |
| Application custom TypeHandler runtime parity | **UNSUPPORTED-1.0** unless runtime authority is explicitly proven | explicit capability boundary |
| `${}` | **REQUIRED only as explicit raw interpolation**, separately provenanced and confirmed | invocation/preparation/approval |
| SELECT | **REQUIRED** after source/input/preparation/target contracts pass | orchestration/backend |
| INSERT/UPDATE/DELETE | **REQUIRED** with mandatory final-plan confirmation | approval/backend |
| Stable datasource UUID + explicit schema | **REQUIRED** | target identity |
| Default-schema restart | **UNSUPPORTED-1.0** until stable search-path identity is proven | target identity |
| IntelliJ IDEA Ultimate | primary 1.0 host evidence | packaged process evidence |
| DataGrip | separately scoped host evidence; do not infer IDEA parity automatically | host-specific evidence |
| Generic other JetBrains hosts | **UNSUPPORTED-1.0/UNKNOWN** without maintained evidence | future host matrix |

#509 and #510 are parity-regression evidence against this matrix, not reasons to narrow the matrix.

## 3. Current shipping implementation during parity recovery

The registered product currently uses one contract-driven Leap execution authority. The former proxy
action, heuristic SQL/parameter extractors, compatibility evaluator, legacy parameter dialog/history,
and development-only v2 persistence migration are not production fallbacks.

This section describes **current behavior** after the P5 native-result cutover and P6.1/P6.2 cleanup.

Current ownership is:

- action/context presentation: `MyBatisExecuteAction` + bounded `MyBatisContextAnalyzer`;
- authoritative source/statement capture: Leap Java/XML source adapters and source graphs;
- caller input authority: typed invocation contracts, codecs, contract UI and canonical-identity retention;
- preparation: isolated stock MyBatis in `:mybatis-engine`;
- execution authority: one immutable `PreparedExecutionPlan` approved and revalidated as an exact identity;
- supported bound execution: `NativeExecutionPlanMaterializer` -> exact executable SQL -> `NativeConsoleSqlTextBackend` -> native Database Tools result/history;
- zero-binding/exact-text execution: `NativeConsoleSqlTextBackend` -> native Database Tools result/history;
- target persistence: v3 `ExecutionTargetDescriptorStore`;
- live Database Tools resources: `ConsoleCacheService` + `DatabaseToolsConsoleAdapter`.

Both supported bound and zero-binding paths have one native delivery backend. Materialization
refusal is typed and fail-closed, not an implicit prepared/modal or legacy fallback.

## 4. Source authority and canonical identity

### Active editor

The active editor `Document` snapshot is authoritative for an invocation. Unsaved editor content cannot be silently replaced by last-committed PSI or disk content.

Adapters may synchronize PSI from the Document for project/index semantics, but this does not imply a disk save. Saving user files is never an execution-preparation side effect.

### XML identity

Canonical identity includes:

- stable source-file identity;
- mapper namespace;
- statement id.

Duplicate/ambiguous resolution blocks.

### Java identity

Canonical identity includes:

- stable source-file identity;
- qualified mapper type;
- complete method signature, including ordered parameter type identity.

Overloads cannot share statement/history identity.

Canonical statement/method identity is owned by #62. #63 consumes it for remembered-input isolation; #67 supplied the final compatibility/readiness verification rather than owning either design.

## 5. XML composition policy

Leap v1 intentionally supports ordinary MyBatis fragment composition rather than treating it as an unbounded runtime extension.

- `<sql>/<include>` source dependencies are explicit in the source graph.
- Same-namespace and qualified references are resolved from captured project mapper sources.
- Live dependent Documents are authoritative over stale disk content when they exist.
- Missing, ambiguous, or cyclic dependency paths block. `databaseId` variants are preserved and selected by stock MyBatis from proven target-derived database-id authority; if that authority or a custom provider mapping cannot be proven, only the dependent statement blocks. Custom language-driver paths remain unsupported unless separately promoted.
- zMyBatis does not invent a parallel include-expansion semantics when maintained MyBatis mapper parsing can be used as the semantic authority.

## 6. Parameter and input policy

A parameter is not “whatever identifier a regex finds.”

The target input model distinguishes:

- explicit caller/logical values;
- source/method `@Param` provenance;
- generated aliases only when their origin is known;
- single-object/map/collection environments;
- MyBatis internal/context variables;
- foreach item/index and bind/additional parameters;
- `#{}` bound-value requirements;
- `${}` raw interpolation requirements;
- unknown/ambiguous requirements.

Unknown/ambiguous requirements block rather than becoming guessed fields or implicit nulls.

For mapper-method-backed XML, the real method signature and `@Param` metadata are primary caller
authority. For XML-only mappers, the 1.0 target accepts one explicit parameter-object/environment
instead of inventing a fake mapper signature or treating a dynamic-tag whitelist as caller authority.

Input parsing is independent of Swing. Numeric/decimal/type fidelity is deliberate, not a convenience conversion.

## 7. Remembered inputs and examples

Remembered inputs are convenience, not a correctness requirement.

zMyBatis 1.0 retention rules:

- default **OFF** until #63 provides canonical identity, project scope, explicit retention/clearing, and sensitive-data policy;
- values never bleed across distinct canonical statements or projects;
- raw `${}` values are not remembered by default;
- remembered/example values never become execution input without explicit user action;
- if safe retention is not worth its complexity, remove the feature.

Historical JSON-default request #69 is accepted only as non-authoritative example/scaffold presentation over the new input contract. Parameter-name suffix guessing is not semantic authority.

## 8. MyBatis semantic boundary

MyBatis is the semantic authority for behavior zMyBatis claims as MyBatis-compatible.

The target engine:

- owns an isolated `Configuration` per preparation or equivalent explicitly scoped lifecycle;
- does not mutate application-global OGNL accessors/state;
- does not regex-strip unknown tags on the authoritative path;
- does not rewrite OGNL into a separate compatibility language without an explicit non-authoritative mode;
- consumes complete supported source graphs;
- preserves ordered `BoundSql` mappings and MyBatis additional parameters;
- returns typed preparation results/failures.

Evaluation errors are never SQL text.

## 9. Prepared execution and execution backends

The stock-MyBatis preparation result remains structured: canonical statement/source identity,
SQL-with-placeholders, ordered mappings and resolved values including additional parameters, raw
interpolation provenance, and relevant binding metadata.

The immutable `PreparedExecutionPlan` remains the approval/revalidation authority. For 1.0 delivery,
supported plans are then materialized into one immutable executable SQL-text artifact bound to the same
source revisions and exact target.

The shipping result path is `NativeConsoleSqlTextBackend` for both zero-binding and supported bound
statements. Bound materialization begins only after stock MyBatis has produced the final SQL shape and
ordered mappings. It must preserve binding order and the proven PostgreSQL stock JDBC types independently of SQL
context, apply tested literal representation/escaping rules,
and fail typed for unsupported value/type/dialect/custom-TypeHandler shapes.

The now-deleted P3 prepared backend remains historical platform evidence: IDEA 263 did not provide
a maintained prepared-to-native Database Tools result-grid bridge. Production uses the native
materialized route; a separate zMyBatis result modal is not accepted.

The pre-P4 materialized/native path is therefore evidence for the required interaction model, while the
deleted legacy evaluator remains retired as a MyBatis semantic engine.

## 10. Preview, formatting, and execution identity

For prepared execution, exact identity is the immutable plan:

```text
SQL with placeholders
+ ordered typed bindings
+ raw interpolation result/provenance
+ source revisions
+ target identity
+ statement kind
```

Preview may render the SQL plus a typed parameter table. Presentation formatting cannot mutate the
approved plan.

For exact-text/native-console execution, the immutable exact SQL artifact remains the payload.

- Preparation, parsing, formatting, persistence, history and preview do not execute SQL.
- Revalidate source, target, cancellation/disposal and approval immediately before dispatch.
- DML and raw `${}` require explicit final-plan confirmation.
- One orchestration authority selects an explicit backend by capability; no legacy or silent
  correctness fallback is allowed.

## 11. Safety posture

### Raw interpolation

`${}` is raw source interpolation, not a normal binding. Its presence and values require explicit user confirmation before execution.

### Mutation

INSERT/UPDATE/DELETE mapper declaration kinds require explicit confirmation of the final immutable execution artifact.

Statement kind is UX evidence, not authorization. If execution meaning is unknown/unsupported, the operation blocks rather than merely asking for confirmation.

### Failure

Source, dependency, input, MyBatis, plan, binding, target, backend, cancellation, and database failures
are typed outcomes. No failure string can flow into the execution API as SQL.

### Side effects

Only the explicit zMyBatis execution action may invoke SQL. Source capture, preparation, preview, formatting, settings, history, startup, restoration, and diagnostics do not execute.

## 12. Target/session contract

Preserve the proven #57 safety invariants:

- project-scoped persisted state;
- stable datasource UUID rather than display-name matching;
- explicit named-schema restart identity;
- missing/ambiguous datasource/schema fails closed;
- malformed/interrupted persistence is cleaned safely;
- restoration never executes SQL.

Current shipping v3 target persistence stores project-scoped canonical source-to-target descriptors (stable datasource UUID plus explicit named schema), not live `JdbcConsole` objects. Development-only v2 persistence was never distributed and has no runtime migration reader; see [session persistence](session-persistence.md).

Current target/session rules:

- the v3 `ExecutionTargetDescriptor` remains independently meaningful and revalidatable without a live console cache entry;
- startup may prune stale current-v3 source associations but does not recreate consoles or migrate deleted legacy state;
- console/session resources are owned by Database Tools and borrowed by zMyBatis; transient execution editors are zMyBatis-owned only for the duration of dispatch;
- shipping execution has no fresh-console resource policy; persisted target identity remains independent from whichever existing console client is borrowed;
- default-schema restart remains unsupported until stable search-path identity exists.

## 13. Threading, cancellation, and lifecycle

- `AnAction.update()` remains cheap, bounded, side-effect free, and BGT-compatible.
- action invocation captures IDE context and immediately converts it into adapter/application data; `AnActionEvent` never enters core.
- editor/dialog/popup operations obey EDT requirements.
- index/PSI source work obeys IntelliJ read-action requirements and emits immutable snapshots.
- MyBatis preparation, execution-plan construction and backend handoff run in the appropriate cancellable background execution context.
- project/source/target validity is rechecked after asynchronous or modal boundaries and before execution.
- cancellation before query invocation means no query invocation.
- after native dispatch, query execution and cancellation remain owned by Database Tools and the database; project close alone does not guarantee immediate server-side termination. The maintained PostgreSQL project-close acceptance test requires bounded stock nonregression ([decision record in #592](https://github.com/luceat-lux-vestra/zMyBatis/issues/592#issuecomment-7733320983)), not forced datasource settings or out-of-band production backend cancellation.
- stale callbacks cannot reuse a prior artifact or target.

## 14. Privacy and diagnostics

Normal logs must not contain:

- raw parameter values;
- remembered inputs;
- raw `${}` values;
- rendered/materialized SQL;
- credentials or equivalent sensitive target data.

Expected user/source/unsupported/database failures are normal typed outcomes, not IntelliJ fatal errors. `Logger.error` is reserved for genuine internal invariants/platform faults that require operator attention.

Existing privacy hardening remains protected during parity recovery; regaining mapper parity never authorizes sensitive logging or restoration of the deleted legacy action architecture.

## 15. IDE compatibility policy

- IDEA Ultimate and DataGrip are evaluated independently.
- The minimum compatible IDE build is **263**. IDEA Ultimate 2026.3 is the compile/test SDK, Plugin Verifier target and real Starter/Driver PostgreSQL execution target under #521. The 2026.2 line is deliberately unsupported: its editor API differs, and supporting it via `@Internal` is not an acceptable product boundary. Only exact-HEAD CI can establish the 2026.3 runtime evidence.
- DataGrip 2026.3.0.1 is independently configured by `dataGripPlatformVersion` and is an independent Plugin Verifier and Starter/Driver target. Its process proof is bounded to packaged-plugin/service loading, the registered XML action's typed no-datasource refusal, one XML-only bound PostgreSQL execution through the native Database Tools result surface, and clean shutdown. This is a required host-specific acceptance route, not a claim of full IDEA-equivalent coverage.
- DataGrip host evidence proves native Database Tools result presentation for that maintained XML-only bound route. It does not imply Java-annotation parity or the broader IDEA-only execution matrix beyond the explicitly exercised DataGrip scenarios.
- Database Tools APIs are isolated behind adapters so platform drift has a bounded replacement surface. Shipping execution does not open a SQL-console editor tab. It borrows an existing Database Tools `JdbcConsole` from the resolved datasource session, revalidates that console and target before dispatch, and uses a transient off-screen editor over the existing console document only when native SQL parsing requires an `Editor`. This avoids `@Internal` and `@Experimental` editor-open APIs.
- #592 target native dispatch uses the existing console adapter's public Database Tools preflight and query-dispatch members instead of the wrapper that saves unrelated documents. Missing explicit vendor maintenance documentation is managed compatibility risk, not a mandatory vendor-approval gate. Explicit restricted APIs, failed verifier/runtime evidence, and unverified admitted execution semantics remain blockers. On SDK changes requalify exact binary restrictions/signatures, model selection, native result/history, target and lifecycle behavior on the maintained hosts. No save-triggering wrapper fallback, private invocation, global autosave suppression or expanded host-support claim.
- Public Marketplace/README compatibility claims must match the maintained exact-head verifier/runtime evidence established by #67 and be refreshed whenever the compatibility claim changes.

## 16. Target product workflow

1. capture immutable authoritative current-editor source and canonical statement identity;
2. resolve reachable source dependencies and target-derived databaseId authority;
3. construct caller input authority from the real mapper method when available, otherwise one explicit
   XML-only parameter-object/environment;
4. build a statement-scoped MyBatis preparation projection without unrelated result/cache blocking;
5. collect and validate explicit user input;
6. let stock MyBatis produce BoundSql, ordered mappings, additional values and relevant binding metadata;
7. freeze one immutable PreparedExecutionPlan bound to source revisions and exact target identity;
8. require raw/mutation approval and revalidate source, target, cancellation and lifecycle authority;
9. materialize supported bound plans into one exact approved executable SQL artifact; refuse unsupported shapes;
10. dispatch supported bound and zero-binding statements through the native Database Tools console backend;
11. present native results/history or a typed, redacted failure.

The registered action freezes the `PreparedExecutionPlan`, materializes supported bound values
and dispatches the approved native SQL artifact after revalidation. It fails closed rather than
switching to an alternate backend or legacy materializer.

## 17. Current settings disposition

Current settings are product behavior only where an active Leap owner consumes them:

- **SQL Preview:** optional presentation for safe read paths; mandatory mutation/raw confirmation overrides it.
- **Auto-format SQL Preview:** presentation only; it never changes the immutable execution artifact.
- **Remember Last Inputs:** opt-in canonical-statement retention subject to the #63 retention policy; raw interpolation is never retained.
- **Console Session Policy:** ephemeral live-resource policy only; it is not target identity.

Removed evaluator/dialog compatibility fields are intentionally absent from current runtime state and UI.

## 18. Ownership during pre-1.0 parity recovery

Historical Leap tracks #61-#67 remain evidence for source, input, preparation, target, orchestration
and readiness work already completed. They do not override the new 1.0 target.

Active parity ownership:

- #512 — canonical architecture/product rebaseline;
- #509 — standard dynamic-tag parity regression evidence;
- #510 — ordinary XML mapper-declaration parity regression evidence;
- #508/#511 — repository-owned manual release-validation harness;
- #513 — D0 documentation recording of the target architecture.

D0-D1 and P1-P5 are complete; #509/#510 parity regressions were reconciled. P6.1/P6.2 cleanup
is merged; P6.3 owns final cleanup and exact-head verification. Do not reopen #61-#67 semantics by incrementally
restoring their old bounded admission/materializer islands.

## 19. Non-goals for zMyBatis 1.0

- Kotlin direct mapper annotation execution;
- Provider runtime execution;
- arbitrary custom LanguageDriver behavior;
- arbitrary application custom TypeHandler/runtime-plugin emulation;
- generic SQL authorization/classification;
- custom ORM/application result mapping;
- reviving a separate prepared-result backend as an alternative to native Database Tools UX;
- preserving superseded Leap admission/materializer class structure merely because it still exists;
- restoring a deleted legacy execution fallback.

True prepared execution was a P3 platform proof, not the registered 1.0 delivery backend.
Supported bound statements use proven materialization and native Database Tools results.


## UX parity invariant for 1.0 acceptance

The pre-Leap product interaction is the acceptance baseline: execute from the mapper, provide required input, optionally approve preview, and observe database execution without exposing new implementation-specific workflow steps. New architecture may improve UI clarity, validation, accessibility, and structured input, but it must not require the user to understand backend routing or console-resource ownership.

Database Tools console selection is resource-level UX, not persisted target authority. zMyBatis first reuses a remembered runtime source+target association, then a unique current-mapper filename match, then the sole eligible console. If multiple eligible consoles remain it asks the user to choose, including an explicit Create New Console option; if none exists it creates one automatically. Existing consoles remain Database Tools-owned, while zMyBatis owns only consoles it creates. A created console is built for the selected datasource and receives the datasource-scoped session returned by `DatabaseSessionManager.getSession(...)` through `JdbcConsole.Builder.useSession(...)`. After `build()`, the platform-returned `JdbcConsole.session` and the datasource-scoped `DatabaseSessionManager.getSessions(...)` registry are authoritative for the live client/session relationship; zMyBatis does not force the console into the pre-build session object with a second `DatabaseSession.attach(...)` call or require those two session objects to have identical identity. zMyBatis-created console names are derived dynamically as `<mapper filename> - zMyBatis` and remain collision-safe, so platform session suffixes do not erase plugin ownership in Services. Mapper execution never opens/focuses a console editor tab merely to dispatch SQL. Borrowing is serialized by both source identity and selected console identity so two mapper invocations cannot concurrently mutate one shared console document. Stock-MyBatis preparation and ordered binding metadata remain authoritative up to materialization. UX parity requires native Database Tools result delivery; materialization must be explicit, tested and fail closed rather than ad-hoc substitution.
