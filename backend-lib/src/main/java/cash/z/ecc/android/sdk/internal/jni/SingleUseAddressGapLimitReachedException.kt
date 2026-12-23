package cash.z.ecc.android.sdk.internal.jni

import androidx.annotation.Keep

/**
 * Thrown across the JNI boundary by `getSingleUseTaddr` when the account has reached its gap limit of single-use
 * transparent addresses: earlier ones must be paid, and their payments confirmed, before another can be issued.
 * Every other failure of that call stays the generic [RuntimeException].
 *
 * This is a distinct type so that `sdk-lib` can surface a typed error instead of matching message text. It is
 * constructed from native code, which is why it must be kept: the class name and the `(String)` constructor
 * signature are part of the JNI contract with `throw_gap_limit_reached` in `lib.rs`, and are never referenced from
 * bytecode. Its message names neither an address nor an index.
 */
@Keep
class SingleUseAddressGapLimitReachedException(
    message: String
) : RuntimeException(message)
