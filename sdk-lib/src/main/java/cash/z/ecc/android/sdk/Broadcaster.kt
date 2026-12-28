package cash.z.ecc.android.sdk

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.model.Account
import cash.z.ecc.android.sdk.model.CreatedTransaction
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.OvkPolicy
import cash.z.ecc.android.sdk.model.Pczt
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.TransactionSizeBound
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import kotlin.time.Instant

/**
 * Creates transactions without immediately submitting them, and submits stored
 * transaction bytes to a specific lightwalletd endpoint.
 *
 * Creating a transaction is the commitment to send it. Create it only once the
 * user has confirmed the payment, and [submit] it right away. If it is never
 * submitted, typically because the app was killed in between, what happens
 * depends on the engine:
 * - Slipstream sends it by itself, to the synchronizer's default endpoint. The
 *   first attempt comes about 1 minute after the wallet first sees it as unsent,
 *   also after an app restart. The wallet must be open, and syncing or synced.
 *   A ZIP 318 migration transaction is the exception: it is not sent this way.
 * - The lightwalletd engine marks it as waiting and does not send it until the
 *   caller submits it, also after an app restart. The mark is written right after
 *   the transaction is stored. If the app is killed between the two, the
 *   transaction has no mark, and the engine sends it by itself over the wallet's
 *   own connection.
 *
 * Neither engine sends a transaction whose submit deadline is near or past.
 *
 * Once submitted, automatic retry uses the submitted endpoints instead of the
 * synchronizer's default endpoint.
 */
interface Broadcaster {
    /**
     * Creates and stores the transactions in [proposal] without submitting them.
     *
     * Call it only once the user has confirmed the payment, and [submit] the result
     * right away: the SDK may send a created transaction by itself (see [Broadcaster]).
     *
     * The keys come from [seed], as in [Synchronizer.createProposedTransactions]: the account's spending key and the
     * post-quantum keys of the post-quantum transparent coins the proposal spends.
     *
     * @param account the account for which the proposal was created.
     * @param seed the seed [account] was derived from. The SDK wipes its own copy once the transactions are built.
     * @param ovkPolicy the outgoing viewing key to encrypt the transactions' outputs to. Use
     *        [OvkPolicy.Discard] when nobody holding the spending key may learn the recipients.
     * @param sizeBound the limits the transactions must stay within; consensus alone by default.
     *        Nothing is built when a transaction exceeds it, and
     *        [cash.z.ecc.android.sdk.exception.proposalTooLargeReason] on the failure returns the
     *        [TransactionEncoderException.ProposalTooLargeException] naming the exceeded cap.
     * @param submitDeadline when the transactions must have reached the network, such as the deadline of a swap
     *        quote. The SDK stores it with them and never sends them, for the first time or again, once it is near
     *        (the last 5 minutes) or past: [submit] then returns a [TransactionSubmitResult.Failure] with
     *        [TransactionSubmitResult.Failure.isSubmitDeadlinePassed]. `null` sets no deadline.
     *
     * @throws TransactionEncoderException.AnchorNotFoundException if the transactions could
     *         not be created because no anchor was computable at the height the proposal
     *         anchors to. Scanning creates a checkpoint at every height a proposal can anchor
     *         to, so the expected recovery is to sync further and then create a new proposal;
     *         the failed proposal anchors to the same height, so retrying it unchanged is not
     *         expected to succeed on its own.
     * @throws TransactionEncoderException.SeedMismatchException if [seed] is not the seed [account]
     *         was derived from.
     * @throws TransactionEncoderException.AccountNotSeedDerivedException if [account] records no
     *         derivation from a seed.
     * @throws TransactionEncoderException.TPQSpendingKeyUnavailableException if a post-quantum coin
     *         of the proposal has no key the seed can sign it with.
     * @throws TransactionEncoderException.TPQSigningFailedException if signing a post-quantum coin
     *         failed.
     * @throws TransactionEncoderException.TransactionNotCreatedException if the transactions
     *         could not be created for another reason.
     * @throws TransactionEncoderException.TransactionNotFoundException if the transactions were stored but could not be
     *         prepared for submission. Do not create them again: the Slipstream engine sends them by itself (see
     *         [Broadcaster]). The lightwalletd engine throws it only when a stored transaction cannot be read back.
     */
    @Suppress("LongParameterList")
    suspend fun createProposedTransactions(
        proposal: Proposal,
        account: Account,
        seed: FirstClassByteArray,
        ovkPolicy: OvkPolicy = OvkPolicy.Sender,
        sizeBound: TransactionSizeBound = TransactionSizeBound.CONSENSUS,
        submitDeadline: Instant? = null
    ): List<CreatedTransaction>

    /**
     * Finalizes and stores a separately proven and signed PCZT without submitting it.
     *
     * Call it only once the user has confirmed the payment, and [submit] the result
     * right away: the SDK may send a created transaction by itself (see [Broadcaster]).
     *
     * @param submitDeadline as in [createProposedTransactions].
     *
     * @throws TransactionEncoderException.TransactionNotFoundException if the transaction was stored but could not be
     *         prepared for submission. Do not create it again: the Slipstream engine sends it by itself (see
     *         [Broadcaster]). The lightwalletd engine throws it only when a stored transaction cannot be read back.
     */
    suspend fun createTransactionFromPczt(
        pcztWithProofs: Pczt,
        pcztWithSignatures: Pczt,
        submitDeadline: Instant? = null
    ): List<CreatedTransaction>

    /**
     * Submits [transaction] to the provided [endpoint].
     *
     * The endpoint is also remembered for automatic retry.
     */
    suspend fun submit(
        transaction: CreatedTransaction,
        endpoint: LightWalletEndpoint
    ): TransactionSubmitResult
}
