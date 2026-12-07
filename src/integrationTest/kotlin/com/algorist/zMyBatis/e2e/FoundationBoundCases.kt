package com.algorist.zMyBatis.e2e

private const val MAPPERS = "src/main/resources/mappers/"
private const val PRODUCT = MAPPERS + "ProductMapper.xml"
private const val XML = MAPPERS + "XmlReleaseValidationMapper.xml"
private const val NESTED = MAPPERS + "XmlOnlyInputValidationMapper.xml"

internal sealed interface BoundInput {
    data class Scalar(val value: String) : BoundInput
    data class ListJson(val value: String) : BoundInput
    data class Fields(val values: Map<String, String>) : BoundInput
    data class ObjectJson(val value: String) : BoundInput
}

internal data class BoundCase(
    val id: String, val mapper: String, val anchor: String, val input: BoundInput,
    val sql: String, val properties: List<String>, val columns: Int, val rows: List<List<String>>,
)

/** Reviewed acceptance SQL and rows, independent of product preparation output. */
internal val FOUNDATION_BOUND_CASES = listOf(
    BoundCase("qualified-include", PRODUCT, "WHERE id = #{id,jdbcType=BIGINT}", BoundInput.Scalar("2"),
        "SELECT id, name, active FROM products WHERE id = CAST('2' AS bigint)", listOf("id"), 3,
        listOf(listOf("2", "pro", "true"))),
    BoundCase("empty-result", PRODUCT, "WHERE id = #{id,jdbcType=BIGINT}", BoundInput.Scalar("99"),
        "SELECT id, name, active FROM products WHERE id = CAST('99' AS bigint)", listOf("id"), 3, emptyList()),
    BoundCase("conditional-positive", XML, "<if test=\"value > 0\">", BoundInput.Scalar("7"),
        "SELECT CAST('7' AS bigint)::BIGINT AS result_value , 1::BIGINT AS positive_marker", listOf("value"), 2,
        listOf(listOf("7", "1"))),
    BoundCase("conditional-negative", XML, "<if test=\"value > 0\">", BoundInput.Scalar("-7"),
        "SELECT CAST('-7' AS bigint)::BIGINT AS result_value", listOf("value"), 1,
        listOf(listOf("-7"))),
    BoundCase("foreach-order", XML, "<foreach collection=\"ids\"", BoundInput.ListJson("[2,1]"),
        "SELECT id FROM products WHERE id IN ( CAST('2' AS bigint) , CAST('1' AS bigint) ) ORDER BY id",
        listOf("id", "id"), 1, listOf(listOf("1"), listOf("2"))),
    BoundCase("nested-fields", NESTED, "SELECT #{test,jdbcType=BIGINT}::BIGINT AS result_value",
        BoundInput.Fields(linkedMapOf("user.id" to "1", "cust.name" to "test", "test" to "42")),
        "SELECT CAST('42' AS bigint)::BIGINT AS result_value , 1::BIGINT AS user_match , 1::BIGINT AS customer_match",
        listOf("test"), 3, listOf(listOf("42", "1", "1"))),
    BoundCase("nested-json", NESTED, "SELECT #{test,jdbcType=BIGINT}::BIGINT AS result_value",
        BoundInput.ObjectJson("""{"user":{"id":2},"cust":{"name":"other"},"test":43}"""),
        "SELECT CAST('43' AS bigint)::BIGINT AS result_value", listOf("test"), 1, listOf(listOf("43"))),
)
