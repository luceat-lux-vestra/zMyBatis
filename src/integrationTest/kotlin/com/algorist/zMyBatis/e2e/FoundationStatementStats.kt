package com.algorist.zMyBatis.e2e

import com.algorist.zMyBatis.e2e.foundation.CustomerStatementEntry
import com.algorist.zMyBatis.e2e.foundation.CustomerStatsEpoch
import org.postgresql.Driver as PostgreSqlDriver
import java.sql.Connection
import java.util.Properties

/** Independent server-side observation, scoped to disposable role and current database. */
internal class FoundationStatementStats {
    private fun connect(): Connection = checkNotNull(
        PostgreSqlDriver().connect(POSTGRES_E2E_URL, Properties().apply { setProperty("user", "zmybatis") }),
    )

    fun epoch(): CustomerStatsEpoch = connect().use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT dealloc, stats_reset::text FROM public.pg_stat_statements_info").use { rs ->
                check(rs.next())
                CustomerStatsEpoch(rs.getLong(1), checkNotNull(rs.getString(2))).also { check(!rs.next()) }
            }
        }
    }

    fun entries(role: String): List<CustomerStatementEntry> = connect().use { connection ->
        connection.prepareStatement("""
            SELECT s.queryid, s.query, s.calls
            FROM public.pg_stat_statements s
            JOIN pg_catalog.pg_roles r ON r.oid = s.userid
            JOIN pg_catalog.pg_database d ON d.oid = s.dbid
            WHERE r.rolname = ? AND d.datname = current_database() AND s.toplevel
        """.trimIndent()).use { statement ->
            statement.setString(1, role)
            statement.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val id = rs.getLong(1)
                        check(!rs.wasNull()) { "Missing query identity" }
                        add(CustomerStatementEntry(id, checkNotNull(rs.getString(2)), rs.getLong(3)))
                    }
                }
            }
        }
    }

    fun counts(role: String): Map<Long, Long> {
        val entries = entries(role)
        check(entries.map { it.queryId }.distinct().size == entries.size) { "Ambiguous top-level query identity" }
        return entries.associate { it.queryId to it.calls }
    }
}
