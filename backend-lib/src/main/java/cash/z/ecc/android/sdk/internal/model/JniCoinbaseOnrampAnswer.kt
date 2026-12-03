package cash.z.ecc.android.sdk.internal.model

import androidx.annotation.Keep

/**
 * Serves as cross layer (Kotlin, Rust) communication class: the gateway's answer to a Coinbase Onramp
 * session request.
 *
 * @param refusal [REFUSAL_NONE] (0) for a session, otherwise the refusal code of the gateway's fixed answers
 *   (1 invalid address, 2 invalid request, 3 invalid signature, 4 unavailable, 5 rate limited, 6 upstream, 7 any
 *   other answer).
 * @param url the hosted Coinbase page to open, set only for a session.
 * @param expiresAt when the session token expires, in Unix seconds; 0 for a refusal.
 */
@Keep
class JniCoinbaseOnrampAnswer(
    val refusal: Int,
    val url: String?,
    val expiresAt: Long,
) {
    init {
        require((refusal == REFUSAL_NONE) == (url != null)) { "A session has a URL and a refusal has none" }
    }

    // The URL carries a single-use session token.
    override fun toString() = "JniCoinbaseOnrampAnswer(refusal=$refusal, url=${if (url == null) "null" else "***"})"

    companion object {
        /** The [refusal] code of a session (`ANSWER_SESSION` in the native library); refusals are 1 to 7. */
        const val REFUSAL_NONE = 0
    }
}
