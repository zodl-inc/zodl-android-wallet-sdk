package cash.z.ecc.android.sdk.internal.transaction

import cash.z.ecc.android.sdk.exception.PcztException
import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.ext.masked
import cash.z.ecc.android.sdk.internal.SaplingParamFetcher
import cash.z.ecc.android.sdk.internal.Twig
import cash.z.ecc.android.sdk.internal.TypesafeBackend
import cash.z.ecc.android.sdk.internal.ext.asSeedSpendException
import cash.z.ecc.android.sdk.internal.ext.toProposalException
import cash.z.ecc.android.sdk.internal.jni.ProposalAnchorNotFoundException
import cash.z.ecc.android.sdk.internal.model.EncodedTransaction
import cash.z.ecc.android.sdk.internal.repository.DerivedDataRepository
import cash.z.ecc.android.sdk.model.Account
import cash.z.ecc.android.sdk.model.AccountUuid
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.MemoContent
import cash.z.ecc.android.sdk.model.OvkPolicy
import cash.z.ecc.android.sdk.model.Pczt
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.RecipientAddress
import cash.z.ecc.android.sdk.model.TransactionSizeBound
import cash.z.ecc.android.sdk.model.Zatoshi
import kotlin.coroutines.cancellation.CancellationException

/**
 * Class responsible for encoding a transaction in a consistent way. This bridges the gap by
 * behaving like a stateless API so that callers can request create a transaction and receive a
 * result, even though there are intermediate database interactions.
 *
 * @property backend the instance of RustBackendWelding to use for creating and validating.
 * @property repository the repository that stores information about the transactions being created
 * such as the raw bytes and raw txId.
 */
@Suppress("TooManyFunctions")
internal class TransactionEncoderImpl(
    private val backend: TypesafeBackend,
    private val saplingParamFetcher: SaplingParamFetcher,
    private val repository: DerivedDataRepository,
    private val requiresTor: suspend (Proposal) -> Boolean = { false },
    private val pcztRequiresTor: suspend (Pczt) -> Boolean = { false }
) : TransactionEncoder {
    /**
     * Creates a proposal for transferring from a valid ZIP-321 Payment URI string
     *
     * @param account the account from which to transfer funds.
     * @param uri a valid ZIP-321 Payment URI string
     *
     * @return the proposal or an exception
     *
     * @throws TransactionEncoderException.InsufficientFundsException if the account cannot cover the
     * requested payment together with its fee
     * @throws TransactionEncoderException.ProposalFromUriException
     */
    @Throws(
        TransactionEncoderException.InsufficientFundsException::class,
        TransactionEncoderException.ProposalTooLargeException::class,
        TransactionEncoderException.ProposalSyncRequiredException::class,
        TransactionEncoderException.ProposalRecipientCannotReceiveMemoException::class,
        TransactionEncoderException.ProposalUnsupportedRecipientException::class,
        TransactionEncoderException.ProposalInvalidAmountException::class,
        TransactionEncoderException.ProposalFromUriException::class
    )
    override suspend fun proposeTransferFromUri(
        account: Account,
        uri: String,
        sizeBound: TransactionSizeBound
    ): Proposal {
        Twig.debug {
            "creating proposal from URI: $uri"
        }

        return runCatching {
            backend.proposeTransferFromUri(
                account,
                uri,
                sizeBound
            )
        }.onSuccess {
            Twig.info { "Result of proposeTransferFromUri: ${it.toPrettyString()}" }
        }.onFailure {
            Twig.error(it) { "Caught exception while creating proposal from URI String." }
        }.getOrElse {
            if (it is CancellationException) throw it
            throw it.toProposalException(TransactionEncoderException::ProposalFromUriException)
        }
    }

    @Throws(
        TransactionEncoderException.InsufficientFundsException::class,
        TransactionEncoderException.ProposalTooLargeException::class,
        TransactionEncoderException.ProposalFromParametersException::class
    )
    override suspend fun proposeOrchardToIronwoodMigration(account: Account): Proposal {
        Twig.debug { "creating proposal to migrate the Orchard balance into Ironwood" }

        return runCatching {
            backend.proposeOrchardToIronwoodMigration(account)
        }.onSuccess {
            Twig.info { "Result of proposeOrchardToIronwoodMigration: ${it.toPrettyString()}" }
        }.onFailure {
            Twig.error(it) { "Caught exception while creating the migration proposal." }
        }.getOrElse {
            if (it is CancellationException) throw it
            throw it.toProposalException(TransactionEncoderException::ProposalFromParametersException)
        }
    }

    @Throws(
        TransactionEncoderException.InsufficientFundsException::class,
        TransactionEncoderException.ProposalTooLargeException::class,
        TransactionEncoderException.ProposalSyncRequiredException::class,
        TransactionEncoderException.ProposalRecipientCannotReceiveMemoException::class,
        TransactionEncoderException.ProposalUnsupportedRecipientException::class,
        TransactionEncoderException.ProposalInvalidAmountException::class,
        TransactionEncoderException.ProposalFromParametersException::class
    )
    override suspend fun proposeTransfer(
        account: Account,
        recipient: String,
        amount: Zatoshi,
        memo: ByteArray?,
        sizeBound: TransactionSizeBound
    ): Proposal {
        Twig.debug {
            "creating proposal to spend $amount zatoshi to" +
                " ${recipient.masked()} with memo: ${memo?.decodeToString()}"
        }

        return runCatching {
            backend.proposeTransfer(
                account,
                recipient,
                amount.value,
                memo,
                sizeBound
            )
        }.onSuccess {
            Twig.info { "Result of proposeTransfer: ${it.toPrettyString()}" }
        }.onFailure {
            Twig.error(it) { "Caught exception while creating proposal." }
        }.getOrElse {
            if (it is CancellationException) throw it
            throw it.toProposalException(TransactionEncoderException::ProposalFromParametersException)
        }
    }

    @Throws(
        TransactionEncoderException.InsufficientFundsException::class,
        TransactionEncoderException.ProposalTooLargeException::class,
        TransactionEncoderException.ProposalSyncRequiredException::class,
        TransactionEncoderException.ProposalShieldingException::class
    )
    override suspend fun proposeShielding(
        account: Account,
        shieldingThreshold: Zatoshi,
        memo: ByteArray?,
        transparentReceiver: String?
    ): Proposal? =
        runCatching {
            backend.proposeShielding(account, shieldingThreshold.value, memo, transparentReceiver)
        }.onFailure {
            Twig.error(it) { "proposeShielding failed" }
        }.onSuccess { result ->
            Twig.info { "Result of proposeShielding: ${result?.toPrettyString()}" }
        }.getOrElse {
            if (it is CancellationException) throw it
            throw it.toProposalException(TransactionEncoderException::ProposalShieldingException)
        }

    @Throws(
        TransactionEncoderException.InsufficientFundsException::class,
        TransactionEncoderException.ProposalTooLargeException::class,
        TransactionEncoderException.ProposalSyncRequiredException::class,
        TransactionEncoderException.ProposalRecipientCannotReceiveMemoException::class,
        TransactionEncoderException.ProposalUnsupportedRecipientException::class,
        TransactionEncoderException.ProposalInvalidAmountException::class,
        TransactionEncoderException.ProposalFromParametersException::class
    )
    override suspend fun proposeSendMax(
        account: Account,
        recipient: RecipientAddress,
        memo: MemoContent?,
        sizeBound: TransactionSizeBound
    ): Proposal {
        Twig.debug { "creating proposal to send the maximum spendable amount" }

        return runCatching {
            backend.proposeSendMaxTransfer(account, recipient, memo, sizeBound)
        }.onSuccess {
            Twig.info {
                "Result of proposeSendMax: ${it.transactionCount()} transaction(s), " +
                    "total fee ${it.totalFeeRequired().value} zatoshi"
            }
        }.onFailure {
            Twig.error { "Caught exception while creating the send-max proposal." }
        }.getOrElse {
            if (it is CancellationException) throw it
            throw it.toProposalException(TransactionEncoderException::ProposalFromParametersException)
        }
    }

    /**
     * The Sapling parameters (about 50 MB) are fetched only when [proposal] needs Sapling proofs: a
     * proposal without Sapling spends or outputs builds without them. For a proposal that [requiresTor] they are
     * fetched over Tor only.
     */
    @Throws(
        TransactionEncoderException.AnchorNotFoundException::class,
        TransactionEncoderException.SeedMismatchException::class,
        TransactionEncoderException.AccountNotSeedDerivedException::class,
        TransactionEncoderException.TPQSpendingKeyUnavailableException::class,
        TransactionEncoderException.TPQSigningFailedException::class,
        TransactionEncoderException.TransactionNotCreatedException::class,
        TransactionEncoderException.TransactionNotFoundException::class,
    )
    override suspend fun createProposedTransactions(
        proposal: Proposal,
        account: Account,
        seed: FirstClassByteArray,
        ovkPolicy: OvkPolicy,
        sizeBound: TransactionSizeBound
    ): List<EncodedTransaction> {
        Twig.debug {
            "creating transactions for proposal"
        }

        val transactionIds =
            runCatching {
                if (backend.proposalRequiresSaplingProofs(proposal)) {
                    saplingParamFetcher.forceDownload(requireTor = requiresTor(proposal))
                    Twig.debug { "params exist! attempting to send..." }
                }
                backend.createProposedTransactions(proposal, account, seed, ovkPolicy, sizeBound)
            }.onFailure {
                Twig.error(it) { "Caught exception while creating transaction." }
            }.onSuccess { result ->
                Twig.info { "Result of createProposedTransactions: $result" }
            }.getOrElse {
                if (it is CancellationException) throw it
                throw it.asAnchorNotFoundException()
                    ?: it.asSeedSpendException()
                    ?: TransactionEncoderException.TransactionNotCreatedException(it)
            }

        return transactionIds.map { readStoredTransaction(it) }
    }

    override suspend fun createPcztFromProposal(
        accountUuid: AccountUuid,
        proposal: Proposal,
        sizeBound: TransactionSizeBound
    ): Pczt =
        runCatching {
            backend.createPcztFromProposal(
                account = Account.new(accountUuid),
                proposal = proposal,
                sizeBound = sizeBound
            )
        }.onSuccess {
            Twig.debug { "Result of createPcztFromProposal: $it" }
        }.onFailure {
            Twig.error(it) { "Caught exception while creating PCZT." }
        }.getOrElse {
            if (it is CancellationException) throw it
            // The backend's suppressed exceptions are copied over, so a transaction too large for a
            // block is still recognized by proposalTooLargeReason; class, message and cause are
            // unchanged.
            throw PcztException
                .CreatePcztFromProposalException(it.message, it.asAnchorNotFoundException() ?: it.cause)
                .apply { it.suppressed.forEach(::addSuppressed) }
        }

    override suspend fun redactPcztForSigner(pczt: Pczt): Pczt =
        runCatching {
            backend.redactPcztForSigner(pczt = pczt)
        }.onSuccess {
            Twig.debug { "Result of redactPcztForSigner: $it" }
        }.onFailure {
            Twig.error(it) { "Caught exception while redacting PCZT for Signer." }
        }.getOrElse {
            if (it is CancellationException) throw it
            throw PcztException.RedactPcztForSignerException(it.message, it.cause)
        }

    override suspend fun pcztRequiresSaplingProofs(pczt: Pczt): Boolean =
        runCatching {
            backend.pcztRequiresSaplingProofs(pczt = pczt)
        }.onSuccess {
            Twig.debug { "Result of pcztRequiresSaplingProofs: $it" }
        }.onFailure {
            Twig.error(it) { "Caught exception while checking PCZT Sapling presence." }
        }.getOrElse {
            if (it is CancellationException) throw it
            throw PcztException.PcztRequiresSaplingProofsException(it.message, it.cause)
        }

    override suspend fun addProofsToPczt(pczt: Pczt): Pczt =
        runCatching {
            // TODO [#1724]: zcash_client_backend: Make Sapling parameters optional for extract_and_store_transaction
            // TODO [#1724]: https://github.com/zcash/librustzcash/issues/1724
            // if (backend.pcztRequiresSaplingProofs(pczt)) {
            //     saplingParamTool.ensureParams(saplingParamTool.properties.paramsDirectory)
            // }
            // For a PCZT of a transaction that requires Tor the parameters are fetched over Tor only.
            saplingParamFetcher.forceDownload(requireTor = pcztRequiresTor(pczt))
            Twig.debug { "params exist! attempting to send..." }
            backend.addProofsToPczt(pczt = pczt)
        }.onSuccess {
            Twig.debug { "Result of addProofsToPczt: $it" }
        }.onFailure {
            Twig.error(it) { "Caught exception while adding proofs to PCZT." }
        }.getOrElse {
            if (it is CancellationException) throw it
            throw PcztException.AddProofsToPcztException(it.message, it.cause)
        }

    override suspend fun extractAndStoreTxFromPczt(
        pcztWithProofs: Pczt,
        pcztWithSignatures: Pczt
    ): EncodedTransaction {
        val txId =
            runCatching {
                backend.extractAndStoreTxFromPczt(
                    pcztWithProofs = pcztWithProofs,
                    pcztWithSignatures = pcztWithSignatures
                )
            }.onSuccess {
                Twig.debug { "Result of extractAndStoreTxFromPczt: $it" }
            }.onFailure {
                Twig.error(it) { "Caught exception while extracting and storing transaction from PCZT." }
            }.getOrElse {
                if (it is CancellationException) throw it
                throw PcztException.ExtractAndStoreTxFromPcztException(it.message, it.cause)
            }

        return readStoredTransaction(txId)
    }

    /**
     * Reads back a transaction the backend has just stored. Every failure is a
     * [TransactionEncoderException.TransactionNotFoundException], which tells the caller that the transaction may be
     * in the wallet (see [SubmitDeadlines.guardingCreation]).
     */
    private suspend fun readStoredTransaction(txId: FirstClassByteArray): EncodedTransaction =
        runCatching {
            repository.findEncodedTransactionByTxId(txId)
        }.getOrElse {
            if (it is CancellationException) throw it
            Twig.error(it) { "Caught exception while reading back a stored transaction." }
            throw TransactionEncoderException.TransactionNotFoundException(txId, it)
        } ?: throw TransactionEncoderException.TransactionNotFoundException(txId)

    /**
     * Utility function to help with validation.
     *
     * @param address the address to validate
     *
     * @return true when the given address is a valid z-addr
     */
    override suspend fun isValidShieldedAddress(address: String): Boolean = backend.isValidSaplingAddr(address)

    /**
     * Utility function to help with validation.
     *
     * @param address the address to validate
     *
     * @return true when the given address is a valid t-addr
     */
    override suspend fun isValidTransparentAddress(address: String): Boolean = backend.isValidTransparentAddr(address)

    /**
     * Utility function to help with validation.
     *
     * @param address the address to validate
     *
     * @return true when the given address is a valid ZIP 316 Unified Address
     */
    override suspend fun isValidUnifiedAddress(address: String): Boolean = backend.isValidUnifiedAddr(address)

    /**
     * Utility function to help with validation. This is not called during [createTransaction]
     * because this class asserts that all validation is done externally by the UI, for now.
     *
     * @param address the address to validate
     *
     * @return true when the given address is a valid ZIP 320 TEX address
     */
    override suspend fun isValidTexAddress(address: String): Boolean = backend.isValidTexAddr(address)

    /**
     * Return the consensus branch that the encoder is using when making transactions.
     *
     * @param height the height at which we want to get the consensus branch
     *
     * @return id of consensus branch
     *
     * @throws TransactionEncoderException.IncompleteScanException if the [height] is less than activation height
     */
    override suspend fun getConsensusBranchId(height: BlockHeight): Long {
        if (height < backend.network.saplingActivationHeight) {
            throw TransactionEncoderException.IncompleteScanException(height)
        }
        return backend.getBranchIdForHeight(height)
    }
}

/**
 * Returns the typed [TransactionEncoderException.AnchorNotFoundException] equivalent of this
 * failure when the native layer reported that no anchor was computable at the height the
 * proposal anchors to, and `null` for every other failure.
 */
private fun Throwable.asAnchorNotFoundException(): TransactionEncoderException.AnchorNotFoundException? =
    (this as? ProposalAnchorNotFoundException)?.let {
        TransactionEncoderException.AnchorNotFoundException(BlockHeight.new(it.anchorHeight), it)
    }
