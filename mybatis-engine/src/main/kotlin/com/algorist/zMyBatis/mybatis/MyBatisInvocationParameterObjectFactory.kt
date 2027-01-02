package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.input.InputRequirement
import com.algorist.zMyBatis.core.input.InputRequirementId
import com.algorist.zMyBatis.core.input.InputShape
import com.algorist.zMyBatis.core.input.InputValue
import com.algorist.zMyBatis.core.preparation.MyBatisPreparationRequest
import com.algorist.zMyBatis.core.preparation.PreparationFailure
import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import com.algorist.zMyBatis.core.preparation.PreparationSource
import com.algorist.zMyBatis.core.preparation.XmlMapperPreparationSource
import com.algorist.zMyBatis.core.source.JavaMethodParameterMetadata

/**
 * Builds strictly JDK-owned invocation payloads from caller authority only.
 *
 * Dynamic SQL structure never participates in this decision. Multi-parameter payloads are passed
 * across the classloader boundary as a plain JDK [LinkedHashMap] with [MyBatisParameterType.Multi],
 * and `:mybatis-sandbox-agent` instantiates `MapperMethod.ParamMap` strictly inside the child
 * sandbox loader so no parent-loader MyBatis type ever crosses the boundary.
 */
internal object MyBatisInvocationParameterObjectFactory {
    private const val VALUE_MISSING = "invocation-parameter-value-missing"
    private const val VALUE_UNSUPPORTED = "invocation-parameter-value-unsupported"
    private const val CONTRACT_INVALID = "invocation-parameter-contract-invalid"
    private const val XML_PARAMETER_OBJECT_ID = "xml-parameter-object"
    private const val ROW_BOUNDS = "org.apache.ibatis.session.RowBounds"
    private const val RESULT_HANDLER = "org.apache.ibatis.session.ResultHandler"

    data class Ready(
        val parameterObject: Any?,
        val parameterType: MyBatisParameterType,
        val aliasToRequirementId: Map<String, InputRequirementId>,
        val directRequirementId: InputRequirementId?,
        val dtoBinaryNames: Map<InputRequirementId, String> = emptyMap(),
        val untypedDtoIds: Set<InputRequirementId> = emptySet(),
    ) {
        val dtoIds: Set<InputRequirementId> get() = dtoBinaryNames.keys
    }

    sealed interface Result {
        data class Success(val payload: Ready) : Result
        data class Failed(val failure: PreparationFailure) : Result
    }

    fun create(
        request: MyBatisPreparationRequest,
        tagDtoObjects: Boolean = false,
    ): Result = when (val source = request.source) {
        is PreparationSource.JavaAnnotation ->
            fromMapperMethod(request, source.capture.parameters, tagDtoObjects)
        is XmlMapperPreparationSource ->
            source.mapperMethod?.let { mapper ->
                fromMapperMethod(request, mapper.parameters, tagDtoObjects)
            } ?: fromXmlOnly(request, tagDtoObjects)
    }

    private fun fromXmlOnly(
        request: MyBatisPreparationRequest,
        tagDtoObjects: Boolean,
    ): Result {
        val requirement = request.parameterContract.requirements.singleOrNull()
        if (requirement == null) {
            if (request.parameterContract.requirements.isNotEmpty()) return invalid()
            return Result.Success(Ready(null, MyBatisParameterType.None, emptyMap(), null))
        }
        if (
            requirement.id.value != XML_PARAMETER_OBJECT_ID ||
            requirement.expectedType.shape != InputShape.OBJECT ||
            request.parameterContract.aliases.isNotEmpty()
        ) {
            return invalid()
        }

        val value = request.inputEnvironment.value(requirement.id)?.value ?: InputValue.ObjectValue(emptyMap())
        val converted = MyBatisValueConversion.invocationRuntimeValue(
            value,
            requirement.expectedType,
            tagDtoObjects = tagDtoObjects,
        )
        return when (converted) {
            is MyBatisValueConversion.RuntimeValueResult.Ready -> {
                val parameterObject = converted.value
                val isValidRoot = parameterObject is Map<*, *> ||
                    (parameterObject is Map.Entry<*, *> &&
                        parameterObject.key in setOf(
                            MyBatisValueConversion.SANDBOX_AMBIGUOUS_DTO_ENVELOPE_MARKER,
                            MyBatisValueConversion.SANDBOX_UNTYPED_DTO_ENVELOPE_MARKER,
                        ) &&
                        parameterObject.value is Map<*, *>)
                if (!isValidRoot) {
                    failed(VALUE_UNSUPPORTED)
                } else {
                    Result.Success(
                        Ready(
                            parameterObject = parameterObject,
                            parameterType = MyBatisParameterType.Single(Map::class.java),
                            aliasToRequirementId = emptyMap(),
                            directRequirementId = requirement.id,
                        ),
                    )
                }
            }
            is MyBatisValueConversion.RuntimeValueResult.Failed -> Result.Failed(converted.failure)
        }
    }

    private fun fromMapperMethod(
        request: MyBatisPreparationRequest,
        declaredParameters: List<JavaMethodParameterMetadata>,
        tagDtoObjects: Boolean,
    ): Result {
        val parameters = declaredParameters.filterNot(::isSpecialParameter)
        val requirementsByIndex = indexRequirementsByMethodParameter(request) ?: return invalid()
        if (requirementsByIndex.size != parameters.size) return invalid()

        val values = when (
            val converted = convertParametersByIndex(request, parameters, requirementsByIndex, tagDtoObjects)
        ) {
            is ConvertedParameters.Ready -> converted.values
            is ConvertedParameters.Failed -> return converted.failure
        }
        val resolvedParameterType = MyBatisValueConversion.resolveParameterType(parameters.map { it.typeIdentity })
        val hasExplicitParam = parameters.any { it.myBatisParamAlias != null }
        val result = if (parameters.size == 1 && !hasExplicitParam) {
            val parameter = parameters.single()
            buildSingleUnnamedParameterPayload(
                parameter = parameter,
                requirement = requirementsByIndex.getValue(parameter.index),
                value = values.getValue(parameter.index),
                resolvedParameterType = resolvedParameterType,
            )
        } else {
            buildMultiParameterPayload(parameters, requirementsByIndex, values)
        }
        if (result !is Result.Success) return result
        val beans = linkedMapOf<InputRequirementId, String>()
        val untyped = linkedSetOf<InputRequirementId>()
        for (parameter in parameters) {
            val requirement = requirementsByIndex.getValue(parameter.index)
            if (requirement.expectedType.shape != InputShape.OBJECT) continue
            if (MyBatisValueConversion.isObjectType(parameter.typeIdentity.declarationName)) continue
            beans[requirement.id] = parameter.dtoProperties?.binaryName ?: parameter.typeIdentity.declarationName
            if (parameter.dtoProperties == null) untyped += requirement.id
        }
        return Result.Success(result.payload.copy(dtoBinaryNames = beans, untypedDtoIds = untyped))
    }

    private sealed interface ConvertedParameters {
        data class Ready(val values: Map<Int, Any?>) : ConvertedParameters
        data class Failed(val failure: Result.Failed) : ConvertedParameters
    }

    private fun indexRequirementsByMethodParameter(request: MyBatisPreparationRequest): Map<Int, InputRequirement>? {
        val indexed = linkedMapOf<Int, InputRequirement>()
        for (requirement in request.parameterContract.requirements) {
            val paramIndex = requirement.provenance.evidence
                .filterIsInstance<com.algorist.zMyBatis.core.input.InputEvidence.MapperMethodParameter>()
                .map { it.index }
                .distinct()
                .singleOrNull()
                ?: return null
            indexed[paramIndex] = requirement
        }
        return indexed
    }

    private fun convertParametersByIndex(
        request: MyBatisPreparationRequest,
        parameters: List<JavaMethodParameterMetadata>,
        requirementsByIndex: Map<Int, InputRequirement>,
        tagDtoObjects: Boolean,
    ): ConvertedParameters {
        val values = linkedMapOf<Int, Any?>()
        for (parameter in parameters) {
            val index = parameter.index
            val requirement = requirementsByIndex[index] ?: return ConvertedParameters.Failed(invalid())
            val provided = request.inputEnvironment.value(requirement.id)
                ?: return ConvertedParameters.Failed(failed(VALUE_MISSING))
            val properties = parameter.dtoProperties
            val value = provided.value
            val converted = if (properties != null && value is InputValue.ObjectValue) {
                MyBatisValueConversion.dtoRuntimeValue(value, properties, requirement)
            } else {
                MyBatisValueConversion.invocationRuntimeValue(value, requirement.expectedType, tagDtoObjects)
            }
            when (converted) {
                is MyBatisValueConversion.RuntimeValueResult.Ready -> values[index] = converted.value
                is MyBatisValueConversion.RuntimeValueResult.Failed ->
                    return ConvertedParameters.Failed(Result.Failed(converted.failure))
            }
        }
        return ConvertedParameters.Ready(values)
    }

    private fun buildSingleUnnamedParameterPayload(
        parameter: JavaMethodParameterMetadata,
        requirement: InputRequirement,
        value: Any?,
        resolvedParameterType: MyBatisParameterType?,
    ): Result {
        // ParamNameResolver wraps collection instances, never a null argument.
        val wrapper = value?.let { singleCollectionWrapper(parameter, it) }
        if (wrapper == null) {
            val singleType = resolvedParameterType
                ?: if (parameter.enumMetadata != null) {
                    MyBatisParameterType.Single(String::class.java)
                } else {
                    MyBatisParameterType.Single(Map::class.java)
                }
            return Result.Success(
                Ready(
                    parameterObject = value,
                    parameterType = singleType,
                    aliasToRequirementId = emptyMap(),
                    directRequirementId = requirement.id,
                ),
            )
        }
        parameter.sourceName?.let { wrapper.putIfAbsent(it, value) }
        return Result.Success(
            Ready(
                parameterObject = wrapper,
                parameterType = resolvedParameterType ?: MyBatisParameterType.Single(Map::class.java),
                aliasToRequirementId = wrapper.keys.associateWith { requirement.id },
                directRequirementId = null,
            ),
        )
    }

    private fun singleCollectionWrapper(
        parameter: JavaMethodParameterMetadata,
        value: Any,
    ): LinkedHashMap<String, Any?>? {
        val rawType = parameter.typeIdentity.value.substringBefore('<').trim()
        return when {
            parameter.typeIdentity.declarationName.endsWith("[]") -> linkedMapOf("array" to value)
            rawType == "java.util.List" -> linkedMapOf("collection" to value, "list" to value)
            rawType == "java.util.Collection" -> linkedMapOf("collection" to value)
            else -> null
        }
    }

    private fun buildMultiParameterPayload(
        parameters: List<JavaMethodParameterMetadata>,
        requirementsByIndex: Map<Int, InputRequirement>,
        values: Map<Int, Any?>,
    ): Result {
        val primaryNames = parameters.associateWith { parameter ->
            parameter.myBatisParamAlias ?: parameter.sourceName ?: parameter.index.toString()
        }
        val reservedPrimary = primaryNames.values.toSet()
        val parameterMap = linkedMapOf<String, Any?>()
        val aliases = linkedMapOf<String, InputRequirementId>()
        parameters.forEachIndexed { ordinal, parameter ->
            val requirement = requirementsByIndex.getValue(parameter.index)
            val value = values.getValue(parameter.index)
            val primary = primaryNames.getValue(parameter)
            parameterMap[primary] = value
            aliases[primary] = requirement.id

            val generic = "param${ordinal + 1}"
            if (generic !in reservedPrimary) {
                parameterMap[generic] = value
                aliases[generic] = requirement.id
            }
        }
        return Result.Success(
            Ready(
                parameterObject = parameterMap,
                parameterType = MyBatisParameterType.Multi,
                aliasToRequirementId = aliases,
                directRequirementId = null,
            ),
        )
    }

    private fun isSpecialParameter(parameter: JavaMethodParameterMetadata): Boolean =
        parameter.typeIdentity.value.substringBefore('<').trim() in setOf(ROW_BOUNDS, RESULT_HANDLER)

    private fun invalid(): Result.Failed = failed(CONTRACT_INVALID)

    private fun failed(code: String): Result.Failed = Result.Failed(
        PreparationFailure(
            PreparationFailureKind.INPUT_ENVIRONMENT_MISMATCH,
            code,
        ),
    )
}
