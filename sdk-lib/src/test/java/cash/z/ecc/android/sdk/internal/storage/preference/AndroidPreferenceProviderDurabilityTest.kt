package cash.z.ecc.android.sdk.internal.storage.preference

import android.content.SharedPreferences
import cash.z.ecc.android.sdk.internal.storage.preference.keys.EncryptedPreferenceKeys
import cash.z.ecc.android.sdk.internal.transaction.MigrationTransactionMarks
import cash.z.ecc.android.sdk.model.Proposal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.isNull
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidPreferenceProviderDurabilityTest {
    private val values = mutableMapOf<String, String?>()
    private var commitSucceeds = true
    private val provider = AndroidPreferenceProvider(sharedPreferences(), Dispatchers.Unconfined)

    @Test
    fun a_failed_commit_of_a_durable_key_is_thrown() =
        runBlocking {
            commitSucceeds = false

            listOf(
                EncryptedPreferenceKeys.PENDING_SUBMIT_TOR_TRANSACTIONS.key,
                EncryptedPreferenceKeys.PENDING_SUBMIT_TOR_PROPOSALS.key,
                EncryptedPreferenceKeys.PENDING_SUBMIT_TOR_CREATIONS.key,
                EncryptedPreferenceKeys.SUBMIT_DEADLINES.key,
                EncryptedPreferenceKeys.SUBMIT_DEADLINE_CREATIONS.key
            ).forEach { key ->
                assertFailsWith<IllegalStateException> { provider.putString(key, "value") }
                // As with Android's preferences, the value that did not reach the disk is still readable.
                assertEquals("value", provider.getString(key))
            }
        }

    @Test
    fun a_failed_commit_of_another_key_is_ignored() =
        runBlocking {
            commitSucceeds = false

            provider.putString(EncryptedPreferenceKeys.PENDING_SUBMIT_PLANS.key, "value")
        }

    @Test
    fun a_failed_commit_prevents_creation_that_requires_tor() =
        runBlocking {
            // Its own namespace: unconfirmed requirements are held for the whole process.
            val marks = MigrationTransactionMarks(provider, "1_durability")
            val proposal = Proposal.fromByteArray(byteArrayOf(0x10, 0x03))
            var created = false

            commitSucceeds = false
            assertFailsWith<IllegalStateException> { marks.markProposal(proposal, requireTor = true) }
            assertTrue(marks.proposalRequiresTor(proposal))
            assertFailsWith<IllegalStateException> { marks.guardingCreation(proposal) { created = true } }
            assertFalse(created)

            commitSucceeds = true
            marks.markProposal(proposal, requireTor = true)
            marks.guardingCreation(proposal) { created = true }
            assertTrue(created)
        }

    /** Preferences in memory, whose commit reports [commitSucceeds]. */
    private fun sharedPreferences(): SharedPreferences {
        val editor = mock(SharedPreferences.Editor::class.java)
        doAnswer {
            values[it.getArgument(0)] = it.getArgument<String?>(1)
            editor
        }.`when`(editor).putString(anyString(), any())
        doAnswer { commitSucceeds }.`when`(editor).commit()

        val preferences = mock(SharedPreferences::class.java)
        doAnswer { editor }.`when`(preferences).edit()
        doAnswer { values[it.getArgument<String>(0)] }.`when`(preferences).getString(anyString(), isNull())
        return preferences
    }
}
