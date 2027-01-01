package com.algorist.zMyBatis.mybatis

import java.util.Properties
import org.apache.ibatis.parsing.GenericTokenParser
import org.apache.ibatis.parsing.PropertyParser
import org.w3c.dom.Element

private const val PROPERTY_OPEN = "\${"

// The mapper DTD requires both attributes but accepts empty CDATA. A child
// scope can shadow its parent, but stock MyBatis rejects duplicate local keys.
internal fun includePropertyDeclarations(include: Element): Map<String, String>? {
    val children = include.childNodes
    val declarations = mutableMapOf<String, String>()
    for (index in 0 until children.length) {
        val property = children.item(index) as? Element ?: continue
        if (property.tagName != "property") return null
        val name = property.getAttributeNode("name")?.value ?: return null
        val value = property.getAttributeNode("value")?.value ?: return null
        if (declarations.put(name, value) != null) return null
    }
    return declarations
}

// XMLIncludeTransformer parses values against the inherited scope only.
// Even an empty parent scope consumes one level of escaping.
internal fun mergeIncludeProperties(declarations: Map<String, String>, inherited: Properties): Properties {
    if (declarations.isEmpty()) return inherited
    val merged = Properties().apply { putAll(inherited) }
    for ((name, value) in declarations) {
        merged.setProperty(name, PropertyParser.parse(value, inherited))
    }
    return merged
}

internal fun applyIncludeProperties(text: String, variables: Properties): String =
    if (variables.isEmpty || PROPERTY_OPEN !in text) text else PropertyParser.parse(text, variables)

// Measure the literal remainder using the same escaping rules as PropertyParser.
// Count each replacement once without appending it to the parser's output.
internal fun expandedIncludeLength(text: String, variables: Properties): Long {
    if (variables.isEmpty || PROPERTY_OPEN !in text) return text.length.toLong()
    val separator = if (variables.getProperty(PropertyParser.KEY_ENABLE_DEFAULT_VALUE).toBoolean()) {
        variables.getProperty(PropertyParser.KEY_DEFAULT_VALUE_SEPARATOR, ":")
    } else {
        null
    }
    var replacements = 0L
    val literals = GenericTokenParser(PROPERTY_OPEN, "}") { key ->
        val split = separator?.let { key.indexOf(it) } ?: -1
        replacements += if (split >= 0 && separator != null) {
            variables.getProperty(key.substring(0, split))?.length ?: (key.length - split - separator.length)
        } else {
            variables.getProperty(key)?.length ?: (PROPERTY_OPEN.length + key.length + 1)
        }
        ""
    }.parse(text)
    return literals.length + replacements
}
