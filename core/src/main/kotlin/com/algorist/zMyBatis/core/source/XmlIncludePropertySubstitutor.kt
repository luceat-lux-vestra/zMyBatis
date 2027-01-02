package com.algorist.zMyBatis.core.source

/**
 * Pure `:core` equivalent of stock MyBatis 3.6.0 `PropertyParser.parse` and
 * `XMLIncludeTransformer.getVariablesContext` for load-time XML `<include>` properties.
 *
 * Handles `\${` escaping, optional default-value resolution
 * (`org.apache.ibatis.parsing.PropertyParser.enable-default-value` and
 * `org.apache.ibatis.parsing.PropertyParser.default-value-separator`), and bounded expansion.
 */
object XmlIncludePropertySubstitutor {
    const val KEY_ENABLE_DEFAULT_VALUE = "org.apache.ibatis.parsing.PropertyParser.enable-default-value"
    const val KEY_DEFAULT_VALUE_SEPARATOR = "org.apache.ibatis.parsing.PropertyParser.default-value-separator"
    private const val OPEN_TOKEN = "\${"
    private const val CLOSE_TOKEN = "}"
    private const val DEFAULT_SEPARATOR = ":"

    /**
     * Expands `${...}` property placeholders in [text] using [variables], returning `null`
     * if the expanded result would exceed [maxLength] characters.
     */
    fun substitute(
        text: String,
        variables: Map<String, String>,
        maxLength: Int,
    ): String? {
        if (text.isEmpty() || OPEN_TOKEN !in text) {
            return if (text.length <= maxLength) text else null
        }
        val enableDefaults = variables[KEY_ENABLE_DEFAULT_VALUE].toBoolean()
        val separator = variables[KEY_DEFAULT_VALUE_SEPARATOR] ?: DEFAULT_SEPARATOR
        val output = StringBuilder(text.length.coerceAtMost(maxLength))
        var offset = 0
        var start = text.indexOf(OPEN_TOKEN, offset)
        while (start >= 0) {
            if (start > 0 && text[start - 1] == '\\') {
                if (!appendBounded(output, text, offset, start - 1, maxLength)) return null
                if (!appendBounded(output, OPEN_TOKEN, maxLength)) return null
                offset = start + OPEN_TOKEN.length
            } else {
                val endResult = parseExpression(text, start + OPEN_TOKEN.length, maxLength, output)
                    ?: return null
                if (!appendBounded(output, text, offset, start, maxLength)) return null
                val replacement = resolveToken(endResult.expression, variables, enableDefaults, separator)
                if (!appendBounded(output, replacement, maxLength)) return null
                offset = endResult.nextOffset
            }
            start = text.indexOf(OPEN_TOKEN, offset)
        }
        if (offset < text.length && !appendBounded(output, text, offset, text.length, maxLength)) {
            return null
        }
        return output.toString()
    }

    /**
     * Evaluates each declaration in [declarations] against [inherited] only (matching stock
     * `XMLIncludeTransformer.getVariablesContext`), returning `null` if any value exceeds [maxLength].
     */
    fun merge(
        declarations: Map<String, String>,
        inherited: Map<String, String>,
        maxLength: Int,
    ): Map<String, String>? {
        if (declarations.isEmpty()) return inherited
        val merged = LinkedHashMap<String, String>(inherited.size + declarations.size)
        merged.putAll(inherited)
        for ((name, rawValue) in declarations) {
            val expanded = substitute(rawValue, inherited, maxLength) ?: return null
            merged[name] = expanded
        }
        return merged
    }

    private fun parseExpression(
        text: String,
        contentStart: Int,
        maxLength: Int,
        @Suppress("UNUSED_PARAMETER") output: StringBuilder,
    ): ExpressionToken? {
        val expression = StringBuilder()
        var offset = contentStart
        var end = text.indexOf(CLOSE_TOKEN, offset)
        while (end >= 0) {
            if (end > offset && text[end - 1] == '\\') {
                if (!appendBounded(expression, text, offset, end - 1, maxLength)) return null
                if (!appendBounded(expression, CLOSE_TOKEN, maxLength)) return null
                offset = end + CLOSE_TOKEN.length
                end = text.indexOf(CLOSE_TOKEN, offset)
            } else {
                if (!appendBounded(expression, text, offset, end, maxLength)) return null
                return ExpressionToken(expression.toString(), end + CLOSE_TOKEN.length)
            }
        }
        // Unclosed token: mirror GenericTokenParser by emitting raw remainder without substitution.
        return ExpressionToken(UNCLOSED_SENTINEL + text.substring(contentStart), text.length)
    }

    private fun resolveToken(
        expression: String,
        variables: Map<String, String>,
        enableDefaults: Boolean,
        separator: String,
    ): String {
        if (expression.startsWith(UNCLOSED_SENTINEL)) {
            return OPEN_TOKEN + expression.removePrefix(UNCLOSED_SENTINEL)
        }
        var key = expression
        var defaultValue: String? = null
        if (enableDefaults && separator.isNotEmpty()) {
            val split = expression.indexOf(separator)
            if (split >= 0) {
                key = expression.substring(0, split)
                defaultValue = expression.substring(split + separator.length)
            }
        }
        val resolved = variables[key]
        if (resolved != null) return resolved
        if (defaultValue != null) return defaultValue
        return "$OPEN_TOKEN$expression$CLOSE_TOKEN"
    }

    private fun appendBounded(
        target: StringBuilder,
        source: String,
        start: Int,
        end: Int,
        maxLength: Int,
    ): Boolean {
        val added = end - start
        if (added <= 0) return true
        if (target.length + added > maxLength) return false
        target.append(source, start, end)
        return true
    }

    private fun appendBounded(
        target: StringBuilder,
        value: String,
        maxLength: Int,
    ): Boolean {
        if (target.length + value.length > maxLength) return false
        target.append(value)
        return true
    }

    private const val UNCLOSED_SENTINEL = "\u0000UNCLOSED\u0000"

    private data class ExpressionToken(
        val expression: String,
        val nextOffset: Int,
    )
}
