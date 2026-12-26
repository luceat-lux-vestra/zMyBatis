package com.algorist.zMyBatis.core.input

import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.core.source.SourceRevision
import com.algorist.zMyBatis.core.source.StatementId
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.util.UUID

sealed interface InputValue {
    data object NullValue : InputValue

    data class Text(val value: String) : InputValue

    data class RawText(val value: String) : InputValue

    data class BooleanValue(val value: Boolean) : InputValue

    data class IntegerValue(val value: BigInteger) : InputValue

    data class DecimalValue(val value: BigDecimal) : InputValue

    data class DateValue(val value: LocalDate) : InputValue

    data class TimeValue(val value: LocalTime) : InputValue

    data class DateTimeValue(val value: LocalDateTime) : InputValue

    data class InstantValue(val value: Instant) : InputValue

    data class OffsetDateTimeValue(val value: OffsetDateTime) : InputValue

    data class UuidValue(val value: UUID) : InputValue

    class ObjectValue(entries: Map<String, InputValue>) : InputValue {
        private val entrySnapshot = LinkedHashMap(entries)

        val entries: Map<String, InputValue>
            get() = LinkedHashMap(entrySnapshot)

        override fun equals(other: Any?): Boolean =
            this === other || (other is ObjectValue && entrySnapshot == other.entrySnapshot)

        override fun hashCode(): Int = entrySnapshot.hashCode()
    }

    class MapValue(entries: Map<String, InputValue>) : InputValue {
        private val entrySnapshot = LinkedHashMap(entries)

        val entries: Map<String, InputValue>
            get() = LinkedHashMap(entrySnapshot)

        override fun equals(other: Any?): Boolean =
            this === other || (other is MapValue && entrySnapshot == other.entrySnapshot)

        override fun hashCode(): Int = entrySnapshot.hashCode()
    }

    class ListValue(elements: List<InputValue>) : InputValue {
        private val elementSnapshot = elements.toList()

        val elements: List<InputValue>
            get() = elementSnapshot.toList()

        override fun equals(other: Any?): Boolean =
            this === other || (other is ListValue && elementSnapshot == other.elementSnapshot)

        override fun hashCode(): Int = elementSnapshot.hashCode()
    }

    class ArrayValue(elements: List<InputValue>) : InputValue {
        private val elementSnapshot = elements.toList()

        val elements: List<InputValue>
            get() = elementSnapshot.toList()

        override fun equals(other: Any?): Boolean =
            this === other || (other is ArrayValue && elementSnapshot == other.elementSnapshot)

        override fun hashCode(): Int = elementSnapshot.hashCode()
    }
}

enum class ExecutionInputOrigin {
    USER_ENTERED,
    USER_ACCEPTED_RETAINED,
    RUNTIME_OBSERVED,
}

data class ProvidedInput(
    val requirementId: InputRequirementId,
    val value: InputValue,
    val origin: ExecutionInputOrigin,
)

enum class InputEnvironmentFailureKind {
    CONTRACT_BLOCKED,
    DUPLICATE_INPUT,
    UNKNOWN_REQUIREMENT,
    MISSING_REQUIRED_INPUT,
    KIND_MISMATCH,
    SHAPE_MISMATCH,
    TYPE_MISMATCH,
    RAW_RETAINED_INPUT_FORBIDDEN,
    NULL_NOT_ALLOWED,
}

data class InputEnvironmentFailure(
    val kind: InputEnvironmentFailureKind,
    val requirementId: InputRequirementId?,
)

sealed interface InputEnvironmentResult {
    data class Success(val environment: InputEnvironment) : InputEnvironmentResult

    class Failure(failures: List<InputEnvironmentFailure>) : InputEnvironmentResult {
        private val failureSnapshot = failures.toList()

        init {
            require(failureSnapshot.isNotEmpty()) { "input environment failure must contain at least one failure" }
        }

        val failures: List<InputEnvironmentFailure>
            get() = failureSnapshot.toList()

        override fun equals(other: Any?): Boolean =
            this === other || (other is Failure && failureSnapshot == other.failureSnapshot)

        override fun hashCode(): Int = failureSnapshot.hashCode()
    }
}

class InputEnvironment private constructor(
    val statementId: StatementId,
    sourceRevisions: Map<SourceFileId, SourceRevision>,
    aliases: List<InputAlias>,
    values: Map<InputRequirementId, ProvidedInput>,
) {
    private val sourceRevisionSnapshot = LinkedHashMap(sourceRevisions)
    private val aliasSnapshot = aliases.toList()
    private val valueSnapshot = LinkedHashMap(values)

    val sourceRevisions: Map<SourceFileId, SourceRevision>
        get() = LinkedHashMap(sourceRevisionSnapshot)

    val aliases: List<InputAlias>
        get() = aliasSnapshot.toList()

    val values: Map<InputRequirementId, ProvidedInput>
        get() = LinkedHashMap(valueSnapshot)

    fun value(id: InputRequirementId): ProvidedInput? = valueSnapshot[id]

    companion object {
        fun validate(
            contract: ParameterContract,
            providedInputs: List<ProvidedInput>,
        ): InputEnvironmentResult {
            if (contract.isPreparationBlocked) {
                return InputEnvironmentResult.Failure(
                    listOf(InputEnvironmentFailure(InputEnvironmentFailureKind.CONTRACT_BLOCKED, null)),
                )
            }

            val failures = mutableListOf<InputEnvironmentFailure>()
            val grouped = providedInputs.groupBy { it.requirementId }
            grouped.filterValues { it.size > 1 }.keys.forEach { id ->
                failures += InputEnvironmentFailure(InputEnvironmentFailureKind.DUPLICATE_INPUT, id)
            }

            val uniqueInputs = LinkedHashMap<InputRequirementId, ProvidedInput>()
            providedInputs.forEach { input ->
                if (input.requirementId !in uniqueInputs) {
                    uniqueInputs[input.requirementId] = input
                }
            }

            uniqueInputs.forEach { (id, provided) ->
                val requirement = contract.requirement(id)
                if (requirement == null) {
                    failures += InputEnvironmentFailure(InputEnvironmentFailureKind.UNKNOWN_REQUIREMENT, id)
                    return@forEach
                }

                if (provided.origin == ExecutionInputOrigin.RUNTIME_OBSERVED) {
                    failures += InputEnvironmentFailure(
                        InputEnvironmentFailureKind.KIND_MISMATCH,
                        id,
                    )
                    return@forEach
                }

                val kindMatches = when (requirement.kind) {
                    InputKind.RAW_INTERPOLATION -> provided.value is InputValue.RawText
                    InputKind.BOUND -> provided.value !is InputValue.RawText
                }
                if (!kindMatches) {
                    failures += InputEnvironmentFailure(InputEnvironmentFailureKind.KIND_MISMATCH, id)
                }

                if (requirement.kind == InputKind.RAW_INTERPOLATION &&
                    provided.origin == ExecutionInputOrigin.USER_ACCEPTED_RETAINED
                ) {
                    failures += InputEnvironmentFailure(
                        InputEnvironmentFailureKind.RAW_RETAINED_INPUT_FORBIDDEN,
                        id,
                    )
                }

                if (provided.value is InputValue.NullValue) {
                    if (requirement.expectedType.nullability != InputNullability.NULLABLE) {
                        failures += InputEnvironmentFailure(InputEnvironmentFailureKind.NULL_NOT_ALLOWED, id)
                    }
                    return@forEach
                }

                if (!kindMatches) {
                    return@forEach
                }

                if (!matchesShape(provided.value, requirement.expectedType.shape)) {
                    failures += InputEnvironmentFailure(InputEnvironmentFailureKind.SHAPE_MISMATCH, id)
                    return@forEach
                }

                if (!matchesExpectedType(provided.value, requirement.expectedType)) {
                    failures += InputEnvironmentFailure(InputEnvironmentFailureKind.TYPE_MISMATCH, id)
                }
            }

            contract.requirements
                .filter { it.requiredness == InputRequiredness.REQUIRED }
                .filterNot { it.id in uniqueInputs }
                .forEach { requirement ->
                    failures += InputEnvironmentFailure(
                        InputEnvironmentFailureKind.MISSING_REQUIRED_INPUT,
                        requirement.id,
                    )
                }

            if (failures.isNotEmpty()) {
                return InputEnvironmentResult.Failure(failures.toList())
            }

            return InputEnvironmentResult.Success(
                InputEnvironment(
                    contract.statementId,
                    contract.sourceRevisions,
                    contract.aliases,
                    uniqueInputs,
                ),
            )
        }

        private fun matchesShape(value: InputValue, shape: InputShape): Boolean = when (shape) {
            InputShape.SCALAR -> value is InputValue.Text ||
                value is InputValue.BooleanValue ||
                value is InputValue.IntegerValue ||
                value is InputValue.DecimalValue ||
                value is InputValue.UuidValue
            InputShape.OBJECT -> value is InputValue.ObjectValue
            InputShape.LIST -> value is InputValue.ListValue
            InputShape.ARRAY -> value is InputValue.ArrayValue
            InputShape.MAP -> value is InputValue.MapValue
            InputShape.TEMPORAL -> value is InputValue.DateValue ||
                value is InputValue.TimeValue ||
                value is InputValue.DateTimeValue ||
                value is InputValue.InstantValue ||
                value is InputValue.OffsetDateTimeValue
            InputShape.RAW_TEXT -> value is InputValue.RawText
            InputShape.UNKNOWN -> false
        }

        private fun matchesExpectedType(value: InputValue, expected: ExpectedInputType): Boolean =
            when (expected.shape) {
                InputShape.SCALAR -> when (expected.scalarType) {
                    InputScalarType.STRING -> value is InputValue.Text
                    InputScalarType.CHAR -> value is InputValue.Text && value.value.length == 1
                    InputScalarType.ENUM -> value is InputValue.Text &&
                        (expected.enumConstants == null || value.value in expected.enumConstants)
                    InputScalarType.BOOLEAN -> value is InputValue.BooleanValue
                    InputScalarType.INTEGER -> value is InputValue.IntegerValue
                    InputScalarType.DECIMAL -> value is InputValue.DecimalValue
                    InputScalarType.UUID -> value is InputValue.UuidValue
                    InputScalarType.UNKNOWN -> true
                    InputScalarType.DATE,
                    InputScalarType.TIME,
                    InputScalarType.DATE_TIME,
                    InputScalarType.INSTANT,
                    InputScalarType.OFFSET_DATE_TIME,
                    -> false
                }
                InputShape.TEMPORAL -> when (expected.scalarType) {
                    InputScalarType.DATE -> value is InputValue.DateValue
                    InputScalarType.TIME -> value is InputValue.TimeValue
                    InputScalarType.DATE_TIME -> value is InputValue.DateTimeValue
                    InputScalarType.INSTANT -> value is InputValue.InstantValue
                    InputScalarType.OFFSET_DATE_TIME -> value is InputValue.OffsetDateTimeValue
                    InputScalarType.UNKNOWN -> true
                    InputScalarType.STRING,
                    InputScalarType.CHAR,
                    InputScalarType.ENUM,
                    InputScalarType.BOOLEAN,
                    InputScalarType.INTEGER,
                    InputScalarType.DECIMAL,
                    InputScalarType.UUID,
                    -> false
                }
                InputShape.OBJECT -> value is InputValue.ObjectValue
                InputShape.LIST -> value is InputValue.ListValue
                InputShape.ARRAY -> value is InputValue.ArrayValue
                InputShape.MAP -> value is InputValue.MapValue
                InputShape.RAW_TEXT -> value is InputValue.RawText
                InputShape.UNKNOWN -> false
            }
    }
}
