package com.algorist.zMyBatis.mybatis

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
    private const val MALFORMED = "mybatis-ognl-expression-malformed"
    private const val SCRIPT_MALFORMED = "mybatis-dynamic-script-malformed"
    private const val INVARIANT = "mybatis-ognl-safety-invariant"
    private const val DATABASE_ID_AUTHORITY_UNAVAILABLE = "mybatis-database-id-authority-unavailable"
    private const val MAX_XML_LENGTH = 2 * 1024 * 1024
    private const val MAX_DYNAMIC_NODES = 65_536
    private const val MAX_DYNAMIC_DEPTH = 128
    private val rawOpen = String(charArrayOf('$', '{'))
    private val reservedBindNames = setOf("_parameter", "_databaseId")

    fun failureForScript(
        script: String,
        databaseIdAvailable: Boolean = true,
    ): PreparationFailure? =
        inspectDocuments(listOf(script), "/script", databaseIdAvailable)

    fun failureForMapperDocuments(
        contents: List<String>,
        databaseIdAvailable: Boolean = true,
    ): PreparationFailure? =
        contents.firstNotNullOfOrNull { content ->
            inspectDocuments(listOf(content), "/mapper", databaseIdAvailable)
        }

    fun failureForExpressions(
        expressions: List<String>,
        databaseIdAvailable: Boolean = true,
    ): PreparationFailure? =
        inspectExpressions(expressions, databaseIdAvailable)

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
    ): PreparationFailure? {
        val expressions = mutableListOf<String>()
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
                        node.getStringAttribute("value")?.let(expressions::add)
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

        return inspectExpressions(expressions, databaseIdAvailable)
    }

    private fun inspectExpressions(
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
