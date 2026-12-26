package com.algorist.zMyBatis.core.execution

import com.algorist.zMyBatis.core.source.ConventionalMyBatisDatabaseIds
import com.algorist.zMyBatis.core.source.MyBatisDatabaseId

/**
 * Target SQL dialect family used for lexical-context validation and literal materialization.
 *
 * Deliberately decoupled from [MyBatisDatabaseId], which governs `<select databaseId="...">`
 * variant selection. For example, PostgreSQL-compatible engines (Redshift, Greenplum, CockroachDB)
 * map to [POSTGRESQL] for SQL literal rendering even when [MyBatisDatabaseId] is absent.
 */
enum class SqlDialect {
    POSTGRESQL,
    MYSQL,
    ORACLE,
    MSSQL,
    SQLITE,
    H2,
    ANSI,
    ;

    companion object {
        /**
         * Fallback dialect derivation from a conventional MyBatis `VendorDatabaseIdProvider`
         * identifier when no richer IDE `Dbms` family classification is available. In the IDE,
         * `DatabaseToolsTargetResolver.classifyDatabaseToolsSqlDialect` maps derivative engines
         * (such as Redshift, Greenplum, CockroachDB, Aurora) directly via JetBrains `Dbms` family
         * predicates.
         */
        fun fromConventionalDatabaseId(databaseId: MyBatisDatabaseId?): SqlDialect =
            when (databaseId?.value) {
                ConventionalMyBatisDatabaseIds.POSTGRESQL -> POSTGRESQL
                ConventionalMyBatisDatabaseIds.MYSQL,
                ConventionalMyBatisDatabaseIds.MARIADB,
                -> MYSQL
                ConventionalMyBatisDatabaseIds.ORACLE -> ORACLE
                ConventionalMyBatisDatabaseIds.MSSQL -> MSSQL
                ConventionalMyBatisDatabaseIds.SQLITE -> SQLITE
                ConventionalMyBatisDatabaseIds.H2 -> H2
                else -> ANSI
            }
    }
}
