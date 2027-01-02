# zMyBatis v2 Strategic 3-Layer Architecture Redesign

- **Status:** PROPOSED ARCHITECTURE & MIGRATION PLAN (pre-implementation; runtime behavior on `main` is unchanged until phase PRs land)
- **Date:** 2026-12-25
- **Audited baseline:** `main@a9d343f` + open PR #628 (`fix/627-mapper-local-include-refid@b515761`)
- **Empirical authorities:** stock MyBatis `3.6.0` bytecode inspection & live JVM execution probes, IntelliJ Platform / Database Tools SDK `2026.3.0.1`, PostgreSQL `standard_conforming_strings = on` specification
- **Linked issues & PRs:** #627 / PR #628, #629, #630, #631, #632, #634, #635, #593, #561

> **Relationship to existing contracts:** This document preserves all non-negotiable invariants in
> [AGENTS.md](../AGENTS.md), [product-contract.md](product-contract.md), and
> [mybatis-compatibility-architecture.md](mybatis-compatibility-architecture.md) (unsaved-editor
> authority, stock-MyBatis semantic ownership, `#{}`/`${}` separation, v3 target UUID + explicit
> schema safety, redacted diagnostics, no legacy evaluator restoration, and independent IDEA
> Ultimate / DataGrip 2026.3 verification). It replaces the three internal implementation layers
> whose structural defects prevent practical 1.0 delivery and robust security isolation.

---

## 1. Executive Diagnosis — Why Strategic 3-Layer Replacement Beats Incremental Patching

A full-repository audit (~18.6K LOC production across `:core`, `:mybatis-engine`, `src/main`;
~31.4K LOC tests) verified against stock MyBatis 3.6.0 revealed three compounding structural
contradictions that cannot be sustainably closed by incremental patches:

| Dimension | Verified Present State | Structural Root Cause |
| --- | --- | --- |
| **Practical Compatibility (Showstopper)** | Most ordinary real-world mappers fail closed: `WHERE id = #{id}` without explicit `,jdbcType=...`, XML `<select parameterType="com.acme.OrderDto">`, any bound query on MySQL/Oracle/MSSQL/SQLite/H2, and `UUID`/`Instant`/`Date`/`Enum` bindings are all rejected. | `PreparedPlanSqlMaterializer` requires `jdbcType != null` and hardcodes `databaseId == "PostgreSQL"`; `XmlMapperPreparationProjection` blocks user DTO `parameterType` on a strict JDK allowlist. |
| **Security & Isolation Paradox** | Thousands of lines of static admission and child-classloader code still permit mixed-content `${@java.lang.Runtime@getRuntime()}` RCE, dynamic `x['cl'+'ass']` reflection traversal, arbitrary host-class `<clinit>` via Java annotation `javaType`, and cross-loader `MapperMethod.ParamMap` leaks. | Security relies on a single static AST pre-filter layer with zero runtime OGNL lockdown (`OgnlMemberAccess` calls `setAccessible(true)` inside the sandbox), and parent-loaded `ParamMap` crosses the classloader boundary. |
| **Maintainability Collapse** | PR #628 required 15+ bot review rounds; `MyBatisInvocationContractFactory` grew to 959 LOC; IDE orchestration spans 6 nested callback coordinators (~1,935 LOC) and a 1,043 LOC console adapter. | Violated the documented invariant ("no second dynamic-SQL language") by hand-building a path-sensitive `BranchState` abstract interpreter, and re-lexed `?` markers after `BoundSql` generation instead of tracking MyBatis binding slots directly. |

### Retained Assets vs. Replaced Layers

Do **not** discard proven infrastructure. Replace only the three diseased internal layers:

- **Retain & extend:**
  - `:core` immutable domain models (`SourceSnapshot`, `StatementId`, `ExecutionTargetDescriptor`, `PreparedExecutionPlan`, `InputValue`, `InputCodec`)
  - `ExecutionTargetDescriptorStore` (v3 UUID + explicit schema persistence), `ConsoleCacheService` (lifecycle/lease owner)
  - `MyBatisContextAnalyzer`, `ActiveEditorSourceSnapshotAdapter`, `DependentMapperSourceSnapshotAdapter`
  - Starter / Driver E2E infrastructure (IDEA Ultimate & DataGrip 2026.3.0.1)
- **Introduce:**
  - **`:mybatis-sandbox-agent`** (~250 LOC pure Java, `compileOnly(mybatis:3.6.0)`, zero runtime deps) loaded exclusively inside the isolated child `URLClassLoader`.
- **Replace directly (no dual-authority shims):**
  1. Layer 1 — Security Sandbox & Contract Derivation
  2. Layer 2 — Practical Compatibility & Slot-Tracked Multi-Dialect Materializer
  3. Layer 3 — Coroutine-Based IDE Orchestration Pipeline
- **Delete outright:**
  - `BranchState` 6-variant `ConstantBindValue` lattice & `\u0000` widening sentinels
  - `PostgreSqlBindMarkerScanner` (`?` re-lexing scanner)
  - Dead production code: `JavaAnnotationParameterContractFactory.kt` (320 LOC) and `IsolatedDynamicMyBatisPreparation.prepare(...)` (110 LOC)
  - Duplicated include-graph DFS traversal (~100 LOC duplicated between `XmlStatementSourceGraphResolver` and `XmlMapperPreparationProjection`)
  - 6-coordinator callback chain (`LeapActionContextAdmissionCoordinator` et al.)

---

## 2. Target Module Boundaries

```text
:core (pure Kotlin / JDK)
  - Immutable source/input/execution-plan models + SqlDialect
  - Shared XmlIncludeGraphResolver (single DAG traversal & budget owner)
  - Slot-offset NativeExecutionPlanMaterializer + SqlDialectLiteralRenderer

:mybatis-sandbox-agent (pure Java, compileOnly mybatis:3.6.0, zero runtime deps)
  - Loaded ONLY into child URLClassLoader(arrayOf(mybatisJar, agentJar), platformClassLoader)
    (MyBatis 3.6.0 shades org.apache.ibatis.ognl.* inside mybatis-3.6.0.jar; no external OGNL JAR)
  - Runtime OgnlRuntime MethodAccessor/PropertyAccessor lockdown & Resources hardening
  - Inside-sandbox MapperMethod.ParamMap construction & actual ${...} usage observer
  - SlotTrackingLanguageDriver / SlotTrackingXmlScriptBuilder (wraps StaticTextSqlNode & TextSqlNode to record exact ? offsets)

:mybatis-engine (Kotlin, depends on :core + mybatis:3.6.0)
  - StaticOgnlAstParser (single reusable isolated loader for parse-only AST inspection)
  - Unified XML + Java pre-check (DOM full-text/CDATA + GenericTokenParser + AST policy)
  - Conservative linear contract builder (~180 LOC replacing 959 LOC abstract interpreter)
  - Single reflection boundary calling :mybatis-sandbox-agent with JDK-only payloads

: (IntelliJ plugin src/main)
  - Single MyBatisExecutionService(project, coroutineScope) replacing 6 callback coordinators
  - Dumb-mode-safe PSI capture, thread-safe history, SQL-highlighted preview, console delivery
```

---

## 3. Layer 1 — Defense-in-Depth Security Sandbox & Contract Simplification

### 3.1 Static Pre-Admission (Defense Layer 1)

A single process-reusable isolated parser (`StaticOgnlAstParser`, parent = `platformClassLoader`,
with `Ognl.applyExpressionMaxLength(65_536)` and `Ognl.freezeExpressionMaxLength()`) handles all
parse-only OGNL work, eliminating per-query `URLClassLoader` Metaspace churn.

1. **Complete DOM Mixed-Content Scanning (`DynamicOgnlSafetyAdmission`):**
   - Never rely on `XNode.getStringBody()` (MyBatis 3.6.0 `XNode.parseBody()` stops at the first
     `TEXT_NODE`/`CDATA_SECTION_NODE`, silently skipping trailing `${...}` after `<if>`, `<bind>`,
     `<foreach>`, `<where>`, `<trim>`, `<include>`, or CDATA following text).
   - Walk all DOM `node.childNodes` (`Node.TEXT_NODE`, `Node.CDATA_SECTION_NODE`) and extract
     `${...}` with `GenericTokenParser("${", "}")` so `\}` escaping matches stock MyBatis exactly.
   - Replace `MyBatisParameterMappingCapabilityAdmission`'s `indexOf('}')` loop with
     `GenericTokenParser("#{", "}")` + MyBatis `ParameterExpression` semantics, enforcing both
     `typeHandler` (`org.apache.ibatis.type.*`) and `javaType` allowlists identically across XML
     and Java annotation paths.
2. **Hardened AST Capability Policy (`IsolatedOgnlAstAdmission`):**
   - Add `ASTProject`, `ASTSelect`, `ASTSelectFirst`, `ASTSelectLast`, and `ASTSequence` to
     `deniedCapabilityNodeTypes`.
   - Reject `ASTProperty` with `isIndexedAccess == true` whenever the index child is not a safe
     constant (`ASTConst` integer or safe string excluding `class`, `getClass`, `classLoader`,
     `protectionDomain`, `declaringClass`), blocking `x['cl' + 'ass']['name']`.
   - Expose two unified AST utilities:
     - `extractRootIdentifiers(expression)` — returns every top-level root property identifier
       referenced across operators, ternaries, chains, and indexed keys (replacing both
       `DynamicOgnlSafetyAdmission.referencesDatabaseId` and `rawUsesByParameter`'s
       `substringBefore('.')`).
     - `parseConstantLiteral(expression)` — recognizes `ASTConst` and `ASTNegate(ASTConst(Number))`
       inside the isolated loader, catching only `TokenMgrError` / `ExpressionSyntaxException`
       (never swallowing fatal `Error`s such as `OutOfMemoryError` or `ThreadDeath`).

### 3.2 Runtime Sandbox Lockdown Inside `:mybatis-sandbox-agent` (Defense Layer 2)

Even if a future static AST bypass were discovered, runtime execution inside the child
`URLClassLoader` enforces independent hard boundaries using stock MyBatis 3.6.0 APIs:

1. **Unified ClassLoader Isolation (XML & Java Annotation Parity):**
   - Pin `Resources.setDefaultClassLoader(sandboxLoader)`, `Resources.classLoaderWrapper.systemClassLoader = sandboxLoader`, and thread TCCL (`try`/`finally` restored) in one shared sandbox initializer used by both XML and Java annotation preparation.
   - Child loader parent is strictly `ClassLoader.getPlatformClassLoader()`, cutting off all host IDE / plugin classes.
2. **Runtime `OgnlRuntime` Lockdown:**
   - Freeze `Ognl.applyExpressionMaxLength(65_536)` + `Ognl.freezeExpressionMaxLength()`.
   - Initialize `DynamicContext` first so its stock `ContextMap` accessor is registered, then apply guards:
     - Register `DenyAllMethodAccessor` via `OgnlRuntime.setMethodAccessor(...)` on `Object.class`, `Object[].class`, and all 8 primitive array classes (`boolean[].class`, `byte[].class`, `short[].class`, `char[].class`, `int[].class`, `long[].class`, `float[].class`, `double[].class`) — verified in `mybatis-3.6.0.jar` `OgnlRuntime.<clinit>` that stock OGNL registers `ObjectMethodAccessor` individually on `Object.class`, `Object[].class`, and primitive array classes, so overriding only `Object.class`/`Object[].class` would leave primitive array calls (e.g., `intArr.getClass()`, `intArr.clone()`) exposed. In shaded OGNL, both `callMethod` and `callStaticMethod` dispatch through `getMethodAccessor(targetClass)` -> `ClassCacheHandler.getHandler` (walking superclasses to `Object.class` for classes, and returning `null` -> `OgnlException("No method accessor for ...")` fail-closed for interface static calls like `@java.util.List@of()`). This blocks instance, array, and class static method invocations at runtime (`SecurityException`), neutering `OgnlMemberAccess`'s `setAccessible(true)` while Layer 1 AST admission blocks `ASTStaticMethod`/`ASTStaticField` before `OgnlRuntime.classForName` can execute.
     - Register `DenyAllPropertyAccessor` for `Class`, `ClassLoader`, `Module`, `Runtime`, `ProcessBuilder`, `System`, `Thread`, `Package`, `java.lang.reflect.Member`, and `java.security.ProtectionDomain`.
     - Wrap default `Object`, `Object[]`, all 8 primitive array classes, `List`/`Map`/`Set`/`Iterator`/`Enumeration`, and `DynamicContext$ContextMap` `PropertyAccessor`s with `GuardedPropertyAccessor`: deny all `setProperty` writes, deny reflective property names (`class`, `getClass`, `classLoader`, `declaringClass`, `protectionDomain`), and permit property traversal only on allowed JDK data types (`Map`, `Collection`, arrays, `String`, `Number`, `Boolean`, `Character`, `Enum`, `Temporal`, `Date`, `UUID`).
3. **Zero Cross-Loader `ParamMap` Leakage:**
   - Stop instantiating parent-loader `MapperMethod.ParamMap` in `MyBatisInvocationParameterObjectFactory`.
   - Pass only strictly JDK-owned payloads across the classloader boundary (`NONE`, `SINGLE(value, jdkTypeName)`, `MULTI(LinkedHashMap<String, Object>)`), verifying `jdkOwned(value.javaClass)` on collection/map container classes themselves inside `safeInboundValue`.
   - Instantiate `new MapperMethod.ParamMap<>()` inside `:mybatis-sandbox-agent` so `BindingException` and map semantics belong exclusively to the sandboxed MyBatis instance.

### 3.3 Replacing the 959-Line `BranchState` Abstract Interpreter

Delete `BranchState`, the 6-variant `ConstantBindValue` lattice, and `\u0000` widening sentinels from
`MyBatisInvocationContractFactory`. Replace with a ~180-line linear conservative scanner plus
runtime observation:

| Concern | v1 (Removed) | v2 (Target) |
| --- | --- | --- |
| **Constant `<bind>` tracking** | Cartesian `BranchState` (up to 32 states) + widening lattice | Linear scope map (`Map<String, Set<String>>`) backed by `StaticOgnlAstParser.parseConstantLiteral`. Exhaustive `<choose>` (with `<otherwise>`, all branches constant) keeps union up to 8 values; partial `<if>` removes key (fails conservatively to raw); `<foreach>` runs in an isolated child copy and **never** merges inner binds back into outer scope. |
| **`<bind name="value">` scalar/null override** | Unhandled (raw approval bypass confirmed on MyBatis 3.6.0 `TextSqlNode$BindingTokenParser`) | When `parameterCount == 0`, XML-only, or single unannotated nullable/scalar parameter, force `"value"` to be non-constant (always treated conservatively as raw/dynamic). |
| **Multi-parameter `${...}` attribution** | `expression.substringBefore('.')` attributes only first root | `StaticOgnlAstParser.extractRootIdentifiers(expr)` attributes `RAW_INTERPOLATION` to **every** referenced parameter alias; any unrecognized or dynamic root fans out to all active parameters. |
| **Post-preparation raw verification** | `rawSourceFailureP2` accepted only `sum == expected` or all-parameter fan-out (falsely rejecting 2-of-3 multi-root raw uses) | Sandbox agent records every `${...}` expression evaluated at runtime. Every runtime-observed `${...}` **must** emit a raw record in `PreparedExecutionPlan.rawInterpolations`—including parameterless expressions (e.g., `${'1'}`) that reference zero parameters—so `LeapExecutionApprovalPolicy` always enforces `RAW_INTERPOLATION` confirmation per Invariant 3; fail closed if any observed expression cannot be recorded. In addition, every parameter referenced by any runtime-observed `${...}` must carry explicit raw approval in the contract (fail-closed on mismatch). |
| **`#{${field}}` boundary** | `\u0000` widening sentinel tracking | Treat every `${...}` inside `#{...}` as raw interpolation subject to the exact same mandatory `PreparedExecutionPlan.rawInterpolations` recording and explicit raw-approval rule above (including parameterless constant expressions, matching Invariant 3). If it resolves to a small proven constant set (≤8), those names may also be shown as UI hints; fail closed whenever recording or confirmation cannot be guaranteed. |

---

## 4. Layer 2 — Practical Compatibility & Slot-Tracked Multi-Dialect Materializer

### 4.1 Decoupling `SqlDialect` from `MyBatisDatabaseId`

Introduce an explicit `SqlDialect` enum in `:core` (`POSTGRESQL`, `MYSQL`, `ORACLE`, `MSSQL`,
`SQLITE`, `H2`, `ANSI`) carried on `ResolvedExecutionTarget`, `PreparedExecutionPlan`, and its
SHA-256 `fingerprint`.

- `DatabaseToolsTargetResolver` maps IntelliJ `Dbms` to `SqlDialect`:
  - `POSTGRES` → `POSTGRESQL`
  - `MYSQL`, `MARIA`, `MYSQL_AURORA` → `MYSQL`
  - `ORACLE` → `ORACLE`
  - `MSSQL`, `AZURE`, `MSSQL_LOCALDB` → `MSSQL`
  - `SQLITE` → `SQLITE`; `H2` → `H2`
  - `REDSHIFT`, `GREENPLUM`, `COCKROACH`, `MEMSQL` and other unmapped DBMS → `ANSI`.
    Bound materialization returns `DIALECT_UNSUPPORTED`.
- `MyBatisDatabaseId` remains dedicated to `<select databaseId="...">` variant selection, expanded
  in `ConventionalMyBatisDatabaseIds` with standard MyBatis `VendorDatabaseIdProvider` names
  (`PostgreSQL`, `Oracle`, `MySQL`, `MariaDB`, `Microsoft SQL Server`, `H2`, `SQLite`).

### 4.2 XML Projection Practicality & Canonicalization

1. **User DTO `parameterType` Support (`XmlMapperPreparationProjection`):**
   - Java mapper capture excludes custom Map implementations. XML-only application type names
     cannot establish bean identity. The sandbox refuses ambiguous Map pseudo-properties and
     membership on these roots and untyped nested objects. XML-only and uncaptured DTO roots fail
     closed on all property reads; explicit indexed lookups remain available on untyped nested
     objects.
   - When `parameterType` is a valid Java class identifier outside the JDK allowlist (e.g.,
     `com.acme.OrderSearchDto`), strip/normalize `parameterType` to `map` during statement
     projection rather than failing with `CLASS_LOADING_UNSUPPORTED`. Keep `parameterMap`, `lang`,
     `selectKey`, custom `typeHandler`, and arbitrary `#{..., javaType=...}` strictly refused.
   - Validate the original type spelling before normalization. Padded names fail admission.
     Before caller discovery and stock parsing, charge each selected include occurrence
     against the dynamic node, depth and text limits. Count inherited property copies
     and substituted text even for already visited fragments.
   - For active bindings the original normalized class name must match the single captured
     mapper DTO exactly. Capture the JVM binary name from synchronized Java source for
     XML matching and retain the canonical Java type in the method signature. A short
     alias or a different package cannot establish getter types.
   - For an XML-only DTO the projected map has no declared property types. Preparation refuses
     active bound mappings, including aliases, before creating an execution plan. An unselected
     branch with no active mappings does not require a property binding.
   - XML mapper methods and Java annotations capture direct instance field and getter types
     from plain, non-generic Java classes in source (marker interfaces `Serializable` and
     `Cloneable` are allowed; other interfaces are excluded because default getters can alter
     property types). Synchronize editable parameter
     declarations before determining DTO eligibility. The DTO source participates in freshness
     checks. XML capture applies the mapper's per-file size limit to each editable DTO.
     An oversized declaration prevents capture because its property types cannot be verified
     within that limit. The engine converts supplied properties to supported declared types before OGNL
     evaluates aliases or loops. Nested JSON arrays use the declared component type and
     range checks at every array level. It does not load the application class or invoke its getters.
     Records, inherited or compiled DTO types and unproven nested beans are outside this
     binding envelope. An explicit `java.lang.Object` property uses the untyped JSON path
     with ambiguous Map operations refused. A null reference can be tested in dynamic SQL
     without resolving an enum constant. Non-null enum fields require constant metadata
     that DTO capture does not supply. An omitted reference field becomes null, and an omitted
     primitive field takes its JVM default, only when the captured
     class has no explicit constructor, instance initializer or instance field initializer
     and no getter overrides the field. A static getter blocks the property. A primitive
     boolean isX getter takes precedence over getX. Ambiguous boxed pairs and explicit
     primitive nulls remain invalid.
     Reading an absent or unproven property—including from an XML-only or uncaptured DTO whose
     property types are unknown—fails preparation, including through a bare
     name or the XML-only root. Active null DTO bindings remain unsupported. A direct
     binding of a literal `null` declared by `<bind>` has independent per-slot evidence.
     Other generated bindings require type evidence for every possible DTO input.
2. **Unified `databaseId` Exact Matching:**
   - Replace `XmlMapperPreparationProjection`'s `.trim().ifEmpty { null }` / `.isBlank()` logic
     with `:core`'s canonical `selectDatabaseIdVariant()` exact matching (matching
     `XmlMapperSourceDiscovery` and stock MyBatis).
3. **Single Include-Graph Traversal Owner (`:core` `XmlIncludeGraphResolver`):**
   - Consolidate the ~100 lines of `reachesDynamicCanonical`, `reverseFixedEdgesByCanonical`,
     `propertyContextIds`, and `MAX_FRAGMENT_VISITS` / `MAX_PROPERTY_WORK` budgets shared between
     `XmlStatementSourceGraphResolver` and `XmlMapperPreparationProjection` into one pure `:core`
     implementation, enforcing consistent memoized DAG budgets everywhere.

### 4.3 Slot-Offset Bind Tracking (Replacing `PostgreSqlBindMarkerScanner`'s `?` Heuristics)

Guessing which `?` characters are bind markers vs. dialect operators (e.g., PostgreSQL JSONB `?`)
after `BoundSql` generation is fundamentally brittle (it caused both `standard_conforming_strings`
backslash corruption and `FETCH FIRST ? ROWS ONLY` misclassification). Instead, track exact bind
slots inside `:mybatis-sandbox-agent` and pair them with a minimal SQL lexical-context validator:

1. Register `SlotTrackingLanguageDriver extends XMLLanguageDriver` as the default driver on the
   isolated `Configuration` (covering both XML mappers and Java annotation `<script>` and static
   SQL).
2. `SlotTrackingXmlScriptBuilder extends XMLScriptBuilder` overrides `parseDynamicTags(XNode)` and
   delegates to `super.parseDynamicTags(node)` for 100% stock `SqlNode` fidelity.
3. Verified in `mybatis-3.6.0.jar` bytecode: `TrimSqlNode$FilteredDynamicContext` and
   `ForEachSqlNode$PrefixedContext` forward `getParameterMappings()` to their delegate but do
   **not** override `parseParam(String)`, so overriding only the root `DynamicContext.parseParam`
   would miss `#{...}` placeholders inside `<trim>`, `<where>`, `<set>`, and `<foreach>`. Instead,
   all `#{...}` and `${...}` parsing in `mybatis-3.6.0.jar` occurs in exactly three classes:
   `StaticTextSqlNode`, `TextSqlNode`, and static `RawSqlSource`. Because every XML dynamic tag
   handler (`If`, `Trim`, `Where`, `Set`, `ForEach`, `Choose`/`Otherwise`) builds children through
   `parseDynamicTags(XNode)`, `SlotTrackingXmlScriptBuilder.parseDynamicTags()` wraps each
   `StaticTextSqlNode` and `TextSqlNode` child with slot-tracking counterparts (and
   `SlotTrackingLanguageDriver` wraps static `RawSqlSource` and bare dynamic Java annotation
   `TextSqlNode`). Each wrapped node records every runtime-evaluated `${...}` expression, delegates
   each `#{...}` token to stock `ParameterMappingTokenHandler.handleToken(content)`, and emits a
   dynamically selected Private-Use-Area sentinel pair (`<open><index><close>`) chosen via a
   fail-closed scan proving neither delimiter occurs in any captured source document, raw `${...}`
   input, or rendered text (failing closed if no unused sentinel pair is available—never assuming
   fixed `\uE000`/`\uE001` are absent). Verify this end-to-end in PoC #2 across nested `<foreach>`,
   `<trim>`/`<where>`/`<set>`, `<bind>`, `<include>`, and static `RawSqlSource`.
   An active `<trim>` with `?` in either override list fails preparation because the sentinel
   can change stock prefix or suffix matching. Skipped branches retain stock behavior.
4. Immediately after `BoundSql` creation, replace each sentinel sequentially with `"?"` and record
   `bindMarkerOffsets` (`int[]` in the Java agent, converted to `List<Int>` in `:core`), verifying
   that the offset count equals the `orderedBindings` count and every recorded offset indexes `'?'`
   in `sqlWithPlaceholders`.
5. Delete `PostgreSqlBindMarkerScanner`'s `?`-operator guessing logic completely. Before
   materializing literals at `bindMarkerOffsets`, `NativeExecutionPlanMaterializer` runs a
   dialect-aware **SQL lexical-context validator** to confirm every tracked offset sits in executable
   normal SQL—not inside a string literal, quoted identifier, or comment (preserving refusal for
   `SELECT '#{id}'` or `/* #{id} */` while eliminating all `?` vs. JSONB `?` / keyword-heuristic
   bugs).
   - **Authoritative grammar & fail-closed rule:** PR 2 must derive each dialect's complete
     non-executable lexical classes from that dialect's **official tokenizer/grammar specification**
     (cross-checked against JetBrains Database Tools' built-in dialect lexers where applicable,
     while keeping `:core` pure and deterministic). Any **unclosed, ambiguous, or
     compatibility-mode-dependent construct** (e.g., unknown session quoting/escape modes,
     executable conditional comments, or dialect compatibility-mode quoting) **fails closed**
     before materialization.
   - **Minimum per-dialect lexical classes (non-exhaustive baseline; official dialect tokenizer is
     authoritative in PR 2):**
     - **PostgreSQL:** `'...'` (`''`-only escaping under the PostgreSQL 9.1+ default
       `standard_conforming_strings = on`, per `#630`; live session GUCs are not probed before
       explicit user execution under the zero-side-effect boundary),
       `E'...'`/`e'...'` backslash-escape strings, `U&'...'`/`u&'...'`, `B'...'`/`X'...'`,
       `$$...$$`/`$tag$...$tag$` dollar-quoted strings, `"..."` (`""` escaping) and
       `U&"..."`/`u&"..."` identifiers, `--` line comments, and nested `/* ... */` block comments.
     - **MySQL / MariaDB:** `'...'`, `"..."` (treated as non-executable regardless of `ANSI_QUOTES`),
       prefixed hex/bit/national/charset literals (`X'...'`, `B'...'`, `N'...'`, `_charset'...'`),
       backtick `` `...` `` (`` `` `` escaping) identifiers, `-- ` (whitespace-following) and `#`
       line comments, `/* ... */` block comments, and fail-closed refusal on ambiguous
       backslash-before-quote when `NO_BACKSLASH_ESCAPES` is unknown or on executable conditional
       comments (`/*!...*/` / `/*M!...*/`).
     - **Oracle:** `'...'`, `N'...'`/`n'...'`, `q'<delim>...<delim>'`/`Q'<delim>...<delim>'` and
       `nq'<delim>...<delim>'`/`NQ'<delim>...<delim>'` alternative quoting (`[]`, `{}`, `()`,
       `<>`, or matching single char), `"..."` (`""` escaping) identifiers, `--` line comments, and
       `/* ... */` block comments.
     - **MSSQL:** `'...'` and `N'...'`/`n'...'`, `[...]` (`]]` escaping) and `"..."` (`""` escaping)
       identifiers, `--` line comments, and nested `/* ... */` block comments.
     - **H2:** `'...'` (`''` escaping), `N'...'`/`n'...'`, `U&'...'`/`u&'...'`, `X'...'`/`x'...'`,
       `$$...$$` dollar-quoted strings, `"..."` (`""` escaping), `U&"..."`/`u&"..."`, and backtick
       `` `...` `` (`` `` `` escaping) identifiers (unconditionally tokenized by H2's `Tokenizer`),
       `--` and `//` line comments, nested `/* ... */` block comments, and fail-closed refusal for
       compatibility-mode-only quoting (e.g., `[id]`). The lexer allows balanced ARRAY constructors
       with tracked markers outside the brackets. Markers inside remain ambiguous across modes.
     - **SQLite:** `'...'` (`''` escaping), `X'...'`/`x'...'` blob literals, `"..."` (`""` escaping)
       / `[...]` / `` `...` `` (`` `` `` escaping) identifiers, `--` line comments, and `/* ... */`
       block comments.

### 4.4 `jdbcType == null` Support & Multi-Dialect Literal Rendering

Under stock MyBatis 3.6.0, ordinary `#{id}` / `#{name}` placeholders leave
`ParameterMapping.jdbcType == null`; when `runtimeValue != null`, MyBatis resolves the handler via
`TypeHandlerRegistry.getTypeHandler(runtimeValue.javaClass, null)`.

- **Deterministic Type Resolution:**
  - `runtimeValue != null`: validate compatibility when explicit `jdbcTypeIdentity` is present;
    when `jdbcTypeIdentity == null`, resolve deterministically from `(typeHandlerIdentity,
    mappingJavaTypeIdentity, InputValue)`.
  - `runtimeValue == null`: use explicit `jdbcTypeIdentity` / `effectiveJdbcTypeIdentity` or
    `declaredJavaTypeIdentity` for typed `CAST(NULL AS ...)` when known; emit dialect-safe `NULL`
    when untyped. PostgreSQL nulls follow pgjdbc type selection. CHAR and BLOB use
    `character` and `oid`. TIME, TIMESTAMP and TIMESTAMP_WITH_TIMEZONE leave inference to
    the server. NCHAR and NVARCHAR nulls are unsupported.
  - Oracle temporal literals require years 1 through 9999 CE, including the UTC year for
    offset-aware values. Proleptic ISO years at or below zero have no direct Oracle spelling.
- **Token-Boundary Preservation for Literal Substitution**
  - Separate literals from adjacent keyword or identifier characters on either side of a
    tracked marker. Preserve existing whitespace and operators, including MySQL LIMIT punctuation.
  - Never substitute a bare negative numeric literal directly adjacent to a preceding unary/binary
    `-` operator (e.g., `balance-#{amount}` with `amount = -5` would become `balance--5`, forming a
    SQL `--` line comment and silently discarding the trailing `WHERE` clause). Negative numeric
    literals (or all non-`CAST` signed numerics) must be parenthesized (`(-5)`) or `CAST`-wrapped so
    surrounding SQL lexical token boundaries can never change.
- **Expanded Practical Types:** add end-to-end support across IDE PSI capture → `:core` contract/codec
  → `:mybatis-engine` conversion → `:core` materializer for `UUID`, `Instant` / `OffsetDateTime`,
  `java.util.Date` / `java.sql.Date` / `java.sql.Time` / `java.sql.Timestamp`, `char` / `Character`,
  and Java `Enum`. Enum detection (`PsiClass.isEnum` and constant names) lives strictly in the IDE
  plugin capture adapters (`src/main`: `XmlMapperMethodCaptureAdapter` /
  `JavaAnnotationSourceCaptureAdapter`), emitting pure `:core` scalar metadata so `:core` and
  `:mybatis-engine` remain completely free of IntelliJ PSI dependencies.
  The adapters capture enum field and getter names, including constant-specific declarations.
  Reads of these properties fail before execution because the sandbox cannot evaluate
  application code. Unknown bare names still resolve to the single unnamed enum argument.

PostgreSQL time and timestamp literals, including `OffsetDateTime`, must be exact
to the microsecond. Materialization rejects finer values with `BINDING_VALUE_UNSUPPORTED` before
dispatch because PostgreSQL would round them. This also applies to supported MySQL time and
datetime literals. SQL Server permits 100-nanosecond steps.

Each plan freezes the verified JDBC binding modes and includes them in its fingerprint.
Delivery checks them again. PostgreSQL non-null Float uses real only with pgjdbc 42.7
and verified binary float4 transfer. Text transfer can select double precision even with
a REAL hint. A disabled or unknown transfer mode blocks this binding.
PostgreSQL varchar casts for text and VARCHAR nulls require pgjdbc 42.7 with
extended queries and default or explicit varchar binding. Simple queries,
stringtype=unspecified and unverified settings fail closed for those bindings.
PostgreSQL and Oracle reject national text setters. The former lacks setNString and an
ordinary Oracle VARCHAR2 literal can lose national characters during conversion.
For MySQL and MariaDB, the outer CAST AS CHAR on decoded hex text applies the connection
character set and collation.

Scalar decimal and JSON number decoding retain a negative zero sign until Java type
conversion. Float and Double reject negative zero, including negative underflow and
generated values. Exact integer and BigDecimal conversions retain their usual zero semantics.

SQL Server 2008 or newer with Microsoft JDBC 13.2 requires sendTimeAsDatetime=false for
LocalTime and datetimeParameterType=datetime2 (including its default) for LocalDateTime.
The corresponding TIME and TIMESTAMP nulls require the same evidence. Ordinary StringTypeHandler
bindings also render via the nvarchar path when sendStringParametersAsUnicode is verified true
(including its default) across the URL and properties; false or unverified settings fail closed.
Ambiguous settings
and unverified driver or server versions block these declarations. Non-null legacy
java.sql.Time and java.sql.Timestamp remain unsupported.

MySQL NStringTypeHandler bindings require Connector/J 8 or 9 with a plain single-host URL,
no useConfigs/propertiesTransform, an explicit UTF-8 characterEncoding (utf-8/utf8)
everywhere it appears, and no non-utf8mb4 connectionCollation; otherwise national text
fails closed to avoid dropping _utf8 semantics.

Fractional MySQL TIME and DATETIME values require a MySQL datasource with Connector/J 8
or 9, server version 5.6.4 or newer and verified fractional-second settings. A plain
single-host URL and the merged driver properties must leave sendFractionalSeconds and
sendFractionalSecondsForTime enabled or at their default. Disabled options, indirect
configuration and unknown metadata block fractional values. Whole seconds remain available.
The plan stores only the resulting capability and rechecks it before delivery.
The shared MariaDB and Aurora dialect classification alone cannot establish that capability.

For non-null Instant and java.util.Date, stock MyBatis uses setTimestamp. The pinned pgjdbc
driver sends an unspecified parameter. An explicit TIMESTAMPTZ literal can shift a cast to
timestamp or date when the JVM and session zones differ. PostgreSQL materialization rejects
these inputs until the conversion is proven. The same restriction applies to java.sql.Date,
java.sql.Time and java.sql.Timestamp because pgjdbc can send an offset that a local literal
loses on casts to zoned types. The local rows below apply to java.time mappings on PostgreSQL.
OffsetDateTime retains its explicit offset.

H2 applies its session time zone to JDBC date, time and timestamp setters. Without a verified
session zone, the materializer rejects non-null java.sql.Date, java.sql.Time and java.sql.Timestamp
along with Instant and java.util.Date. The local temporal rows below apply to java.time mappings
on H2. H2 renders null parameters as plain NULL because its setNull leaves type inference to
the surrounding expression, including mixed-type COALESCE.

Microsoft JDBC 13.2 uses JVM-local calendar fields for setTimestamp without a Calendar.
SQL Server rejects non-null Instant and java.util.Date because a UTC datetimeoffset can change
a date cast. The driver's sendStringParametersAsUnicode setting affects even setNull.
Explicit JDBC TINYINT and REAL nulls use tinyint and float respectively.
Microsoft JDBC setByte transmits one unsigned byte. A Java byte of -1 maps to tinyint 255.
BINARY and VARBINARY nulls use varbinary(8000), while LONGVARBINARY and BLOB nulls
use varbinary(max). For nullable Byte and byte array bindings, declare TINYINT and
the intended binary JDBC type respectively. Absent a proven JDBC type, including
the default OTHER, the renderer refuses these nulls. SQL Server rejects all effective
OTHER nulls because the driver can fall back to a binary declaration.
For ordinary unencrypted bindings, cast national text to nvarchar(4000) through
4,000 UTF-16 units and binary values to varbinary(8000) through 8,000 bytes.
Above those limits use nvarchar(max) and varbinary(max) respectively.
Oracle JDBC setNull uses NUMBER for standard REAL, FLOAT and DOUBLE.
Oracle refuses effective JDBC OTHER nulls because driver acceptance is unproven.
For SQL Server, explicit NCHAR and NVARCHAR nulls use nvarchar(4000) under ordinary driver
defaults. VARCHAR and CHAR nulls also use nvarchar(4000) when sendStringParametersAsUnicode is
verified true (including its default); other string nulls fail closed without connection evidence.
For non-null SQL Server text, `NStringTypeHandler` proves `setNString`, and `StringTypeHandler`
is accepted when `sendStringParametersAsUnicode` is verified `true` across URL and properties.
Ordinary strings with false or unverified settings and character setters fail closed even when
the mapping includes a national JDBC type hint.
MySQL Connector/J 9.4 serializes
an unrecognized UUID object to binary through setObject. The shared MySQL/MariaDB dialect
rejects UUID objects while accepting caller-supplied strings.

| Value / Java Type | PostgreSQL | MySQL / MariaDB | Oracle | MSSQL | H2 | SQLite |
| --- | --- | --- | --- | --- | --- | --- |
| **String / Char / Enum** | `CAST(E'...' AS varchar)`. Reject NUL, unpaired UTF-16 and national setters | Quoted text or `CAST(CONVERT(X'...' USING utf8mb4) AS CHAR)`. `NStringTypeHandler` requires verified UTF-8 `characterEncoding` | `CAST(... AS VARCHAR2(4000))`. Reject national setters | `NStringTypeHandler`, or `StringTypeHandler` with verified `sendStringParametersAsUnicode=true`, cast to nvarchar with the driver width | `'...'` (`''` escape) | `'...'` (`''` escape) |
| **Byte / Short / Int / Long / BigInteger** | `CAST('v' AS smallint/bigint/numeric)` or `(v)` | `v` (parenthesize negatives), `BigInteger` uses `DECIMAL(p, 0)` | `v` (`(v)` when `< 0`) | `Byte` uses unsigned `tinyint`, `Short` uses `smallint`, `Int` uses integer expressions, `Long` uses `bigint`. `BigInteger` requires exactly 38 digits | Cast to `TINYINT`, `SMALLINT`, `INTEGER`, `BIGINT` or `NUMERIC(p, 0)` | Signed 64-bit range only. `BigInteger` uses quoted digits (Xerial TEXT), other integers use numeric expressions |
| **Float / Double / BigDecimal** | `CAST('v' AS real/double precision/numeric)`. `Float` requires binary float4 | Finite numbers only. Refuse `Float` if its decimal text parses to a different double than the widened binary value | `BigDecimal` within `NUMBER` bounds only. Float and Double require driver settings absent from the plan. | `CAST(v AS float)` for widened `Float` and `Double`. `BigDecimal` requires computed precision 38 so both driver modes agree on `decimal(38,s)` | Cast to `REAL`, `DOUBLE PRECISION` or `NUMERIC(p, s)` | `Float` widened to `Double` and `Double`: `v` (`(v)` when `< 0`); `BigDecimal`: typed refusal (fail closed: SQLite has no lossless exact decimal literal class and rounds fractional literals to IEEE-754 `REAL`) |
| **Boolean** | `TRUE` / `FALSE` | `TRUE` / `FALSE` | `1` / `0` | `CAST(1 AS bit)` / `CAST(0 AS bit)` | `TRUE` / `FALSE` | `1` / `0` |
| **byte[]** | `decode('hex', 'hex')` | `X'hex'` | `HEXTORAW('hex')` | Cast hex to varbinary with the driver width | `X'hex'` | `X'hex'` |
| **LocalDate** | `DATE 'YYYY-MM-DD'` with year of era and optional ` BC` (4714-11-24 BC through 5874897-12-31 AD) | `DATE 'YYYY-MM-DD'` | `DATE 'YYYY-MM-DD'` | `CAST('YYYY-MM-DD' AS date)` | `DATE 'YYYY-MM-DD'` | Typed refusal unless storage convention (`date_class`/`date_precision` or verified ISO-8601 text) is proven (`sqlite-jdbc` defaults to `DateClass.INTEGER` milliseconds) |
| **LocalTime** | `TIME 'HH:MM:SS...'` | `TIME 'HH:MM:SS...'` | Typed refusal (no Oracle `TIME`) | `LocalTime` only, `CAST('HH:MM:SS...' AS time)` | `TIME 'HH:MM:SS...'` | Typed refusal unless storage convention (`date_class`/`date_precision` or verified ISO-8601 text) is proven |
| **LocalDateTime / Timestamp** | `TIMESTAMP 'YYYY-MM-DD HH:MM:SS...'` | `TIMESTAMP 'YYYY-MM-DD HH:MM:SS...'` | `TIMESTAMP 'YYYY-MM-DD HH:MM:SS...'` | `LocalDateTime` only, `CAST('YYYY-MM-DDTHH:MM:SS...' AS datetime2)` | `LocalDateTime` only, `TIMESTAMP 'YYYY-MM-DD HH:MM:SS...'` | Typed refusal unless storage convention (`date_class`/`date_precision` or verified ISO-8601 text) is proven (`sqlite-jdbc` defaults `Date`/`Timestamp` to `INTEGER` milliseconds, which compares unequal to ISO text) |
| **Instant / java.util.Date / OffsetDateTime** | `OffsetDateTime` only, `TIMESTAMPTZ 'ISO-8601'` | Typed refusal (fail closed: MySQL has no session-`time_zone`-independent timezone-aware literal, and `FROM_UNIXTIME` / local `TIMESTAMP` can collapse distinct instants across DST fallback unless UTC session state is proven) | `OffsetDateTime` only, `TIMESTAMP 'YYYY-MM-DD HH:MM:SS.FF +HH:MM'` | `OffsetDateTime` only, `CAST('...' AS datetimeoffset)` | `Instant` and `java.util.Date` refused without a verified session zone for JDBC `setTimestamp`. `OffsetDateTime` uses `TIMESTAMP WITH TIME ZONE 'YYYY-MM-DD HH:MM:SS...+HH:MM'` | Typed refusal (fail closed: SQLite has no native timezone-aware timestamp type and mixed-offset text or `INTEGER`/`REAL` epoch columns compare inconsistently unless a single storage convention is explicitly proven) |
| **UUID** | `CAST('uuid' AS uuid)` | Typed refusal | Typed refusal | `CAST('uuid' AS uniqueidentifier)` | `CAST('uuid' AS uuid)` | `'uuid'` |
| **Typed / Untyped NULL** | `CAST(NULL AS <pgType>)` or `NULL` | `NULL` | `CAST(NULL AS <oraType>)` or `NULL` | `CAST(NULL AS <tsqlType>)` or `NULL` within the string restrictions above. Supported DECIMAL and NUMERIC nulls use `decimal(38, 0)`. Exact-number nulls with JDBC OTHER are refused. | `NULL` | `NULL` |

---

## 5. Layer 3 — Coroutine-Based IDE Orchestration & SDK Hardening

1. **Collapse 6 Callback Coordinators into One `MyBatisExecutionService(project, coroutineScope)`:**
   - Replace `LeapActionContextAdmissionCoordinator` (913 LOC), `LeapExecutionInvocationCoordinator`
     (216 LOC), `LeapExecutionDeliveryCoordinator` (378 LOC), `LeapExecutionCandidateAdapter` /
     `Coordinator` (204 LOC), `LeapPreparationSourceSelectionAdapter` (117 LOC), and
     `LeapProjectXmlMapperExpansionAdapter` (107 LOC) with a single structured-concurrency pipeline
     (~300 LOC).
   - Project-scoped `CoroutineScope` automatically cancels in-flight work on project disposal or
     dynamic plugin unload, removing dozens of manual `isInvocationActive()` checks.
   - Linear `suspend` sequence: EDT active-editor snapshot → `withBackgroundProgress` + `readAction`
     source graph & mapper method capture → EDT target picker (if unset) → EDT parameter dialog →
     `withBackgroundProgress` (`Dispatchers.Default`) sandbox preparation & materialization → EDT
     SQL preview/approval → EDT final source/target revalidation & native console dispatch.
2. **IntelliJ Platform SDK & Concurrency Fixes (#631):**
   - `XmlMapperMethodCaptureAdapter`: remove bare `application.invokeAndWait(synchronize)` (use
     coroutine-safe `readAndEdtWriteAction` / `edtWriteAction` commit) and handle
     `DumbService.isDumb(project)` / `IndexNotReadyException` fail-closed with a clear typed
     indexing refusal (or wait for smart mode)—never silently falling back to XML-only execution
     when indexes are unavailable, because transient IDE indexing state must not alter caller
     authority for a Java-backed mapper.
   - `ContractInputHistoryService`: synchronize all state access and return a deep copy from
     `getState()` to eliminate `ConcurrentModificationException` during background serialization;
     align KDoc and UI workspace plain-text warnings (evaluate opt-in `PasswordSafe` if needed).
   - `MyBatisActionInterceptorActivity`: move VFS/settings pruning onto `withContext(Dispatchers.IO)`
     with `coroutineContext.ensureActive()` inside the loop.
3. **Console Ownership & UX Improvements (#635):**
   - **Console selection vs. buffer preservation reconciliation:** `docs/product-contract.md` and
     `AGENTS.md` currently mandate console selection order (remembered runtime source+target
     association → unique current-mapper filename match → sole eligible console → explicit chooser →
     auto-create only when none exists), under which borrowing a user console overwrites its buffer
     on dispatch. PR 4 must reconcile this explicitly rather than silently bypassing either
     contract:
     - **Option A (closes #635 in PR 4 with policy amendment):** amend both
       `docs/product-contract.md` and `AGENTS.md` explicitly in PR 4 to prefer a dedicated zMyBatis
       `LightVirtualFile` console (`<mapper> - zMyBatis`) ahead of borrowing an unrelated user SQL
       console.
     - **Option A' (closes #635 in PR 4 with no policy change):** keep the existing selection order
       in both `docs/product-contract.md` and `AGENTS.md` unchanged and implement a lifecycle-safe
       buffer preservation mechanism on borrowed consoles, satisfying all `#635` acceptance
       criteria.
     - **Option B (advances #635 without closing):** keep the existing selection order unchanged
       without adding borrowed-console buffer preservation in PR 4, leaving `#635` open (or
       splitting buffer preservation into a separate tracked product decision) rather than closing
       `#635` with an unmet criterion.
   - Upgrade `SqlPreviewDialog` from plain `JBTextArea` to IntelliJ `EditorTextField` with
     `SqlFileType` syntax highlighting.
   - Replace exposed internal stage chains (`invocation-failed:delivery-failed:...`) in user dialogs
     with concise cause + actionable remediation messages (keeping stage codes in redacted IDE logs).

---

## 6. Disposition & Reconciliation Plan for Existing Issues (#627, #629–#632, #634–#635, #593, #561) and PR #628

Existing open issues and PR #628 are **not** abandoned or closed prematurely. Each item maps to a
concrete v2 phase PR with clear ownership and closing conditions:

| Item | Current State | v2 Target Owner | Disposition & Reconciliation Plan |
| --- | --- | --- | --- |
| **#627 / PR #628** (`fix/627-mapper-local-include-refid`) | Open PR (15+ review rounds; uncommitted working tree in `.worktrees/pr-628` breaks 5 `P2CallerAuthorityParityTest` tests; 3 open CodeRabbit findings on multi-root `${}`, `<bind name="value">`, `<foreach>` bind merge) | **PR 2** (shared `XmlIncludeGraphResolver`) & **PR 3** (contract simplification) | **Recommend superseding PR #628 rather than investing further review rounds in the `BranchState` abstract interpreter.** Preserve and port only the durable #627 assets: `StaticXmlInclude` budget constants, mapper-local parameterized nested-include graph resolution, and #627 parity/negative tests. Discard the `BranchState` 6-variant lattice and `\u0000` widening sentinel commits. Keep #627 open until PR 2 + PR 3 merge and verify all #627 acceptance criteria against the stock MyBatis oracle. *(Do not close PR #628 until the replacement PRs land or the maintainer explicitly archives it.)* |
| **#629** (`security(mybatis): close OGNL safety admission bypasses and Java annotation classloader/typeHandler gaps`) | Open (`type:security`) | **PR 1** (`feat/v2-sandbox-agent-and-security`) | **Expanded and closed by PR 1.** Covers all three originally filed findings (mixed-content DOM `${...}` bypass, dynamic `ASTProperty` / projection AST bypass, Java annotation classloader hardening & `GenericTokenParser` `#{}` option scanning) **plus** the two additional findings discovered during the full audit: runtime `OgnlRuntime` `MethodAccessor`/`PropertyAccessor` lockdown and eliminating cross-loader `MapperMethod.ParamMap` leakage. |
| **#630** (`fix(materialization): fix PostgreSQL standard_conforming_strings escaping and JSONB ? disambiguation`) | Open (`type:bug`) | **PR 2** (`feat/v2-slot-tracking-and-multi-dialect`) | **Resolved at the root and closed by PR 2.** Instead of patching `PostgreSqlBindMarkerScanner`'s state machine and keyword list, PR 2 deletes the `?` re-lexer heuristics entirely and replaces them with sandbox `SlotTrackingXmlScriptBuilder` / `SlotTrackingLanguageDriver` offsets plus dialect-aware SQL lexical-context validation. All #630 regression cases (`'C:\', #{id}`, `'a\', #{id}, 'b?c', E'x\'y'`, `FETCH FIRST ? ROWS ONLY`, `INTERVAL ? DAY`) remain mandatory tests. |
| **#631** (`fix(ide): harden IntelliJ SDK threading, Dumb Mode handling, history concurrency, and databaseId matching`) | Open (`type:bug`, `type:maintenance`) | **PR 2** (`databaseId`) & **PR 4** (IDE threading/history/startup) | **Split cleanly across PR 2 and PR 4; closed by PR 4.** Item #4 (`databaseId` exact-match alignment in `XmlMapperPreparationProjection`) lands with XML projection canonicalization in PR 2. Items #1–#3 (`XmlMapperMethodCaptureAdapter` Dumb Mode & commit safety, `ContractInputHistoryService` thread safety, `MyBatisActionInterceptorActivity` `Dispatchers.IO` + `ensureActive()`) land in PR 4 alongside the coroutine pipeline cutover. |
| **#632** (`refactor(mybatis): deduplicate include traversal, reuse static OGNL parser classloader, and remove dead code`) | Open (`type:task`, `type:maintenance`) | **PR 1**, **PR 2**, **PR 3** | **Delivered across PR 1–3; closed by PR 3.** Static OGNL parser classloader reuse + AST root extractor land in PR 1; shared `:core` `XmlIncludeGraphResolver` & consistent DAG budgets land in PR 2; dead-code removal (`JavaAnnotationParameterContractFactory`, `IsolatedDynamicMyBatisPreparation.prepare`) lands in PR 3. |
| **#634** (`feat(materialization): support untyped #{param} (jdbcType=null), multi-dialect SQL, DTO parameterType, and practical Java types`) | Open (`type:feature`) | **PR 2** (`feat/v2-slot-tracking-and-multi-dialect`) | **Delivered and closed by PR 2.** Covers `jdbcType == null` deterministic rendering, `SqlDialect` + multi-dialect renderers, XML DTO `parameterType` normalization, and end-to-end `UUID`/`OffsetDateTime`/`Date`/`char`/`Enum` support (non-null `Instant` remains refused until session timezone is proven). |
| **#635** (`feat(ide): simplify orchestration to coroutines, preserve user SQL consoles, highlight SQL preview, and surface actionable errors`) | Open (`type:feature`) | **PR 4** (`refactor/v2-coroutine-ide-pipeline`) | **Delivered in PR 4 (closed only under Section 5 Option A or A').** Consolidates 6 callback coordinators into `MyBatisExecutionService`, upgrades `SqlPreviewDialog` to `EditorTextField`, and improves actionable refusal dialogs. PR 4 closes `#635` only if it lands either Option A (explicit `docs/product-contract.md` + `AGENTS.md` amendment) or Option A' (lifecycle-safe buffer preservation for borrowed consoles without changing selection order); under Option B it advances `#635` and leaves console buffer preservation open. |
| **#593** (`refactor(execution): simplify parameter type validation and delegate semantics to stock MyBatis`) | Open (`type:task`, `type:maintenance`) | **PR 2** & **PR 3** | **Directly satisfied by PR 2–3.** Removing artificial `jdbcType != null` restrictions, normalizing DTO `parameterType`, and delegating runtime `${}` / dynamic semantics to sandboxed stock MyBatis fulfill #593's simplification goal. |
| **#561** (`release(v1.0.0): human smoke and publication readiness`) | Open (`type:task`) | **PR 5** | Remains the final release gate after PR 1–5 pass exact-HEAD CI, Plugin Verifier (IDEA & DataGrip 2026.3.0.1), Starter/Driver E2E, and human smoke on the packaged candidate ZIP. |

---

## 7. Phased PR Execution Roadmap & Pre-PR-1 PoC Gate

Per [AGENTS.md](../AGENTS.md) and [EG-AI-001](engineering/agent-execution-policy.md), activate **one
bounded work unit at a time**—do not pre-create all phase PRs. Every phase PR must keep `main`
releasable and satisfy native CI (`Merge Gate`).

### 7.1 Pre-PR-1 Technical PoC Gate (Mandatory Before Coding PR 1)

Before opening PR 1, run three focused JVM/build verification probes against bundled stock MyBatis
`3.6.0` and IntelliJ Platform `2026.3.0.1`:

1. **PoC #1 — `OgnlRuntime` Runtime Lockdown vs. `DynamicContext` Init Order:**
   - Verify that initializing `DynamicContext` first and then installing `DenyAllMethodAccessor`
     on `Object.class`, `Object[].class`, and all 8 primitive array classes (`boolean[]`..`double[]`),
     `DenyAllPropertyAccessor` on reflective/runtime classes, and `GuardedPropertyAccessor` on
     default object/array/collection/`ContextMap` accessors allows 100% of standard MyBatis dynamic
     expressions (`a != null`, `list.size > 0`, `map['k']`, `a + b`, `foreach`, `bind`, `choose`)
     while blocking `x['cl'+'ass']['name']`, `@java.lang.Runtime@getRuntime()`, primitive array
     calls (`intArr.getClass()`, `intArr.clone()`), interface static calls (`@java.util.List@of()`),
     and arbitrary instance method calls.
2. **PoC #2 — `SlotTrackingXmlScriptBuilder` & Static `RawSqlSource` Coverage Across Nested Dynamic Tags:**
   - Verify against stock MyBatis `3.6.0` bytecode and live execution that wrapping
     `StaticTextSqlNode` and `TextSqlNode` in `SlotTrackingXmlScriptBuilder.parseDynamicTags()`
     (plus static `RawSqlSource` and bare dynamic `TextSqlNode` in `SlotTrackingLanguageDriver`)
     routes every `#{...}` across nested `<foreach>` (`ForEachSqlNode$PrefixedContext`),
     `<trim>`/`<where>`/`<set>` (`TrimSqlNode$FilteredDynamicContext`), `<bind>`, `<include>`, and
     static SQL through the dynamically chosen unused PUA sentinel hook (including negative test
     when source SQL and raw inputs contain `\uE000`/`\uE001`), asserting byte-exact SQL parity
     with stock MyBatis, exact offset/binding alignment, and SQL lexical-context rejection of
     `SELECT '#{id}'`.
3. **PoC #3 — `:mybatis-sandbox-agent` Packaging & Plugin Verifier Resolution:**
   - Confirm that the compiled `:mybatis-sandbox-agent` JAR is packaged cleanly by `buildPlugin` /
     `prepareSandbox`, resolved deterministically via a local-only artifact locator (matching
     `MyBatisRuntimeArtifact`'s fail-closed rules), loads shaded `org.apache.ibatis.ognl.*` and
     `MapperMethod` solely from `mybatis-3.6.0.jar` inside the child loader without touching the
     host classpath, never leaks into the parent classloader, and passes IntelliJ Plugin Verifier on
     both IDEA Ultimate and DataGrip `2026.3.0.1`.

### 7.2 PR-by-PR Sequence

| Phase | Branch / PR | Linked Issues | Scope & Deliverables | Exit Gate |
| --- | --- | --- | --- | --- |
| **PR 0 (Decision)** | `fix/627-mapper-local-include-refid` (PR #628) | #627 | Decide whether to leave PR #628 paused until PR 2–3 supersede it (recommended) or perform a minimal local recovery first. Local `.worktrees/pr-628` uncommitted edits must not leak into `main`. | Maintainer decision recorded |
| **PR 1** | `feat/v2-sandbox-agent-and-security` | Closes #629; advances #632 | Add `:mybatis-sandbox-agent`; enforce Layer 1 (full DOM text/CDATA + `GenericTokenParser` + hardened AST + reusable `StaticOgnlAstParser`) and Layer 2 (`OgnlRuntime` lockdown + `Resources` hardening + in-sandbox `ParamMap`); unify XML & Java annotation isolation. | PoC #1–#3 pass; all #629 adversarial tests pass; `:core:test` + `:mybatis-engine:test` green |
| **PR 2** | `feat/v2-slot-tracking-and-multi-dialect` | Closes #630, #634; advances #627, #631, #632, #593 | Implement `SlotTrackingLanguageDriver` / `bindMarkerOffsets` + SQL lexical-context validator + runtime `${...}` recording into `PreparedExecutionPlan.rawInterpolations` for all observed expressions (including parameterless `${'1'}` and `#{${field}}`, failing closed if any observed expression cannot be recorded); delete `PostgreSqlBindMarkerScanner`'s `?` heuristics; introduce `SqlDialect` + `SqlDialectLiteralRenderer` (PostgreSQL, MySQL/MariaDB, Oracle, MSSQL, H2, SQLite) with token-boundary-safe signed numerics; support `jdbcType == null`, `UUID`, `Instant`/`OffsetDateTime`, `Date`/`sql.*`, `Char`, `Enum`; normalize DTO `parameterType`; align `databaseId` exact match; unify `:core` `XmlIncludeGraphResolver`. | All #630 regressions (plus `balance-#{amount}` with `-5`, `SELECT '#{id}'`, H2 `$$#{value}$$` / `// #{value}` / `` `#{label}` ``, and MySQL `/*!...*/`) + runtime `${...}` `rawInterpolations` & `LeapExecutionApprovalPolicy` confirmation tests for parameterless `${'1'}` and `#{${field}}` + `jdbcType=null` + DTO `parameterType` + 6-dialect unit tests + PostgreSQL Starter E2E green |
| **PR 3** | `refactor/v2-contract-simplification` | Closes #627, #632, #593 | Delete `BranchState` 6-variant abstract interpreter; replace with ~180 LOC conservative linear scanner + AST multi-root attribution + `<bind name="value">` guard + `<foreach>` non-merge + runtime `${...}` observation gate; delete dead code (`JavaAnnotationParameterContractFactory`, `IsolatedDynamicMyBatisPreparation.prepare`); port #627 nested include tests. | Updated `P2CallerAuthorityParityTest` + #627 oracle parity + preserved runtime `${...}` `rawInterpolations` & `LeapExecutionApprovalPolicy` confirmation tests for parameterless `${'1'}` and `#{${field}}` + full `:core` / `:mybatis-engine` test suites green |
| **PR 4** | `refactor/v2-coroutine-ide-pipeline` | Closes #631; advances #635 (closes #635 under Section 5 Option A or A') | Collapse 6 `Leap*Coordinator` classes into `MyBatisExecutionService(project, coroutineScope)`; fix `XmlMapperMethodCaptureAdapter` Dumb Mode (fail-closed indexing refusal) & document commit, `ContractInputHistoryService` thread safety, `MyBatisActionInterceptorActivity` `Dispatchers.IO` + `ensureActive()`; reconcile console buffer preservation explicitly with `docs/product-contract.md` and `AGENTS.md` (Section 5 Option A / A' / B); upgrade `SqlPreviewDialog` to `EditorTextField` + actionable failure dialogs. | Light IDE tests + Plugin Verifier (IDEA & DataGrip 2026.3.0.1) + full Starter/Driver E2E green |
| **PR 5** | `docs/v2-architecture-and-release-gate` | Advances #561 | Reconcile `docs/mybatis-compatibility-architecture.md`, `docs/product-contract.md`, `docs/leap-architecture.md`, `README.md`, and `samples/` (add real-world `#{id}` without `jdbcType`, DTO `parameterType`, and multi-dialect fixtures). | Full CI + exact-candidate ZIP human smoke for v1.0.0 |

---

## 8. Non-Negotiable Invariants Preserved Across All Phases

The v2 redesign **must not weaken** any of the following repository contracts:

1. **Authoritative unsaved editor content:** execution always reads the active editor `Document` snapshot, never silently falls back to disk, and never auto-saves user files.
2. **Stock MyBatis semantic authority:** zMyBatis never reimplements a second OGNL evaluator or dynamic-SQL grammar.
3. **Strict `#{}` vs. `${}` separation:** raw interpolation always remains explicitly classified, non-retainable in input history, and subject to mandatory confirmation; mutations (`INSERT`/`UPDATE`/`DELETE`) always require final-artifact confirmation.
4. **Target identity safety:** v3 persistence keeps stable datasource UUID + explicit named schema; wrong-target execution remains strictly worse than refusal; pre-dispatch revalidation remains mandatory.
5. **Privacy & redacted diagnostics:** `SensitiveLoggingContractTest` remains enforced—normal logs never emit parameter values, raw `${}` text, materialized SQL, credentials, or source/target display identities.
6. **Host & verification independence:** IntelliJ IDEA Ultimate `2026.3.0.1` and DataGrip `2026.3.0.1` remain independently verified via Plugin Verifier and Starter/Driver E2E; no `@Internal`/`@Experimental` editor-open APIs or legacy evaluator fallbacks may be reintroduced.
