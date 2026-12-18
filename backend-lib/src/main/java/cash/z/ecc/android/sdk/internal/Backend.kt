@file:Suppress("LongParameterList")

package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.internal.model.JniAccount
import cash.z.ecc.android.sdk.internal.model.JniAccountKeyOverlap
import cash.z.ecc.android.sdk.internal.model.JniAccountUsk
import cash.z.ecc.android.sdk.internal.model.JniBlockMeta
import cash.z.ecc.android.sdk.internal.model.JniQuantumSafeConditions
import cash.z.ecc.android.sdk.internal.model.JniRewindResult
import cash.z.ecc.android.sdk.internal.model.JniScanRange
import cash.z.ecc.android.sdk.internal.model.JniScanSummary
import cash.z.ecc.android.sdk.internal.model.JniSingleUseTransparentAddress
import cash.z.ecc.android.sdk.internal.model.JniSubtreeRoot
import cash.z.ecc.android.sdk.internal.model.JniTransactionDataRequest
import cash.z.ecc.android.sdk.internal.model.JniWalletSummary
import cash.z.ecc.android.sdk.internal.model.ProposalUnsafe
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Contract defining the exposed capabilities of the Rust backend.
 * This is what welds the SDK to the Rust layer.
 * It is not documented because it is not intended to be used, directly.
 * Instead, use the synchronizer or one of its subcomponents.
 */
@Suppress("TooManyFunctions")
interface Backend {
    val networkId: Int

    val dataDbFile: File

    suspend fun initBlockMetaDb(): Int

    /**
     * @param sizeBound the transaction size bound the proposal must stay within, as
     * `TransactionSizeBound`'s backend encoding: `null` for consensus alone.
     */
    suspend fun proposeTransfer(
        accountUuid: ByteArray,
        to: String,
        value: Long,
        memo: ByteArray? = null,
        sizeBound: LongArray? = null
    ): ProposalUnsafe

    /**
     * Proposes migrating the account's entire Orchard balance into the Ironwood pool.
     *
     * @throws cash.z.ecc.android.sdk.internal.jni.ProposalRejectedException with reason
     * `transaction_too_large` if the sweep would spend too many notes to fit in a block, or, from
     * NU7, exceed a ZIP 218 shielded action limit of a block
     * @throws RuntimeException if NU6.3 is not active, if any Orchard note is not yet
     * spendable, or as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun proposeOrchardToIronwoodMigration(accountUuid: ByteArray): ProposalUnsafe

    /**
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun proposeTransferFromUri(
        accountUuid: ByteArray,
        uri: String,
        sizeBound: LongArray? = null
    ): ProposalUnsafe

    suspend fun proposeShielding(
        accountUuid: ByteArray,
        shieldingThreshold: Long,
        memo: ByteArray? = null,
        transparentReceiver: String? = null
    ): ProposalUnsafe?

    /**
     * Proposes sending the account's entire currently spendable shielded balance to [to], with
     * the ZIP 317 fee deducted from it. Notes that are not yet spendable are left in place.
     *
     * @throws RuntimeException if nothing is spendable or the spendable value does not cover
     * the fee, or as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun proposeSendMaxTransfer(
        accountUuid: ByteArray,
        to: String,
        memo: ByteArray? = null,
        sizeBound: LongArray? = null
    ): ProposalUnsafe

    /**
     * Creates and stores the transactions of [proposal], made for the account [accountUuid], with the keys [seed]
     * derives for that account: its spending key at the account's ZIP 32 index, and the post-quantum keys (ZIP 333)
     * of the post-quantum transparent coins the proposal spends. [seed] must be the seed the account was derived
     * from; the native side erases its copy before it returns and never logs it.
     *
     * @param discardOvk when `true`, the transactions are created with no outgoing viewing key,
     * so their outputs cannot be recovered by anyone holding the account's keys. Otherwise the
     * account's own OVK is used.
     * @param sizeBound the transaction size bound the proposal must stay within, as
     * `TransactionSizeBound`'s backend encoding: `null` for consensus alone.
     *
     * @throws cash.z.ecc.android.sdk.internal.jni.SeedSpendException when [seed] is not the account's, the account
     * records no seed derivation, or a post-quantum input cannot be signed
     * @throws RuntimeException as a common indicator of any other failure
     */
    suspend fun createProposedTransactions(
        proposal: ProposalUnsafe,
        accountUuid: ByteArray,
        seed: ByteArray,
        discardOvk: Boolean = false,
        sizeBound: LongArray? = null
    ): List<ByteArray>

    /**
     * Checks whether creating the transactions of [proposal] needs the Sapling parameters,
     * which is the case only when it spends or creates a Sapling note.
     *
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun proposalRequiresSaplingProofs(proposal: ProposalUnsafe): Boolean

    /**
     * Creates a partially-created (unsigned without proofs) transaction from the given proposal.
     *
     * Do not call this multiple times in parallel, or you will generate PCZT instances that, if
     * finalized, would double-spend the same notes.
     *
     * @return the partially created transaction in its serialized format.
     *
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun createPcztFromProposal(
        accountUuid: ByteArray,
        proposal: ProposalUnsafe,
        sizeBound: LongArray? = null
    ): ByteArray

    /**
     * Redacts information from the given PCZT that is unnecessary for the Signer role.
     *
     * @return the updated PCZT in its serialized format.
     *
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun redactPcztForSigner(pczt: ByteArray): ByteArray

    /**
     * Checks whether the caller needs to have downloaded the Sapling parameters.
     *
     * @return `true` if this PCZT requires Sapling proofs.
     *
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun pcztRequiresSaplingProofs(pczt: ByteArray): Boolean

    /**
     * Adds proofs to the given PCZT.
     *
     * @return the updated PCZT in its serialized format.
     *
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun addProofsToPczt(pczt: ByteArray): ByteArray

    /**
     * Takes a PCZT that has been separately proven and signed, finalizes it, and stores
     * it in the wallet.
     *
     * @return the txid of the completed transaction.
     *
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun extractAndStoreTxFromPczt(
        pcztWithProofs: ByteArray,
        pcztWithSignatures: ByteArray,
    ): ByteArray

    /**
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun decryptAndStoreTransaction(
        tx: ByteArray,
        minedHeight: Long?
    ): ByteArray

    /**
     * Sets up the internal structure of the data database.
     *
     * If `seed` is `null`, database migrations will be attempted without it.
     *
     * @return 0 if successful, 1 if the seed must be provided in order to execute the
     *         requested migrations, 2 if the provided seed is not relevant to any of the
     *         derived accounts in the wallet.
     *
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun initDataDb(seed: ByteArray?): Int

    /**
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun getAccounts(): List<JniAccount>

    /**
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun getAccountForUfvk(ufvk: String): JniAccount?

    /**
     * @return the account sharing an Orchard, Sapling or P2PKH incoming viewing key item with [ufvk],
     * with what importing [ufvk] would do to it, or `null` when importing it would add a new account.
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun findAccountKeyOverlap(ufvk: String): JniAccountKeyOverlap?

    /**
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun createAccount(
        accountName: String,
        keySource: String?,
        seed: ByteArray,
        treeState: ByteArray,
        recoverUntil: Long?,
    ): JniAccountUsk

    /**
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    @Suppress("LongParameterList")
    suspend fun importAccountUfvk(
        accountName: String,
        keySource: String?,
        ufvk: String,
        treeState: ByteArray,
        recoverUntil: Long?,
        purpose: Int,
        seedFingerprint: ByteArray?,
        zip32AccountIndex: Long?,
    ): JniAccount

    /**
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun isSeedRelevantToAnyDerivedAccounts(seed: ByteArray): Boolean

    /**
     * Deletes the specified account, and all transactions that exclusively involve it,
     * from the wallet database.
     *
     * WARNING: This is a destructive operation and may result in the permanent loss of
     * potentially important information that is not recoverable from chain data.
     *
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun deleteAccount(accountUuid: ByteArray): Boolean

    /**
     * Sets the human-readable name of the specified account, leaving its keys and all other
     * state unchanged.
     *
     * @throws RuntimeException as a common indicator of the operation failure, including when no
     * account with the given UUID exists
     */
    @Throws(RuntimeException::class)
    suspend fun setAccountName(
        accountUuid: ByteArray,
        name: String
    )

    fun isValidSaplingAddr(addr: String): Boolean

    fun isValidTransparentAddr(addr: String): Boolean

    fun isValidUnifiedAddr(addr: String): Boolean

    /**
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    fun isValidTexAddr(addr: String): Boolean

    /**
     * Returns `true` when [addr] is an address for this backend's network that the wallet pays through a
     * post-quantum (ZIP 333) P2SH output: a unified address with a post-quantum P2SH receiver and neither an Orchard
     * nor a Sapling receiver. Text that is not an address for the network returns `false` instead of throwing.
     *
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    fun isPqTransparentAddr(addr: String): Boolean

    /**
     * Returns `true` when [addr] is an address for this backend's network that can receive a memo, by core's
     * `ZcashAddress::can_receive_memo`: a Sapling address, or a unified address with a Sapling or an Orchard receiver.
     * Text that is not an address for the network returns `false` instead of throwing.
     *
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    fun canReceiveMemo(addr: String): Boolean

    @Throws(RuntimeException::class)
    suspend fun getCurrentAddress(accountUuid: ByteArray): String

    /**
     * @throws cash.z.ecc.android.sdk.internal.jni.SingleUseAddressGapLimitReachedException when the account has
     * reached its gap limit of single-use addresses
     * @throws RuntimeException as a common indicator of any other failure
     */
    @Throws(RuntimeException::class)
    suspend fun getSingleUseTransparentAddress(accountUuid: ByteArray): JniSingleUseTransparentAddress

    /**
     * Returns the conditions for the move to a post-quantum (Quantum Safe) address to be available for the account:
     * whether it is derived from the wallet's seed, and whether NU8 is active at the block after the wallet's chain
     * tip.
     *
     * @throws RuntimeException when the account is not in the wallet, or the wallet cannot be read
     */
    @Throws(RuntimeException::class)
    suspend fun getQuantumSafeConditions(accountUuid: ByteArray): JniQuantumSafeConditions

    /**
     * Stores the account's post-quantum receivers that the wallet lacks, derived from [seed] under ZIP 333. They are
     * stored atomically: a failed call stores nothing. Calling it again is harmless. [seed] must be the seed the
     * account was derived from; the native side erases its copy before it returns and never logs it.
     *
     * @throws cash.z.ecc.android.sdk.internal.jni.QuantumSafeUnavailableException when a Quantum Safe condition does
     * not hold for the account (see [getQuantumSafeConditions])
     * @throws RuntimeException when the account is not in the wallet, [seed] is not the account's, or the wallet
     * cannot be read or written
     */
    @Throws(RuntimeException::class)
    suspend fun provisionPqReceivers(
        accountUuid: ByteArray,
        seed: ByteArray
    )

    /**
     * Returns the account's most recently issued post-quantum-only unified address, issuing the first one from its
     * stored receivers when none is issued yet, or `null` when [provisionPqReceivers] has not stored them.
     *
     * @throws cash.z.ecc.android.sdk.internal.jni.QuantumSafeUnavailableException when a Quantum Safe condition does
     * not hold for the account (see [getQuantumSafeConditions])
     * @throws RuntimeException when the account is not in the wallet, or the wallet cannot be read or written
     */
    @Throws(RuntimeException::class)
    suspend fun getPqTransparentAddress(accountUuid: ByteArray): String?

    /**
     * Proposes moving funds of the account to its own post-quantum address in one transaction, the fee taken from
     * the payment. [draws] holds one draw per source pool as [cash.z.ecc.android.sdk.internal.model.JniPqMoveDraws]
     * describes.
     *
     * @throws cash.z.ecc.android.sdk.internal.jni.PqMoveRejectedException when the move is refused for one of its
     * reasons
     * @throws RuntimeException when the account is not in the wallet, [draws] are malformed, or the wallet cannot be
     * read
     */
    @Throws(RuntimeException::class)
    suspend fun proposePqMove(
        accountUuid: ByteArray,
        draws: LongArray
    ): ProposalUnsafe

    /**
     * Returns the fee in zatoshis that [proposePqMove] would charge for the same arguments, also when that fee would
     * leave nothing to arrive.
     *
     * @throws cash.z.ecc.android.sdk.internal.jni.PqMoveRejectedException when the move is refused for one of its
     * reasons
     * @throws RuntimeException when the account is not in the wallet, [draws] are malformed, or the wallet cannot be
     * read
     */
    @Throws(RuntimeException::class)
    suspend fun getPqMoveFee(
        accountUuid: ByteArray,
        draws: LongArray
    ): Long

    @Throws(RuntimeException::class)
    suspend fun getNextAvailableAddress(
        accountUuid: ByteArray,
        receiverFlags: Int
    ): String

    /**
     * Returns the signed `POST /v1/session` body of a Coinbase Onramp buy session for an external transparent
     * address of the account, signed with that address's key. [fiat] and [amount] are both null or both set.
     * [previous] is null or the body of the account's last request, whose address is used again while it has
     * received no funds; otherwise the call takes a new address. Every call takes a new partner reference.
     */
    @Throws(RuntimeException::class)
    suspend fun createCoinbaseOnrampBuyRequest(
        accountUuid: ByteArray,
        unifiedSpendingKey: ByteArray,
        fiat: String?,
        amount: String?,
        previous: String?
    ): String = throw UnsupportedOperationException("Coinbase Onramp is not supported by this backend")

    fun getTransparentReceiver(ua: String): String?

    fun getSaplingReceiver(ua: String): String?

    suspend fun listTransparentReceivers(accountUuid: ByteArray): List<String>

    /**
     * @throws IllegalArgumentException if [height] is outside the valid UInt range.
     */
    fun getBranchIdForHeight(height: Long): Long

    /**
     * @throws RuntimeException as a common indicator of the operation failure
     * @throws IllegalArgumentException if [outputIndex] is negative.
     */
    @Throws(RuntimeException::class)
    suspend fun getMemoAsUtf8(
        txId: ByteArray,
        protocol: Int,
        outputIndex: Int
    ): String?

    /**
     * @throws RuntimeException as a common indicator of the operation failure
     * @throws IllegalArgumentException if [height] is outside the valid UInt range.
     */
    @Throws(RuntimeException::class)
    suspend fun rewindToHeight(height: Long): JniRewindResult

    /**
     * Truncates the data database to the specified chain state.
     *
     * In contrast to [rewindToHeight], this method allows the caller to truncate the wallet
     * database to a precise height by providing additional chain state information needed for
     * note commitment tree maintenance after the truncation.
     *
     * @param chainState protobuf-encoded TreeState at the height to truncate to.
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun truncateToChainState(chainState: ByteArray)

    /**
     * @throws RuntimeException as a common indicator of the operation failure
     * @throws IllegalArgumentException if [saplingStartIndex], [orchardStartIndex], or
     *         [ironwoodStartIndex] is negative.
     */
    @Throws(RuntimeException::class)
    @Suppress("LongParameterList")
    suspend fun putSubtreeRoots(
        saplingStartIndex: Long,
        saplingRoots: List<JniSubtreeRoot>,
        orchardStartIndex: Long,
        orchardRoots: List<JniSubtreeRoot>,
        ironwoodStartIndex: Long,
        ironwoodRoots: List<JniSubtreeRoot>,
    )

    /**
     * @throws RuntimeException as a common indicator of the operation failure
     * @throws IllegalArgumentException if [height] is outside the valid UInt range.
     */
    @Throws(RuntimeException::class)
    suspend fun updateChainTip(height: Long)

    /**
     * Returns the height to which the wallet has been fully scanned.
     *
     * This is the height for which the wallet has fully trial-decrypted this and all
     * preceding blocks above the wallet's birthday height.
     *
     * @return The height to which the wallet has been fully scanned, or Null if no blocks have been scanned.
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun getFullyScannedHeight(): Long?

    /**
     * Returns the maximum height that the wallet has scanned.
     *
     * If the wallet is fully synced, this will be equivalent to `getFullyScannedHeight`;
     * otherwise the maximal scanned height is likely to be greater than the fully scanned
     * height due to the fact that out-of-order scanning can leave gaps.
     *
     * @return The maximum height that the wallet has scanned, or Null if no blocks have been scanned.
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun getMaxScannedHeight(): Long?

    /**
     * The chain tip the wallet itself knows: the end of its scan queue, which its synchronizer sets from the server
     * it syncs with. It can be ahead of [getMaxScannedHeight].
     *
     * @return The wallet's chain tip, or Null if it has none yet.
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun getChainTipHeight(): Long? = null

    /**
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun getWalletSummary(): JniWalletSummary?

    /**
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun suggestScanRanges(): List<JniScanRange>

    /**
     * @throws RuntimeException as a common indicator of the operation failure
     * @throws IllegalArgumentException if [fromHeight] is outside the valid UInt range, or if
     *         [limit] is negative.
     */
    @Throws(RuntimeException::class)
    suspend fun scanBlocks(
        fromHeight: Long,
        fromState: ByteArray,
        limit: Long
    ): JniScanSummary

    /**
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun transactionDataRequests(): List<JniTransactionDataRequest>

    /**
     * The positions of [txs], mined at [minedHeights] ([cash.z.ecc.android.sdk.internal.model.JniMinedHeight.MEMPOOL]
     * for a transaction in the mempool), in the order a post-quantum history response must be stored in: by
     * increasing height, and within one block each transaction after the transactions whose outputs it spends.
     *
     * @throws RuntimeException if the two arrays differ in length, a height is invalid, or a transaction does not parse
     */
    @Throws(RuntimeException::class)
    suspend fun orderTransactionsForStorage(
        txs: List<ByteArray>,
        minedHeights: LongArray
    ): IntArray

    /**
     * Records that the post-quantum history request for [lookupAddress] over the blocks from [startHeight] up to but
     * excluding [endHeight] has been evaluated, with its whole response stored in [orderTransactionsForStorage] order.
     *
     * @return whether the request was still pending and its progress recorded
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun notifyPqHistoryChecked(
        lookupAddress: String,
        startHeight: Long,
        endHeight: Long
    ): Boolean

    /**
     * This function calls `check_witnesses` and `queue_rescans` from the underlying librustzcash internally. This
     * method is intended for repairing wallets that broke due to bugs in `shardtree`.
     *
     * `check_witnesses`: It attempts to construct a witness for each note belonging to the wallet that is believed by
     * the wallet to currently be spendable, and returns a vector of the ranges that must be
     * rescanned in order to correct missing witness data.
     *
     * `queue_rescans`: Updates the scan queue by inserting scan ranges for the given range of block heights, with
     * the specified scanning priority.
     *
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun fixWitnesses()

    /**
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun writeBlockMetadata(blockMetadata: List<JniBlockMeta>)

    /**
     * @return The latest height in the CompactBlock cache metadata DB, or Null if no blocks have been cached.
     */
    suspend fun getLatestCacheHeight(): Long?

    /**
     * @throws IllegalArgumentException if [height] is outside the valid UInt range.
     */
    suspend fun findBlockMetadata(height: Long): JniBlockMeta?

    /**
     * @throws IllegalArgumentException if [height] is outside the valid UInt range.
     */
    suspend fun rewindBlockMetadataToHeight(height: Long)

    suspend fun getTotalTransparentBalance(address: String): Long

    /**
     * @throws RuntimeException as a common indicator of the operation failure
     * @throws IllegalArgumentException if [index] is negative, or if [height] is outside the
     *         valid UInt range.
     */
    @Suppress("LongParameterList")
    @Throws(RuntimeException::class)
    suspend fun putUtxo(
        txId: ByteArray,
        index: Int,
        script: ByteArray,
        value: Long,
        height: Long
    )

    /**
     * @throws RuntimeException as a common indicator of the operation failure
     */
    @Throws(RuntimeException::class)
    suspend fun setTransactionStatus(
        txId: ByteArray,
        status: Long,
    )

    /**
     * Marks the transaction with [txId] as trusted or untrusted (ZIP 315). The outputs of a
     * trusted transaction become spendable after the trusted number of confirmations (3) instead
     * of the untrusted one (10), even though the wallet did not create the transaction. The
     * transaction must already be stored, e.g. by [decryptAndStoreTransaction], which stores
     * nothing for a transaction that does not involve this wallet.
     *
     * @throws RuntimeException as a common indicator of the operation failure, including when the
     * transaction is not found among this wallet's stored transactions; a stored transaction whose
     * raw bytes the wallet does not hold also counts as not found
     */
    @Throws(RuntimeException::class)
    suspend fun setTransactionTrust(
        txId: ByteArray,
        trusted: Boolean,
    )

    //
    // Helper Functions
    //

    suspend fun <T> withWallet(
        block: suspend (dataDbFile: File, networkId: Int) -> T
    ) = withContext(SdkDispatchers.DATABASE_IO) {
        block(dataDbFile, networkId)
    }
}
