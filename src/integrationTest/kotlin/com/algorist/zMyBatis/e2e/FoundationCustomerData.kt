package com.algorist.zMyBatis.e2e

import org.postgresql.Driver as PostgreSqlDriver
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.util.Properties
import com.algorist.zMyBatis.e2e.foundation.FOUNDATION_CUSTOMER_SQL
import com.algorist.zMyBatis.e2e.foundation.CustomerStatementEntry
import com.algorist.zMyBatis.e2e.foundation.CustomerStatsEpoch
import com.algorist.zMyBatis.e2e.foundation.canonicalCustomerRows
import com.algorist.zMyBatis.e2e.foundation.isLiteralCustomerQuery
import com.algorist.zMyBatis.e2e.foundation.verifyCustomerCompleted

/**
 * Literal customer SELECT witness. The extension records completed executions
 * without changing the mapper SQL or relying on a product log or scan count.
 * The disposable roles are exclusive to this fixture.
 */
internal class FoundationCustomerData private constructor(
    private val target: FoundationPostgreSqlTargetFixture,
) : AutoCloseable {
    private val stats = FoundationStatementStats()
    private var baseline: CustomerStatsEpoch? = null
    private var queryId: Long? = null

    private fun connect(user: String = "zmybatis"): Connection = checkNotNull(
        PostgreSqlDriver().connect(POSTGRES_E2E_URL, Properties().apply { setProperty("user", user) }),
    )

    private fun literalEntries(role: String): List<CustomerStatementEntry> =
        stats.entries(role).filter(::isLiteralCustomerQuery)

    // Control: same exact statement, same actual relation, two different
    // login identities. Both roles can execute; an accidental decoy call is
    // detectable, not rejected merely because of missing privileges.
    fun calibrate() {
        check(baseline == null && queryId == null)
        baseline = stats.epoch()
        check(literalEntries(target.targetUser).isEmpty() && literalEntries(target.decoyUser).isEmpty())
        val expected = rows()
        for (role in listOf(target.targetUser, target.decoyUser)) {
            connect(role).use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT to_regclass('customers') IS NULL").use { rs ->
                        check(rs.next() && rs.getBoolean(1)) { "Default schema must not resolve customers" }
                        check(!rs.next())
                    }
                    statement.execute("SET search_path TO ${target.schema}")
                    statement.executeQuery(FOUNDATION_CUSTOMER_SQL).use { rs ->
                        val actual = buildList {
                            while (rs.next()) add(listOf(rs.getString(1), rs.getString(2)))
                        }
                        check(canonicalCustomerRows(actual) == expected)
                    }
                }
            }
        }
        val selected = literalEntries(target.targetUser).single()
        val decoy = literalEntries(target.decoyUser).single()
        check(selected.queryId != 0L && selected.queryId == decoy.queryId &&
            selected.calls == 1L && decoy.calls == 1L) { "Calibration must resolve one relation and one call per login" }
        queryId = selected.queryId
        assertCompleted(0)
        println("ZMYBATIS_FOUNDATION_CUSTOMER_CALIBRATED query_id=${selected.queryId}")
    }

    fun assertCompleted(expected: Long) {
        val id = checkNotNull(queryId)
        val info = checkNotNull(baseline)
        val before = stats.epoch()
        val selected = stats.entries(target.targetUser)
        val decoy = stats.entries(target.decoyUser)
        verifyCustomerCompleted(id, info, before, stats.epoch(), selected, decoy, expected)
    }

    fun rows(): List<List<String>> = connect().use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT id, name FROM ${target.schema}.customers ORDER BY id").use { rs ->
                buildList {
                    while (rs.next()) add(listOf(rs.getString(1), rs.getString(2)))
                }
            }
        }
    }

    fun advanceNames() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                check(statement.executeUpdate("UPDATE ${target.schema}.customers SET name = name || '_next'") == rows().size)
            }
        }
    }

    override fun close() {
        connect().use { connection ->
            connection.createStatement().use { it.execute("DROP TABLE ${target.schema}.customers") }
        }
    }

    companion object {
        fun create(target: FoundationPostgreSqlTargetFixture, seed: Path): FoundationCustomerData {
            val data = FoundationCustomerData(target)
            data.connect().use { connection ->
                connection.autoCommit = false
                connection.createStatement().use { statement ->
                    // No implicit schema/default fallback: the same reviewed seed
                    // is applied inside the uniquely created nondefault schema.
                    statement.execute("SET LOCAL search_path TO ${target.schema}")
                    statement.execute(Files.readString(seed))
                    statement.execute("GRANT SELECT ON ${target.schema}.customers TO ${target.targetUser}, ${target.decoyUser}")
                }
                connection.commit()
            }
            return data
        }
    }
}
