package cash.z.ecc.android.sdk.internal.model

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class QuantumSafeGateTest {
    private val allHold = QuantumSafeConditions(isSeedAccount = true, isUpgradeActive = true, isNetworkSupported = true)

    @Test
    fun the_move_is_not_buildable_until_librustzcash_ships_it() {
        assertFalse(QuantumSafeGate.IS_MOVE_BUILDABLE)
        assertFalse(QuantumSafeGate.isAvailable(allHold), "the switch keeps the move unavailable")
    }

    @Test
    fun a_buildable_move_is_available_only_when_every_condition_holds() {
        assertTrue(QuantumSafeGate.isAvailable(allHold, isMoveBuildable = true))
        assertFalse(QuantumSafeGate.isAvailable(allHold.copy(isSeedAccount = false), isMoveBuildable = true))
        assertFalse(QuantumSafeGate.isAvailable(allHold.copy(isUpgradeActive = false), isMoveBuildable = true))
        assertFalse(QuantumSafeGate.isAvailable(allHold.copy(isNetworkSupported = false), isMoveBuildable = true))
    }

    @Test
    fun missing_conditions_are_not_available() {
        assertFalse(QuantumSafeGate.isAvailable(null, isMoveBuildable = true))
    }

    @Test
    fun the_conditions_are_read_from_the_backend_as_they_are() {
        val conditions =
            QuantumSafeConditions.new(
                JniQuantumSafeConditions(isSeedAccount = true, isUpgradeActive = false, isNetworkSupported = true)
            )

        assertTrue(conditions.isSeedAccount)
        assertFalse(conditions.isUpgradeActive)
        assertTrue(conditions.isNetworkSupported)
        assertFalse(conditions.allHold)
    }
}
