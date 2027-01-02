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
import com.algorist.zMyBatis.core.source.XmlStatementId
import java.io.ByteArrayInputStream
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.util.Properties
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.apache.ibatis.type.SimpleTypeRegistry
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.w3c.dom.Text
import org.xml.sax.InputSource

/**
 * P2 caller-authority contract.
 *
 * Mapper method metadata owns caller parameters. XML/annotation syntax contributes usage/risk
 * evidence only; it never decides whether standard MyBatis dynamic SQL is semantically admitted.
 */
object MyBatisInvocationContractFactory {
    private const val XML_PARAMETER_OBJECT_ID = "xml-parameter-object"
    private const val ALIAS_COLLECTION = "collection"
    private const val CONTRACT_PROJECTION_FAILED = "invocation-contract-projection-failed"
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
    private val boundPlaceholder = Regex("""#\{([^}]*)}""")
    private val simpleRoot = Regex("[A-Za-z_][A-Za-z0-9_]*")

    fun build(source: PreparationSource): ParameterContract = when (source) {
        is PreparationSource.JavaAnnotation -> buildJava(source.capture)
        is XmlMapperPreparationSource -> buildXml(source)
    }

    private fun buildJava(capture: JavaAnnotationStatementCapture): ParameterContract {
        val statement = capture.sourceGraph.rootStatement
        val sourceRevisions = capture.sourceRevisions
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
        val scan = XmlInvocationUsageScanner.scan(projection, source)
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

    private fun methodParameterId(parameter: JavaMethodParameterMetadata) =
        InputRequirementId("method-param:${parameter.index}")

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
            val id = methodParameterId(parameter)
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
        val expected = JavaParameterTypeContract.expectedType(
            parameter.typeIdentity,
            InputKind.BOUND,
            parameter.enumMetadata,
        )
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
                parameter.typeIdentity.declarationName.endsWith("[]") ->
                    aliases["array"] = InputAliasKind.ARRAY
                rawType == "java.util.List" -> {
                    aliases[ALIAS_COLLECTION] = InputAliasKind.COLLECTION
                    aliases["list"] = InputAliasKind.LIST
                }
                rawType == "java.util.Collection" ->
                    aliases[ALIAS_COLLECTION] = InputAliasKind.COLLECTION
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

    // A single expression can require approval from several callers. Preserve repeated
    // occurrences independently for each owner, including identical includes.
    internal fun xmlRawEvidence(
        source: XmlMapperPreparationSource,
        uses: List<RawUse>,
    ): Map<InputRequirementId, List<RawUse>> {
        if (uses.isEmpty()) return emptyMap()
        val method = source.mapperMethod ?: return mapOf(InputRequirementId(XML_PARAMETER_OBJECT_ID) to uses)
        val active = method.parameters.filterNot(::isSpecialParameter)
        val ids = active.associate { it.index to methodParameterId(it) }
        return rawUsesByParameter(active, uses).mapKeys { ids.getValue(it.key) }
    }

    private fun rawUsesByParameter(
        parameters: List<JavaMethodParameterMetadata>,
        rawUses: List<RawUse>,
    ): Map<Int, List<RawUse>> {
        if (rawUses.isEmpty() || parameters.isEmpty()) return emptyMap()
        if (parameters.size == 1) return mapOf(parameters.single().index to rawUses)

        val primaryNames = parameters.associateWith { parameter ->
            parameter.myBatisParamAlias ?: parameter.sourceName ?: parameter.index.toString()
        }
        val reservedPrimary = primaryNames.values.toSet()
        val aliases = buildMap {
            parameters.forEachIndexed { ordinal, parameter ->
                val primary = primaryNames.getValue(parameter)
                put(primary, parameter.index)
                val generic = "param${ordinal + 1}"
                if (generic !in reservedPrimary) {
                    put(generic, parameter.index)
                }
            }
        }
        val result = linkedMapOf<Int, MutableList<RawUse>>()
        for (use in rawUses) {
            val index = if (use.resolvedRoot != null) {
                aliases[use.resolvedRoot]
            } else {
                val root = use.expression.substringBefore('.').trim()
                root.takeIf(simpleRoot::matches)?.let(aliases::get)
            }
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
        val resolvedRoot: String? = null,
    )

    internal object XmlInvocationUsageScanner {
        private const val VALUE = "value"
        private val bindLiteral = Regex(
            """null|true|false|[-+]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?[lLfFdD]?|'(?:\\.|[^'\\])*'|"(?:\\.|[^"\\])*"""",
        )

        data class Result(
            val requiresCallerObject: Boolean,
            val rawUses: List<RawUse>,
            val objectEvidence: List<InputEvidence>,
        )

        private enum class ValueReset { NEVER, POSSIBLE, ALWAYS }

        private fun valueReset(source: XmlMapperPreparationSource): ValueReset {
            val parameter = source.mapperMethod?.parameters?.filterNot(::isSpecialParameter)?.singleOrNull()
                ?: return ValueReset.NEVER
            if (parameter.myBatisParamAlias != null) return ValueReset.NEVER
            val type = MyBatisValueConversion.resolveSafeJavaType(parameter.typeIdentity)
            return if (type != null && !parameter.typeIdentity.declarationName.endsWith("[]") &&
                SimpleTypeRegistry.isSimpleType(type.kotlin.javaObjectType)
            ) ValueReset.ALWAYS else ValueReset.POSSIBLE
        }

        private fun positionalAliases(source: XmlMapperPreparationSource): Set<String> {
            val method = source.mapperMethod ?: return emptySet()
            val active = method.parameters.filterNot(::isSpecialParameter)
            val positional = active.filter { parameter ->
                when (mapperMethodExpectedType(parameter).shape) {
                    InputShape.LIST, InputShape.ARRAY -> true
                    else -> false
                }
            }.mapTo(hashSetOf(), ::methodParameterId)
            if (positional.isEmpty()) return emptySet()
            val ids = active.associate { it.index to methodParameterId(it) }
            val evidence = SourceEvidence(method.mapperSource.fileId, method.mapperSource.revision, method.methodSourceRange)
            return methodAliases(active, ids, evidence)
                .filter { it.requirementId in positional }
                .mapTo(hashSetOf()) { it.name }
        }

        fun scan(
            projection: XmlMapperPreparationProjection.Result.Ready,
            source: XmlMapperPreparationSource,
        ): Result {
            val documents = projection.documents.map(::parseDocument)
            val fragments = buildMap {
                documents.forEach { document ->
                    directChildren(document.document.documentElement)
                        .filter { it.tagName == "sql" }
                        .forEach { fragment ->
                            val id = fragment.getAttribute("id")
                            if (id.isNotBlank()) {
                                put("${document.namespace}.$id", FragmentRef(document, fragment))
                            }
                        }
                }
            }
            val rootDocument = documents.single { it.projected.rootStatementDocument }
            val rootStatement = directChildren(rootDocument.document.documentElement)
                .single { it.tagName in setOf("select", "insert", "update", "delete") }
            val scan = ScanState(positionalAliases(source), valueReset(source))
            inspectNode(
                node = rootStatement,
                variables = Properties(),
                rootNamespace = rootDocument.namespace,
                fragments = fragments,
                fragmentStack = linkedSetOf(),
                source = rootDocument.sourceEvidence(),
                scan = scan,
            )
            return Result(
                requiresCallerObject = scan.requiresCallerObject,
                rawUses = scan.rawUses.toList(),
                objectEvidence = scan.objectEvidence.toList(),
            )
        }

        private fun inspectNode(
            node: Node,
            variables: Properties,
            rootNamespace: String,
            fragments: Map<String, FragmentRef>,
            fragmentStack: MutableSet<Pair<String, Map<String, String>>>,
            source: SourceEvidence,
            scan: ScanState,
        ) {
            when (node) {
                is Element -> {
                    if (node.tagName == "property") return
                    if (node.tagName == "include") {
                        val refid = applyIncludeProperties(node.getAttribute("refid"), variables)
                        val canonicalRefid = qualifyRefid(rootNamespace, refid, fragments)
                        val fragment = checkNotNull(fragments[canonicalRefid]) {
                            "projected include must resolve in root namespace"
                        }
                        // Ready projections validate every selected include before discovery.
                        val declarations = checkNotNull(includePropertyDeclarations(node))
                        val childVariables = mergeIncludeProperties(declarations, variables)
                        val stackKey = canonicalRefid to childVariables.stringPropertyNames()
                            .associateWith { childVariables.getProperty(it) }
                        if (!fragmentStack.add(stackKey)) return

                        val fragmentSource = fragment.document.sourceEvidence()
                        fragment.element.childNodes.forEachNode { child ->
                            inspectNode(
                                child,
                                childVariables,
                                rootNamespace,
                                fragments,
                                fragmentStack,
                                fragmentSource,
                                scan,
                            )
                        }
                        fragmentStack.remove(stackKey)
                        return
                    }

                    scan.withBindingScope(node.tagName) {
                        inspectElementInputs(node, variables, source, scan)
                        val attributes = node.attributes
                        for (index in 0 until attributes.length) {
                            val attribute = attributes.item(index)
                            inspectText(attribute, variables, scan, source)
                        }
                        scan.visitChildren(node) { child ->
                            inspectNode(child, variables, rootNamespace, fragments, fragmentStack, source, scan)
                        }
                    }
                }
                else -> inspectText(node, variables, scan, source)
            }
        }

        private fun inspectElementInputs(
            node: Element,
            variables: Properties,
            source: SourceEvidence,
            scan: ScanState,
        ) {
            when (node.tagName) {
                "if", "when" -> applyIncludeProperties(node.getAttribute("test"), variables).trim()
                    .takeIf(String::isNotEmpty)
                    ?.let { expression ->
                        scan.requiresCallerObject = true
                        scan.objectEvidence += InputEvidence.OgnlExpression(
                            expression = expression,
                            source = source,
                        )
                    }
                "foreach" -> {
                    val expression = applyIncludeProperties(node.getAttribute(ALIAS_COLLECTION), variables).trim()
                    val item = applyIncludeProperties(node.getAttribute("item"), variables)
                    val index = applyIncludeProperties(node.getAttribute("index"), variables)
                    scan.declareIteration(expression, item, index)
                    if (expression.isNotEmpty()) {
                        scan.requiresCallerObject = true
                        scan.objectEvidence += InputEvidence.ForeachCollection(expression, source)
                    }
                }
                "bind" -> {
                    val name = applyIncludeProperties(node.getAttribute("name"), variables)
                    val expression = applyIncludeProperties(node.getAttribute(VALUE), variables).trim()
                    if (name.isNotEmpty()) scan.bind(name, expression)
                    if (expression.isNotEmpty() && !isSelfContainedBindLiteral(expression)) {
                        scan.requiresCallerObject = true
                        scan.objectEvidence += InputEvidence.OgnlExpression(expression, source)
                    }
                }
            }
        }

        private fun inspectText(
            node: Node,
            variables: Properties,
            scan: ScanState,
            source: SourceEvidence,
        ) {
            val text = applyIncludeProperties(node.nodeValue.orEmpty(), variables)
            boundPlaceholder.findAll(text).forEach { match ->
                val expression = match.groupValues[1].substringBefore(',').trim()
                val root = expression.substringBefore('.').substringBefore('[').trim()
                if (
                    expression.isEmpty() ||
                    scan.isLocal(root)
                ) {
                    return@forEach
                }
                scan.requiresCallerObject = true
                scan.objectEvidence += InputEvidence.Placeholder(
                    kind = InputKind.BOUND,
                    expression = expression,
                    source = source,
                )
            }
            rawInterpolation.findAll(text).forEach { match ->
                val expression = match.groupValues[1].trim()
                val root = expression.substringBefore('.').substringBefore('[').trim()
                if (expression.isEmpty()) return@forEach
                if (node is Text) scan.beforeRawToken()
                val uses = scan.rawOrigins(expression, root)
                for (use in uses) {
                    scan.requiresCallerObject = true
                    scan.rawUses += RawUse(use.expression, source, use.resolvedRoot)
                    scan.objectEvidence += InputEvidence.Placeholder(InputKind.RAW_INTERPOLATION, use.expression, source)
                }
            }
        }

        private fun isSelfContainedBindLiteral(expression: String): Boolean =
            bindLiteral.matches(expression)

        private fun parseDocument(
            projected: XmlMapperPreparationProjection.ProjectedDocument,
        ): ParsedDocument {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                isValidating = false
                isXIncludeAware = false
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
            val namespace = document.documentElement.getAttribute("namespace")
            return ParsedDocument(projected, namespace, document)
        }

        private fun qualifyRefid(
            rootNamespace: String,
            refid: String,
            fragments: Map<String, FragmentRef>,
        ): String {
            if ('.' in refid) return refid
            val qualified = "$rootNamespace.$refid"
            return if (qualified in fragments) qualified else refid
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

        private class ScanState(
            private val positionalAliases: Set<String>,
            private val reset: ValueReset,
        ) {
            var requiresCallerObject: Boolean = false
            val rawUses = mutableListOf<RawUse>()
            val objectEvidence = mutableListOf<InputEvidence>()
            // A local captures its caller roots at assignment time. Later rebindings
            // cannot change an earlier alias.
            private data class Binding(
                val origins: Set<String>,
                val guaranteed: Boolean = true,
                val positional: Boolean = false,
            )

            private val scopes = ArrayDeque<MutableMap<String, Binding>>().apply { addLast(linkedMapOf()) }

            private fun isPositional(expression: String): Boolean =
                lookup(expression)?.positional ?: (expression in positionalAliases)

            fun declareIteration(expression: String, item: String, index: String) {
                // Resolve before either loop variable shadows the collection. A list or
                // array ordinal is generated, while a map key comes from caller input.
                val origins = callerRoots(expression)
                if (index.isNotEmpty()) {
                    scopes.last()[index] = Binding(if (isPositional(expression)) emptySet() else origins)
                }
                if (item.isNotEmpty()) scopes.last()[item] = Binding(origins)
            }

            fun bind(name: String, expression: String) {
                val roots = if (isSelfContainedBindLiteral(expression)) emptySet() else callerRoots(expression)
                scopes.last()[name] = Binding(roots, positional = isPositional(expression))
            }

            private fun lookup(name: String): Binding? =
                scopes.asReversed().firstNotNullOfOrNull { it[name] }

            fun isLocal(name: String): Boolean = lookup(name)?.guaranteed == true

            fun beforeRawToken() {
                // TextSqlNode resets value before each raw token. Later binds see the reset,
                // while aliases captured before this token keep their original origins.
                val shadow = lookup("_parameter")
                val previous = lookup(VALUE) ?: if (shadow != null) {
                    // Without a local value, a composite item can still read the
                    // caller's value alias. A scalar item instead supplies its own value.
                    Binding(setOf(VALUE), guaranteed = false, positional = VALUE in positionalAliases)
                } else {
                    return
                }
                if (shadow != null) {
                    // A composite foreach item leaves value untouched. A scalar/null reset
                    // adds possible origins but cannot supply a different iterable or
                    // guarantee that value exists on every path.
                    scopes.last()[VALUE] = previous.copy(origins = previous.origins + shadow.origins)
                } else if (reset == ValueReset.ALWAYS) {
                    scopes.last()[VALUE] = Binding(setOf(VALUE))
                } else if (reset == ValueReset.POSSIBLE) {
                    // A direct null argument resets value even for a composite declaration.
                    scopes.last()[VALUE] = previous.copy(origins = previous.origins + VALUE)
                }
            }

            data class RawOrigin(
                val expression: String,
                val resolvedRoot: String? = null,
            )

            fun rawOrigins(expression: String, root: String): List<RawOrigin> =
                if (lookup(root) == null) {
                    listOf(RawOrigin(expression))
                } else {
                    callerRoots(expression).map { RawOrigin(it, resolvedRoot = it) }
                }

            private fun callerRoots(expression: String): Set<String> {
                // Unknown expressions grant no additional approval. Runtime provenance
                // independently rejects unverified or unapproved interpolation.
                val roots = StaticOgnlAstParser.extractRootIdentifiers(expression) ?: return emptySet()
                return roots.flatMapTo(linkedSetOf()) { lookup(it)?.origins ?: setOf(it) } - "_databaseId"
            }

            fun withBindingScope(tag: String, visit: () -> Unit) {
                when (tag) {
                    "trim", "where", "set", "foreach" -> scopedBindings(visit)
                    "if" -> mergeAlternatives(listOf(scopedBindings(visit), emptyMap()))
                    else -> visit()
                }
            }

            fun visitChildren(element: Element, visit: (Node) -> Unit) {
                if (element.tagName != "choose") {
                    element.childNodes.forEachNode(visit)
                    return
                }
                val branches = directChildren(element)
                val alternatives = branches.map { branch -> scopedBindings { visit(branch) } }.toMutableList()
                if (branches.none { it.tagName == "otherwise" }) alternatives.add(emptyMap())
                mergeAlternatives(alternatives)
            }

            // A name is local only if guaranteed on every path. An unchanged branch
            // inherits the incoming binding, including its original caller roots.
            private fun mergeAlternatives(alternatives: List<Map<String, Binding>>) {
                val assignments = linkedMapOf<String, MutableList<Binding>>()
                for (branch in alternatives) {
                    for ((name, binding) in branch) assignments.getOrPut(name) { mutableListOf() }.add(binding)
                }
                for ((name, bindings) in assignments) {
                    if (bindings.size < alternatives.size) {
                        bindings.add(lookup(name) ?: Binding(setOf(name), guaranteed = false, positional = name in positionalAliases))
                    }
                    scopes.last()[name] = Binding(
                        origins = bindings.flatMapTo(linkedSetOf()) { it.origins },
                        guaranteed = bindings.all { it.guaranteed },
                        positional = bindings.all { it.positional },
                    )
                }
            }

            private fun scopedBindings(visit: () -> Unit): Map<String, Binding> {
                scopes.addLast(linkedMapOf())
                return try {
                    visit()
                    scopes.last()
                } finally {
                    scopes.removeLast()
                }
            }
        }
    }
}
