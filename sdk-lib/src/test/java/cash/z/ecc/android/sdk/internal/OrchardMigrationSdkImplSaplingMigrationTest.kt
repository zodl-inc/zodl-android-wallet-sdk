package cash.z.ecc.android.sdk.internal

import android.content.Context
import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.internal.jni.ProposalRejectedException
import cash.z.ecc.android.sdk.internal.storage.preference.PreferenceHolder
import cash.z.ecc.android.sdk.internal.storage.preference.api.PreferenceProvider
import cash.z.ecc.android.sdk.internal.storage.preference.model.entry.PreferenceKey
import cash.z.ecc.android.sdk.internal.transaction.MigrationTransactionMarks
import cash.z.ecc.android.sdk.internal.transaction.PendingSubmitPlanStore
import cash.z.ecc.android.sdk.model.AccountUuid
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.TransactionPool
import cash.z.ecc.android.sdk.model.Zatoshi
import cash.z.ecc.android.sdk.model.ZcashNetwork
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [OrchardMigrationSdkImpl.proposeImmediateMigration] with a source and a destination pool: a Sapling sweep goes
 * through the Sapling JNI call only and is checked and marked as a migration, an Orchard one is the no-argument
 * Orchard sweep, and any other pair is refused before the backend is called.
 */
class OrchardMigrationSdkImplSaplingMigrationTest {
    private val preferences = FakePreferenceProvider()
    private val calls = mutableListOf<String>()

    @Test
    fun a_sapling_sweep_uses_only_the_sapling_call_and_is_marked_as_a_migration() =
        runBlocking {
            val bytes = proposal(step(fee = FEE, saplingInput(SAPLING_VALUE)))

            val proposal =
                sdk(saplingResult = { bytes })
                    .proposeImmediateMigration(TransactionPool.SAPLING, TransactionPool.IRONWOOD)

            assertEquals(listOf(SAPLING_CALL), calls)
            assertEquals(bytes.toList(), proposal.toByteArray().toList())
            assertEquals(1, proposal.transactionCount())
            assertEquals(Zatoshi(SAPLING_VALUE), proposal.amountDrawnFrom(TransactionPool.SAPLING))
            assertEquals(Zatoshi(FEE), proposal.totalFeeRequired())
            assertEquals(Zatoshi(SAPLING_VALUE - FEE), proposal.totalPaymentAmount())
            assertTrue(marks().isMigrationProposal(proposal))
        }

    @Test
    fun an_orchard_sweep_is_the_no_argument_orchard_sweep() =
        runBlocking {
            val proposal =
                sdk(saplingResult = { error("Sapling must not be called") })
                    .proposeImmediateMigration(TransactionPool.ORCHARD, TransactionPool.IRONWOOD)

            assertEquals(listOf(ORCHARD_CALL), calls)
            assertEquals(ORCHARD_PROPOSAL.toList(), proposal.toByteArray().toList())
            assertTrue(marks().isMigrationProposal(proposal))
        }

    @Test
    fun an_unsupported_pair_is_refused_before_the_backend_is_called() =
        runBlocking {
            val supported =
                setOf(
                    TransactionPool.SAPLING to TransactionPool.IRONWOOD,
                    TransactionPool.ORCHARD to TransactionPool.IRONWOOD
                )
            val unsupported =
                TransactionPool.entries.flatMap { source ->
                    TransactionPool.entries.map { destination -> source to destination }
                } - supported

            unsupported.forEach { (source, destination) ->
                val thrown =
                    assertFailsWith<TransactionEncoderException.ImmediateMigrationUnsupportedPoolsException> {
                        sdk().proposeImmediateMigration(source, destination)
                    }
                assertEquals(source, thrown.source)
                assertEquals(destination, thrown.destination)
            }
            assertEquals(emptyList(), calls)
        }

    @Test
    fun a_too_large_sapling_sweep_is_thrown_as_proposal_too_large() =
        runBlocking {
            val tooLarge = ProposalRejectedException(ProposalRejectedException.TRANSACTION_TOO_LARGE)

            val thrown =
                assertFailsWith<TransactionEncoderException.ProposalTooLargeException> {
                    sdk(saplingResult = { throw tooLarge })
                        .proposeImmediateMigration(TransactionPool.SAPLING, TransactionPool.IRONWOOD)
                }

            assertSame(tooLarge, thrown.rootCause)
            assertEquals(listOf(SAPLING_CALL), calls)
        }

    @Test
    fun another_sapling_rejection_passes_through_unwrapped() =
        runBlocking {
            val rejection = ProposalRejectedException(ProposalRejectedException.SYNC_REQUIRED)

            val thrown =
                assertFailsWith<ProposalRejectedException> {
                    sdk(saplingResult = { throw rejection })
                        .proposeImmediateMigration(TransactionPool.SAPLING, TransactionPool.IRONWOOD)
                }

            assertSame(rejection, thrown)
        }

    @Test
    fun a_sapling_sweep_of_more_than_one_transaction_is_refused_and_not_marked() =
        runBlocking {
            val bytes =
                proposal(
                    step(fee = FEE, saplingInput(SAPLING_VALUE)),
                    step(fee = FEE, saplingInput(SAPLING_VALUE))
                )

            assertRefusedAndNotMarked(bytes)
        }

    @Test
    fun a_sapling_sweep_drawing_from_another_pool_is_refused_and_not_marked() =
        runBlocking {
            val bytes =
                proposal(step(fee = FEE, saplingInput(SAPLING_VALUE), receivedInput(POOL_ORCHARD, SAPLING_VALUE)))

            assertRefusedAndNotMarked(bytes)
        }

    @Test
    fun a_sapling_sweep_drawing_nothing_from_sapling_is_refused_and_not_marked() =
        runBlocking {
            assertRefusedAndNotMarked(proposal(step(fee = FEE, receivedInput(POOL_ORCHARD, SAPLING_VALUE))))
        }

    @Test
    fun a_sapling_sweep_with_no_transaction_is_refused_and_not_marked() =
        runBlocking {
            assertRefusedAndNotMarked(proposal())
        }

    @Test
    fun a_required_tor_sweep_of_either_pool_is_marked_as_requiring_tor() =
        runBlocking {
            val sdk = sdk(saplingResult = { proposal(step(fee = FEE, saplingInput(SAPLING_VALUE))) })

            listOf(TransactionPool.SAPLING, TransactionPool.ORCHARD).forEach { source ->
                val proposal = sdk.proposeImmediateMigration(source, TransactionPool.IRONWOOD, requireTor = true)

                assertTrue(marks().isMigrationProposal(proposal))
                assertTrue(marks().proposalRequiresTor(proposal))
            }
        }

    @Test
    fun a_sweep_not_requiring_tor_records_no_requirement() =
        runBlocking {
            val sdk = sdk()

            listOf(
                sdk.proposeImmediateMigration(),
                sdk.proposeImmediateMigration(TransactionPool.ORCHARD, TransactionPool.IRONWOOD),
                sdk.proposeImmediateMigration(TransactionPool.ORCHARD, TransactionPool.IRONWOOD, requireTor = false)
            ).forEach { assertFalse(marks().proposalRequiresTor(it)) }
        }

    @Test
    fun an_unsupported_pair_requiring_tor_is_refused_before_the_backend_is_called() =
        runBlocking {
            assertFailsWith<TransactionEncoderException.ImmediateMigrationUnsupportedPoolsException> {
                sdk().proposeImmediateMigration(TransactionPool.TRANSPARENT, TransactionPool.IRONWOOD, true)
            }
            assertEquals(emptyList(), calls)
        }

    private suspend fun assertRefusedAndNotMarked(bytes: ByteArray) {
        assertFailsWith<IllegalStateException> {
            sdk(saplingResult = { bytes }).proposeImmediateMigration(TransactionPool.SAPLING, TransactionPool.IRONWOOD)
        }
        assertFalse(marks().isMigrationProposal(Proposal.fromByteArray(bytes)))
    }

    private fun marks() =
        MigrationTransactionMarks(preferences, PendingSubmitPlanStore.namespaceFor(ZcashNetwork.Testnet.id, ALIAS))

    private fun sdk(saplingResult: () -> ByteArray = { error("Unused") }) =
        OrchardMigrationSdkImpl(
            context = fakeAndroidContext(),
            network = ZcashNetwork.Testnet,
            alias = ALIAS,
            account = AccountUuid.new(ByteArray(ACCOUNT_UUID_SIZE) { it.toByte() }),
            migrationBackend =
                Proxy.newProxyInstance(
                    TypesafeMigrationBackend::class.java.classLoader,
                    arrayOf(TypesafeMigrationBackend::class.java)
                ) { _, method, _ ->
                    when (method.name) {
                        ORCHARD_CALL -> {
                            ORCHARD_PROPOSAL.also { calls += ORCHARD_CALL }
                        }

                        SAPLING_CALL -> {
                            calls += SAPLING_CALL
                            saplingResult()
                        }

                        else -> {
                            error("Unused: ${method.name}")
                        }
                    }
                } as TypesafeMigrationBackend,
            defaultSubmitEndpoint = LightWalletEndpoint("localhost", PORT, true),
            preferenceProviderHolder = FakePreferenceHolder(preferences)
        )

    private class FakePreferenceProvider : PreferenceProvider {
        private val values = mutableMapOf<String, String?>()

        override suspend fun hasKey(key: PreferenceKey) = values.containsKey(key.key)

        override suspend fun putString(
            key: PreferenceKey,
            value: String?
        ) {
            values[key.key] = value
        }

        override suspend fun getString(key: PreferenceKey) = values[key.key]

        override fun observe(key: PreferenceKey): Flow<Unit> = flowOf(Unit)

        override suspend fun clearPreferences(): Boolean {
            values.clear()
            return true
        }
    }

    private class FakePreferenceHolder(
        private val provider: PreferenceProvider
    ) : PreferenceHolder() {
        override suspend fun create() = provider

        override suspend fun clear() = provider.clearPreferences()
    }

    private companion object {
        const val ALIAS = "OrchardMigrationSdkImplSaplingMigrationTest"
        const val ORCHARD_CALL = "proposeImmediateSendMax"
        const val SAPLING_CALL = "proposeImmediateSaplingSendMax"
        const val ACCOUNT_UUID_SIZE = 16
        const val PORT = 9067
        const val SAPLING_VALUE = 100_000L
        const val FEE = 10_000L

        // proposal.proto: ValuePool values, and the field numbers and wire types used below.
        const val POOL_SAPLING = 2L
        const val POOL_ORCHARD = 3L
        const val FEE_RULE_ZIP317 = 3L
        const val WIRE_VARINT = 0
        const val WIRE_LENGTH_DELIMITED = 2
        const val VARINT_PAYLOAD = 0x7FL
        const val VARINT_CONTINUATION = 0x80L
        const val VARINT_SHIFT = 7

        /** A minimal Proposal protobuf: fee rule ZIP 317, no steps. */
        val ORCHARD_PROPOSAL = byteArrayOf(0x10, 0x03)

        fun proposal(vararg steps: ByteArray) =
            encode {
                varintField(2, FEE_RULE_ZIP317)
                steps.forEach { messageField(4, it) }
            }

        /** A ProposalStep spending [inputs], paying [fee], with no change. */
        fun step(
            fee: Long,
            vararg inputs: ByteArray
        ) = encode {
            inputs.forEach { messageField(4, it) }
            messageField(5, encode { varintField(2, fee) })
        }

        fun saplingInput(value: Long) = receivedInput(POOL_SAPLING, value)

        /** A ProposedInput holding a ReceivedOutput of [value] in [pool]. */
        fun receivedInput(
            pool: Long,
            value: Long
        ) = encode {
            messageField(
                1,
                encode {
                    varintField(2, pool)
                    varintField(4, value)
                }
            )
        }

        fun encode(build: ByteArrayOutputStream.() -> Unit): ByteArray =
            ByteArrayOutputStream().apply(build).toByteArray()

        /** Writes [value] as a protobuf base-128 varint. */
        fun ByteArrayOutputStream.varint(value: Long) {
            var rest = value
            while ((rest and VARINT_PAYLOAD.inv()) != 0L) {
                write(((rest and VARINT_PAYLOAD) or VARINT_CONTINUATION).toInt())
                rest = rest ushr VARINT_SHIFT
            }
            write(rest.toInt())
        }

        fun ByteArrayOutputStream.varintField(
            number: Int,
            value: Long
        ) {
            varint(((number shl 3) or WIRE_VARINT).toLong())
            varint(value)
        }

        fun ByteArrayOutputStream.messageField(
            number: Int,
            message: ByteArray
        ) {
            varint(((number shl 3) or WIRE_LENGTH_DELIMITED).toLong())
            varint(message.size.toLong())
            write(message)
        }

        fun fakeAndroidContext(): Context {
            val tempDir =
                kotlin.io.path
                    .createTempDirectory(ALIAS)
                    .toFile()
            val context = mock(Context::class.java)
            `when`(context.applicationContext).thenReturn(context)
            `when`(context.noBackupFilesDir).thenReturn(File(tempDir, "no_backup"))
            `when`(context.getDatabasePath(anyString())).thenReturn(File(tempDir, "databases/unused.db"))
            return context
        }
    }
}
