package com.algorist.zMyBatis.e2e.foundation

/** Test-only token comparison for the deliberately simple acceptance SQL (no comments or dollar quotes). */
internal fun acceptanceSqlTokens(sql: String): List<String> =
    Regex("'(?:''|[^'])*'|[A-Za-z_][A-Za-z_0-9]*|[0-9]+|::|[^\\s]")
        .findAll(sql).map { it.value }.toList()

internal fun verifyBoundPreview(preview: String, sql: String, properties: List<String>) {
    val delimiter = "\n\nBinding metadata (values materialized in SQL above):\n"
    val sections = preview.trim().split(delimiter)
    check(sections.size == if (properties.isEmpty()) 1 else 2) { "Missing or unexpected binding metadata" }
    check(acceptanceSqlTokens(sections.first()) == acceptanceSqlTokens(sql)) { "Unexpected approved SQL: ${sections.first()}" }
    if (properties.isNotEmpty()) {
        val lines = sections[1].lines()
        check(lines.size == properties.size)
        properties.forEachIndexed { index, property ->
            val prefix = "#${index + 1} property=$property javaType="
            val line = lines[index]
            check(line.startsWith(prefix) && Regex(".+ jdbcType=BIGINT handler=\\S+").matches(line.removePrefix(prefix))) {
                "Unexpected ordered binding metadata: $line"
            }
        }
    }
}

/** A single real JDBC calibration must increase exactly one completed-query counter. */
internal fun completedQueryId(before: Map<Long, Long>, after: Map<Long, Long>): Long {
    val changed = (before.keys + after.keys).filter { before.getOrDefault(it, 0) != after.getOrDefault(it, 0) }.single()
    check(changed != 0L && after.getOrDefault(changed, 0) == before.getOrDefault(changed, 0) + 1)
    return changed
}

/** Cumulative expected counts: multiple literal values can have the same parsed query ID. */
internal fun verifyBoundCounts(
    baseline: Map<Long, Long>, actual: Map<Long, Long>, completed: List<Long>,
) {
    check(baseline.isNotEmpty() && completed.all { it in baseline })
    val deltas = completed.groupingBy { it }.eachCount()
    baseline.forEach { (id, count) ->
        check(id != 0L && count > 0 && actual[id] == count + deltas.getOrDefault(id, 0)) {
            "Unexpected completed count for query $id: expected ${count + deltas.getOrDefault(id, 0)}, observed ${actual[id]}"
        }
    }
}
