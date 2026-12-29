package cash.z.ecc.android.sdk.model

import cash.z.ecc.android.sdk.internal.jni.JNI_ACCOUNT_UUID_BYTES_SIZE
import cash.z.ecc.android.sdk.internal.model.JniAccountBalance
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AccountBalanceTest {
    @Test
    fun maps_the_tpq_balance_apart_from_unshielded() {
        val balance = AccountBalance.new(jniBalance(unshielded = 50_000, tpqSpendable = 70_000, tpqPending = 3_000))

        assertEquals(Zatoshi(50_000), balance.unshielded)
        assertEquals(TPQBalance(spendable = Zatoshi(70_000), pending = Zatoshi(3_000)), balance.tpq)
        assertEquals(Zatoshi(73_000), balance.tpq.total)
    }

    @Test
    fun an_account_without_tpq_coins_has_a_zero_tpq_balance() {
        val balance = AccountBalance.new(jniBalance(unshielded = 50_000, tpqSpendable = 0, tpqPending = 0))

        assertEquals(Zatoshi(50_000), balance.unshielded)
        assertEquals(TPQBalance.ZERO, balance.tpq)
    }

    @Test
    fun maps_the_spendable_part_of_the_unshielded_balance() {
        val balance =
            AccountBalance.new(
                jniBalance(unshielded = 50_000, tpqSpendable = 0, tpqPending = 0, unshieldedSpendable = 20_000)
            )

        assertEquals(Zatoshi(50_000), balance.unshielded)
        assertEquals(Zatoshi(20_000), balance.unshieldedSpendable)
    }

    /** `JniAccountBalance` carries no locked value: unknown, not zero. */
    @Test
    fun the_locked_part_of_the_unshielded_balance_is_unknown() {
        val balance = AccountBalance.new(jniBalance(unshielded = 50_000, tpqSpendable = 0, tpqPending = 0))

        assertNull(balance.unshieldedLocked)
    }

    @Test
    fun maps_the_shielded_pools() {
        val balance = AccountBalance.new(jniBalance(unshielded = 0, tpqSpendable = 0, tpqPending = 0))

        assertEquals(WalletBalance(Zatoshi(1), Zatoshi(2), Zatoshi(3), Zatoshi(4)), balance.sapling)
        assertEquals(WalletBalance(Zatoshi(5), Zatoshi(6), Zatoshi(7), Zatoshi(8)), balance.orchard)
        assertEquals(WalletBalance(Zatoshi(9), Zatoshi(10), Zatoshi(11), Zatoshi(12)), balance.ironwood)
    }

    private fun jniBalance(
        unshielded: Long,
        tpqSpendable: Long,
        tpqPending: Long,
        unshieldedSpendable: Long = unshielded
    ) = JniAccountBalance(
        accountUuid = ByteArray(JNI_ACCOUNT_UUID_BYTES_SIZE),
        saplingVerifiedBalance = 1,
        saplingChangePending = 2,
        saplingValuePending = 3,
        saplingLockedBalance = 4,
        orchardVerifiedBalance = 5,
        orchardChangePending = 6,
        orchardValuePending = 7,
        orchardLockedBalance = 8,
        ironwoodVerifiedBalance = 9,
        ironwoodChangePending = 10,
        ironwoodValuePending = 11,
        ironwoodLockedBalance = 12,
        unshieldedBalance = unshielded,
        unshieldedSpendable = unshieldedSpendable,
        tpqSpendable = tpqSpendable,
        tpqPending = tpqPending
    )
}
