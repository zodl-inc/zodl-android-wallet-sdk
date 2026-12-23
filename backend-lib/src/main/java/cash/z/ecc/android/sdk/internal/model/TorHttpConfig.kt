package cash.z.ecc.android.sdk.internal.model

import io.ktor.client.engine.HttpClientEngineConfig

class TorHttpConfig : HttpClientEngineConfig() {
    /**
     * Specifies the Tor client to use for this HTTP engine.
     */
    var tor: TorClient? = null

    /**
     * Specified the maximum number of times that a failed request should be retried.
     * Set this property to `0` to disable retries.
     */
    @Suppress("MagicNumber")
    var retryLimit: Int = 3

    /**
     * Overall deadline of one request in milliseconds, retries included, enforced inside the native
     * call ([TorClient.httpGet]). `<= 0` means none: only the Tor client's own per-phase timeouts,
     * which let a request run for minutes.
     */
    var timeoutMs: Long = DEFAULT_TIMEOUT_MS

    companion object {
        /** The default [timeoutMs]. */
        const val DEFAULT_TIMEOUT_MS: Long = 60_000L

        /**
         * The [timeoutMs] of a client that downloads the Sapling parameters (50 MB): one file, its
         * retry included. [DEFAULT_TIMEOUT_MS] is too short for that on a slow circuit.
         */
        const val SAPLING_PARAMS_TIMEOUT_MS: Long = 10 * 60 * 1000L
    }
}
