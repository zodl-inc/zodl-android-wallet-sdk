package cash.z.ecc.android.sdk.onramp

/**
 * Marks the Coinbase Onramp ("Buy ZEC") API. It is behind an explicit opt-in while the feature is staged: an app
 * opts in only from the code path its own build-time feature flag enables.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "The Coinbase Onramp API is staged behind a feature flag. Opt in only where that flag is checked."
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY)
annotation class ExperimentalCoinbaseOnrampApi
