package cash.z.ecc.android.sdk.internal.jni

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Internal bridge for the ZIP 317 fees computed by librustzcash. */
object RustZip317 {
    /**
     * The ZIP 317 marginal fee in zatoshis for a transaction expected to be mined at [targetHeight] on the network
     * [networkId], as `zcash_primitives` computes it. Loads the native library first if needed. The native call runs
     * on [Dispatchers.Default], so this never blocks the caller's dispatcher.
     */
    @Throws(RuntimeException::class)
    suspend fun marginalFee(
        networkId: Int,
        targetHeight: Long
    ): Long {
        RustBackend.loadLibrary()
        return withContext(Dispatchers.Default) { getMarginalFee(networkId, targetHeight) }
    }

    /**
     * The ZIP 317 minimum fee in zatoshis for a transaction expected to be mined at [targetHeight] on the network
     * [networkId]: the marginal fee times the grace actions, as `zcash_primitives` computes it. Loads the native
     * library first if needed. The native call runs on [Dispatchers.Default].
     */
    @Throws(RuntimeException::class)
    suspend fun minimumFee(
        networkId: Int,
        targetHeight: Long
    ): Long {
        RustBackend.loadLibrary()
        return withContext(Dispatchers.Default) { getMinimumFee(networkId, targetHeight) }
    }

    /**
     * The ZIP 317 grace actions, as `zcash_primitives` defines them (`zip317::GRACE_ACTIONS`): the logical actions the
     * minimum fee covers. The same at every height. Loads the native library first if needed. The native call runs on
     * [Dispatchers.Default].
     */
    @Throws(RuntimeException::class)
    suspend fun graceActions(): Int {
        RustBackend.loadLibrary()
        return withContext(Dispatchers.Default) { getGraceActions() }
    }

    /**
     * The ZIP 317 fee in zatoshis of a transaction expected to be mined at [targetHeight] on the network [networkId]
     * that spends one coin of a post-quantum transparent address with a single-key (Bonsai) body, in full, to one
     * transparent address. The input size and the fee are librustzcash's. Loads the native library first if needed.
     * The native call runs on [Dispatchers.Default].
     */
    @Throws(RuntimeException::class)
    suspend fun tpqCoinSpendFee(
        networkId: Int,
        targetHeight: Long
    ): Long {
        RustBackend.loadLibrary()
        return withContext(Dispatchers.Default) { getTPQCoinSpendFee(networkId, targetHeight) }
    }

    @JvmStatic
    @Throws(RuntimeException::class)
    private external fun getMarginalFee(
        networkId: Int,
        targetHeight: Long
    ): Long

    @JvmStatic
    @Throws(RuntimeException::class)
    private external fun getMinimumFee(
        networkId: Int,
        targetHeight: Long
    ): Long

    @JvmStatic
    @Throws(RuntimeException::class)
    private external fun getTPQCoinSpendFee(
        networkId: Int,
        targetHeight: Long
    ): Long

    @JvmStatic
    @Throws(RuntimeException::class)
    private external fun getGraceActions(): Int
}
