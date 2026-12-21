package com.algorist.zMyBatis.core.source

/**
 * Conservative evidence for selecting an XML fragment, not an evaluator for arbitrary MyBatis
 * properties. A variable reference must occupy the whole refid (or property value for forwarding),
 * and its literal result must be an ordinary, optionally qualified identifier.
 */
object StaticXmlInclude {
    private const val PROPERTY_START = "$" + "{"
    private val propertyName = Regex("[A-Za-z_][A-Za-z0-9_.-]*")
    private val fragmentName = Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*")

    fun hasProperty(value: String): Boolean = PROPERTY_START in value

    fun resolveRefid(refid: String, inherited: Map<String, String>): String? =
        if (hasProperty(refid)) {
            propertyKey(refid)?.let(inherited::get)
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
            val value = if (hasProperty(raw)) {
                propertyKey(raw)?.let(inherited::get)
            } else {
                raw.takeIf(fragmentName::matches)
            }
            if (value == null) child.remove(name) else child[name] = value
        }
        return child
    }

    private fun propertyKey(value: String): String? =
        value.takeIf { it.startsWith(PROPERTY_START) && it.endsWith('}') }
            ?.substring(PROPERTY_START.length, value.length - 1)
            ?.takeIf(propertyName::matches)
}
