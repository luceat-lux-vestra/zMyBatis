package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.preparation.PreparationFailure
import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import com.algorist.zMyBatis.core.preparation.XmlMapperPreparationSource
import com.algorist.zMyBatis.core.source.DatabaseIdVariantSelection
import com.algorist.zMyBatis.core.source.MyBatisDatabaseId
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.core.source.SourceRevision
import com.algorist.zMyBatis.core.source.StatementKind
import com.algorist.zMyBatis.core.source.XmlIncludeGraphResolver
import com.algorist.zMyBatis.core.source.XmlStatementId
import com.algorist.zMyBatis.core.source.selectDatabaseIdVariant
import java.io.ByteArrayInputStream
import java.io.StringReader
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.apache.ibatis.parsing.GenericTokenParser
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource

/**
 * Builds the smallest stock-MyBatis mapper view required to prepare one selected XML statement.
 *
 * Source snapshots remain the authority for revision/staleness checks. Projected documents are
 * preparation-only artifacts: unrelated mapper declarations never become parser authority merely
 * because they share the same source file.
 *
 * Delegates `<include>` graph traversal, cycle detection, DAG budgets, and exact `databaseId`
 * matching to `:core`'s [XmlIncludeGraphResolver] and [selectDatabaseIdVariant]. Normalizes application
 * `parameterType` names to `map` for parsing only. XML alone cannot prove bean identity.
 * The projection keeps `parameterMap`, `lang`, `selectKey`, custom `typeHandler`,
 * arbitrary `#{..., javaType=...}`, and reflective/system `parameterType` classes strictly refused.
 */
internal object XmlMapperPreparationProjection {
    private const val PARSE_FAILURE = "mybatis-xml-mapper-parse-failure"
    private const val ROOT_STATEMENT_MISSING = "xml-preparation-root-statement-missing"
    private const val ROOT_RESOURCE_MISMATCH = "xml-preparation-root-resource-mismatch"
    private const val STATEMENT_KIND_MISMATCH = "xml-preparation-statement-kind-mismatch"
    private const val CLASS_LOADING_UNSUPPORTED = "xml-preparation-runtime-class-loading-unsupported"
    private const val EXTERNAL_ENTITY_UNSUPPORTED = "xml-preparation-external-entity-unsupported"
    private const val PROJECTION_INVARIANT = "xml-preparation-projection-invariant-failure"
    private const val UNSUPPORTED_REFERENCE = "xml-preparation-projection-include-unsupported"
    private const val DATABASE_ID_AUTHORITY_UNAVAILABLE = "xml-preparation-database-id-authority-unavailable"
    private const val DATABASE_ID_MAPPING_UNPROVEN = "xml-preparation-database-id-mapping-unproven"
    private const val INCLUDE_CYCLE = "xml-preparation-projection-include-cycle"
    private const val XML_DECLARATION = "<?xml version=\"1.0\" encoding=\"UTF-8\" ?>"
    private const val MAPPER_DOCTYPE =
        "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" \"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">"

    private const val MAX_PARAMETER_TYPE_LENGTH = 4_096

    private val statementElementNames = setOf("select", "insert", "update", "delete")
    private val safeMapperDoctype = Regex(
        """(?is)<!DOCTYPE\s+mapper\s+PUBLIC\s+["']-//mybatis\.org//DTD Mapper 3\.0//EN["']\s+["']https?://mybatis\.org/dtd/mybatis-3-mapper\.dtd["']\s*>""",
    )
    private val bootModulePackages: Set<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        ModuleLayer.boot().modules().flatMapTo(HashSet()) { it.packages }
    }

    private val forbiddenNonJdkFrameworkPrefixes = listOf(
        "jakarta.",
        "org.apache.ibatis.",
    )

    data class ProjectedDocument(
        val sourceFileId: SourceFileId,
        val sourceRevision: SourceRevision,
        val content: String,
        val rootStatementDocument: Boolean,
    )

    private const val ATTR_PARAMETER_TYPE = "parameterType"

    sealed interface Result {
        data class Ready(
            val documents: List<ProjectedDocument>,
            val normalizedDtoParameterType: String? = null,
        ) : Result
        data class Failed(val failure: PreparationFailure) : Result
    }

    fun project(
        source: XmlMapperPreparationSource,
        statementId: XmlStatementId,
        effectiveDatabaseId: MyBatisDatabaseId?,
    ): Result {
        val parsed = when (val outcome = parseMapperSnapshots(source)) {
            is ParseSnapshotsOutcome.Ready -> outcome.mappers
            is ParseSnapshotsOutcome.Failed -> return Result.Failed(outcome.failure)
        }
        val rootMapper = parsed.singleOrNull { it.sourceFileId == statementId.sourceFileId }
            ?: return failed(PreparationFailureKind.PREPARATION_INVARIANT, PROJECTION_INVARIANT)
        if (rootMapper.namespace != statementId.namespace) {
            return failed(PreparationFailureKind.PREPARATION_INVARIANT, ROOT_RESOURCE_MISMATCH)
        }
        val selectedRoot = when (
            val outcome = resolveRootStatementElement(
                parsed = parsed,
                rootMapper = rootMapper,
                statementId = statementId,
                expectedKind = source.sourceGraph.rootStatement.kind,
                effectiveDatabaseId = effectiveDatabaseId,
            )
        ) {
            is RootElementOutcome.Ready -> outcome.element
            is RootElementOutcome.Failed -> return Result.Failed(outcome.failure)
        }

        statementRuntimeFailure(selectedRoot)?.let { return Result.Failed(it) }
        val projectedRoot = selectedRoot.cloneNode(true) as Element
        projectedRoot.removeAttribute("resultMap")
        projectedRoot.removeAttribute("resultType")
        val normalizedDtoParameterType = normalizeDtoParameterType(projectedRoot)

        val resolvedFragments = when (
            val resolved = resolveProjectedFragments(parsed, rootMapper, projectedRoot, effectiveDatabaseId)
        ) {
            is FragmentsOutcome.Ready -> resolved.fragments
            is FragmentsOutcome.Failed -> return Result.Failed(resolved.failure)
        }
        val documents = buildProjectedFragmentDocuments(resolvedFragments) +
            buildProjectedRootDocument(rootMapper, projectedRoot)
        runtimeMappingFailure(documents)?.let { return Result.Failed(it) }
        return Result.Ready(documents, normalizedDtoParameterType = normalizedDtoParameterType)
    }

    private sealed interface ParseSnapshotsOutcome {
        data class Ready(val mappers: List<ParsedMapper>) : ParseSnapshotsOutcome
        data class Failed(val failure: PreparationFailure) : ParseSnapshotsOutcome
    }

    private sealed interface RootElementOutcome {
        data class Ready(val element: Element) : RootElementOutcome
        data class Failed(val failure: PreparationFailure) : RootElementOutcome
    }

    private sealed interface FragmentsOutcome {
        data class Ready(val fragments: List<FragmentCandidate>) : FragmentsOutcome
        data class Failed(val failure: PreparationFailure) : FragmentsOutcome
    }

    private fun parseMapperSnapshots(source: XmlMapperPreparationSource): ParseSnapshotsOutcome {
        val parsed = mutableListOf<ParsedMapper>()
        for ((fileId, revision, content) in source.sourceGraph.sourceSnapshots) {
            securityFailure(content)?.let { return ParseSnapshotsOutcome.Failed(it) }
            val document = try {
                parse(content)
            } catch (_: Exception) {
                return ParseSnapshotsOutcome.Failed(PreparationFailure(PreparationFailureKind.MYBATIS_PARSE, PARSE_FAILURE))
            }
            val root = document.documentElement
                ?.takeIf { it.tagName == "mapper" }
                ?: return ParseSnapshotsOutcome.Failed(PreparationFailure(PreparationFailureKind.MYBATIS_PARSE, PARSE_FAILURE))
            val namespace = root.getAttribute("namespace")
                .takeIf(String::isNotBlank)
                ?: return ParseSnapshotsOutcome.Failed(PreparationFailure(PreparationFailureKind.MYBATIS_PARSE, PARSE_FAILURE))
            parsed += ParsedMapper(fileId, revision, namespace, document)
        }
        return ParseSnapshotsOutcome.Ready(parsed)
    }

    private fun resolveRootStatementElement(
        parsed: List<ParsedMapper>,
        rootMapper: ParsedMapper,
        statementId: XmlStatementId,
        expectedKind: com.algorist.zMyBatis.core.source.StatementKind,
        effectiveDatabaseId: MyBatisDatabaseId?,
    ): RootElementOutcome {
        val rootStatements = directChildren(rootMapper.document.documentElement)
            .filter { it.tagName in statementElementNames && it.getAttribute("id") == statementId.statementId }
        if (rootStatements.isEmpty()) {
            return RootElementOutcome.Failed(missingRootStatementFailure(parsed, rootMapper, statementId))
        }
        val expectedElement = elementName(expectedKind)
        val rootCandidates = rootStatements.filter { it.tagName == expectedElement }
        if (rootCandidates.isEmpty()) {
            return RootElementOutcome.Failed(
                PreparationFailure(PreparationFailureKind.PREPARATION_INVARIANT, STATEMENT_KIND_MISMATCH),
            )
        }
        return selectRootDatabaseIdVariant(rootCandidates, effectiveDatabaseId)
    }

    private fun missingRootStatementFailure(
        parsed: List<ParsedMapper>,
        rootMapper: ParsedMapper,
        statementId: XmlStatementId,
    ): PreparationFailure {
        val statementExistsElsewhere = parsed
            .asSequence()
            .filter { it.sourceFileId != rootMapper.sourceFileId && it.namespace == statementId.namespace }
            .flatMap { directChildren(it.document.documentElement).asSequence() }
            .any { it.tagName in statementElementNames && it.getAttribute("id") == statementId.statementId }
        return if (statementExistsElsewhere) {
            PreparationFailure(PreparationFailureKind.PREPARATION_INVARIANT, ROOT_RESOURCE_MISMATCH)
        } else {
            PreparationFailure(PreparationFailureKind.MYBATIS_PARSE, ROOT_STATEMENT_MISSING)
        }
    }

    private fun selectRootDatabaseIdVariant(
        rootCandidates: List<Element>,
        effectiveDatabaseId: MyBatisDatabaseId?,
    ): RootElementOutcome = when (
        val selection = selectDatabaseIdVariant(
            variants = rootCandidates,
            effectiveDatabaseId = effectiveDatabaseId,
            databaseIdOf = ::exactDatabaseId,
        )
    ) {
        is DatabaseIdVariantSelection.Selected -> RootElementOutcome.Ready(selection.variant)
        DatabaseIdVariantSelection.Missing,
        DatabaseIdVariantSelection.Ambiguous,
        -> RootElementOutcome.Failed(PreparationFailure(PreparationFailureKind.MYBATIS_PARSE, ROOT_STATEMENT_MISSING))
        DatabaseIdVariantSelection.AuthorityUnavailable -> RootElementOutcome.Failed(
            PreparationFailure(PreparationFailureKind.UNSUPPORTED_SEMANTIC, DATABASE_ID_AUTHORITY_UNAVAILABLE),
        )
        is DatabaseIdVariantSelection.MappingUnproven -> RootElementOutcome.Failed(
            PreparationFailure(PreparationFailureKind.UNSUPPORTED_SEMANTIC, DATABASE_ID_MAPPING_UNPROVEN),
        )
    }

    private fun resolveProjectedFragments(
        parsed: List<ParsedMapper>,
        rootMapper: ParsedMapper,
        projectedRoot: Element,
        effectiveDatabaseId: MyBatisDatabaseId?,
    ): FragmentsOutcome {
        val candidatesByCanonicalName = collectFragmentCandidates(parsed)
        val rootIncludes = includeRefsOf(projectedRoot, rootMapper.sourceFileId, rootMapper.namespace)
        return when (
            val resolved = XmlIncludeGraphResolver.resolve<FragmentCandidate, Element, Nothing>(
                rootIncludes = rootIncludes,
                candidatesByCanonicalName = candidatesByCanonicalName,
                effectiveDatabaseId = effectiveDatabaseId,
                includesOf = { fragmentNode ->
                    includeRefsOf(
                        fragmentNode.payload.element,
                        fragmentNode.identity.sourceFileId,
                        fragmentNode.identity.namespace,
                    )
                },
            )
        ) {
            is XmlIncludeGraphResolver.ResolutionResult.Resolved -> {
                val targets = resolved.edges.associate { it.include.payload to it.target.payload.element }
                if (targets.isNotEmpty() && !IncludeExpansionBudget(targets).accepts(projectedRoot)) {
                    return FragmentsOutcome.Failed(
                        PreparationFailure(PreparationFailureKind.UNSUPPORTED_SEMANTIC, "xml-include-expansion-budget-exceeded"),
                    )
                }
                FragmentsOutcome.Ready(resolved.visitedFragments.map { it.payload })
            }
            is XmlIncludeGraphResolver.ResolutionResult.Failed ->
                FragmentsOutcome.Failed(mapIncludeFailure(resolved.failure))
        }
    }

    // The resolver visits a shared fragment once, but MyBatis clones it at every use.
    // Walk the selected edges per occurrence before either caller discovery or mapper
    // parsing. Count substituted lengths without constructing the expanded strings.
    private class IncludeExpansionBudget(private val targets: Map<Element, Element>) {
        private var remainingNodes = DynamicOgnlSafetyAdmission.MAX_DYNAMIC_NODES
        private var remainingChars = DynamicOgnlSafetyAdmission.MAX_XML_LENGTH.toLong()

        fun accepts(root: Element): Boolean = visit(root, emptyMap(), 0)

        private fun visit(node: Node, variables: Map<String, Long>, depth: Int): Boolean {
            if (depth > DynamicOgnlSafetyAdmission.MAX_DYNAMIC_DEPTH || --remainingNodes < 0) return false
            if (!charge(node, variables)) return false
            val children = node.childNodes
            for (index in 0 until children.length) {
                if (!visit(children.item(index), variables, depth + 1)) return false
            }
            if (node !is Element || node.tagName != "include") return true
            val fragment = targets[node] ?: return false
            // Dynamic admission copies the inherited properties at each edge.
            remainingNodes -= variables.size
            if (remainingNodes < 0) return false
            val properties = directChildren(node).filter { it.tagName == "property" }
            val local = properties.associate {
                it.getAttribute("name") to expandedLength(it.getAttribute("value"), variables)
            }
            return visit(fragment, if (local.isEmpty()) variables else variables + local, depth + 1)
        }

        private fun charge(node: Node, variables: Map<String, Long>): Boolean {
            remainingChars -= node.nodeName.length
            remainingChars -= expandedLength(node.nodeValue.orEmpty(), variables)
            val attributes = node.attributes ?: return remainingChars >= 0
            for (index in 0 until attributes.length) {
                val attribute = attributes.item(index)
                remainingChars -= attribute.nodeName.length
                remainingChars -= expandedLength(attribute.nodeValue, variables)
                if (remainingChars < 0) return false
            }
            return remainingChars >= 0
        }

        private fun expandedLength(text: String, variables: Map<String, Long>): Long {
            var cost = text.length.toLong()
            if (variables.isEmpty()) return cost
            // Use stock escaping, but never concatenate the replacement payload.
            if ("\${" in text) {
                GenericTokenParser("\${", "}") { key ->
                    if (cost <= remainingChars) cost += variables[key] ?: 0L
                    ""
                }.parse(text)
            }
            return cost
        }
    }

    private fun collectFragmentCandidates(
        parsed: List<ParsedMapper>,
    ): Map<String, List<XmlIncludeGraphResolver.FragmentNode<FragmentCandidate>>> {
        val candidatesByCanonicalName =
            linkedMapOf<String, MutableList<XmlIncludeGraphResolver.FragmentNode<FragmentCandidate>>>()
        parsed.forEach { mapper ->
            directChildren(mapper.document.documentElement)
                .filter { it.tagName == "sql" && it.getAttribute("id").isNotBlank() }
                .forEach { fragment ->
                    val node = XmlIncludeGraphResolver.FragmentNode(
                        identity = XmlIncludeGraphResolver.FragmentIdentity(
                            sourceFileId = mapper.sourceFileId,
                            namespace = mapper.namespace,
                            fragmentId = fragment.getAttribute("id"),
                            databaseId = exactDatabaseId(fragment),
                        ),
                        payload = FragmentCandidate(mapper, fragment),
                    )
                    candidatesByCanonicalName.getOrPut(node.canonicalName) { mutableListOf() }.add(node)
                }
        }
        return candidatesByCanonicalName
    }

    private fun includeRefsOf(
        parent: Element,
        ownerFileId: SourceFileId,
        ownerNamespace: String,
    ): List<XmlIncludeGraphResolver.IncludeRef<Element>> =
        descendantIncludes(parent).map { include ->
            XmlIncludeGraphResolver.IncludeRef(
                refid = include.getAttribute("refid"),
                ownerFileId = ownerFileId,
                ownerNamespace = ownerNamespace,
                payload = include,
            )
        }.toList()

    private fun buildProjectedFragmentDocuments(
        resolvedFragments: List<FragmentCandidate>,
    ): List<ProjectedDocument> = resolvedFragments
        .groupBy { it.mapper.sourceFileId }
        .entries
        .sortedBy { it.key.value }
        .map { (_, fragments) ->
            val mapper = fragments.first().mapper
            val projected = newMapperDocument(mapper.namespace)
            val projectedRootElement = projected.documentElement
            fragments
                .sortedWith(compareBy({ it.element.getAttribute("id") }, { exactDatabaseId(it.element).orEmpty() }))
                .forEach { fragment -> projectedRootElement.appendChild(projected.importNode(fragment.element, true)) }
            ProjectedDocument(mapper.sourceFileId, mapper.sourceRevision, serialize(projected), rootStatementDocument = false)
        }

    private fun buildProjectedRootDocument(
        rootMapper: ParsedMapper,
        projectedRoot: Element,
    ): ProjectedDocument {
        val rootDocument = newMapperDocument(rootMapper.namespace)
        rootDocument.documentElement.appendChild(rootDocument.importNode(projectedRoot, true))
        return ProjectedDocument(
            sourceFileId = rootMapper.sourceFileId,
            sourceRevision = rootMapper.sourceRevision,
            content = serialize(rootDocument),
            rootStatementDocument = true,
        )
    }

    private fun mapIncludeFailure(
        failure: XmlIncludeGraphResolver.ResolutionFailure<FragmentCandidate, Element, Nothing>,
    ): PreparationFailure = when (failure) {
        is XmlIncludeGraphResolver.ResolutionFailure.UnsupportedReference ->
            PreparationFailure(PreparationFailureKind.UNSUPPORTED_SEMANTIC, UNSUPPORTED_REFERENCE)
        is XmlIncludeGraphResolver.ResolutionFailure.MissingFragment,
        is XmlIncludeGraphResolver.ResolutionFailure.AmbiguousFragment,
        -> PreparationFailure(PreparationFailureKind.MYBATIS_PARSE, ROOT_STATEMENT_MISSING)
        is XmlIncludeGraphResolver.ResolutionFailure.DatabaseIdAuthorityUnavailable ->
            PreparationFailure(PreparationFailureKind.UNSUPPORTED_SEMANTIC, DATABASE_ID_AUTHORITY_UNAVAILABLE)
        is XmlIncludeGraphResolver.ResolutionFailure.DatabaseIdMappingUnproven ->
            PreparationFailure(PreparationFailureKind.UNSUPPORTED_SEMANTIC, DATABASE_ID_MAPPING_UNPROVEN)
        is XmlIncludeGraphResolver.ResolutionFailure.DependencyCycle ->
            PreparationFailure(PreparationFailureKind.MYBATIS_PARSE, INCLUDE_CYCLE)
        is XmlIncludeGraphResolver.ResolutionFailure.BudgetExceeded ->
            PreparationFailure(PreparationFailureKind.UNSUPPORTED_SEMANTIC, failure.reason)
        is XmlIncludeGraphResolver.ResolutionFailure.NodeRejected ->
            failure.error
    }

    private fun runtimeMappingFailure(
        documents: List<ProjectedDocument>,
    ): PreparationFailure? {
        for ((_, _, content) in documents) {
            when (val violation = MyBatisParameterMappingCapabilityAdmission.inspectSourceText(content)) {
                null -> Unit
                MyBatisParameterMappingCapabilityAdmission.Violation.OptionBudgetExceeded ->
                    return MyBatisParameterMappingCapabilityAdmission.failureForViolation(violation)
                MyBatisParameterMappingCapabilityAdmission.Violation.CustomTypeHandler,
                MyBatisParameterMappingCapabilityAdmission.Violation.UnsupportedJavaType,
                -> return PreparationFailure(
                    PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                    CLASS_LOADING_UNSUPPORTED,
                )
            }
        }
        return null
    }

    private fun statementRuntimeFailure(statement: Element): PreparationFailure? {
        if (statement.hasAttribute("parameterMap") || statement.hasAttribute("lang")) {
            return PreparationFailure(
                PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                CLASS_LOADING_UNSUPPORTED,
            )
        }
        val parameterType = statement.getAttribute(ATTR_PARAMETER_TYPE)
        if (parameterType != parameterType.trim()) {
            return PreparationFailure(PreparationFailureKind.UNSUPPORTED_SEMANTIC, CLASS_LOADING_UNSUPPORTED)
        }
        if (
            parameterType.isNotEmpty() &&
            !MyBatisParameterMappingCapabilityAdmission.isSafeJavaType(parameterType) &&
            !isNormalizableDtoParameterType(parameterType)
        ) {
            return PreparationFailure(
                PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                CLASS_LOADING_UNSUPPORTED,
            )
        }
        if (descendants(statement).any { it.tagName == "selectKey" }) {
            return PreparationFailure(
                PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                CLASS_LOADING_UNSUPPORTED,
            )
        }
        return null
    }

    private fun normalizeDtoParameterType(projectedRoot: Element): String? {
        if (!projectedRoot.hasAttribute(ATTR_PARAMETER_TYPE)) return null
        val parameterType = projectedRoot.getAttribute(ATTR_PARAMETER_TYPE)
        if (
            parameterType.isNotEmpty() &&
            !MyBatisParameterMappingCapabilityAdmission.isSafeJavaType(parameterType) &&
            isNormalizableDtoParameterType(parameterType)
        ) {
            projectedRoot.setAttribute(ATTR_PARAMETER_TYPE, "map")
            return parameterType
        }
        return null
    }

    internal fun isNormalizableDtoParameterType(parameterType: String): Boolean {
        // The stock JDBC cursor alias is deliberately outside the safe data aliases.
        if (parameterType.equals("ResultSet", ignoreCase = true)) return false
        if (!isValidJavaTypeIdentifier(parameterType)) return false
        if (forbiddenNonJdkFrameworkPrefixes.any { parameterType.startsWith(it) }) return false
        if (isJdkBootOrPlatformType(parameterType)) return false
        return true
    }

    private fun isValidJavaTypeIdentifier(value: String): Boolean {
        if (value.isEmpty() || value.length > MAX_PARAMETER_TYPE_LENGTH) return false
        var segmentIndex = 0
        var segmentStart = true
        for (i in value.indices) {
            val ch = value[i]
            if (ch == '.') {
                if (segmentStart) return false
                segmentIndex++
                segmentStart = true
            } else if (segmentStart) {
                if (!isAsciiIdentifierStart(ch)) return false
                segmentStart = false
            } else {
                val validPart = isAsciiIdentifierPart(ch) || (segmentIndex > 0 && ch == '$')
                if (!validPart) return false
            }
        }
        return !segmentStart
    }

    private fun isAsciiIdentifierStart(ch: Char): Boolean =
        ch in 'A'..'Z' || ch in 'a'..'z' || ch == '_'

    private fun isAsciiIdentifierPart(ch: Char): Boolean =
        isAsciiIdentifierStart(ch) || ch in '0'..'9'

    private fun isJdkBootOrPlatformType(typeName: String): Boolean {
        var dot = typeName.lastIndexOf('.')
        while (dot > 0) {
            if (typeName.substring(0, dot) in bootModulePackages) {
                return true
            }
            dot = typeName.lastIndexOf('.', dot - 1)
        }
        return try {
            Class.forName(typeName, false, ClassLoader.getPlatformClassLoader())
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun exactDatabaseId(element: Element): String? =
        if (element.hasAttribute("databaseId")) element.getAttribute("databaseId") else null

    private fun securityFailure(content: String): PreparationFailure? {
        if (content.contains("<!ENTITY", ignoreCase = true)) {
            return PreparationFailure(
                PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                EXTERNAL_ENTITY_UNSUPPORTED,
            )
        }
        val doctypeCount = Regex("(?i)<!DOCTYPE\\b").findAll(content).count()
        if (doctypeCount > 1 || (doctypeCount == 1 && !safeMapperDoctype.containsMatchIn(content))) {
            return PreparationFailure(
                PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                EXTERNAL_ENTITY_UNSUPPORTED,
            )
        }
        return null
    }

    private fun parse(content: String): Document {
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
        return ByteArrayInputStream(content.toByteArray(StandardCharsets.UTF_8)).use(builder::parse)
    }

    private fun newMapperDocument(namespace: String): Document {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
        }
        val document = factory.newDocumentBuilder().newDocument()
        val mapper = document.createElement("mapper")
        mapper.setAttribute("namespace", namespace)
        document.appendChild(mapper)
        return document
    }

    private fun serialize(document: Document): String {
        val factory = TransformerFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "")
        }
        val transformer = factory.newTransformer().apply {
            setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes")
            setOutputProperty(OutputKeys.INDENT, "no")
        }
        val body = StringWriter().also { writer ->
            transformer.transform(DOMSource(document.documentElement), StreamResult(writer))
        }.toString()
        return XML_DECLARATION + "\n" + MAPPER_DOCTYPE + "\n" + body
    }

    private fun directChildren(parent: Element): List<Element> =
        buildList {
            var child: Node? = parent.firstChild
            while (child != null) {
                if (child.nodeType == Node.ELEMENT_NODE) add(child as Element)
                child = child.nextSibling
            }
        }

    private fun descendants(parent: Element): Sequence<Element> = sequence {
        val stack = ArrayDeque<Node>()
        var child: Node? = parent.firstChild
        while (child != null) {
            stack.addLast(child)
            child = child.nextSibling
        }
        while (stack.isNotEmpty()) {
            val node = stack.removeFirst()
            if (node.nodeType == Node.ELEMENT_NODE) {
                val element = node as Element
                yield(element)
                var nested: Node? = element.firstChild
                while (nested != null) {
                    stack.addLast(nested)
                    nested = nested.nextSibling
                }
            }
        }
    }

    private fun descendantIncludes(parent: Element): Sequence<Element> =
        descendants(parent).filter { it.tagName == "include" }

    private fun elementName(kind: StatementKind): String = when (kind) {
        StatementKind.SELECT -> "select"
        StatementKind.INSERT -> "insert"
        StatementKind.UPDATE -> "update"
        StatementKind.DELETE -> "delete"
    }

    private fun failed(kind: PreparationFailureKind, code: String): Result.Failed =
        Result.Failed(PreparationFailure(kind, code))

    private data class ParsedMapper(
        val sourceFileId: SourceFileId,
        val sourceRevision: SourceRevision,
        val namespace: String,
        val document: Document,
    )

    private data class FragmentCandidate(
        val mapper: ParsedMapper,
        val element: Element,
    )
}
