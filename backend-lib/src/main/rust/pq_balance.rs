//! The post-quantum transparent part of each account's balance.
//!
//! `zcash_client_sqlite` stores the coins paid to an account's post-quantum P2SH receivers and
//! reports them in the account balance on their own ([`AccountBalance::pq_balance`]), outside the
//! unshielded balance, so every coin is counted once and none is offered for shielding. It counts
//! an unlocked coin as spendable once the wallet holds the public key of its receiver
//! (zcash/librustzcash#3705), from the confirmations its policy asks of transparent coins: none
//! under a policy that allows zero-confirmation shielding, as the default one does.
//!
//! An account imported with the seed's derivation recorded gets post-quantum receivers too, and
//! its coins count as spendable here, although `quantum_safe::pq_spend::spend_policy` never lets
//! such an account's proposals select them (see that module's
//! `a_hardware_account_never_selects_its_post_quantum_coin` test).
//!
//! A payment selects a transparent coin only once it has the policy's untrusted confirmations,
//! whatever the zero-confirmation shielding allowance says (zcash/librustzcash#3717), while a
//! balance read under a policy with that allowance counts post-quantum coins from zero
//! confirmations. So [`read_summary`] reads the summary twice: under the caller's policy, for
//! everything else, and under the same policy without the allowance, for the post-quantum part.
//!
//! The Kotlin SDK reports that part as `AccountBalance.pqTransparent`:
//! [`PqTransparentBalance::spendable`] is the value upstream counts as spendable under the policy
//! without the allowance, which is the value a payment can select, and
//! [`PqTransparentBalance::pending`] is the rest of the post-quantum total of the caller's
//! summary: the value of coins with fewer confirmations, of coins whose key is not registered and
//! of coins an in-flight proposal locks. Uneconomic coins are in neither, as they are in no other
//! pool's total.

use std::{collections::HashMap, fmt, hash::Hash};

use zcash_client_backend::data_api::{
    AccountBalance, WalletRead, WalletSummary, wallet::ConfirmationsPolicy,
};
use zcash_protocol::value::Zatoshis;

/// A wallet summary with the post-quantum part of each account's balance as a payment can
/// select it.
#[derive(Clone, Debug)]
pub(crate) struct SummaryWithPq<A: Hash + Eq> {
    summary: WalletSummary<A>,
    pq: HashMap<A, PqTransparentBalance>,
}

impl<A: Hash + Eq> SummaryWithPq<A> {
    /// The summary under the caller's policy.
    pub(crate) fn summary(&self) -> &WalletSummary<A> {
        &self.summary
    }

    /// The post-quantum part of the balance of `account`, or `None` for an account the summary
    /// does not hold.
    pub(crate) fn pq(&self, account: &A) -> Option<PqTransparentBalance> {
        self.pq.get(account).copied()
    }
}

/// The policy a payment under `policy` selects transparent coins with: the same confirmations,
/// without the zero-confirmation shielding allowance, which payments do not get.
pub(crate) fn payment_policy(
    policy: ConfirmationsPolicy,
) -> Result<ConfirmationsPolicy, PqBalanceError> {
    ConfirmationsPolicy::new(policy.trusted(), policy.untrusted(), false)
        .map_err(|_| PqBalanceError::Policy)
}

/// Reads the wallet summary of `db` under `policy`, with the post-quantum part of each account's
/// balance as a payment under `policy` can select it.
///
/// Preconditions: None.
///
/// Outputs: `None` when the wallet has no summary yet, as `get_wallet_summary` returns. For each
/// account, the post-quantum spendable value is upstream's under [`payment_policy`], at most the
/// post-quantum total under `policy`; the pending value is the rest of that total. An account
/// that the second read does not hold yet (one added between the reads) has all of its
/// post-quantum value pending. Errors: `Wallet` when a summary cannot be read, `Policy` and
/// `Inconsistent`.
///
/// Side effects: None. When no account holds post-quantum value in the first read, as on
/// mainnet, the second read is skipped and every split is zero.
pub(crate) fn read_summary<DbT>(
    db: &DbT,
    policy: ConfirmationsPolicy,
) -> Result<Option<SummaryWithPq<DbT::AccountId>>, PqBalanceError>
where
    DbT: WalletRead,
    DbT::AccountId: Hash + Eq,
    DbT::Error: fmt::Display,
{
    let payment = payment_policy(policy)?;
    let Some(summary) = db
        .get_wallet_summary(policy)
        .map_err(|e| PqBalanceError::Wallet(e.to_string()))?
    else {
        return Ok(None);
    };
    let holds_pq = summary
        .account_balances()
        .values()
        .any(|balance| balance.pq_balance().total() > Zatoshis::ZERO);
    let payment_summary = if holds_pq {
        db.get_wallet_summary(payment)
            .map_err(|e| PqBalanceError::Wallet(e.to_string()))?
    } else {
        None
    };
    let pq = summary
        .account_balances()
        .iter()
        .map(|(account, balance)| {
            let selectable = payment_summary
                .as_ref()
                .and_then(|p| p.account_balances().get(account));
            PqTransparentBalance::of_reads(balance, selectable).map(|pq| (*account, pq))
        })
        .collect::<Result<HashMap<_, _>, _>>()?;
    Ok(Some(SummaryWithPq { summary, pq }))
}

/// The value an account holds at its post-quantum P2SH receivers.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct PqTransparentBalance {
    spendable: Zatoshis,
    pending: Zatoshis,
}

impl PqTransparentBalance {
    /// No post-quantum value.
    #[cfg(test)]
    pub(crate) const ZERO: Self = Self {
        spendable: Zatoshis::ZERO,
        pending: Zatoshis::ZERO,
    };

    /// The post-quantum part of `balance`, with upstream's spendable value under the policy
    /// `balance` was read with.
    #[cfg(test)]
    pub(crate) fn of(balance: &AccountBalance) -> Result<Self, PqBalanceError> {
        Self::from_balance(balance.pq_balance())
    }

    /// The post-quantum part of `balance`, with the value upstream counts as spendable in
    /// `selectable`, the same account's balance read under [`payment_policy`], capped at the
    /// post-quantum total of `balance`. Without `selectable`, nothing is spendable.
    ///
    /// The two reads are not one snapshot: a block or a lock that lands between them can, until
    /// the next read, label a coin pending that is spendable or the other way round, but the
    /// total is always that of `balance`.
    fn of_reads(
        balance: &AccountBalance,
        selectable: Option<&AccountBalance>,
    ) -> Result<Self, PqBalanceError> {
        let total = balance.pq_balance().total();
        let spendable = selectable
            .map(|b| b.pq_balance().spendable_value())
            .unwrap_or(Zatoshis::ZERO)
            .min(total);
        let pending = (total - spendable).ok_or(PqBalanceError::Inconsistent)?;
        Ok(Self { spendable, pending })
    }

    /// The value upstream counts as spendable.
    pub(crate) fn spendable(&self) -> Zatoshis {
        self.spendable
    }

    /// The value that is not spendable yet.
    pub(crate) fn pending(&self) -> Zatoshis {
        self.pending
    }

    #[cfg(test)]
    fn from_balance(
        balance: &zcash_client_backend::data_api::Balance,
    ) -> Result<Self, PqBalanceError> {
        let spendable = balance.spendable_value();
        let pending = (balance.total() - spendable).ok_or(PqBalanceError::Inconsistent)?;
        Ok(Self { spendable, pending })
    }
}

/// Why the post-quantum part of a balance could not be read.
#[derive(Debug)]
#[non_exhaustive]
pub(crate) enum PqBalanceError {
    /// A balance reported less in total than it reported as spendable.
    Inconsistent,
    /// The caller's confirmations policy has no payment counterpart.
    Policy,
    /// A wallet summary could not be read. The text is the wallet's description of the failure.
    Wallet(String),
}

impl fmt::Display for PqBalanceError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Inconsistent => {
                write!(
                    f,
                    "The post-quantum transparent balance is less than its spendable value"
                )
            }
            Self::Policy => write!(f, "The confirmations policy has no payment counterpart"),
            Self::Wallet(e) => write!(f, "Error while reading the wallet summary: {e}"),
        }
    }
}

impl std::error::Error for PqBalanceError {}

#[cfg(test)]
mod tests;
