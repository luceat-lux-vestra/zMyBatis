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
            val root = use.expression.substringBefore('.').trim()
            val index = root.takeIf(simpleRoot::matches)?.let(aliases::get)
            if (index == null) {
                parameters.forEach { parameter ->
                    result.getOrPut(parameter.index) { mutableListOf() } += use
                }
            } else {
                result.getOrPut(index) { mutableListOf() } += use
            }
        }
        return result.mapValues { (_, uses) -> uses.toList() }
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
    )

    internal object XmlInvocationUsageScanner {
        private const val MAX_EXPANDED_INCLUDE_OCCURRENCES = 8_192
        private const val MAX_INCLUDE_DEPTH = 256
        private const val MAX_CONSTANT_BIND_VALUE_LENGTH = 256
        private const val MAX_CONSTANT_BIND_VARIANTS = 8
        private const val MAX_EXPANDED_TEXT_VARIANTS = 16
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
                boundInternalNames = linkedSetOf(),
                constantBindValues = linkedMapOf(),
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
            boundInternalNames: MutableSet<String>,
            constantBindValues: MutableMap<String, ConstantBindValue>,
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
                                boundInternalNames,
                                constantBindValues,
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
                        inspectElementAttributes(
                            node,
                            variables,
                            boundInternalNames,
                            constantBindValues,
                            scan,
                            source,
                        )
                        val branchBoundOutcomes = mutableListOf<Set<String>>()
                        val branchConstantOutcomes = mutableListOf<Map<String, ConstantBindValue>>()
                        var hasOtherwise = false
                        node.childNodes.forEachNode { child ->
                            if (child is Element && (child.tagName == "when" || child.tagName == "otherwise")) {
                                if (child.tagName == "otherwise") hasOtherwise = true
                                val branchBoundNames = LinkedHashSet(boundInternalNames)
                                val branchConstantValues = LinkedHashMap(constantBindValues)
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
                                inspectElementAttributes(
                                    child,
                                    variables,
                                    branchBoundNames,
                                    branchConstantValues,
                                    scan,
                                    source,
                                )
                                child.childNodes.forEachNode { grandChild ->
                                    inspectNode(
                                        grandChild,
                                        rootNamespace,
                                        selectorProperties,
                                        variables,
                                        branchBoundNames,
                                        branchConstantValues,
                                        fragments,
                                        fragmentStack,
                                        source,
                                        scan,
                                        includeDepth,
                                    )
                                }
                                branchBoundOutcomes += branchBoundNames
                                branchConstantOutcomes += branchConstantValues
                            } else {
                                inspectNode(
                                    child,
                                    rootNamespace,
                                    selectorProperties,
                                    variables,
                                    boundInternalNames,
                                    constantBindValues,
                                    fragments,
                                    fragmentStack,
                                    source,
                                    scan,
                                    includeDepth,
                                )
                            }
                        }
                        if (hasOtherwise && branchBoundOutcomes.isNotEmpty()) {
                            boundInternalNames.addAll(
                                branchBoundOutcomes.reduce { acc, names -> acc.intersect(names) },
                            )
                        }
                        if (hasOtherwise && branchConstantOutcomes.isNotEmpty()) {
                            val merged = LinkedHashMap(branchConstantOutcomes.first())
                            for (idx in 1 until branchConstantOutcomes.size) {
                                meetInto(merged, branchConstantOutcomes[idx])
                            }
                            constantBindValues.clear()
                            constantBindValues.putAll(merged)
                        } else {
                            branchConstantOutcomes.forEach { meetInto(constantBindValues, it) }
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
                            bindNameToAdd?.let(boundInternalNames::add)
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

                    inspectElementAttributes(
                        node,
                        variables,
                        boundInternalNames,
                        constantBindValues,
                        scan,
                        source,
                    )
                    if (bindNameToAdd != null) {
                        if (bindConstantValue != null) {
                            constantBindValues[bindNameToAdd] = bindConstantValue
                        } else {
                            constantBindValues.remove(bindNameToAdd)
                        }
                    }

                    val isConditionalBranch = node.tagName == "if" || node.tagName == "when" || node.tagName == "otherwise"
                    val isForeach = node.tagName == "foreach"
                    val childBoundInternalNames = when {
                        isConditionalBranch -> LinkedHashSet(boundInternalNames)
                        isForeach -> LinkedHashSet(boundInternalNames).apply {
                            addAll(foreachScopedNames)
                        }
                        else -> boundInternalNames
                    }
                    val childConstantBindValues = when {
                        isConditionalBranch -> LinkedHashMap(constantBindValues)
                        isForeach -> LinkedHashMap(constantBindValues).apply {
                            foreachScopedNames.forEach(::remove)
                        }
                        else -> constantBindValues
                    }
                    node.childNodes.forEachNode { child ->
                        inspectNode(
                            child,
                            rootNamespace,
                            selectorProperties,
                            variables,
                            childBoundInternalNames,
                            childConstantBindValues,
                            fragments,
                            fragmentStack,
                            source,
                            scan,
                            includeDepth,
                        )
                    }
                    if (isConditionalBranch || isForeach) {
                        meetInto(constantBindValues, childConstantBindValues)
                    }
                }
                else -> if (node.nodeType == Node.TEXT_NODE || node.nodeType == Node.CDATA_SECTION_NODE) {
                    inspectText(
                        node.nodeValue.orEmpty(),
                        variables,
                        boundInternalNames,
                        constantBindValues,
                        scan,
                        source,
                    )
                }
            }
        }

        private fun inspectElementAttributes(
            element: Element,
            variables: Map<String, String>,
            boundInternalNames: Set<String>,
            constantBindValues: Map<String, ConstantBindValue>,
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
                    boundInternalNames = boundInternalNames,
                    constantBindValues = constantBindValues,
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
            boundInternalNames: Set<String>,
            constantBindValues: Map<String, ConstantBindValue>,
            scan: ScanState,
            source: SourceEvidence,
            deferredLiteralBindBound: Boolean = false,
            isBindValue: Boolean = false,
            boundScanOverride: String? = null,
        ) {
            val effectiveText = substitute(text, variables)
            val expandedVariants = if (isBindValue) {
                listOf(boundScanOverride ?: effectiveText)
            } else if (StaticXmlInclude.hasProperty(effectiveText)) {
                expandConstantBindInterpolations(effectiveText, constantBindValues, scan, source)
            } else {
                listOf(effectiveText)
            }
            // Use stock MyBatis token boundaries on load-time substituted + constant-expanded SQL
            // (or decoded OGNL literal), including escaped openers/closers.
            val evidenceToAdd = if (expandedVariants.size == 1) {
                collectBoundEvidence(expandedVariants.single(), boundInternalNames, source)
            } else {
                val maxCounts = linkedMapOf<InputEvidence.Placeholder, Int>()
                expandedVariants.forEach { variant ->
                    val counts = linkedMapOf<InputEvidence.Placeholder, Int>()
                    collectBoundEvidence(variant, boundInternalNames, source).forEach { evidence ->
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
            constantBindValues: Map<String, ConstantBindValue>,
            scan: ScanState,
            source: SourceEvidence,
        ): List<String> {
            // Fail closed on unclosed '${' openers or escaped '\${' left after PropertyParser.
            val stripped = GenericTokenParser("$" + "{", "}") { "" }.parse(effectiveText)
            if (StaticXmlInclude.hasProperty(stripped)) {
                scan.hasUnresolvedRawOpener = true
            }
            // Match stock TextSqlNode single-pass ${...} interpolation: expand proven constant
            // binds (including bounded branch sets) so bound placeholders formed by or inside
            // constants are discovered directly, while treating non-constants as raw uses.
            val tokenChoices = mutableListOf<List<String>>()
            val firstPass = GenericTokenParser("$" + "{", "}") { content ->
                val expression = content.trim()
                val constant = expression.takeIf(simpleRoot::matches)?.let(constantBindValues::get)
                when (constant) {
                    is ConstantBindValue.Exact -> {
                        val choices = constant.values.toList()
                        tokenChoices += choices
                        choices.first()
                    }
                    ConstantBindValue.SafePlaceholderFree -> {
                        tokenChoices += listOf(" ")
                        " "
                    }
                    null -> {
                        scan.hasUnresolvedRawOpener = true
                        if (expression.isNotEmpty()) {
                            scan.requiresCallerObject = true
                            scan.rawUses += RawUse(expression, source)
                            scan.objectEvidence += InputEvidence.Placeholder(
                                kind = InputKind.RAW_INTERPOLATION,
                                expression = expression,
                                source = source,
                            )
                        }
                        tokenChoices += listOf(" ")
                        " "
                    }
                }
            }.parse(effectiveText)

            if (tokenChoices.all { it.size == 1 }) {
                return listOf(firstPass)
            }
            var totalCombinations = 1L
            for (choices in tokenChoices) {
                totalCombinations *= choices.size
                if (totalCombinations > MAX_EXPANDED_TEXT_VARIANTS) {
                    scan.hasUnresolvedRawOpener = true
                    return listOf(firstPass)
                }
            }
            var combinations = listOf(emptyList<String>())
            for (choices in tokenChoices) {
                combinations = combinations.flatMap { prefix -> choices.map { choice -> prefix + choice } }
            }
            return combinations.map { combo ->
                var index = 0
                GenericTokenParser("$" + "{", "}") { combo[index++] }.parse(effectiveText)
            }
        }

        private fun collectBoundEvidence(
            sqlText: String,
            boundInternalNames: Set<String>,
            source: SourceEvidence,
        ): List<InputEvidence.Placeholder> {
            val collected = mutableListOf<InputEvidence.Placeholder>()
            GenericTokenParser("#{", "}") { content ->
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

        private fun meetConstantBindValues(
            left: ConstantBindValue?,
            right: ConstantBindValue?,
        ): ConstantBindValue? = when {
            left == null || right == null -> null
            left == right -> left
            left is ConstantBindValue.Exact && right is ConstantBindValue.Exact -> {
                val union = linkedSetOf<String>().apply {
                    addAll(left.values)
                    addAll(right.values)
                }
                when {
                    union.size <= MAX_CONSTANT_BIND_VARIANTS -> ConstantBindValue.Exact(union)
                    left.isSafePlaceholderFree() && right.isSafePlaceholderFree() ->
                        ConstantBindValue.SafePlaceholderFree
                    else -> null
                }
            }
            left.isSafePlaceholderFree() && right.isSafePlaceholderFree() -> ConstantBindValue.SafePlaceholderFree
            else -> null
        }

        private fun meetInto(
            target: MutableMap<String, ConstantBindValue>,
            other: Map<String, ConstantBindValue>,
        ) {
            val iterator = target.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val merged = meetConstantBindValues(entry.value, other[entry.key])
                if (merged == null) iterator.remove() else entry.setValue(merged)
            }
        }

        private fun evaluatedConstantBindValue(expression: String): ConstantBindValue? = when {
            expression == "null" -> ConstantBindValue.Exact(setOf(""))
            expression == "true" || expression == "false" -> ConstantBindValue.Exact(setOf(expression))
            decimalIntegerLiteral.matches(expression) ->
                ConstantBindValue.Exact(setOf(expression.trimEnd('l', 'L').removePrefix("+")))
            expression.length >= 2 && (expression.first() == '\'' || expression.first() == '"') ->
                decodedSelfContainedBindLiteral(expression)?.let { value ->
                    val exact = ConstantBindValue.Exact(setOf(value))
                    when {
                        value.length <= MAX_CONSTANT_BIND_VALUE_LENGTH -> exact
                        exact.isSafePlaceholderFree() -> ConstantBindValue.SafePlaceholderFree
                        else -> null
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

        private sealed interface ConstantBindValue {
            data class Exact(val values: Set<String>) : ConstantBindValue
            data object SafePlaceholderFree : ConstantBindValue

            fun isSafePlaceholderFree(): Boolean = when (this) {
                SafePlaceholderFree -> true
                is Exact -> values.all { value ->
                    value.isNotEmpty() &&
                        '#' !in value &&
                        '$' !in value &&
                        '{' !in value &&
                        '\\' !in value
                }
            }
        }

        private class ScanState {
            var requiresCallerObject: Boolean = false
            var hasUnresolvedRawOpener: Boolean = false
            var expandedIncludeOccurrences: Int = 0
            var expansionBudgetExceeded: Boolean = false
            val rawUses = mutableListOf<RawUse>()
            val objectEvidence = mutableListOf<InputEvidence>()
            val literalBindBoundEvidence = mutableListOf<InputEvidence>()
        }
    }
}
