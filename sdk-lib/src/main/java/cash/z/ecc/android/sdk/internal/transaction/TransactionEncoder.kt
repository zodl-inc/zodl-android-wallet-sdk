package cash.z.ecc.android.sdk.internal.transaction

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.internal.model.EncodedTransaction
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

@Suppress("TooManyFunctions")
internal interface TransactionEncoder {
    /**
     * Creates a proposal for transferring from a valid ZIP-321 Payment URI string
     *
     * @param account the account from which to transfer funds.
     * @param uri a valid ZIP-321 Payment URI string
     *
     * @return the proposal or an exception
     *
     * @throws TransactionEncoderException.ProposalFromUriException
     */
    @Throws(TransactionEncoderException.ProposalFromUriException::class)
    suspend fun proposeTransferFromUri(
        account: Account,
        uri: String,
        sizeBound: TransactionSizeBound = TransactionSizeBound.CONSENSUS
    ): Proposal

    /**
     * Creates a proposal for transferring funds to the given recipient.
     *
     * @param account the account from which to transfer funds.
     * @param recipient the recipient's address.
     * @param amount the amount of zatoshi to send.
     * @param memo the optional memo to include as part of the proposal's transactions.
     *
     * @return the proposal or an exception
     *
     * @throws TransactionEncoderException.ProposalFromParametersException
     */
    @Throws(TransactionEncoderException.ProposalFromParametersException::class)
    suspend fun proposeTransfer(
        account: Account,
        recipient: String,
        amount: Zatoshi,
        memo: ByteArray? = byteArrayOf(),
        sizeBound: TransactionSizeBound = TransactionSizeBound.CONSENSUS
    ): Proposal

    /**
     * Creates a proposal migrating the account's entire Orchard balance into Ironwood.
     *
     * @throws TransactionEncoderException.ProposalTooLargeException if the migration would not fit in a block
     * @throws TransactionEncoderException.ProposalFromParametersException for any other failure
     */
    @Throws(
        TransactionEncoderException.ProposalTooLargeException::class,
        TransactionEncoderException.ProposalFromParametersException::class
    )
    suspend fun proposeOrchardToIronwoodMigration(account: Account): Proposal

    /**
     * Creates a proposal for shielding any transparent funds sent to the given account.
     *
     * @param account the account for which to shield funds.
     * @param shieldingThreshold the minimum transparent balance required before a
     *                           proposal will be created.
     * @param memo the optional memo to include as part of the proposal's transactions.
     * @param transparentReceiver a specific transparent receiver within the account that
     *                            should be the source of transparent funds. Default is
     *                            null which will select whichever of the account's
     *                            transparent receivers has funds to shield.
     *
     * @return the proposal, or null if the transparent balance that would be shielded is
     *         zero or below `shieldingThreshold`.
     *
     * @throws TransactionEncoderException.ProposalShieldingException if `transparentReceiver` is null and there are
     * transparent funds in more than one of the account's transparent receivers.
     */
    @Throws(TransactionEncoderException.ProposalShieldingException::class)
    suspend fun proposeShielding(
        account: Account,
        shieldingThreshold: Zatoshi,
        memo: ByteArray? = byteArrayOf(),
        transparentReceiver: String? = null
    ): Proposal?

    /**
     * Creates the transactions in the given proposal.
     *
     * @param proposal the proposal to create.
     * @param account the account the proposal was made for.
     * @param seed the seed [account] was derived from; it derives the account's spending key and the post-quantum
     * keys of the post-quantum coins the proposal spends.
     *
     * @return the successfully encoded transactions or an exception
     *
     * @throws TransactionEncoderException.AnchorNotFoundException if no anchor was computable
     * at the height the proposal anchors to; sync further, then create a new proposal.
     * @throws TransactionEncoderException.SeedMismatchException if [seed] is not the account's
     * @throws TransactionEncoderException.AccountNotSeedDerivedException if the account records no seed derivation
     * @throws TransactionEncoderException.TPQSpendingKeyUnavailableException if a post-quantum coin has no key the
     * seed can sign it with
     * @throws TransactionEncoderException.TPQSigningFailedException if signing a post-quantum coin failed
     * @throws TransactionEncoderException.TransactionNotCreatedException; when a transaction would
     * spend too many notes to fit in a block, [cash.z.ecc.android.sdk.exception.proposalTooLargeReason]
     * recognizes it.
     * @throws TransactionEncoderException.TransactionNotFoundException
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
    suspend fun createProposedTransactions(
        proposal: Proposal,
        account: Account,
        seed: FirstClassByteArray,
        ovkPolicy: OvkPolicy = OvkPolicy.Sender,
        sizeBound: TransactionSizeBound = TransactionSizeBound.CONSENSUS
    ): List<EncodedTransaction>

    /**
     * Creates a proposal sending the account's entire currently spendable shielded balance to
     * [recipient], with the ZIP 317 fee deducted from it.
     *
     * @throws TransactionEncoderException.InsufficientFundsException if nothing is spendable or
     * the spendable value does not cover the fee
     * @throws TransactionEncoderException.ProposalTooLargeException if the transaction would spend
     * too many notes to fit in a block
     * @throws TransactionEncoderException.ProposalSyncRequiredException
     * if the wallet has not scanned enough of the chain to create the proposal; sync, then retry
     * @throws TransactionEncoderException.ProposalRecipientCannotReceiveMemoException if a memo is
     * given for a recipient that cannot receive one
     * @throws TransactionEncoderException.ProposalUnsupportedRecipientException if the recipient
     * has no receiver the wallet is able to pay
     * @throws TransactionEncoderException.ProposalFromParametersException if the proposal cannot
     * be created for any other reason
     */
    @Throws(
        TransactionEncoderException.InsufficientFundsException::class,
        TransactionEncoderException.ProposalTooLargeException::class,
        TransactionEncoderException.ProposalSyncRequiredException::class,
        TransactionEncoderException.ProposalRecipientCannotReceiveMemoException::class,
        TransactionEncoderException.ProposalUnsupportedRecipientException::class,
        TransactionEncoderException.ProposalInvalidAmountException::class,
        TransactionEncoderException.ProposalFromParametersException::class
    )
    suspend fun proposeSendMax(
        account: Account,
        recipient: RecipientAddress,
        memo: MemoContent?,
        sizeBound: TransactionSizeBound = TransactionSizeBound.CONSENSUS
    ): Proposal

    suspend fun createPcztFromProposal(
        accountUuid: AccountUuid,
        proposal: Proposal,
        sizeBound: TransactionSizeBound = TransactionSizeBound.CONSENSUS
    ): Pczt

    suspend fun redactPcztForSigner(pczt: Pczt): Pczt

    suspend fun pcztRequiresSaplingProofs(pczt: Pczt): Boolean

    suspend fun addProofsToPczt(pczt: Pczt): Pczt

    suspend fun extractAndStoreTxFromPczt(
        pcztWithProofs: Pczt,
        pcztWithSignatures: Pczt
    ): EncodedTransaction

    /**
     * Utility function to help with validation.
     *
     * @param address the address to validate
     *
     * @return true when the given address is a valid z-addr
     */
    suspend fun isValidShieldedAddress(address: String): Boolean

    /**
     * Utility function to help with validation.
     *
     * @param address the address to validate
     *
     * @return true when the given address is a valid t-addr
     */
    suspend fun isValidTransparentAddress(address: String): Boolean

    /**
     * Utility function to help with validation.
     *
     * @param address the address to validate
     *
     * @return true when the given address is a valid ZIP 316 Unified Address
     */
    suspend fun isValidUnifiedAddress(address: String): Boolean

    /**
     * Utility function to help with validation. This is not called during [createTransaction]
     * because this class asserts that all validation is done externally by the UI, for now.
     *
     * @param address the address to validate
     *
     * @return true when the given address is a valid ZIP 320 TEX address
     */
    suspend fun isValidTexAddress(address: String): Boolean

    /**
     * Return the consensus branch that the encoder is using when making transactions.
     *
     * @param height the height at which we want to get the consensus branch
     *
     * @return id of consensus branch
     */
    suspend fun getConsensusBranchId(height: BlockHeight): Long
}
