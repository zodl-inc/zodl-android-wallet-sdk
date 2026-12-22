package cash.z.ecc.android.sdk.internal.transaction

import cash.z.ecc.android.sdk.internal.storage.preference.api.PreferenceProvider
import cash.z.ecc.android.sdk.internal.storage.preference.model.entry.PreferenceKey
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.TransactionId
import cash.z.ecc.android.sdk.model.TransactionOverview
import cash.z.ecc.android.sdk.model.TransactionState
import cash.z.ecc.android.sdk.model.Zatoshi
import cash.z.ecc.android.sdk.model.Zip318Kind
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PendingMigrationTest {
    private val preferences = FakePreferenceProvider()

    @Test
    fun a_marked_unmined_unexpired_transaction_is_pending() =
        runBlocking {
            marks().markTransactions(listOf(TXID))

            assertTrue(pending(transaction()))
        }

    @Test
    fun a_mined_or_expired_migration_is_not_pending() =
        runBlocking {
            marks().markTransactions(listOf(TXID))

            assertFalse(pending(transaction(minedHeight = BlockHeight.new(1_000_000))))
            assertFalse(pending(transaction(state = TransactionState.Expired)))
        }

    @Test
    fun an_unmarked_pending_transaction_never_counts() =
        runBlocking {
            marks().markTransactions(listOf(OTHER_TXID))

            assertFalse(pending(transaction()))
            assertFalse(pending())
        }

    @Test
    fun another_accounts_migration_does_not_count() =
        runBlocking {
            marks().markTransactions(listOf(TXID))

            // Each account's flow is fed that account's transactions only.
            assertTrue(pending(transaction(TXID)))
            assertFalse(pending(transaction(OTHER_TXID)))
        }

    @Test
    fun a_mark_survives_a_new_store_over_the_same_preferences() =
        runBlocking {
            marks().markTransactions(listOf(TXID))

            assertTrue(pendingMigrationFlow(flowOf(listOf(transaction())), marks()).first())
            assertFalse(pendingMigrationFlow(flowOf(listOf(transaction())), marks("0_main")).first())
        }

    @Test
    fun a_mark_recorded_after_the_transaction_appears_is_noticed() =
        runBlocking {
            val results = mutableListOf<Boolean>()
            val collection =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    pendingMigrationFlow(MutableStateFlow(listOf(transaction())), marks()).take(2).toList(results)
                }
            while (results.isEmpty()) yield()

            marks().markTransactions(listOf(TXID))

            withTimeout(TIMEOUT_MILLIS) { collection.join() }
            assertEquals(listOf(false, true), results)
        }

    @Test
    fun unreadable_marks_fail_instead_of_answering_false() =
        runBlocking<Unit> {
            preferences.isReadFailing = true
            assertFailsWith<IOException> { pending(transaction()) }

            preferences.isReadFailing = false
            preferences.override = "garbage"
            assertFailsWith<IllegalStateException> { pending(transaction()) }
        }

    private suspend fun pending(vararg transactions: TransactionOverview) =
        pendingMigrationFlow(flowOf(transactions.toList()), marks()).first()

    private fun marks(namespace: String = "1_main") = MigrationTransactionMarks(preferences, namespace)

    private fun transaction(
        txId: FirstClassByteArray = TXID,
        minedHeight: BlockHeight? = null,
        state: TransactionState = TransactionState.Pending
    ) = TransactionOverview(
        txId = TransactionId(txId),
        minedHeight = minedHeight,
        expiryHeight = null,
        index = 0,
        raw = null,
        isSentTransaction = true,
        netValue = Zatoshi(0),
        totalSpent = Zatoshi(0),
        totalReceived = Zatoshi(0),
        feePaid = null,
        isChange = false,
        receivedNoteCount = 0,
        sentNoteCount = 0,
        memoCount = 0,
        blockTimeEpochSeconds = null,
        transactionState = state,
        isShielding = false,
        spentNoteCount = 0,
        poolCrossingValue = null,
        isTrusted = false,
        zip318Kind = Zip318Kind.NOT_CLASSIFIED
    )

    private class FakePreferenceProvider : PreferenceProvider {
        private val values = MutableStateFlow(emptyMap<String, String?>())
        var isReadFailing = false
        var override: String? = null

        override suspend fun hasKey(key: PreferenceKey) = values.value.containsKey(key.key)

        override suspend fun putString(
            key: PreferenceKey,
            value: String?
        ) {
            values.value += key.key to value
        }

        override suspend fun getString(key: PreferenceKey): String? {
            if (isReadFailing) throw IOException("unreadable")
            return override ?: values.value[key.key]
        }

        override fun observe(key: PreferenceKey): Flow<Unit> = values.map { }

        override suspend fun clearPreferences(): Boolean {
            values.value = emptyMap()
            return true
        }
    }

    private companion object {
        const val TIMEOUT_MILLIS = 5_000L
        val TXID = FirstClassByteArray(ByteArray(32) { 1 })
        val OTHER_TXID = FirstClassByteArray(ByteArray(32) { 2 })
    }
}
