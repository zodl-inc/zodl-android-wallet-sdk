package cash.z.ecc.android.sdk.internal.model

import co.electriccoin.lightwallet.client.CombinedWalletClient
import co.electriccoin.lightwallet.client.LightWalletClient
import co.electriccoin.lightwallet.client.PartialTorWalletClient
import co.electriccoin.lightwallet.client.PartialWalletClient
import co.electriccoin.lightwallet.client.ServiceMode
import co.electriccoin.lightwallet.client.model.BlockHeightUnsafe
import co.electriccoin.lightwallet.client.model.CompactBlockUnsafe
import co.electriccoin.lightwallet.client.model.GetAddressUtxosReplyUnsafe
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import co.electriccoin.lightwallet.client.model.RawTransactionUnsafe
import co.electriccoin.lightwallet.client.model.Response
import co.electriccoin.lightwallet.client.model.ShieldedProtocolEnum
import co.electriccoin.lightwallet.client.model.SubtreeRootUnsafe
import co.electriccoin.lightwallet.client.model.UninitializedTorClientException
import co.electriccoin.lightwallet.client.util.use
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Suppress("TooManyFunctions")
class CombinedWalletClientImpl private constructor(
    private val lightWalletClient: LightWalletClient,
    private val isolatedTorClient: LazyTorClient?,
    private val endpoint: LightWalletEndpoint,
    private val torStreamingClientFactory: (suspend () -> LightWalletClient)?,
    torWalletClientFactory: (suspend (shared: Boolean) -> PartialTorWalletClient)?,
    private val nowMillis: () -> Long,
) : CombinedWalletClient {
    /**
     * A cached Tor client of [ServiceMode.DefaultTor] or a [ServiceMode.Group]. [users] counts the calls
     * running on it: an entry that is evicted or fails while in use is disposed by the last of them.
     */
    private class Cached(
        val client: PartialTorWalletClient,
        val createdAt: Long
    ) {
        var users = 0
        var retired = false
    }

    private val cache = mutableMapOf<ServiceMode, Cached>()

    private val streamingCache = mutableMapOf<ServiceMode, LightWalletClient>()

    /** Serializes the direct calls, as before. Tor calls never take it. */
    private val semaphore = Mutex()

    /** Guards [cache] only: never held across a connect or a call. */
    private val cacheLock = Mutex()

    private val torClientFactory: suspend (Boolean) -> PartialTorWalletClient =
        torWalletClientFactory ?: { shared -> createTorWalletClient(shared) }

    override suspend fun dispose() {
        semaphore.withLock {
            lightWalletClient.dispose()
            isolatedTorClient?.dispose()
            val cached = cacheLock.withLock { cache.values.toList().also { cache.clear() } }
            cached.forEach { it.client.dispose() }
            streamingCache.forEach { (_, client) -> client.dispose() }
            streamingCache.clear()
        }
    }

    /**
     * Disposes the cached client of [serviceMode] (a [ServiceMode.Group] whose work is done, such as one
     * transaction's submission), so its connection and circuit do not outlive it. A call still running on
     * it finishes first.
     */
    override suspend fun closeGroup(serviceMode: ServiceMode) {
        val removed = cacheLock.withLock { cache.remove(serviceMode)?.let { retireLocked(it) } }
        removed?.dispose()
    }

    override suspend fun fetchTransaction(
        txId: ByteArray,
        serviceMode: ServiceMode
    ) = executeAsResponse(serviceMode) { fetchTransaction(txId) }

    override suspend fun getServerInfo(
        serviceMode: ServiceMode
    ) = executeAsResponse(serviceMode) { getServerInfo() }

    override suspend fun getLatestBlockHeight(
        serviceMode: ServiceMode
    ) = executeAsResponse(serviceMode) { getLatestBlockHeight() }

    override suspend fun submitTransaction(
        tx: ByteArray,
        serviceMode: ServiceMode
    ) = executeAsResponse(serviceMode) { submitTransaction(tx) }

    override suspend fun getTreeState(
        height: BlockHeightUnsafe,
        serviceMode: ServiceMode
    ) = executeAsResponse(serviceMode) { getTreeState(height) }

    override suspend fun checkSingleUseTransparentAddress(
        accountUuid: ByteArray,
        serviceMode: ServiceMode
    ): Response<String?> {
        require(serviceMode == ServiceMode.UniqueTor)
        return executeAsResponse(serviceMode) {
            require(this is PartialTorWalletClient)
            checkSingleUseTransparentAddress(accountUuid)
        }
    }

    override suspend fun fetchUtxosByAddress(
        accountUuid: ByteArray,
        address: String,
        serviceMode: ServiceMode
    ): Response<String?> {
        require(serviceMode == ServiceMode.UniqueTor)
        return executeAsResponse(serviceMode) {
            require(this is PartialTorWalletClient)
            fetchUtxosByAddress(accountUuid, address)
        }
    }

    override suspend fun fetchUtxos(
        tAddresses: List<String>,
        startHeight: BlockHeightUnsafe,
        serviceMode: ServiceMode
    ): Flow<Response<GetAddressUtxosReplyUnsafe>> =
        executeAsStream(serviceMode) { fetchUtxos(tAddresses, startHeight) }

    override suspend fun getBlockRange(
        heightRange: ClosedRange<BlockHeightUnsafe>,
        serviceMode: ServiceMode
    ): Flow<Response<CompactBlockUnsafe>> =
        executeAsStream(serviceMode) { getBlockRange(heightRange) }

    override suspend fun getTAddressTransactions(
        tAddress: String,
        blockHeightRange: ClosedRange<BlockHeightUnsafe>,
        serviceMode: ServiceMode
    ): Flow<Response<RawTransactionUnsafe>> =
        executeAsStream(serviceMode) { getTAddressTransactions(tAddress, blockHeightRange) }

    override suspend fun getSubtreeRoots(
        startIndex: UInt,
        shieldedProtocol: ShieldedProtocolEnum,
        maxEntries: UInt,
        serviceMode: ServiceMode
    ): Flow<Response<SubtreeRootUnsafe>> =
        executeAsStream(serviceMode) { getSubtreeRoots(startIndex, shieldedProtocol, maxEntries) }

    override suspend fun observeMempool(
        serviceMode: ServiceMode
    ): Flow<Response<RawTransactionUnsafe>> =
        executeAsStream(serviceMode) { observeMempool() }

    override fun reconnect() = lightWalletClient.reconnect()

    /**
     * Streaming calls exist only on [LightWalletClient]. In a Tor mode they go through
     * [torStreamingClientFactory] (OHTTP with the relay leg over Tor); an endpoint without one has no
     * Tor transport for streams, so the call fails instead of falling back to a direct connection.
     *
     * [ServiceMode.UniqueTor] gets a client of its own, made when the returned flow is collected and
     * disposed when that collection ends (completed, failed or cancelled): a flow that is never
     * collected never makes one, so nothing leaks.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend inline fun <T> executeAsStream(
        serviceMode: ServiceMode,
        crossinline block: suspend LightWalletClient.() -> Flow<Response<T>>
    ): Flow<Response<T>> =
        try {
            when (serviceMode) {
                ServiceMode.Direct -> {
                    semaphore.withLock { block(lightWalletClient) }
                }

                ServiceMode.UniqueTor -> {
                    flow {
                        val client =
                            try {
                                createTorStreamingClient()
                            } catch (e: UninitializedTorClientException) {
                                emit(Response.Failure.OverTor(cause = e))
                                return@flow
                            }
                        try {
                            emitAll(block(client))
                        } finally {
                            withContext(NonCancellable) { client.dispose() }
                        }
                    }
                }

                ServiceMode.DefaultTor,
                is ServiceMode.Group -> {
                    semaphore.withLock {
                        val client = streamingCache[serviceMode] ?: createTorStreamingClient()
                        streamingCache[serviceMode] = client
                        block(client)
                    }
                }
            }
        } catch (e: UninitializedTorClientException) {
            flowOf(Response.Failure.OverTor(cause = e))
        }

    @Suppress("TooGenericExceptionCaught", "ThrowsCount")
    private suspend fun createTorStreamingClient(): LightWalletClient {
        val factory =
            torStreamingClientFactory
                ?: throw UninitializedTorClientException(
                    IllegalStateException("No Tor transport for streaming calls to ${endpoint.host}")
                )
        return try {
            factory()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw UninitializedTorClientException(e)
        }
    }

    private suspend inline fun <T> executeAsResponse(
        serviceMode: ServiceMode,
        block: PartialWalletClient.() -> Response<T>
    ): Response<T> =
        try {
            execute(serviceMode, block)
        } catch (e: UninitializedTorClientException) {
            Response.Failure.OverTor(cause = e)
        }

    /**
     * Executes [block] against the client appropriate for [serviceMode]. [ServiceMode.Direct] uses the
     * shared [lightWalletClient] under [semaphore]. The Tor modes never wait for another call: their
     * client is looked up or stored under [cacheLock] only, and a connect or a call runs outside it, so
     * a slow Tor call (a stuck circuit, a long fetch) cannot hold up a submission.
     *
     * Privacy class, by mode: [ServiceMode.DefaultTor] is for calls that identify nothing of the
     * wallet (server info, probes) and uses the one connection they all share
     * ([TorClient.createSharedWalletClient]); [ServiceMode.Group] and [ServiceMode.UniqueTor] are
     * wallet-identifying and get an isolated connection of their own ([TorClient.createWalletClient]),
     * one per group or per call. A cached client is replaced after [CACHE_TTL_MILLIS].
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend inline fun <T> execute(
        serviceMode: ServiceMode,
        block: PartialWalletClient.() -> T
    ): T =
        when (serviceMode) {
            ServiceMode.Direct -> {
                semaphore.withLock { block(lightWalletClient) }
            }

            ServiceMode.UniqueTor -> {
                newTorWalletClient(shared = false).use { block(it) }
            }

            ServiceMode.DefaultTor,
            is ServiceMode.Group -> {
                val entry = acquire(serviceMode)
                try {
                    block(entry.client)
                } catch (e: Exception) {
                    // A failed client is not reused; the last call on it disposes it.
                    cacheLock.withLock {
                        if (cache[serviceMode] === entry) {
                            cache.remove(serviceMode)
                            entry.retired = true
                        }
                    }
                    throw e
                } finally {
                    release(entry)
                }
            }
        }

    /** The cached client of [serviceMode], created if there is none or it expired, marked in use. */
    private suspend fun acquire(serviceMode: ServiceMode): Cached {
        val expired = mutableListOf<PartialTorWalletClient>()
        val hit =
            cacheLock.withLock {
                evictExpiredLocked(expired)
                cache[serviceMode]?.also { it.users++ }
            }
        expired.disposeAll()
        if (hit != null) return hit
        // Connect outside the lock. Should another call have cached one meanwhile, that one is used.
        val created = newTorWalletClient(shared = serviceMode == ServiceMode.DefaultTor)
        val (entry, extra) =
            cacheLock.withLock {
                val existing = cache[serviceMode]
                if (existing != null) {
                    existing.users++
                    existing to created
                } else {
                    Cached(created, nowMillis()).also {
                        it.users++
                        cache[serviceMode] = it
                    } to null
                }
            }
        extra?.let { withContext(NonCancellable) { it.dispose() } }
        return entry
    }

    private suspend fun release(entry: Cached) {
        val dispose =
            cacheLock.withLock {
                entry.users--
                entry.retired && entry.users == 0
            }
        if (dispose) withContext(NonCancellable) { entry.client.dispose() }
    }

    /** Removes expired entries; those not in use go to [out] to be disposed outside the lock. */
    private fun evictExpiredLocked(out: MutableList<PartialTorWalletClient>) {
        val now = nowMillis()
        val iterator = cache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (now - entry.createdAt >= CACHE_TTL_MILLIS) {
                iterator.remove()
                retireLocked(entry)?.let { out += it }
            }
        }
    }

    /** Retires [entry]; returns its client if nobody uses it, to be disposed now. */
    private fun retireLocked(entry: Cached): PartialTorWalletClient? {
        entry.retired = true
        return entry.client.takeIf { entry.users == 0 }
    }

    private suspend fun List<PartialTorWalletClient>.disposeAll() =
        withContext(NonCancellable) { forEach { it.dispose() } }

    /** For the tests: the number of cached Tor clients. */
    internal suspend fun cachedTorClients(): Int = cacheLock.withLock { cache.size }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun newTorWalletClient(shared: Boolean): PartialTorWalletClient =
        try {
            torClientFactory(shared)
        } catch (e: CancellationException) {
            throw e
        } catch (e: UninitializedTorClientException) {
            throw e
        } catch (e: Exception) {
            throw UninitializedTorClientException(e)
        }

    @Suppress("TooGenericExceptionCaught", "ThrowsCount")
    private suspend fun createTorWalletClient(shared: Boolean): PartialTorWalletClient {
        val tor =
            try {
                isolatedTorClient?.getOrCreate()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw UninitializedTorClientException(e)
            } ?: throw UninitializedTorClientException(NullPointerException("torClient is null"))

        val url = "https://${endpoint.host}:${endpoint.port}"
        return try {
            if (shared) tor.createSharedWalletClient(url) else tor.createWalletClient(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw UninitializedTorClientException(e)
        }
    }

    companion object Factory {
        /**
         * @param torStreamingClientFactory creates a [LightWalletClient] for [endpoint] whose traffic
         * goes over Tor, used by the streaming calls in a Tor mode. Null when there is none (the
         * endpoint is not an OHTTP gateway, or Tor is unavailable): such calls then fail.
         */
        suspend fun new(
            endpoint: LightWalletEndpoint,
            lightWalletClient: LightWalletClient,
            isolatedTorClient: LazyTorClient?,
            torStreamingClientFactory: (suspend () -> LightWalletClient)? = null
        ) = CombinedWalletClientImpl(
            endpoint = endpoint,
            lightWalletClient = lightWalletClient,
            isolatedTorClient = isolatedTorClient,
            torStreamingClientFactory = torStreamingClientFactory,
            torWalletClientFactory = null,
            nowMillis = System::currentTimeMillis
        )

        /** For the tests: Tor clients from [torWalletClientFactory] (its argument: shared or not) and a clock. */
        internal fun forTests(
            endpoint: LightWalletEndpoint,
            lightWalletClient: LightWalletClient,
            torWalletClientFactory: suspend (shared: Boolean) -> PartialTorWalletClient,
            nowMillis: () -> Long = System::currentTimeMillis
        ) = CombinedWalletClientImpl(
            endpoint = endpoint,
            lightWalletClient = lightWalletClient,
            isolatedTorClient = null,
            torStreamingClientFactory = null,
            torWalletClientFactory = torWalletClientFactory,
            nowMillis = nowMillis
        )

        /**
         * How long a cached Tor client ([ServiceMode.DefaultTor], a [ServiceMode.Group]) is reused: then
         * a new one, on a new circuit, replaces it. Groups used to stay cached (and connected) for the life
         * of the client, one more for every transaction fetched or submitted.
         */
        const val CACHE_TTL_MILLIS: Long = 10 * 60 * 1000L
    }
}
