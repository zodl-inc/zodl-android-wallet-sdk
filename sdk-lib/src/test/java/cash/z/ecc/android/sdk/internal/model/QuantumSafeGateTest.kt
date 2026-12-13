package cash.z.ecc.android.sdk.internal.model

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class QuantumSafeGateTest {
    private val allHold = QuantumSafeConditions(isSeedAccount = true, isUpgradeActive = true, isNetworkSupported = true)

    @Test
    fun the_move_is_not_buildable_until_librustzcash_ships_it() {
        assertFalse(QuantumSafeGate.IS_MOVE_BUILDABLE)
    }

    @Test
    fun the_conditions_hold_only_when_every_condition_holds() {
        assertTrue(allHold.allHold)
        assertFalse(allHold.copy(isSeedAccount = false).allHold)
        assertFalse(allHold.copy(isUpgradeActive = false).allHold)
        assertFalse(allHold.copy(isNetworkSupported = false).allHold)
    }
}
