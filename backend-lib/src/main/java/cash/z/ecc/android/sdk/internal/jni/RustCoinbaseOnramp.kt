package cash.z.ecc.android.sdk.internal.jni

import cash.z.ecc.android.sdk.internal.model.JniCoinbaseOnrampAnswer

/**
 * The pure readers of the gateway's Coinbase Onramp answers (`coinbase_onramp.rs`). The native library must be
 * loaded ([RustBackend.loadLibrary]) before either is called. A thrown exception's message is fixed and never
 * carries any part of the answer.
 */
object RustCoinbaseOnramp {
    /** Reads the inner [status] and [body] of the answer to `POST /v1/session`. */
    @JvmStatic
    external fun readSessionAnswer(
        status: Int,
        body: ByteArray,
    ): JniCoinbaseOnrampAnswer

    /**
     * Reads the inner [status] and [body] of the answer to `GET /v1/availability` into the countries (ISO 3166-1
     * alpha-2) where buying is offered; empty when the feature is switched off.
     */
    @JvmStatic
    external fun readAvailability(
        status: Int,
        body: ByteArray,
    ): Array<String>
}
