package cash.z.ecc.android.sdk.internal.transaction

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.internal.ext.toHexReversed
import cash.z.ecc.android.sdk.internal.storage.preference.api.PreferenceProvider
import cash.z.ecc.android.sdk.internal.storage.preference.keys.EncryptedPreferenceKeys
import cash.z.ecc.android.sdk.internal.storage.preference.model.entry.PreferenceKey
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** Every [deadlines] is a new instance over the same preferences, as after a restart. */
class SubmitDeadlinesTest {
    private val preferences = FakePreferenceProvider()
    private var clock = START

    @Test
    fun a_deadline_survives_a_restart() =
        runBlocking<Unit> {
            create(txId(1))

            assertFalse(assertNotNull(deadlines().deadlineOf(txId(1))).isPastLimit)
            assertNull(deadlines().deadlineOf(txId(2)))
            clock = DEADLINE - 5.minutes - 1.milliseconds
            assertFalse(assertNotNull(deadlines().deadlineOf(txId(1))).isPastLimit)
            clock = DEADLINE - 5.minutes
            assertTrue(assertNotNull(deadlines().deadlineOf(txId(1))).isPastLimit)
            assertEquals(2.minutes, assertNotNull(deadlines().deadlineOf(txId(1))).untilCutOff)
        }

    @Test
    fun the_marker_is_on_disk_before_the_creation_and_the_deadline_when_it_returns() =
        runBlocking<Unit> {
            deadlines().guardingCreation(DEADLINE, txIds = { it }) {
                assertEquals(1, storedEntries(CREATIONS))
                assertEquals(0, storedEntries(TRANSACTIONS))
                listOf(txId(1), txId(2))
            }

            assertEquals(0, storedEntries(CREATIONS))
            assertEquals(2, storedEntries(TRANSACTIONS))
        }

    @Test
    fun nothing_is_created_when_the_marker_cannot_be_persisted() =
        runBlocking<Unit> {
            preferences.failsToWrite = true
            var isCreated = false

            assertFailsWith<IOException> {
                deadlines().guardingCreation(DEADLINE, txIds = { it }) {
                    isCreated = true
                    listOf(txId(1))
                }
            }

            assertFalse(isCreated)
        }

    @Test
    fun a_creation_without_a_deadline_stores_nothing() =
        runBlocking<Unit> {
            deadlines().guardingCreation(null, txIds = { it }) { listOf(txId(1)) }

            assertNull(preferences.getString(CREATIONS))
            assertNull(preferences.getString(TRANSACTIONS))
        }

    @Test
    fun a_leftover_marker_applies_to_a_candidate_no_plan_knows() =
        runBlocking<Unit> {
            leaveMarker(DEADLINE)
            clock = DEADLINE

            assertFalse(deadlines().isCandidateBlocked(txId(1)) { true })
            assertTrue(deadlines().isCandidateBlocked(txId(1)) { false })
            assertTrue(deadlines().isCandidateBlocked(txId(1)) { true }, "the deadline now belongs to the transaction")
        }

    @Test
    fun the_earliest_leftover_marker_applies() =
        runBlocking<Unit> {
            leaveMarker(DEADLINE + 1.hours)
            leaveMarker(DEADLINE)
            clock = DEADLINE - 5.minutes

            assertTrue(deadlines().isCandidateBlocked(txId(1)) { false })
        }

    @Test
    fun a_creation_that_stored_nothing_leaves_no_marker() =
        runBlocking<Unit> {
            assertFailsWith<IllegalStateException> {
                deadlines().guardingCreation<List<FirstClassByteArray>>(DEADLINE, txIds = { it }) { error("no funds") }
            }

            assertEquals(0, storedEntries(CREATIONS))
        }

    @Test
    fun a_creation_that_may_have_stored_something_keeps_its_marker() =
        runBlocking<Unit> {
            assertFailsWith<TransactionEncoderException.TransactionNotFoundException> {
                deadlines().guardingCreation<List<FirstClassByteArray>>(DEADLINE, txIds = { it }) {
                    throw TransactionEncoderException.TransactionNotFoundException(txId(1))
                }
            }
            assertEquals(1, storedEntries(CREATIONS))

            val creating = CompletableDeferred<Unit>()
            val creation =
                launch {
                    deadlines().guardingCreation<List<FirstClassByteArray>>(DEADLINE, txIds = { it }) {
                        creating.complete(Unit)
                        awaitCancellation()
                    }
                }
            creating.await()
            creation.cancelAndJoin()

            assertEquals(2, storedEntries(CREATIONS))
        }

    @Test
    fun a_marker_stays_when_the_deadline_cannot_be_stored_under_the_id() =
        runBlocking<Unit> {
            assertFailsWith<IOException> {
                deadlines().guardingCreation(DEADLINE, txIds = { it }) {
                    preferences.failsToWrite = true
                    listOf(txId(1))
                }
            }
            preferences.failsToWrite = false
            clock = DEADLINE

            assertTrue(deadlines().isCandidateBlocked(txId(1)) { false })
        }

    @Test
    fun concurrent_creations_keep_their_own_markers() =
        runBlocking<Unit> {
            val finish = CompletableDeferred<Unit>()
            val first =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    deadlines().guardingCreation<List<FirstClassByteArray>>(DEADLINE, txIds = { it }) {
                        finish.await()
                        listOf(txId(1))
                    }
                }
            deadlines().guardingCreation(DEADLINE + 1.hours, txIds = { it }) {
                assertEquals(2, storedEntries(CREATIONS))
                listOf(txId(2))
            }
            assertEquals(1, storedEntries(CREATIONS))
            finish.complete(Unit)
            first.join()

            assertEquals(0, storedEntries(CREATIONS))
            clock = DEADLINE
            assertTrue(assertNotNull(deadlines().deadlineOf(txId(1))).isPastLimit)
            assertFalse(assertNotNull(deadlines().deadlineOf(txId(2))).isPastLimit)
        }

    @Test
    fun a_running_creation_does_not_leave_its_deadline_on_another_candidate() =
        runBlocking<Unit> {
            clock = DEADLINE
            deadlines().guardingCreation(DEADLINE, txIds = { it }) {
                assertTrue(deadlines().isCandidateBlocked(txId(2)) { false })
                listOf(txId(1))
            }

            assertFalse(deadlines().isCandidateBlocked(txId(2)) { false })
        }

    @Test
    fun a_deadline_that_cannot_be_decoded_blocks_its_transaction_only() =
        runBlocking<Unit> {
            create(txId(1), txId(2))
            val key = txId(1).byteArray.toHexReversed()
            val stored = assertNotNull(preferences.getString(TRANSACTIONS))
            preferences.putString(TRANSACTIONS, stored.replace(Regex("$key=.*"), "$key=soon"))

            assertTrue(assertNotNull(deadlines().deadlineOf(txId(1))).isPastLimit)
            assertTrue(deadlines().isCandidateBlocked(txId(1)) { true })
            assertFalse(deadlines().isCandidateBlocked(txId(2)) { true })
        }

    @Test
    fun an_unreadable_store_blocks_every_transaction() =
        runBlocking<Unit> {
            listOf("version=2\nx=1", "version=1\nno separator").forEach { unreadable ->
                preferences.putString(TRANSACTIONS, unreadable)

                assertFailsWith<IllegalStateException> { deadlines().deadlineOf(txId(1)) }
                assertTrue(deadlines().isCandidateBlocked(txId(1)) { true })
            }
        }

    @Test
    fun an_unreadable_marker_blocks_a_candidate_no_plan_knows() =
        runBlocking<Unit> {
            preferences.putString(CREATIONS, "version=1\n$NAMESPACE:marker=garbage")

            assertTrue(deadlines().isCandidateBlocked(txId(1)) { false })
        }

    @Test
    fun housekeeping_keeps_the_candidates_and_forgets_the_rest() =
        runBlocking<Unit> {
            create(txId(1), txId(2))
            deadlines(OTHER_NAMESPACE).guardingCreation(DEADLINE, txIds = { it }) { listOf(txId(3)) }
            clock = LONG_AFTER_DEADLINE

            deadlines().retain { it == txId(1) }

            assertNotNull(deadlines().deadlineOf(txId(1)))
            assertNull(deadlines().deadlineOf(txId(2)))
            assertNotNull(deadlines(OTHER_NAMESPACE).deadlineOf(txId(3)))
        }

    @Test
    fun the_deadline_of_a_transaction_that_is_no_candidate_is_kept_for_a_day_after_it() =
        runBlocking<Unit> {
            create(txId(1), txId(2))
            clock = DEADLINE + 24.hours
            var isAsked = false
            deadlines().retain {
                isAsked = true
                false
            }
            assertEquals(2, storedEntries(TRANSACTIONS))
            assertFalse(isAsked, "a deadline that is not old is kept without looking for its transaction")

            clock = LONG_AFTER_DEADLINE
            deadlines().retain { it == txId(1) }
            assertNotNull(deadlines().deadlineOf(txId(1)), "a candidate keeps its deadline")
            assertNull(deadlines().deadlineOf(txId(2)))
        }

    @Test
    fun housekeeping_keeps_a_deadline_that_cannot_be_decoded() =
        runBlocking<Unit> {
            create(txId(1))
            val key = txId(1).byteArray.toHexReversed()
            val stored = assertNotNull(preferences.getString(TRANSACTIONS))
            preferences.putString(TRANSACTIONS, stored.replace(Regex("$key=.*"), "$key=soon"))
            clock = LONG_AFTER_DEADLINE

            deadlines().retain { false }

            assertTrue(assertNotNull(deadlines().deadlineOf(txId(1))).isPastLimit)
        }

    @Test
    fun housekeeping_that_fails_forgets_nothing() =
        runBlocking<Unit> {
            create(txId(1), txId(2))
            clock = LONG_AFTER_DEADLINE

            deadlines().retain { error("wallet store unavailable") }

            assertEquals(2, storedEntries(TRANSACTIONS))
        }

    @Test
    fun housekeeping_keeps_a_transaction_created_after_the_candidates_were_read() =
        runBlocking<Unit> {
            val deadlines = deadlines()
            clock = LONG_AFTER_DEADLINE
            deadlines.beginRetentionScan()
            deadlines.guardingCreation(DEADLINE, txIds = { it }) { listOf(txId(1)) }
            deadlines.retain { false }
            assertNotNull(deadlines.deadlineOf(txId(1)))

            deadlines.beginRetentionScan()
            deadlines.retain { false }
            assertNull(deadlines.deadlineOf(txId(1)))
        }

    @Test
    fun a_leftover_marker_is_forgotten_a_day_after_its_deadline() =
        runBlocking<Unit> {
            leaveMarker(DEADLINE)
            clock = DEADLINE + 24.hours
            deadlines().retain { true }
            assertEquals(1, storedEntries(CREATIONS))

            clock += 1.milliseconds
            deadlines().retain { true }
            assertEquals(0, storedEntries(CREATIONS))
        }

    @Test
    fun an_erase_removes_only_its_own_wallet() =
        runBlocking<Unit> {
            listOf(NAMESPACE, OTHER_NAMESPACE).forEach { namespace ->
                deadlines(namespace).guardingCreation(DEADLINE, txIds = { it }) { listOf(txId(1)) }
                leaveMarker(DEADLINE, namespace)
            }
            assertEquals(2, storedEntries(TRANSACTIONS))
            assertEquals(2, storedEntries(CREATIONS))

            PendingSubmitPlanStore.eraseNamespace(preferences, NAMESPACE)

            clock = DEADLINE
            assertNull(deadlines().deadlineOf(txId(1)))
            assertFalse(deadlines().isCandidateBlocked(txId(2)) { false })
            assertNotNull(deadlines(OTHER_NAMESPACE).deadlineOf(txId(1)))
            assertTrue(deadlines(OTHER_NAMESPACE).isCandidateBlocked(txId(2)) { false })
        }

    private fun deadlines(namespace: String = NAMESPACE) = SubmitDeadlines(preferences, namespace) { clock }

    private suspend fun create(vararg txIds: FirstClassByteArray) {
        deadlines().guardingCreation(DEADLINE, txIds = { it }) { txIds.toList() }
    }

    /** What a process killed right after the transactions were stored leaves behind. */
    private suspend fun leaveMarker(
        deadline: Instant,
        namespace: String = NAMESPACE
    ) {
        assertFailsWith<TransactionEncoderException.TransactionNotFoundException> {
            deadlines(namespace).guardingCreation<List<FirstClassByteArray>>(deadline, txIds = { it }) {
                throw TransactionEncoderException.TransactionNotFoundException(txId(1))
            }
        }
    }

    private suspend fun storedEntries(key: PreferenceKey): Int =
        preferences
            .getString(key)
            .orEmpty()
            .lines()
            .count { it.isNotBlank() && it != "version=1" }

    private class FakePreferenceProvider : PreferenceProvider {
        private val values = mutableMapOf<String, String?>()
        var failsToWrite = false

        override suspend fun hasKey(key: PreferenceKey): Boolean = values.containsKey(key.key)

        override suspend fun putString(
            key: PreferenceKey,
            value: String?
        ) {
            if (failsToWrite) throw IOException("disk full")
            values[key.key] = value
        }

        override suspend fun getString(key: PreferenceKey): String? = values[key.key]

        override fun observe(key: PreferenceKey): Flow<Unit> = emptyFlow()

        override suspend fun clearPreferences(): Boolean {
            values.clear()
            return true
        }
    }

    private companion object {
        val START = Instant.parse("2026-12-28T10:00:00Z")
        val DEADLINE = START + 1.hours
        val LONG_AFTER_DEADLINE = DEADLINE + 24.hours + 1.milliseconds
        const val NAMESPACE = "1_main"
        const val OTHER_NAMESPACE = "1_other"
        val TRANSACTIONS = EncryptedPreferenceKeys.SUBMIT_DEADLINES.key
        val CREATIONS = EncryptedPreferenceKeys.SUBMIT_DEADLINE_CREATIONS.key

        fun txId(index: Int) = FirstClassByteArray(ByteArray(32) { index.toByte() })
    }
}
