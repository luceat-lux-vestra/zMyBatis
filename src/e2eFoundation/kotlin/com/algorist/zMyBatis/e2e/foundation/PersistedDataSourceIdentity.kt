package com.algorist.zMyBatis.e2e.foundation

import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/** Absence is a pending save; present invalid identity is a hard failure. */
internal fun findPersistedDataSourceId(file: Path, driverId: String, name: String): String? {
    require(driverId.isNotBlank() && name.isNotBlank())
    val input = try {
        Files.newInputStream(file)
    } catch (_: NoSuchFileException) {
        return null
    }
    val document = input.use {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            isXIncludeAware = false
            isExpandEntityReferences = false
        }
        factory.newDocumentBuilder().parse(it)
    }
    val nodes = document.getElementsByTagName("data-source")
    val matches = (0 until nodes.length).map { nodes.item(it) as Element }
        .filter { it.getAttribute("name") == name }
    if (matches.isEmpty()) return null
    check(matches.size == 1) { "Duplicate persisted datasource: $name" }
    val source = matches.single()
    val drivers = source.getElementsByTagName("driver-ref")
    check(drivers.length == 1 && drivers.item(0).textContent.trim() == driverId) {
        "Persisted datasource '$name' must use pinned fixture driver '$driverId'"
    }
    return source.getAttribute("uuid").also {
        check(it.isNotBlank()) { "Persisted datasource '$name' has no stable UUID" }
    }
}

internal fun isPersistedDataSourceReady(file: Path, driverId: String, name: String, expectedId: String): Boolean {
    require(expectedId.isNotBlank())
    val observed = findPersistedDataSourceId(file, driverId, name) ?: return false
    check(observed == expectedId) { "Persisted datasource '$name' UUID mismatch: expected $expectedId, observed $observed" }
    return true
}
