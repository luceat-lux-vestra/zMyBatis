package com.algorist.zMyBatis.core.source

/**
 * Conservative evidence for selecting an XML fragment, not an evaluator for arbitrary MyBatis
 * properties. A variable reference must occupy the whole refid (or property value for forwarding),
 * and its literal result must be an ordinary, optionally qualified identifier.
 */
object StaticXmlInclude {
    private const val PROPERTY_START = "$" + "{"
    private const val ENABLE_DEFAULT_VALUE = "org.apache.ibatis.parsing.PropertyParser.enable-default-value"
    private const val DEFAULT_VALUE_SEPARATOR = "org.apache.ibatis.parsing.PropertyParser.default-value-separator"

    fun hasProperty(value: String): Boolean = PROPERTY_START in value

    // Reserved declarations can change how stock MyBatis interprets the complete selector key.
    fun usesCustomPropertyParser(refid: String, inherited: Map<String, String>): Boolean =
        hasProperty(refid) && (ENABLE_DEFAULT_VALUE in inherited || DEFAULT_VALUE_SEPARATOR in inherited)

    fun resolveRefid(refid: String, inherited: Map<String, String>): String? =
        if (hasProperty(refid)) {
            propertyKey(refid)?.takeUnless { usesCustomPropertyParser(refid, inherited) }?.let(inherited::get)
        } else {
            refid.takeUnless(String::isBlank)
        }

    fun qualify(rootNamespace: String, refid: String): String =
        if ('.' in refid) refid else "$rootNamespace.$refid"

    /**
     * Local declarations shadow inherited properties. All local values are evaluated against the
     * inherited context (not sibling declarations), as in XMLIncludeTransformer.
     * An unproven declaration still shadows the old value; a duplicate declaration is invalid.
     */
    fun childProperties(
        inherited: Map<String, String>,
        declarations: List<Pair<String, String>>,
    ): Map<String, String>? {
        if (declarations.isEmpty()) return inherited
        val names = mutableSetOf<String>()
        val child = inherited.toMutableMap()
        for ((name, raw) in declarations) {
            if (!names.add(name)) return null
            val value = when {
                // Preserve the declaration even if its value is not a selector identifier.
                name == ENABLE_DEFAULT_VALUE || name == DEFAULT_VALUE_SEPARATOR -> raw
                hasProperty(raw) -> propertyKey(raw)?.let(inherited::get)
                else -> raw.takeIf(::isFragmentName)
            }
            if (value == null) child.remove(name) else child[name] = value
        }
        return child
    }

    fun referencedPropertyKey(value: String): String? =
        if (hasProperty(value)) propertyKey(value) else null

    /**
     * Restricts an inherited property map to keys that can affect nested include resolution
     * (keys referenced by fragment refids/forwarded values plus reserved PropertyParser controls).
     */
    fun retainRelevant(
        properties: Map<String, String>,
        referencedKeys: Set<String>,
    ): Map<String, String> {
        if (properties.isEmpty()) return emptyMap()
        return properties.filterKeys { key ->
            key in referencedKeys || key == ENABLE_DEFAULT_VALUE || key == DEFAULT_VALUE_SEPARATOR
        }
    }

    // Iterative identifier checks: a repeated-group regex overflows the
    // stack on long dotted literal values instead of failing closed.
    private fun isPropertyName(value: String): Boolean {
        if (value.isEmpty() || !(value[0].isAsciiLetter() || value[0] == '_')) return false
        return value.all { it.isAsciiLetterOrDigit() || it == '_' || it == '.' || it == '-' }
    }

    private fun isFragmentName(value: String): Boolean {
        if (value.isEmpty()) return false
        var segmentStart = true
        for (char in value) {
            when {
                segmentStart -> {
                    if (!(char.isAsciiLetter() || char == '_')) return false
                    segmentStart = false
                }
                char == '.' -> segmentStart = true
                char.isAsciiLetterOrDigit() || char == '_' || char == '-' -> Unit
                else -> return false
            }
        }
        return !segmentStart
    }

    private fun Char.isAsciiLetter(): Boolean = this in 'A'..'Z' || this in 'a'..'z'

    private fun Char.isAsciiLetterOrDigit(): Boolean = isAsciiLetter() || this in '0'..'9'

    private fun propertyKey(value: String): String? =
        value.takeIf { it.startsWith(PROPERTY_START) && it.endsWith('}') }
            ?.substring(PROPERTY_START.length, value.length - 1)
            ?.takeIf(::isPropertyName)
}
