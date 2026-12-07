package com.algorist.zMyBatis.e2e

import com.algorist.zMyBatis.e2e.foundation.CustomerStatsEpoch
import com.algorist.zMyBatis.e2e.foundation.canonicalCustomerRows
import com.algorist.zMyBatis.e2e.foundation.explainQueryId
import com.algorist.zMyBatis.e2e.foundation.requireCompletedQuery
import com.algorist.zMyBatis.e2e.foundation.verifyBoundCounts
import org.postgresql.Driver as PostgreSqlDriver
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.ResultSet
import java.util.Properties

// Only these fixture display values are needed. pgjdbc maps bool to Types.BIT
// and may also return Boolean for bit(1) from getObject; keep non-bool text intact.
private fun ResultSet.fixtureValue(column: Int): String? =
    if (metaData.getColumnTypeName(column) == "bool") getObject(column)?.toString() else getString(column)

/** All expected SQL is independently specified; no query is learned from product preview. */
internal class FoundationBoundData private constructor(private val target: FoundationPostgreSqlTargetFixture) : AutoCloseable {
    private val stats = FoundationStatementStats()
    private var epoch: CustomerStatsEpoch? = null
    private val queryIds = linkedMapOf<String, Long>()
    private var targetBaseline: Map<Long, Long> = emptyMap()
    private var decoyBaseline: Map<Long, Long> = emptyMap()

    private fun connect(user: String = "zmybatis"): Connection = checkNotNull(
        PostgreSqlDriver().connect(POSTGRES_E2E_URL, Properties().apply { setProperty("user", user) }),
    )

    fun calibrate() {
        check(epoch == null)
        // One independent, admin-only control for the pinned driver; do not
        // contribute to the disposable target/decoy execution counters.
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT TRUE, FALSE, NULL::boolean, B'1', 't'::text").use { rows ->
                    check(rows.next())
                    val actual = (1..rows.metaData.columnCount).map(rows::fixtureValue)
                    check(actual == listOf("true", "false", null, "1", "t") && !rows.next()) {
                        "Unexpected JDBC fixture display values: $actual"
                    }
                }
            }
        }
        epoch = stats.epoch()
        val roles = listOf(target.targetUser, target.decoyUser)
        val idsByRole = roles.associateWith { role ->
            connect(role).use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT to_regclass('products') IS NULL").use { rs ->
                        check(rs.next() && rs.getBoolean(1) && !rs.next())
                    }
                    statement.execute("SET search_path TO ${target.schema}")
                    FOUNDATION_BOUND_CASES.associate { case ->
                        // EXPLAIN (without ANALYZE) identifies the parsed statement
                        // in this role/schema without executing the SELECT.
                        val queryId = statement.executeQuery("EXPLAIN (VERBOSE, COSTS OFF) ${case.sql}").use { plan ->
                            explainQueryId(buildList {
                                while (plan.next()) add(plan.getString(1))
                            })
                        }
                        val before = stats.counts(role)
                        statement.executeQuery(case.sql).use { rows ->
                            val metadata = rows.metaData
                            check(metadata.columnCount == case.columns) {
                                "Independent JDBC control column count for ${case.id}: expected=${case.columns}, actual=${metadata.columnCount}"
                            }
                            val actual = buildList {
                                while (rows.next()) add((1..case.columns).map { column ->
                                    checkNotNull(rows.fixtureValue(column)) {
                                        "Unexpected JDBC NULL for ${case.id}, column=$column type=${metadata.getColumnTypeName(column)}"
                                    }
                                })
                            }
                            check(canonicalCustomerRows(actual) == case.rows) {
                                val types = (1..case.columns).map(metadata::getColumnTypeName)
                                "Independent JDBC control failed for ${case.id}: expected=${case.rows}, actual=$actual, types=$types"
                            }
                        }
                        val after = stats.counts(role)
                        requireCompletedQuery(queryId, before, after)
                        println("ZMYBATIS_FOUNDATION_BOUND_CALIBRATION case=${case.id} role=$role query_id=$queryId completed=${after.getValue(queryId)}")
                        case.id to queryId
                    }
                }
            }
        }
        check(idsByRole.getValue(target.targetUser) == idsByRole.getValue(target.decoyUser))
        queryIds.putAll(idsByRole.getValue(target.targetUser))
        val expected = queryIds.values.groupingBy { it }.eachCount().mapValues { it.value.toLong() }
        targetBaseline = stats.counts(target.targetUser).filterKeys { it in expected }
        decoyBaseline = stats.counts(target.decoyUser).filterKeys { it in expected }
        check(targetBaseline == expected && decoyBaseline == expected) { "Unexpected calibrated call counts" }
        assertCompleted(emptyList())
        println("ZMYBATIS_FOUNDATION_BOUND_CALIBRATED cases=${queryIds.keys} query_ids=$queryIds")
    }

    fun assertCompleted(completed: List<String>) {
        check(completed.distinct().size == completed.size)
        val expectedEpoch = checkNotNull(epoch)
        check(stats.epoch() == expectedEpoch)
        verifyBoundCounts(targetBaseline, stats.counts(target.targetUser), completed.map(queryIds::getValue))
        verifyBoundCounts(decoyBaseline, stats.counts(target.decoyUser), emptyList())
        check(stats.epoch() == expectedEpoch) { "Execution statistics reset or evicted" }
    }

    override fun close() {
        connect().use { connection ->
            connection.createStatement().use {
                it.execute("DROP TABLE ${target.schema}.release_probe, ${target.schema}.products")
            }
        }
    }

    companion object {
        fun create(target: FoundationPostgreSqlTargetFixture, seed: Path): FoundationBoundData {
            val data = FoundationBoundData(target)
            data.connect().use { connection ->
                connection.autoCommit = false
                connection.createStatement().use { statement ->
                    statement.execute("SET LOCAL search_path TO ${target.schema}")
                    statement.execute(Files.readString(seed))
                    statement.execute("GRANT SELECT ON ${target.schema}.products TO ${target.targetUser}, ${target.decoyUser}")
                }
                connection.commit()
            }
            return data
        }
    }
}
