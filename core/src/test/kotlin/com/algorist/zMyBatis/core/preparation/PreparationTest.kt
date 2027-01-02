package com.algorist.zMyBatis.core.preparation

import com.algorist.zMyBatis.core.input.ExecutionInputOrigin
import com.algorist.zMyBatis.core.input.ExpectedInputType
import com.algorist.zMyBatis.core.input.InputAlias
import com.algorist.zMyBatis.core.input.InputAliasKind
import com.algorist.zMyBatis.core.input.InputContractProblem
import com.algorist.zMyBatis.core.input.InputContractProblemKind
import com.algorist.zMyBatis.core.input.InputEnvironment
import com.algorist.zMyBatis.core.input.InputEnvironmentResult
import com.algorist.zMyBatis.core.input.InputEvidence
import com.algorist.zMyBatis.core.input.InputKind
import com.algorist.zMyBatis.core.input.InputProvenance
import com.algorist.zMyBatis.core.input.InputRequiredness
import com.algorist.zMyBatis.core.input.InputRequirement
import com.algorist.zMyBatis.core.input.InputRequirementId
import com.algorist.zMyBatis.core.input.InputScalarType
import com.algorist.zMyBatis.core.input.InputShape
import com.algorist.zMyBatis.core.input.InputValue
import com.algorist.zMyBatis.core.input.ParameterContract
import com.algorist.zMyBatis.core.input.ProvidedInput
import com.algorist.zMyBatis.core.input.SourceEvidence
import com.algorist.zMyBatis.core.source.CapturedStatement
import com.algorist.zMyBatis.core.source.JavaAnnotationStatementCapture
import com.algorist.zMyBatis.core.source.JavaMethodParameterMetadata
import com.algorist.zMyBatis.core.source.JavaStatementId
import com.algorist.zMyBatis.core.source.JavaTypeIdentity
import com.algorist.zMyBatis.core.source.MethodSignature
import com.algorist.zMyBatis.core.source.MyBatisDatabaseId
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.core.source.SourceRange
import com.algorist.zMyBatis.core.source.SourceRevision
import com.algorist.zMyBatis.core.source.SourceSnapshot
import com.algorist.zMyBatis.core.source.StatementKind
import com.algorist.zMyBatis.core.source.StatementSourceGraph
import java.math.BigInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PreparationTest {
    @Test
    fun requestRejectsStatementIdentityDrift() {
        val original = capture(methodName = "find")
        val contract = buildTestContract(original)
        val environment = environment(contract)
        val drifted = capture(methodName = "other")

        val result = MyBatisPreparationRequest.create(
            PreparationSource.JavaAnnotation(drifted),
            contract,
            environment,
        )

        assertTrue(result is PreparationRequestResult.Failed)
        result as PreparationRequestResult.Failed
        assertEquals(PreparationFailureKind.STATEMENT_ID_MISMATCH, result.failure.kind)
    }

    @Test
    fun requestRejectsSourceRevisionDrift() {
        val original = capture(revision = "revision-1")
        val contract = buildTestContract(original)
        val environment = environment(contract)
        val drifted = capture(revision = "revision-2")

        val result = MyBatisPreparationRequest.create(
            PreparationSource.JavaAnnotation(drifted),
            contract,
            environment,
        )

        assertTrue(result is PreparationRequestResult.Failed)
        result as PreparationRequestResult.Failed
        assertEquals(PreparationFailureKind.SOURCE_REVISION_MISMATCH, result.failure.kind)
    }

    @Test
    fun requestRejectsEnvironmentBuiltForDifferentContractShape() {
        val capture = capture()
        val original = buildTestContract(capture)
        val environment = environment(original)
        val changedAliases = original.aliases.map { alias: InputAlias -> alias.copy(name = "renamed") }
        val changedContract = ParameterContract(
            statementId = original.statementId,
            requirements = original.requirements,
            aliases = changedAliases,
            internalBindings = original.internalBindings,
            blockingProblems = original.blockingProblems,
            sourceRevisions = original.sourceRevisions,
        )

        val result = MyBatisPreparationRequest.create(
            PreparationSource.JavaAnnotation(capture),
            changedContract,
            environment,
        )

        assertTrue(result is PreparationRequestResult.Failed)
        result as PreparationRequestResult.Failed
        assertEquals(PreparationFailureKind.INPUT_ENVIRONMENT_MISMATCH, result.failure.kind)
    }

    @Test
    fun blockedContractCannotBecomePreparationRequest() {
        val staticCapture = capture()
        val staticContract = buildTestContract(staticCapture)
        val environment = environment(staticContract)
        val dynamicCapture = capture(sql = "<script>select #{id}</script>")
        val blockedContract = buildTestContract(dynamicCapture, blocked = true)

        val result = MyBatisPreparationRequest.create(
            PreparationSource.JavaAnnotation(dynamicCapture),
            blockedContract,
            environment,
        )

        assertTrue(result is PreparationRequestResult.Failed)
        result as PreparationRequestResult.Failed
        assertEquals(PreparationFailureKind.INPUT_CONTRACT_BLOCKED, result.failure.kind)
    }

    @Test
    fun requestRejectsDatabaseIdSelectionPreparationDrift() {
        val selected = capture(databaseId = MyBatisDatabaseId("PostgreSQL"))
        val contract = buildTestContract(selected)
        val environment = environment(contract)

        val result = MyBatisPreparationRequest.create(
            PreparationSource.JavaAnnotation(selected),
            contract,
            environment,
            effectiveDatabaseId = MyBatisDatabaseId("Oracle"),
        )

        assertTrue(result is PreparationRequestResult.Failed)
        result as PreparationRequestResult.Failed
        assertEquals(PreparationFailureKind.PREPARATION_INVARIANT, result.failure.kind)
        assertEquals("preparation-database-id-context-mismatch", result.failure.code)
    }

    @Test
    fun preparedExecutionCopiesMutableCollectionsAndAllowsIndependentRawAndBoundUsage() {
        val capture = capture()
        val contract = buildTestContract(capture)
        val requirement = contract.requirements.single()
        val revisions = linkedMapOf(SourceFileId("mapper.java") to SourceRevision("revision-1"))
        val metadata = PreparedBindingMetadata(
            declaredJavaTypeIdentity = JavaTypeIdentity("java.lang.Long"),
            mappingJavaTypeIdentity = "java.lang.Long",
            jdbcTypeIdentity = null,
            typeHandlerIdentity = "org.apache.ibatis.type.LongTypeHandler",
            parameterMode = "IN",
            numericScale = null,
        )
        val binding = PreparedBinding(
            index = 0,
            property = "id",
            value = InputValue.IntegerValue(BigInteger.ONE),
            origin = PreparedBindingOrigin.CallerInput(requirement.id, requirement.provenance),
            metadata = metadata,
        )
        assertFalse(binding.additionalParameter)
        assertEquals(requirement.id, binding.requirementId)
        assertEquals(requirement.provenance, binding.provenance)

        val execution = PreparedExecution(
            statementId = capture.sourceGraph.rootStatement.id,
            statementKind = StatementKind.SELECT,
            sourceRevisions = revisions,
            sqlWithPlaceholders = "select ?",
            orderedBindings = listOf(binding),
            rawInterpolations = emptyList(),
            preparationMetadata = PreparationMetadata(
                "org.mybatis:mybatis",
                "3.5.19",
                "org.apache.ibatis.scripting.xmltags.XMLLanguageDriver",
            ),
        )
        revisions.clear()
        assertEquals(SourceRevision("revision-1"), execution.sourceRevisions[SourceFileId("mapper.java")])

        val mixedUsageExecution = PreparedExecution(
            statementId = capture.sourceGraph.rootStatement.id,
            statementKind = StatementKind.SELECT,
            sourceRevisions = execution.sourceRevisions,
            sqlWithPlaceholders = "select ?",
            orderedBindings = listOf(binding),
            rawInterpolations = listOf(
                PreparedRawInterpolation(
                    requirement.id,
                    requirement.provenance,
                    ExecutionInputOrigin.USER_ENTERED,
                ),
            ),
            preparationMetadata = execution.preparationMetadata,
        )
        assertEquals(requirement.id, mixedUsageExecution.orderedBindings.single().requirementId)
        assertEquals(requirement.id, mixedUsageExecution.rawInterpolations.single().requirementId)
    }

    private fun buildTestContract(
        capture: JavaAnnotationStatementCapture,
        blocked: Boolean = false,
    ): ParameterContract {
        val snapshot = capture.sourceGraph.sourceSnapshots.single()
        val evidence = SourceEvidence(snapshot.fileId, snapshot.revision, capture.sourceGraph.rootStatement.sourceRange)
        val param = capture.parameters.single()
        val provenance = InputProvenance(
            listOf(InputEvidence.MapperMethodParameter(param.index, param.sourceName, param.typeIdentity, evidence)),
        )
        val reqId = InputRequirementId("param:${param.index}")
        val requirement = InputRequirement(
            id = reqId,
            kind = InputKind.BOUND,
            expectedType = ExpectedInputType(InputShape.SCALAR, InputScalarType.INTEGER, param.typeIdentity),
            requiredness = InputRequiredness.REQUIRED,
            provenance = provenance,
        )
        val alias = InputAlias(
            name = checkNotNull(param.myBatisParamAlias),
            requirementId = reqId,
            kind = InputAliasKind.EXPLICIT_PARAM,
            provenance = provenance,
        )
        val problems = if (blocked) {
            listOf(InputContractProblem(InputContractProblemKind.UNSUPPORTED, "dynamic-script-blocked", null, evidence.let { null }))
        } else {
            emptyList()
        }
        return ParameterContract(
            statementId = capture.sourceGraph.rootStatement.id,
            requirements = if (blocked) emptyList() else listOf(requirement),
            aliases = if (blocked) emptyList() else listOf(alias),
            internalBindings = emptyList(),
            blockingProblems = problems,
            sourceRevisions = mapOf(snapshot.fileId to snapshot.revision),
        )
    }

    private fun environment(contract: ParameterContract): InputEnvironment {
        val requirement = contract.requirements.single()
        val result = InputEnvironment.validate(
            contract,
            listOf(
                ProvidedInput(
                    requirement.id,
                    InputValue.IntegerValue(BigInteger.valueOf(42)),
                    ExecutionInputOrigin.USER_ENTERED,
                ),
            ),
        )
        assertTrue(result is InputEnvironmentResult.Success)
        return (result as InputEnvironmentResult.Success).environment
    }

    private fun capture(
        methodName: String = "find",
        revision: String = "revision-1",
        sql: String = "select #{id}",
        databaseId: MyBatisDatabaseId? = null,
    ): JavaAnnotationStatementCapture {
        val fileId = SourceFileId("mapper.java")
        val statementId = JavaStatementId(
            fileId,
            "fixture.Mapper",
            MethodSignature(methodName, listOf(JavaTypeIdentity("java.lang.Long"))),
        )
        val snapshot = SourceSnapshot(fileId, SourceRevision(revision), "mapper-source")
        val graph = StatementSourceGraph(
            rootStatement = CapturedStatement(statementId, StatementKind.SELECT, SourceRange(0, snapshot.content.length)),
            sourceSnapshots = listOf(snapshot),
            dependencies = emptyList(),
        )
        return JavaAnnotationStatementCapture(
            graph,
            sqlSegments = listOf(sql),
            parameters = listOf(
                JavaMethodParameterMetadata(
                    index = 0,
                    sourceName = "id",
                    typeIdentity = JavaTypeIdentity("java.lang.Long"),
                    myBatisParamAlias = "id",
                ),
            ),
            effectiveDatabaseId = databaseId,
        )
    }
}
