package com.algorist.zMyBatis.e2e.foundation

/** Independently read live datasource UUID and its unique disposable login. */
internal data class ConnectionBinding(val datasourceId: String, val login: String) {
    init { require(datasourceId.isNotBlank() && login.isNotBlank()) }
}

/** Resolve the observed server-side session_user/current_schema, never the requested target. */
internal fun observedExecutionTarget(
    bindings: List<ConnectionBinding>,
    observedLogin: String,
    observedSchema: String,
): TargetIdentity {
    check(bindings.isNotEmpty() && bindings.map { it.datasourceId }.distinct().size == bindings.size) {
        "Missing or duplicate datasource identity"
    }
    check(bindings.map { it.login }.distinct().size == bindings.size) {
        "Ambiguous datasource login discriminator"
    }
    val binding = bindings.singleOrNull { it.login == observedLogin }
        ?: error("Native execution used an unknown login")
    return TargetIdentity(binding.datasourceId, observedSchema)
}
