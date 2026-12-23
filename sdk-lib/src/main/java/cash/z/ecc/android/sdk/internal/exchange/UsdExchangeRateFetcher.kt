package cash.z.ecc.android.sdk.internal.exchange

import cash.z.ecc.android.sdk.internal.Twig
import cash.z.ecc.android.sdk.internal.model.LazyTorClient
import cash.z.ecc.android.sdk.model.FetchFiatCurrencyResult
import cash.z.ecc.android.sdk.model.FiatCurrencyConversion
import co.electriccoin.lightwallet.client.util.Disposable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.math.BigDecimal
import kotlin.time.Clock

/**
 * Fetches the ZEC/USD rate over Tor, retrying a failed attempt, all within [OVERALL_DEADLINE_MS].
 *
 * The deadline is enforced in the native call (an attempt gets what is left of it, at most
 * [ATTEMPT_DEADLINE_MS]): a blocking native call does not end when its coroutine is cancelled, so a
 * Kotlin-side timeout alone would not bound it.
 *
 * Starting Tor, when it has not started yet, comes first and is not counted in [OVERALL_DEADLINE_MS]:
 * it cannot be interrupted, and it has a limit of its own (60 s per bootstrap). A failed start is
 * reported at once, without the attempts.
 */
internal class UsdExchangeRateFetcher(
    private val isolatedTorClient: LazyTorClient,
    private val startTor: suspend () -> Unit = { isolatedTorClient.getOrCreate() },
    private val fetchRate: suspend (timeoutMs: Long) -> BigDecimal = { timeoutMs ->
        isolatedTorClient.getOrCreate().getExchangeRateUsd(timeoutMs)
    },
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Disposable {
    @Suppress("TooGenericExceptionCaught", "ReturnCount")
    suspend operator fun invoke(): FetchFiatCurrencyResult {
        try {
            startTor()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Twig.error(e) { "[USD] Fetch failed: Tor did not start" }
            return FetchFiatCurrencyResult.Error(e)
        }
        val start = nowMillis()
        val left = { OVERALL_DEADLINE_MS - (nowMillis() - start) }
        var backoff = INITIAL_BACKOFF_MS
        var lastError: Exception? = null
        var attempt = 0
        // Another attempt only if the deadline leaves room for it after the backoff.
        while (attempt < MAX_ATTEMPTS && (attempt == 0 || left() > backoff)) {
            if (attempt > 0) {
                delay(backoff)
                backoff *= 2
            }
            val remaining = left()
            // The delay can overrun the deadline (or the device sleep through it: this is wall time),
            // and the native call reads `<= 0` as "no deadline": no attempt then.
            if (remaining <= 0) break
            attempt++
            try {
                Twig.info { "[USD] Fetch start (attempt $attempt)" }
                val rate = fetchRate(minOf(ATTEMPT_DEADLINE_MS, remaining))
                Twig.debug { "[USD] Fetch success: $rate" }
                return FetchFiatCurrencyResult.Success(
                    currencyConversion =
                        FiatCurrencyConversion(
                            priceOfZec = rate.toDouble(),
                            timestamp = Clock.System.now()
                        )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Twig.warn(e) { "[USD] Fetch attempt $attempt failed" }
                lastError = e
            }
        }
        val error = lastError ?: IllegalStateException("Exchange rate deadline of $OVERALL_DEADLINE_MS ms passed")
        Twig.error(error) { "[USD] Fetch failed" }
        return FetchFiatCurrencyResult.Error(error)
    }

    override suspend fun dispose() {
        isolatedTorClient.dispose()
    }

    companion object {
        /** Attempts in all, the first included. The old retry never retried (the error returned at once). */
        const val MAX_ATTEMPTS = 3

        /** One attempt asks six exchanges in parallel over Tor; this cuts a stuck one. */
        const val ATTEMPT_DEADLINE_MS = 30_000L

        /** The whole fetch, retries and backoff included. */
        const val OVERALL_DEADLINE_MS = 60_000L

        const val INITIAL_BACKOFF_MS = 1_000L
    }
}
