@file:Suppress("UnusedPrivateMember")

package cash.z.ecc.android.sdk.exception

import cash.z.ecc.android.sdk.internal.SaplingParameters
import cash.z.ecc.android.sdk.internal.db.DatabaseCoordinator
import cash.z.ecc.android.sdk.internal.model.Checkpoint
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.SizeBoundViolation
import cash.z.ecc.android.sdk.model.TransactionPool
import cash.z.ecc.android.sdk.model.ZcashNetwork
import co.electriccoin.lightwallet.client.model.BlockHeightUnsafe

// TODO [#1484]: Validate and standardize SDK exceptions
// TODO [#1484]: https://github.com/Electric-Coin-Company/zcash-android-wallet-sdk/issues/1484

/**
 * Marker for all custom exceptions from the SDK. Making it an interface would result in more typing
 * so it's a supertype, instead.
 */
open class SdkException(
    message: String,
    cause: Throwable?
) : RuntimeException(message, cause)

/**
 * Exceptions thrown in the Rust layer as [RuntimeException] that the Kotlin layer translates to a more detailed ones.
 * It's important for the SDK to provide helpful messages whenever these errors are encountered.
 */
sealed class RustLayerException(
    message: String,
    cause: Throwable? = null
) : SdkException(message, cause) {
    class GetAddressException(
        cause: Throwable
    ) : RustLayerException(
            "Error while requesting the current address from the Rust layer over JNI. This might mean that the SDK is" +
                " not yet correctly set up.",
            cause
        )

    /**
     * The account has reached its gap limit of single-use transparent addresses, so
     * `Synchronizer.getSingleUseTransparentAddress` cannot issue another one yet. Reservations never expire: an unpaid
     * single-use address keeps counting toward the limit, and a paid one frees its place only after its payment has
     * 100 confirmations. The app can tell the user to wait for earlier deposits to confirm. Every other failure of
     * that call is a [GetAddressException].
     */
    class SingleUseAddressGapLimitReachedException(
        cause: Throwable
    ) : RustLayerException(
            "The account has reached its gap limit of single-use addresses; earlier ones must be paid and confirmed " +
                "before another can be issued.",
            cause
        )

    /**
     * `Synchronizer.getQuantumSafeConditions` could not read the conditions: the account is not in the wallet, or
     * the wallet cannot be read.
     */
    class QuantumSafeConditionsException(
        cause: Throwable
    ) : RustLayerException(
            "Error while reading the Quantum Safe conditions of an account from the Rust layer over JNI.",
            cause
        )

    /**
     * `Synchronizer.provisionTPQReceivers` could not store the account's post-quantum receivers after the move was
     * found available for the account: the seed is not the one the account was derived from, or the wallet failed
     * while the receivers were stored. An account the wallet does not know is reported as not available instead.
     * Nothing was stored. The message and the cause carry no seed or key material.
     */
    class ProvisionTPQReceiversException(
        cause: Throwable
    ) : RustLayerException(
            "Error while storing the post-quantum receivers of an account through the Rust layer over JNI.",
            cause
        )

    class GetFullyScannedHeight(
        cause: Throwable
    ) : RustLayerException(
            "Error while requesting the fully scanned height from the Rust layer over JNI. This might mean that the " +
                "SDK is not yet correctly set up.",
            cause
        )

    class GetMaxScannedHeight(
        cause: Throwable
    ) : RustLayerException(
            "Error while requesting the max scanned height from the Rust layer over JNI. This might mean that the SDK" +
                " is not yet correctly set up.",
            cause
        )
}

/**
 * Potentially user-facing exceptions that occur while processing compact blocks.
 */
sealed class CompactBlockProcessorException(
    message: String,
    cause: Throwable? = null
) : SdkException(message, cause) {
    class DataDbMissing(
        path: String
    ) : CompactBlockProcessorException(
            "No data db file found at path $path. Verify " +
                "that the data DB has been initialized via `rustBackend.initDataDb(path)`"
        )

    open class ConfigurationException(
        message: String,
        cause: Throwable?
    ) : CompactBlockProcessorException(message, cause)

    class FileInsteadOfPath(
        fileName: String
    ) : ConfigurationException(
            "Invalid Path: the given path appears to be a" +
                " file name instead of a path: $fileName. The RustBackend expects the absolutePath to the database " +
                "rather than just the database filename because Rust does not access the app Context." +
                " So pass in context.getDatabasePath(dbFileName).absolutePath instead of just dbFileName alone.",
            null
        )

    class FailedReorgRepair(
        message: String
    ) : CompactBlockProcessorException(message)

    data object NoAccount : CompactBlockProcessorException(
        "Attempting to scan without an account. This is probably a setup error or a race condition."
    ) {
        private fun readResolve(): Any = NoAccount
    }

    class FailedSynchronizationException(
        message: String,
        cause: Throwable
    ) : CompactBlockProcessorException(
            "Common error while running the block synchronization. This is typically caused by a failed underlying " +
                "synchronization operation. See failure description: $message OR the root cause: $cause",
            cause
        )

    class FailedDownloadException(
        cause: Throwable? = null
    ) : CompactBlockProcessorException(
            "Error while downloading blocks. This most likely means the server is down or slow to respond. " +
                "See logs for details.",
            cause
        )

    class FailedScanException(
        cause: Throwable? = null
    ) : CompactBlockProcessorException(
            "Error while scanning blocks. This most likely means a problem with locally persisted data. " +
                "See logs for details.",
            cause
        )

    class FailedDeleteException(
        cause: Throwable? = null
    ) : CompactBlockProcessorException(
            "Error while deleting block files. This most likely means the data are not persisted correctly." +
                " See logs for details.",
            cause
        )

    open class EnhanceTransactionError(
        message: String,
        val height: BlockHeight?,
        cause: Throwable
    ) : CompactBlockProcessorException(message, cause) {
        class EnhanceTxDownloadError(
            cause: Throwable
        ) : EnhanceTransactionError(
                "Error while attempting to download a transaction to enhance",
                null,
                cause
            )

        class EnhanceTxDecryptError(
            height: BlockHeight?,
            cause: Throwable
        ) : EnhanceTransactionError(
                "Error while attempting to decrypt and store a transaction to enhance",
                height,
                cause
            )

        class EnhanceTxSetStatusError(
            cause: Throwable
        ) : EnhanceTransactionError(
                "Error while attempting to set status of a transaction to the Rust backend",
                null,
                cause
            )

        class EnhanceTxDataRequestsError(
            cause: Throwable
        ) : EnhanceTransactionError(
                "Error while attempting to request transactions data from the Rust backend",
                null,
                cause
            )
    }

    /**
     * The client and the server disagree about which network they are on.
     *
     * [clientNetwork] and [serverNetwork] are exposed so that callers can present the mismatch
     * without parsing [message], whose wording is not part of the API contract.
     */
    class MismatchedNetwork(
        val clientNetwork: String?,
        val serverNetwork: String?
    ) : CompactBlockProcessorException(
            "Incompatible server: this client expects a server using $clientNetwork but it was $serverNetwork! Try " +
                "updating the client or switching servers."
        )

    /**
     * The client and the server disagree about the active consensus branch, so sync cannot make
     * progress. Either side may be the stale one: the client may predate a network upgrade the
     * server has already activated, or the server may be running an older release than the client.
     *
     * [clientBranchId] and [serverBranchId] are lowercase hex branch IDs (for example `5437f330`),
     * exposed so that callers can present the mismatch without parsing [message], whose wording is
     * not part of the API contract. They are opaque unordered constants and cannot be compared to
     * decide which side is behind.
     */
    class MismatchedConsensusBranch(
        val clientBranchId: String,
        val serverBranchId: String
    ) : CompactBlockProcessorException(
            message =
                "Incompatible server: this client expects a consensus branch $clientBranchId but it " +
                    "was $serverBranchId! Try updating the client or switching servers."
        )

    /**
     * The client and the server disagree about the Sapling activation height.
     *
     * [clientHeight] and [serverHeight] are exposed so that callers can present the mismatch
     * without parsing [message], whose wording is not part of the API contract.
     */
    class MismatchedSaplingActivationHeight(
        val clientHeight: Long,
        val serverHeight: Long
    ) : CompactBlockProcessorException(
            message =
                "Incompatible server: this client expects a sapling activation height $clientHeight but it " +
                    "was $serverHeight! Try updating the client or switching servers."
        )

    class BadBlockHeight(
        serverBlockHeight: BlockHeightUnsafe
    ) : CompactBlockProcessorException(
            "The server returned a block height of $serverBlockHeight which is not valid."
        )
}

/**
 * Exceptions related to the wallet's birthday.
 */
sealed class BirthdayException(
    message: String,
    cause: Throwable? = null
) : SdkException(message, cause) {
    class MissingBirthdayFilesException(
        directory: String
    ) : BirthdayException(
            "Cannot initialize wallet because no birthday files were found in the $directory directory."
        )

    class ExactBirthdayNotFoundException internal constructor(
        birthday: BlockHeight,
        nearestMatch: Checkpoint? = null
    ) : BirthdayException(
            "Unable to find birthday that exactly matches $birthday.${
                if (nearestMatch != null) {
                    " An exact match was request but the nearest match found was ${nearestMatch.height}."
                } else {
                    ""
                }
            }"
        )

    class BirthdayFileNotFoundException(
        directory: String,
        height: BlockHeight?
    ) : BirthdayException(
            "Unable to find birthday file for $height verify that $directory/$height.json exists."
        )

    class MalformattedBirthdayFilesException(
        directory: String,
        file: String,
        cause: Throwable?
    ) : BirthdayException(
            "Failed to parse file $directory/$file verify that it is formatted as #####.json, " +
                "where the first portion is an Int representing the height of the tree contained in the file",
            cause
        )
}

/**
 * Exceptions thrown by the initializer.
 */
sealed class InitializeException(
    message: String,
    cause: Throwable? = null
) : SdkException(message, cause) {
    object NoAccountLoaded : InitializeException(
        "No Account loaded"
    )

    data object SeedRequired : InitializeException(
        "A pending database migration requires the wallet's seed. Call this initialization " +
            "method again with the seed."
    ) {
        private fun readResolve(): Any = SeedRequired
    }

    data object SeedNotRelevant : InitializeException(
        "The provided seed is not relevant to any of the derived accounts in the wallet database."
    ) {
        private fun readResolve(): Any = SeedNotRelevant
    }

    class GetAccountsException(
        cause: Throwable?
    ) : InitializeException(
            "Failed to get accounts due to: ${cause?.message}",
            cause
        )

    /**
     * Thrown when creating a new account fails. The message is fixed and never contains the cause's
     * message, which may echo key material; the failure is chained as the [cause].
     */
    class CreateAccountException(
        cause: Throwable?
    ) : InitializeException(
            "Failed to create new account.",
            cause
        )

    /**
     * Thrown when importing an account from a UFVK fails for a reason other than those of
     * [ImportAccountCheckpointsNotReadyException] and [ImportAccountCollisionException]. The message
     * is fixed and never contains the key or the cause's message, which may echo key material; the
     * failure is chained as the [cause].
     */
    class ImportAccountException(
        cause: Throwable?
    ) : InitializeException(
            "Failed to import new account based on UFVK.",
            cause
        )

    /**
     * Thrown by `Synchronizer.renameAccount` when the account's name cannot be stored, for example
     * because no account with the given UUID exists in the wallet. The message is fixed and never
     * contains the cause's message, which may echo wallet data; the failure is chained as the [cause].
     */
    class RenameAccountException(
        cause: Throwable?
    ) : InitializeException(
            "Failed to rename account.",
            cause
        )

    /**
     * Thrown when [ImportAccountException] would otherwise be thrown, but the underlying
     * failure is a transient cross-pool checkpoint-parity mismatch rather than genuine wallet
     * database corruption. This can happen on a newly-imported or recently-upgraded wallet
     * before enough blocks have been scanned to restore checkpoint parity across shielded
     * pools. Callers should treat this as retryable: retrying the import once the wallet has
     * synced further is expected to succeed.
     */
    class ImportAccountCheckpointsNotReadyException(
        cause: Throwable?
    ) : InitializeException(
            "Failed to import new account based on UFVK because its checkpoints are not yet " +
                "in sync across shielded pools. This is usually transient and resolves once " +
                "more blocks are scanned; retry the import later.",
            cause
        )

    /**
     * Thrown by `Synchronizer.importAccountByUfvk` instead of [ImportAccountException] when the key
     * shares a viewing key component with one or more existing accounts and does not upgrade one of
     * them, so the wallet already tracks (part of) it. `Synchronizer.findAccountSharingKeyComponents`
     * finds the account before importing, and throws this exception itself when the key shares
     * components with more than one account. The message is fixed and never contains the key.
     */
    class ImportAccountCollisionException(
        cause: Throwable?
    ) : InitializeException(
            "Failed to import new account based on UFVK because an account sharing a viewing key " +
                "component with it already exists in the wallet.",
            cause
        )

    /**
     * Thrown by `Synchronizer.findAccountSharingKeyComponents` when the lookup fails: the key is not a
     * valid UFVK for the wallet's network, or the wallet database cannot be read. The message is fixed
     * and never contains the key.
     */
    class FindAccountSharingKeyComponentsException(
        cause: Throwable?
    ) : InitializeException(
            "Failed to look up the account sharing a viewing key component with a UFVK.",
            cause
        )

    class AlreadyInitializedException(
        cause: Throwable,
        dbPath: String
    ) : InitializeException(
            "Failed to initialize the blocks table" +
                " because it already exists in $dbPath",
            cause
        )

    data object MissingBirthdayException : InitializeException(
        "Expected a birthday for this wallet but failed to find one. This usually means that " +
            "wallet setup did not happen correctly. A workaround might be to interpret the " +
            "birthday,  based on the contents of the wallet data but it is probably better " +
            "not to mask this error because the root issue should be addressed."
    ) {
        private fun readResolve(): Any = MissingBirthdayException
    }

    object MissingViewingKeyException : InitializeException(
        "Expected a unified viewingKey for this wallet but failed to find one. This usually means" +
            " that wallet setup happened incorrectly. A workaround might be to derive the" +
            " unified viewingKey from the seed or seedPhrase, if they exist, but it is probably" +
            " better not to mask this error because the root issue should be addressed."
    ) {
        private fun readResolve(): Any = MissingViewingKeyException
    }

    class MissingAddressException(
        description: String,
        cause: Throwable? = null
    ) : InitializeException(
            "Expected a $description address for this wallet but failed to find one. This usually" +
                " means that wallet setup happened incorrectly. If this problem persists, a" +
                " workaround might be to go to settings and WIPE the wallet and rescan. Doing so" +
                " will restore any missing address information. Meanwhile, please report that" +
                " this happened so that the root issue can be uncovered and corrected." +
                if (cause != null) "\nCaused by: $cause" else ""
        )

    data object DatabasePathException :
        InitializeException(
            "Critical failure to locate path for storing databases. Perhaps this device prevents" +
                " apps from storing data? We cannot initialize the wallet unless we can store" +
                " data."
        ) {
        private fun readResolve(): Any = DatabasePathException
    }

    data class MissingDatabaseException(
        val network: ZcashNetwork,
        val alias: String
    ) : InitializeException(
            "The requested database file with network: $network and alias: $alias does not exist yet. Create and " +
                "initialize it using functions from ${DatabaseCoordinator::class.simpleName} first."
        )

    class InvalidBirthdayHeightException(
        birthday: BlockHeight?,
        network: ZcashNetwork
    ) : InitializeException(
            "Invalid birthday height of ${birthday?.value}. The birthday height must be at least the height of" +
                " Sapling activation on ${network.networkName} (${network.saplingActivationHeight})."
        )

    data object MissingDefaultBirthdayException : InitializeException(
        "The birthday height is missing and it is unclear which value to use as a default."
    ) {
        private fun readResolve(): Any = MissingDefaultBirthdayException
    }
}

/**
 * Exceptions thrown while interacting with lightwalletd.
 */
sealed class LightWalletException(
    message: String,
    cause: Throwable? = null
) : SdkException(message, cause) {
    class DownloadBlockException(
        code: Int,
        description: String?,
        cause: Throwable
    ) : LightWalletException(
            message = "Failed to download block with code: $code due to: ${description ?: "-"}",
            cause = cause
        )

    class GetSubtreeRootsException(
        code: Int,
        description: String?,
        cause: Throwable
    ) : LightWalletException(
            message = "Failed to get subtree roots with code: $code due to: ${description ?: "-"}",
            cause = cause
        )

    class FetchUtxosException(
        code: Int,
        description: String?,
        cause: Throwable
    ) : LightWalletException(
            message = "Failed to fetch UTXOs with code: $code due to: ${description ?: "-"}",
            cause = cause
        )

    class GetLatestBlockHeightException(
        code: Int,
        description: String?,
        cause: Throwable
    ) : LightWalletException(
            message = "Failed to fetch latest block height with code: $code due to: ${description ?: "-"}",
            cause = cause
        )

    class GetServerInfoException(
        code: Int,
        description: String?,
        cause: Throwable
    ) : LightWalletException(
            message =
                "Failed to get data about currently connected lightwalletd server with code: $code due to: ${description
                    ?: "-"}",
            cause = cause
        )

    class TransactionSubmitException(
        code: Int? = null,
        description: String? = null
    ) : LightWalletException(
            message =
                "Failed to submit transaction to the lightwalletd server with code: ${code ?: "-"} due" +
                    " to: ${description ?: "-"}",
            cause = null
        )

    class GetTAddressTransactionsException(
        code: Int,
        description: String?,
        cause: Throwable
    ) : LightWalletException(
            message =
                "Failed to get transactions belonging to the given transparent address with code: $code due" +
                    " to: ${description ?: "-"}",
            cause = cause
        )
}

/**
 * Potentially user-facing exceptions thrown while creating transactions
 */
sealed class PcztException(
    message: String,
    cause: Throwable? = null
) : SdkException(message, cause) {
    class CreatePcztFromProposalException internal constructor(
        description: String?,
        cause: Throwable?
    ) : PcztException(
            "Failed to create PCZT from proposal with message: ${description ?: "-"}",
            cause
        )

    class RedactPcztForSignerException internal constructor(
        description: String?,
        cause: Throwable?
    ) : PcztException(
            "Failed to redact PCZT for Signer with message: ${description ?: "-"}",
            cause
        )

    class PcztRequiresSaplingProofsException internal constructor(
        description: String?,
        cause: Throwable?
    ) : PcztException(
            "Failed to check PCZT for Sapling presence with message: ${description ?: "-"}",
            cause
        )

    class AddProofsToPcztException internal constructor(
        description: String?,
        cause: Throwable?
    ) : PcztException(
            "Failed to add proofs to PCZT with message: ${description ?: "-"}",
            cause
        )

    class ExtractAndStoreTxFromPcztException internal constructor(
        description: String?,
        cause: Throwable?
    ) : PcztException(
            "Failed to extract and store transaction from PCZT with message: ${description ?: "-"}",
            cause
        )

    /**
     * Signals that the given proposal needs more than one transaction to be fulfilled, which the PCZT
     * (external signer) flow cannot express. Only TEX (ZIP-320) payments currently produce multi-step
     * proposals, so this is what a caller sees when it tries to pay a TEX address with an account whose
     * key material lives in an external signer.
     */
    class MultiStepProposalUnsupportedException(
        cause: Throwable? = null
    ) : PcztException(
            "PCZT generation does not support multi-step proposals. Only TEX (ZIP-320) payments currently produce " +
                "multi-step proposals, so this proposal cannot be fulfilled by an external PCZT signer.",
            cause
        )
}

/**
 * Potentially user-facing exceptions thrown while encoding transactions.
 */
sealed class TransactionEncoderException(
    message: String,
    cause: Throwable? = null
) : SdkException(message, cause) {
    class FetchParamsException internal constructor(
        internal val parameters: SaplingParameters,
        message: String
    ) : TransactionEncoderException("Failed to fetch params: $parameters, due to: $message")

    class ValidateParamsException internal constructor(
        internal val parameters: SaplingParameters,
        message: String
    ) : TransactionEncoderException("Failed to validate fetched params: $parameters, due to:$message")

    data object MissingParamsException : TransactionEncoderException(
        "Cannot send funds due to missing spend or output params and attempting to download them failed."
    ) {
        private fun readResolve(): Any = MissingParamsException
    }

    /**
     * The wallet created and stored a transaction, but could not read it back or prepare it for submission. The
     * transaction may still be sent, so do not create it again.
     */
    class TransactionNotFoundException
        @JvmOverloads
        constructor(
            transactionId: FirstClassByteArray,
            cause: Throwable? = null
        ) : TransactionEncoderException(
                "The transaction $transactionId was created, but it could not be read back or prepared for " +
                    "submission. It may still be sent, so do not create it again.",
                cause
            )

    data class TransactionNotCreatedException(
        val rootCause: Throwable
    ) : TransactionEncoderException(
            "The transactions have not been successfully created due to: ${rootCause.message}"
        )

    class IncompleteScanException(
        lastScannedHeight: BlockHeight?
    ) : TransactionEncoderException(
            "Cannot" +
                " create spending transaction because scanning is incomplete. We must scan up to the" +
                " latest height to know which consensus rules to apply. However, the last scanned" +
                " height was $lastScannedHeight."
        )

    data class ProposalFromParametersException(
        val rootCause: Throwable
    ) : TransactionEncoderException(
            "The attempt to create a new proposal from the given parameters failed due to: ${rootCause.message}",
            rootCause
        )

    /**
     * Transactions could not be created from the proposal because no anchor was computable at
     * [anchorHeight], the height the proposal anchors to. Scanning creates a checkpoint at
     * every height a proposal can anchor to, so the expected recovery is to sync further and
     * then create a new proposal; the failed proposal anchors to the same height, so retrying
     * it unchanged is not expected to succeed on its own.
     */
    data class AnchorNotFoundException(
        val anchorHeight: BlockHeight,
        val rootCause: Throwable
    ) : TransactionEncoderException(
            "Transactions could not be created from the proposal because no anchor was computable" +
                " at height ${anchorHeight.value}. Sync further, then create a new proposal.",
            rootCause
        )

    /**
     * Transactions could not be created because the seed passed for the proposal is not the seed its account was
     * derived from. Nothing was created. Neither the message nor [rootCause] carries the seed.
     */
    data class SeedMismatchException(
        val rootCause: Throwable
    ) : TransactionEncoderException(
            "Transactions could not be created because the seed is not the one the account was derived from",
            rootCause
        )

    /**
     * Transactions could not be created from a seed because the proposal's account records no derivation from a
     * seed, as a view-only account. Nothing was created. A hardware wallet account builds its transactions through
     * `Synchronizer.createPcztFromProposal`.
     */
    data class AccountNotSeedDerivedException(
        val rootCause: Throwable
    ) : TransactionEncoderException(
            "Transactions could not be created because the account is not derived from a seed",
            rootCause
        )

    /**
     * Transactions could not be created because a post-quantum transparent coin the proposal spends has no key the
     * seed can sign it with: the wallet holds no spending data for the coin, or its key is not one the seed derives.
     * Nothing was created.
     */
    data class TPQSpendingKeyUnavailableException(
        val rootCause: Throwable
    ) : TransactionEncoderException(
            "Transactions could not be created because a post-quantum coin has no key to sign it with",
            rootCause
        )

    /**
     * Transactions could not be created because signing a post-quantum transparent coin the proposal spends failed.
     * Nothing was created.
     */
    data class TPQSigningFailedException(
        val rootCause: Throwable
    ) : TransactionEncoderException(
            "Transactions could not be created because signing a post-quantum coin failed",
            rootCause
        )

    data class ProposalFromUriException(
        val rootCause: Throwable
    ) : TransactionEncoderException(
            "The attempt to create a new proposal from the given URI failed due to: ${rootCause.message}",
            rootCause
        )

    data class ProposalShieldingException(
        val rootCause: Throwable
    ) : TransactionEncoderException(
            "The attempt to create a new proposal for shielding operation from the given parameters failed due to: " +
                "${rootCause.message}",
            rootCause
        )

    /**
     * Signals that a proposal could not be created because the account does not hold enough spendable
     * funds to cover the requested amount together with the required fee. Replaces the generic
     * [ProposalFromParametersException]/[ProposalFromUriException]/[ProposalShieldingException] for
     * this specific failure, so that callers can react to it by type instead of by error message.
     */
    data class InsufficientFundsException(
        val rootCause: Throwable
    ) : TransactionEncoderException(
            "The proposal could not be created because the wallet lacks sufficient spendable funds: " +
                "${rootCause.message}",
            rootCause
        )

    /**
     * Signals that a proposal could not be created because its transaction would spend too many
     * notes to fit in a block, would exceed a ZIP 218 shielded action limit of a block (from NU7),
     * would exceed the ZIP 273 default relay size (the bound of an immediate Sapling migration),
     * or would not stay within the [cash.z.ecc.android.sdk.model.TransactionSizeBound] the caller
     * passed. A send-max cannot back
     * off to a smaller amount, so the wallet's notes must first be consolidated (or the amount sent
     * in several transactions).
     *
     * @property violation the count cap of the caller's size bound the transaction exceeds, or
     * `null` when it exceeds a byte limit: a block's, or the bound's
     * [cash.z.ecc.android.sdk.model.TransactionSizeBound.maxBytes].
     */
    data class ProposalTooLargeException(
        val rootCause: Throwable,
        val violation: SizeBoundViolation? = null
    ) : TransactionEncoderException(
            "The proposal could not be created because its transaction would spend too many notes",
            rootCause
        )

    /**
     * Signals that a proposal could not be created because a memo was given for a recipient that
     * cannot receive one: a transparent address, a TEX address, or a unified address whose only
     * receiver is transparent. Propose again without the memo.
     */
    data class ProposalRecipientCannotReceiveMemoException(
        val rootCause: Throwable
    ) : TransactionEncoderException(
            "The proposal could not be created because its recipient cannot receive a memo",
            rootCause
        )

    /**
     * Signals that a proposal could not be created because its recipient has no receiver the
     * wallet is able to pay.
     */
    data class ProposalUnsupportedRecipientException(
        val rootCause: Throwable
    ) : TransactionEncoderException(
            "The proposal could not be created because the wallet cannot pay its recipient",
            rootCause
        )

    /**
     * Signals that a proposal could not be created because a payment is below the smallest amount its output may
     * carry: below the relay dust threshold of ZIP 273 (57 zatoshis at the time of writing) for a post-quantum output,
     * or zero for a recipient paid only through a transparent output, which consensus forbids. Neither the amount
     * nor the recipient is part of the message. Propose again with a larger amount.
     */
    data class ProposalInvalidAmountException(
        val rootCause: Throwable
    ) : TransactionEncoderException(
            "The proposal could not be created because an amount is below the smallest amount its output may carry",
            rootCause
        )

    /**
     * Signals that a proposal could not be created because the wallet has not scanned enough of the
     * chain to select notes and an anchor for it: the backend reported that a scan is required.
     * Let the synchronizer catch up, then propose again.
     *
     * Raised by the propose operations (`proposeTransfer`, `proposeSendMax`,
     * `proposeFulfillingPaymentUri`/`proposeTransferFromUri` and `proposeShielding`) in place of the
     * generic [ProposalFromParametersException]/[ProposalFromUriException]/[ProposalShieldingException].
     *
     * Unlike [IncompleteScanException], it carries no scanned height: the backend does not report
     * how far the wallet has scanned when it refuses the proposal, so none is invented here. Unlike
     * [AnchorNotFoundException], which is raised when *creating transactions* from an existing
     * proposal, this is raised before any proposal exists.
     */
    data class ProposalSyncRequiredException(
        val rootCause: Throwable
    ) : TransactionEncoderException(
            "The proposal could not be created because the wallet must sync further first",
            rootCause
        )

    /** A PQ migration was requested with no source pool, or only sources that move nothing. */
    data object TPQMigrationNothingSelectedException : TransactionEncoderException(
        "The PQ migration has no source selected"
    ) {
        private fun readResolve(): Any = TPQMigrationNothingSelectedException
    }

    /** A PQ migration source is not allowed: the PQ pool itself, or a custom amount for the transparent pool. */
    data class TPQMigrationInvalidSourceException(
        val pool: TransactionPool
    ) : TransactionEncoderException("$pool cannot be used as a PQ migration source with this amount")

    /** A PQ migration asks for more from [pool] than it holds spendable. */
    data class TPQMigrationAmountExceedsSpendableException(
        val pool: TransactionPool
    ) : TransactionEncoderException("The requested amount from $pool is above its spendable balance")

    /** The fee would swallow everything a PQ migration moves. */
    data object TPQMigrationAmountBelowFeeException : TransactionEncoderException(
        "The PQ migration amount does not cover the fee"
    ) {
        private fun readResolve(): Any = TPQMigrationAmountBelowFeeException
    }

    /**
     * PQ migration is not available for the account: NU8 is not active at the block after the chain tip, the account
     * is not derived from the wallet's seed, or the `Synchronizer` implementation does not offer it.
     */
    data object TPQMigrationNotActiveException : TransactionEncoderException(
        "The PQ migration is not available yet"
    ) {
        private fun readResolve(): Any = TPQMigrationNotActiveException
    }

    /**
     * Core refuses to build the selection as one transaction because of ephemeral address linkability
     * (`ProposalError::EphemeralAddressLinkability`). Mixing shielded and transparent inputs in one transaction is
     * allowed and is not the cause.
     */
    data class TPQMigrationMixedInputsUnsupportedException(
        val detail: String
    ) : TransactionEncoderException("The selected sources cannot move in one transaction: $detail")

    /**
     * An immediate migration was requested between pools it does not support. Only [TransactionPool.SAPLING] and
     * [TransactionPool.ORCHARD] can be migrated immediately, and only to [TransactionPool.IRONWOOD]. Nothing was
     * proposed.
     */
    data class ImmediateMigrationUnsupportedPoolsException(
        val source: TransactionPool,
        val destination: TransactionPool
    ) : TransactionEncoderException("An immediate migration from $source to $destination is not supported")
}
