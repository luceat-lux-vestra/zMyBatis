package com.algorist.zMyBatis.core.input

import com.algorist.zMyBatis.core.source.JavaTypeIdentity
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.core.source.SourceRange
import com.algorist.zMyBatis.core.source.SourceRevision
import com.algorist.zMyBatis.core.source.StatementId

@JvmInline
value class InputRequirementId(val value: String) {
    init {
        require(value.isNotBlank()) { "input requirement id must not be blank" }
    }
}

enum class InputKind {
    BOUND,
    RAW_INTERPOLATION,
}

enum class InputRequiredness {
    REQUIRED,
    OPTIONAL,
}

/**
 * How authoritative mapper source may consume one caller-supplied value.
 *
 * This is deliberately separate from [InputKind]. P2 caller-authority contracts use normal typed
 * caller values and record raw interpolation as a usage/risk surface rather than changing the value
 * itself into a second input type.
 */
enum class InputUsageKind {
    BOUND_PLACEHOLDER,
    RAW_INTERPOLATION,
}

enum class InputShape {
    SCALAR,
    OBJECT,
    LIST,
    ARRAY,
    MAP,
    TEMPORAL,
    RAW_TEXT,
    UNKNOWN,
}

enum class InputScalarType {
    STRING,
    CHAR,
    ENUM,
    BOOLEAN,
    INTEGER,
    DECIMAL,
    DATE,
    TIME,
    DATE_TIME,
    INSTANT,
    OFFSET_DATE_TIME,
    UUID,
    UNKNOWN,
}

enum class InputNullability {
    NON_NULL,
    NULLABLE,
    UNKNOWN,
}

data class ExpectedInputType(
    val shape: InputShape,
    val scalarType: InputScalarType = InputScalarType.UNKNOWN,
    val javaTypeIdentity: JavaTypeIdentity? = null,
    val nullability: InputNullability = InputNullability.UNKNOWN,
    val enumConstants: List<String>? = null,
    val enumOverridesToString: Boolean = false,
    val enumDefinesNamePropertyGetter: Boolean = false,
    val enumDefinesOrdinalPropertyGetter: Boolean = false,
) {
    init {
        val temporalTypes = setOf(
            InputScalarType.DATE,
            InputScalarType.TIME,
            InputScalarType.DATE_TIME,
            InputScalarType.INSTANT,
            InputScalarType.OFFSET_DATE_TIME,
        )
        when (shape) {
            InputShape.SCALAR -> require(scalarType !in temporalTypes) {
                "temporal scalar types require TEMPORAL shape"
            }
            InputShape.TEMPORAL -> require(scalarType in temporalTypes || scalarType == InputScalarType.UNKNOWN) {
                "TEMPORAL shape requires a temporal scalar type"
            }
            InputShape.RAW_TEXT -> require(scalarType in setOf(InputScalarType.STRING, InputScalarType.UNKNOWN)) {
                "raw text input cannot declare a non-string scalar type"
            }
            InputShape.OBJECT,
            InputShape.LIST,
            InputShape.ARRAY,
            InputShape.MAP,
            InputShape.UNKNOWN,
            -> require(scalarType == InputScalarType.UNKNOWN) {
                "structured or unknown input shapes cannot declare a scalar type"
            }
        }
        if (enumConstants != null) {
            require(shape == InputShape.SCALAR && scalarType == InputScalarType.ENUM) {
                "enum constants require SCALAR ENUM expected input type"
            }
            require(enumConstants.all { it.isNotBlank() }) {
                "enum constant names must not be blank"
            }
            require(enumConstants.distinct().size == enumConstants.size) {
                "enum constant names must not be duplicated"
            }
        }
        if (enumOverridesToString || enumDefinesNamePropertyGetter || enumDefinesOrdinalPropertyGetter) {
            require(shape == InputShape.SCALAR && scalarType == InputScalarType.ENUM) {
                "enum behavior flags require SCALAR ENUM expected input type"
            }
        }
    }
}

data class SourceEvidence(
    val sourceFileId: SourceFileId,
    val sourceRevision: SourceRevision,
    val sourceRange: SourceRange?,
)

sealed interface InputEvidence {
    data class MapperMethodParameter(
        val index: Int,
        val sourceName: String?,
        val typeIdentity: JavaTypeIdentity,
        val source: SourceEvidence,
    ) : InputEvidence {
        init {
            require(index >= 0) { "mapper method parameter index must not be negative" }
            require(sourceName == null || sourceName.isNotBlank()) {
                "mapper method parameter source name must be null or non-blank"
            }
        }
    }

    data class ExplicitParamAlias(
        val parameterIndex: Int,
        val alias: String,
        val source: SourceEvidence,
    ) : InputEvidence {
        init {
            require(parameterIndex >= 0) { "@Param parameter index must not be negative" }
            require(alias.isNotBlank()) { "@Param alias must not be blank" }
        }
    }

    data class GeneratedAlias(
        val parameterIndex: Int,
        val alias: String,
        val ruleId: String,
    ) : InputEvidence {
        init {
            require(parameterIndex >= 0) { "generated alias parameter index must not be negative" }
            require(alias.isNotBlank()) { "generated alias must not be blank" }
            require(ruleId.isNotBlank()) { "generated alias rule id must not be blank" }
        }
    }

    data class ParameterObjectFallback(
        val parameterIndex: Int,
        val mappingProperty: String,
        val ruleId: String,
    ) : InputEvidence {
        init {
            require(parameterIndex >= 0) { "parameter-object fallback index must not be negative" }
            require(mappingProperty.isNotBlank()) { "parameter-object mapping property must not be blank" }
            require(ruleId.isNotBlank()) { "parameter-object fallback rule id must not be blank" }
        }
    }

    data class ParameterObjectProperty(
        val parameterIndex: Int,
        val mappingProperty: String,
        val ruleId: String,
    ) : InputEvidence {
        init {
            require(parameterIndex >= 0) { "parameter-object property index must not be negative" }
            require(mappingProperty.isNotBlank()) { "parameter-object property must not be blank" }
            require(ruleId.isNotBlank()) { "parameter-object property rule id must not be blank" }
        }
    }

    data class NamedMapProperty(
        val parameterIndex: Int,
        val alias: String,
        val mappingProperty: String,
        val key: String,
        val ruleId: String,
    ) : InputEvidence {
        init {
            require(parameterIndex >= 0) { "named Map property index must not be negative" }
            require(alias.isNotBlank()) { "named Map alias must not be blank" }
            require(key.isNotBlank()) { "named Map property key must not be blank" }
            require(mappingProperty == "$alias.$key") {
                "named Map mapping property must match alias and key"
            }
            require(ruleId.isNotBlank()) { "named Map property rule id must not be blank" }
        }
    }

    data class XmlParameterObject(
        val source: SourceEvidence,
    ) : InputEvidence

    data class RuntimeGeneratedBinding(
        val property: String,
        val source: SourceEvidence,
    ) : InputEvidence {
        init {
            require(property.isNotBlank()) { "runtime generated binding property must not be blank" }
        }
    }

    data class Placeholder(
        val kind: InputKind,
        val expression: String,
        val source: SourceEvidence,
    ) : InputEvidence {
        init {
            require(expression.isNotBlank()) { "placeholder expression must not be blank" }
        }
    }

    data class OgnlExpression(
        val expression: String,
        val source: SourceEvidence,
    ) : InputEvidence {
        init {
            require(expression.isNotBlank()) { "OGNL expression must not be blank" }
        }
    }

    data class ForeachCollection(
        val expression: String,
        val source: SourceEvidence,
    ) : InputEvidence {
        init {
            require(expression.isNotBlank()) { "foreach collection expression must not be blank" }
        }
    }

    data class ForeachLocal(
        val name: String,
        val role: ForeachLocalRole,
        val source: SourceEvidence,
    ) : InputEvidence {
        init {
            require(name.isNotBlank()) { "foreach local name must not be blank" }
        }
    }

    data class BindLocal(
        val name: String,
        val expression: String,
        val source: SourceEvidence,
    ) : InputEvidence {
        init {
            require(name.isNotBlank()) { "bind local name must not be blank" }
            require(expression.isNotBlank()) { "bind expression must not be blank" }
        }
    }
}

enum class ForeachLocalRole {
    ITEM,
    INDEX,
}

class InputProvenance(evidence: List<InputEvidence>) {
    private val evidenceSnapshot = evidence.toList()

    init {
        require(evidenceSnapshot.isNotEmpty()) { "input provenance must contain evidence" }
    }

    val evidence: List<InputEvidence>
        get() = evidenceSnapshot.toList()

    override fun equals(other: Any?): Boolean =
        this === other || (other is InputProvenance && evidenceSnapshot == other.evidenceSnapshot)

    override fun hashCode(): Int = evidenceSnapshot.hashCode()
}

data class InputRequirement(
    val id: InputRequirementId,
    val kind: InputKind,
    val expectedType: ExpectedInputType,
    val requiredness: InputRequiredness,
    val provenance: InputProvenance,
    val usageKinds: Set<InputUsageKind> = setOf(
        if (kind == InputKind.RAW_INTERPOLATION) {
            InputUsageKind.RAW_INTERPOLATION
        } else {
            InputUsageKind.BOUND_PLACEHOLDER
        },
    ),
) {
    init {
        require((kind == InputKind.RAW_INTERPOLATION) == (expectedType.shape == InputShape.RAW_TEXT)) {
            "RAW_TEXT shape and RAW_INTERPOLATION kind must be used together"
        }
        require(usageKinds.isNotEmpty()) { "input requirement must declare at least one source usage" }
    }

    val usesRawInterpolation: Boolean
        get() = InputUsageKind.RAW_INTERPOLATION in usageKinds
}

enum class InputAliasKind {
    EXPLICIT_PARAM,
    SOURCE_PARAMETER_NAME,
    GENERIC_PARAM,
    ARGUMENT,
    COLLECTION,
    LIST,
    ARRAY,
}

data class InputAlias(
    val name: String,
    val requirementId: InputRequirementId,
    val kind: InputAliasKind,
    val provenance: InputProvenance,
) {
    init {
        require(name.isNotBlank()) { "input alias name must not be blank" }
    }
}

enum class InternalBindingKind {
    MYBATIS_CONTEXT,
    FOREACH_ITEM,
    FOREACH_INDEX,
    BIND,
    ADDITIONAL_PARAMETER,
}

data class InternalBinding(
    val name: String,
    val kind: InternalBindingKind,
    val provenance: InputProvenance,
) {
    init {
        require(name.isNotBlank()) { "internal binding name must not be blank" }
    }
}

enum class InputContractProblemKind {
    UNKNOWN,
    AMBIGUOUS,
    UNSUPPORTED,
}

data class InputContractProblem(
    val kind: InputContractProblemKind,
    val code: String,
    val requirementId: InputRequirementId?,
    val provenance: InputProvenance?,
) {
    init {
        require(code.isNotBlank()) { "input contract problem code must not be blank" }
        require(requirementId == null || provenance != null) {
            "requirement-specific input problems must carry provenance"
        }
    }
}

class ParameterContract(
    val statementId: StatementId,
    requirements: List<InputRequirement>,
    aliases: List<InputAlias>,
    internalBindings: List<InternalBinding>,
    blockingProblems: List<InputContractProblem>,
    sourceRevisions: Map<SourceFileId, SourceRevision>,
) {
    private val requirementSnapshot = requirements.toList()
    private val aliasSnapshot = aliases.toList()
    private val internalBindingSnapshot = internalBindings.toList()
    private val problemSnapshot = blockingProblems.toList()
    private val sourceRevisionSnapshot = LinkedHashMap(
        sourceRevisions.entries.sortedBy { it.key.value }.associate { it.toPair() },
    )

    init {
        require(statementId.sourceFileId in sourceRevisionSnapshot) {
            "parameter contract must include the root statement source revision"
        }
        require(requirementSnapshot.map { it.id }.distinct().size == requirementSnapshot.size) {
            "parameter contract must not contain duplicate requirement ids"
        }
        val requirementIds = requirementSnapshot.map { it.id }.toSet()
        require(aliasSnapshot.all { it.requirementId in requirementIds }) {
            "input aliases must reference an existing caller input requirement"
        }
        require(aliasSnapshot.map { it.name }.distinct().size == aliasSnapshot.size) {
            "parameter contract must not contain ambiguous input alias names"
        }
        require(internalBindingSnapshot.map { it.name to it.kind }.distinct().size == internalBindingSnapshot.size) {
            "parameter contract must not contain duplicate internal bindings of the same kind"
        }
        require(problemSnapshot.all { it.requirementId == null || it.requirementId in requirementIds }) {
            "input contract problem must reference an existing requirement or the contract as a whole"
        }
        require(
            requirementSnapshot
                .filter { it.expectedType.shape == InputShape.UNKNOWN }
                .all { requirement -> problemSnapshot.any { it.requirementId == requirement.id } },
        ) {
            "unknown input shape must have an explicit blocking problem"
        }
        require(
            requirementSnapshot.all { requirement ->
                requirement.provenance.evidence.any { evidence -> sourceEvidenceOf(evidence) != null }
            },
        ) {
            "caller input requirements must include source-backed provenance"
        }

        val provenance = buildList {
            addAll(requirementSnapshot.map { it.provenance })
            addAll(aliasSnapshot.map { it.provenance })
            addAll(internalBindingSnapshot.map { it.provenance })
            addAll(problemSnapshot.mapNotNull { it.provenance })
        }
        val sourceEvidence = provenance.flatMap { it.evidence }.mapNotNull(::sourceEvidenceOf)
        require(
            sourceEvidence.all { evidence ->
                sourceRevisionSnapshot[evidence.sourceFileId] == evidence.sourceRevision
            },
        ) {
            "input provenance source revision must match the parameter contract source revisions"
        }
    }

    val requirements: List<InputRequirement>
        get() = requirementSnapshot.toList()

    val aliases: List<InputAlias>
        get() = aliasSnapshot.toList()

    val internalBindings: List<InternalBinding>
        get() = internalBindingSnapshot.toList()

    val blockingProblems: List<InputContractProblem>
        get() = problemSnapshot.toList()

    val sourceRevisions: Map<SourceFileId, SourceRevision>
        get() = LinkedHashMap(sourceRevisionSnapshot)

    val isPreparationBlocked: Boolean
        get() = problemSnapshot.isNotEmpty()

    fun requirement(id: InputRequirementId): InputRequirement? = requirementSnapshot.firstOrNull { it.id == id }
}

private fun sourceEvidenceOf(evidence: InputEvidence): SourceEvidence? = when (evidence) {
    is InputEvidence.MapperMethodParameter -> evidence.source
    is InputEvidence.ExplicitParamAlias -> evidence.source
    is InputEvidence.GeneratedAlias -> null
    is InputEvidence.ParameterObjectFallback -> null
    is InputEvidence.ParameterObjectProperty -> null
    is InputEvidence.NamedMapProperty -> null
    is InputEvidence.XmlParameterObject -> evidence.source
    is InputEvidence.RuntimeGeneratedBinding -> evidence.source
    is InputEvidence.Placeholder -> evidence.source
    is InputEvidence.OgnlExpression -> evidence.source
    is InputEvidence.ForeachCollection -> evidence.source
    is InputEvidence.ForeachLocal -> evidence.source
    is InputEvidence.BindLocal -> evidence.source
}
