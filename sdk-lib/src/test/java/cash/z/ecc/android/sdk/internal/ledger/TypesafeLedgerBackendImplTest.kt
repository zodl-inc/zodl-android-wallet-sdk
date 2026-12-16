package cash.z.ecc.android.sdk.internal.ledger

import cash.z.ecc.android.sdk.exception.LedgerException
import cash.z.ecc.android.sdk.internal.LedgerBackend
import cash.z.ecc.android.sdk.internal.model.ledger.JniLedgerAppVersion
import cash.z.ecc.android.sdk.internal.model.ledger.JniLedgerException
import cash.z.ecc.android.sdk.internal.model.ledger.JniLedgerPolicy
import cash.z.ecc.android.sdk.internal.model.ledger.JniLedgerSiblingAccount
import cash.z.ecc.android.sdk.internal.model.ledger.JniLedgerSignStep
import cash.z.ecc.android.sdk.internal.model.ledger.JniLedgerUfvkStep
import cash.z.ecc.android.sdk.ledger.LedgerDeviceIdentity
import cash.z.ecc.android.sdk.ledger.LedgerSiblingAccount
import cash.z.ecc.android.sdk.model.AccountUuid
import cash.z.ecc.android.sdk.model.Pczt
import cash.z.ecc.android.sdk.model.UnifiedFullViewingKey
import cash.z.ecc.android.sdk.model.ZcashNetwork
import cash.z.ecc.android.sdk.model.Zip32AccountIndex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TypesafeLedgerBackendImplTest {
    /**
     * A JNI backend that only builds and frees signing sessions. [signSessionNew] blocks a worker
     * thread until [proceed] opens, the way the native call cannot be interrupted, and allocates the
     * handle only once it returns.
     */
    private class SessionBackend(
        private val totalCommandsFails: Boolean = false,
        private val transparentAddress: (networkId: Int, ufvk: String) -> String = { _, _ ->
            throw UnsupportedOperationException("not used by these tests")
        }
    ) : LedgerBackend {
        val entered = CompletableDeferred<Unit>()
        val proceed = CountDownLatch(1)
        val allocated = mutableListOf<Long>()
        val freed = mutableListOf<Long>()
        var siblings: Array<JniLedgerSiblingAccount>? = null

        override suspend fun signSessionNew(
            dbDataPath: String,
            networkId: Int,
            accountUuid: ByteArray,
            pczt: ByteArray,
            deviceIdentity: String,
            zip32AccountIndex: Long,
            firmwareVersionReply: ByteArray,
            siblingAccounts: Array<JniLedgerSiblingAccount>
        ): Long =
            withContext(Dispatchers.IO) {
                siblings = siblingAccounts
                entered.complete(Unit)
                proceed.await()
                synchronized(allocated) { allocated.add(HANDLE) }
                HANDLE
            }

        override fun signSessionTotalCommands(handle: Long): Int =
            if (totalCommandsFails) {
                throw JniLedgerException(
                    kind = JniLedgerException.KIND_INTERNAL,
                    statusWord = JniLedgerException.NO_STATUS_WORD,
                    isTransient = false,
                    isRestartable = false,
                    reason = null
                )
            } else {
                1
            }

        override fun signSessionFree(handle: Long) {
            freed.add(handle)
        }

        override fun policy(): JniLedgerPolicy = unused()

        override fun firmwareVersionApdu(): ByteArray = unused()

        override fun parseFirmwareVersion(reply: ByteArray): JniLedgerAppVersion = unused()

        override fun deviceIdentityApdu(networkId: Int): ByteArray = unused()

        override fun parseDeviceIdentity(reply: ByteArray): String = unused()

        override fun isValidDeviceIdentity(identity: String): Boolean = unused()

        override fun checkUfvkDeviceIdentity(
            networkId: Int,
            ufvk: String,
            deviceIdentity: String
        ): Unit = unused()

        override fun expectedUnifiedAddress(
            networkId: Int,
            ufvk: String
        ): String = unused()

        override fun expectedTransparentAddress(
            networkId: Int,
            ufvk: String
        ): String = transparentAddress(networkId, ufvk)

        override fun unifiedAddressApdu(
            networkId: Int,
            zip32AccountIndex: Long,
            transparentAddressIndex: Long,
            display: Boolean
        ): ByteArray = unused()

        override fun parseUnifiedAddress(
            reply: ByteArray,
            networkId: Int
        ): String = unused()

        override fun ufvkExchangeNew(
            networkId: Int,
            zip32AccountIndex: Long
        ): Long = unused()

        override fun ufvkExchangeNextApdu(handle: Long): ByteArray? = unused()

        override fun ufvkExchangeWaitsForUser(handle: Long): Boolean = unused()

        override fun ufvkExchangeProcessResponse(
            handle: Long,
            reply: ByteArray
        ): JniLedgerUfvkStep = unused()

        override fun ufvkExchangeFree(handle: Long) = unused()

        override fun bleMtuRequest(): ByteArray = unused()

        override fun parseBleMtuResponse(notification: ByteArray): Int = unused()

        override fun bleFrames(
            apdu: ByteArray,
            frameSize: Int
        ): Array<ByteArray> = unused()

        override fun bleDeframerNew(): Long = unused()

        override fun bleDeframerPush(
            handle: Long,
            frame: ByteArray
        ): ByteArray? = unused()

        override fun bleDeframerReset(handle: Long) = unused()

        override fun bleDeframerFree(handle: Long) = unused()

        override fun signSessionNextStep(handle: Long): JniLedgerSignStep = unused()

        override fun signSessionProcessResponse(
            handle: Long,
            reply: ByteArray
        ): Int = unused()

        override fun signSessionStage(handle: Long): Int = unused()

        override fun signSessionIsRestartable(handle: Long): Boolean = unused()

        override suspend fun signSessionFinish(handle: Long): ByteArray = unused()

        private fun unused(): Nothing = throw UnsupportedOperationException("not used by these tests")
    }

    private suspend fun TypesafeLedgerBackendImpl.newSession(
        siblingAccounts: List<LedgerSiblingAccount> = emptyList()
    ) = newSignSession(
        dataDbFile = File("unused.sqlite"),
        network = ZcashNetwork.Testnet,
        accountUuid = AccountUuid.new(ByteArray(16)),
        pczt = Pczt(byteArrayOf(1, 2, 3)),
        deviceIdentity = LedgerDeviceIdentity("tpk0-unused"),
        zip32AccountIndex = Zip32AccountIndex.new(0),
        firmwareVersionReply = byteArrayOf(0x90.toByte(), 0x00),
        siblingAccounts = siblingAccounts
    )

    @Test
    fun sibling_accounts_cross_the_boundary_as_uuid_bytes_and_indices() =
        runBlocking<Unit> {
            val backend = SessionBackend().apply { proceed.countDown() }
            val first = ByteArray(16) { 1 }
            val second = ByteArray(16) { 2 }
            TypesafeLedgerBackendImpl(backend)
                .newSession(
                    listOf(
                        LedgerSiblingAccount(AccountUuid.new(first), Zip32AccountIndex.new(1)),
                        LedgerSiblingAccount(AccountUuid.new(second), Zip32AccountIndex.new(7))
                    )
                ).close()

            val passed = backend.siblings.orEmpty()
            assertEquals(2, passed.size)
            assertContentEquals(first, passed[0].accountUuid)
            assertEquals(1L, passed[0].zip32AccountIndex)
            assertContentEquals(second, passed[1].accountUuid)
            assertEquals(7L, passed[1].zip32AccountIndex)
        }

    @Test
    fun no_sibling_accounts_cross_the_boundary_as_an_empty_array() =
        runBlocking<Unit> {
            val backend = SessionBackend().apply { proceed.countDown() }
            TypesafeLedgerBackendImpl(backend).newSession().close()
            assertEquals(0, backend.siblings?.size)
        }

    @Test
    fun a_session_is_freed_once_by_close() =
        runBlocking<Unit> {
            val backend = SessionBackend().apply { proceed.countDown() }
            val session = TypesafeLedgerBackendImpl(backend).newSession()

            assertEquals(1, session.totalCommands)
            session.close()
            session.close()
            assertEquals(listOf(HANDLE), backend.freed)
        }

    @Test
    fun a_caller_cancelled_while_the_session_is_built_still_frees_the_handle() =
        runBlocking<Unit> {
            val backend = SessionBackend()
            val call = async { TypesafeLedgerBackendImpl(backend).newSession() }
            backend.entered.await()

            call.cancel()
            backend.proceed.countDown()

            assertFailsWith<CancellationException> { call.await() }
            assertEquals(listOf(HANDLE), backend.allocated)
            assertEquals(listOf(HANDLE), backend.freed)
        }

    @Test
    fun a_session_that_fails_to_build_frees_the_handle() =
        runBlocking<Unit> {
            val backend = SessionBackend(totalCommandsFails = true).apply { proceed.countDown() }

            assertFailsWith<LedgerException.Internal> { TypesafeLedgerBackendImpl(backend).newSession() }
            assertEquals(listOf(HANDLE), backend.freed)
        }

    @Test
    fun the_expected_transparent_address_is_asked_for_the_key_and_network_and_passed_on() {
        val asked = mutableListOf<Pair<Int, String>>()
        val backend =
            SessionBackend(transparentAddress = { networkId, ufvk ->
                asked += networkId to ufvk
                "tm-address"
            })

        val address =
            TypesafeLedgerBackendImpl(backend).expectedTransparentAddress(
                UnifiedFullViewingKey("uviewtest1key"),
                ZcashNetwork.Testnet
            )

        assertEquals("tm-address", address)
        assertEquals(listOf(ZcashNetwork.Testnet.id to "uviewtest1key"), asked)
    }

    @Test
    fun a_key_not_shaped_as_the_app_exports_it_is_invalid_input() {
        val backend =
            SessionBackend(transparentAddress = { _, _ ->
                throw JniLedgerException(
                    kind = JniLedgerException.KIND_INVALID_INPUT,
                    statusWord = JniLedgerException.NO_STATUS_WORD,
                    isTransient = false,
                    isRestartable = false,
                    reason = "the viewing key is not an Orchard item and a P2PKH item, as the Zcash app exports it"
                )
            })

        assertFailsWith<LedgerException.InvalidInput> {
            TypesafeLedgerBackendImpl(backend).expectedTransparentAddress(
                UnifiedFullViewingKey("uviewtest1key"),
                ZcashNetwork.Testnet
            )
        }
    }

    @Test
    fun a_key_for_another_network_is_invalid_input() {
        val backend =
            SessionBackend(transparentAddress = { _, _ ->
                throw JniLedgerException(
                    kind = JniLedgerException.KIND_INVALID_INPUT,
                    statusWord = JniLedgerException.NO_STATUS_WORD,
                    isTransient = false,
                    isRestartable = false,
                    reason = "the value is not a unified full viewing key for this network"
                )
            })

        assertFailsWith<LedgerException.InvalidInput> {
            TypesafeLedgerBackendImpl(backend).expectedTransparentAddress(
                UnifiedFullViewingKey("uview1key"),
                ZcashNetwork.Testnet
            )
        }
    }

    private companion object {
        const val HANDLE = 42L
    }
}
