package cash.z.ecc.android.sdk.internal.jni

import androidx.annotation.Keep

/**
 * Thrown across the JNI boundary by `provisionPqReceivers` and `getPqTransparentAddress` when a Quantum Safe
 * condition does not hold for the account: it is not derived from the wallet's seed, NU8 is not active at the block
 * after the wallet's chain tip, or the network is mainnet. Every other failure of those calls stays the generic
 * [RuntimeException].
 *
 * This is a distinct type so that `sdk-lib` can report the move as not available instead of matching message text.
 * It is constructed only from native code, which is why it must be kept: no bytecode calls its constructor, and the
 * class name and the `(String)` constructor signature are part of the JNI contract with
 * `throw_if_quantum_safe_unavailable` in `lib.rs`. Its message names no key, receiver or address.
 */
@Keep
class QuantumSafeUnavailableException(
    message: String
) : RuntimeException(message)
