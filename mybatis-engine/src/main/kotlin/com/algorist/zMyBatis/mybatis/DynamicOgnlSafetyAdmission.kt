package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.input.InputScalarType
import com.algorist.zMyBatis.core.preparation.MyBatisPreparationRequest
import com.algorist.zMyBatis.core.preparation.PreparationFailure
import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import java.util.ArrayDeque
import java.util.Properties
import org.apache.ibatis.builder.BuilderException
import org.apache.ibatis.builder.xml.XMLMapperEntityResolver
import org.apache.ibatis.parsing.GenericTokenParser
import org.apache.ibatis.parsing.PropertyParser
import org.apache.ibatis.parsing.XNode
import org.apache.ibatis.parsing.XPathParser
import org.w3c.dom.Element
import org.w3c.dom.Node

/**
 * Defense Layer 1 OGNL preflight.
 *
 * Walks all DOM mixed-content text and CDATA nodes (never relying on `XNode.getStringBody()`,
 * which stops at the first text/CDATA child) and extracts `${...}` via stock MyBatis'
 * [GenericTokenParser] so `\}` escaping matches MyBatis 3.6.0 exactly.
 */
internal object DynamicOgnlSafetyAdmission {
    private const val UNSUPPORTED = "mybatis-ognl-runtime-capability-unsupported"
    private const val ENUM_RELATIONAL_COMPARISON_UNSUPPORTED =
        "mybatis-enum-relational-comparison-unsupported"
    private const val ENUM_MAP_KEY_UNSUPPORTED =
        "mybatis-enum-map-key-unsupported"
    private const val ENUM_STRING_COERCION_UNSUPPORTED =
        "mybatis-enum-string-coercion-unsupported"
    private const val MALFORMED = "mybatis-ognl-expression-malformed"
    private const val SCRIPT_MALFORMED = "mybatis-dynamic-script-malformed"
    private const val INVARIANT = "mybatis-ognl-safety-invariant"
    private const val DATABASE_ID_AUTHORITY_UNAVAILABLE = "mybatis-database-id-authority-unavailable"
    private const val MAX_XML_LENGTH = 2 * 1024 * 1024
    private const val MAX_DYNAMIC_NODES = 65_536
    private const val MAX_DYNAMIC_DEPTH = 128
    private const val PARAM_CONTEXT = "_parameter"
    private const val VALUE_CONTEXT = "value"
    private const val REASON_SCRIPT_DEPTH = "DynamicScript[depth]"
    private val rawOpen = String(charArrayOf('$', '{'))
    private val reservedBindNames = setOf(PARAM_CONTEXT, "_databaseId")
    private val statementElementNames = setOf("select", "insert", "update", "delete")

    data class EnumRelationalContext(
        val enumRootIdentifiers: Set<String> = emptySet(),
        val singleDirectEnum: Boolean = false,
        val hasParameterMap: Boolean = false,
        val customToStringEnumRootIdentifiers: Set<String> = emptySet(),
        val singleDirectCustomToStringEnum: Boolean = false,
    ) {
        val hasEnums: Boolean
            get() = singleDirectEnum || enumRootIdentifiers.isNotEmpty()

        internal fun initialTrackingState(): IsolatedOgnlAstAdmission.EnumTrackingState =
            IsolatedOgnlAstAdmission.EnumTrackingState(
                enumIdentifiers = enumRootIdentifiers,
                paramMapAliases = if (hasParameterMap) setOf(PARAM_CONTEXT) else emptySet(),
                paramMapEnumProperties = if (hasParameterMap) enumRootIdentifiers else emptySet(),
                singleDirectEnum = singleDirectEnum,
                nonEnumBindNames = emptySet(),
            )

        internal fun initialCustomToStringTrackingState(): IsolatedOgnlAstAdmission.EnumTrackingState =
            if (!singleDirectCustomToStringEnum && customToStringEnumRootIdentifiers.isEmpty()) {
                IsolatedOgnlAstAdmission.EnumTrackingState()
            } else {
                IsolatedOgnlAstAdmission.EnumTrackingState(
                    enumIdentifiers = customToStringEnumRootIdentifiers,
                    paramMapAliases = if (hasParameterMap) setOf(PARAM_CONTEXT) else emptySet(),
                    paramMapEnumProperties = if (hasParameterMap) customToStringEnumRootIdentifiers else emptySet(),
                    singleDirectEnum = singleDirectCustomToStringEnum,
                    nonEnumBindNames = emptySet(),
                )
            }

        companion object {
            val NONE = EnumRelationalContext()

            fun fromRequest(request: MyBatisPreparationRequest): EnumRelationalContext {
                val requirements = request.parameterContract.requirements
                val enumRequirements = requirements.filter { it.expectedType.scalarType == InputScalarType.ENUM }
                if (enumRequirements.isEmpty()) return NONE

                val enumRequirementIds = enumRequirements.mapTo(HashSet()) { it.id }
                val customToStringRequirementIds = enumRequirements
                    .asSequence()
                    .filter { it.expectedType.enumOverridesToString }
                    .mapTo(HashSet()) { it.id }

                val aliases = request.parameterContract.aliases
                    .asSequence()
                    .filter { it.requirementId in enumRequirementIds }
                    .map { it.name }
                    .toMutableSet()
                val customToStringAliases = request.parameterContract.aliases
                    .asSequence()
                    .filter { it.requirementId in customToStringRequirementIds }
                    .map { it.name }
                    .toMutableSet()

                val singleDirectEnum = requirements.size == 1 &&
                    requirements.single().id in enumRequirementIds &&
                    request.parameterContract.aliases.isEmpty()
                val singleDirectCustomToStringEnum = singleDirectEnum &&
                    requirements.single().id in customToStringRequirementIds
                if (singleDirectEnum) {
                    aliases += PARAM_CONTEXT
                    aliases += VALUE_CONTEXT
                }
                if (singleDirectCustomToStringEnum) {
                    customToStringAliases += PARAM_CONTEXT
                    customToStringAliases += VALUE_CONTEXT
                }

                return EnumRelationalContext(
                    enumRootIdentifiers = aliases,
                    singleDirectEnum = singleDirectEnum,
                    hasParameterMap = !singleDirectEnum && request.parameterContract.aliases.isNotEmpty(),
                    customToStringEnumRootIdentifiers = customToStringAliases,
                    singleDirectCustomToStringEnum = singleDirectCustomToStringEnum,
                )
            }
        }
    }

    fun failureForScript(
        script: String,
        databaseIdAvailable: Boolean = true,
        enumContext: EnumRelationalContext = EnumRelationalContext.NONE,
    ): PreparationFailure? =
        inspectDocuments(listOf(script), "/script", databaseIdAvailable, enumContext)

    fun failureForMapperDocuments(
        contents: List<String>,
        databaseIdAvailable: Boolean = true,
        enumContext: EnumRelationalContext = EnumRelationalContext.NONE,
    ): PreparationFailure? =
        inspectDocuments(contents, "/mapper", databaseIdAvailable, enumContext)

    fun failureForExpressions(
        expressions: List<String>,
        databaseIdAvailable: Boolean = true,
        enumContext: EnumRelationalContext = EnumRelationalContext.NONE,
    ): PreparationFailure? =
        inspectExpressions(expressions, databaseIdAvailable, enumContext)

    /**
     * Extracts `${...}` expressions from raw text using stock MyBatis [GenericTokenParser],
     * matching `TextSqlNode`'s `\}` escape semantics.
     */
    fun extractRawExpressions(text: String): List<String> {
        if (rawOpen !in text) return emptyList()
        val extracted = mutableListOf<String>()
        GenericTokenParser(rawOpen, "}") { content ->
            val trimmed = content.trim()
            if (trimmed.isNotEmpty()) {
                extracted += trimmed
            }
            ""
        }.parse(text)
        return extracted
    }

    private fun inspectDocuments(
        contents: List<String>,
        rootPath: String,
        databaseIdAvailable: Boolean,
        enumContext: EnumRelationalContext,
    ): PreparationFailure? {
        val expressions = mutableListOf<String>()
        val parsedRoots = mutableListOf<XNode>()
        for (content in contents) {
            val root = when (val parsed = parseRootNode(content, rootPath)) {
                is ParseRootOutcome.Ready -> parsed.node
                is ParseRootOutcome.Failed -> return parsed.failure
            }
            parsedRoots += root
            collectExpressionsFromRoot(root, expressions)?.let { return it }
        }

        inspectCapabilitiesAndDatabaseId(expressions, databaseIdAvailable)?.let { return it }

        if (enumContext.hasEnums) {
            inspectDocumentsForEnumRelationalComparisons(parsedRoots, rootPath, enumContext)?.let { return it }
        }
        return null
    }

    private sealed interface ParseRootOutcome {
        data class Ready(val node: XNode) : ParseRootOutcome
        data class Failed(val failure: PreparationFailure) : ParseRootOutcome
    }

    private fun parseRootNode(content: String, rootPath: String): ParseRootOutcome {
        if (content.length > MAX_XML_LENGTH) {
            return ParseRootOutcome.Failed(unsupported("DynamicScript[length]"))
        }
        return try {
            readXmlRoot(content, rootPath)
        } catch (_: StackOverflowError) {
            ParseRootOutcome.Failed(unsupported("DynamicScript[parser-depth]"))
        }
    }

    private fun readXmlRoot(content: String, rootPath: String): ParseRootOutcome {
        val root = try {
            XPathParser(content, false, null, XMLMapperEntityResolver()).evalNode(rootPath)
        } catch (failure: BuilderException) {
            val prepFailure = if (isParserDepthLimitFailure(failure)) {
                unsupported(REASON_SCRIPT_DEPTH)
            } else {
                PreparationFailure(
                    PreparationFailureKind.MYBATIS_PARSE,
                    SCRIPT_MALFORMED,
                    diagnosticType = failure.javaClass.name,
                )
            }
            return ParseRootOutcome.Failed(prepFailure)
        }
        if (root == null) {
            return ParseRootOutcome.Failed(PreparationFailure(PreparationFailureKind.MYBATIS_PARSE, SCRIPT_MALFORMED))
        }
        return ParseRootOutcome.Ready(root)
    }

    private fun collectExpressionsFromRoot(
        root: XNode,
        expressions: MutableList<String>,
    ): PreparationFailure? {
        val pending = ArrayDeque<Pair<XNode, Int>>()
        pending.addLast(root to 0)
        var visited = 0
        while (pending.isNotEmpty()) {
            if (++visited > MAX_DYNAMIC_NODES) return unsupported("DynamicScript[node-budget]")
            val (node, depth) = pending.removeLast()
            if (depth > MAX_DYNAMIC_DEPTH) return unsupported(REASON_SCRIPT_DEPTH)
            collectNodeExpressions(node, expressions)?.let { return it }
            val children = node.children
            for (index in children.indices.reversed()) {
                pending.addLast(children[index] to depth + 1)
            }
        }
        return null
    }

    private fun collectNodeExpressions(
        node: XNode,
        expressions: MutableList<String>,
    ): PreparationFailure? {
        when (node.name) {
            "if", "when" -> node.getStringAttribute("test")?.let(expressions::add)
            "foreach" -> node.getStringAttribute("collection")?.let(expressions::add)
            "bind" -> {
                val name = node.getStringAttribute("name")
                if (name in reservedBindNames) return unsupported("Bind[reserved-context]")
                node.getStringAttribute(VALUE_CONTEXT)?.let(expressions::add)
            }
        }

        // Walk every DOM child text/CDATA node directly (XMLScriptBuilder.parseDynamicTags
        // visits all TEXT_NODE and CDATA_SECTION_NODE children, whereas XNode.getStringBody()
        // stops at the first one).
        val domChildren = node.node.childNodes
        for (index in 0 until domChildren.length) {
            val domChild = domChildren.item(index)
            if (domChild.nodeType == Node.TEXT_NODE || domChild.nodeType == Node.CDATA_SECTION_NODE) {
                val text = domChild.nodeValue
                if (!text.isNullOrEmpty()) {
                    expressions += extractRawExpressions(text)
                }
            }
        }
        return null
    }

    private fun inspectExpressions(
        expressions: List<String>,
        databaseIdAvailable: Boolean,
        enumContext: EnumRelationalContext,
    ): PreparationFailure? {
        inspectCapabilitiesAndDatabaseId(expressions, databaseIdAvailable)?.let { return it }
        if (enumContext.hasEnums) {
            return inspectEnumRelationalExpressions(
                expressions = expressions.distinct(),
                state = WalkTrackingState.from(enumContext),
            )
        }
        return null
    }

    private fun inspectCapabilitiesAndDatabaseId(
        expressions: List<String>,
        databaseIdAvailable: Boolean,
    ): PreparationFailure? {
        val distinct = expressions.distinct()
        if (!databaseIdAvailable && distinct.any(::referencesDatabaseId)) {
            return PreparationFailure(
                PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                DATABASE_ID_AUTHORITY_UNAVAILABLE,
            )
        }
        return when (val result = IsolatedOgnlAstAdmission.inspectCapabilities(distinct)) {
            IsolatedOgnlAstAdmission.Result.Admitted -> null
            is IsolatedOgnlAstAdmission.Result.Unsupported -> unsupported(result.nodeType)
            is IsolatedOgnlAstAdmission.Result.Malformed -> PreparationFailure(
                PreparationFailureKind.OGNL,
                MALFORMED,
                diagnosticType = result.diagnosticType,
            )
            is IsolatedOgnlAstAdmission.Result.Invariant -> PreparationFailure(
                PreparationFailureKind.PREPARATION_INVARIANT,
                INVARIANT,
                diagnosticType = result.diagnosticType,
            )
            is IsolatedOgnlAstAdmission.Result.UnprovenProperty ->
                error("capability-only OGNL inspection cannot produce caller-property admission failures")
        }
    }

    private fun inspectEnumRelationalExpressions(
        expressions: List<String>,
        state: WalkTrackingState,
    ): PreparationFailure? {
        if ((!state.allEnums.hasEnums && !state.customToStringEnums.hasEnums) || expressions.isEmpty()) {
            return null
        }
        return when (
            val result = IsolatedOgnlAstAdmission.inspectEnumRelationalComparisons(
                expressions = expressions,
                state = state.allEnums,
                customToStringState = state.customToStringEnums,
            )
        ) {
            IsolatedOgnlAstAdmission.Result.Admitted -> null
            is IsolatedOgnlAstAdmission.Result.Unsupported -> PreparationFailure(
                PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                when {
                    result.nodeType == IsolatedOgnlAstAdmission.ENUM_KEYED_MAP_NODE ->
                        ENUM_MAP_KEY_UNSUPPORTED
                    result.nodeType.startsWith(IsolatedOgnlAstAdmission.ENUM_STRING_COERCION_NODE_PREFIX) ->
                        ENUM_STRING_COERCION_UNSUPPORTED
                    else -> ENUM_RELATIONAL_COMPARISON_UNSUPPORTED
                },
                bindingProperty = result.nodeType,
            )
            is IsolatedOgnlAstAdmission.Result.Malformed -> PreparationFailure(
                PreparationFailureKind.OGNL,
                MALFORMED,
                diagnosticType = result.diagnosticType,
            )
            is IsolatedOgnlAstAdmission.Result.Invariant -> PreparationFailure(
                PreparationFailureKind.PREPARATION_INVARIANT,
                INVARIANT,
                diagnosticType = result.diagnosticType,
            )
            is IsolatedOgnlAstAdmission.Result.UnprovenProperty ->
                error("enum relational OGNL inspection cannot produce caller-property admission failures")
        }
    }

    private data class WalkTrackingState(
        val allEnums: IsolatedOgnlAstAdmission.EnumTrackingState,
        val customToStringEnums: IsolatedOgnlAstAdmission.EnumTrackingState,
    ) {
        fun join(other: WalkTrackingState): WalkTrackingState = WalkTrackingState(
            allEnums = allEnums.join(other.allEnums),
            customToStringEnums = customToStringEnums.join(other.customToStringEnums),
        )

        fun withBind(name: String, expr: String): WalkTrackingState = WalkTrackingState(
            allEnums = allEnums.withBinding(
                name,
                IsolatedOgnlAstAdmission.classifyEnumExpression(expr, allEnums),
            ),
            customToStringEnums = if (customToStringEnums.hasEnums) {
                customToStringEnums.withBinding(
                    name,
                    IsolatedOgnlAstAdmission.classifyEnumExpression(expr, customToStringEnums),
                )
            } else {
                customToStringEnums
            },
        )

        fun withForeach(
            collection: String,
            indexName: String,
            itemName: String,
        ): WalkTrackingState = WalkTrackingState(
            allEnums = bindForeachState(allEnums, collection, indexName, itemName),
            customToStringEnums = if (customToStringEnums.hasEnums) {
                bindForeachState(customToStringEnums, collection, indexName, itemName)
            } else {
                customToStringEnums
            },
        )

        companion object {
            fun from(context: EnumRelationalContext): WalkTrackingState = WalkTrackingState(
                allEnums = context.initialTrackingState(),
                customToStringEnums = context.initialCustomToStringTrackingState(),
            )

            private fun bindForeachState(
                state: IsolatedOgnlAstAdmission.EnumTrackingState,
                collection: String,
                indexName: String,
                itemName: String,
            ): IsolatedOgnlAstAdmission.EnumTrackingState {
                val classification = if (collection.isNotBlank()) {
                    IsolatedOgnlAstAdmission.classifyEnumExpression(collection, state)
                } else {
                    IsolatedOgnlAstAdmission.EnumExpressionClassification.NONE
                }
                var iterState = state
                if (indexName.isNotEmpty()) {
                    // Maps with enum-tainted keys are rejected fail-closed at ASTMap construction,
                    // so foreach index variables are always non-enum (integer list indices or
                    // non-enum map keys).
                    iterState = iterState.withBinding(
                        indexName,
                        IsolatedOgnlAstAdmission.EnumExpressionClassification.NONE,
                    )
                }
                if (itemName.isNotEmpty()) {
                    val itemClassification = IsolatedOgnlAstAdmission.EnumExpressionClassification(
                        mayEvaluateToEnum = classification.mayYieldEnumElements(state),
                        mayEvaluateToParamMap = false,
                        mayBeEnumContainer = classification.mayBeEnumContainer,
                    )
                    iterState = iterState.withBinding(itemName, itemClassification)
                }
                return iterState
            }
        }
    }

    private data class FragmentEntry(
        val namespace: String,
        val element: Element,
    )

    private class FragmentIndex(
        val byCanonical: Map<String, List<FragmentEntry>>,
        val byLocalId: Map<String, List<FragmentEntry>>,
    ) {
        fun resolve(refid: String, currentNamespace: String): List<FragmentEntry> {
            byCanonical[refid]?.let { return it }
            if (currentNamespace.isNotBlank() && '.' !in refid) {
                byCanonical["$currentNamespace.$refid"]?.let { return it }
            }
            return byLocalId[refid].orEmpty()
        }
    }

    private sealed interface WalkOutcome {
        data class Ok(val state: WalkTrackingState) : WalkOutcome
        data class Failed(val failure: PreparationFailure) : WalkOutcome
    }

    private class WalkBudget(private var visited: Int = 0) {
        fun exceedOnVisit(): Boolean = ++visited > MAX_DYNAMIC_NODES
    }

    private fun inspectDocumentsForEnumRelationalComparisons(
        parsedRoots: List<XNode>,
        rootPath: String,
        enumContext: EnumRelationalContext,
    ): PreparationFailure? {
        val initialState = WalkTrackingState.from(enumContext)
        val budget = WalkBudget()
        if (rootPath == "/script") {
            val emptyIndex = FragmentIndex(emptyMap(), emptyMap())
            return inspectRootsForEnumComparisons(parsedRoots, emptyIndex, initialState, budget)
        }

        val (byCanonical, fragmentIndex, statements) = indexFragmentsAndStatements(parsedRoots)
        if (statements.isEmpty()) {
            // Standalone fragment-only input (e.g. direct unit tests): inspect fragments directly.
            return inspectStandaloneFragmentEntries(byCanonical, fragmentIndex, initialState, budget)
        }
        for ((namespace, statement) in statements) {
            walkElementChildrenFailure(statement, namespace, fragmentIndex, initialState, budget)
                ?.let { return it }
        }
        return null
    }

    private data class IndexedMapperDocuments(
        val byCanonical: Map<String, List<FragmentEntry>>,
        val fragmentIndex: FragmentIndex,
        val statements: List<Pair<String, Element>>,
    )

    private fun indexFragmentsAndStatements(parsedRoots: List<XNode>): IndexedMapperDocuments {
        val byCanonical = linkedMapOf<String, MutableList<FragmentEntry>>()
        val byLocalId = linkedMapOf<String, MutableList<FragmentEntry>>()
        val statements = mutableListOf<Pair<String, Element>>()
        for (root in parsedRoots) {
            val mapperElement = root.node as? Element ?: continue
            indexMapperChildren(mapperElement, byCanonical, byLocalId, statements)
        }
        return IndexedMapperDocuments(byCanonical, FragmentIndex(byCanonical, byLocalId), statements)
    }

    private fun indexMapperChildren(
        mapperElement: Element,
        byCanonical: MutableMap<String, MutableList<FragmentEntry>>,
        byLocalId: MutableMap<String, MutableList<FragmentEntry>>,
        statements: MutableList<Pair<String, Element>>,
    ) {
        val namespace = mapperElement.getAttribute("namespace")
        val children = mapperElement.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            when {
                child.tagName == "sql" -> registerFragmentEntry(namespace, child, byCanonical, byLocalId)
                child.tagName in statementElementNames -> statements += namespace to child
            }
        }
    }

    private fun registerFragmentEntry(
        namespace: String,
        child: Element,
        byCanonical: MutableMap<String, MutableList<FragmentEntry>>,
        byLocalId: MutableMap<String, MutableList<FragmentEntry>>,
    ) {
        val id = child.getAttribute("id")
        if (id.isBlank()) return
        val entry = FragmentEntry(namespace, child)
        val canonical = if (namespace.isNotBlank()) "$namespace.$id" else id
        byCanonical.getOrPut(canonical) { mutableListOf() }.add(entry)
        byLocalId.getOrPut(id) { mutableListOf() }.add(entry)
    }

    private fun inspectRootsForEnumComparisons(
        parsedRoots: List<XNode>,
        fragmentIndex: FragmentIndex,
        initialState: WalkTrackingState,
        budget: WalkBudget,
    ): PreparationFailure? {
        for (root in parsedRoots) {
            val element = root.node as? Element ?: continue
            walkElementChildrenFailure(element, "", fragmentIndex, initialState, budget)
                ?.let { return it }
        }
        return null
    }

    private fun inspectStandaloneFragmentEntries(
        byCanonical: Map<String, List<FragmentEntry>>,
        fragmentIndex: FragmentIndex,
        initialState: WalkTrackingState,
        budget: WalkBudget,
    ): PreparationFailure? {
        for (entries in byCanonical.values) {
            for (entry in entries) {
                walkElementChildrenFailure(entry.element, entry.namespace, fragmentIndex, initialState, budget)
                    ?.let { return it }
            }
        }
        return null
    }

    private fun walkElementChildrenFailure(
        element: Element,
        namespace: String,
        fragmentIndex: FragmentIndex,
        initialState: WalkTrackingState,
        budget: WalkBudget,
    ): PreparationFailure? = when (
        val outcome = walkChildren(element, namespace, fragmentIndex, Properties(), initialState, 0, budget)
    ) {
        is WalkOutcome.Ok -> null
        is WalkOutcome.Failed -> outcome.failure
    }

    private fun walkChildren(
        parent: Element,
        namespace: String,
        fragmentIndex: FragmentIndex,
        includeProps: Properties,
        initialState: WalkTrackingState,
        depth: Int,
        budget: WalkBudget,
    ): WalkOutcome {
        if (depth > MAX_DYNAMIC_DEPTH) {
            return WalkOutcome.Failed(unsupported("DynamicScript[depth]"))
        }
        var currentState = initialState
        val children = parent.childNodes
        for (i in 0 until children.length) {
            if (budget.exceedOnVisit()) {
                return WalkOutcome.Failed(unsupported("DynamicScript[node-budget]"))
            }
            val child = children.item(i)
            when (child.nodeType) {
                Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> {
                    val raw = child.nodeValue
                    if (!raw.isNullOrEmpty()) {
                        val text = applyIncludeProperties(raw, includeProps)
                        val rawExprs = extractRawExpressions(text)
                        inspectEnumRelationalExpressions(rawExprs, currentState)?.let {
                            return WalkOutcome.Failed(it)
                        }
                    }
                }
                Node.ELEMENT_NODE -> {
                    val element = child as Element
                    when (
                        val outcome = walkElement(
                            element,
                            namespace,
                            fragmentIndex,
                            includeProps,
                            currentState,
                            depth + 1,
                            budget,
                        )
                    ) {
                        is WalkOutcome.Ok -> currentState = outcome.state
                        is WalkOutcome.Failed -> return outcome
                    }
                }
            }
        }
        return WalkOutcome.Ok(currentState)
    }

    private fun walkElement(
        element: Element,
        namespace: String,
        fragmentIndex: FragmentIndex,
        includeProps: Properties,
        state: WalkTrackingState,
        depth: Int,
        budget: WalkBudget,
    ): WalkOutcome {
        if (depth > MAX_DYNAMIC_DEPTH) {
            return WalkOutcome.Failed(unsupported(REASON_SCRIPT_DEPTH))
        }
        return when (element.tagName) {
            "bind" -> walkBindElement(element, includeProps, state)
            "if" -> walkIfElement(element, namespace, fragmentIndex, includeProps, state, depth, budget)
            "choose" -> walkChooseElement(element, namespace, fragmentIndex, includeProps, state, depth, budget)
            "trim", "where", "set" -> walkTrimElement(element, namespace, fragmentIndex, includeProps, state, depth, budget)
            "foreach" -> walkForeachElement(element, namespace, fragmentIndex, includeProps, state, depth, budget)
            "include" -> walkIncludeElement(element, namespace, fragmentIndex, includeProps, state, depth, budget)
            else -> walkChildren(element, namespace, fragmentIndex, includeProps, state, depth + 1, budget)
        }
    }

    private fun walkBindElement(
        element: Element,
        includeProps: Properties,
        state: WalkTrackingState,
    ): WalkOutcome {
        val name = applyIncludeProperties(element.getAttribute("name"), includeProps).trim()
        if (name in reservedBindNames) {
            return WalkOutcome.Failed(unsupported("Bind[reserved-context]"))
        }
        val rawValue = element.getAttribute(VALUE_CONTEXT)
        if (rawValue.isNullOrEmpty()) return WalkOutcome.Ok(state)
        val expr = applyIncludeProperties(rawValue, includeProps)
        inspectEnumRelationalExpressions(listOf(expr), state)?.let { return WalkOutcome.Failed(it) }
        return WalkOutcome.Ok(if (name.isEmpty()) state else state.withBind(name, expr))
    }

    private fun walkIfElement(
        element: Element,
        namespace: String,
        fragmentIndex: FragmentIndex,
        includeProps: Properties,
        state: WalkTrackingState,
        depth: Int,
        budget: WalkBudget,
    ): WalkOutcome {
        inspectAttributeExpression(element, "test", includeProps, state)?.let { return WalkOutcome.Failed(it) }
        return when (val branch = walkChildren(element, namespace, fragmentIndex, includeProps, state, depth + 1, budget)) {
            is WalkOutcome.Ok -> WalkOutcome.Ok(state.join(branch.state))
            is WalkOutcome.Failed -> branch
        }
    }

    private fun walkChooseElement(
        element: Element,
        namespace: String,
        fragmentIndex: FragmentIndex,
        includeProps: Properties,
        state: WalkTrackingState,
        depth: Int,
        budget: WalkBudget,
    ): WalkOutcome {
        val branchStates = mutableListOf<WalkTrackingState>()
        var hasOtherwise = false
        val children = element.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            if (child.tagName != "when" && child.tagName != "otherwise") continue
            if (child.tagName == "otherwise") hasOtherwise = true
            when (val branch = walkChooseChild(child, namespace, fragmentIndex, includeProps, state, depth, budget)) {
                is WalkOutcome.Ok -> branchStates += branch.state
                is WalkOutcome.Failed -> return branch
            }
        }
        if (!hasOtherwise) branchStates += state
        val merged = if (branchStates.isEmpty()) state else branchStates.reduce(WalkTrackingState::join)
        return WalkOutcome.Ok(merged)
    }

    private fun walkChooseChild(
        child: Element,
        namespace: String,
        fragmentIndex: FragmentIndex,
        includeProps: Properties,
        state: WalkTrackingState,
        depth: Int,
        budget: WalkBudget,
    ): WalkOutcome {
        if (child.tagName == "when") {
            inspectAttributeExpression(child, "test", includeProps, state)?.let { return WalkOutcome.Failed(it) }
        }
        return walkChildren(child, namespace, fragmentIndex, includeProps, state, depth + 1, budget)
    }

    private fun walkTrimElement(
        element: Element,
        namespace: String,
        fragmentIndex: FragmentIndex,
        includeProps: Properties,
        state: WalkTrackingState,
        depth: Int,
        budget: WalkBudget,
    ): WalkOutcome =
        // In MyBatis 3.6.0, TrimSqlNode$FilteredDynamicContext copies bindings into a child
        // ContextMap so <bind> declarations inside <trim>/<where>/<set> never escape to the
        // enclosing context.
        when (val inner = walkChildren(element, namespace, fragmentIndex, includeProps, state, depth + 1, budget)) {
            is WalkOutcome.Ok -> WalkOutcome.Ok(state)
            is WalkOutcome.Failed -> inner
        }

    private fun walkForeachElement(
        element: Element,
        namespace: String,
        fragmentIndex: FragmentIndex,
        includeProps: Properties,
        state: WalkTrackingState,
        depth: Int,
        budget: WalkBudget,
    ): WalkOutcome {
        val collection = applyIncludeProperties(element.getAttribute("collection"), includeProps)
        if (collection.isNotBlank()) {
            inspectEnumRelationalExpressions(listOf(collection), state)?.let { return WalkOutcome.Failed(it) }
        }
        val indexName = applyIncludeProperties(element.getAttribute("index"), includeProps).trim()
        val itemName = applyIncludeProperties(element.getAttribute("item"), includeProps).trim()
        val iterState = state.withForeach(collection, indexName, itemName)
        return when (val inner = walkChildren(element, namespace, fragmentIndex, includeProps, iterState, depth + 1, budget)) {
            is WalkOutcome.Ok -> WalkOutcome.Ok(state)
            is WalkOutcome.Failed -> inner
        }
    }

    private fun walkIncludeElement(
        element: Element,
        namespace: String,
        fragmentIndex: FragmentIndex,
        includeProps: Properties,
        state: WalkTrackingState,
        depth: Int,
        budget: WalkBudget,
    ): WalkOutcome {
        val refid = applyIncludeProperties(element.getAttribute("refid"), includeProps)
        if (refid.isBlank()) return WalkOutcome.Ok(state)
        val mergedProps = mergeIncludeProperties(element, includeProps)
        val targets = fragmentIndex.resolve(refid, namespace)
        if (targets.isEmpty()) return WalkOutcome.Ok(state)
        return walkIncludeTargets(targets, fragmentIndex, mergedProps, state, depth, budget)
    }

    private fun mergeIncludeProperties(element: Element, includeProps: Properties): Properties =
        Properties().apply {
            putAll(includeProps)
            val children = element.childNodes
            for (i in 0 until children.length) {
                val prop = children.item(i) as? Element ?: continue
                if (prop.tagName != "property") continue
                val propName = applyIncludeProperties(prop.getAttribute("name"), includeProps)
                if (propName.isNotEmpty()) {
                    setProperty(propName, applyIncludeProperties(prop.getAttribute(VALUE_CONTEXT), includeProps))
                }
            }
        }

    private fun walkIncludeTargets(
        targets: List<FragmentEntry>,
        fragmentIndex: FragmentIndex,
        mergedProps: Properties,
        state: WalkTrackingState,
        depth: Int,
        budget: WalkBudget,
    ): WalkOutcome {
        if (targets.size == 1) {
            val target = targets.single()
            return walkChildren(target.element, target.namespace, fragmentIndex, mergedProps, state, depth + 1, budget)
        }
        val states = mutableListOf<WalkTrackingState>()
        for (target in targets) {
            when (val branch = walkChildren(target.element, target.namespace, fragmentIndex, mergedProps, state, depth + 1, budget)) {
                is WalkOutcome.Ok -> states += branch.state
                is WalkOutcome.Failed -> return branch
            }
        }
        return WalkOutcome.Ok(states.reduce(WalkTrackingState::join))
    }

    private fun inspectAttributeExpression(
        element: Element,
        attributeName: String,
        includeProps: Properties,
        state: WalkTrackingState,
    ): PreparationFailure? {
        val expression = applyIncludeProperties(element.getAttribute(attributeName), includeProps)
        return if (expression.isNotBlank()) inspectEnumRelationalExpressions(listOf(expression), state) else null
    }

    private fun applyIncludeProperties(text: String, includeProps: Properties): String =
        if (includeProps.isEmpty || rawOpen !in text) text else PropertyParser.parse(text, includeProps)

    private fun isParserDepthLimitFailure(failure: BuilderException): Boolean =
        generateSequence<Throwable>(failure) { it.cause }
            .mapNotNull { it.message }
            .any { message ->
                message.contains("maxElementDepth", ignoreCase = true) ||
                    (
                        message.contains("depth", ignoreCase = true) &&
                            message.contains("exceeds the limit", ignoreCase = true)
                    )
            }

    private fun referencesDatabaseId(expression: String): Boolean {
        val roots = StaticOgnlAstParser.extractRootIdentifiers(expression) ?: return false
        return "_databaseId" in roots
    }

    private fun unsupported(capability: String): PreparationFailure = PreparationFailure(
        PreparationFailureKind.UNSUPPORTED_SEMANTIC,
        UNSUPPORTED,
        bindingProperty = capability,
    )
}
