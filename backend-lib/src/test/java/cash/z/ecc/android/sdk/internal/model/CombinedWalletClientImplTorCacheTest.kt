package cash.z.ecc.android.sdk.internal.model

import co.electriccoin.lightwallet.client.LightWalletClient
import co.electriccoin.lightwallet.client.PartialTorWalletClient
import co.electriccoin.lightwallet.client.ServiceMode
import co.electriccoin.lightwallet.client.model.BlockHeightUnsafe
import co.electriccoin.lightwallet.client.model.CompactBlockUnsafe
import co.electriccoin.lightwallet.client.model.GetAddressUtxosReplyUnsafe
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import co.electriccoin.lightwallet.client.model.LightWalletEndpointInfoUnsafe
import co.electriccoin.lightwallet.client.model.RawTransactionUnsafe
import co.electriccoin.lightwallet.client.model.Response
import co.electriccoin.lightwallet.client.model.SendResponseUnsafe
import co.electriccoin.lightwallet.client.model.ShieldedProtocolEnum
import co.electriccoin.lightwallet.client.model.SubtreeRootUnsafe
import co.electriccoin.lightwallet.client.model.TreeStateUnsafe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CombinedWalletClientImplTorCacheTest {
    private val endpoint = LightWalletEndpoint("ohttp-gateway.example", 443, true)

    private class FakeTor(
        val id: Long,
        val shared: Boolean,
        private val gate: CompletableDeferred<Unit>? = null,
        private val fail: Boolean = false,
        // As TorWalletClient does: a failed native call is returned, not thrown.
        private val failResponse: Boolean = false
    ) : PartialTorWalletClient {
        var calls = 0
        var disposed = false

        override suspend fun getLatestBlockHeight(): Response<BlockHeightUnsafe> {
            calls++
            gate?.await()
            if (fail) error("broken circuit")
            if (failResponse) return Response.Failure.OverTor(cause = IllegalStateException("broken circuit"))
            return Response.Success(BlockHeightUnsafe(id))
        }

        override suspend fun dispose() {
            disposed = true
        }

        override suspend fun getServerInfo(): Response<LightWalletEndpointInfoUnsafe> = TODO()

        override suspend fun fetchTransaction(txId: ByteArray): Response<RawTransactionUnsafe> = TODO()

        override suspend fun submitTransaction(tx: ByteArray): Response<SendResponseUnsafe> = TODO()

        override suspend fun getTreeState(height: BlockHeightUnsafe): Response<TreeStateUnsafe> = TODO()

        override suspend fun checkSingleUseTransparentAddress(accountUuid: ByteArray): Response<String?> = TODO()

        override suspend fun fetchUtxosByAddress(
            accountUuid: ByteArray,
            address: String
        ): Response<String?> = TODO()
    }

    private class DirectClient : LightWalletClient {
        var calls = 0

        override suspend fun getLatestBlockHeight(): Response<BlockHeightUnsafe> {
            calls++
            return Response.Success(BlockHeightUnsafe(0))
        }

        override suspend fun fetchUtxos(
            tAddresses: List<String>,
            startHeight: BlockHeightUnsafe
        ): Flow<Response<GetAddressUtxosReplyUnsafe>> = emptyFlow()

        override fun getBlockRange(heightRange: ClosedRange<BlockHeightUnsafe>): Flow<Response<CompactBlockUnsafe>> =
            emptyFlow()

        override fun getTAddressTransactions(
            tAddress: String,
            blockHeightRange: ClosedRange<BlockHeightUnsafe>
        ): Flow<Response<RawTransactionUnsafe>> = emptyFlow()

        override fun getSubtreeRoots(
            startIndex: UInt,
            shieldedProtocol: ShieldedProtocolEnum,
            maxEntries: UInt
        ): Flow<Response<SubtreeRootUnsafe>> = emptyFlow()

        override fun observeMempool(): Flow<Response<RawTransactionUnsafe>> = emptyFlow()

        override fun reconnect() = Unit

        override suspend fun getServerInfo(): Response<LightWalletEndpointInfoUnsafe> = TODO()

        override suspend fun fetchTransaction(txId: ByteArray): Response<RawTransactionUnsafe> = TODO()

        override suspend fun submitTransaction(tx: ByteArray): Response<SendResponseUnsafe> = TODO()

        override suspend fun getTreeState(height: BlockHeightUnsafe): Response<TreeStateUnsafe> = TODO()

        override suspend fun dispose() = Unit
    }

    private class Fixture {
        var now = 0L
        val created = mutableListOf<FakeTor>()
        var gate: CompletableDeferred<Unit>? = null
        var failNext = false
        var failResponseNext = false
        var connectGate: CompletableDeferred<Unit>? = null
        var forgets = 0
        val direct = DirectClient()

        fun client(endpoint: LightWalletEndpoint) =
            CombinedWalletClientImpl.forTests(
                endpoint = endpoint,
                lightWalletClient = direct,
                torWalletClientFactory = { shared ->
                    connectGate?.await()
                    FakeTor(created.size.toLong() + 1, shared, gate, failNext, failResponseNext).also { created += it }
                },
                nowMillis = { now },
                forgetSharedConnection = { forgets++ }
            )
    }

    @Test
    fun privacy_class_decides_shared_or_isolated() =
        runTest {
            val f = Fixture()
            val c = f.client(endpoint)

            c.getLatestBlockHeight(ServiceMode.DefaultTor)
            c.getLatestBlockHeight(ServiceMode.Group("submit-a"))
            c.getLatestBlockHeight(ServiceMode.UniqueTor)

            assertEquals(listOf(true, false, false), f.created.map { it.shared })
        }

    @Test
    fun a_group_reuses_its_client_until_the_ttl_then_gets_a_new_one() =
        runTest {
            val f = Fixture()
            val c = f.client(endpoint)

            c.getLatestBlockHeight(ServiceMode.Group("g"))
            f.now += CombinedWalletClientImpl.CACHE_TTL_MILLIS - 1
            c.getLatestBlockHeight(ServiceMode.Group("g"))
            assertEquals(1, f.created.size)
            assertEquals(2, f.created[0].calls)

            f.now += 1
            c.getLatestBlockHeight(ServiceMode.Group("g"))
            assertEquals(2, f.created.size)
            assertTrue(f.created[0].disposed, "the expired client is disposed")
            assertFalse(f.created[1].disposed)
        }

    @Test
    fun expired_groups_are_evicted_by_any_later_call() =
        runTest {
            val f = Fixture()
            val c = f.client(endpoint)

            repeat(5) { c.getLatestBlockHeight(ServiceMode.Group("enhance-$it")) }
            assertEquals(5, c.cachedTorClients())

            f.now += CombinedWalletClientImpl.CACHE_TTL_MILLIS
            c.getLatestBlockHeight(ServiceMode.DefaultTor)

            assertEquals(1, c.cachedTorClients())
            assertTrue(f.created.take(5).all { it.disposed })
        }

    @Test
    fun close_group_disposes_its_client() =
        runTest {
            val f = Fixture()
            val c = f.client(endpoint)

            c.getLatestBlockHeight(ServiceMode.Group("submit-a"))
            c.closeGroup(ServiceMode.Group("submit-a"))

            assertTrue(f.created.single().disposed)
            assertEquals(0, c.cachedTorClients())

            // An unknown group: nothing happens.
            c.closeGroup(ServiceMode.Group("never-used"))
        }

    @Test
    fun close_group_during_a_call_disposes_after_the_call() =
        runTest {
            val f = Fixture()
            f.gate = CompletableDeferred()
            val c = f.client(endpoint)

            val call = async { c.getLatestBlockHeight(ServiceMode.Group("submit-a")) }
            runCurrent()
            c.closeGroup(ServiceMode.Group("submit-a"))
            assertFalse(f.created.single().disposed, "not freed under a running call")

            f.gate!!.complete(Unit)
            assertIs<Response.Success<BlockHeightUnsafe>>(call.await())
            assertTrue(f.created.single().disposed)
        }

    @Test
    fun a_slow_tor_call_does_not_hold_up_other_calls() =
        runTest {
            val f = Fixture()
            val slowGate = CompletableDeferred<Unit>()
            f.gate = slowGate
            val c = f.client(endpoint)

            val slow = async { c.getLatestBlockHeight(ServiceMode.Group("enhance-slow")) }
            runCurrent()
            assertFalse(slow.isCompleted)

            // Neither a direct call nor another group's call waits for it.
            f.gate = null
            assertIs<Response.Success<BlockHeightUnsafe>>(c.getLatestBlockHeight(ServiceMode.Direct))
            assertIs<Response.Success<BlockHeightUnsafe>>(c.getLatestBlockHeight(ServiceMode.Group("submit-a")))
            assertEquals(1, f.direct.calls)
            assertFalse(slow.isCompleted)

            slowGate.complete(Unit)
            assertIs<Response.Success<BlockHeightUnsafe>>(slow.await())
        }

    @Test
    fun a_failed_client_is_dropped_and_disposed() =
        runTest {
            val f = Fixture()
            f.failNext = true
            val c = f.client(endpoint)

            assertFailsWith<IllegalStateException> { c.getLatestBlockHeight(ServiceMode.Group("g")) }

            assertTrue(f.created.single().disposed)
            assertEquals(0, c.cachedTorClients())
        }

    @Test
    fun a_failed_tor_call_drops_its_client_and_the_shared_connection() =
        runTest {
            val f = Fixture()
            f.failResponseNext = true
            val c = f.client(endpoint)

            assertIs<Response.Failure.OverTor<BlockHeightUnsafe>>(c.getLatestBlockHeight(ServiceMode.DefaultTor))
            assertTrue(f.created.single().disposed)
            assertEquals(0, c.cachedTorClients())
            assertEquals(1, f.forgets, "the native shared connection is dropped too")

            // The next check gets a new connection.
            f.failResponseNext = false
            assertIs<Response.Success<BlockHeightUnsafe>>(c.getLatestBlockHeight(ServiceMode.DefaultTor))
            assertEquals(2, f.created.size)

            // A group has no shared connection to drop.
            f.failResponseNext = true
            assertIs<Response.Failure.OverTor<BlockHeightUnsafe>>(c.getLatestBlockHeight(ServiceMode.Group("g")))
            assertTrue(f.created.last().disposed)
            assertEquals(1, f.forgets)
        }

    @Test
    fun a_connect_that_ends_after_dispose_is_disposed_too() =
        runTest {
            val f = Fixture()
            val connect = CompletableDeferred<Unit>()
            f.connectGate = connect
            val c = f.client(endpoint)

            val call = async { c.getLatestBlockHeight(ServiceMode.Group("submit-a")) }
            runCurrent()
            c.dispose()

            connect.complete(Unit)
            assertIs<Response.Failure.OverTor<BlockHeightUnsafe>>(call.await())
            assertTrue(f.created.single().disposed, "the late client is not left behind")
            assertEquals(0, c.cachedTorClients())
            assertEquals(0, f.created.single().calls)

            // Nothing connects any more.
            assertIs<Response.Failure.OverTor<BlockHeightUnsafe>>(c.getLatestBlockHeight(ServiceMode.DefaultTor))
            assertEquals(1, f.created.size)
        }

    @Test
    fun unique_tor_clients_are_disposed_after_their_call() =
        runTest {
            val f = Fixture()
            val c = f.client(endpoint)

            c.getLatestBlockHeight(ServiceMode.UniqueTor)
            c.getLatestBlockHeight(ServiceMode.UniqueTor)

            assertEquals(2, f.created.size)
            assertTrue(f.created.all { it.disposed })
            assertEquals(0, c.cachedTorClients())
        }

    @Test
    fun dispose_frees_every_cached_client() =
        runTest {
            val f = Fixture()
            val c = f.client(endpoint)

            c.getLatestBlockHeight(ServiceMode.DefaultTor)
            c.getLatestBlockHeight(ServiceMode.Group("g"))
            c.dispose()

            assertTrue(f.created.all { it.disposed })
        }
}
