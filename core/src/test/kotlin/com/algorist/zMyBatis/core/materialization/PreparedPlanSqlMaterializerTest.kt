package com.algorist.zMyBatis.core.materialization

import com.algorist.zMyBatis.core.execution.ExecutionTargetDescriptor
import com.algorist.zMyBatis.core.execution.ExecutionTargetId
import com.algorist.zMyBatis.core.execution.ExplicitSchemaIdentity
import com.algorist.zMyBatis.core.execution.JdbcBindingModes
import com.algorist.zMyBatis.core.execution.PreparedExecutionPlan
import com.algorist.zMyBatis.core.execution.PreparedExecutionPlanResult
import com.algorist.zMyBatis.core.execution.PreparedExecutionPlanner
import com.algorist.zMyBatis.core.execution.ResolvedExecutionTarget
import com.algorist.zMyBatis.core.execution.SqlDialect
import com.algorist.zMyBatis.core.execution.StableDataSourceId
import com.algorist.zMyBatis.core.input.InputEvidence
import com.algorist.zMyBatis.core.input.InputKind
import com.algorist.zMyBatis.core.input.InputProvenance
import com.algorist.zMyBatis.core.input.InputRequirementId
import com.algorist.zMyBatis.core.input.InputValue
import com.algorist.zMyBatis.core.input.SourceEvidence
import com.algorist.zMyBatis.core.preparation.PreparationMetadata
import com.algorist.zMyBatis.core.preparation.PreparedBinding
import com.algorist.zMyBatis.core.preparation.PreparedBindingMetadata
import com.algorist.zMyBatis.core.preparation.PreparedBindingOrigin
import com.algorist.zMyBatis.core.preparation.PreparedExecution
import com.algorist.zMyBatis.core.source.JavaTypeIdentity
import com.algorist.zMyBatis.core.source.MyBatisDatabaseId
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.core.source.SourceRevision
import com.algorist.zMyBatis.core.source.StatementKind
import com.algorist.zMyBatis.core.source.XmlStatementId
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Locale
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PreparedPlanSqlMaterializerTest {
    private val acceptAllValidator = SqlLexicalContextValidator { _, _, _ ->
        SqlLexicalContextValidationResult.VALID
    }

    @Test
    fun materializesBigintVarcharAndTypedNullInExactBindingOrder() {
        val plan = plan(
            sql = "SELECT ?::BIGINT AS id, ?::VARCHAR AS label, ?::VARCHAR AS nullable_value",
            bindings = listOf(
                bigint(0, 41),
                varchar(1, "O'Reilly\\path"),
                typedNull(2, JDBC_VARCHAR),
            ),
        )

        val artifact = ready(NativeExecutionPlanMaterializer.materialize(plan, acceptAllValidator))

        assertEquals(
            "SELECT CAST('41' AS bigint)::BIGINT AS id, CAST(E'O''Reilly\\\\path' AS varchar)::VARCHAR AS label, CAST(NULL AS varchar)::VARCHAR AS nullable_value",
            artifact.executionSql,
        )
        assertEquals(plan.executionTargetId, artifact.executionTargetId)
        assertEquals(plan.databaseId, artifact.databaseId)
        assertEquals(plan.fingerprint, artifact.planFingerprint)
    }

    @Test
    fun usesSlotTrackedOffsetsWithoutTouchingQuotedOrOperatorQuestionMarks() {
        val sql = "SELECT '?' AS literal, payload ? 'key' AS has_key, ?::BIGINT AS id /* ? */ -- ?\n"
        val bindOffset = sql.indexOf("?::BIGINT")
        val artifact = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan(sql = sql, bindings = listOf(bigint(0, 73)), bindMarkerOffsets = listOf(bindOffset)),
                acceptAllValidator,
            ),
        )

        assertEquals(
            "SELECT '?' AS literal, payload ? 'key' AS has_key, CAST('73' AS bigint)::BIGINT AS id /* ? */ -- ?\n",
            artifact.executionSql,
        )
    }

    @Test
    fun defaultLexicalValidatorFailsClosedForBoundPlansWhileZeroBindingPlansPassThrough() {
        val zeroBindingSql = "SELECT payload ? 'key' AS has_key, '?' AS literal"
        val zeroBindingArtifact = ready(
            NativeExecutionPlanMaterializer.materialize(plan(sql = zeroBindingSql)),
        )
        assertEquals(zeroBindingSql, zeroBindingArtifact.executionSql)

        val boundResult = NativeExecutionPlanMaterializer.materialize(
            plan(sql = SQL_SELECT_ONE_Q, bindings = listOf(bigint(0, 1))),
        )
        assertFailure(
            boundResult,
            PreparedPlanSqlMaterializationFailureKind.PLACEHOLDER_TOPOLOGY_UNSUPPORTED,
            CODE_PLACEHOLDER_TOPOLOGY_UNSUPPORTED,
        )
    }

    @Test
    fun lexicalValidatorRejectionFailsClosed() {
        val result = NativeExecutionPlanMaterializer.materialize(
            plan(sql = "SELECT '?'", bindings = listOf(bigint(0, 1))),
            SqlLexicalContextValidator { _, _, _ -> SqlLexicalContextValidationResult.REJECTED },
        )
        assertFailure(
            result,
            PreparedPlanSqlMaterializationFailureKind.PLACEHOLDER_TOPOLOGY_UNSUPPORTED,
            CODE_PLACEHOLDER_TOPOLOGY_UNSUPPORTED,
        )
    }

    @Test
    fun missingBindMarkerOffsetsFailClosed() {
        val result = NativeExecutionPlanMaterializer.materialize(
            plan(sql = SQL_SELECT_ONE_Q, bindings = listOf(bigint(0, 1)), bindMarkerOffsets = null),
            acceptAllValidator,
        )
        assertFailure(
            result,
            PreparedPlanSqlMaterializationFailureKind.PLACEHOLDER_TOPOLOGY_UNSUPPORTED,
            CODE_PLACEHOLDER_TOPOLOGY_UNSUPPORTED,
        )
    }

    @Test
    fun ansiDialectFailsClosedForBoundPlans() {
        val result = NativeExecutionPlanMaterializer.materialize(
            plan(
                sql = SQL_SELECT_ONE_Q,
                bindings = listOf(bigint(0, 1)),
                databaseId = null,
                sqlDialect = SqlDialect.ANSI,
            ),
            acceptAllValidator,
        )
        assertFailure(
            result,
            PreparedPlanSqlMaterializationFailureKind.DIALECT_UNSUPPORTED,
            "prepared-plan-sql-dialect-unsupported",
        )
    }

    @Test
    fun materializesRequiredCommonScalarEnvelopeInExactOrder() {
        val plan = plan(
            sql = """
                SELECT
                  ?::smallint,
                  ?::smallint,
                  ?::integer,
                  ?::bigint,
                  ?::real,
                  ?::double precision,
                  ?::numeric,
                  ?::boolean,
                  ?::varchar,
                  encode(?::bytea, 'hex'),
                  ?::date,
                  ?::time,
                  ?::timestamp,
                  CASE WHEN ?::varchar IS NULL THEN 'NULL' ELSE 'NON_NULL' END
            """.trimIndent(),
            bindings = listOf(
                binding(0, InputValue.IntegerValue(BigInteger.valueOf(7)), JAVA_BYTE, "TINYINT", HANDLER_BYTE),
                binding(1, InputValue.IntegerValue(BigInteger.valueOf(8)), JAVA_SHORT, "SMALLINT", HANDLER_SHORT),
                binding(2, InputValue.IntegerValue(BigInteger.valueOf(9)), JAVA_INTEGER, "INTEGER", HANDLER_INTEGER),
                bigint(3, 42),
                binding(4, InputValue.DecimalValue(BigDecimal("11.25")), JAVA_FLOAT, "REAL", HANDLER_FLOAT),
                binding(5, InputValue.DecimalValue(BigDecimal("12.5")), JAVA_DOUBLE, "DOUBLE", HANDLER_DOUBLE),
                binding(6, InputValue.DecimalValue(BigDecimal("13.75")), JAVA_BIG_DECIMAL, JDBC_DECIMAL, HANDLER_BIG_DECIMAL),
                binding(7, InputValue.BooleanValue(true), JAVA_BOOLEAN, "BOOLEAN", HANDLER_BOOLEAN),
                varchar(8, "captured-proof"),
                binding(
                    9,
                    InputValue.ArrayValue(
                        listOf(
                            InputValue.IntegerValue(BigInteger.ONE),
                            InputValue.IntegerValue(BigInteger.valueOf(2)),
                            InputValue.IntegerValue(BigInteger.valueOf(3)),
                        ),
                    ),
                    JAVA_BYTE_ARRAY,
                    JDBC_VARBINARY,
                    HANDLER_BYTE_ARRAY,
                ),
                binding(10, InputValue.DateValue(LocalDate.of(2026, 11, 18)), JAVA_LOCAL_DATE, "DATE", HANDLER_LOCAL_DATE),
                binding(11, InputValue.TimeValue(LocalTime.of(12, 34, 56)), JAVA_LOCAL_TIME, "TIME", HANDLER_LOCAL_TIME),
                binding(
                    12,
                    InputValue.DateTimeValue(LocalDateTime.of(2026, 11, 18, 12, 34, 56)),
                    JAVA_LOCAL_DATE_TIME,
                    JDBC_TIMESTAMP,
                    HANDLER_LOCAL_DATE_TIME,
                ),
                typedNull(13, JDBC_VARCHAR),
            ),
            modes = JdbcBindingModes(postgresBinaryFloat4 = true, postgresVarchar = true),
        )

        val artifact = ready(NativeExecutionPlanMaterializer.materialize(plan, acceptAllValidator))

        assertEquals(
            """
                SELECT
                  CAST('7' AS smallint)::smallint,
                  CAST('8' AS smallint)::smallint,
                  CAST('9' AS integer)::integer,
                  CAST('42' AS bigint)::bigint,
                  CAST('11.25' AS real)::real,
                  CAST('12.5' AS double precision)::double precision,
                  CAST('13.75' AS numeric)::numeric,
                  TRUE::boolean,
                  CAST(E'captured-proof' AS varchar)::varchar,
                  encode(decode('010203', 'hex')::bytea, 'hex'),
                  DATE '2026-11-18'::date,
                  TIME '12:34:56'::time,
                  TIMESTAMP '2026-11-18 12:34:56'::timestamp,
                  CASE WHEN CAST(NULL AS varchar)::varchar IS NULL THEN 'NULL' ELSE 'NON_NULL' END
            """.trimIndent(),
            artifact.executionSql,
        )
    }

    @Test
    fun bigintPreservesTypeWithoutContextIncludingSignedBoundaries() {
        for (value in listOf(42L, -42L, Long.MIN_VALUE, Long.MAX_VALUE)) {
            val artifact = ready(
                NativeExecutionPlanMaterializer.materialize(
                    plan(sql = SQL_SELECT_PG_TYPEOF, bindings = listOf(bigint(0, value))),
                    acceptAllValidator,
                ),
            )
            assertEquals("SELECT pg_typeof(CAST('$value' AS bigint))::text", artifact.executionSql)
        }
    }

    @Test
    fun admittedScalarTypesRemainExplicitAndProtectNegativeTokenBoundaries() {
        val bindings = listOf(
            binding(0, InputValue.IntegerValue(BigInteger.valueOf(-128)), JAVA_BYTE, "TINYINT", HANDLER_BYTE),
            binding(1, InputValue.IntegerValue(BigInteger.valueOf(32767)), JAVA_SHORT, "SMALLINT", HANDLER_SHORT),
            binding(2, InputValue.IntegerValue(BigInteger.valueOf(Int.MIN_VALUE.toLong())), JAVA_INTEGER, "INTEGER", HANDLER_INTEGER),
            binding(3, InputValue.DecimalValue(BigDecimal("0.1")), JAVA_FLOAT, "REAL", HANDLER_FLOAT),
            binding(4, InputValue.DecimalValue(BigDecimal("0.1")), JAVA_DOUBLE, "DOUBLE", HANDLER_DOUBLE),
            binding(5, InputValue.DecimalValue(BigDecimal("42")), JAVA_BIG_DECIMAL, JDBC_DECIMAL, HANDLER_BIG_DECIMAL),
            binding(6, InputValue.DecimalValue(BigDecimal("13.7500")), JAVA_BIG_DECIMAL, JDBC_DECIMAL, HANDLER_BIG_DECIMAL),
            varchar(7, "O'Reilly\\path"),
        )
        val artifact = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan(sql = "SELECT ?, ?, ?, ?, ?, ?, ?, ?", bindings = bindings, modes = JdbcBindingModes(postgresBinaryFloat4 = true, postgresVarchar = true)),
                acceptAllValidator,
            ),
        )
        assertEquals(
            "SELECT CAST('-128' AS smallint), CAST('32767' AS smallint), CAST('-2147483648' AS integer), " +
                "CAST('0.1' AS real), CAST('0.1' AS double precision), CAST('42' AS numeric), " +
                "CAST('13.7500' AS numeric), CAST(E'O''Reilly\\\\path' AS varchar)",
            artifact.executionSql,
        )
    }

    @Test
    fun negativeNumericSubstitutionNeverFormsLineCommentAcrossDialects() {
        val negativeInt = binding(
            0,
            InputValue.IntegerValue(BigInteger.valueOf(-5)),
            JAVA_INTEGER,
            null,
            HANDLER_INTEGER,
        )
        val expectedByDialect = mapOf(
            SqlDialect.POSTGRESQL to "SELECT balance-CAST('-5' AS integer) FROM accounts WHERE id = 1",
            SqlDialect.MYSQL to SQL_BALANCE_NEG_FIVE,
            SqlDialect.ORACLE to SQL_BALANCE_NEG_FIVE,
            SqlDialect.MSSQL to SQL_BALANCE_NEG_FIVE,
            SqlDialect.H2 to "SELECT balance-CAST('-5' AS INTEGER) FROM accounts WHERE id = 1",
            SqlDialect.SQLITE to "SELECT balance-(-5 + 0) FROM accounts WHERE id = 1",
        )
        expectedByDialect.forEach { (dialect, expectedSql) ->
            val artifact = ready(
                NativeExecutionPlanMaterializer.materialize(
                    plan(
                        sql = "SELECT balance-? FROM accounts WHERE id = 1",
                        bindings = listOf(negativeInt),
                        databaseId = null,
                        sqlDialect = dialect,
                    ),
                    acceptAllValidator,
                ),
            )
            assertEquals(dialect.name, expectedSql, artifact.executionSql)
        }
    }

    @Test
    fun untypedJdbcTypeNullResolvesDeterministicallyAcrossAllSixDialects() {
        val uuid = UUID.fromString("123e4567-e89b-12d3-a456-426614174000")
        val instant = Instant.parse("2026-11-18T03:00:17Z")
        val offsetDateTime = OffsetDateTime.of(2026, 11, 18, 12, 34, 56, 0, ZoneOffset.ofHours(9))
        val bindings = listOf(
            binding(0, InputValue.Text("a\\b"), JAVA_STRING, null, HANDLER_STRING),
            binding(1, InputValue.BooleanValue(true), JAVA_BOOLEAN, null, HANDLER_BOOLEAN),
            binding(2, InputValue.UuidValue(uuid), "java.util.UUID", null, HANDLER_OBJECT),
            binding(3, InputValue.ArrayValue(listOf(InputValue.IntegerValue(BigInteger.valueOf(10)))), JAVA_BYTE_ARRAY, null, HANDLER_BYTE_ARRAY),
            binding(4, InputValue.Text("A"), "java.lang.Character", null, "org.apache.ibatis.type.CharacterTypeHandler"),
            binding(5, InputValue.NullValue, JAVA_OBJECT, null, HANDLER_OBJECT, effectiveJdbcType = java.sql.JDBCType.OTHER.name),
        )

        val uuidTextBindings = bindings.toMutableList().apply { this[2] = varchar(2, uuid.toString()) }
        val mysql = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan(SQL_SELECT_SIX_Q, uuidTextBindings, databaseId = DB_MYSQL, sqlDialect = SqlDialect.MYSQL),
                acceptAllValidator,
            ),
        )
        assertEquals(
            "SELECT CAST(CONVERT(X'615c62' USING utf8mb4) AS CHAR), TRUE, ('$uuid'), X'0a', ('A'), NULL",
            mysql.executionSql,
        )

        val oracleOther = plan(SQL_SELECT_SIX_Q, uuidTextBindings, DB_ORACLE, SqlDialect.ORACLE)
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(oracleOther, acceptAllValidator),
            PreparedPlanSqlMaterializationFailureKind.BINDING_METADATA_UNSUPPORTED,
            CODE_BINDING_METADATA_UNSUPPORTED,
        )
        val oracleBindings = uuidTextBindings.dropLast(1) + typedNull(5, java.sql.JDBCType.INTEGER.name)
        val oracle = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan(SQL_SELECT_SIX_Q, oracleBindings, databaseId = DB_ORACLE, sqlDialect = SqlDialect.ORACLE),
                acceptAllValidator,
            ),
        )
        assertEquals(
            "SELECT CAST('a\\b' AS VARCHAR2(4000)), (1 + 0), CAST('$uuid' AS VARCHAR2(4000)), HEXTORAW('0a'), CAST('A' AS VARCHAR2(4000)), CAST(NULL AS NUMBER)",
            oracle.executionSql,
        )

        val mssqlBindings = bindings.toMutableList().apply {
            this[0] = nationalText(0, "a\\b")
            this[4] = nationalText(4, "A")
            this[5] = typedNull(5, java.sql.JDBCType.INTEGER.name)
        }
        val mssql = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan(SQL_SELECT_SIX_Q, mssqlBindings, databaseId = DB_MSSQL, sqlDialect = SqlDialect.MSSQL),
                acceptAllValidator,
            ),
        )
        assertEquals(
            "SELECT CAST(N'a\\b' AS nvarchar(4000)), CAST(1 AS bit), CAST('$uuid' AS uniqueidentifier), " +
                "CAST(0x0a AS varbinary(8000)), CAST(N'A' AS nvarchar(4000)), CAST(NULL AS int)",
            mssql.executionSql,
        )

        val h2 = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan(SQL_SELECT_SIX_Q, bindings, databaseId = "H2", sqlDialect = SqlDialect.H2),
                acceptAllValidator,
            ),
        )
        assertEquals(
            "SELECT 'a\\b', TRUE, CAST('$uuid' AS uuid), X'0a', 'A', NULL",
            h2.executionSql,
        )

        val sqlite = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan(SQL_SELECT_SIX_Q, bindings, databaseId = DB_SQLITE, sqlDialect = SqlDialect.SQLITE),
                acceptAllValidator,
            ),
        )
        assertEquals(
            "SELECT 'a\\b', (1 + 0), '$uuid', X'0a', 'A', NULL",
            sqlite.executionSql,
        )

        val temporalBindings = listOf(
            binding(0, InputValue.InstantValue(instant), JAVA_INSTANT, null, HANDLER_INSTANT),
            binding(1, InputValue.OffsetDateTimeValue(offsetDateTime), JAVA_OFFSET_DATE_TIME, null, HANDLER_OFFSET_DATE_TIME),
        )
        val pgInstant = plan("SELECT ?::timestamp", temporalBindings.take(1), DB_POSTGRESQL, SqlDialect.POSTGRESQL)
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(pgInstant, acceptAllValidator),
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            CODE_BINDING_VALUE_UNSUPPORTED,
        )
        val offsetOnly = listOf(temporalBindings.last().copy(index = 0))
        val pgOffsetPlan = plan(SQL_SELECT_ONE_Q, offsetOnly, DB_POSTGRESQL, SqlDialect.POSTGRESQL)
        assertEquals(
            "SELECT TIMESTAMPTZ '2026-11-18T12:34:56+09:00'",
            ready(NativeExecutionPlanMaterializer.materialize(pgOffsetPlan, acceptAllValidator)).executionSql,
        )
        // MySQL has no timezone-aware TIMESTAMP literal independent of session time_zone;
        // Instant and OffsetDateTime fail closed rather than risking DST ambiguity via FROM_UNIXTIME.
        temporalBindings.forEach { tzTemporal ->
            assertFailure(
                NativeExecutionPlanMaterializer.materialize(plan(SQL_SELECT_ONE_Q, listOf(tzTemporal.copy(index = 0)), DB_MYSQL, SqlDialect.MYSQL), acceptAllValidator),
                PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
                CODE_BINDING_VALUE_UNSUPPORTED,
            )
        }
        val oracleInstant = plan(SQL_SELECT_ONE_Q, temporalBindings.take(1), DB_ORACLE, SqlDialect.ORACLE)
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(oracleInstant, acceptAllValidator),
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            CODE_BINDING_VALUE_UNSUPPORTED,
        )
        val oracleOffset = plan(SQL_SELECT_ONE_Q, offsetOnly, DB_ORACLE, SqlDialect.ORACLE)
        assertEquals(
            "SELECT TIMESTAMP '2026-11-18 12:34:56 +09:00'",
            ready(NativeExecutionPlanMaterializer.materialize(oracleOffset, acceptAllValidator)).executionSql,
        )
        assertEquals(
            "SELECT CAST('2026-11-18T12:34:56+09:00' AS datetimeoffset)",
            ready(NativeExecutionPlanMaterializer.materialize(plan(SQL_SELECT_ONE_Q, offsetOnly, DB_MSSQL, SqlDialect.MSSQL), acceptAllValidator)).executionSql,
        )
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(
                plan(SQL_SELECT_ONE_Q, temporalBindings.take(1), "H2", SqlDialect.H2),
                acceptAllValidator,
            ),
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            CODE_BINDING_VALUE_UNSUPPORTED,
        )
        val h2OffsetPlan = plan(SQL_SELECT_ONE_Q, offsetOnly, "H2", SqlDialect.H2)
        assertEquals(
            "SELECT TIMESTAMP WITH TIME ZONE '2026-11-18 12:34:56+09:00'",
            ready(NativeExecutionPlanMaterializer.materialize(h2OffsetPlan, acceptAllValidator)).executionSql,
        )
    }

    @Test
    fun h2NullKeepsMixedCoalesceUntyped() {
        val nulls = listOf(
            typedNull(0, java.sql.JDBCType.INTEGER.name),
            binding(0, InputValue.NullValue, JAVA_INTEGER, null, HANDLER_INTEGER, java.sql.JDBCType.OTHER.name),
        )
        for (value in nulls) {
            val plan = plan("SELECT COALESCE(?, 'fallback')", listOf(value), "H2", SqlDialect.H2)
            val artifact = ready(NativeExecutionPlanMaterializer.materialize(plan, acceptAllValidator))
            assertEquals("SELECT COALESCE(NULL, 'fallback')", artifact.executionSql)
        }
    }

    @Test
    fun h2AndPostgresRejectZoneDependentJdbcSettersIncludingUnknownHandlerFallback() {
        val date = InputValue.DateValue(LocalDate.of(2026, 1, 1))
        val time = InputValue.TimeValue(LocalTime.of(12, 34, 56))
        val timestamp = InputValue.DateTimeValue(date.value.atTime(time.value))
        val sqlTimestamp = binding(0, timestamp, "java.sql.Timestamp", JDBC_TIMESTAMP, "org.apache.ibatis.type.SqlTimestampTypeHandler")
        val oraclePlan = plan(SQL_SELECT_ONE_Q, listOf(sqlTimestamp), DB_ORACLE, SqlDialect.ORACLE)
        assertEquals(
            "SELECT TIMESTAMP '2026-01-01 12:34:56'",
            ready(NativeExecutionPlanMaterializer.materialize(oraclePlan, acceptAllValidator)).executionSql,
        )
        val jdbc = listOf(
            binding(0, date, "java.sql.Date", "DATE", HANDLER_SQL_DATE),
            binding(0, time, "java.sql.Time", "TIME", "org.apache.ibatis.type.SqlTimeTypeHandler"),
            sqlTimestamp,
            binding(0, date, "java.util.Date", "DATE", "org.apache.ibatis.type.DateOnlyTypeHandler"),
            binding(0, time, "java.util.Date", "TIME", "org.apache.ibatis.type.TimeOnlyTypeHandler"),
        )
        for (direct in jdbc) {
            val cast = if (direct.value is InputValue.TimeValue) "timetz" else "timestamptz"
            for (candidate in listOf(direct, withUnknownHandler(direct))) {
                val bindings = listOf(candidate)
                for (plan in listOf(
                    plan(SQL_SELECT_ONE_Q, bindings, "H2", SqlDialect.H2),
                    plan("SELECT ?::$cast", bindings, DB_POSTGRESQL, SqlDialect.POSTGRESQL),
                )) {
                    assertFailure(
                        NativeExecutionPlanMaterializer.materialize(plan, acceptAllValidator),
                        PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
                        CODE_BINDING_VALUE_UNSUPPORTED,
                    )
                }
            }
        }
        val local = listOf(
            binding(0, date, JAVA_LOCAL_DATE, null, HANDLER_LOCAL_DATE),
            binding(1, time, JAVA_LOCAL_TIME, null, HANDLER_LOCAL_TIME),
            binding(2, timestamp, JAVA_LOCAL_DATE_TIME, null, HANDLER_LOCAL_DATE_TIME),
        )
        for (bindings in listOf(local, local.map(::withUnknownHandler))) {
            val plan = plan(SQL_SELECT_THREE_Q, bindings, "H2", SqlDialect.H2)
            assertEquals(
                "SELECT DATE '2026-01-01', TIME '12:34:56', TIMESTAMP '2026-01-01 12:34:56'",
                ready(NativeExecutionPlanMaterializer.materialize(plan, acceptAllValidator)).executionSql,
            )
        }
        val nullPlan = plan(SQL_SELECT_ONE_Q, listOf(typedNull(0, JDBC_TIMESTAMP)), "H2", SqlDialect.H2)
        assertEquals(
            "SELECT NULL",
            ready(NativeExecutionPlanMaterializer.materialize(nullPlan, acceptAllValidator)).executionSql,
        )
        for (candidate in listOf(sqlTimestamp, withUnknownHandler(sqlTimestamp))) {
            assertFailure(
                NativeExecutionPlanMaterializer.materialize(
                    plan(SQL_SELECT_ONE_Q, listOf(candidate), DB_MYSQL, SqlDialect.MYSQL),
                    acceptAllValidator,
                ),
                PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
                CODE_BINDING_VALUE_UNSUPPORTED,
            )
        }
        val mysqlLocalDateTime = binding(0, timestamp, JAVA_LOCAL_DATE_TIME, null, HANDLER_LOCAL_DATE_TIME)
        val mysqlSqlDate = binding(0, date, "java.sql.Date", "DATE", HANDLER_SQL_DATE)
        assertEquals(
            "SELECT TIMESTAMP '2026-01-01 12:34:56'",
            ready(
                NativeExecutionPlanMaterializer.materialize(
                    plan(SQL_SELECT_ONE_Q, listOf(mysqlLocalDateTime), DB_MYSQL, SqlDialect.MYSQL),
                    acceptAllValidator,
                ),
            ).executionSql,
        )
        assertEquals(
            "SELECT DATE '2026-01-01'",
            ready(
                NativeExecutionPlanMaterializer.materialize(
                    plan(SQL_SELECT_ONE_Q, listOf(mysqlSqlDate), DB_MYSQL, SqlDialect.MYSQL),
                    acceptAllValidator,
                ),
            ).executionSql,
        )
    }

    private fun withUnknownHandler(binding: PreparedBinding): PreparedBinding = binding.copy(
        metadata = binding.metadata.copy(
            mappingJavaTypeIdentity = JAVA_OBJECT,
            typeHandlerIdentity = "org.apache.ibatis.type.UnknownTypeHandler",
        ),
    )

    @Test
    fun sqliteTemporalTypesAndOracleTimeFailClosed() {
        val sqliteCases = listOf(
            binding(0, InputValue.DateValue(LocalDate.of(2026, 11, 18)), JAVA_LOCAL_DATE, null, HANDLER_LOCAL_DATE),
            binding(0, InputValue.TimeValue(LocalTime.of(12, 34, 56)), JAVA_LOCAL_TIME, null, HANDLER_LOCAL_TIME),
            binding(0, InputValue.DateTimeValue(LocalDateTime.of(2026, 11, 18, 12, 34, 56)), JAVA_LOCAL_DATE_TIME, null, HANDLER_LOCAL_DATE_TIME),
            binding(0, InputValue.InstantValue(Instant.parse("2026-11-18T03:00:17Z")), JAVA_INSTANT, null, HANDLER_INSTANT),
            binding(0, InputValue.OffsetDateTimeValue(OffsetDateTime.of(2026, 11, 18, 12, 34, 56, 0, ZoneOffset.UTC)), JAVA_OFFSET_DATE_TIME, null, HANDLER_OFFSET_DATE_TIME),
        )
        sqliteCases.forEach { temporal ->
            assertFailure(
                NativeExecutionPlanMaterializer.materialize(
                    plan(SQL_SELECT_ONE_Q, listOf(temporal), DB_SQLITE, SqlDialect.SQLITE),
                    acceptAllValidator,
                ),
                PreparedPlanSqlMaterializationFailureKind.BINDING_METADATA_UNSUPPORTED,
                CODE_BINDING_METADATA_UNSUPPORTED,
            )
        }

        val oracleTime = binding(
            0,
            InputValue.TimeValue(LocalTime.of(12, 34, 56)),
            JAVA_LOCAL_TIME,
            null,
            HANDLER_LOCAL_TIME,
        )
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(
                plan(SQL_SELECT_ONE_Q, listOf(oracleTime), DB_ORACLE, SqlDialect.ORACLE),
                acceptAllValidator,
            ),
            PreparedPlanSqlMaterializationFailureKind.BINDING_METADATA_UNSUPPORTED,
            CODE_BINDING_METADATA_UNSUPPORTED,
        )
    }

    @Test
    fun mssqlDecimalPrecisionOverflowFailsClosed() {
        val overflow = binding(
            0,
            InputValue.DecimalValue(BigDecimal("9".repeat(39))),
            JAVA_BIG_DECIMAL,
            null,
            HANDLER_BIG_DECIMAL,
        )
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(
                plan(SQL_SELECT_ONE_Q, listOf(overflow), DB_MSSQL, SqlDialect.MSSQL),
                acceptAllValidator,
            ),
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            CODE_BINDING_VALUE_UNSUPPORTED,
        )
    }

    @Test
    fun temporalFormattingUsesAsciiDigitsRegardlessOfDefaultLocale() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            val bindings = listOf(
                binding(0, InputValue.TimeValue(LocalTime.of(12, 34, 56, 123_000_000)), JAVA_LOCAL_TIME, null, HANDLER_LOCAL_TIME),
                binding(1, InputValue.OffsetDateTimeValue(OffsetDateTime.of(2026, 11, 18, 12, 34, 56, 500_000_000, ZoneOffset.ofHoursMinutes(9, 30))), JAVA_OFFSET_DATE_TIME, null, HANDLER_OFFSET_DATE_TIME),
                binding(
                    2,
                    InputValue.OffsetDateTimeValue(Instant.ofEpochSecond(1_794_970_817L, 500_000).atOffset(ZoneOffset.UTC)),
                    JAVA_OFFSET_DATE_TIME,
                    null,
                    HANDLER_OFFSET_DATE_TIME,
                ),
            )
            val pg = ready(
                NativeExecutionPlanMaterializer.materialize(
                    plan(SQL_SELECT_THREE_Q, bindings, DB_POSTGRESQL, SqlDialect.POSTGRESQL),
                    acceptAllValidator,
                ),
            )
            assertEquals(
                "SELECT TIME '12:34:56.123', TIMESTAMPTZ '2026-11-18T12:34:56.5+09:30', TIMESTAMPTZ '2026-11-18T03:00:17.0005+00:00'",
                pg.executionSql,
            )
            val mysql = ready(
                NativeExecutionPlanMaterializer.materialize(
                    plan(SQL_SELECT_ONE_Q, listOf(bindings[0]), DB_MYSQL, SqlDialect.MYSQL, mysqlFractionalSeconds = true),
                    acceptAllValidator,
                ),
            )
            assertEquals("SELECT TIME '12:34:56.123'", mysql.executionSql)
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun offsetDateTimeWithSecondsPreservesOrFailsClosedByDialect() {
        val secondOffset = OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.ofHoursMinutesSeconds(5, 30, 45))
        val b = binding(
            0,
            InputValue.OffsetDateTimeValue(secondOffset),
            JAVA_OFFSET_DATE_TIME,
            null,
            HANDLER_OFFSET_DATE_TIME,
        )

        assertEquals(
            "SELECT TIMESTAMPTZ '2026-01-01T00:00:00+05:30:45'",
            ready(NativeExecutionPlanMaterializer.materialize(plan(SQL_SELECT_ONE_Q, listOf(b), DB_POSTGRESQL, SqlDialect.POSTGRESQL), acceptAllValidator)).executionSql,
        )
        assertEquals(
            "SELECT TIMESTAMP WITH TIME ZONE '2026-01-01 00:00:00+05:30:45'",
            ready(NativeExecutionPlanMaterializer.materialize(plan(SQL_SELECT_ONE_Q, listOf(b), "H2", SqlDialect.H2), acceptAllValidator)).executionSql,
        )
        // Oracle, MSSQL, and MySQL (without verified UTC session) fail closed
        listOf(
            DB_ORACLE to SqlDialect.ORACLE,
            DB_MSSQL to SqlDialect.MSSQL,
            DB_MYSQL to SqlDialect.MYSQL,
        ).forEach { (dbId, dialect) ->
            assertFailure(
                NativeExecutionPlanMaterializer.materialize(plan(SQL_SELECT_ONE_Q, listOf(b), dbId, dialect), acceptAllValidator),
                PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
                CODE_BINDING_VALUE_UNSUPPORTED,
            )
        }
    }

    @Test
    fun sqliteKeepsJdbcStorageClassesAndWidenedFloatValues() {
        val bindings = listOf(
            binding(0, InputValue.IntegerValue(BigInteger.ONE), JAVA_BIG_INTEGER, null, HANDLER_BIG_INTEGER),
            binding(1, InputValue.IntegerValue(BigInteger.ONE), JAVA_INTEGER, null, HANDLER_INTEGER),
            binding(2, InputValue.DecimalValue(BigDecimal("0.1")), JAVA_FLOAT, null, HANDLER_FLOAT),
            binding(3, InputValue.DecimalValue(BigDecimal("-0.1")), JAVA_FLOAT, null, HANDLER_FLOAT),
            binding(4, InputValue.DecimalValue(BigDecimal("0.1")), JAVA_DOUBLE, null, HANDLER_DOUBLE),
        )
        val plan = plan("SELECT ?, ?, ?, ?, ?", bindings, DB_SQLITE, SqlDialect.SQLITE)
        val sql = ready(NativeExecutionPlanMaterializer.materialize(plan, acceptAllValidator)).executionSql
        assertEquals(
            "SELECT '1', (1 + 0), (CAST(13421773 AS REAL) / CAST(134217728 AS REAL)), " +
                "(CAST(-13421773 AS REAL) / CAST(134217728 AS REAL)), " +
                "(CAST(3602879701896397 AS REAL) / CAST(36028797018963968 AS REAL))",
            sql,
        )
        val sqliteTricky = binding(0, InputValue.DecimalValue(BigDecimal("354272.1932613432")), JAVA_DOUBLE, null, HANDLER_DOUBLE)
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("(CAST(6086349935758643 AS REAL) / CAST(17179869184 AS REAL))"),
            SqlDialectLiteralRenderer.render(SqlDialect.SQLITE, sqliteTricky),
        )
        val subnormal = binding(0, InputValue.DecimalValue(BigDecimal("4.9E-324")), JAVA_DOUBLE, null, HANDLER_DOUBLE)
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.ValueUnsupported,
            SqlDialectLiteralRenderer.render(SqlDialect.SQLITE, subnormal),
        )
        val nonFinite = binding(0, InputValue.DecimalValue(BigDecimal("1E400")), JAVA_DOUBLE, null, HANDLER_DOUBLE)
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.ValueUnsupported,
            SqlDialectLiteralRenderer.render(SqlDialect.SQLITE, nonFinite),
        )
        val zeroDouble = binding(0, InputValue.DecimalValue(BigDecimal("0.0")), JAVA_DOUBLE, null, HANDLER_DOUBLE)
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("(+CAST(0 AS REAL))"),
            SqlDialectLiteralRenderer.render(SqlDialect.SQLITE, zeroDouble),
        )
        val unitDouble = binding(0, InputValue.DecimalValue(BigDecimal("1.0")), JAVA_DOUBLE, null, HANDLER_DOUBLE)
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("(+CAST(1 AS REAL))"),
            SqlDialectLiteralRenderer.render(SqlDialect.SQLITE, unitDouble),
        )
        val chainedDiv = binding(0, InputValue.DecimalValue(BigDecimal("0.0001")), JAVA_DOUBLE, null, HANDLER_DOUBLE)
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready(
                "((CAST(7378697629483821 AS REAL) / CAST(4611686018427387904 AS REAL)) / CAST(16 AS REAL))",
            ),
            SqlDialectLiteralRenderer.render(SqlDialect.SQLITE, chainedDiv),
        )
        val maxFloat = binding(0, InputValue.DecimalValue(BigDecimal(Float.MAX_VALUE.toString())), JAVA_FLOAT, null, HANDLER_FLOAT)
        assertTrue(SqlDialectLiteralRenderer.render(SqlDialect.SQLITE, maxFloat) is SqlDialectLiteralRenderer.RenderResult.Ready)
        val largeDouble = binding(0, InputValue.DecimalValue(BigDecimal("1E30")), JAVA_DOUBLE, null, HANDLER_DOUBLE)
        assertTrue(SqlDialectLiteralRenderer.render(SqlDialect.SQLITE, largeDouble) is SqlDialectLiteralRenderer.RenderResult.Ready)
        val tinyFloat = binding(0, InputValue.DecimalValue(BigDecimal("1E-30")), JAVA_FLOAT, null, HANDLER_FLOAT)
        assertTrue(SqlDialectLiteralRenderer.render(SqlDialect.SQLITE, tinyFloat) is SqlDialectLiteralRenderer.RenderResult.Ready)
    }

    @Test
    fun sqliteIntegersAndBooleansRenderAsNonPositionalExpressions() {
        val bindings = listOf(
            binding(0, InputValue.IntegerValue(BigInteger.TWO), JAVA_INTEGER, null, HANDLER_INTEGER),
            binding(1, InputValue.IntegerValue(BigInteger.valueOf(-3)), JAVA_INTEGER, null, HANDLER_INTEGER),
            binding(2, InputValue.BooleanValue(true), JAVA_BOOLEAN, null, HANDLER_BOOLEAN),
            binding(3, InputValue.BooleanValue(false), JAVA_BOOLEAN, null, HANDLER_BOOLEAN),
        )
        val sql = "SELECT a, b FROM t ORDER BY ? LIMIT ? OFFSET ?; SELECT ?"
        val rendered = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan(sql, bindings, DB_SQLITE, SqlDialect.SQLITE),
                acceptAllValidator,
            ),
        ).executionSql
        assertEquals("SELECT a, b FROM t ORDER BY (2 + 0) LIMIT (-3 + 0) OFFSET (1 + 0); SELECT (0 + 0)", rendered)
    }

    @Test
    fun nonNegativeIntegersRenderAsNonPositionalExpressionsAcrossDialects() {
        val onePlusZero = "(1 + 0)"
        val zeroPlusZero = "(0 + 0)"
        val one = binding(0, InputValue.IntegerValue(BigInteger.ONE), JAVA_INTEGER, null, HANDLER_INTEGER)
        val expected = mapOf(
            SqlDialect.POSTGRESQL to "CAST('1' AS integer)",
            SqlDialect.MYSQL to onePlusZero,
            SqlDialect.ORACLE to onePlusZero,
            SqlDialect.MSSQL to "CAST(1 AS int)",
            SqlDialect.H2 to "CAST('1' AS INTEGER)",
            SqlDialect.SQLITE to onePlusZero,
        )
        expected.forEach { (dialect, literal) ->
            assertEquals(dialect.name, SqlDialectLiteralRenderer.RenderResult.Ready(literal), SqlDialectLiteralRenderer.render(dialect, one))
        }
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("1"),
            SqlDialectLiteralRenderer.render(SqlDialect.MYSQL, one, mysqlLimit = true),
        )
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("1"),
            SqlDialectLiteralRenderer.render(SqlDialect.MYSQL, one, mysqlBareInteger = true),
        )
        val bigFive = binding(0, InputValue.IntegerValue(BigInteger.valueOf(5)), JAVA_BIG_INTEGER, null, HANDLER_BIG_INTEGER)
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("5"),
            SqlDialectLiteralRenderer.render(SqlDialect.MYSQL, bigFive, mysqlBareInteger = true),
        )
        val negBig = binding(0, InputValue.IntegerValue(BigInteger.valueOf(-1)), JAVA_BIG_INTEGER, null, HANDLER_BIG_INTEGER)
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.ValueUnsupported,
            SqlDialectLiteralRenderer.render(SqlDialect.MYSQL, negBig, mysqlBareInteger = true),
        )
        val longMax = binding(0, InputValue.IntegerValue(BigInteger.valueOf(Long.MAX_VALUE)), JAVA_BIG_INTEGER, null, HANDLER_BIG_INTEGER)
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready(Long.MAX_VALUE.toString()),
            SqlDialectLiteralRenderer.render(SqlDialect.MYSQL, longMax, mysqlBareInteger = true),
        )
        val overflowLong = binding(0, InputValue.IntegerValue(BigInteger.ONE.shiftLeft(63)), JAVA_BIG_INTEGER, null, HANDLER_BIG_INTEGER)
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.ValueUnsupported,
            SqlDialectLiteralRenderer.render(SqlDialect.MYSQL, overflowLong, mysqlBareInteger = true),
        )
        val fractional = binding(0, InputValue.DecimalValue(BigDecimal("1.5")), JAVA_BIG_DECIMAL, null, HANDLER_BIG_DECIMAL)
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.ValueUnsupported,
            SqlDialectLiteralRenderer.render(SqlDialect.MYSQL, fractional, mysqlBareInteger = true),
        )
        val bareBool = binding(0, InputValue.BooleanValue(true), JAVA_BOOLEAN, null, HANDLER_BOOLEAN)
        val bareText = binding(0, InputValue.Text("5"), JAVA_STRING, null, HANDLER_STRING)
        val bareNull = binding(0, InputValue.NullValue, JAVA_INTEGER, null, HANDLER_INTEGER)
        for (nonInteger in listOf(bareBool, bareText, bareNull)) {
            assertEquals(
                SqlDialectLiteralRenderer.RenderResult.ValueUnsupported,
                SqlDialectLiteralRenderer.render(SqlDialect.MYSQL, nonInteger, mysqlBareInteger = true),
            )
        }
        val yenText = binding(0, InputValue.Text("\u00A5n"), JAVA_STRING, null, HANDLER_STRING)
        val wonText = binding(0, InputValue.Text("\u20A9'"), JAVA_STRING, null, HANDLER_STRING)
        val nonUtf8Modes = JdbcBindingModes(mysqlUtf8 = false)
        val utf8Modes = JdbcBindingModes(mysqlUtf8 = true)
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("CAST(CONVERT(X'c2a56e' USING utf8mb4) AS CHAR)"),
            SqlDialectLiteralRenderer.render(SqlDialect.MYSQL, yenText, bindingModes = nonUtf8Modes),
        )
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("CAST(CONVERT(X'e282a927' USING utf8mb4) AS CHAR)"),
            SqlDialectLiteralRenderer.render(SqlDialect.MYSQL, wonText, bindingModes = nonUtf8Modes),
        )
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("('\u00A5n')"),
            SqlDialectLiteralRenderer.render(SqlDialect.MYSQL, yenText, bindingModes = utf8Modes),
        )
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("('\u20A9''')"),
            SqlDialectLiteralRenderer.render(SqlDialect.MYSQL, wonText, bindingModes = utf8Modes),
        )
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready(onePlusZero),
            SqlDialectLiteralRenderer.render(
                SqlDialect.ORACLE,
                binding(0, InputValue.BooleanValue(true), JAVA_BOOLEAN, null, HANDLER_BOOLEAN),
            ),
        )
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready(zeroPlusZero),
            SqlDialectLiteralRenderer.render(
                SqlDialect.ORACLE,
                binding(0, InputValue.BooleanValue(false), JAVA_BOOLEAN, null, HANDLER_BOOLEAN),
            ),
        )
        for ((decimalText, expectedSql) in listOf(
            "1" to onePlusZero,
            "0" to zeroPlusZero,
            "1.5" to "1.5",
            "-5" to "(-5)",
        )) {
            val decimalBinding = binding(
                0,
                InputValue.DecimalValue(BigDecimal(decimalText)),
                JAVA_BIG_DECIMAL,
                null,
                HANDLER_BIG_DECIMAL,
            )
            assertEquals(
                decimalText,
                SqlDialectLiteralRenderer.RenderResult.Ready(expectedSql),
                SqlDialectLiteralRenderer.render(SqlDialect.ORACLE, decimalBinding),
            )
        }
    }

    @Test
    fun postgresDateUsesEraAndDateSpecificBounds() {
        val first = LocalDate.of(-4712, 1, 1)
        val last = LocalDate.of(5874897, 12, 31)
        val zero = LocalDate.of(0, 1, 1)
        for ((date, expected) in listOf(
            first to "4713-01-01 BC",
            zero to "0001-01-01 BC",
            LocalDate.of(10000, 1, 1) to "10000-01-01",
            last to "5874897-12-31",
        )) {
            val input = binding(0, InputValue.DateValue(date), JAVA_LOCAL_DATE, null, HANDLER_LOCAL_DATE)
            assertEquals(
                SqlDialectLiteralRenderer.RenderResult.Ready("DATE '$expected'"),
                SqlDialectLiteralRenderer.render(SqlDialect.POSTGRESQL, input),
            )
        }
        for (date in listOf(first.minusDays(1), LocalDate.of(-4713, 11, 24), last.plusDays(1))) {
            assertEquals(
                SqlDialectLiteralRenderer.RenderResult.ValueUnsupported,
                SqlTemporalLiteralRenderer.renderDate(SqlDialect.POSTGRESQL, date),
            )
        }
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("DATE '0000-01-01'"),
            SqlTemporalLiteralRenderer.renderDate(SqlDialect.H2, zero),
        )
    }

    @Test
    fun sqliteRejectsBigIntegerOutsideSigned64BitAndRendersLongMinSafely() {
        val overflow = binding(
            0,
            InputValue.IntegerValue(BigInteger("9223372036854775809")),
            JAVA_BIG_INTEGER,
            null,
            HANDLER_BIG_INTEGER,
        )
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(
                plan(SQL_SELECT_ONE_Q, listOf(overflow), DB_SQLITE, SqlDialect.SQLITE),
                acceptAllValidator,
            ),
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            CODE_BINDING_VALUE_UNSUPPORTED,
        )

        val longMin = binding(
            0,
            InputValue.IntegerValue(BigInteger.valueOf(Long.MIN_VALUE)),
            JAVA_LONG,
            null,
            HANDLER_LONG,
        )
        assertEquals(
            "SELECT (-9223372036854775807 - 1)",
            ready(
                NativeExecutionPlanMaterializer.materialize(
                    plan(SQL_SELECT_ONE_Q, listOf(longMin), DB_SQLITE, SqlDialect.SQLITE),
                    acceptAllValidator,
                ),
            ).executionSql,
        )

        // SQLite has no lossless exact DECIMAL storage class: BigDecimal must fail closed rather
        // than emitting numeric literals that SQLite rounds to IEEE-754 REAL.
        listOf(
            BigDecimal("12.34"),
            BigDecimal("0.123456789012345678901234567890"),
        ).forEach { decimal ->
            val bigDec = binding(
                0,
                InputValue.DecimalValue(decimal),
                JAVA_BIG_DECIMAL,
                null,
                HANDLER_BIG_DECIMAL,
            )
            assertFailure(
                NativeExecutionPlanMaterializer.materialize(
                    plan(SQL_SELECT_ONE_Q, listOf(bigDec), DB_SQLITE, SqlDialect.SQLITE),
                    acceptAllValidator,
                ),
                PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
                CODE_BINDING_VALUE_UNSUPPORTED,
            )
        }
    }

    @Test
    fun mssqlSetByteUsesUnsignedTinyintWhileSetShortKeepsSign() {
        for (value in listOf(-128, -1, 0, 42, 127)) {
            val input = InputValue.IntegerValue(value.toBigInteger())
            val parameters = listOf(
                binding(0, input, JAVA_BYTE, null, HANDLER_BYTE),
                binding(1, input, JAVA_BYTE, java.sql.JDBCType.TINYINT.name, HANDLER_BYTE),
                binding(2, input, JAVA_SHORT, null, HANDLER_SHORT),
            )
            val plan = plan(SQL_SELECT_THREE_Q, parameters, DB_MSSQL, SqlDialect.MSSQL)
            val tiny = "CAST(${if (value < 0) value + 256 else value} AS tinyint)"
            val artifact = ready(NativeExecutionPlanMaterializer.materialize(plan, acceptAllValidator))
            assertEquals("SELECT $tiny, $tiny, CAST($value AS smallint)", artifact.executionSql)
        }
    }

    @Test
    fun mssqlByteAndBinaryNullsRequireProvenJdbcTypes() {
        for (jdbc in listOf(null, java.sql.JDBCType.OTHER.name)) {
            val parameters = listOf(
                binding(0, InputValue.NullValue, JAVA_BYTE, null, HANDLER_BYTE, jdbc),
                binding(0, InputValue.NullValue, JAVA_BYTE_ARRAY, null, HANDLER_BYTE_ARRAY, jdbc),
            )
            for (parameter in parameters) {
                val plan = plan(SQL_SELECT_ONE_Q, listOf(parameter), DB_MSSQL, SqlDialect.MSSQL)
                assertFailure(
                    NativeExecutionPlanMaterializer.materialize(plan, acceptAllValidator),
                    PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
                    CODE_BINDING_VALUE_UNSUPPORTED,
                )
            }
        }
        val typed = binding(0, InputValue.NullValue, JAVA_BYTE, java.sql.JDBCType.TINYINT.name, HANDLER_BYTE)
        val plan = plan(SQL_SELECT_ONE_Q, listOf(typed), DB_MSSQL, SqlDialect.MSSQL)
        val artifact = ready(NativeExecutionPlanMaterializer.materialize(plan, acceptAllValidator))
        assertEquals("SELECT CAST(NULL AS tinyint)", artifact.executionSql)
    }

    @Test
    fun integerNegativeZeroCannotReachAFloatingSetter() {
        val zero = InputValue.IntegerValue(BigInteger.ZERO, negativeZero = true)
        val floating = listOf(
            binding(0, zero, JAVA_FLOAT, null, HANDLER_FLOAT),
            binding(0, zero, JAVA_DOUBLE, null, HANDLER_DOUBLE),
            binding(0, zero, JAVA_FLOAT, java.sql.JDBCType.REAL.name, HANDLER_FLOAT),
            binding(0, zero, JAVA_DOUBLE, java.sql.JDBCType.DOUBLE.name, HANDLER_DOUBLE),
        )
        for (parameter in floating + floating.map(::withUnknownHandler)) {
            val plan = plan(SQL_SELECT_ONE_Q, listOf(parameter), "H2", SqlDialect.H2)
            assertFailure(
                NativeExecutionPlanMaterializer.materialize(plan, acceptAllValidator),
                PreparedPlanSqlMaterializationFailureKind.BINDING_METADATA_UNSUPPORTED,
                CODE_BINDING_METADATA_UNSUPPORTED,
            )
        }
        val integer = binding(0, zero, JAVA_INTEGER, null, HANDLER_INTEGER)
        val exact = plan(SQL_SELECT_ONE_Q, listOf(integer), "H2", SqlDialect.H2)
        assertEquals(
            "SELECT CAST('0' AS INTEGER)",
            ready(NativeExecutionPlanMaterializer.materialize(exact, acceptAllValidator)).executionSql,
        )
    }

    @Test
    fun floatingNegativeZeroCannotRenderAsPositiveZero() {
        val zero = InputValue.DecimalValue(BigDecimal.ZERO, negativeZero = true)
        for (parameter in listOf(
            binding(0, zero, JAVA_FLOAT, null, HANDLER_FLOAT),
            binding(0, zero, JAVA_DOUBLE, null, HANDLER_DOUBLE),
        )) {
            assertEquals(SqlDialectLiteralRenderer.RenderResult.ValueUnsupported, SqlDialectLiteralRenderer.render(SqlDialect.H2, parameter))
        }
    }

    @Test
    fun mssqlParameterWidthsUseUtf16UnitsAndByteCountsBeforeEscaping() {
        for ((size, width) in listOf(0 to "4000", 1 to "4000", 4000 to "4000", 4001 to "max")) {
            val value = "'".repeat(size)
            val result = SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, nationalText(0, value))
            assertEquals(SqlDialectLiteralRenderer.RenderResult.Ready("CAST(N'${"''".repeat(size)}' AS nvarchar($width))"), result)
        }
        for ((size, width) in listOf(0 to "8000", 1 to "8000", 8000 to "8000", 8001 to "max")) {
            val bytes = InputValue.ArrayValue(List(size) { InputValue.IntegerValue(BigInteger.ONE) })
            val parameter = binding(0, bytes, JAVA_BYTE_ARRAY, JDBC_VARBINARY, HANDLER_BYTE_ARRAY)
            val literal = "CAST(0x${"01".repeat(size)} AS varbinary($width))"
            assertEquals(SqlDialectLiteralRenderer.RenderResult.Ready(literal), SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, parameter))
        }
    }

    @Test
    fun mssqlOtherNullCannotInferATypeFromJava() {
        val other = java.sql.JDBCType.OTHER.name
        for (parameter in listOf(
            binding(0, InputValue.NullValue, JAVA_INTEGER, null, HANDLER_INTEGER, other),
            binding(0, InputValue.NullValue, JAVA_OBJECT, null, HANDLER_OBJECT, other),
        )) {
            assertEquals(SqlDialectLiteralRenderer.RenderResult.ValueUnsupported, SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, parameter))
        }
    }

    @Test
    fun postgresRequiresVerifiedVarcharForTextAndVarcharNulls() {
        val modes = JdbcBindingModes(postgresVarchar = true)
        for (parameter in listOf(
            varchar(0, "1"),
            binding(0, InputValue.Text("1"), JAVA_STRING, null, HANDLER_STRING),
            typedNull(0, JDBC_VARCHAR),
            binding(0, InputValue.NullValue, JAVA_OBJECT, null, HANDLER_OBJECT, JDBC_VARCHAR),
        )) {
            val dialect = SqlDialect.POSTGRESQL
            assertEquals(SqlDialectLiteralRenderer.RenderResult.ValueUnsupported, SqlDialectLiteralRenderer.render(dialect, parameter))
            assertTrue(SqlDialectLiteralRenderer.render(dialect, parameter, bindingModes = modes) is SqlDialectLiteralRenderer.RenderResult.Ready)
        }
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("CAST(NULL AS character)"),
            SqlDialectLiteralRenderer.render(SqlDialect.POSTGRESQL, typedNull(0, "CHAR")),
        )
    }

    @Test
    fun mssqlBinaryNullWidthControlsIsNullFallbackLength() {
        val sql = "SELECT DATALENGTH(ISNULL(?, CONVERT(varbinary(max), REPLICATE(CAST('x' AS varchar(max)), 9000))))"
        val widths = mapOf(
            java.sql.JDBCType.BINARY to "8000",
            java.sql.JDBCType.VARBINARY to "8000",
            java.sql.JDBCType.LONGVARBINARY to "max",
            java.sql.JDBCType.BLOB to "max",
        )
        for ((jdbc, width) in widths) {
            val effective = binding(0, InputValue.NullValue, JAVA_OBJECT, null, HANDLER_OBJECT, jdbc.name)
            for (parameter in listOf(typedNull(0, jdbc.name), effective)) {
                val plan = plan(sql, listOf(parameter), DB_MSSQL, SqlDialect.MSSQL)
                val artifact = ready(NativeExecutionPlanMaterializer.materialize(plan, acceptAllValidator))
                assertEquals(sql.replace("?", "CAST(NULL AS varbinary($width))"), artifact.executionSql)
            }
        }
    }

    @Test
    fun oracleFloatingNullsUseNumberForNvlFallbacks() {
        val sql = "SELECT NVL(?, 16777217) FROM dual"
        for (jdbc in listOf(java.sql.JDBCType.REAL, java.sql.JDBCType.FLOAT, java.sql.JDBCType.DOUBLE)) {
            val effective = binding(0, InputValue.NullValue, JAVA_OBJECT, null, HANDLER_OBJECT, jdbc.name)
            for (parameter in listOf(typedNull(0, jdbc.name), effective)) {
                val plan = plan(sql, listOf(parameter), DB_ORACLE, SqlDialect.ORACLE)
                val artifact = ready(NativeExecutionPlanMaterializer.materialize(plan, acceptAllValidator))
                assertEquals("SELECT NVL(CAST(NULL AS NUMBER), 16777217) FROM dual", artifact.executionSql)
            }
        }
    }

    @Test
    fun plainObjectHandlerCannotProveAnEnumName() {
        val text = binding(0, InputValue.Text("OPEN"), JAVA_OBJECT, JDBC_VARCHAR, HANDLER_OBJECT)
        assertEquals(SqlDialectLiteralRenderer.RenderResult.MetadataUnsupported, SqlDialectLiteralRenderer.render(SqlDialect.POSTGRESQL, text))
    }

    @Test
    fun mssqlExplicitNullDeclarationsMatchDriverTypes() {
        val sql = "SELECT SQL_VARIANT_PROPERTY(ISNULL(?, 0), 'BaseType')"
        for ((jdbc, type) in mapOf(java.sql.JDBCType.TINYINT to "tinyint", java.sql.JDBCType.REAL to "float")) {
            val effective = binding(0, InputValue.NullValue, JAVA_OBJECT, null, HANDLER_OBJECT, jdbc.name)
            for (parameter in listOf(typedNull(0, jdbc.name), effective)) {
                val plan = plan(sql, listOf(parameter), DB_MSSQL, SqlDialect.MSSQL)
                val artifact = ready(NativeExecutionPlanMaterializer.materialize(plan, acceptAllValidator))
                assertEquals(sql.replace("?", "CAST(NULL AS $type)"), artifact.executionSql)
            }
        }
    }

    @Test
    fun oracleRefusesDefaultOtherEvenWithKnownJavaType() {
        val other = java.sql.JDBCType.OTHER.name
        for (parameter in listOf(
            binding(0, InputValue.NullValue, JAVA_INTEGER, null, HANDLER_INTEGER, other),
            binding(0, InputValue.NullValue, JAVA_OBJECT, null, HANDLER_OBJECT, other),
        )) {
            assertEquals(SqlDialectLiteralRenderer.RenderResult.MetadataUnsupported, SqlDialectLiteralRenderer.render(SqlDialect.ORACLE, parameter))
        }
        val typed = typedNull(0, java.sql.JDBCType.INTEGER.name)
        assertEquals(SqlDialectLiteralRenderer.RenderResult.Ready("CAST(NULL AS NUMBER)"), SqlDialectLiteralRenderer.render(SqlDialect.ORACLE, typed))
    }

    @Test
    fun mysqlFractionalTimesRequireVerifiedTargetSettings() {
        val time = LocalTime.of(12, 34, 56, 123_456_000)
        val parameters = listOf(
            binding(0, InputValue.TimeValue(time), JAVA_LOCAL_TIME, null, HANDLER_LOCAL_TIME),
            binding(1, InputValue.DateTimeValue(LocalDate.of(2026, 1, 2).atTime(time)), JAVA_LOCAL_DATE_TIME, null, HANDLER_LOCAL_DATE_TIME),
        )
        for (parameter in parameters) {
            assertEquals(SqlDialectLiteralRenderer.RenderResult.ValueUnsupported, SqlDialectLiteralRenderer.render(SqlDialect.MYSQL, parameter))
        }
        val sql = "SELECT ?, ?"
        val verified = plan(sql, parameters, DB_MYSQL, SqlDialect.MYSQL, mysqlFractionalSeconds = true)
        val unverified = plan(sql, parameters, DB_MYSQL, SqlDialect.MYSQL)
        assertTrue(verified.fingerprint != unverified.fingerprint)
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(unverified, acceptAllValidator),
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            CODE_BINDING_VALUE_UNSUPPORTED,
        )
        val artifact = ready(NativeExecutionPlanMaterializer.materialize(verified, acceptAllValidator))
        assertEquals("SELECT TIME '12:34:56.123456', TIMESTAMP '2026-01-02 12:34:56.123456'", artifact.executionSql)
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("TIME '12:34:56'"),
            SqlTemporalLiteralRenderer.renderTime(SqlDialect.MYSQL, time.withNano(0)),
        )
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.ValueUnsupported,
            SqlTemporalLiteralRenderer.renderTime(SqlDialect.MYSQL, time.withNano(1), mysqlFractionalSeconds = true),
        )
    }

    @Test
    fun mssqlExactNullsPreserveTheJdbcScaleForFractionalIsNullFallbacks() {
        val sql = "SELECT ISNULL(?, 1.5)"
        val decimal = binding(0, InputValue.NullValue, JAVA_BIG_DECIMAL, JDBC_DECIMAL, HANDLER_BIG_DECIMAL)
        for (candidate in listOf(decimal, typedNull(0, JDBC_DECIMAL), typedNull(0, java.sql.JDBCType.NUMERIC.name))) {
            val plan = plan(sql, listOf(candidate), DB_MSSQL, SqlDialect.MSSQL)
            val result = ready(NativeExecutionPlanMaterializer.materialize(plan, acceptAllValidator))
            assertEquals("SELECT ISNULL(CAST(NULL AS decimal(38, 0)), 1.5)", result.executionSql)
        }
        // MyBatis defaults to OTHER without a JDBC type. Java type alone cannot prove a decimal setter.
        for (candidate in listOf(
            binding(0, InputValue.NullValue, JAVA_BIG_INTEGER, null, HANDLER_BIG_INTEGER, java.sql.JDBCType.OTHER.name),
            binding(0, InputValue.NullValue, JAVA_BIG_DECIMAL, null, HANDLER_BIG_DECIMAL, java.sql.JDBCType.OTHER.name),
        )) {
            val plan = plan(sql, listOf(candidate), DB_MSSQL, SqlDialect.MSSQL)
            assertFailure(
                NativeExecutionPlanMaterializer.materialize(plan, acceptAllValidator),
                PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
                CODE_BINDING_VALUE_UNSUPPORTED,
            )
        }
    }

    @Test
    fun nationalSettersAndSessionCollationsHaveDistinctTextContracts() {
        val value = nationalText(0, "한글")
        for (dialect in listOf(SqlDialect.POSTGRESQL, SqlDialect.ORACLE, SqlDialect.MYSQL)) {
            assertEquals(SqlDialectLiteralRenderer.RenderResult.ValueUnsupported, SqlDialectLiteralRenderer.render(dialect, value))
        }
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("('한글')"),
            SqlDialectLiteralRenderer.render(SqlDialect.MYSQL, value, bindingModes = JdbcBindingModes(mysqlUtf8 = true)),
        )
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("CAST(CONVERT(X'610062' USING utf8mb4) AS CHAR)"),
            SqlDialectLiteralRenderer.render(SqlDialect.MYSQL, varchar(0, "a\u0000b")),
        )
    }

    @Test
    fun mysqlStringLiteralsStaySeparateFromImplicitQuotedAliases() {
        val plain = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan("SELECT ? 'label'", listOf(varchar(0, "x")), DB_MYSQL, SqlDialect.MYSQL),
                acceptAllValidator,
            ),
        )
        assertEquals("SELECT ('x') 'label'", plain.executionSql)

        val explicitAs = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan("SELECT ? AS 'label'", listOf(varchar(0, "x")), DB_MYSQL, SqlDialect.MYSQL),
                acceptAllValidator,
            ),
        )
        assertEquals("SELECT ('x') AS 'label'", explicitAs.executionSql)

        val backslash = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan("SELECT ? 'label'", listOf(varchar(0, "a\\b")), DB_MYSQL, SqlDialect.MYSQL),
                acceptAllValidator,
            ),
        )
        assertEquals("SELECT CAST(CONVERT(X'615c62' USING utf8mb4) AS CHAR) 'label'", backslash.executionSql)
    }

    private val verifiedMssql = JdbcBindingModes(mssqlTime = true, mssqlDateTime2 = true)

    @Test
    fun unknownDriverModesRefuseUnprovenTypes() {
        val number = binding(0, InputValue.DecimalValue(BigDecimal.ONE), JAVA_FLOAT, null, HANDLER_FLOAT)
        val time = binding(0, InputValue.TimeValue(LocalTime.NOON), JAVA_LOCAL_TIME, null, HANDLER_LOCAL_TIME)
        val timestamp = binding(0, InputValue.DateTimeValue(LocalDate.of(2026, 1, 1).atStartOfDay()), JAVA_LOCAL_DATE_TIME, null, HANDLER_LOCAL_DATE_TIME)
        assertEquals(SqlDialectLiteralRenderer.RenderResult.ValueUnsupported, SqlDialectLiteralRenderer.render(SqlDialect.POSTGRESQL, number))
        for (parameter in listOf(time, timestamp, typedNull(0, JDBC_TIMESTAMP))) {
            assertEquals(SqlDialectLiteralRenderer.RenderResult.ValueUnsupported, SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, parameter))
        }
    }

    @Test
    fun mssqlRejectsConnectionDependentTimeAndTimestampSetters() {
        val date = LocalDate.of(2026, 1, 1)
        val time = LocalTime.of(12, 34, 56)
        val timestamp = InputValue.DateTimeValue(date.atTime(time))
        val setters = listOf(
            binding(0, InputValue.TimeValue(time), java.sql.Time::class.java.name, "TIME", "org.apache.ibatis.type.SqlTimeTypeHandler"),
            binding(0, timestamp, java.sql.Timestamp::class.java.name, JDBC_TIMESTAMP, "org.apache.ibatis.type.SqlTimestampTypeHandler"),
        )
        for (direct in setters) {
            for (candidate in listOf(direct, withUnknownHandler(direct))) {
                assertEquals(SqlDialectLiteralRenderer.RenderResult.ValueUnsupported, SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, candidate))
            }
        }
        val sqlDate = binding(0, InputValue.DateValue(date), java.sql.Date::class.java.name, "DATE", HANDLER_SQL_DATE)
        assertEquals(SqlDialectLiteralRenderer.RenderResult.Ready("CAST('2026-01-01' AS date)"), SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, sqlDate))
        assertEquals(SqlDialectLiteralRenderer.RenderResult.Ready("CAST(NULL AS datetime2)"), SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, typedNull(0, JDBC_TIMESTAMP), bindingModes = verifiedMssql))
    }

    @Test
    fun mssqlExactNumbersRequireAgreementBetweenPrecisionModes() {
        val digits = "9".repeat(38)
        fun integer(value: BigInteger) = binding(0, InputValue.IntegerValue(value), JAVA_BIG_INTEGER, null, HANDLER_BIG_INTEGER)
        fun decimal(value: BigDecimal) = binding(0, InputValue.DecimalValue(value), JAVA_BIG_DECIMAL, null, HANDLER_BIG_DECIMAL)
        for (candidate in listOf(integer(BigInteger.ONE), decimal(BigDecimal.ONE), decimal(BigDecimal("0.10")))) {
            assertEquals(SqlDialectLiteralRenderer.RenderResult.ValueUnsupported, SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, candidate))
        }
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("CAST('$digits' AS decimal(38, 0))"),
            SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, integer(digits.toBigInteger())),
        )
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("CAST('0.$digits' AS decimal(38, 38))"),
            SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, decimal("0.$digits".toBigDecimal())),
        )
    }

    @Test
    fun floatRenderingAccountsForJdbcWideningAndPreparationMode() {
        fun number(value: String) = binding(0, InputValue.DecimalValue(value.toBigDecimal()), JAVA_FLOAT, null, HANDLER_FLOAT)
        for (text in listOf("0.1", "-0.1")) {
            assertFailure(
                NativeExecutionPlanMaterializer.materialize(
                    plan(SQL_SELECT_ONE_Q, listOf(number(text)), DB_MYSQL, SqlDialect.MYSQL),
                    acceptAllValidator,
                ),
                PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
                CODE_BINDING_VALUE_UNSUPPORTED,
            )
        }
        for (text in listOf("1.0", "2.5")) {
            assertEquals(
                SqlDialectLiteralRenderer.RenderResult.Ready("${text}E0"),
                SqlDialectLiteralRenderer.render(SqlDialect.MYSQL, number(text)),
            )
        }
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("CAST(0.10000000149011612 AS float)"),
            SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, number("0.1")),
        )
        val sql = "SELECT SQL_VARIANT_PROPERTY(?, 'BaseType')"
        val result = NativeExecutionPlanMaterializer.materialize(
            plan(sql, listOf(number("1.0")), DB_MSSQL, SqlDialect.MSSQL),
            acceptAllValidator,
        )
        assertEquals("SELECT SQL_VARIANT_PROPERTY(CAST(1.0 AS float), 'BaseType')", ready(result).executionSql)
    }

    @Test
    fun mssqlFloatingPointUsesScientificNotationAvoidingDecimalLiteralOverflow() {
        val largeDouble = binding(
            0,
            InputValue.DecimalValue(BigDecimal("1.0E40")),
            JAVA_DOUBLE,
            null,
            HANDLER_DOUBLE,
        )
        val tinyFloat = binding(
            1,
            InputValue.DecimalValue(BigDecimal("1.0E-35")),
            JAVA_FLOAT,
            null,
            HANDLER_FLOAT,
        )
        val result = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan(SQL_SELECT_TWO_Q, listOf(largeDouble, tinyFloat), DB_MSSQL, SqlDialect.MSSQL),
                acceptAllValidator,
            ),
        )
        assertEquals("SELECT CAST(1.0E40 AS float), CAST(${1.0E-35f.toDouble()} AS float)", result.executionSql)
    }

    @Test
    fun oracleRejectsNumberPrecisionOverflowAndCastsStringsAsVarchar2() {
        val bigIntOverflow = binding(
            0,
            InputValue.IntegerValue(BigInteger("9".repeat(39))),
            JAVA_BIG_INTEGER,
            null,
            HANDLER_BIG_INTEGER,
        )
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(
                plan(SQL_SELECT_ONE_Q, listOf(bigIntOverflow), DB_ORACLE, SqlDialect.ORACLE),
                acceptAllValidator,
            ),
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            CODE_BINDING_VALUE_UNSUPPORTED,
        )

        val bigDecOverflow = binding(
            0,
            InputValue.DecimalValue(BigDecimal("1." + "2".repeat(38))),
            JAVA_BIG_DECIMAL,
            null,
            HANDLER_BIG_DECIMAL,
        )
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(
                plan(SQL_SELECT_ONE_Q, listOf(bigDecOverflow), DB_ORACLE, SqlDialect.ORACLE),
                acceptAllValidator,
            ),
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            CODE_BINDING_VALUE_UNSUPPORTED,
        )

        // Trailing space preserved with VARCHAR2 non-padded comparison semantics
        val trailingSpace = binding(
            0,
            InputValue.Text("x "),
            JAVA_STRING,
            null,
            HANDLER_STRING,
        )
        assertEquals(
            "SELECT CAST('x ' AS VARCHAR2(4000)) = 'x' FROM dual",
            ready(
                NativeExecutionPlanMaterializer.materialize(
                    plan("SELECT ? = 'x' FROM dual", listOf(trailingSpace), DB_ORACLE, SqlDialect.ORACLE),
                    acceptAllValidator,
                ),
            ).executionSql,
        )

        // Over 4000 UTF-8 bytes fails closed
        val oversized = binding(
            0,
            InputValue.Text("a".repeat(4001)),
            JAVA_STRING,
            null,
            HANDLER_STRING,
        )
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(
                plan(SQL_SELECT_DUAL_Q, listOf(oversized), DB_ORACLE, SqlDialect.ORACLE),
                acceptAllValidator,
            ),
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            CODE_BINDING_VALUE_UNSUPPORTED,
        )
    }

    @Test
    fun mysqlFloatingPointUsesScientificNotationAndTemporalBoundsFailClosed() {
        val floatOne = binding(
            0,
            InputValue.DecimalValue(BigDecimal("1.0")),
            JAVA_FLOAT,
            null,
            HANDLER_FLOAT,
        )
        val doubleOne = binding(
            1,
            InputValue.DecimalValue(BigDecimal("1.0")),
            JAVA_DOUBLE,
            null,
            HANDLER_DOUBLE,
        )
        val negDouble = binding(
            2,
            InputValue.DecimalValue(BigDecimal("-2.5")),
            JAVA_DOUBLE,
            null,
            HANDLER_DOUBLE,
        )
        val mysqlFloat = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan("SELECT ? / 3, ? / 3, 1-?", listOf(floatOne, doubleOne, negDouble), DB_MYSQL, SqlDialect.MYSQL),
                acceptAllValidator,
            ),
        )
        assertEquals("SELECT 1.0E0 / 3, 1.0E0 / 3, 1-(-2.5E0)", mysqlFloat.executionSql)

        // MySQL temporal year bounds (1000..9999) and microsecond precision (nano % 1000 == 0)
        listOf(
            binding(0, InputValue.DateValue(LocalDate.of(999, 12, 31)), JAVA_LOCAL_DATE, null, HANDLER_LOCAL_DATE),
            binding(0, InputValue.DateValue(LocalDate.of(10000, 1, 1)), JAVA_LOCAL_DATE, null, HANDLER_LOCAL_DATE),
            binding(0, InputValue.TimeValue(LocalTime.of(12, 34, 56, 123_456_789)), JAVA_LOCAL_TIME, null, HANDLER_LOCAL_TIME),
            binding(0, InputValue.DateTimeValue(LocalDateTime.of(999, 12, 31, 0, 0, 0)), JAVA_LOCAL_DATE_TIME, null, HANDLER_LOCAL_DATE_TIME),
            binding(0, InputValue.DateTimeValue(LocalDateTime.of(2026, 1, 1, 12, 34, 56, 1)), JAVA_LOCAL_DATE_TIME, null, HANDLER_LOCAL_DATE_TIME),
        ).forEach { badMysql ->
            assertFailure(
                NativeExecutionPlanMaterializer.materialize(
                    plan(SQL_SELECT_ONE_Q, listOf(badMysql), DB_MYSQL, SqlDialect.MYSQL),
                    acceptAllValidator,
                ),
                PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
                CODE_BINDING_VALUE_UNSUPPORTED,
            )
        }
    }

    @Test
    fun oracleTemporalLiteralsRequireCommonEraYears() {
        val first = LocalDate.of(1, 1, 1)
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("DATE '0001-01-01'"),
            SqlTemporalLiteralRenderer.renderDate(SqlDialect.ORACLE, first),
        )
        listOf(
            binding(0, InputValue.DateValue(LocalDate.of(0, 1, 1)), JAVA_LOCAL_DATE, null, HANDLER_LOCAL_DATE),
            binding(0, InputValue.DateValue(LocalDate.of(-1, 1, 1)), JAVA_LOCAL_DATE, null, HANDLER_LOCAL_DATE),
            binding(0, InputValue.DateTimeValue(LocalDateTime.of(-1, 1, 1, 0, 0)), JAVA_LOCAL_DATE_TIME, null, HANDLER_LOCAL_DATE_TIME),
            binding(0, InputValue.InstantValue(Instant.parse("-0001-01-01T00:00:00Z")), JAVA_INSTANT, null, HANDLER_INSTANT),
            binding(0, InputValue.OffsetDateTimeValue(OffsetDateTime.parse("-0001-01-01T00:00:00Z")), JAVA_OFFSET_DATE_TIME, null, HANDLER_OFFSET_DATE_TIME),
            binding(0, InputValue.OffsetDateTimeValue(OffsetDateTime.parse("0001-01-01T00:00:00+01:00")), JAVA_OFFSET_DATE_TIME, null, HANDLER_OFFSET_DATE_TIME),
            binding(0, InputValue.DateValue(LocalDate.of(-4713, 12, 31)), JAVA_LOCAL_DATE, null, HANDLER_LOCAL_DATE),
            binding(0, InputValue.DateValue(LocalDate.of(10000, 1, 1)), JAVA_LOCAL_DATE, null, HANDLER_LOCAL_DATE),
            binding(0, InputValue.DateTimeValue(LocalDateTime.of(10000, 1, 1, 0, 0, 0)), JAVA_LOCAL_DATE_TIME, null, HANDLER_LOCAL_DATE_TIME),
            binding(0, InputValue.InstantValue(Instant.parse(YEAR_10000_INSTANT)), JAVA_INSTANT, null, HANDLER_INSTANT),
            binding(0, InputValue.OffsetDateTimeValue(OffsetDateTime.parse("9999-12-31T23:00:00-02:00")), JAVA_OFFSET_DATE_TIME, null, HANDLER_OFFSET_DATE_TIME),
        ).forEach { badOracle ->
            assertFailure(
                NativeExecutionPlanMaterializer.materialize(
                    plan(SQL_SELECT_DUAL_Q, listOf(badOracle), DB_ORACLE, SqlDialect.ORACLE),
                    acceptAllValidator,
                ),
                PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
                CODE_BINDING_VALUE_UNSUPPORTED,
            )
        }
    }

    @Test
    fun oracleFloatingPointRequiresProvenDriverBindingMode() {
        val bindings = listOf(
            binding(0, InputValue.DecimalValue(BigDecimal("1.5")), JAVA_FLOAT, null, HANDLER_FLOAT),
            binding(1, InputValue.DecimalValue(BigDecimal("-1.5")), JAVA_FLOAT, null, HANDLER_FLOAT),
            binding(2, InputValue.DecimalValue(BigDecimal("1.0E200")), JAVA_DOUBLE, null, HANDLER_DOUBLE),
            binding(3, InputValue.DecimalValue(BigDecimal("-1.5")), JAVA_DOUBLE, null, HANDLER_DOUBLE),
            binding(4, InputValue.DecimalValue(BigDecimal("-1e-50")), JAVA_FLOAT, null, HANDLER_FLOAT),
            binding(5, InputValue.DecimalValue(BigDecimal("-1e-400")), JAVA_DOUBLE, null, HANDLER_DOUBLE),
            binding(6, InputValue.DecimalValue(BigDecimal("1.5")), JAVA_DOUBLE, null, HANDLER_DOUBLE),
        )
        for (candidate in bindings) {
            val plan = plan(SQL_SELECT_DUAL_Q, listOf(candidate.copy(index = 0)), DB_ORACLE, SqlDialect.ORACLE)
            assertFailure(
                NativeExecutionPlanMaterializer.materialize(plan, acceptAllValidator),
                PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
                CODE_BINDING_VALUE_UNSUPPORTED,
            )
        }
        val decimal = binding(0, InputValue.DecimalValue(BigDecimal("1.5")), JAVA_BIG_DECIMAL, null, HANDLER_BIG_DECIMAL)
        val exact = plan(SQL_SELECT_DUAL_Q, listOf(decimal), DB_ORACLE, SqlDialect.ORACLE)
        assertEquals("SELECT 1.5 FROM dual", ready(NativeExecutionPlanMaterializer.materialize(exact, acceptAllValidator)).executionSql)
    }

    @Test
    fun h2NumericBindingsUseExplicitTypePreservingCasts() {
        val bindings = listOf(
            binding(0, InputValue.IntegerValue(BigInteger.valueOf(127)), JAVA_BYTE, null, HANDLER_BYTE),
            binding(1, InputValue.IntegerValue(BigInteger.valueOf(32767)), JAVA_SHORT, null, HANDLER_SHORT),
            binding(2, InputValue.IntegerValue(BigInteger.valueOf(2147483647)), JAVA_LONG, null, HANDLER_LONG),
            binding(3, InputValue.IntegerValue(BigInteger("123456789012345678901234567890")), JAVA_BIG_INTEGER, null, HANDLER_BIG_INTEGER),
            binding(4, InputValue.DecimalValue(BigDecimal("1.5")), JAVA_FLOAT, null, HANDLER_FLOAT),
            binding(5, InputValue.DecimalValue(BigDecimal("1.0E200")), JAVA_DOUBLE, null, HANDLER_DOUBLE),
            binding(6, InputValue.DecimalValue(BigDecimal("1")), JAVA_BIG_DECIMAL, null, HANDLER_BIG_DECIMAL),
            binding(7, InputValue.DecimalValue(BigDecimal("1.50")), JAVA_BIG_DECIMAL, null, HANDLER_BIG_DECIMAL),
            binding(8, InputValue.DecimalValue(BigDecimal("1E+3")), JAVA_BIG_DECIMAL, null, HANDLER_BIG_DECIMAL),
        )
        val result = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan("SELECT ?, ?, ? + 1, ?, ?, ?, ? / 2, ?, ?", bindings, "H2", SqlDialect.H2),
                acceptAllValidator,
            ),
        )
        assertEquals(
            "SELECT CAST('127' AS TINYINT), CAST('32767' AS SMALLINT), CAST('2147483647' AS BIGINT) + 1, CAST('123456789012345678901234567890' AS NUMERIC(30, 0)), CAST('1.5' AS REAL), CAST('1.0E200' AS DOUBLE PRECISION), CAST('1' AS NUMERIC(1, 0)) / 2, CAST('1.50' AS NUMERIC(3, 2)), CAST('1000' AS NUMERIC(4, 0))",
            result.executionSql,
        )
    }

    @Test
    fun oracleBinaryRejectsValuesAbove2000BytesAndAllows2000ByteBoundary() {
        val atBoundary = binding(
            0,
            InputValue.ArrayValue(List(2000) { InputValue.IntegerValue(BigInteger.valueOf(0x0a)) }),
            JAVA_BYTE_ARRAY,
            null,
            HANDLER_BYTE_ARRAY,
        )
        val readySql = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan(SQL_SELECT_DUAL_Q, listOf(atBoundary), DB_ORACLE, SqlDialect.ORACLE),
                acceptAllValidator,
            ),
        ).executionSql
        assertEquals("SELECT HEXTORAW('${"0a".repeat(2000)}') FROM dual", readySql)

        val aboveBoundary = binding(
            0,
            InputValue.ArrayValue(List(2001) { InputValue.IntegerValue(BigInteger.valueOf(0x0a)) }),
            JAVA_BYTE_ARRAY,
            null,
            HANDLER_BYTE_ARRAY,
        )
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(
                plan(SQL_SELECT_DUAL_Q, listOf(aboveBoundary), DB_ORACLE, SqlDialect.ORACLE),
                acceptAllValidator,
            ),
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            CODE_BINDING_VALUE_UNSUPPORTED,
        )
    }

    @Test
    fun extremeScientificNotationDecimalsFailClosedWithoutHeapExpansion() {
        val hugePositiveExp = binding(
            0,
            InputValue.DecimalValue(BigDecimal("1E+1000000000")),
            JAVA_BIG_DECIMAL,
            null,
            HANDLER_BIG_DECIMAL,
        )
        val hugeNegativeExp = binding(
            0,
            InputValue.DecimalValue(BigDecimal("1E-1000000000")),
            JAVA_BIG_DECIMAL,
            null,
            HANDLER_BIG_DECIMAL,
        )
        listOf(
            DB_POSTGRESQL to SqlDialect.POSTGRESQL,
            DB_ORACLE to SqlDialect.ORACLE,
            DB_MSSQL to SqlDialect.MSSQL,
            "H2" to SqlDialect.H2,
            DB_MYSQL to SqlDialect.MYSQL,
            DB_SQLITE to SqlDialect.SQLITE,
        ).forEach { (dbId, dialect) ->
            listOf(hugePositiveExp, hugeNegativeExp).forEach { extreme ->
                assertFailure(
                    NativeExecutionPlanMaterializer.materialize(
                        plan(SQL_SELECT_ONE_Q, listOf(extreme), dbId, dialect),
                        acceptAllValidator,
                    ),
                    PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
                    CODE_BINDING_VALUE_UNSUPPORTED,
                )
            }
        }

        // Zero with huge negative scale (0E+1000000000, scale=-1000000000) normalizes to 0 without expanding
        val zeroHugeScale = binding(
            0,
            InputValue.DecimalValue(BigDecimal("0E+1000000000")),
            JAVA_BIG_DECIMAL,
            null,
            HANDLER_BIG_DECIMAL,
        )
        assertEquals(
            "SELECT CAST('0' AS NUMERIC(1, 0))",
            ready(
                NativeExecutionPlanMaterializer.materialize(
                    plan(SQL_SELECT_ONE_Q, listOf(zeroHugeScale), "H2", SqlDialect.H2),
                    acceptAllValidator,
                ),
            ).executionSql,
        )

        // Oracle stripTrailingZeros() int-scale overflow (100E+2147483647) must fail closed without ArithmeticException
        val oracleScaleOverflow = binding(
            0,
            InputValue.DecimalValue(BigDecimal("100E+2147483647")),
            JAVA_BIG_DECIMAL,
            null,
            HANDLER_BIG_DECIMAL,
        )
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(
                plan(SQL_SELECT_DUAL_Q, listOf(oracleScaleOverflow), DB_ORACLE, SqlDialect.ORACLE),
                acceptAllValidator,
            ),
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            CODE_BINDING_VALUE_UNSUPPORTED,
        )
    }

    @Test
    fun mssqlRejectsDatesOutsideSupportedYearRangeAcrossAllTemporalTypes() {
        val maxDate = binding(0, InputValue.DateValue(LocalDate.of(9999, 12, 31)), JAVA_LOCAL_DATE, null, HANDLER_LOCAL_DATE)
        val minDate = binding(0, InputValue.DateValue(LocalDate.of(1, 1, 1)), JAVA_LOCAL_DATE, null, HANDLER_LOCAL_DATE)
        assertEquals(
            "SELECT CAST('9999-12-31' AS date)",
            ready(NativeExecutionPlanMaterializer.materialize(plan(SQL_SELECT_ONE_Q, listOf(maxDate), DB_MSSQL, SqlDialect.MSSQL), acceptAllValidator)).executionSql,
        )
        assertEquals(
            "SELECT CAST('0001-01-01' AS date)",
            ready(NativeExecutionPlanMaterializer.materialize(plan(SQL_SELECT_ONE_Q, listOf(minDate), DB_MSSQL, SqlDialect.MSSQL), acceptAllValidator)).executionSql,
        )

        val maxDateTime = binding(0, InputValue.DateTimeValue(LocalDateTime.of(9999, 12, 31, 23, 59, 59)), JAVA_LOCAL_DATE_TIME, null, HANDLER_LOCAL_DATE_TIME)
        assertEquals(
            "SELECT CAST('9999-12-31T23:59:59' AS datetime2)",
            ready(NativeExecutionPlanMaterializer.materialize(plan(SQL_SELECT_ONE_Q, listOf(maxDateTime), DB_MSSQL, SqlDialect.MSSQL, modes = verifiedMssql), acceptAllValidator)).executionSql,
        )

        val maxInstant = binding(0, InputValue.InstantValue(Instant.parse("9999-12-31T23:59:59Z")), JAVA_INSTANT, null, HANDLER_INSTANT)
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(plan(SQL_SELECT_ONE_Q, listOf(maxInstant), DB_MSSQL, SqlDialect.MSSQL), acceptAllValidator),
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            CODE_BINDING_VALUE_UNSUPPORTED,
        )

        val maxOffset = binding(0, InputValue.OffsetDateTimeValue(OffsetDateTime.parse("9999-12-31T23:59:59+00:00")), JAVA_OFFSET_DATE_TIME, null, HANDLER_OFFSET_DATE_TIME)
        assertEquals(
            "SELECT CAST('9999-12-31T23:59:59+00:00' AS datetimeoffset)",
            ready(NativeExecutionPlanMaterializer.materialize(plan(SQL_SELECT_ONE_Q, listOf(maxOffset), DB_MSSQL, SqlDialect.MSSQL), acceptAllValidator)).executionSql,
        )

        listOf(
            binding(0, InputValue.DateValue(LocalDate.of(10000, 1, 1)), JAVA_LOCAL_DATE, null, HANDLER_LOCAL_DATE),
            binding(0, InputValue.DateValue(LocalDate.of(0, 12, 31)), JAVA_LOCAL_DATE, null, HANDLER_LOCAL_DATE),
            binding(0, InputValue.DateTimeValue(LocalDateTime.of(10000, 1, 1, 0, 0, 0)), JAVA_LOCAL_DATE_TIME, null, HANDLER_LOCAL_DATE_TIME),
            binding(0, InputValue.InstantValue(Instant.parse(YEAR_10000_INSTANT)), JAVA_INSTANT, null, HANDLER_INSTANT),
            binding(0, InputValue.OffsetDateTimeValue(OffsetDateTime.parse(YEAR_10000_INSTANT)), JAVA_OFFSET_DATE_TIME, null, HANDLER_OFFSET_DATE_TIME),
            binding(0, InputValue.OffsetDateTimeValue(OffsetDateTime.parse("9999-12-31T23:00:00-02:00")), JAVA_OFFSET_DATE_TIME, null, HANDLER_OFFSET_DATE_TIME),
            binding(0, InputValue.OffsetDateTimeValue(OffsetDateTime.parse("0001-01-01T00:00:00+02:00")), JAVA_OFFSET_DATE_TIME, null, HANDLER_OFFSET_DATE_TIME),
        ).forEach { outOfRange ->
            assertFailure(
                NativeExecutionPlanMaterializer.materialize(
                    plan(SQL_SELECT_ONE_Q, listOf(outOfRange), DB_MSSQL, SqlDialect.MSSQL),
                    acceptAllValidator,
                ),
                PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
                CODE_BINDING_VALUE_UNSUPPORTED,
            )
        }
    }

    @Test
    fun postgresDefaultOtherKeepsNullableIntegerUnspecified() {
        val sql = "SELECT COALESCE(?, 'fallback')"
        val untyped = binding(0, InputValue.NullValue, JAVA_INTEGER, null, HANDLER_INTEGER, java.sql.JDBCType.OTHER.name)
        assertEquals(
            "SELECT COALESCE(NULL, 'fallback')",
            ready(NativeExecutionPlanMaterializer.materialize(plan(sql, listOf(untyped)), acceptAllValidator)).executionSql,
        )
        val jdbcInteger = java.sql.JDBCType.INTEGER.name
        for (declared in listOf(null, jdbcInteger)) {
            val typed = binding(0, InputValue.NullValue, JAVA_INTEGER, declared, HANDLER_INTEGER, jdbcInteger)
            assertEquals(
                "SELECT CAST(NULL AS integer)",
                ready(NativeExecutionPlanMaterializer.materialize(plan(SQL_SELECT_ONE_Q, listOf(typed)), acceptAllValidator)).executionSql,
            )
        }
    }

    @Test
    fun postgresUnspecifiedNullStillRequiresSupportedHandlerMetadata() {
        val unsupported = binding(0, InputValue.NullValue, JAVA_INTEGER, null, "example.CustomHandler", java.sql.JDBCType.OTHER.name)
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(plan(SQL_SELECT_ONE_Q, listOf(unsupported)), acceptAllValidator),
            PreparedPlanSqlMaterializationFailureKind.BINDING_METADATA_UNSUPPORTED,
            CODE_BINDING_METADATA_UNSUPPORTED,
        )
    }

    @Test
    fun postgresIntegerDigitLimitExcludesSign() {
        val limit = BigInteger.TEN.pow(131_072)
        for (sign in listOf(BigInteger.ONE, BigInteger.ONE.negate())) {
            val largest = (limit - BigInteger.ONE) * sign
            val exact = binding(0, InputValue.IntegerValue(largest), JAVA_BIG_INTEGER, null, HANDLER_BIG_INTEGER)
            assertEquals(
                SqlDialectLiteralRenderer.RenderResult.Ready("CAST('$largest' AS numeric)"),
                SqlDialectLiteralRenderer.render(SqlDialect.POSTGRESQL, exact),
            )
            val excess = binding(0, InputValue.IntegerValue(limit * sign), JAVA_BIG_INTEGER, null, HANDLER_BIG_INTEGER)
            assertEquals(
                SqlDialectLiteralRenderer.RenderResult.ValueUnsupported,
                SqlDialectLiteralRenderer.render(SqlDialect.POSTGRESQL, excess),
            )
        }
    }

    @Test
    fun mysqlExactNumbersPreserveDecimalArithmetic() {
        val bindings = listOf(
            binding(0, InputValue.IntegerValue(BigInteger.ONE), JAVA_BIG_INTEGER, null, HANDLER_BIG_INTEGER),
            binding(1, InputValue.DecimalValue(BigDecimal.ONE), JAVA_BIG_DECIMAL, null, HANDLER_BIG_DECIMAL),
            binding(2, InputValue.DecimalValue(BigDecimal("-1E+3")), JAVA_BIG_DECIMAL, null, HANDLER_BIG_DECIMAL),
        )
        val sql = "SELECT ? + 9223372036854775807, ?, ?"
        assertEquals(
            "SELECT CAST('1' AS DECIMAL(1, 0)) + 9223372036854775807, CAST('1' AS DECIMAL(1, 0)), CAST('-1000' AS DECIMAL(4, 0))",
            ready(NativeExecutionPlanMaterializer.materialize(plan(sql, bindings, DB_MYSQL, SqlDialect.MYSQL), acceptAllValidator)).executionSql,
        )
    }

    @Test
    fun postgresTimestampBoundsUseTheRepresentedInstant() {
        val first = LocalDateTime.of(-4712, 1, 1, 0, 0)
        val end = LocalDateTime.of(294277, 1, 1, 0, 0)
        val pg = SqlDialect.POSTGRESQL
        val unsupported = SqlDialectLiteralRenderer.RenderResult.ValueUnsupported
        for (invalid in listOf(first.minusNanos(1000), end)) {
            assertEquals(unsupported, SqlTemporalLiteralRenderer.renderDateTime(pg, invalid))
            val instant = InputValue.InstantValue(invalid.toInstant(ZoneOffset.UTC))
            assertEquals(unsupported, SqlDialectLiteralRenderer.render(pg, binding(0, instant, JAVA_INSTANT, null, HANDLER_INSTANT)))
        }
        for (valid in listOf(first, end.minusNanos(1000))) {
            assertTrue(SqlTemporalLiteralRenderer.renderDateTime(pg, valid) is SqlDialectLiteralRenderer.RenderResult.Ready)
            val instant = InputValue.InstantValue(valid.toInstant(ZoneOffset.UTC))
            assertEquals(unsupported, SqlDialectLiteralRenderer.render(pg, binding(0, instant, JAVA_INSTANT, null, HANDLER_INSTANT)))
            assertTrue(SqlTemporalLiteralRenderer.renderOffsetDateTime(pg, valid.atOffset(ZoneOffset.UTC)) is SqlDialectLiteralRenderer.RenderResult.Ready)
        }
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("TIMESTAMP '4713-01-01 00:00:00 BC'"),
            SqlTemporalLiteralRenderer.renderDateTime(pg, first),
        )
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("TIMESTAMPTZ '4713-01-01T00:00:00Z BC'"),
            SqlTemporalLiteralRenderer.renderOffsetDateTime(pg, first.atOffset(ZoneOffset.UTC)),
        )
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("TIMESTAMPTZ '294276-12-31T23:00:00Z'"),
            SqlTemporalLiteralRenderer.renderOffsetDateTime(pg, end.atOffset(ZoneOffset.ofHours(1))),
        )
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("TIMESTAMPTZ '4713-01-01T01:00:00Z BC'"),
            SqlTemporalLiteralRenderer.renderOffsetDateTime(pg, OffsetDateTime.of(-4713, 12, 31, 23, 0, 0, 0, ZoneOffset.ofHours(-2))),
        )
        assertEquals(unsupported, SqlTemporalLiteralRenderer.renderOffsetDateTime(pg, first.atOffset(ZoneOffset.ofHours(1))))
        assertEquals(unsupported, SqlTemporalLiteralRenderer.renderOffsetDateTime(pg, end.minusHours(1).atOffset(ZoneOffset.ofHours(-1))))
    }

    @Test
    fun oracleTimezoneDisplacementBoundsAreAsymmetric() {
        val local = LocalDateTime.of(2026, 1, 1, 0, 0)
        for (offset in listOf("-12:59", "+14:00", "+05:45")) {
            val rendered = SqlTemporalLiteralRenderer.renderOffsetDateTime(SqlDialect.ORACLE, local.atOffset(ZoneOffset.of(offset)))
            assertTrue(rendered is SqlDialectLiteralRenderer.RenderResult.Ready)
        }
        for (offset in listOf("-13:00", "+14:01", "+15:00", "+01:00:01")) {
            assertEquals(
                SqlDialectLiteralRenderer.RenderResult.ValueUnsupported,
                SqlTemporalLiteralRenderer.renderOffsetDateTime(SqlDialect.ORACLE, local.atOffset(ZoneOffset.of(offset))),
            )
        }
    }

    @Test
    fun postgresRejectsSubMicrosecondValuesInsteadOfRoundingThem() {
        val time = LocalTime.of(12, 34, 56, 123_456_789)
        val dateTime = LocalDate.of(2026, 11, 18).atTime(time)
        val offset = dateTime.atOffset(java.time.ZoneOffset.UTC)
        listOf(
            binding(0, InputValue.TimeValue(time), JAVA_LOCAL_TIME, null, HANDLER_LOCAL_TIME),
            binding(0, InputValue.DateTimeValue(dateTime), JAVA_LOCAL_DATE_TIME, null, HANDLER_LOCAL_DATE_TIME),
            binding(0, InputValue.InstantValue(offset.toInstant()), JAVA_INSTANT, null, HANDLER_INSTANT),
            binding(0, InputValue.OffsetDateTimeValue(offset), JAVA_OFFSET_DATE_TIME, null, HANDLER_OFFSET_DATE_TIME),
        ).forEach { candidate ->
            assertFailure(
                NativeExecutionPlanMaterializer.materialize(
                    plan(SQL_SELECT_ONE_Q, listOf(candidate), DB_POSTGRESQL, SqlDialect.POSTGRESQL),
                    acceptAllValidator,
                ),
                PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
                CODE_BINDING_VALUE_UNSUPPORTED,
            )
        }
        val exact = binding(0, InputValue.TimeValue(time.withNano(123_456_000)), JAVA_LOCAL_TIME, null, HANDLER_LOCAL_TIME)
        val plan = plan(SQL_SELECT_ONE_Q, listOf(exact), DB_POSTGRESQL, SqlDialect.POSTGRESQL)
        assertEquals("SELECT TIME '12:34:56.123456'", ready(NativeExecutionPlanMaterializer.materialize(plan, acceptAllValidator)).executionSql)
    }

    @Test
    fun outOfRangeInstantsFailClosedWithoutDateTimeException() {
        val extremeInstants = listOf(Instant.MAX, Instant.MIN)
        listOf(
            DB_POSTGRESQL to SqlDialect.POSTGRESQL,
            DB_ORACLE to SqlDialect.ORACLE,
            DB_MSSQL to SqlDialect.MSSQL,
            "H2" to SqlDialect.H2,
            DB_MYSQL to SqlDialect.MYSQL,
        ).forEach { (dbId, dialect) ->
            extremeInstants.forEach { instant ->
                val b = binding(
                    0,
                    InputValue.InstantValue(instant),
                    JAVA_INSTANT,
                    null,
                    HANDLER_INSTANT,
                )
                assertFailure(
                    NativeExecutionPlanMaterializer.materialize(
                        plan(SQL_SELECT_ONE_Q, listOf(b), dbId, dialect),
                        acceptAllValidator,
                    ),
                    PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
                    CODE_BINDING_VALUE_UNSUPPORTED,
                )
            }
        }
    }

    @Test
    fun mysqlRejectsExactNumbersExceedingDecimal65PrecisionOr30Scale() {
        val exact65Int = binding(
            0,
            InputValue.IntegerValue(BigInteger("9".repeat(65))),
            JAVA_BIG_INTEGER,
            null,
            HANDLER_BIG_INTEGER,
        )
        assertEquals(
            "SELECT CAST('${"9".repeat(65)}' AS DECIMAL(65, 0))",
            ready(
                NativeExecutionPlanMaterializer.materialize(
                    plan(SQL_SELECT_ONE_Q, listOf(exact65Int), DB_MYSQL, SqlDialect.MYSQL),
                    acceptAllValidator,
                ),
            ).executionSql,
        )

        val overflow66Int = binding(
            0,
            InputValue.IntegerValue(BigInteger("9".repeat(66))),
            JAVA_BIG_INTEGER,
            null,
            HANDLER_BIG_INTEGER,
        )
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(
                plan(SQL_SELECT_ONE_Q, listOf(overflow66Int), DB_MYSQL, SqlDialect.MYSQL),
                acceptAllValidator,
            ),
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            CODE_BINDING_VALUE_UNSUPPORTED,
        )

        val exact65Scale30 = binding(
            0,
            InputValue.DecimalValue(BigDecimal("${"1".repeat(35)}.${"2".repeat(30)}")),
            JAVA_BIG_DECIMAL,
            null,
            HANDLER_BIG_DECIMAL,
        )
        assertEquals(
            "SELECT CAST('${"1".repeat(35)}.${"2".repeat(30)}' AS DECIMAL(65, 30))",
            ready(
                NativeExecutionPlanMaterializer.materialize(
                    plan(SQL_SELECT_ONE_Q, listOf(exact65Scale30), DB_MYSQL, SqlDialect.MYSQL),
                    acceptAllValidator,
                ),
            ).executionSql,
        )

        val scale31 = binding(
            0,
            InputValue.DecimalValue(BigDecimal("0.${"0".repeat(30)}1")),
            JAVA_BIG_DECIMAL,
            null,
            HANDLER_BIG_DECIMAL,
        )
        val precision66 = binding(
            0,
            InputValue.DecimalValue(BigDecimal("${"1".repeat(36)}.${"2".repeat(30)}")),
            JAVA_BIG_DECIMAL,
            null,
            HANDLER_BIG_DECIMAL,
        )
        listOf(scale31, precision66).forEach { overflow ->
            assertFailure(
                NativeExecutionPlanMaterializer.materialize(
                    plan(SQL_SELECT_ONE_Q, listOf(overflow), DB_MYSQL, SqlDialect.MYSQL),
                    acceptAllValidator,
                ),
                PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
                CODE_BINDING_VALUE_UNSUPPORTED,
            )
        }
    }

    @Test
    fun mssqlTemporalRejectsSub100NanosecondPrecisionAndPreservesExactScaleSeven() {
        val exactScale7 = listOf(
            binding(0, InputValue.TimeValue(LocalTime.of(12, 34, 56, 123_456_700)), JAVA_LOCAL_TIME, null, HANDLER_LOCAL_TIME),
            binding(1, InputValue.DateTimeValue(LocalDateTime.of(2026, 11, 18, 12, 34, 56, 123_456_700)), JAVA_LOCAL_DATE_TIME, null, HANDLER_LOCAL_DATE_TIME),
            binding(2, InputValue.OffsetDateTimeValue(OffsetDateTime.of(2026, 11, 18, 12, 34, 56, 123_456_700, ZoneOffset.ofHours(9))), JAVA_OFFSET_DATE_TIME, null, HANDLER_OFFSET_DATE_TIME),
        )
        val readySql = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan(SQL_SELECT_THREE_Q, exactScale7, DB_MSSQL, SqlDialect.MSSQL, modes = verifiedMssql),
                acceptAllValidator,
            ),
        ).executionSql
        assertEquals(
            "SELECT CAST('12:34:56.1234567' AS time), CAST('2026-11-18T12:34:56.1234567' AS datetime2), CAST('2026-11-18T12:34:56.1234567+09:00' AS datetimeoffset)",
            readySql,
        )

        val excessPrecision = listOf(
            binding(0, InputValue.TimeValue(LocalTime.of(12, 34, 56, 123_456_789)), JAVA_LOCAL_TIME, null, HANDLER_LOCAL_TIME),
            binding(0, InputValue.DateTimeValue(LocalDateTime.of(2026, 11, 18, 12, 34, 56, 123_456_789)), JAVA_LOCAL_DATE_TIME, null, HANDLER_LOCAL_DATE_TIME),
            binding(0, InputValue.InstantValue(Instant.ofEpochSecond(1_794_970_817L, 123_456_789)), JAVA_INSTANT, null, HANDLER_INSTANT),
            binding(0, InputValue.OffsetDateTimeValue(OffsetDateTime.of(2026, 11, 18, 12, 34, 56, 123_456_789, ZoneOffset.ofHours(9))), JAVA_OFFSET_DATE_TIME, null, HANDLER_OFFSET_DATE_TIME),
        )
        excessPrecision.forEach { bad ->
            assertFailure(
                NativeExecutionPlanMaterializer.materialize(
                    plan(SQL_SELECT_ONE_Q, listOf(bad), DB_MSSQL, SqlDialect.MSSQL, modes = verifiedMssql),
                    acceptAllValidator,
                ),
                PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
                CODE_BINDING_VALUE_UNSUPPORTED,
            )
        }
    }

    @Test
    fun mssqlNonNullTextRequiresANationalStringSetter() {
        val value = InputValue.Text("abc")
        val unsupported = SqlDialectLiteralRenderer.RenderResult.ValueUnsupported
        for (jdbc in listOf(null, JDBC_VARCHAR, "CHAR", java.sql.JDBCType.NVARCHAR.name)) {
            val ordinary = binding(0, value, JAVA_STRING, jdbc, HANDLER_STRING)
            assertEquals(unsupported, SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, ordinary))
            val character = binding(0, InputValue.Text("A"), "java.lang.Character", jdbc, SqlSemanticTypeResolver.CHAR_HANDLER)
            assertEquals(unsupported, SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, character))
        }
        val national = nationalText(0, "O'Reilly")
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("CAST(N'O''Reilly' AS nvarchar(4000))"),
            SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, national),
        )
        val unicodeMode = JdbcBindingModes(mssqlSendStringParametersAsUnicode = true)
        val ordinary = binding(0, InputValue.Text("O'Reilly"), JAVA_STRING, JDBC_VARCHAR, HANDLER_STRING)
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("CAST(N'O''Reilly' AS nvarchar(4000))"),
            SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, ordinary, bindingModes = unicodeMode),
        )
        val wide = binding(0, InputValue.Text("x".repeat(4001)), JAVA_STRING, JDBC_VARCHAR, HANDLER_STRING)
        assertEquals(
            SqlDialectLiteralRenderer.RenderResult.Ready("CAST(N'${"x".repeat(4001)}' AS nvarchar(max))"),
            SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, wide, bindingModes = unicodeMode),
        )
        val charBinding = binding(0, InputValue.Text("A"), Char::class.javaObjectType.name, JDBC_VARCHAR, SqlSemanticTypeResolver.CHAR_HANDLER)
        assertEquals(unsupported, SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, charBinding, bindingModes = unicodeMode))
    }

    private fun nationalText(index: Int, value: String) =
        binding(index, InputValue.Text(value), JAVA_STRING, java.sql.JDBCType.NVARCHAR.name, "org.apache.ibatis.type.NStringTypeHandler")

    @Test
    fun mssqlNullTypesRequireKnownStringEncoding() {
        val national = setOf("NVARCHAR", "NCHAR")
        val unicodeMode = JdbcBindingModes(mssqlSendStringParametersAsUnicode = true)
        for (jdbc in national + listOf(JDBC_VARCHAR, "CHAR", "LONGVARCHAR")) {
            val expected = if (jdbc in national) {
                SqlDialectLiteralRenderer.RenderResult.Ready("CAST(NULL AS nvarchar(4000))")
            } else {
                SqlDialectLiteralRenderer.RenderResult.ValueUnsupported
            }
            val effective = binding(0, InputValue.NullValue, JAVA_OBJECT, null, HANDLER_OBJECT, jdbc)
            assertEquals(expected, SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, typedNull(0, jdbc)))
            assertEquals(expected, SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, effective))
            val unicodeExpected = if (jdbc == "LONGVARCHAR") {
                SqlDialectLiteralRenderer.RenderResult.ValueUnsupported
            } else {
                SqlDialectLiteralRenderer.RenderResult.Ready("CAST(NULL AS nvarchar(4000))")
            }
            assertEquals(unicodeExpected, SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, typedNull(0, jdbc), bindingModes = unicodeMode))
            assertEquals(unicodeExpected, SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, effective, bindingModes = unicodeMode))
        }
    }

    @Test
    fun driverDependentBindingsCannotBeReplacedWithDifferentSqlTypes() {
        val uuid = binding(0, InputValue.UuidValue(UUID(1, 2)), "java.util.UUID", null, HANDLER_OBJECT)
        val instant = InputValue.InstantValue(Instant.parse("2026-01-01T00:00:00Z"))
        val unsupported = SqlDialectLiteralRenderer.RenderResult.ValueUnsupported
        for (dialect in listOf(SqlDialect.MYSQL, SqlDialect.ORACLE)) {
            assertEquals(unsupported, SqlDialectLiteralRenderer.render(dialect, uuid))
        }
        for (binding in listOf(
            binding(0, instant, JAVA_INSTANT, null, HANDLER_INSTANT),
            binding(0, instant, java.util.Date::class.java.name, null, "org.apache.ibatis.type.DateTypeHandler"),
        )) {
            assertEquals(unsupported, SqlDialectLiteralRenderer.render(SqlDialect.MSSQL, binding))
            assertEquals(unsupported, SqlDialectLiteralRenderer.render(SqlDialect.ORACLE, binding))
        }
    }

    @Test
    fun postgresNullTypesFollowJdbcDriverBindings() {
        val types = mapOf(
            "CHAR" to "character",
            JDBC_VARCHAR to "varchar",
            "BLOB" to "oid",
            JDBC_VARBINARY to "bytea",
        )
        val modes = JdbcBindingModes(postgresVarchar = true)
        for ((jdbc, type) in types) {
            val expected = SqlDialectLiteralRenderer.RenderResult.Ready("CAST(NULL AS $type)")
            assertEquals(expected, SqlDialectLiteralRenderer.render(SqlDialect.POSTGRESQL, typedNull(0, jdbc), bindingModes = modes))
            val effective = binding(0, InputValue.NullValue, JAVA_OBJECT, null, HANDLER_OBJECT, jdbc)
            assertEquals(expected, SqlDialectLiteralRenderer.render(SqlDialect.POSTGRESQL, effective, bindingModes = modes))
        }
        for (jdbc in listOf("TIME", JDBC_TIMESTAMP, "TIMESTAMP_WITH_TIMEZONE")) {
            assertEquals(
                SqlDialectLiteralRenderer.RenderResult.Ready("NULL"),
                SqlDialectLiteralRenderer.render(SqlDialect.POSTGRESQL, typedNull(0, jdbc)),
            )
        }
        for (jdbc in listOf("NCHAR", "NVARCHAR")) {
            assertEquals(
                SqlDialectLiteralRenderer.RenderResult.MetadataUnsupported,
                SqlDialectLiteralRenderer.render(SqlDialect.POSTGRESQL, typedNull(0, jdbc)),
            )
        }
    }

    @Test
    fun typedNullPreservesJdbcTypeAuthorityWithoutSqlContext() {
        val artifact = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan(
                    sql = SQL_SELECT_PG_TYPEOF,
                    bindings = listOf(typedNull(0, JDBC_VARCHAR)),
                ),
                acceptAllValidator,
            ),
        )

        assertEquals(
            "SELECT pg_typeof(CAST(NULL AS varchar))::text",
            artifact.executionSql,
        )
    }

    @Test
    fun stockObjectTypeHandlerNullUsesEffectiveJdbcTypeAuthority() {
        val artifact = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan(
                    sql = SQL_SELECT_PG_TYPEOF,
                    bindings = listOf(
                        binding(
                            index = 0,
                            value = InputValue.NullValue,
                            javaType = JAVA_OBJECT,
                            jdbcType = JDBC_VARCHAR,
                            handler = HANDLER_OBJECT,
                        ),
                    ),
                ),
                acceptAllValidator,
            ),
        )

        assertEquals(
            "SELECT pg_typeof(CAST(NULL AS varchar))::text",
            artifact.executionSql,
        )
    }

    @Test
    fun rejectsInvalidUtf16AndBinaryValuesOutsideSignedByteRange() {
        val invalidText = NativeExecutionPlanMaterializer.materialize(
            plan(
                sql = "SELECT ?::varchar",
                bindings = listOf(varchar(0, "\uD800")),
            ),
            acceptAllValidator,
        )
        assertFailure(
            invalidText,
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            CODE_BINDING_VALUE_UNSUPPORTED,
        )

        val invalidBinary = NativeExecutionPlanMaterializer.materialize(
            plan(
                sql = "SELECT ?::bytea",
                bindings = listOf(
                    binding(
                        0,
                        InputValue.ArrayValue(
                            listOf(InputValue.IntegerValue(BigInteger.valueOf(128))),
                        ),
                        JAVA_BYTE_ARRAY,
                        JDBC_VARBINARY,
                        HANDLER_BYTE_ARRAY,
                    ),
                ),
            ),
            acceptAllValidator,
        )
        assertFailure(
            invalidBinary,
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            CODE_BINDING_VALUE_UNSUPPORTED,
        )
    }

    @Test
    fun unsupportedJdbcShapeFailsClosedWithoutRenderingInput() {
        val secret = "do-not-render"
        val result = NativeExecutionPlanMaterializer.materialize(
            plan(
                sql = SQL_SELECT_ONE_Q,
                bindings = listOf(
                    binding(
                        index = 0,
                        value = InputValue.Text(secret),
                        javaType = JAVA_STRING,
                        jdbcType = "CLOB",
                        handler = "org.apache.ibatis.type.ClobTypeHandler",
                    ),
                ),
            ),
            acceptAllValidator,
        )

        val failure = assertFailure(
            result,
            PreparedPlanSqlMaterializationFailureKind.BINDING_METADATA_UNSUPPORTED,
            CODE_BINDING_METADATA_UNSUPPORTED,
        )
        assertTrue(secret !in failure.toString())
    }

    @Test
    fun bigintOutsideSignedLongRangeFailsClosed() {
        val result = NativeExecutionPlanMaterializer.materialize(
            plan(
                sql = "SELECT ?::BIGINT",
                bindings = listOf(
                    binding(
                        index = 0,
                        value = InputValue.IntegerValue(BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)),
                        javaType = JAVA_LONG,
                        jdbcType = JDBC_BIGINT,
                        handler = HANDLER_LONG,
                    ),
                ),
            ),
            acceptAllValidator,
        )

        assertFailure(
            result,
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            CODE_BINDING_VALUE_UNSUPPORTED,
        )
    }

    @Test
    fun explicitBigintBigIntegerBridgeRejectsWrongWireMetadataAndOverflow() {
        val stock = binding(
            0,
            InputValue.IntegerValue(BigInteger.valueOf(Long.MAX_VALUE)),
            JAVA_BIG_INTEGER,
            JDBC_BIGINT,
            HANDLER_BIG_INTEGER,
        )
        val sql = SQL_SELECT_PG_TYPEOF
        val materialized = NativeExecutionPlanMaterializer.materialize(plan(sql, listOf(stock)), acceptAllValidator)
        assertEquals(
            "SELECT pg_typeof(CAST('${Long.MAX_VALUE}' AS numeric))::text",
            ready(materialized).executionSql,
        )
        val unsupported = listOf(
            stock.metadata.copy(jdbcTypeIdentity = null), // jdbcType=null while effectiveJdbcType=BIGINT -> drift
            stock.metadata.copy(effectiveJdbcTypeIdentity = JDBC_DECIMAL),
            stock.metadata.copy(mappingJavaTypeIdentity = JAVA_OBJECT),
            stock.metadata.copy(typeHandlerIdentity = HANDLER_OBJECT),
        )
        unsupported.forEach { metadata ->
            assertFailure(
                NativeExecutionPlanMaterializer.materialize(
                    plan(sql, listOf(stock.copy(metadata = metadata))),
                    acceptAllValidator,
                ),
                PreparedPlanSqlMaterializationFailureKind.BINDING_METADATA_UNSUPPORTED,
                CODE_BINDING_METADATA_UNSUPPORTED,
            )
        }
        val overflow = stock.copy(value = InputValue.IntegerValue(BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)))
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(plan(sql, listOf(overflow)), acceptAllValidator),
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            CODE_BINDING_VALUE_UNSUPPORTED,
        )
    }

    private fun plan(
        sql: String,
        bindings: List<PreparedBinding> = emptyList(),
        databaseId: String? = DB_POSTGRESQL,
        sqlDialect: SqlDialect = SqlDialect.fromConventionalDatabaseId(databaseId?.let(::MyBatisDatabaseId)),
        bindMarkerOffsets: List<Int>? = defaultOffsetsFor(sql, bindings.size),
        mysqlFractionalSeconds: Boolean = false,
        modes: JdbcBindingModes = JdbcBindingModes(
            mysqlFractionalSeconds = mysqlFractionalSeconds,
            postgresVarchar = sqlDialect == SqlDialect.POSTGRESQL,
        ),
    ): PreparedExecutionPlan {
        val file = SourceFileId("vfs:/Mapper.xml")
        val prepared = PreparedExecution(
            statementId = XmlStatementId(file, "fixture.Mapper", "find"),
            statementKind = StatementKind.SELECT,
            sourceRevisions = mapOf(file to SourceRevision("r1")),
            sqlWithPlaceholders = sql,
            orderedBindings = bindings,
            rawInterpolations = emptyList(),
            preparationMetadata = PreparationMetadata(
                engineIdentity = "org.mybatis:mybatis",
                engineVersion = "3.6.0",
                languageDriverIdentity = "org.apache.ibatis.scripting.xmltags.XMLLanguageDriver",
                databaseId = databaseId,
            ),
            bindMarkerOffsets = bindMarkerOffsets,
        )
        val target = ResolvedExecutionTarget(
            descriptor = ExecutionTargetDescriptor(
                ExecutionTargetId(
                    StableDataSourceId("fixture-ds"),
                    ExplicitSchemaIdentity("public"),
                ),
                "fixture",
            ),
            effectiveDatabaseId = databaseId?.let(::MyBatisDatabaseId),
            sqlDialect = sqlDialect,
            bindingModes = modes,
        )
        return when (val result = PreparedExecutionPlanner.freeze(prepared, target)) {
            is PreparedExecutionPlanResult.Ready -> result.plan
            is PreparedExecutionPlanResult.Failed -> error("fixture plan failed: ${result.failure.code}")
        }
    }

    private fun defaultOffsetsFor(sql: String, bindingCount: Int): List<Int> {
        if (bindingCount == 0) return emptyList()
        val offsets = sql.indices.filter { sql[it] == '?' }
        require(offsets.size == bindingCount) {
            "fixture SQL must provide explicit bindMarkerOffsets when '?' count (${offsets.size}) != bindings ($bindingCount)"
        }
        return offsets
    }

    private fun bigint(index: Int, value: Long): PreparedBinding =
        binding(
            index = index,
            value = InputValue.IntegerValue(BigInteger.valueOf(value)),
            javaType = JAVA_LONG,
            jdbcType = JDBC_BIGINT,
            handler = HANDLER_LONG,
        )

    private fun varchar(index: Int, value: String): PreparedBinding =
        binding(
            index = index,
            value = InputValue.Text(value),
            javaType = JAVA_STRING,
            jdbcType = JDBC_VARCHAR,
            handler = HANDLER_STRING,
        )

    private fun typedNull(index: Int, jdbcType: String): PreparedBinding =
        binding(
            index = index,
            value = InputValue.NullValue,
            javaType = JAVA_OBJECT,
            jdbcType = jdbcType,
            handler = "org.apache.ibatis.type.UnknownTypeHandler",
        )

    private fun binding(
        index: Int,
        value: InputValue,
        javaType: String,
        jdbcType: String?,
        handler: String,
        effectiveJdbcType: String? = jdbcType,
    ): PreparedBinding {
        val file = SourceFileId("vfs:/Mapper.xml")
        val revision = SourceRevision("r1")
        return PreparedBinding(
            index = index,
            property = paramName(index),
            value = value,
            origin = PreparedBindingOrigin.CallerInput(
                InputRequirementId(paramName(index)),
                InputProvenance(
                    listOf(
                        InputEvidence.Placeholder(
                            kind = InputKind.BOUND,
                            expression = paramName(index),
                            source = SourceEvidence(file, revision, null),
                        ),
                    ),
                ),
            ),
            metadata = PreparedBindingMetadata(
                declaredJavaTypeIdentity = JavaTypeIdentity(javaType),
                mappingJavaTypeIdentity = javaType,
                jdbcTypeIdentity = jdbcType,
                effectiveJdbcTypeIdentity = effectiveJdbcType,
                typeHandlerIdentity = handler,
                parameterMode = "IN",
                numericScale = null,
            ),
        )
    }

    private fun ready(result: PreparedPlanSqlMaterializationResult): PreparedPlanSqlArtifact =
        when (result) {
            is PreparedPlanSqlMaterializationResult.Ready -> result.artifact
            is PreparedPlanSqlMaterializationResult.Failed ->
                error("expected ready, got ${result.failure.kind} / ${result.failure.code}")
        }

    private fun assertFailure(
        result: PreparedPlanSqlMaterializationResult,
        kind: PreparedPlanSqlMaterializationFailureKind,
        code: String,
    ): PreparedPlanSqlMaterializationFailure {
        val failure = (result as PreparedPlanSqlMaterializationResult.Failed).failure
        assertEquals(kind, failure.kind)
        assertEquals(code, failure.code)
        return failure
    }

    private companion object {
        private const val CODE_PLACEHOLDER_TOPOLOGY_UNSUPPORTED =
            "prepared-plan-sql-placeholder-topology-unsupported"
        private const val CODE_BINDING_VALUE_UNSUPPORTED = "prepared-plan-sql-binding-value-unsupported"
        private const val CODE_BINDING_METADATA_UNSUPPORTED = "prepared-plan-sql-binding-metadata-unsupported"
        private const val JDBC_TIMESTAMP = "TIMESTAMP"
        private const val JAVA_LOCAL_DATE = "java.time.LocalDate"
        private const val HANDLER_LOCAL_DATE = "org.apache.ibatis.type.LocalDateTypeHandler"
        private const val HANDLER_SQL_DATE = "org.apache.ibatis.type.SqlDateTypeHandler"
        private const val JAVA_LOCAL_TIME = "java.time.LocalTime"
        private const val HANDLER_LOCAL_TIME = "org.apache.ibatis.type.LocalTimeTypeHandler"
        private const val JAVA_LOCAL_DATE_TIME = "java.time.LocalDateTime"
        private const val HANDLER_LOCAL_DATE_TIME = "org.apache.ibatis.type.LocalDateTimeTypeHandler"
        private const val JAVA_INSTANT = "java.time.Instant"
        private const val HANDLER_INSTANT = "org.apache.ibatis.type.InstantTypeHandler"
        private const val JAVA_OFFSET_DATE_TIME = "java.time.OffsetDateTime"
        private const val HANDLER_OFFSET_DATE_TIME = "org.apache.ibatis.type.OffsetDateTimeTypeHandler"
        private const val SQL_SELECT_ONE_Q = "SELECT ?"
        private const val SQL_SELECT_TWO_Q = "SELECT ?, ?"
        private const val SQL_SELECT_THREE_Q = "SELECT ?, ?, ?"
        private const val SQL_SELECT_SIX_Q = "SELECT ?, ?, ?, ?, ?, ?"
        private const val SQL_SELECT_PG_TYPEOF = "SELECT pg_typeof(?)::text"
        private const val SQL_SELECT_DUAL_Q = "SELECT ? FROM dual"
        private const val SQL_BALANCE_NEG_FIVE = "SELECT balance-(-5) FROM accounts WHERE id = 1"
        private const val YEAR_10000_INSTANT = "+10000-01-01T00:00:00Z"
        private const val DB_POSTGRESQL = "PostgreSQL"
        private const val DB_MYSQL = "MySQL"
        private const val DB_ORACLE = "Oracle"
        private const val DB_MSSQL = "Microsoft SQL Server"
        private const val DB_SQLITE = "SQLite"
        private const val JAVA_BYTE = "java.lang.Byte"
        private const val HANDLER_BYTE = "org.apache.ibatis.type.ByteTypeHandler"
        private const val JAVA_SHORT = "java.lang.Short"
        private const val HANDLER_SHORT = "org.apache.ibatis.type.ShortTypeHandler"
        private const val JAVA_INTEGER = "java.lang.Integer"
        private const val HANDLER_INTEGER = "org.apache.ibatis.type.IntegerTypeHandler"
        private const val JAVA_BOOLEAN = "java.lang.Boolean"
        private const val HANDLER_BOOLEAN = "org.apache.ibatis.type.BooleanTypeHandler"
        private const val JAVA_LONG = "java.lang.Long"
        private const val HANDLER_LONG = "org.apache.ibatis.type.LongTypeHandler"
        private const val JAVA_FLOAT = "java.lang.Float"
        private const val HANDLER_FLOAT = "org.apache.ibatis.type.FloatTypeHandler"
        private const val JAVA_DOUBLE = "java.lang.Double"
        private const val HANDLER_DOUBLE = "org.apache.ibatis.type.DoubleTypeHandler"
        private const val JAVA_BIG_INTEGER = "java.math.BigInteger"
        private const val HANDLER_BIG_INTEGER = "org.apache.ibatis.type.BigIntegerTypeHandler"
        private const val JAVA_BIG_DECIMAL = "java.math.BigDecimal"
        private const val HANDLER_BIG_DECIMAL = "org.apache.ibatis.type.BigDecimalTypeHandler"
        private const val JAVA_BYTE_ARRAY = "byte[]"
        private const val HANDLER_BYTE_ARRAY = "org.apache.ibatis.type.ByteArrayTypeHandler"
        private const val JAVA_STRING = "java.lang.String"
        private const val HANDLER_STRING = "org.apache.ibatis.type.StringTypeHandler"
        private const val JAVA_OBJECT = "java.lang.Object"
        private const val HANDLER_OBJECT = "org.apache.ibatis.type.ObjectTypeHandler"
        private const val JDBC_VARBINARY = "VARBINARY"
        private const val JDBC_VARCHAR = "VARCHAR"
        private const val JDBC_DECIMAL = "DECIMAL"
        private const val JDBC_BIGINT = "BIGINT"

        private fun paramName(index: Int): String = "p$index"
    }
}
