package cash.z.ecc.android.sdk.internal.model

import cash.z.ecc.android.sdk.internal.fixture.JniAccountBalanceFixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class JniAccountBalanceTest {
    @Test
    fun all_of_the_unshielded_balance_can_be_spendable() {
        val balance = JniAccountBalanceFixture.new(unshieldedBalance = 42L, unshieldedSpendable = 42L)

        assertEquals(42L, balance.unshieldedSpendable)
    }

    @Test
    fun more_spendable_than_the_unshielded_balance_is_refused() {
        assertFailsWith<IllegalArgumentException> {
            JniAccountBalanceFixture.new(unshieldedBalance = 30L, unshieldedSpendable = 42L)
        }
    }

    @Test
    fun a_negative_unshielded_spendable_value_is_refused() {
        assertFailsWith<IllegalArgumentException> {
            JniAccountBalanceFixture.new(unshieldedBalance = 30L, unshieldedSpendable = -1L)
        }
    }
}
