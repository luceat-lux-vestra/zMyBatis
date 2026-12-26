package com.algorist.zMyBatis.core.materialization

import com.algorist.zMyBatis.core.execution.ExecutionTargetDescriptor
import com.algorist.zMyBatis.core.execution.ExecutionTargetId
import com.algorist.zMyBatis.core.execution.ExplicitSchemaIdentity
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
                typedNull(2, "VARCHAR"),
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
            plan(sql = "SELECT ?", bindings = listOf(bigint(0, 1))),
        )
        assertFailure(
            boundResult,
            PreparedPlanSqlMaterializationFailureKind.PLACEHOLDER_TOPOLOGY_UNSUPPORTED,
            "prepared-plan-sql-placeholder-topology-unsupported",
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
            "prepared-plan-sql-placeholder-topology-unsupported",
        )
    }

    @Test
    fun missingBindMarkerOffsetsFailClosed() {
        val result = NativeExecutionPlanMaterializer.materialize(
            plan(sql = "SELECT ?", bindings = listOf(bigint(0, 1)), bindMarkerOffsets = null),
            acceptAllValidator,
        )
        assertFailure(
            result,
            PreparedPlanSqlMaterializationFailureKind.PLACEHOLDER_TOPOLOGY_UNSUPPORTED,
            "prepared-plan-sql-placeholder-topology-unsupported",
        )
    }

    @Test
    fun ansiDialectFailsClosedForBoundPlans() {
        val result = NativeExecutionPlanMaterializer.materialize(
            plan(
                sql = "SELECT ?",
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
                binding(0, InputValue.IntegerValue(BigInteger.valueOf(7)), "java.lang.Byte", "TINYINT", "org.apache.ibatis.type.ByteTypeHandler"),
                binding(1, InputValue.IntegerValue(BigInteger.valueOf(8)), "java.lang.Short", "SMALLINT", "org.apache.ibatis.type.ShortTypeHandler"),
                binding(2, InputValue.IntegerValue(BigInteger.valueOf(9)), "java.lang.Integer", "INTEGER", "org.apache.ibatis.type.IntegerTypeHandler"),
                bigint(3, 42),
                binding(4, InputValue.DecimalValue(BigDecimal("11.25")), "java.lang.Float", "REAL", "org.apache.ibatis.type.FloatTypeHandler"),
                binding(5, InputValue.DecimalValue(BigDecimal("12.5")), "java.lang.Double", "DOUBLE", "org.apache.ibatis.type.DoubleTypeHandler"),
                binding(6, InputValue.DecimalValue(BigDecimal("13.75")), "java.math.BigDecimal", "DECIMAL", "org.apache.ibatis.type.BigDecimalTypeHandler"),
                binding(7, InputValue.BooleanValue(true), "java.lang.Boolean", "BOOLEAN", "org.apache.ibatis.type.BooleanTypeHandler"),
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
                    "byte[]",
                    "VARBINARY",
                    "org.apache.ibatis.type.ByteArrayTypeHandler",
                ),
                binding(10, InputValue.DateValue(LocalDate.of(2026, 11, 18)), "java.time.LocalDate", "DATE", "org.apache.ibatis.type.LocalDateTypeHandler"),
                binding(11, InputValue.TimeValue(LocalTime.of(12, 34, 56)), "java.time.LocalTime", "TIME", "org.apache.ibatis.type.LocalTimeTypeHandler"),
                binding(
                    12,
                    InputValue.DateTimeValue(LocalDateTime.of(2026, 11, 18, 12, 34, 56)),
                    "java.time.LocalDateTime",
                    "TIMESTAMP",
                    "org.apache.ibatis.type.LocalDateTimeTypeHandler",
                ),
                typedNull(13, "VARCHAR"),
            ),
        )

        val artifact = ready(NativeExecutionPlanMaterializer.materialize(plan, acceptAllValidator))

        assertEquals(
            """
                SELECT
                  CAST('7' AS smallint)::smallint,
                  CAST('8' AS smallint)::smallint,
                  9::integer,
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
                    plan(sql = "SELECT pg_typeof(?)::text", bindings = listOf(bigint(0, value))),
                    acceptAllValidator,
                ),
            )
            assertEquals("SELECT pg_typeof(CAST('$value' AS bigint))::text", artifact.executionSql)
        }
    }

    @Test
    fun admittedScalarTypesRemainExplicitAndProtectNegativeTokenBoundaries() {
        val bindings = listOf(
            binding(0, InputValue.IntegerValue(BigInteger.valueOf(-128)), "java.lang.Byte", "TINYINT", "org.apache.ibatis.type.ByteTypeHandler"),
            binding(1, InputValue.IntegerValue(BigInteger.valueOf(32767)), "java.lang.Short", "SMALLINT", "org.apache.ibatis.type.ShortTypeHandler"),
            binding(2, InputValue.IntegerValue(BigInteger.valueOf(Int.MIN_VALUE.toLong())), "java.lang.Integer", "INTEGER", "org.apache.ibatis.type.IntegerTypeHandler"),
            binding(3, InputValue.DecimalValue(BigDecimal("0.1")), "java.lang.Float", "REAL", "org.apache.ibatis.type.FloatTypeHandler"),
            binding(4, InputValue.DecimalValue(BigDecimal("0.1")), "java.lang.Double", "DOUBLE", "org.apache.ibatis.type.DoubleTypeHandler"),
            binding(5, InputValue.DecimalValue(BigDecimal("42")), "java.math.BigDecimal", "DECIMAL", "org.apache.ibatis.type.BigDecimalTypeHandler"),
            binding(6, InputValue.DecimalValue(BigDecimal("13.7500")), "java.math.BigDecimal", "DECIMAL", "org.apache.ibatis.type.BigDecimalTypeHandler"),
            varchar(7, "O'Reilly\\path"),
        )
        val artifact = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan(sql = "SELECT ?, ?, ?, ?, ?, ?, ?, ?", bindings = bindings),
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
            "java.lang.Integer",
            null,
            "org.apache.ibatis.type.IntegerTypeHandler",
        )
        val expectedByDialect = mapOf(
            SqlDialect.POSTGRESQL to "SELECT balance-CAST('-5' AS integer) FROM accounts WHERE id = 1",
            SqlDialect.MYSQL to "SELECT balance-(-5) FROM accounts WHERE id = 1",
            SqlDialect.ORACLE to "SELECT balance-(-5) FROM accounts WHERE id = 1",
            SqlDialect.MSSQL to "SELECT balance-(-5) FROM accounts WHERE id = 1",
            SqlDialect.H2 to "SELECT balance-(-5) FROM accounts WHERE id = 1",
            SqlDialect.SQLITE to "SELECT balance-(-5) FROM accounts WHERE id = 1",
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
            binding(0, InputValue.Text("a\\b"), "java.lang.String", null, "org.apache.ibatis.type.StringTypeHandler"),
            binding(1, InputValue.BooleanValue(true), "java.lang.Boolean", null, "org.apache.ibatis.type.BooleanTypeHandler"),
            binding(2, InputValue.UuidValue(uuid), "java.util.UUID", null, "org.apache.ibatis.type.ObjectTypeHandler"),
            binding(3, InputValue.ArrayValue(listOf(InputValue.IntegerValue(BigInteger.valueOf(10)))), "byte[]", null, "org.apache.ibatis.type.ByteArrayTypeHandler"),
            binding(4, InputValue.Text("A"), "java.lang.Character", null, "org.apache.ibatis.type.CharacterTypeHandler"),
            binding(5, InputValue.NullValue, "java.lang.Object", null, "org.apache.ibatis.type.ObjectTypeHandler", effectiveJdbcType = "OTHER"),
        )

        val mysql = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan("SELECT ?, ?, ?, ?, ?, ?", bindings, databaseId = "MySQL", sqlDialect = SqlDialect.MYSQL),
                acceptAllValidator,
            ),
        )
        assertEquals(
            "SELECT CONVERT(X'615c62' USING utf8mb4), TRUE, '$uuid', X'0a', 'A', NULL",
            mysql.executionSql,
        )

        val oracle = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan("SELECT ?, ?, ?, ?, ?, ?", bindings, databaseId = "Oracle", sqlDialect = SqlDialect.ORACLE),
                acceptAllValidator,
            ),
        )
        assertEquals(
            "SELECT 'a\\b', 1, '$uuid', HEXTORAW('0a'), 'A', NULL",
            oracle.executionSql,
        )

        val mssql = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan("SELECT ?, ?, ?, ?, ?, ?", bindings, databaseId = "Microsoft SQL Server", sqlDialect = SqlDialect.MSSQL),
                acceptAllValidator,
            ),
        )
        assertEquals(
            "SELECT N'a\\b', CAST(1 AS bit), CAST('$uuid' AS uniqueidentifier), 0x0a, N'A', NULL",
            mssql.executionSql,
        )

        val h2 = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan("SELECT ?, ?, ?, ?, ?, ?", bindings, databaseId = "H2", sqlDialect = SqlDialect.H2),
                acceptAllValidator,
            ),
        )
        assertEquals(
            "SELECT 'a\\b', TRUE, CAST('$uuid' AS uuid), X'0a', 'A', NULL",
            h2.executionSql,
        )

        val sqlite = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan("SELECT ?, ?, ?, ?, ?, ?", bindings, databaseId = "SQLite", sqlDialect = SqlDialect.SQLITE),
                acceptAllValidator,
            ),
        )
        assertEquals(
            "SELECT 'a\\b', 1, '$uuid', X'0a', 'A', NULL",
            sqlite.executionSql,
        )

        val temporalBindings = listOf(
            binding(0, InputValue.InstantValue(instant), "java.time.Instant", null, "org.apache.ibatis.type.InstantTypeHandler"),
            binding(1, InputValue.OffsetDateTimeValue(offsetDateTime), "java.time.OffsetDateTime", null, "org.apache.ibatis.type.OffsetDateTimeTypeHandler"),
        )
        assertEquals(
            "SELECT TIMESTAMPTZ '2026-11-18T03:00:17Z', TIMESTAMPTZ '2026-11-18T12:34:56+09:00'",
            ready(NativeExecutionPlanMaterializer.materialize(plan("SELECT ?, ?", temporalBindings, "PostgreSQL", SqlDialect.POSTGRESQL), acceptAllValidator)).executionSql,
        )
        assertEquals(
            "SELECT TIMESTAMP '2026-11-18 03:00:17', TIMESTAMP '2026-11-18 03:34:56'",
            ready(NativeExecutionPlanMaterializer.materialize(plan("SELECT ?, ?", temporalBindings, "MySQL", SqlDialect.MYSQL), acceptAllValidator)).executionSql,
        )
        assertEquals(
            "SELECT TIMESTAMP '2026-11-18 03:00:17 +00:00', TIMESTAMP '2026-11-18 12:34:56 +09:00'",
            ready(NativeExecutionPlanMaterializer.materialize(plan("SELECT ?, ?", temporalBindings, "Oracle", SqlDialect.ORACLE), acceptAllValidator)).executionSql,
        )
        assertEquals(
            "SELECT CAST('2026-11-18T03:00:17+00:00' AS datetimeoffset), CAST('2026-11-18T12:34:56+09:00' AS datetimeoffset)",
            ready(NativeExecutionPlanMaterializer.materialize(plan("SELECT ?, ?", temporalBindings, "Microsoft SQL Server", SqlDialect.MSSQL), acceptAllValidator)).executionSql,
        )
        assertEquals(
            "SELECT TIMESTAMP WITH TIME ZONE '2026-11-18 03:00:17+00:00', TIMESTAMP WITH TIME ZONE '2026-11-18 12:34:56+09:00'",
            ready(NativeExecutionPlanMaterializer.materialize(plan("SELECT ?, ?", temporalBindings, "H2", SqlDialect.H2), acceptAllValidator)).executionSql,
        )
    }

    @Test
    fun sqliteTemporalTypesAndOracleTimeFailClosed() {
        val sqliteCases = listOf(
            binding(0, InputValue.DateValue(LocalDate.of(2026, 11, 18)), "java.time.LocalDate", null, "org.apache.ibatis.type.LocalDateTypeHandler"),
            binding(0, InputValue.TimeValue(LocalTime.of(12, 34, 56)), "java.time.LocalTime", null, "org.apache.ibatis.type.LocalTimeTypeHandler"),
            binding(0, InputValue.DateTimeValue(LocalDateTime.of(2026, 11, 18, 12, 34, 56)), "java.time.LocalDateTime", null, "org.apache.ibatis.type.LocalDateTimeTypeHandler"),
            binding(0, InputValue.InstantValue(Instant.parse("2026-11-18T03:00:17Z")), "java.time.Instant", null, "org.apache.ibatis.type.InstantTypeHandler"),
            binding(0, InputValue.OffsetDateTimeValue(OffsetDateTime.of(2026, 11, 18, 12, 34, 56, 0, ZoneOffset.UTC)), "java.time.OffsetDateTime", null, "org.apache.ibatis.type.OffsetDateTimeTypeHandler"),
        )
        sqliteCases.forEach { temporal ->
            assertFailure(
                NativeExecutionPlanMaterializer.materialize(
                    plan("SELECT ?", listOf(temporal), "SQLite", SqlDialect.SQLITE),
                    acceptAllValidator,
                ),
                PreparedPlanSqlMaterializationFailureKind.BINDING_METADATA_UNSUPPORTED,
                "prepared-plan-sql-binding-metadata-unsupported",
            )
        }

        val oracleTime = binding(
            0,
            InputValue.TimeValue(LocalTime.of(12, 34, 56)),
            "java.time.LocalTime",
            null,
            "org.apache.ibatis.type.LocalTimeTypeHandler",
        )
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(
                plan("SELECT ?", listOf(oracleTime), "Oracle", SqlDialect.ORACLE),
                acceptAllValidator,
            ),
            PreparedPlanSqlMaterializationFailureKind.BINDING_METADATA_UNSUPPORTED,
            "prepared-plan-sql-binding-metadata-unsupported",
        )
    }

    @Test
    fun mssqlDecimalPrecisionOverflowFailsClosed() {
        val overflow = binding(
            0,
            InputValue.DecimalValue(BigDecimal("9".repeat(39))),
            "java.math.BigDecimal",
            null,
            "org.apache.ibatis.type.BigDecimalTypeHandler",
        )
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(
                plan("SELECT ?", listOf(overflow), "Microsoft SQL Server", SqlDialect.MSSQL),
                acceptAllValidator,
            ),
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            "prepared-plan-sql-binding-value-unsupported",
        )
    }

    @Test
    fun typedNullPreservesJdbcTypeAuthorityWithoutSqlContext() {
        val artifact = ready(
            NativeExecutionPlanMaterializer.materialize(
                plan(
                    sql = "SELECT pg_typeof(?)::text",
                    bindings = listOf(typedNull(0, "VARCHAR")),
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
                    sql = "SELECT pg_typeof(?)::text",
                    bindings = listOf(
                        binding(
                            index = 0,
                            value = InputValue.NullValue,
                            javaType = "java.lang.Object",
                            jdbcType = "VARCHAR",
                            handler = "org.apache.ibatis.type.ObjectTypeHandler",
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
            "prepared-plan-sql-binding-value-unsupported",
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
                        "byte[]",
                        "VARBINARY",
                        "org.apache.ibatis.type.ByteArrayTypeHandler",
                    ),
                ),
            ),
            acceptAllValidator,
        )
        assertFailure(
            invalidBinary,
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            "prepared-plan-sql-binding-value-unsupported",
        )
    }

    @Test
    fun unsupportedJdbcShapeFailsClosedWithoutRenderingInput() {
        val secret = "do-not-render"
        val result = NativeExecutionPlanMaterializer.materialize(
            plan(
                sql = "SELECT ?",
                bindings = listOf(
                    binding(
                        index = 0,
                        value = InputValue.Text(secret),
                        javaType = "java.lang.String",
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
            "prepared-plan-sql-binding-metadata-unsupported",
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
                        javaType = "java.lang.Long",
                        jdbcType = "BIGINT",
                        handler = "org.apache.ibatis.type.LongTypeHandler",
                    ),
                ),
            ),
            acceptAllValidator,
        )

        assertFailure(
            result,
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            "prepared-plan-sql-binding-value-unsupported",
        )
    }

    @Test
    fun explicitBigintBigIntegerBridgeRejectsWrongWireMetadataAndOverflow() {
        val stock = binding(
            0,
            InputValue.IntegerValue(BigInteger.valueOf(Long.MAX_VALUE)),
            "java.math.BigInteger",
            "BIGINT",
            "org.apache.ibatis.type.BigIntegerTypeHandler",
        )
        val sql = "SELECT pg_typeof(?)::text"
        val materialized = NativeExecutionPlanMaterializer.materialize(plan(sql, listOf(stock)), acceptAllValidator)
        assertEquals(
            "SELECT pg_typeof(CAST('${Long.MAX_VALUE}' AS numeric))::text",
            ready(materialized).executionSql,
        )
        val unsupported = listOf(
            stock.metadata.copy(jdbcTypeIdentity = null), // jdbcType=null while effectiveJdbcType=BIGINT -> drift
            stock.metadata.copy(effectiveJdbcTypeIdentity = "DECIMAL"),
            stock.metadata.copy(mappingJavaTypeIdentity = "java.lang.Object"),
            stock.metadata.copy(typeHandlerIdentity = "org.apache.ibatis.type.ObjectTypeHandler"),
        )
        unsupported.forEach { metadata ->
            assertFailure(
                NativeExecutionPlanMaterializer.materialize(
                    plan(sql, listOf(stock.copy(metadata = metadata))),
                    acceptAllValidator,
                ),
                PreparedPlanSqlMaterializationFailureKind.BINDING_METADATA_UNSUPPORTED,
                "prepared-plan-sql-binding-metadata-unsupported",
            )
        }
        val overflow = stock.copy(value = InputValue.IntegerValue(BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)))
        assertFailure(
            NativeExecutionPlanMaterializer.materialize(plan(sql, listOf(overflow)), acceptAllValidator),
            PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
            "prepared-plan-sql-binding-value-unsupported",
        )
    }

    private fun plan(
        sql: String,
        bindings: List<PreparedBinding> = emptyList(),
        databaseId: String? = "PostgreSQL",
        sqlDialect: SqlDialect = SqlDialect.fromConventionalDatabaseId(databaseId?.let(::MyBatisDatabaseId)),
        bindMarkerOffsets: List<Int>? = defaultOffsetsFor(sql, bindings.size),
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
            javaType = "java.lang.Long",
            jdbcType = "BIGINT",
            handler = "org.apache.ibatis.type.LongTypeHandler",
        )

    private fun varchar(index: Int, value: String): PreparedBinding =
        binding(
            index = index,
            value = InputValue.Text(value),
            javaType = "java.lang.String",
            jdbcType = "VARCHAR",
            handler = "org.apache.ibatis.type.StringTypeHandler",
        )

    private fun typedNull(index: Int, jdbcType: String): PreparedBinding =
        binding(
            index = index,
            value = InputValue.NullValue,
            javaType = "java.lang.Object",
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
            property = "p$index",
            value = value,
            origin = PreparedBindingOrigin.CallerInput(
                InputRequirementId("p$index"),
                InputProvenance(
                    listOf(
                        InputEvidence.Placeholder(
                            kind = InputKind.BOUND,
                            expression = "p$index",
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
}
