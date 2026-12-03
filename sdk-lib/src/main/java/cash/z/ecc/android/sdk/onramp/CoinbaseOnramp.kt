package cash.z.ecc.android.sdk.onramp

import cash.z.ecc.android.sdk.internal.jni.RustBackend
import cash.z.ecc.android.sdk.internal.jni.RustCoinbaseOnramp
import cash.z.ecc.android.sdk.internal.model.JniCoinbaseOnrampAnswer
import co.electriccoin.lightwallet.client.InternalOhttpApi
import co.electriccoin.lightwallet.client.OhttpHttpClient
import kotlinx.coroutines.CancellationException

/**
 * The Coinbase Onramp ("Buy ZEC") calls to the gateway's onramp alias, through OHTTP only.
 *
 * The gateway mints the Coinbase session with its own credentials; the wallet sends a transparent address of its
 * own that has received no funds yet, proved by a signature with that address's key
 * ([cash.z.ecc.android.sdk.Synchronizer.createCoinbaseOnrampBuyRequest]).
 * The gateway sees the address and the optional preset amount, never the device IP. Coinbase, on the hosted page
 * the app then opens in the system browser, sees the user's IP, identity and payment method.
 *
 * Every call fails closed: when [client] cannot carry the alias (OHTTP off for mainnet, the gateway does not serve
 * the host, or the transport fails) it throws [CoinbaseOnrampException.Unavailable], and nothing goes out directly.
 * Nothing here logs.
 *
 * @param client a mainnet OHTTP client (in Tor mode, one over Tor).
 * @param aliasHost the host name of the onramp alias, injected by the app's build; the SDK carries none.
 */
@ExperimentalCoinbaseOnrampApi
class CoinbaseOnramp(
    private val client: OhttpHttpClient,
    private val aliasHost: String,
) {
    init {
        require(isHostName(aliasHost)) { "The onramp alias host is not a host name" }
    }

    /**
     * Where buying is offered. Combine it with the app's own build-time flag and the device's country: the entry
     * point shows only when all three allow it.
     *
     * @throws CoinbaseOnrampException.Unavailable when the alias cannot be reached
     * @throws CoinbaseOnrampException.MalformedAnswer when the answer is not a document of the documented shape
     */
    suspend fun availability(): CoinbaseOnrampAvailability {
        val response = send(OhttpHttpClient.Request(url = "https://$aliasHost$AVAILABILITY_PATH"))
        refusalOfAvailability(response)?.let { throw it }
        RustBackend.loadLibrary()
        // A pure native call: nothing to cancel, so `runCatching` takes every failure of it.
        val countries =
            runCatching { RustCoinbaseOnramp.readAvailability(response.status, response.body) }
                .getOrElse { throw CoinbaseOnrampException.MalformedAnswer(it) }
        return CoinbaseOnrampAvailability(countries.toSet())
    }

    /**
     * Sends [request] and returns the hosted page to open. Each request is sent once; a new attempt needs a new
     * request.
     *
     * @throws CoinbaseOnrampException one of its subclasses for every failure, notably
     *   [CoinbaseOnrampException.InvalidSignature] when the device clock is off
     */
    suspend fun requestBuySession(request: CoinbaseOnrampBuyRequest): CoinbaseOnrampSession {
        val response =
            send(
                OhttpHttpClient.Request(
                    url = "https://$aliasHost$SESSION_PATH",
                    method = "POST",
                    headers = listOf("content-type" to "application/json"),
                    body = request.body.copyOf(),
                )
            )
        RustBackend.loadLibrary()
        val answer =
            runCatching { RustCoinbaseOnramp.readSessionAnswer(response.status, response.body) }
                .getOrElse { throw CoinbaseOnrampException.MalformedAnswer(it) }
        return sessionOf(answer, response.headers)
    }

    // The transport fails in several ways (OHTTP refusals, timeouts, I/O); all are "unavailable" to a caller, and
    // only cancellation goes through as it is. Causes are not kept: nothing of the request can reach a log via them.
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    @OptIn(InternalOhttpApi::class)
    private suspend fun send(request: OhttpHttpClient.Request): OhttpHttpClient.Response {
        val response =
            try {
                if (client.isConfigured) client.executeForInjectedAlias(request) else null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        return response ?: throw CoinbaseOnrampException.Unavailable()
    }

    internal companion object {
        const val SESSION_PATH = "/v1/session"
        const val AVAILABILITY_PATH = "/v1/availability"

        private const val REFUSAL_INVALID_ADDRESS = 1
        private const val REFUSAL_INVALID_REQUEST = 2
        private const val REFUSAL_INVALID_SIGNATURE = 3
        private const val REFUSAL_UNAVAILABLE = 4
        private const val REFUSAL_RATE_LIMITED = 5
        private const val REFUSAL_UPSTREAM = 6
        private const val MAX_HOST_LENGTH = 253
        private const val MAX_RETRY_AFTER_DIGITS = 6
        private val HOST_LABEL = Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")

        /** A lower-case DNS host name with at least two labels, no port, no scheme. */
        fun isHostName(host: String): Boolean =
            host.length <= MAX_HOST_LENGTH &&
                host.split('.').let { labels -> labels.size >= 2 && labels.all { HOST_LABEL.matches(it) } }

        private const val HTTP_POLICY_DENIED = 403
        private const val HTTP_RATE_LIMITED = 429
        private const val HTTP_UNAVAILABLE = 503

        /** The refusal an availability answer that is not a 200 stands for, if it is one of the gateway's. */
        fun refusalOfAvailability(response: OhttpHttpClient.Response): CoinbaseOnrampException? =
            when (response.status) {
                HTTP_POLICY_DENIED, HTTP_UNAVAILABLE -> CoinbaseOnrampException.Unavailable()
                HTTP_RATE_LIMITED -> CoinbaseOnrampException.RateLimited(retryAfterSeconds(response.headers))
                else -> null
            }

        /** The session of [answer], or the exception of its refusal. */
        fun sessionOf(
            answer: JniCoinbaseOnrampAnswer,
            headers: List<Pair<String, String>>,
        ): CoinbaseOnrampSession {
            val url = answer.url
            if (answer.refusal == JniCoinbaseOnrampAnswer.REFUSAL_NONE && url != null) {
                return CoinbaseOnrampSession(url = url, expiresAtEpochSeconds = answer.expiresAt)
            }
            throw when (answer.refusal) {
                REFUSAL_INVALID_SIGNATURE -> CoinbaseOnrampException.InvalidSignature()
                REFUSAL_UNAVAILABLE -> CoinbaseOnrampException.Unavailable()
                REFUSAL_RATE_LIMITED -> CoinbaseOnrampException.RateLimited(retryAfterSeconds(headers))
                REFUSAL_UPSTREAM -> CoinbaseOnrampException.Upstream()
                REFUSAL_INVALID_ADDRESS, REFUSAL_INVALID_REQUEST -> CoinbaseOnrampException.Rejected()
                else -> CoinbaseOnrampException.MalformedAnswer()
            }
        }

        private fun retryAfterSeconds(headers: List<Pair<String, String>>): Long? {
            val value =
                headers.firstOrNull { it.first.equals("retry-after", ignoreCase = true) }?.second?.trim()
                    ?: return null
            val isSeconds = value.isNotEmpty() && value.length <= MAX_RETRY_AFTER_DIGITS && value.all { it in '0'..'9' }
            return if (isSeconds) value.toLong() else null
        }
    }
}
