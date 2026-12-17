package cash.z.ecc.android.sdk.internal.jni

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The JNI bridge to the ZIP 317 fee constants held by librustzcash. Public only because the SDK modules that use it
 * are separate Gradle modules; it lives in the SDK's `internal.jni` package and is not a supported API. Apps read
 * these constants through `cash.z.ecc.android.sdk.model.Zip317`.
 *
 * Each call loads the native library first if needed, and runs the native call on [Dispatchers.Default], so it never
 * blocks the caller's dispatcher.
 */
object RustZip317 {
    /** The ZIP 317 marginal fee in zatoshis, as `zcash_primitives` defines it (`zip317::MARGINAL_FEE`). */
    suspend fun marginalFee(): Long {
        RustBackend.loadLibrary()
        return withContext(Dispatchers.Default) { getMarginalFee() }
    }

    /** The ZIP 317 minimum fee in zatoshis, as `zcash_primitives` defines it (`zip317::MINIMUM_FEE`). */
    suspend fun minimumFee(): Long {
        RustBackend.loadLibrary()
        return withContext(Dispatchers.Default) { getMinimumFee() }
    }

    /** The ZIP 317 grace actions, as `zcash_primitives` defines them (`zip317::GRACE_ACTIONS`). */
    suspend fun graceActions(): Int {
        RustBackend.loadLibrary()
        return withContext(Dispatchers.Default) { getGraceActions() }
    }

    @JvmStatic
    private external fun getMarginalFee(): Long

    @JvmStatic
    private external fun getMinimumFee(): Long

    @JvmStatic
    private external fun getGraceActions(): Int
}
