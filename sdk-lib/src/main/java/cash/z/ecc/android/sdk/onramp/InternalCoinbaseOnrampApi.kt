package cash.z.ecc.android.sdk.onramp

/**
 * Marks the parts of the Coinbase Onramp API that only [cash.z.ecc.android.sdk.Synchronizer] implementations may
 * use: wrapping the request body the native library created, and reading it back. Apps get requests from
 * `Synchronizer.createCoinbaseOnrampBuyRequest` and never see their content.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Internal to Synchronizer implementations; apps use Synchronizer.createCoinbaseOnrampBuyRequest."
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY)
annotation class InternalCoinbaseOnrampApi
