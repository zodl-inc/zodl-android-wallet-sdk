package cash.z.ecc.android.sdk.model

import cash.z.ecc.android.sdk.internal.model.JniAccountBalance

data class AccountBalance(
    val sapling: WalletBalance,
    val orchard: WalletBalance,
    val ironwood: WalletBalance,
    val unshielded: Zatoshi,
    /**
     * Funds held at the account's own PQ transparent receivers, read from the coins the wallet DB stores for them. Kept
     * apart from [unshielded], which leaves them out, so each coin counts once and none triggers a shielding prompt;
     * zero before NU8.
     *
     * An unconfirmed coin counts as [PqTransparentBalance.spendable] as soon as the wallet sees it, and only value an
     * in-flight proposal locks is [PqTransparentBalance.pending].
     *
     * So [PqTransparentBalance.spendable] can hold value a proposal cannot select yet: unconfirmed coins, coins with
     * fewer confirmations than the proposal's confirmations policy asks for, and coins at a receiver whose spending
     * key the wallet has not registered (see `Synchronizer.provisionPqReceivers`). A payment that needs that value
     * fails with `TransactionEncoderException.InsufficientFundsException` until it can be selected.
     */
    val pqTransparent: PqTransparentBalance = PqTransparentBalance.ZERO
) {
    companion object {
        fun new(jni: JniAccountBalance): AccountBalance =
            AccountBalance(
                sapling =
                    WalletBalance(
                        available = Zatoshi(jni.saplingVerifiedBalance),
                        changePending = Zatoshi(jni.saplingChangePending),
                        valuePending = Zatoshi(jni.saplingValuePending),
                        locked = Zatoshi(jni.saplingLockedBalance)
                    ),
                orchard =
                    WalletBalance(
                        available = Zatoshi(jni.orchardVerifiedBalance),
                        changePending = Zatoshi(jni.orchardChangePending),
                        valuePending = Zatoshi(jni.orchardValuePending),
                        locked = Zatoshi(jni.orchardLockedBalance)
                    ),
                ironwood =
                    WalletBalance(
                        available = Zatoshi(jni.ironwoodVerifiedBalance),
                        changePending = Zatoshi(jni.ironwoodChangePending),
                        valuePending = Zatoshi(jni.ironwoodValuePending),
                        locked = Zatoshi(jni.ironwoodLockedBalance)
                    ),
                unshielded = Zatoshi(jni.unshieldedBalance),
                pqTransparent =
                    PqTransparentBalance(
                        spendable = Zatoshi(jni.pqTransparentSpendable),
                        pending = Zatoshi(jni.pqTransparentPending)
                    )
            )
    }
}
