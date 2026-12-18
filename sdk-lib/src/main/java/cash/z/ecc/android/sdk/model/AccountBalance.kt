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
     * The figures are librustzcash's (`AccountBalance::pq_balance`), read as a payment selects coins: a coin is
     * [PqTransparentBalance.spendable] once it has the confirmations the default confirmations policy requires of it,
     * no in-flight proposal locks it and the wallet holds the spending key of its receiver. A coin the account paid to
     * itself, one whose transaction spends an output of the receiving account such as the one a Quantum Safe move
     * creates, is change and needs the trusted count (3); a coin received from someone else needs the untrusted count
     * (10), unless its transaction is marked trusted. Every other coin, one
     * with fewer confirmations, a locked one or one at a receiver whose key is not registered (see
     * `Synchronizer.provisionPqReceivers`), is [PqTransparentBalance.pending]. The two add up to the post-quantum
     * total.
     *
     * An account imported from a viewing key that records the wallet's seed (as a hardware wallet account of the same
     * seed does) can show [PqTransparentBalance.spendable] value too, but its proposals never select post-quantum
     * coins: only an account derived from the seed spends them.
     */
    val pqTransparent: PqTransparentBalance = PqTransparentBalance.ZERO,
    /**
     * The confirmed, unlocked and mature part of [unshielded]: coins with the confirmations the default confirmations
     * policy requires of them, not locked by an in-flight proposal and, for coinbase outputs, mature (librustzcash
     * `AccountBalance::unshielded_balance().spendable_value()`). It is the most a Quantum Safe move can draw from the
     * transparent pool, so a move that draws all of it draws this value, not [unshielded].
     *
     * `null` while the value is not known: the balance was built without it, the wallet is still recovering, or the
     * chain tip it would be judged against is not verified yet. It is never reported as zero in its place.
     */
    val unshieldedSpendable: Zatoshi? = null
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
                    ),
                unshieldedSpendable = Zatoshi(jni.unshieldedSpendable)
            )
    }
}
