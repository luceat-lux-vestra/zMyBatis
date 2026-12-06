package com.algorist.zMyBatis.e2e

import org.postgresql.Driver as PostgreSqlDriver
import java.sql.Connection
import java.util.Properties
import java.util.UUID

internal const val FOUNDATION_DECOY_SOURCE_NAME = "Foundation decoy PostgreSQL"

/** Test-only role/schema discriminator. Both sources can run the same SELECT. */
internal class FoundationPostgreSqlTargetFixture private constructor(
    val targetUser: String,
    val decoyUser: String,
    val schema: String,
) : AutoCloseable {
    private fun roles() = listOf(targetUser, decoyUser)

    // The default must be public for both logins: a nondefault observed schema
    // in the native result must come from the explicit target selection.
    fun verifyIndependentControls() {
        for (role in roles()) {
            connect(role).use { connection ->
                connection.createStatement().use { statement ->
                    fun requireObservation(expectedSchema: String) {
                        statement.executeQuery("SELECT session_user, current_schema()").use { rows ->
                            check(rows.next() && rows.getString(1) == role && rows.getString(2) == expectedSchema)
                            check(!rows.next())
                        }
                    }
                    requireObservation("public")
                    statement.execute("SET search_path TO $schema")
                    requireObservation(schema)
                }
            }
        }
    }

    override fun close() {
        connect("zmybatis").use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { statement ->
                statement.execute("DROP SCHEMA $schema")
                for (role in roles()) statement.execute("DROP ROLE $role")
            }
            connection.commit()
        }
    }

    companion object {
        private fun connect(user: String): Connection = checkNotNull(
            PostgreSqlDriver().connect(POSTGRES_E2E_URL, Properties().apply { setProperty("user", user) }),
        )

        fun create(): FoundationPostgreSqlTargetFixture {
            val suffix = UUID.randomUUID().toString().replace("-", "")
            val fixture = FoundationPostgreSqlTargetFixture(
                // Keep the target-identity probe independent of the product's
                // mnemonic rendering defect for underscore-containing labels.
                "zmb_f_target_$suffix", "zmb_f_decoy_$suffix", "zmbfschema$suffix",
            )
            // All DDL is transactional. No production roles, default settings or
            // existing schemas are altered; only the disposable test server.
            connect("zmybatis").use { connection ->
                connection.autoCommit = false
                connection.createStatement().use { statement ->
                    for (role in fixture.roles()) {
                        statement.execute("CREATE ROLE $role LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE")
                        statement.execute("ALTER ROLE $role SET search_path TO public")
                    }
                    statement.execute("CREATE SCHEMA ${fixture.schema}")
                    statement.execute("GRANT USAGE ON SCHEMA ${fixture.schema} TO ${fixture.roles().joinToString(", ")}")
                }
                connection.commit()
            }
            return fixture
        }
    }
}
