package co.electriccoin.lightwallet.client

/**
 * Marks the experimental post-quantum OHTTP API: the version 2 key-configuration envelope settings, the
 * post-quantum floor and the sender-context pool of the hybrid suite. It may change without a major release
 * until the post-quantum client is released.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "The post-quantum OHTTP API is experimental and may change. Opt in where the app enables it."
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
)
annotation class ExperimentalPostQuantumOhttp
