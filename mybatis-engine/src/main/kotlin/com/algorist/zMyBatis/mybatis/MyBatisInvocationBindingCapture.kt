package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.input.ForeachLocalRole
import com.algorist.zMyBatis.core.input.InputAlias
import com.algorist.zMyBatis.core.input.InputEvidence
import com.algorist.zMyBatis.core.input.InputProvenance
import com.algorist.zMyBatis.core.input.InputRequirement
import com.algorist.zMyBatis.core.input.InternalBinding
import com.algorist.zMyBatis.core.input.InternalBindingKind
import com.algorist.zMyBatis.core.input.ParameterContract
import com.algorist.zMyBatis.core.input.SourceEvidence
import com.algorist.zMyBatis.core.preparation.MyBatisPreparationRequest
import com.algorist.zMyBatis.core.preparation.PreparationFailure
import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import com.algorist.zMyBatis.core.preparation.PreparedBinding
import com.algorist.zMyBatis.core.preparation.PreparedBindingMetadata
import com.algorist.zMyBatis.core.preparation.PreparedBindingOrigin
import org.apache.ibatis.reflection.property.PropertyTokenizer
import java.math.BigInteger

/**
 * Captures stock MyBatis parameter mappings without syntax-specific foreach/bind admission.
 */
internal object MyBatisInvocationBindingCapture {
    private const val PROPERTY_MISSING = "mybatis-parameter-mapping-property-missing"
    private const val ALIAS_UNRESOLVED = "mybatis-parameter-mapping-unresolved"
    private const val PARAMETER_MODE_UNSUPPORTED = "mybatis-parameter-mode-unsupported"
    private const val TYPE_HANDLER_UNSUPPORTED = "mybatis-custom-type-handler-unsupported"
    private const val VALUE_UNSUPPORTED = "mybatis-binding-value-unsupported"
    private const val INVARIANT_FAILURE = "mybatis-preparation-invariant-failure"

    sealed interface Result {
        data class Ready(val bindings: List<PreparedBinding>) : Result
        data class Failed(val failure: PreparationFailure) : Result
    }

    fun capture(
        snapshots: List<MyBatisParameterMappingSnapshot>,
        request: MyBatisPreparationRequest,
        payload: MyBatisInvocationParameterObjectFactory.Ready,
    ): Result {
        val rootStatement = request.source.sourceGraph.rootStatement
        val revision = request.sourceRevisions[rootStatement.id.sourceFileId]
            ?: return invariant()
        val rootSource = SourceEvidence(
            rootStatement.id.sourceFileId,
            revision,
            rootStatement.sourceRange,
        )
        val context = CaptureContext(request.parameterContract, payload, rootSource)
        val bindings = ArrayList<PreparedBinding>(snapshots.size)
        for ((index, mapping) in snapshots.withIndex()) {
            bindings += context.captureBinding(index, mapping) { return it }
        }
        return Result.Ready(bindings)
    }

    private data class BindingSource(
        val origin: PreparedBindingOrigin,
        val caller: InputRequirement?,
        val alias: InputAlias?,
    )

    private class CaptureContext(
        private val contract: ParameterContract,
        private val payload: MyBatisInvocationParameterObjectFactory.Ready,
        private val rootSource: SourceEvidence,
    ) {
        inline fun captureBinding(
            index: Int,
            mapping: MyBatisParameterMappingSnapshot,
            onFailure: (Result.Failed) -> Nothing,
        ): PreparedBinding {
            val property = mapping.property?.takeIf(String::isNotBlank)
                ?: onFailure(failed(PreparationFailureKind.PARAMETER_MAPPING_MISMATCH, PROPERTY_MISSING))
            if (mapping.parameterMode != "IN") {
                onFailure(failed(PreparationFailureKind.UNSUPPORTED_SEMANTIC, PARAMETER_MODE_UNSUPPORTED, property))
            }
            val runtimeValue = when (val value = mapping.runtimeValue) {
                is MyBatisRuntimeValueSnapshot.Ready -> value.value
                is MyBatisRuntimeValueSnapshot.Failed -> onFailure(runtimeFailure(value, property))
            }
            val source = resolveSource(mapping, property, onFailure)
            if (!hasDtoBindingType(source.caller, runtimeValue, mapping)) {
                onFailure(failed(PreparationFailureKind.UNSUPPORTED_SEMANTIC, "mybatis-dto-property-type-unproven"))
            }
            val handler = validatedHandler(mapping, runtimeValue, property, onFailure)
            val value = MyBatisValueConversion.toCoreValue(runtimeValue, source.caller, property, source.alias)
                ?: onFailure(unsupportedValue(property, runtimeValue))
            return PreparedBinding(
                index = index,
                property = property,
                value = value,
                origin = source.origin,
                metadata = PreparedBindingMetadata(
                    declaredJavaTypeIdentity = source.caller?.expectedType?.javaTypeIdentity,
                    mappingJavaTypeIdentity = mapping.mappingJavaTypeIdentity,
                    jdbcTypeIdentity = mapping.jdbcTypeIdentity,
                    effectiveJdbcTypeIdentity = mapping.effectiveJdbcTypeIdentity,
                    typeHandlerIdentity = handler,
                    parameterMode = mapping.parameterMode,
                    numericScale = mapping.numericScale,
                ),
            )
        }

        private fun hasDtoBindingType(
            caller: InputRequirement?,
            value: Any?,
            mapping: MyBatisParameterMappingSnapshot,
        ): Boolean {
            if (caller != null) {
                return caller.id !in payload.dtoIds || (caller.id !in payload.untypedDtoIds && value != null)
            }
            // A generated binding has no unique caller. A captured constant cannot read
            // a DTO property, even when another slot with the same name does.
            if (value == null && mapping.constantNullBinding) return true
            return payload.untypedDtoIds.isEmpty() && (payload.dtoIds.isEmpty() || value != null)
        }

        private inline fun resolveSource(
            mapping: MyBatisParameterMappingSnapshot,
            property: String,
            onFailure: (Result.Failed) -> Nothing,
        ): BindingSource {
            val token = PropertyTokenizer(property)
            val root = token.name
            // A leading index such as [id] reads the direct parameter without an alias.
            val generated = mapping.additionalParameter || mapping.foreachLocal != null || mapping.constantNullBinding
            val directIndex = root.isEmpty() && !token.index.isNullOrEmpty() && !generated
            if (root.isBlank() && !directIndex) onFailure(unresolved(property))
            val aliasId = payload.aliasToRequirementId[root]
            val alias = aliasId?.let { id ->
                contract.aliases.singleOrNull { it.name == root && it.requirementId == id }
            }
            // MyBatis 3.6 captures ordinary caller values too. Only additional parameters
            // and foreach locals provide evidence of a generated binding.
            if (generated) {
                val origin = additionalOrigin(mapping.foreachLocal, root, property, rootSource)
                    ?: onFailure(invariant(property))
                return BindingSource(origin, null, alias)
            }
            val id = aliasId ?: payload.directRequirementId ?: onFailure(unresolved(property))
            val caller = contract.requirement(id) ?: onFailure(invariant(property))
            return BindingSource(PreparedBindingOrigin.CallerInput(caller.id, caller.provenance), caller, alias)
        }
    }

    private inline fun validatedHandler(
        mapping: MyBatisParameterMappingSnapshot,
        value: Any?,
        property: String,
        onFailure: (Result.Failed) -> Nothing,
    ): String {
        val handler = mapping.typeHandlerIdentity
        if (handler == null || !handler.startsWith("org.apache.ibatis.type.")) {
            onFailure(failed(PreparationFailureKind.UNSUPPORTED_TYPE_HANDLER, TYPE_HANDLER_UNSUPPORTED, property, handler))
        }
        // Check the stock BIGINT bridge before core conversion erases the original runtime type.
        if (
            value != null && value !is BigInteger && mapping.jdbcTypeIdentity == "BIGINT" &&
            mapping.mappingJavaTypeIdentity == "java.math.BigInteger" &&
            handler == "org.apache.ibatis.type.BigIntegerTypeHandler"
        ) {
            onFailure(unsupportedValue(property, value))
        }
        return handler
    }

    private fun unresolved(property: String): Result.Failed =
        failed(PreparationFailureKind.BINDING_RESOLUTION, ALIAS_UNRESOLVED, property)

    private fun unsupportedValue(property: String, value: Any?): Result.Failed =
        failed(PreparationFailureKind.UNSUPPORTED_BINDING_VALUE, VALUE_UNSUPPORTED, property, value?.javaClass?.name)

    private fun runtimeFailure(value: MyBatisRuntimeValueSnapshot.Failed, property: String): Result.Failed =
        if (value.bindingFailure) {
            failed(PreparationFailureKind.BINDING_RESOLUTION, ALIAS_UNRESOLVED, property, value.diagnosticType)
        } else {
            failed(PreparationFailureKind.PREPARATION_INVARIANT, INVARIANT_FAILURE, property, value.diagnosticType)
        }

    private fun additionalOrigin(
        local: MyBatisForeachLocalSnapshot?,
        rootProperty: String,
        property: String,
        source: SourceEvidence,
    ): PreparedBindingOrigin.MyBatisAdditional? {
        val binding = if (local == null) {
            InternalBinding(
                name = rootProperty,
                kind = InternalBindingKind.ADDITIONAL_PARAMETER,
                provenance = InputProvenance(listOf(InputEvidence.RuntimeGeneratedBinding(property, source))),
            )
        } else {
            val role = when (local.kind) {
                InternalBindingKind.FOREACH_ITEM -> ForeachLocalRole.ITEM
                InternalBindingKind.FOREACH_INDEX -> ForeachLocalRole.INDEX
                else -> return null
            }
            InternalBinding(
                name = local.sourceLocalName,
                kind = local.kind,
                provenance = InputProvenance(listOf(InputEvidence.ForeachLocal(local.sourceLocalName, role, source))),
            )
        }
        return PreparedBindingOrigin.MyBatisAdditional(binding)
    }

    private fun invariant(property: String? = null): Result.Failed =
        failed(PreparationFailureKind.PREPARATION_INVARIANT, INVARIANT_FAILURE, property)

    private fun failed(
        kind: PreparationFailureKind,
        code: String,
        property: String? = null,
        diagnosticType: String? = null,
    ): Result.Failed = Result.Failed(
        PreparationFailure(
            kind = kind,
            code = code,
            bindingProperty = property,
            diagnosticType = diagnosticType,
        ),
    )
}
