package cash.z.ecc.android.sdk.onramp

/**
 * A preset amount for the hosted Coinbase page: [fiat] one of `USD`, `CAD`, `GBP`, `EUR`, and [amount] a decimal
 * with at most two fraction digits between 1 and 10000 (for example `"50"`). Checked when the request is created.
 */
@ExperimentalCoinbaseOnrampApi
data class CoinbaseOnrampPreset(
    val fiat: String,
    val amount: String,
)

/**
 * A signed Coinbase Onramp buy session request for an external transparent address of an account (the address of
 * the account's previous request while it is unfunded, otherwise the account's next one), from
 * [cash.z.ecc.android.sdk.Synchronizer.createCoinbaseOnrampBuyRequest]. Opaque: it carries the address and its
 * signature, so its [toString] shows neither. Send it once with [CoinbaseOnramp.requestBuySession], soon after it
 * was created: the gateway takes a signature for a few minutes only.
 */
@ExperimentalCoinbaseOnrampApi
class CoinbaseOnrampBuyRequest private constructor(
    internal val body: ByteArray,
) {
    override fun toString() = "CoinbaseOnrampBuyRequest(***)"

    /**
     * The body as the native library made it, for [cash.z.ecc.android.sdk.Synchronizer] implementations, which pass
     * it back to the native library to use the request's address again. It holds an address and its signature: never
     * log or display it.
     */
    @InternalCoinbaseOnrampApi
    val bodyText: String get() = body.toString(Charsets.UTF_8)

    companion object {
        /**
         * Wraps the request body the native library created. For [cash.z.ecc.android.sdk.Synchronizer]
         * implementations only; apps get requests from `Synchronizer.createCoinbaseOnrampBuyRequest`.
         */
        @InternalCoinbaseOnrampApi
        fun new(body: String): CoinbaseOnrampBuyRequest = CoinbaseOnrampBuyRequest(body.toByteArray(Charsets.UTF_8))
    }
}

/**
 * A Coinbase Onramp session: the hosted Coinbase page to open in the system browser (never a WebView), always
 * under `https://pay.coinbase.com/`. Its single-use session token expires at [expiresAtEpochSeconds] (about five
 * minutes). Completion is never reported here: the bought ZEC arrives on chain at the request's transparent
 * address.
 */
@ExperimentalCoinbaseOnrampApi
class CoinbaseOnrampSession internal constructor(
    val url: String,
    val expiresAtEpochSeconds: Long,
) {
    // The URL carries the session token.
    override fun toString() = "CoinbaseOnrampSession(url=***, expiresAtEpochSeconds=$expiresAtEpochSeconds)"
}

/**
 * Where Coinbase Onramp buying is offered, from the gateway: the ISO 3166-1 alpha-2 codes of [buyCountries], empty
 * when the feature is switched off remotely.
 */
@ExperimentalCoinbaseOnrampApi
data class CoinbaseOnrampAvailability(
    val buyCountries: Set<String>,
) {
    /** Whether buying is offered in [countryCode] (ISO 3166-1 alpha-2, any case). */
    fun offersBuy(countryCode: String): Boolean = countryCode.uppercase() in buyCountries
}

/**
 * Why a Coinbase Onramp call failed. Messages are fixed: none carries an address, a signature, a token or any
 * part of an answer.
 */
@ExperimentalCoinbaseOnrampApi
sealed class CoinbaseOnrampException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    /**
     * The gateway refused the request's signature or its timestamp. The usual cause is a device clock that is
     * more than a few minutes off: ask the user to check the date and time settings, then create a new request.
     */
    class InvalidSignature : CoinbaseOnrampException("The onramp request signature was refused; check the device time")

    /** The feature is switched off, not served by the gateway, or the gateway is busy. Try again later. */
    class Unavailable(
        cause: Throwable? = null
    ) : CoinbaseOnrampException("The onramp is unavailable", cause)

    /** A cap was reached. [retryAfterSeconds] is the gateway's `retry-after`, when it sent one. */
    class RateLimited(
        val retryAfterSeconds: Long?
    ) : CoinbaseOnrampException("Too many onramp requests")

    /** Coinbase answered with an error, or not in time. */
    class Upstream : CoinbaseOnrampException("Coinbase did not create the session")

    /** The gateway refused the request itself (address or body). Not expected from requests this SDK creates. */
    class Rejected : CoinbaseOnrampException("The onramp request was rejected")

    /**
     * The request could not be created: an unsupported preset, no fresh transparent address left within the
     * account's gap limit (or no chain tip yet), a spending key of another account, or a wallet database error.
     */
    class RequestNotCreated(
        cause: Throwable? = null
    ) : CoinbaseOnrampException("The onramp request could not be created", cause)

    /** The answer was not of the documented shape, or led anywhere but the hosted Coinbase page. */
    class MalformedAnswer(
        cause: Throwable? = null
    ) : CoinbaseOnrampException("The onramp answer was not understood", cause)
}
