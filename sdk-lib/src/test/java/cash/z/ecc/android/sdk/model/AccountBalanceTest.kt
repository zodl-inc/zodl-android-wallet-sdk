package cash.z.ecc.android.sdk.model

import cash.z.ecc.android.sdk.internal.jni.JNI_ACCOUNT_UUID_BYTES_SIZE
import cash.z.ecc.android.sdk.internal.model.JniAccountBalance
import org.junit.Test
import kotlin.test.assertEquals

class AccountBalanceTest {
    @Test
    fun maps_the_pq_transparent_balance_apart_from_unshielded() {
        val balance = AccountBalance.new(jniBalance(unshielded = 50_000, pqSpendable = 70_000, pqPending = 3_000))

        assertEquals(Zatoshi(50_000), balance.unshielded)
        assertEquals(PqTransparentBalance(spendable = Zatoshi(70_000), pending = Zatoshi(3_000)), balance.pqTransparent)
        assertEquals(Zatoshi(73_000), balance.pqTransparent.total)
    }

    @Test
    fun an_account_without_pq_coins_has_a_zero_pq_transparent_balance() {
        val balance = AccountBalance.new(jniBalance(unshielded = 50_000, pqSpendable = 0, pqPending = 0))

        assertEquals(Zatoshi(50_000), balance.unshielded)
        assertEquals(PqTransparentBalance.ZERO, balance.pqTransparent)
    }

    @Test
    fun maps_the_spendable_part_of_the_unshielded_balance() {
        val balance =
            AccountBalance.new(
                jniBalance(unshielded = 50_000, pqSpendable = 0, pqPending = 0, unshieldedSpendable = 20_000)
            )

        assertEquals(Zatoshi(50_000), balance.unshielded)
        assertEquals(Zatoshi(20_000), balance.unshieldedSpendable)
    }

    @Test
    fun maps_the_shielded_pools() {
        val balance = AccountBalance.new(jniBalance(unshielded = 0, pqSpendable = 0, pqPending = 0))

        assertEquals(WalletBalance(Zatoshi(1), Zatoshi(2), Zatoshi(3), Zatoshi(4)), balance.sapling)
        assertEquals(WalletBalance(Zatoshi(5), Zatoshi(6), Zatoshi(7), Zatoshi(8)), balance.orchard)
        assertEquals(WalletBalance(Zatoshi(9), Zatoshi(10), Zatoshi(11), Zatoshi(12)), balance.ironwood)
    }

    private fun jniBalance(
        unshielded: Long,
        pqSpendable: Long,
        pqPending: Long,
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
        pqTransparentSpendable = pqSpendable,
        pqTransparentPending = pqPending
    )
}
