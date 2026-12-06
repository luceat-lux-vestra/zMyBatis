package com.algorist.zMyBatis.e2e.foundation

import org.junit.Test

class ConnectionTargetTest {
    private val selected = ConnectionBinding("selected-id", "selected_login")
    private val decoy = ConnectionBinding("decoy-id", "decoy_login")
    private val bindings = listOf(selected, decoy)

    @Test fun observedLoginAndSchemaResolveActualTarget() {
        check(observedExecutionTarget(bindings, "selected_login", "custom") == TargetIdentity("selected-id", "custom"))
        check(observedExecutionTarget(bindings, "decoy_login", "custom") == TargetIdentity("decoy-id", "custom"))
        check(observedExecutionTarget(bindings, "selected_login", "public") == TargetIdentity("selected-id", "public"))
    }

    @Test fun rejectsUnknownAndAmbiguousIdentity() {
        check(runCatching { observedExecutionTarget(bindings, "unknown", "custom") }.isFailure)
        check(runCatching { observedExecutionTarget(bindings + ConnectionBinding("other-id", "selected_login"), "selected_login", "custom") }.isFailure)
        check(runCatching { observedExecutionTarget(bindings + ConnectionBinding("selected-id", "other_login"), "selected_login", "custom") }.isFailure)
        check(runCatching { observedExecutionTarget(emptyList(), "selected_login", "custom") }.isFailure)
        check(runCatching { observedExecutionTarget(bindings, "selected_login", "") }.isFailure)
    }

    @Test fun resultOracleRejectsActualWrongDatasourceOrSchemaEvenWithMatchingRows() {
        val expectedTarget = TargetIdentity("selected-id", "custom")
        val matrix = listOf(listOf("731", "selected_login", "custom"))
        val actual = observedExecutionTarget(bindings, "selected_login", "custom")
        verifyFreshResult(expectedTarget, actual, matrix, emptyList(), listOf(matrix), 0, 1)
        for ((login, schema) in listOf("decoy_login" to "custom", "selected_login" to "public")) {
            val wrong = observedExecutionTarget(bindings, login, schema)
            check(runCatching {
                verifyFreshResult(expectedTarget, wrong, matrix, emptyList(), listOf(matrix), 0, 1)
            }.isFailure)
        }
    }
}
