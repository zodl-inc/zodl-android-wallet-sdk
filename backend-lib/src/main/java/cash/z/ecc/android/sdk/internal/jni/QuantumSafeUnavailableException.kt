package cash.z.ecc.android.sdk.internal.jni

import androidx.annotation.Keep

/**
 * Thrown from native code by `provisionPqReceivers` and `getPqTransparentAddress` when a Quantum Safe condition does
 * not hold for the account; every other failure stays a plain [RuntimeException]. Kept because only
 * `throw_if_quantum_safe_unavailable` in `lib.rs` constructs it: its name and `(String)` constructor are JNI contract.
 */
@Keep
class QuantumSafeUnavailableException(
    message: String
) : RuntimeException(message)
