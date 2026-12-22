package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.model.Zatoshi
import io.ktor.client.HttpClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.seconds

internal class SaplingParamFetcher(
    private val saplingParamTool: SaplingParamTool,
    private val backend: TypesafeBackend,
    private val torHttpClientProvider: (suspend () -> HttpClient)? = null,
    // Used by a download that requires Tor, whether or not Tor is enabled globally.
    private val requiredTorHttpClientProvider: (suspend () -> HttpClient)? = null
) {
    private val mutex = Mutex()

    @Suppress("TooGenericExceptionCaught")
    suspend fun downloadIfNeeded() =
        mutex.withLock {
            try {
                val accounts = backend.getAccounts()
                val balances = backend.getWalletSummary()?.accountBalances.orEmpty()
                val needsSaplingParams =
                    accounts
                        .asSequence()
                        .map { it.accountUuid }
                        .any { accountUuid ->
                            val totalSaplingBalance = balances[accountUuid]?.sapling?.total ?: Zatoshi(0)
                            if (totalSaplingBalance > Zatoshi(0)) return@any true
                            val totalTransparentBalance = balances[accountUuid]?.unshielded ?: Zatoshi(0)
                            totalTransparentBalance > Zatoshi(0)
                        }

                if (needsSaplingParams) {
                    retryAndContinue {
                        saplingParamTool.torHttpClientProvider = torHttpClientProvider
                        saplingParamTool.ensureParams(saplingParamTool.properties.paramsDirectory)
                    }
                }
            } catch (e: Exception) {
                Twig.error(e) { "Caught exception while fetching sapling params." }
            }
        }

    /**
     * Downloads the missing params, throwing on failure. With [requireTor] they are fetched over Tor or not at all;
     * otherwise the wallet's global Tor setting applies.
     */
    suspend fun forceDownload(requireTor: Boolean = false) =
        mutex.withLock {
            val provider =
                if (requireTor) {
                    checkNotNull(requiredTorHttpClientProvider) { "Sapling params require Tor, which is unavailable" }
                } else {
                    torHttpClientProvider
                }
            retryAndRethrow {
                saplingParamTool.torHttpClientProvider = provider
                saplingParamTool.ensureParams(saplingParamTool.properties.paramsDirectory)
            }
        }

    private suspend inline fun retryAndContinue(block: () -> Unit) {
        var failedAttempts = 0
        while (failedAttempts < 2) {
            @Suppress("TooGenericExceptionCaught")
            try {
                block()
                return
            } catch (_: Throwable) {
                failedAttempts++
                if (failedAttempts == 2) return
                delay(10.seconds)
            }
        }
    }

    // Unlike retryAndContinue (best-effort background prefetch), this is called synchronously
    // right before proving/tx creation, so a download failure must propagate instead of letting
    // the caller proceed against missing/incomplete param files (see PRO-97, MOB-1674).
    private suspend inline fun retryAndRethrow(block: () -> Unit) {
        var failedAttempts = 0
        while (true) {
            @Suppress("TooGenericExceptionCaught")
            try {
                block()
                return
            } catch (e: Throwable) {
                failedAttempts++
                Twig.error(e) { "Caught exception while fetching sapling params (attempt $failedAttempts)." }
                if (failedAttempts >= 2) throw e
                delay(3.seconds)
            }
        }
    }
}
