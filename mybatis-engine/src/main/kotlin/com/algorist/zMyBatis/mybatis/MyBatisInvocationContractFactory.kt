package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.input.ExpectedInputType
import com.algorist.zMyBatis.core.input.InputAlias
import com.algorist.zMyBatis.core.input.InputAliasKind
import com.algorist.zMyBatis.core.input.InputContractProblem
import com.algorist.zMyBatis.core.input.InputContractProblemKind
import com.algorist.zMyBatis.core.input.InputEvidence
import com.algorist.zMyBatis.core.input.InputKind
import com.algorist.zMyBatis.core.input.InputNullability
import com.algorist.zMyBatis.core.input.InputProvenance
import com.algorist.zMyBatis.core.input.InputRequiredness
import com.algorist.zMyBatis.core.input.InputRequirement
import com.algorist.zMyBatis.core.input.InputRequirementId
import com.algorist.zMyBatis.core.input.InputShape
import com.algorist.zMyBatis.core.input.InputUsageKind
import com.algorist.zMyBatis.core.input.JavaParameterTypeContract
import com.algorist.zMyBatis.core.input.ParameterContract
import com.algorist.zMyBatis.core.input.SourceEvidence
import com.algorist.zMyBatis.core.preparation.PreparationSource
import com.algorist.zMyBatis.core.preparation.XmlMapperPreparationSource
import com.algorist.zMyBatis.core.source.JavaAnnotationStatementCapture
import com.algorist.zMyBatis.core.source.JavaMethodParameterMetadata
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.core.source.SourceRevision
import com.algorist.zMyBatis.core.source.StatementId
import com.algorist.zMyBatis.core.source.StaticXmlInclude
import com.algorist.zMyBatis.core.source.XmlStatementId
import java.io.ByteArrayInputStream
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.util.Properties
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.apache.ibatis.parsing.GenericTokenParser
import org.apache.ibatis.parsing.PropertyParser
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource

/**
 * P2 caller-authority contract.
 *
 * Mapper method metadata owns caller parameters. XML/annotation syntax contributes usage/risk
 * evidence only; it never decides whether standard MyBatis dynamic SQL is semantically admitted.
 */
object MyBatisInvocationContractFactory {
    private const val XML_PARAMETER_OBJECT_ID = "xml-parameter-object"
    private const val CONTRACT_PROJECTION_FAILED = "invocation-contract-projection-failed"
    private const val INCLUDE_EXPANSION_UNSUPPORTED = "xml-preparation-projection-include-unsupported"
    private const val SPECIAL_ROW_BOUNDS = "org.apache.ibatis.session.RowBounds"
    private const val SPECIAL_RESULT_HANDLER = "org.apache.ibatis.session.ResultHandler"
    private const val GENERIC_ALIAS_RULE = "mybatis-param-name-resolver-generic"
    private const val COLLECTION_ALIAS_RULE = "mybatis-param-name-resolver-wrap-to-map-if-collection"
    private val JAVA_PRIMITIVE_TYPES = setOf(
        "boolean",
        "byte",
        "short",
        "int",
        "long",
        "float",
        "double",
        "char",
    )
    private val rawInterpolation = Regex("""\$\{([^}]*)}""")
    private val simpleRoot = Regex("[A-Za-z_][A-Za-z0-9_]*")

    fun build(source: PreparationSource): ParameterContract = when (source) {
        is PreparationSource.JavaAnnotation -> buildJava(source.capture)
        is XmlMapperPreparationSource -> buildXml(source)
    }

    private fun buildJava(capture: JavaAnnotationStatementCapture): ParameterContract {
        val statement = capture.sourceGraph.rootStatement
        val sourceRevisions = capture.sourceGraph.sourceSnapshots.associate { it.fileId to it.revision }
        val rootRevision = sourceRevisions.getValue(statement.id.sourceFileId)
        val statementSource = SourceEvidence(
            statement.id.sourceFileId,
            rootRevision,
            statement.sourceRange,
        )
        val rawUses = capture.sqlSegments.flatMap { segment ->
            runtimeRawUses(segment, statementSource)
        }
        return methodContract(
            statementId = statement.id,
            sourceRevisions = sourceRevisions,
            parameters = capture.parameters,
            parameterSource = statementSource,
            rawUses = rawUses,
        )
    }

    private fun buildXml(source: XmlMapperPreparationSource): ParameterContract {
        val statementId = source.sourceGraph.rootStatement.id as XmlStatementId
        val projection = when (
            val projected = XmlMapperPreparationProjection.project(
                source = source,
                statementId = statementId,
                effectiveDatabaseId = source.effectiveDatabaseId,
            )
        ) {
            is XmlMapperPreparationProjection.Result.Ready -> projected
            is XmlMapperPreparationProjection.Result.Failed ->
                return blocked(
                    statementId,
                    source.sourceRevisions,
                    projected.failure.code.ifBlank { CONTRACT_PROJECTION_FAILED },
                )
        }
        val scan = XmlInvocationUsageScanner.scan(projection)
        if (scan.expansionBudgetExceeded) {
            return blocked(
                statementId,
                source.sourceRevisions,
                INCLUDE_EXPANSION_UNSUPPORTED,
            )
        }
        val mapperMethod = source.mapperMethod
        if (mapperMethod != null) {
            return methodContract(
                statementId = statementId,
                sourceRevisions = source.sourceRevisions,
                parameters = mapperMethod.parameters,
                parameterSource = SourceEvidence(
                    mapperMethod.mapperSource.fileId,
                    mapperMethod.mapperSource.revision,
                    mapperMethod.methodSourceRange,
                ),
                rawUses = scan.rawUses,
            )
        }

        if (!scan.requiresCallerObject) {
            return ParameterContract(
                statementId = statementId,
                requirements = emptyList(),
                aliases = emptyList(),
                internalBindings = emptyList(),
                blockingProblems = emptyList(),
                sourceRevisions = source.sourceRevisions,
            )
        }

        val rootSnapshot = source.sourceGraph.sourceSnapshots.single {
            it.fileId == statementId.sourceFileId
        }
        val rootEvidence = SourceEvidence(
            rootSnapshot.fileId,
            rootSnapshot.revision,
            source.sourceGraph.rootStatement.sourceRange,
        )
        val provenance = InputProvenance(
            buildList {
                add(InputEvidence.XmlParameterObject(rootEvidence))
                addAll(scan.objectEvidence)
            },
        )
        val usages = buildSet {
            add(InputUsageKind.BOUND_PLACEHOLDER)
            if (scan.rawUses.isNotEmpty()) add(InputUsageKind.RAW_INTERPOLATION)
        }
        return ParameterContract(
            statementId = statementId,
            requirements = listOf(
                InputRequirement(
                    id = InputRequirementId(XML_PARAMETER_OBJECT_ID),
                    kind = InputKind.BOUND,
                    expectedType = ExpectedInputType(
                        shape = InputShape.OBJECT,
                        nullability = InputNullability.UNKNOWN,
                    ),
                    requiredness = InputRequiredness.REQUIRED,
                    provenance = provenance,
                    usageKinds = usages,
                ),
            ),
            aliases = emptyList(),
            internalBindings = emptyList(),
            blockingProblems = emptyList(),
            sourceRevisions = source.sourceRevisions,
        )
    }

    private fun methodContract(
        statementId: StatementId,
        sourceRevisions: Map<SourceFileId, SourceRevision>,
        parameters: List<JavaMethodParameterMetadata>,
        parameterSource: SourceEvidence,
        rawUses: List<RawUse>,
    ): ParameterContract {
        val active = parameters.filterNot(::isSpecialParameter)
        val requirementByParameter = linkedMapOf<Int, InputRequirementId>()
        val rawUsesByParameter = rawUsesByParameter(active, rawUses)

        val requirements = active.map { parameter ->
            val id = InputRequirementId("method-param:${parameter.index}")
            requirementByParameter[parameter.index] = id
            val rawEvidence = rawUsesByParameter[parameter.index].orEmpty()
            InputRequirement(
                id = id,
                kind = InputKind.BOUND,
                expectedType = mapperMethodExpectedType(parameter),
                requiredness = InputRequiredness.REQUIRED,
                provenance = InputProvenance(
                    buildList {
                        add(mapperParameterEvidence(parameter, parameterSource))
                        parameter.myBatisParamAlias?.let { alias ->
                            add(InputEvidence.ExplicitParamAlias(parameter.index, alias, parameterSource))
                        }
                        rawEvidence.forEach { use ->
                            add(
                                InputEvidence.Placeholder(
                                    InputKind.RAW_INTERPOLATION,
                                    use.expression,
                                    use.source,
                                ),
                            )
                        }
                    },
                ),
                usageKinds = buildSet {
                    add(InputUsageKind.BOUND_PLACEHOLDER)
                    if (rawEvidence.isNotEmpty()) add(InputUsageKind.RAW_INTERPOLATION)
                },
            )
        }

        return ParameterContract(
            statementId = statementId,
            requirements = requirements,
            aliases = methodAliases(active, requirementByParameter, parameterSource),
            internalBindings = emptyList(),
            blockingProblems = emptyList(),
            sourceRevisions = sourceRevisions,
        )
    }

    private fun mapperMethodExpectedType(
        parameter: JavaMethodParameterMetadata,
    ): ExpectedInputType {
        val expected = JavaParameterTypeContract.expectedType(parameter.typeIdentity, InputKind.BOUND)
        val rawType = parameter.typeIdentity.value.substringBefore('<').trim()
        return if (rawType in JAVA_PRIMITIVE_TYPES) {
            expected
        } else {
            expected.copy(nullability = InputNullability.NULLABLE)
        }
    }

    private fun methodAliases(
        parameters: List<JavaMethodParameterMetadata>,
        requirementByParameter: Map<Int, InputRequirementId>,
        source: SourceEvidence,
    ): List<InputAlias> {
        if (parameters.isEmpty()) return emptyList()
        val hasExplicitParam = parameters.any { it.myBatisParamAlias != null }

        if (parameters.size == 1 && !hasExplicitParam) {
            val parameter = parameters.single()
            val requirementId = requirementByParameter.getValue(parameter.index)
            val rawType = parameter.typeIdentity.value.substringBefore('<').trim()
            val aliases = linkedMapOf<String, InputAliasKind>()
            when {
                parameter.typeIdentity.value.trim().endsWith("[]") ->
                    aliases["array"] = InputAliasKind.ARRAY
                rawType == "java.util.List" -> {
                    aliases["collection"] = InputAliasKind.COLLECTION
                    aliases["list"] = InputAliasKind.LIST
                }
                rawType == "java.util.Collection" ->
                    aliases["collection"] = InputAliasKind.COLLECTION
            }
            if (aliases.isNotEmpty()) {
                parameter.sourceName?.let { aliases.putIfAbsent(it, InputAliasKind.SOURCE_PARAMETER_NAME) }
            }
            return aliases.map { (name, kind) ->
                InputAlias(
                    name = name,
                    requirementId = requirementId,
                    kind = kind,
                    provenance = aliasProvenance(parameter, source, name, kind),
                )
            }
        }

        val primaryNames = parameters.associateWith { parameter ->
            parameter.myBatisParamAlias ?: parameter.sourceName ?: parameter.index.toString()
        }
        val reservedPrimary = primaryNames.values.toSet()
        return buildList {
            parameters.forEachIndexed { ordinal, parameter ->
                val requirementId = requirementByParameter.getValue(parameter.index)
                val primary = primaryNames.getValue(parameter)
                add(
                    InputAlias(
                        name = primary,
                        requirementId = requirementId,
                        kind = if (parameter.myBatisParamAlias != null) {
                            InputAliasKind.EXPLICIT_PARAM
                        } else {
                            InputAliasKind.SOURCE_PARAMETER_NAME
                        },
                        provenance = aliasProvenance(
                            parameter,
                            source,
                            primary,
                            if (parameter.myBatisParamAlias != null) {
                                InputAliasKind.EXPLICIT_PARAM
                            } else {
                                InputAliasKind.SOURCE_PARAMETER_NAME
                            },
                        ),
                    ),
                )

                val generic = "param${ordinal + 1}"
                if (generic !in reservedPrimary) {
                    add(
                        InputAlias(
                            name = generic,
                            requirementId = requirementId,
                            kind = InputAliasKind.GENERIC_PARAM,
                            provenance = InputProvenance(
                                listOf(
                                    mapperParameterEvidence(parameter, source),
                                    InputEvidence.GeneratedAlias(
                                        parameterIndex = parameter.index,
                                        alias = generic,
                                        ruleId = GENERIC_ALIAS_RULE,
                                    ),
                                ),
                            ),
                        ),
                    )
                }
            }
        }
    }

    private fun aliasProvenance(
        parameter: JavaMethodParameterMetadata,
        source: SourceEvidence,
        alias: String,
        kind: InputAliasKind,
    ): InputProvenance = InputProvenance(
        buildList {
            add(mapperParameterEvidence(parameter, source))
            when (kind) {
                InputAliasKind.EXPLICIT_PARAM ->
                    add(InputEvidence.ExplicitParamAlias(parameter.index, alias, source))
                InputAliasKind.COLLECTION,
                InputAliasKind.LIST,
                InputAliasKind.ARRAY,
                -> add(
                    InputEvidence.GeneratedAlias(
                        parameter.index,
                        alias,
                        COLLECTION_ALIAS_RULE,
                    ),
                )
                else -> Unit
            }
        },
    )

    private fun mapperParameterEvidence(
        parameter: JavaMethodParameterMetadata,
        source: SourceEvidence,
    ): InputEvidence.MapperMethodParameter = InputEvidence.MapperMethodParameter(
        index = parameter.index,
        sourceName = parameter.sourceName,
        typeIdentity = parameter.typeIdentity,
        source = source,
    )

    private fun rawUsesByParameter(
        parameters: List<JavaMethodParameterMetadata>,
        rawUses: List<RawUse>,
    ): Map<Int, List<RawUse>> {
        if (rawUses.isEmpty() || parameters.isEmpty()) return emptyMap()
        if (parameters.size == 1) return mapOf(parameters.single().index to rawUses)

        val aliases = buildMap {
            parameters.forEachIndexed { ordinal, parameter ->
                parameter.myBatisParamAlias?.let { put(it, parameter.index) }
                parameter.sourceName?.let { putIfAbsent(it, parameter.index) }
                putIfAbsent("param${ordinal + 1}", parameter.index)
            }
        }
        val result = linkedMapOf<Int, MutableList<RawUse>>()
        for (use in rawUses) {
            // A raw expression can read several caller roots, e.g.
            // prefix + suffix: every referenced alias root is a raw
            // requirement, not only the first. An unrecognized free root
            // fans out to all parameters (fail-closed).
            val indexes = rawExpressionRoots(use.expression, aliases, use.internalNames)
                ?: parameters.map { it.index }.toSet()
            indexes.forEach { index ->
                result.getOrPut(index) { mutableListOf() } += use
            }
        }
        return result.mapValues { (_, uses) -> uses.toList() }
    }


    private val ognlKeywords = setOf(
        "true", "false", "null", "new", "instanceof", "in", "not", "and", "or",
        "eq", "neq", "lt", "gt", "lte", "gte", "div", "mod", "band", "bor",
        "bxor", "shl", "shr", "ushr",
    )

    /**
     * Alias roots referenced as free identifiers by a raw OGNL expression,
     * mapped through [aliases]. Member names after a dot and string literal
     * contents are not roots. Returns null when the expression references a
     * free identifier that is not a known alias (or no alias at all), so the
     * caller must fan out to every parameter instead of guessing.
     */
    internal fun <T> rawExpressionRoots(
        expression: String,
        aliases: Map<String, T>,
        internalNames: Set<String> = emptySet(),
    ): Set<T>? {
        val roots = linkedSetOf<T>()
        var index = 0
        var previousSignificant: Char? = null
        while (index < expression.length) {
            val char = expression[index]
            when {
                char.isWhitespace() -> index++
                char == '\'' || char == '"' -> {
                    index++
                    while (index < expression.length && expression[index] != char) {
                        if (expression[index] == '\\') index++
                        index++
                    }
                    index++
                    previousSignificant = char
                }
                char == '[' && previousSignificant !in setOf('a', ')', ']', '\'', '"') -> {
                    // Indexed root access such as ['suffix'] reads the caller
                    // root named by the string literal; member indexing such
                    // as prefix['suffix'] is handled by the string skip above.
                    var cursor = index + 1
                    while (cursor < expression.length && expression[cursor].isWhitespace()) cursor++
                    var openParens = 0
                    while (expression.getOrNull(cursor) == '(') {
                        openParens++
                        cursor++
                        while (cursor < expression.length && expression[cursor].isWhitespace()) cursor++
                    }
                    val quote = expression.getOrNull(cursor)
                    if (quote != '\'' && quote != '"') {
                        previousSignificant = char
                        index++
                    } else {
                        cursor++
                        val nameStart = cursor
                        while (cursor < expression.length && expression[cursor] != quote) {
                            if (expression[cursor] == '\\') cursor++
                            cursor++
                        }
                        if (cursor >= expression.length) return null
                        val name = expression.substring(nameStart, cursor)
                        cursor++
                        while (cursor < expression.length && expression[cursor].isWhitespace()) cursor++
                        repeat(openParens) {
                            if (expression.getOrNull(cursor) != ')') return null
                            cursor++
                            while (cursor < expression.length && expression[cursor].isWhitespace()) cursor++
                        }
                        if (expression.getOrNull(cursor) != ']') return null
                        if (name in internalNames) return null
                        roots += aliases[name] ?: return null
                        index = cursor + 1
                        previousSignificant = ']'
                    }
                }
                char.isLetter() || char == '_' || char == '$' -> {
                    val start = index
                    while (index < expression.length &&
                        (expression[index].isLetterOrDigit() || expression[index] == '_' || expression[index] == '$')
                    ) {
                        index++
                    }
                    val name = expression.substring(start, index)
                    when {
                        previousSignificant == '.' -> Unit // member/method name, not a root
                        previousSignificant == '#' || previousSignificant == '@' -> return null
                        name in ognlKeywords -> Unit
                        name in internalNames -> return null
                        else -> roots += aliases[name] ?: return null
                    }
                    previousSignificant = if (name in ognlKeywords) 'k' else 'a'
                }
                else -> {
                    previousSignificant = char
                    index++
                }
            }
        }
        return roots.takeIf { it.isNotEmpty() }
    }

    private fun runtimeRawUses(
        text: String,
        source: SourceEvidence,
    ): List<RawUse> = rawInterpolation.findAll(text)
        .mapNotNull { match ->
            val expression = match.groupValues[1].trim()
            expression.takeIf(String::isNotEmpty)?.let { RawUse(it, source) }
        }
        .toList()

    private fun isSpecialParameter(parameter: JavaMethodParameterMetadata): Boolean =
        parameter.typeIdentity.value.substringBefore('<').trim() in
            setOf(SPECIAL_ROW_BOUNDS, SPECIAL_RESULT_HANDLER)

    private fun blocked(
        statementId: StatementId,
        sourceRevisions: Map<SourceFileId, SourceRevision>,
        code: String,
    ): ParameterContract = ParameterContract(
        statementId = statementId,
        requirements = emptyList(),
        aliases = emptyList(),
        internalBindings = emptyList(),
        blockingProblems = listOf(
            InputContractProblem(
                kind = InputContractProblemKind.UNSUPPORTED,
                code = code,
                requirementId = null,
                provenance = null,
            ),
        ),
        sourceRevisions = sourceRevisions,
    )

    internal data class RawUse(
        val expression: String,
        val source: SourceEvidence,
        // Local bind/foreach names in scope at the use site. A referenced
        // name that is locally bound may shadow a mapper alias and carry
        // caller dependencies the expression text alone cannot prove, so
        // attribution must fan out instead of trusting the alias map.
        val internalNames: Set<String> = emptySet(),
    )

    internal object XmlInvocationUsageScanner {
        private const val MAX_EXPANDED_INCLUDE_OCCURRENCES = 8_192
        private const val MAX_INCLUDE_DEPTH = 256
        private const val MAX_CONSTANT_BIND_VALUE_LENGTH = 256
        private const val MAX_CONSTANT_BIND_STATES = 32
        private const val MAX_BRANCH_STATE_COPY_WORK = 1_000_000L
        private val bindLiteral = Regex(
            """null|true|false|[-+]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?[lLfFdD]?|'(?:\\.|[^'\\])*'|"(?:\\.|[^"\\])*"""",
        )
        private val decimalIntegerLiteral = Regex("""0|[-+]?[1-9]\d*[lL]?""")

        data class Result(
            val requiresCallerObject: Boolean,
            val rawUses: List<RawUse>,
            val objectEvidence: List<InputEvidence>,
            val expansionBudgetExceeded: Boolean = false,
        )

        fun scan(projection: XmlMapperPreparationProjection.Result.Ready): Result {
            val documents = projection.documents.map(::parseDocument)
            val fragments = buildMap {
                documents.forEach { document ->
                    directChildren(document.document.documentElement)
                        .filter { it.tagName == "sql" }
                        .forEach { fragment ->
                            val id = fragment.getAttribute("id").trim()
                            if (id.isNotEmpty()) {
                                put("${document.namespace}.$id", FragmentRef(document, fragment))
                            }
                        }
                }
            }
            val rootDocument = documents.single { it.projected.rootStatementDocument }
            val rootStatement = directChildren(rootDocument.document.documentElement)
                .single { it.tagName in setOf("select", "insert", "update", "delete") }
            // A literal bind value is data, not SQL text. Defer its bound-token
            // evidence and include it only if an unresolved raw opener remains after
            // load-time include property substitution.
            val scan = ScanState()
            inspectNode(
                node = rootStatement,
                rootNamespace = rootDocument.namespace,
                selectorProperties = emptyMap(),
                variables = emptyMap(),
                branchStates = mutableListOf(BranchState(linkedSetOf(), linkedMapOf())),
                fragments = fragments,
                fragmentStack = linkedSetOf(),
                source = rootDocument.sourceEvidence(),
                scan = scan,
            )
            if (scan.hasUnresolvedRawOpener && scan.literalBindBoundEvidence.isNotEmpty()) {
                scan.requiresCallerObject = true
                scan.literalBindBoundEvidence.forEach { evidence ->
                    if (evidence !in scan.objectEvidence) scan.objectEvidence += evidence
                }
            }
            return Result(
                requiresCallerObject = scan.requiresCallerObject,
                rawUses = scan.rawUses.toList(),
                objectEvidence = scan.objectEvidence.toList(),
                expansionBudgetExceeded = scan.expansionBudgetExceeded,
            )
        }

        private fun inspectNode(
            node: Node,
            rootNamespace: String,
            selectorProperties: Map<String, String>,
            variables: Map<String, String>,
            branchStates: MutableList<BranchState>,
            fragments: Map<String, FragmentRef>,
            fragmentStack: MutableSet<String>,
            source: SourceEvidence,
            scan: ScanState,
            includeDepth: Int = 0,
        ) {
            if (scan.expansionBudgetExceeded) return
            when (node) {
                is Element -> {
                    if (node.tagName == "property") return
                    if (node.tagName == "include") {
                        if (
                            includeDepth >= MAX_INCLUDE_DEPTH ||
                            ++scan.expandedIncludeOccurrences > MAX_EXPANDED_INCLUDE_OCCURRENCES
                        ) {
                            scan.expansionBudgetExceeded = true
                            return
                        }
                        val refid = StaticXmlInclude.resolveRefid(
                            node.getAttribute("refid"),
                            selectorProperties,
                        )
                        if (refid == null) {
                            scan.hasUnresolvedRawOpener = true
                            return
                        }
                        val canonical = StaticXmlInclude.qualify(rootNamespace, refid)
                        val fragment = fragments[canonical]
                        if (fragment == null) {
                            scan.hasUnresolvedRawOpener = true
                            return
                        }
                        val declarations = directChildren(node).filter { it.tagName == "property" }
                        val childSelectors = StaticXmlInclude.childProperties(
                            selectorProperties,
                            declarations.map { it.getAttribute("name") to it.getAttribute("value") },
                        )
                        if (childSelectors == null || !fragmentStack.add(canonical)) {
                            scan.hasUnresolvedRawOpener = true
                            return
                        }

                        val childVariables = LinkedHashMap(variables)
                        declarations.forEach { property ->
                            // Stock PropertyParser preserves exact property names, including whitespace.
                            val name = property.getAttribute("name")
                            val value = substitute(property.getAttribute("value"), variables)
                            if (name.isNotEmpty()) childVariables[name] = value
                        }
                        val fragmentSource = fragment.document.sourceEvidence()
                        fragment.element.childNodes.forEachNode { child ->
                            inspectNode(
                                child,
                                rootNamespace,
                                childSelectors,
                                childVariables,
                                branchStates,
                                fragments,
                                fragmentStack,
                                fragmentSource,
                                scan,
                                includeDepth + 1,
                            )
                        }
                        fragmentStack.remove(canonical)
                        return
                    }

                    if (node.tagName == "choose") {
                        inspectElementAttributes(node, variables, branchStates, scan, source)
                        val branchOutcomes = mutableListOf<BranchState>()
                        var hasOtherwise = false
                        node.childNodes.forEachNode { child ->
                            if (child is Element && (child.tagName == "when" || child.tagName == "otherwise")) {
                                if (child.tagName == "otherwise") hasOtherwise = true
                                val childBranchStates = copyBranchStates(branchStates, scan)
                                if (child.tagName == "when") {
                                    child.getAttribute("test").trim()
                                        .takeIf(String::isNotEmpty)
                                        ?.let { expression ->
                                            scan.requiresCallerObject = true
                                            scan.objectEvidence += InputEvidence.OgnlExpression(
                                                expression = expression,
                                                source = source,
                                            )
                                        }
                                }
                                inspectElementAttributes(child, variables, childBranchStates, scan, source)
                                child.childNodes.forEachNode { grandChild ->
                                    inspectNode(
                                        grandChild,
                                        rootNamespace,
                                        selectorProperties,
                                        variables,
                                        childBranchStates,
                                        fragments,
                                        fragmentStack,
                                        source,
                                        scan,
                                        includeDepth,
                                    )
                                }
                                branchOutcomes += childBranchStates
                                if (branchOutcomes.size > MAX_CONSTANT_BIND_STATES) {
                                    // Compact incrementally so identical or
                                    // widened outcomes are not all retained
                                    // until the end of the choose.
                                    replaceBranchStates(
                                        branchOutcomes,
                                        branchOutcomes.toList(),
                                        scan,
                                    )
                                }
                            } else {
                                inspectNode(
                                    child,
                                    rootNamespace,
                                    selectorProperties,
                                    variables,
                                    branchStates,
                                    fragments,
                                    fragmentStack,
                                    source,
                                    scan,
                                    includeDepth,
                                )
                            }
                        }
                        if (branchOutcomes.isNotEmpty()) {
                            val combined = mutableListOf<BranchState>()
                            if (!hasOtherwise) combined.addAll(branchStates)
                            combined.addAll(branchOutcomes)
                            replaceBranchStates(branchStates, combined, scan)
                        }
                        return
                    }

                    val foreachScopedNames = mutableListOf<String>()
                    var bindNameToAdd: String? = null
                    var bindConstantValue: ConstantBindValue? = null
                    when (node.tagName) {
                        "if", "when" -> node.getAttribute("test").trim()
                            .takeIf(String::isNotEmpty)
                            ?.let { expression ->
                                scan.requiresCallerObject = true
                                scan.objectEvidence += InputEvidence.OgnlExpression(
                                    expression = expression,
                                    source = source,
                                )
                            }
                        "foreach" -> {
                            node.getAttribute("item").trim()
                                .takeIf(String::isNotEmpty)
                                ?.let(foreachScopedNames::add)
                            node.getAttribute("index").trim()
                                .takeIf(String::isNotEmpty)
                                ?.let(foreachScopedNames::add)
                            node.getAttribute("collection").trim()
                                .takeIf(String::isNotEmpty)
                                ?.let { expression ->
                                    scan.requiresCallerObject = true
                                    scan.objectEvidence += InputEvidence.ForeachCollection(
                                        expression = expression,
                                        source = source,
                                    )
                                }
                        }
                        "bind" -> {
                            // Stock MyBatis BindHandler preserves exact bind names, including whitespace.
                            bindNameToAdd = substitute(node.getAttribute("name"), variables)
                                .takeIf(String::isNotEmpty)
                            if (bindNameToAdd != null) {
                                branchStates.forEach { it.boundInternalNames.add(bindNameToAdd); it.possiblyBoundInternalNames.add(bindNameToAdd) }
                            }
                            val effectiveValue = substitute(node.getAttribute("value"), variables).trim()
                            bindConstantValue = evaluatedConstantBindValue(effectiveValue)
                            effectiveValue
                                .takeIf(String::isNotEmpty)
                                ?.takeUnless(::isSelfContainedBindLiteral)
                                ?.let { expression ->
                                    scan.requiresCallerObject = true
                                    scan.objectEvidence += InputEvidence.OgnlExpression(
                                        expression = expression,
                                        source = source,
                                    )
                                }
                        }
                    }

                    inspectElementAttributes(node, variables, branchStates, scan, source)
                    if (bindNameToAdd != null) {
                        branchStates.forEach { state ->
                            if (bindConstantValue != null) {
                                state.constantBinds[bindNameToAdd] = bindConstantValue
                            } else {
                                state.constantBinds.remove(bindNameToAdd)
                            }
                        }
                        replaceBranchStates(branchStates, branchStates, scan)
                    }

                    val isConditionalBranch = node.tagName == "if" || node.tagName == "when" || node.tagName == "otherwise"
                    val isForeach = node.tagName == "foreach"
                    val childBranchStates = when {
                        isConditionalBranch -> copyBranchStates(branchStates, scan)
                        isForeach -> copyBranchStates(branchStates, scan).apply {
                            forEach { state ->
                                state.boundInternalNames.addAll(foreachScopedNames); state.possiblyBoundInternalNames.addAll(foreachScopedNames)
                                foreachScopedNames.forEach(state.constantBinds::remove)
                            }
                        }
                        else -> branchStates
                    }
                    node.childNodes.forEachNode { child ->
                        inspectNode(
                            child,
                            rootNamespace,
                            selectorProperties,
                            variables,
                            childBranchStates,
                            fragments,
                            fragmentStack,
                            source,
                            scan,
                            includeDepth,
                        )
                    }
                    if (isConditionalBranch) {
                        replaceBranchStates(branchStates, branchStates + childBranchStates, scan)
                    }
                    // Foreach iterations run in a copied binding context in stock
                    // MyBatis: binds declared in the body (and the item/index names)
                    // do not replace outer binds after the loop. Evidence collected
                    // inside the body is already recorded in the scan, so the child
                    // branch states are discarded and the incoming states preserved.
                }
                else -> if (node.nodeType == Node.TEXT_NODE || node.nodeType == Node.CDATA_SECTION_NODE) {
                    inspectText(node.nodeValue.orEmpty(), variables, branchStates, scan, source)
                }
            }
        }

        private fun inspectElementAttributes(
            element: Element,
            variables: Map<String, String>,
            branchStates: List<BranchState>,
            scan: ScanState,
            source: SourceEvidence,
        ) {
            val attributes = element.attributes
            for (index in 0 until attributes.length) {
                val attribute = attributes.item(index)
                val value = attribute.nodeValue.orEmpty()
                val isBindValue = element.tagName == "bind" && attribute.nodeName == "value"
                val effectiveBindValue = if (isBindValue) substitute(value, variables).trim() else null
                val literalBindValue = effectiveBindValue != null && isSelfContainedBindLiteral(effectiveBindValue)
                val decodedBindLiteral = if (literalBindValue) {
                    decodedSelfContainedBindLiteral(effectiveBindValue!!)
                } else {
                    null
                }
                inspectText(
                    text = value,
                    variables = variables,
                    branchStates = branchStates,
                    scan = scan,
                    source = source,
                    deferredLiteralBindBound = literalBindValue,
                    isBindValue = isBindValue,
                    boundScanOverride = decodedBindLiteral,
                )
            }
        }

        private fun inspectText(
            text: String,
            variables: Map<String, String>,
            branchStates: List<BranchState>,
            scan: ScanState,
            source: SourceEvidence,
            deferredLiteralBindBound: Boolean = false,
            isBindValue: Boolean = false,
            boundScanOverride: String? = null,
        ) {
            val effectiveText = substitute(text, variables)
            val expanded = if (isBindValue) {
                ExpandedSqlVariants(
                    variants = listOf(
                        ExpandedSqlVariant(
                            boundScanOverride ?: effectiveText,
                            intersectedBoundInternalNames(branchStates),
                        ),
                    ),
                    widenedSentinel = null,
                    emptyCapableSentinel = false,
                )
            } else if (StaticXmlInclude.hasProperty(effectiveText)) {
                expandConstantBindInterpolations(effectiveText, branchStates, scan, source)
            } else {
                ExpandedSqlVariants(
                    variants = listOf(
                        ExpandedSqlVariant(
                            effectiveText,
                            intersectedBoundInternalNames(branchStates),
                        ),
                    ),
                    widenedSentinel = null,
                    emptyCapableSentinel = false,
                )
            }
            // Use stock MyBatis token boundaries on load-time substituted + constant-expanded SQL
            // (or decoded OGNL literal), including escaped openers/closers.
            val evidenceToAdd = if (expanded.variants.size == 1) {
                val variant = expanded.variants.single()
                collectBoundEvidence(
                    variant.sqlText,
                    variant.boundInternalNames,
                    source,
                    scan,
                    expanded.widenedSentinel,
                    expanded.emptyCapableSentinel,
                )
            } else {
                val maxCounts = linkedMapOf<InputEvidence.Placeholder, Int>()
                expanded.variants.forEach { variant ->
                    val counts = linkedMapOf<InputEvidence.Placeholder, Int>()
                    collectBoundEvidence(
                        variant.sqlText,
                        variant.boundInternalNames,
                        source,
                        scan,
                        expanded.widenedSentinel,
                        expanded.emptyCapableSentinel,
                    ).forEach { evidence ->
                        counts[evidence] = (counts[evidence] ?: 0) + 1
                    }
                    counts.forEach { (evidence, count) ->
                        val prev = maxCounts[evidence] ?: 0
                        if (count > prev) maxCounts[evidence] = count
                    }
                }
                buildList {
                    maxCounts.forEach { (evidence, count) ->
                        repeat(count) { add(evidence) }
                    }
                }
            }
            evidenceToAdd.forEach { evidence ->
                if (deferredLiteralBindBound) {
                    scan.literalBindBoundEvidence += evidence
                } else {
                    scan.requiresCallerObject = true
                    scan.objectEvidence += evidence
                }
            }
        }

        private fun expandConstantBindInterpolations(
            effectiveText: String,
            branchStates: List<BranchState>,
            scan: ScanState,
            source: SourceEvidence,
        ): ExpandedSqlVariants {
            // Fail closed on unclosed '${' openers or escaped '\${' left after PropertyParser.
            val stripped = GenericTokenParser("$" + "{", "}") { "" }.parse(effectiveText)
            if (StaticXmlInclude.hasProperty(stripped)) {
                scan.hasUnresolvedRawOpener = true
            }
            val tokenExpressions = mutableListOf<String>()
            GenericTokenParser("$" + "{", "}") { content ->
                tokenExpressions += content.trim()
                ""
            }.parse(effectiveText)

            val referencedKeys = tokenExpressions.filterTo(linkedSetOf(), simpleRoot::matches)
            val projectedStates = branchStates
                .map { state ->
                    ProjectedBranchState(
                        boundInternalNames = state.boundInternalNames,
                        constantBinds = buildMap {
                            referencedKeys.forEach { key ->
                                state.constantBinds[key]?.let { put(key, it) }
                            }
                        },
                    )
                }
                .distinct()

            // Record each non-constant ${...} token at most once regardless of branch count.
            tokenExpressions.forEach { expression ->
                val key = expression.takeIf(simpleRoot::matches)
                val isAlwaysConstant =
                    key != null && projectedStates.all { state ->
                        state.constantBinds[key]?.isAlwaysConstant == true
                    }
                if (!isAlwaysConstant) {
                    scan.hasUnresolvedRawOpener = true
                    if (expression.isNotEmpty()) {
                        scan.requiresCallerObject = true
                        scan.rawUses += RawUse(expression, source, branchStates.flatMapTo(linkedSetOf()) { it.possiblyBoundInternalNames + it.boundInternalNames })
                        scan.objectEvidence += InputEvidence.Placeholder(
                            kind = InputKind.RAW_INTERPOLATION,
                            expression = expression,
                            source = source,
                        )
                    }
                }
            }

            if (
                projectedStates.any { state ->
                    state.constantBinds.values.any {
                        it === ConstantBindValue.WidenedComplexConstant ||
                            it === ConstantBindValue.WidenedOptionalComplex
                    }
                }
            ) {
                scan.expansionBudgetExceeded = true
            }

            val usesEmptyCapableSentinel = projectedStates.any { state ->
                state.constantBinds.values.any {
                    it === ConstantBindValue.EmptyOrSafePlaceholderFree ||
                        it === ConstantBindValue.WidenedOptionalPlaceholderFree
                }
            }
            val usesWidenedSentinel = usesEmptyCapableSentinel || projectedStates.any { state ->
                state.constantBinds.values.any { it === ConstantBindValue.SafePlaceholderFree }
            }
            val widenedSentinel = if (usesWidenedSentinel) {
                var sentinel = "\u0000"
                while (
                    sentinel in effectiveText ||
                    projectedStates.any { state ->
                        state.constantBinds.values.any { it is ConstantBindValue.Exact && sentinel in it.value }
                    }
                ) {
                    sentinel += "\u0000"
                }
                sentinel
            } else {
                null
            }

            // Expand correlated branch environments in a single pass matching stock TextSqlNode.
            val variants = projectedStates.map { state ->
                val sqlText = GenericTokenParser("$" + "{", "}") { content ->
                    val expression = content.trim()
                    val constant = expression.takeIf(simpleRoot::matches)?.let(state.constantBinds::get)
                    when (constant) {
                        is ConstantBindValue.Exact -> constant.value
                        ConstantBindValue.SafePlaceholderFree,
                        ConstantBindValue.EmptyOrSafePlaceholderFree,
                        ConstantBindValue.WidenedOptionalPlaceholderFree,
                        -> widenedSentinel!!
                        ConstantBindValue.WidenedComplexConstant,
                        ConstantBindValue.WidenedOptionalComplex,
                        null,
                        -> " "
                    }
                }.parse(effectiveText)
                ExpandedSqlVariant(sqlText, state.boundInternalNames)
            }
            return ExpandedSqlVariants(variants, widenedSentinel, usesEmptyCapableSentinel)
        }

        private fun collectBoundEvidence(
            sqlText: String,
            boundInternalNames: Set<String>,
            source: SourceEvidence,
            scan: ScanState,
            widenedSentinel: String?,
            emptyCapableSentinel: Boolean,
        ): List<InputEvidence.Placeholder> {
            if (emptyCapableSentinel && widenedSentinel != null && hasSplitBoundOpener(sqlText, widenedSentinel)) {
                scan.expansionBudgetExceeded = true
                return emptyList()
            }
            val collected = mutableListOf<InputEvidence.Placeholder>()
            GenericTokenParser("#{", "}") { content ->
                if (widenedSentinel != null && widenedSentinel in content) {
                    // A widened or non-exact constant entered a #{...} placeholder name;
                    // fail closed instead of dropping selectable bound fields.
                    scan.expansionBudgetExceeded = true
                    return@GenericTokenParser ""
                }
                val expression = content.substringBefore(',').trim()
                val root = expression.substringBefore('.').substringBefore('[').trim()
                if (expression.isNotEmpty() && root !in boundInternalNames) {
                    collected += InputEvidence.Placeholder(
                        kind = InputKind.BOUND,
                        expression = expression,
                        source = source,
                    )
                }
                ""
            }.parse(sqlText)
            return collected
        }

        private fun hasSplitBoundOpener(
            sqlText: String,
            sentinel: String,
        ): Boolean {
            var index = sqlText.indexOf('#')
            while (index >= 0) {
                var pos = index + 1
                var sawSentinel = false
                while (sqlText.startsWith(sentinel, pos)) {
                    sawSentinel = true
                    pos += sentinel.length
                }
                if (sawSentinel && pos < sqlText.length && sqlText[pos] == '{') {
                    return true
                }
                index = sqlText.indexOf('#', index + 1)
            }
            return false
        }

        private fun intersectedBoundInternalNames(
            branchStates: List<BranchState>,
        ): Set<String> {
            if (branchStates.size == 1) return branchStates.single().boundInternalNames
            val result = LinkedHashSet(branchStates.first().boundInternalNames)
            for (idx in 1 until branchStates.size) {
                result.retainAll(branchStates[idx].boundInternalNames)
            }
            return result
        }

        private fun copyBranchStates(
            states: List<BranchState>,
            scan: ScanState,
        ): MutableList<BranchState> {
            val work = states.sumOf { state ->
                (state.boundInternalNames.size +
                    state.possiblyBoundInternalNames.size +
                    state.constantBinds.size).toLong()
            }
            scan.branchStateCopyWork += work
            if (scan.branchStateCopyWork > MAX_BRANCH_STATE_COPY_WORK) {
                // Fail closed typed instead of exhausting the IDE heap on
                // adversarial branch/bind combinations.
                scan.expansionBudgetExceeded = true
                return mutableListOf(BranchState(linkedSetOf(), linkedMapOf()))
            }
            return states.mapTo(mutableListOf()) { state ->
                BranchState(
                    boundInternalNames = LinkedHashSet(state.boundInternalNames),
                    constantBinds = LinkedHashMap(state.constantBinds),
                    possiblyBoundInternalNames = LinkedHashSet(state.possiblyBoundInternalNames),
                )
            }
        }

        private fun replaceBranchStates(
            target: MutableList<BranchState>,
            candidates: List<BranchState>,
            scan: ScanState,
        ) {
            if (candidates.size <= 1) {
                // A single state needs no deduplication or widening; copying
                // it after every unconditional bind is quadratic work.
                if (target !== candidates) {
                    target.clear()
                    target.addAll(candidates)
                }
                return
            }
            val deduped = candidates.distinct()
            val compacted = if (deduped.size <= MAX_CONSTANT_BIND_STATES) {
                copyBranchStates(deduped, scan)
            } else {
                val widenedBound = LinkedHashSet(deduped.first().boundInternalNames)
                for (idx in 1 until deduped.size) {
                    widenedBound.retainAll(deduped[idx].boundInternalNames)
                }
                val widenedConstants = linkedMapOf<String, ConstantBindValue>()
                val allKeys = deduped.flatMapTo(linkedSetOf()) { it.constantBinds.keys }
                for (key in allKeys) {
                    val values = deduped.map { it.constantBinds[key] }
                    val nonNull = values.filterNotNull()
                    if (nonNull.isEmpty()) continue
                    val alwaysConstant =
                        nonNull.size == values.size && nonNull.all { it.isAlwaysConstant }
                    widenedConstants[key] = if (alwaysConstant) {
                        val firstValue = nonNull.first()
                        when {
                            nonNull.all { it == firstValue } -> firstValue
                            nonNull.all { it.isSafeNonEmpty() } -> ConstantBindValue.SafePlaceholderFree
                            nonNull.all { it.isPlaceholderCharFree() } ->
                                ConstantBindValue.EmptyOrSafePlaceholderFree
                            else -> ConstantBindValue.WidenedComplexConstant
                        }
                    } else {
                        if (nonNull.all { it.isPlaceholderCharFree() }) {
                            ConstantBindValue.WidenedOptionalPlaceholderFree
                        } else {
                            ConstantBindValue.WidenedOptionalComplex
                        }
                    }
                }
                mutableListOf(
                    BranchState(
                        widenedBound,
                        widenedConstants,
                        deduped.flatMapTo(linkedSetOf()) {
                            it.possiblyBoundInternalNames + it.boundInternalNames
                        },
                    ),
                )
            }
            target.clear()
            target.addAll(compacted)
        }

        private fun evaluatedConstantBindValue(expression: String): ConstantBindValue? = when {
            expression == "null" -> ConstantBindValue.Exact("")
            expression == "true" || expression == "false" -> ConstantBindValue.Exact(expression)
            decimalIntegerLiteral.matches(expression) ->
                ConstantBindValue.Exact(expression.trimEnd('l', 'L').removePrefix("+"))
            expression.length >= 2 && (expression.first() == '\'' || expression.first() == '"') ->
                decodedSelfContainedBindLiteral(expression)?.let { value ->
                    val exact = ConstantBindValue.Exact(value)
                    when {
                        value.length <= MAX_CONSTANT_BIND_VALUE_LENGTH -> exact
                        exact.isSafeNonEmpty() -> ConstantBindValue.SafePlaceholderFree
                        else -> ConstantBindValue.WidenedComplexConstant
                    }
                }
            isSelfContainedBindLiteral(expression) -> ConstantBindValue.SafePlaceholderFree
            else -> null
        }

        private fun isSelfContainedBindLiteral(expression: String): Boolean =
            bindLiteral.matches(expression)

        private fun decodedSelfContainedBindLiteral(expression: String): String? {
            if (!isSelfContainedBindLiteral(expression)) return null
            if (expression.length < 2) return expression
            val quote = expression.first()
            if (quote != '\'' && quote != '"') return expression
            val body = expression.substring(1, expression.length - 1)
            if ('\\' !in body) return body
            val out = StringBuilder(body.length)
            var index = 0
            while (index < body.length) {
                val ch = body[index]
                if (ch != '\\') {
                    out.append(ch)
                    index++
                    continue
                }
                if (index + 1 >= body.length) return null
                when (val esc = body[index + 1]) {
                    'b' -> {
                        out.append('\b')
                        index += 2
                    }
                    't' -> {
                        out.append('\t')
                        index += 2
                    }
                    'n' -> {
                        out.append('\n')
                        index += 2
                    }
                    'f' -> {
                        out.append('\u000C')
                        index += 2
                    }
                    'r' -> {
                        out.append('\r')
                        index += 2
                    }
                    '"' -> {
                        out.append('"')
                        index += 2
                    }
                    '\'' -> {
                        out.append('\'')
                        index += 2
                    }
                    '\\' -> {
                        out.append('\\')
                        index += 2
                    }
                    'u' -> {
                        var hexStart = index + 2
                        while (hexStart < body.length && body[hexStart] == 'u') hexStart++
                        if (hexStart + 4 > body.length) return null
                        val code = body.substring(hexStart, hexStart + 4).toIntOrNull(16) ?: return null
                        out.append(code.toChar())
                        index = hexStart + 4
                    }
                    in '0'..'7' -> {
                        val maxDigits = if (esc <= '3') 3 else 2
                        var end = index + 2
                        while (end < body.length && end - (index + 1) < maxDigits && body[end] in '0'..'7') {
                            end++
                        }
                        val code = body.substring(index + 1, end).toInt(8)
                        out.append(code.toChar())
                        index = end
                    }
                    else -> return null
                }
            }
            return out.toString()
        }

        private fun parseDocument(
            projected: XmlMapperPreparationProjection.ProjectedDocument,
        ): ParsedDocument {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                isValidating = false
                isXIncludeAware = false
                // Match stock MyBatis XPathParser: comments are removed before text scanning.
                isIgnoringComments = true
                isExpandEntityReferences = false
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
                setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
                setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
            }
            val builder = factory.newDocumentBuilder().apply {
                setEntityResolver { _, _ -> InputSource(StringReader("")) }
            }
            val document = ByteArrayInputStream(
                projected.content.toByteArray(StandardCharsets.UTF_8),
            ).use(builder::parse)
            val namespace = document.documentElement.getAttribute("namespace").trim()
            return ParsedDocument(projected, namespace, document)
        }

        private fun substitute(
            value: String,
            variables: Map<String, String>,
        ): String {
            if (!StaticXmlInclude.hasProperty(value)) return value
            val properties = if (variables.isEmpty()) null else Properties().apply { putAll(variables) }
            return PropertyParser.parse(value, properties)
        }

        private fun directChildren(parent: Element): List<Element> = buildList {
            val nodes = parent.childNodes
            for (index in 0 until nodes.length) {
                val child = nodes.item(index)
                if (child is Element) add(child)
            }
        }

        private fun org.w3c.dom.NodeList.forEachNode(block: (Node) -> Unit) {
            for (index in 0 until length) block(item(index))
        }

        private data class ParsedDocument(
            val projected: XmlMapperPreparationProjection.ProjectedDocument,
            val namespace: String,
            val document: Document,
        ) {
            fun sourceEvidence(): SourceEvidence = SourceEvidence(
                projected.sourceFileId,
                projected.sourceRevision,
                null,
            )
        }

        private data class FragmentRef(
            val document: ParsedDocument,
            val element: Element,
        )

        private data class BranchState(
            val boundInternalNames: MutableSet<String>,
            val constantBinds: MutableMap<String, ConstantBindValue>,
            // Names bound in at least one branch reaching this state. Unlike
            // boundInternalNames (definitely bound, intersected on widening),
            // this union is preserved across compaction so raw attribution
            // still fans out when an alias may be shadowed in some branch.
            val possiblyBoundInternalNames: MutableSet<String> = linkedSetOf(),
        )

        private data class ProjectedBranchState(
            val boundInternalNames: Set<String>,
            val constantBinds: Map<String, ConstantBindValue>,
        )

        private data class ExpandedSqlVariant(
            val sqlText: String,
            val boundInternalNames: Set<String>,
        )

        private data class ExpandedSqlVariants(
            val variants: List<ExpandedSqlVariant>,
            val widenedSentinel: String?,
            val emptyCapableSentinel: Boolean,
        )

        private sealed interface ConstantBindValue {
            data class Exact(val value: String) : ConstantBindValue
            data object SafePlaceholderFree : ConstantBindValue
            data object EmptyOrSafePlaceholderFree : ConstantBindValue
            data object WidenedComplexConstant : ConstantBindValue
            data object WidenedOptionalPlaceholderFree : ConstantBindValue
            data object WidenedOptionalComplex : ConstantBindValue

            val isAlwaysConstant: Boolean
                get() = when (this) {
                    is Exact,
                    SafePlaceholderFree,
                    EmptyOrSafePlaceholderFree,
                    WidenedComplexConstant,
                    -> true
                    WidenedOptionalPlaceholderFree,
                    WidenedOptionalComplex,
                    -> false
                }

            fun isPlaceholderCharFree(): Boolean = when (this) {
                SafePlaceholderFree,
                EmptyOrSafePlaceholderFree,
                WidenedOptionalPlaceholderFree,
                -> true
                WidenedComplexConstant,
                WidenedOptionalComplex,
                -> false
                is Exact -> '#' !in value &&
                    '$' !in value &&
                    '{' !in value &&
                    '}' !in value &&
                    '\\' !in value
            }

            fun isSafeNonEmpty(): Boolean = when (this) {
                SafePlaceholderFree -> true
                EmptyOrSafePlaceholderFree,
                WidenedComplexConstant,
                WidenedOptionalPlaceholderFree,
                WidenedOptionalComplex,
                -> false
                is Exact -> value.isNotEmpty() && isPlaceholderCharFree()
            }
        }

        private class ScanState {
            var requiresCallerObject: Boolean = false
            var hasUnresolvedRawOpener: Boolean = false
            var expandedIncludeOccurrences: Int = 0
            var expansionBudgetExceeded: Boolean = false
            var branchStateCopyWork: Long = 0
            val rawUses = mutableListOf<RawUse>()
            val objectEvidence = mutableListOf<InputEvidence>()
            val literalBindBoundEvidence = mutableListOf<InputEvidence>()
        }
    }
}
