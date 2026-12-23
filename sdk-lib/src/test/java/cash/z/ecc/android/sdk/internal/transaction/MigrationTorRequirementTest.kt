package cash.z.ecc.android.sdk.internal.transaction

import cash.z.ecc.android.sdk.internal.storage.preference.api.PreferenceProvider
import cash.z.ecc.android.sdk.internal.storage.preference.keys.EncryptedPreferenceKeys
import cash.z.ecc.android.sdk.internal.storage.preference.model.entry.PreferenceKey
import cash.z.ecc.android.sdk.model.CreatedTransaction
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.Pczt
import cash.z.ecc.android.sdk.model.Proposal
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MigrationTorRequirementTest {
    private val preferences = FakePreferenceProvider()

    @Test
    fun a_requirement_survives_reload_and_is_never_downgraded() =
        runBlocking {
            marks().markProposal(proposal(), requireTor = true)
            marks().markTransactionsOf(proposal(), listOf(TXID))
            marks().markProposal(proposal())
            marks().markProposal(proposal(), requireTor = false)
            marks().markTransactions(listOf(TXID))

            assertTrue(marks().proposalRequiresTor(proposal()))
            assertTrue(marks().requiresTor(TXID))
            assertTrue(marks().isMigrationTransaction(TXID))
            assertFalse(marks("0_main").requiresTor(TXID))
        }

    @Test
    fun a_migration_without_the_requirement_has_none() =
        runBlocking {
            marks().markProposal(proposal())
            marks().markTransactionsOf(proposal(), listOf(TXID))

            assertTrue(marks().isMigrationTransaction(TXID))
            assertFalse(marks().requiresTor(TXID))
            assertFalse(marks().proposalRequiresTor(proposal()))
        }

    @Test
    fun a_pczt_carries_the_requirement_to_its_transaction_id() =
        runBlocking {
            marks().markProposal(proposal(), requireTor = true)
            marks().markPcztOf(proposal(), Pczt(byteArrayOf(1)))

            assertTrue(marks().requiresTor(TXID))
        }

    @Test
    fun creating_from_a_proposal_persists_the_requirement() =
        runBlocking {
            marks().markProposal(proposal(), requireTor = true)

            PendingSubmitPlanStore(preferences, NAMESPACE)
                .createAndMarkAwaitingSubmitPlan(migrationProposal = proposal()) { listOf(transaction()) }

            assertTrue(PendingSubmitPlanStore(preferences, NAMESPACE).migrationMarks.requiresTor(TXID))
        }

    @Test
    fun pruning_the_plan_and_erasing_the_namespace_remove_the_requirement() =
        runBlocking {
            val store = PendingSubmitPlanStore(preferences, NAMESPACE)
            marks().markProposal(proposal(), requireTor = true)
            store.createAndMarkAwaitingSubmitPlan(migrationProposal = proposal()) { listOf(transaction()) }
            marks("0_main").markProposal(proposal(), requireTor = true)

            store.loadTransactionsAndRetainSubmitPlans({ emptyList<FirstClassByteArray>() }, { it })
            assertFalse(marks().requiresTor(TXID))
            assertTrue(marks().proposalRequiresTor(proposal()))

            PendingSubmitPlanStore.eraseNamespace(preferences, NAMESPACE)
            assertFalse(marks().proposalRequiresTor(proposal()))
            assertTrue(marks("0_main").proposalRequiresTor(proposal()))
        }

    @Test
    fun only_stale_requirements_without_a_plan_are_pruned() =
        runBlocking {
            var now = 1_000_000L
            val marks = MigrationTransactionMarks(preferences, NAMESPACE, { TXID.byteArray }, { now })
            marks.markProposal(proposal(), requireTor = true)
            marks.markTransactionsOf(proposal(), listOf(TXID))
            now += MigrationTransactionMarks.MAX_MARK_AGE_SECONDS + 1

            marks.pruneStale(setOf(marks.transactionKey(TXID)))
            assertTrue(marks.requiresTor(TXID))
            assertFalse(marks.proposalRequiresTor(proposal()))

            marks.pruneStale(emptySet())
            assertFalse(marks.requiresTor(TXID))
        }

    @Test
    fun a_failed_write_is_thrown_and_the_requirement_still_applies() =
        runBlocking {
            // Its own namespaces: unconfirmed requirements are held for the whole process.
            preferences.failure = Failure.THROW
            assertFailsWith<IOException> { marks("1_throwing").markProposal(proposal(), requireTor = true) }
            assertTrue(marks("1_throwing").proposalRequiresTor(proposal()))

            preferences.failure = Failure.DROP
            assertFailsWith<IllegalStateException> {
                marks("1_dropping").markProposal(proposal(), requireTor = true)
            }
            assertTrue(marks("1_dropping").proposalRequiresTor(proposal()))

            // The retry succeeds and persists it.
            preferences.failure = null
            marks("1_dropping").markProposal(proposal(), requireTor = true)
            assertTrue(marks("1_dropping").proposalRequiresTor(proposal()))
        }

    @Test
    fun unreadable_requirements_fail_closed_and_are_not_overwritten() =
        runBlocking {
            val key = EncryptedPreferenceKeys.PENDING_SUBMIT_TOR_PROPOSALS.key
            val unreadable = "version=2\nsomething=1"
            preferences.putString(key, unreadable)
            var created = false

            assertFailsWith<IllegalStateException> { marks().proposalRequiresTor(proposal()) }
            assertFailsWith<IllegalStateException> {
                PendingSubmitPlanStore(preferences, NAMESPACE)
                    .createAndMarkAwaitingSubmitPlan(migrationProposal = proposal()) {
                        created = true
                        emptyList()
                    }
            }
            marks().pruneStale(emptySet())

            assertFalse(created)
            assertEquals(unreadable, preferences.getString(key))
        }

    @Test
    fun a_crash_between_creation_and_marking_requires_tor_after_restart() =
        runBlocking {
            marks("1_crash").markProposal(proposal(), requireTor = true)
            // The transaction is stored, then creation dies before its id is marked or planned.
            assertFailsWith<IOException> {
                PendingSubmitPlanStore(preferences, "1_crash")
                    .createAndMarkAwaitingSubmitPlan(migrationProposal = proposal()) { throw IOException("crash") }
            }

            val restarted = PendingSubmitPlanStore(preferences, "1_crash")
            assertFalse(restarted.migrationMarks.requiresTor(TXID))
            restarted.loadTransactionsAndRetainSubmitPlans({ listOf(TXID) }, { it })

            assertTrue(marks("1_crash").requiresTor(TXID))
            assertFalse(marks("1_crash").isMigrationTransaction(TXID))
        }

    @Test
    fun a_clean_creation_and_a_draft_leave_other_transactions_alone() =
        runBlocking {
            val other = FirstClassByteArray(ByteArray(32) { 7 })
            val store = PendingSubmitPlanStore(preferences, "1_clean")
            marks("1_clean").markProposal(proposal(), requireTor = true)

            store.loadTransactionsAndRetainSubmitPlans({ listOf(other) }, { it })
            store.createAndMarkAwaitingSubmitPlan(migrationProposal = proposal()) { listOf(transaction()) }
            store.loadTransactionsAndRetainSubmitPlans({ listOf(other) }, { it })

            assertFalse(store.migrationMarks.hasUnresolvedCreation())
            assertFalse(store.migrationMarks.requiresTor(other))
        }

    @Test
    fun a_failed_intent_write_prevents_creation() =
        runBlocking {
            marks("1_intent").markProposal(proposal(), requireTor = true)
            var created = false

            listOf(Failure.THROW, Failure.DROP).forEach { failure ->
                preferences.failure = failure
                assertFailsWith<Exception> {
                    marks("1_intent").guardingCreation(proposal()) { created = true }
                }
            }

            assertFalse(created)
        }

    @Test
    fun a_running_creation_is_not_unresolved_and_an_abandoned_intent_expires() =
        runBlocking {
            var now = 1_000_000L
            val marks = MigrationTransactionMarks(preferences, "1_expiry", { TXID.byteArray }, { now })
            marks.markProposal(proposal(), requireTor = true)
            assertFailsWith<IOException> {
                marks.guardingCreation(proposal()) {
                    assertFalse(marks.hasUnresolvedCreation())
                    throw IOException("failed")
                }
            }
            assertTrue(marks.hasUnresolvedCreation())
            assertFalse(marks("0_expiry").hasUnresolvedCreation())

            now += MigrationTransactionMarks.MAX_CREATION_AGE_SECONDS + 1

            assertFalse(marks.hasUnresolvedCreation())
        }

    private fun marks(namespace: String = NAMESPACE) =
        MigrationTransactionMarks(preferences, namespace, pcztTransactionId = { TXID.byteArray })

    private fun proposal() = Proposal.fromByteArray(byteArrayOf(0x10, 0x03))

    private fun transaction() =
        CreatedTransaction(txId = TXID, raw = FirstClassByteArray(byteArrayOf(1)), expiryHeight = null)

    private enum class Failure { THROW, DROP }

    private class FakePreferenceProvider : PreferenceProvider {
        private val values = mutableMapOf<String, String?>()
        var failure: Failure? = null

        override suspend fun hasKey(key: PreferenceKey) = values.containsKey(key.key)

        override suspend fun putString(
            key: PreferenceKey,
            value: String?
        ) {
            when (failure) {
                Failure.THROW -> throw IOException("write failed")
                Failure.DROP -> Unit
                null -> values[key.key] = value
            }
        }

        override suspend fun getString(key: PreferenceKey) = values[key.key]

        override fun observe(key: PreferenceKey): Flow<Unit> = emptyFlow()

        override suspend fun clearPreferences(): Boolean {
            values.clear()
            return true
        }
    }

    private companion object {
        const val NAMESPACE = "1_main"
        val TXID = FirstClassByteArray(ByteArray(32) { it.toByte() })
    }
}
