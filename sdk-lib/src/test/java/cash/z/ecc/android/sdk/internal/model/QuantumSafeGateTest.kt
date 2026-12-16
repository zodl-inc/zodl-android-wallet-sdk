package cash.z.ecc.android.sdk.internal.model

import kotlin.test.Test
import kotlin.test.assertTrue

class QuantumSafeGateTest {
    @Test
    fun the_move_is_buildable_now_that_librustzcash_ships_it() {
        assertTrue(QuantumSafeGate.IS_MOVE_BUILDABLE)
    }
}
