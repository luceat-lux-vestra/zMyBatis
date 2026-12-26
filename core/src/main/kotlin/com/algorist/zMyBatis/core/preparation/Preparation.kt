package com.algorist.zMyBatis.core.preparation

import com.algorist.zMyBatis.core.input.ExecutionInputOrigin
import com.algorist.zMyBatis.core.input.InputEnvironment
import com.algorist.zMyBatis.core.input.InputEnvironmentResult
import com.algorist.zMyBatis.core.input.InputProvenance
import com.algorist.zMyBatis.core.input.InputRequirementId
import com.algorist.zMyBatis.core.input.InputValue
import com.algorist.zMyBatis.core.input.InternalBinding
import com.algorist.zMyBatis.core.input.ParameterContract
import com.algorist.zMyBatis.core.source.JavaAnnotationStatementCapture
import com.algorist.zMyBatis.core.source.JavaTypeIdentity
import com.algorist.zMyBatis.core.source.MyBatisDatabaseId
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.core.source.SourceRevision
import com.algorist.zMyBatis.core.source.StatementId
import com.algorist.zMyBatis.core.source.StatementKind
import com.algorist.zMyBatis.core.source.StatementSourceGraph

sealed interface PreparationSource {
    val sourceGraph: StatementSourceGraph

    data class JavaAnnotation(
        val capture: JavaAnnotationStatementCapture,
    ) : PreparationSource {
        override val sourceGraph: StatementSourceGraph
            get() = capture.sourceGraph
    }
}

enum class PreparationFailureKind {
    INPUT_CONTRACT_BLOCKED,
    INPUT_ENVIRONMENT_MISMATCH,
    STATEMENT_ID_MISMATCH,
    SOURCE_REVISION_MISMATCH,
    UNSUPPORTED_SEMANTIC,
    MYBATIS_PARSE,
    OGNL,
    BINDING_RESOLUTION,
    UNSUPPORTED_BINDING_VALUE,
    UNSUPPORTED_TYPE_HANDLER,
    PARAMETER_MAPPING_MISMATCH,
    PREPARATION_INVARIANT,
}

data class PreparationFailure(
    val kind: PreparationFailureKind,
    val code: String,
    val bindingProperty: String? = null,
    val diagnosticType: String? = null,
) {
    init {
        require(code.isNotBlank()) { "preparation failure code must not be blank" }
        require(bindingProperty == null || bindingProperty.isNotBlank()) {
            "binding property must be null or non-blank"
        }
        require(diagnosticType == null || diagnosticType.isNotBlank()) {
            "diagnostic type must be null or non-blank"
        }
    }
}

sealed interface PreparationRequestResult {
    data class Ready(val request: MyBatisPreparationRequest) : PreparationRequestResult
    data class Failed(val failure: PreparationFailure) : PreparationRequestResult
}

class MyBatisPreparationRequest private constructor(
    val source: PreparationSource,
    val parameterContract: ParameterContract,
    val inputEnvironment: InputEnvironment,
    val effectiveDatabaseId: MyBatisDatabaseId?,
) {
    val statementId: StatementId
        get() = source.sourceGraph.rootStatement.id

    val statementKind: StatementKind
        get() = source.sourceGraph.rootStatement.kind

    val sourceRevisions: Map<SourceFileId, SourceRevision>
        get() = source.authoritySourceRevisions()

    companion object {
        private const val BLOCKED_CONTRACT = "preparation-input-contract-blocked"
        private const val STATEMENT_DRIFT = "preparation-statement-identity-drift"
        private const val REVISION_DRIFT = "preparation-source-revision-drift"
        private const val ENVIRONMENT_DRIFT = "preparation-input-environment-drift"
        private const val JAVA_DEPENDENCY_UNSUPPORTED = "java-annotation-preparation-dependency-unsupported"
        private const val DATABASE_ID_CONTEXT_MISMATCH = "preparation-database-id-context-mismatch"

        fun create(
            source: PreparationSource,
            parameterContract: ParameterContract,
            inputEnvironment: InputEnvironment,
            effectiveDatabaseId: MyBatisDatabaseId? = null,
        ): PreparationRequestResult {
            if (parameterContract.isPreparationBlocked) {
                return PreparationRequestResult.Failed(
                    PreparationFailure(PreparationFailureKind.INPUT_CONTRACT_BLOCKED, BLOCKED_CONTRACT),
                )
            }

            val statementId = source.sourceGraph.rootStatement.id
            if (parameterContract.statementId != statementId || inputEnvironment.statementId != statementId) {
                return PreparationRequestResult.Failed(
                    PreparationFailure(PreparationFailureKind.STATEMENT_ID_MISMATCH, STATEMENT_DRIFT),
                )
            }

            val sourceRevisions = source.authoritySourceRevisions()
            if (
                parameterContract.sourceRevisions != sourceRevisions ||
                inputEnvironment.sourceRevisions != sourceRevisions
            ) {
                return PreparationRequestResult.Failed(
                    PreparationFailure(PreparationFailureKind.SOURCE_REVISION_MISMATCH, REVISION_DRIFT),
                )
            }

            val environmentValidation = InputEnvironment.validate(
                parameterContract,
                inputEnvironment.values.values.toList(),
            )
            if (
                environmentValidation !is InputEnvironmentResult.Success ||
                environmentValidation.environment.statementId != inputEnvironment.statementId ||
                environmentValidation.environment.sourceRevisions != inputEnvironment.sourceRevisions ||
                environmentValidation.environment.aliases != inputEnvironment.aliases ||
                environmentValidation.environment.values != inputEnvironment.values
            ) {
                return PreparationRequestResult.Failed(
                    PreparationFailure(PreparationFailureKind.INPUT_ENVIRONMENT_MISMATCH, ENVIRONMENT_DRIFT),
                )
            }

            when (source) {
                is PreparationSource.JavaAnnotation -> {
                    if (source.sourceGraph.dependencies.isNotEmpty()) {
                        return PreparationRequestResult.Failed(
                            PreparationFailure(
                                PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                                JAVA_DEPENDENCY_UNSUPPORTED,
                            ),
                        )
                    }
                }
                is XmlMapperPreparationSource -> Unit
            }

            val selectedDatabaseId = when (source) {
                is PreparationSource.JavaAnnotation -> source.capture.effectiveDatabaseId
                is XmlMapperPreparationSource -> source.effectiveDatabaseId
            }
            if (
                selectedDatabaseId != null &&
                effectiveDatabaseId != null &&
                selectedDatabaseId != effectiveDatabaseId
            ) {
                return PreparationRequestResult.Failed(
                    PreparationFailure(
                        PreparationFailureKind.PREPARATION_INVARIANT,
                        DATABASE_ID_CONTEXT_MISMATCH,
                    ),
                )
            }
            val resolvedDatabaseId = selectedDatabaseId ?: effectiveDatabaseId

            return PreparationRequestResult.Ready(
                MyBatisPreparationRequest(source, parameterContract, inputEnvironment, resolvedDatabaseId),
            )
        }
    }
}

private fun PreparationSource.authoritySourceRevisions(): Map<SourceFileId, SourceRevision> = when (this) {
    is PreparationSource.JavaAnnotation -> sourceGraph.sourceSnapshots.associate { it.fileId to it.revision }
    is XmlMapperPreparationSource -> sourceRevisions
}

data class PreparedBindingMetadata(
    val declaredJavaTypeIdentity: JavaTypeIdentity?,
    val mappingJavaTypeIdentity: String?,
    /** JDBC type explicitly carried by the MyBatis ParameterMapping, if any. */
    val jdbcTypeIdentity: String?,
    /** Effective JDBC type used for binding; may come from Configuration.jdbcTypeForNull. */
    val effectiveJdbcTypeIdentity: String? = jdbcTypeIdentity,
    val typeHandlerIdentity: String,
    val parameterMode: String,
    val numericScale: Int?,
) {
    init {
        require(mappingJavaTypeIdentity == null || mappingJavaTypeIdentity.isNotBlank()) {
            "mapping Java type identity must be null or non-blank"
        }
        require(jdbcTypeIdentity == null || jdbcTypeIdentity.isNotBlank()) {
            "JDBC type identity must be null or non-blank"
        }
        require(effectiveJdbcTypeIdentity == null || effectiveJdbcTypeIdentity.isNotBlank()) {
            "effective JDBC type identity must be null or non-blank"
        }
        require(typeHandlerIdentity.isNotBlank()) { "type handler identity must not be blank" }
        require(parameterMode.isNotBlank()) { "parameter mode must not be blank" }
    }
}

sealed interface PreparedBindingOrigin {
    data class CallerInput(
        val requirementId: InputRequirementId,
        val provenance: InputProvenance,
    ) : PreparedBindingOrigin

    data class MyBatisAdditional(
        val internalBinding: InternalBinding,
    ) : PreparedBindingOrigin
}

data class PreparedBinding(
    val index: Int,
    val property: String,
    val value: InputValue,
    val origin: PreparedBindingOrigin,
    val metadata: PreparedBindingMetadata,
) {
    init {
        require(index >= 0) { "prepared binding index must not be negative" }
        require(property.isNotBlank()) { "prepared binding property must not be blank" }
        require(value !is InputValue.RawText) { "raw interpolation cannot become a bound parameter value" }
    }

    val requirementId: InputRequirementId?
        get() = (origin as? PreparedBindingOrigin.CallerInput)?.requirementId

    val provenance: InputProvenance
        get() = when (origin) {
            is PreparedBindingOrigin.CallerInput -> origin.provenance
            is PreparedBindingOrigin.MyBatisAdditional -> origin.internalBinding.provenance
        }

    val additionalParameter: Boolean
        get() = origin is PreparedBindingOrigin.MyBatisAdditional
}

data class PreparedRawInterpolation(
    val requirementId: InputRequirementId,
    val provenance: InputProvenance,
    val origin: ExecutionInputOrigin,
)

data class PreparationMetadata(
    val engineIdentity: String,
    val engineVersion: String,
    val languageDriverIdentity: String,
    val databaseId: String? = null,
) {
    init {
        require(engineIdentity.isNotBlank()) { "preparation engine identity must not be blank" }
        require(engineVersion.isNotBlank()) { "preparation engine version must not be blank" }
        require(languageDriverIdentity.isNotBlank()) { "language driver identity must not be blank" }
        require(databaseId == null || databaseId.isNotBlank()) {
            "preparation database id must be null or non-blank"
        }
    }
}

class PreparedExecution(
    val statementId: StatementId,
    val statementKind: StatementKind,
    sourceRevisions: Map<SourceFileId, SourceRevision>,
    val sqlWithPlaceholders: String,
    orderedBindings: List<PreparedBinding>,
    rawInterpolations: List<PreparedRawInterpolation>,
    val preparationMetadata: PreparationMetadata,
    bindMarkerOffsets: List<Int>? = if (orderedBindings.isEmpty()) emptyList() else null,
) {
    private val sourceRevisionSnapshot = LinkedHashMap(
        sourceRevisions.entries.sortedBy { it.key.value }.associate { it.toPair() },
    )
    private val bindingSnapshot = orderedBindings.toList()
    private val rawInterpolationSnapshot = rawInterpolations.toList()
    private val bindMarkerOffsetSnapshot = bindMarkerOffsets?.toList()

    init {
        require(statementId.sourceFileId in sourceRevisionSnapshot) {
            "prepared execution must include its root source revision"
        }
        require(sqlWithPlaceholders.isNotBlank()) { "prepared SQL must not be blank" }
        require(bindingSnapshot.indices.all { index -> bindingSnapshot[index].index == index }) {
            "prepared bindings must be contiguous and ordered"
        }
        require(rawInterpolationSnapshot.map { it.requirementId }.distinct().size == rawInterpolationSnapshot.size) {
            "raw interpolation requirements must not be duplicated"
        }
        if (bindMarkerOffsetSnapshot != null) {
            require(bindMarkerOffsetSnapshot.size == bindingSnapshot.size) {
                "bind marker offset count must match ordered binding count"
            }
            require(
                bindMarkerOffsetSnapshot.all { offset ->
                    offset in sqlWithPlaceholders.indices && sqlWithPlaceholders[offset] == '?'
                },
            ) {
                "every bind marker offset must index '?' in sqlWithPlaceholders"
            }
            require(bindMarkerOffsetSnapshot.zipWithNext().all { (left, right) -> left < right }) {
                "bind marker offsets must be strictly increasing"
            }
        }
    }

    val sourceRevisions: Map<SourceFileId, SourceRevision>
        get() = LinkedHashMap(sourceRevisionSnapshot)

    val orderedBindings: List<PreparedBinding>
        get() = bindingSnapshot.toList()

    val rawInterpolations: List<PreparedRawInterpolation>
        get() = rawInterpolationSnapshot.toList()

    val bindMarkerOffsets: List<Int>?
        get() = bindMarkerOffsetSnapshot?.toList()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PreparedExecution) return false

        return statementId == other.statementId &&
            statementKind == other.statementKind &&
            sourceRevisionSnapshot == other.sourceRevisionSnapshot &&
            sqlWithPlaceholders == other.sqlWithPlaceholders &&
            bindingSnapshot == other.bindingSnapshot &&
            rawInterpolationSnapshot == other.rawInterpolationSnapshot &&
            preparationMetadata == other.preparationMetadata &&
            bindMarkerOffsetSnapshot == other.bindMarkerOffsetSnapshot
    }

    override fun hashCode(): Int {
        var result = statementId.hashCode()
        result = 31 * result + statementKind.hashCode()
        result = 31 * result + sourceRevisionSnapshot.hashCode()
        result = 31 * result + sqlWithPlaceholders.hashCode()
        result = 31 * result + bindingSnapshot.hashCode()
        result = 31 * result + rawInterpolationSnapshot.hashCode()
        result = 31 * result + preparationMetadata.hashCode()
        result = 31 * result + bindMarkerOffsetSnapshot.hashCode()
        return result
    }
}

sealed interface PreparationResult {
    data class Success(val execution: PreparedExecution) : PreparationResult
    data class Failed(val failure: PreparationFailure) : PreparationResult
}

