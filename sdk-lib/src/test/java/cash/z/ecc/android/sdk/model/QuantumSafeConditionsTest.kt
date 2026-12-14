package cash.z.ecc.android.sdk.model

import cash.z.ecc.android.sdk.internal.model.JniQuantumSafeConditions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class QuantumSafeConditionsTest {
    @Test
    fun each_condition_is_mapped_from_its_own_jni_field() {
        listOf(
            QuantumSafeConditions(isSeedAccount = true, isUpgradeActive = false, isNetworkSupported = false),
            QuantumSafeConditions(isSeedAccount = false, isUpgradeActive = true, isNetworkSupported = false),
            QuantumSafeConditions(isSeedAccount = false, isUpgradeActive = false, isNetworkSupported = true)
        ).forEach { expected ->
            val jni =
                JniQuantumSafeConditions(
                    isSeedAccount = expected.isSeedAccount,
                    isUpgradeActive = expected.isUpgradeActive,
                    isNetworkSupported = expected.isNetworkSupported
                )

            assertEquals(expected, QuantumSafeConditions.new(jni))
        }
    }

    @Test
    fun all_hold_only_when_every_condition_holds() {
        val allHold = QuantumSafeConditions(isSeedAccount = true, isUpgradeActive = true, isNetworkSupported = true)

        assertTrue(allHold.allHold)
        assertFalse(allHold.copy(isSeedAccount = false).allHold)
        assertFalse(allHold.copy(isUpgradeActive = false).allHold)
        assertFalse(allHold.copy(isNetworkSupported = false).allHold)
    }
}
