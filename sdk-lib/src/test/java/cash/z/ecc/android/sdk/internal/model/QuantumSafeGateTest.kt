package cash.z.ecc.android.sdk.internal.model

import kotlin.test.Test
import kotlin.test.assertFalse

class QuantumSafeGateTest {
    @Test
    fun the_move_is_not_buildable_until_librustzcash_ships_it() {
        assertFalse(QuantumSafeGate.IS_MOVE_BUILDABLE)
    }
}
