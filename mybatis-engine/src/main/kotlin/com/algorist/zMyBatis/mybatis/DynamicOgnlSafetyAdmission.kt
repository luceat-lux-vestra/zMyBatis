package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.input.InputScalarType
import com.algorist.zMyBatis.core.preparation.MyBatisPreparationRequest
import com.algorist.zMyBatis.core.preparation.PreparationFailure
import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import java.util.ArrayDeque
import org.apache.ibatis.builder.xml.XMLMapperEntityResolver
import org.apache.ibatis.parsing.GenericTokenParser
import org.apache.ibatis.parsing.XNode
import org.apache.ibatis.parsing.XPathParser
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
    private const val MALFORMED = "mybatis-ognl-expression-malformed"
    private const val SCRIPT_MALFORMED = "mybatis-dynamic-script-malformed"
    private const val INVARIANT = "mybatis-ognl-safety-invariant"
    private const val DATABASE_ID_AUTHORITY_UNAVAILABLE = "mybatis-database-id-authority-unavailable"
    private const val MAX_XML_LENGTH = 2 * 1024 * 1024
    private const val MAX_DYNAMIC_NODES = 65_536
    private const val MAX_DYNAMIC_DEPTH = 128
    private val rawOpen = String(charArrayOf('$', '{'))
    private val reservedBindNames = setOf("_parameter", "_databaseId")

    data class EnumRelationalContext(
        val enumRootIdentifiers: Set<String> = emptySet(),
        val singleDirectEnum: Boolean = false,
    ) {
        val hasEnums: Boolean
            get() = singleDirectEnum || enumRootIdentifiers.isNotEmpty()

        companion object {
            val NONE = EnumRelationalContext()

            fun fromRequest(request: MyBatisPreparationRequest): EnumRelationalContext {
                val requirements = request.parameterContract.requirements
                val enumRequirementIds = requirements
                    .asSequence()
                    .filter { it.expectedType.scalarType == InputScalarType.ENUM }
                    .map { it.id }
                    .toSet()
                if (enumRequirementIds.isEmpty()) return NONE

                val aliases = request.parameterContract.aliases
                    .asSequence()
                    .filter { it.requirementId in enumRequirementIds }
                    .map { it.name }
                    .toMutableSet()

                val singleDirectEnum = requirements.size == 1 &&
                    requirements.single().id in enumRequirementIds &&
                    request.parameterContract.aliases.isEmpty()
                if (singleDirectEnum) {
                    aliases += "_parameter"
                    aliases += "value"
                }

                return EnumRelationalContext(
                    enumRootIdentifiers = aliases,
                    singleDirectEnum = singleDirectEnum,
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
        contents.firstNotNullOfOrNull { content ->
            inspectDocuments(listOf(content), "/mapper", databaseIdAvailable, enumContext)
        }

    fun failureForExpressions(
        expressions: List<String>,
        databaseIdAvailable: Boolean = true,
        enumContext: EnumRelationalContext = EnumRelationalContext.NONE,
    ): PreparationFailure? =
        inspectExpressions(expressions, databaseIdAvailable, enumContext, binds = emptyList())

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
        val binds = mutableListOf<Pair<String, String>>()
        for (content in contents) {
            if (content.length > MAX_XML_LENGTH) return unsupported("DynamicScript[length]")
            val root = try {
                XPathParser(content, false, null, XMLMapperEntityResolver()).evalNode(rootPath)
            } catch (failure: StackOverflowError) {
                return unsupported("DynamicScript[parser-depth]")
            } catch (failure: RuntimeException) {
                if (isParserDepthLimitFailure(failure)) {
                    return unsupported("DynamicScript[depth]")
                }
                return PreparationFailure(
                    PreparationFailureKind.MYBATIS_PARSE,
                    SCRIPT_MALFORMED,
                    diagnosticType = failure.javaClass.name,
                )
            } ?: return PreparationFailure(
                PreparationFailureKind.MYBATIS_PARSE,
                SCRIPT_MALFORMED,
            )

            val pending = ArrayDeque<Pair<XNode, Int>>()
            pending.addLast(root to 0)
            var visited = 0
            while (pending.isNotEmpty()) {
                if (++visited > MAX_DYNAMIC_NODES) return unsupported("DynamicScript[node-budget]")
                val (node, depth) = pending.removeLast()
                if (depth > MAX_DYNAMIC_DEPTH) return unsupported("DynamicScript[depth]")

                when (node.name) {
                    "if", "when" ->
                        node.getStringAttribute("test")?.let(expressions::add)
                    "foreach" ->
                        node.getStringAttribute("collection")?.let(expressions::add)
                    "bind" -> {
                        val name = node.getStringAttribute("name")
                        if (name in reservedBindNames) return unsupported("Bind[reserved-context]")
                        val value = node.getStringAttribute("value")
                        if (value != null) {
                            expressions += value
                            if (!name.isNullOrBlank()) {
                                binds += name to value
                            }
                        }
                    }
                }

                // Walk every DOM child text/CDATA node directly (XMLScriptBuilder.parseDynamicTags
                // visits all TEXT_NODE and CDATA_SECTION_NODE children, whereas XNode.getStringBody()
                // stops at the first one).
                val domChildren = node.node.childNodes
                for (index in 0 until domChildren.length) {
                    val domChild = domChildren.item(index)
                    if (
                        domChild.nodeType == Node.TEXT_NODE ||
                        domChild.nodeType == Node.CDATA_SECTION_NODE
                    ) {
                        val text = domChild.nodeValue
                        if (!text.isNullOrEmpty()) {
                            expressions += extractRawExpressions(text)
                        }
                    }
                }

                val children = node.children
                for (index in children.indices.reversed()) {
                    pending.addLast(children[index] to depth + 1)
                }
            }
        }

        return inspectExpressions(expressions, databaseIdAvailable, enumContext, binds)
    }

    private fun inspectExpressions(
        expressions: List<String>,
        databaseIdAvailable: Boolean,
        enumContext: EnumRelationalContext,
        binds: List<Pair<String, String>>,
    ): PreparationFailure? {
        val distinct = expressions.distinct()
        if (!databaseIdAvailable && distinct.any(::referencesDatabaseId)) {
            return PreparationFailure(
                PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                DATABASE_ID_AUTHORITY_UNAVAILABLE,
            )
        }
        when (val result = IsolatedOgnlAstAdmission.inspectCapabilities(distinct)) {
            IsolatedOgnlAstAdmission.Result.Admitted -> Unit
            is IsolatedOgnlAstAdmission.Result.Unsupported -> return unsupported(result.nodeType)
            is IsolatedOgnlAstAdmission.Result.Malformed -> return PreparationFailure(
                PreparationFailureKind.OGNL,
                MALFORMED,
                diagnosticType = result.diagnosticType,
            )
            is IsolatedOgnlAstAdmission.Result.Invariant -> return PreparationFailure(
                PreparationFailureKind.PREPARATION_INVARIANT,
                INVARIANT,
                diagnosticType = result.diagnosticType,
            )
            is IsolatedOgnlAstAdmission.Result.UnprovenProperty ->
                error("capability-only OGNL inspection cannot produce caller-property admission failures")
        }

        if (enumContext.hasEnums) {
            val enumIds = enumContext.enumRootIdentifiers.toMutableSet()
            val nonEnumBindNames = binds
                .asSequence()
                .map { it.first }
                .filter { it !in enumIds }
                .toMutableSet()
            var changed = true
            while (changed && binds.isNotEmpty()) {
                changed = false
                for ((name, valueExpr) in binds) {
                    if (
                        name !in enumIds &&
                        IsolatedOgnlAstAdmission.mayEvaluateToEnum(
                            expression = valueExpr,
                            enumIdentifiers = enumIds,
                            singleDirectEnum = enumContext.singleDirectEnum,
                            nonEnumBindNames = nonEnumBindNames,
                        )
                    ) {
                        enumIds += name
                        nonEnumBindNames -= name
                        changed = true
                    }
                }
            }
            when (
                val enumResult = IsolatedOgnlAstAdmission.inspectEnumRelationalComparisons(
                    expressions = distinct,
                    enumIdentifiers = enumIds,
                    singleDirectEnum = enumContext.singleDirectEnum,
                    nonEnumBindNames = nonEnumBindNames,
                )
            ) {
                IsolatedOgnlAstAdmission.Result.Admitted -> Unit
                is IsolatedOgnlAstAdmission.Result.Unsupported -> return PreparationFailure(
                    PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                    ENUM_RELATIONAL_COMPARISON_UNSUPPORTED,
                    bindingProperty = enumResult.nodeType,
                )
                is IsolatedOgnlAstAdmission.Result.Malformed -> return PreparationFailure(
                    PreparationFailureKind.OGNL,
                    MALFORMED,
                    diagnosticType = enumResult.diagnosticType,
                )
                is IsolatedOgnlAstAdmission.Result.Invariant -> return PreparationFailure(
                    PreparationFailureKind.PREPARATION_INVARIANT,
                    INVARIANT,
                    diagnosticType = enumResult.diagnosticType,
                )
                is IsolatedOgnlAstAdmission.Result.UnprovenProperty ->
                    error("enum relational OGNL inspection cannot produce caller-property admission failures")
            }
        }
        return null
    }

    private fun isParserDepthLimitFailure(failure: RuntimeException): Boolean =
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
