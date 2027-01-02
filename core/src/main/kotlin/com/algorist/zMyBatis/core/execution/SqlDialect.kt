package com.algorist.zMyBatis.core.execution

import com.algorist.zMyBatis.core.source.ConventionalMyBatisDatabaseIds
import com.algorist.zMyBatis.core.source.MyBatisDatabaseId

/**
 * Target SQL dialect family used for lexical-context validation and literal materialization.
 *
 * Deliberately decoupled from [MyBatisDatabaseId], which governs `<select databaseId="...">`
 * variant selection. Verified compatible engines (such as MariaDB and Aurora MySQL for [MYSQL], or
 * Azure SQL and SQL Server LocalDB for [MSSQL]) map to their compatible dialect, while incompatible
 * or unproven derivatives (such as Redshift) map to [ANSI] so bound materialization fails closed.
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
         * identifier when no richer IDE `Dbms` classification is available. In the IDE,
         * `DatabaseToolsTargetResolver.classifyDatabaseToolsSqlDialect` maps verified compatible
         * `Dbms` targets directly and maps unproven derivatives (such as Redshift) to [ANSI].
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
