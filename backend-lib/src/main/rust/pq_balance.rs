//! The post-quantum transparent part of each account's balance.
//!
//! `zcash_client_sqlite` stores the coins paid to an account's post-quantum P2SH receivers
//! (zcash/librustzcash#3649) and counts them in the account's unshielded balance, as spendable
//! value like any other transparent coin, with nothing in [`AccountBalance`] that tells them
//! apart. The wallet's per-receiver transparent balances (`WalletRead::get_transparent_balances`)
//! do: they are keyed by [`TransparentReceiver`], and the post-quantum coins of an account are the
//! balances of its [`TransparentReceiver::PqP2sh`] receivers. Both reads select the same unspent
//! coins under the same confirmations policy and target height, so the sum of those balances is
//! exactly the post-quantum part of the account's unshielded total.
//!
//! The Kotlin SDK reports that part as `AccountBalance.pqTransparent` and leaves it out of
//! `AccountBalance.unshielded`, so every coin is counted once: the post-quantum coins count as
//! transparent and spendable funds, and never as funds to shield.
//!
//! The per-receiver balance has no pending slot for an unconfirmed coin: it counts an unexpired
//! coin as spendable from the moment the wallet sees it, where the account balance counts it as
//! pending until it has the policy's confirmations. [`PqTransparentBalance::pending`] therefore
//! holds only the value that is locked by an in-flight proposal.

use std::collections::HashMap;
use std::fmt;

use zcash_client_backend::data_api::{
    AccountBalance, Balance, WalletRead, WalletSummary,
    wallet::{ConfirmationsPolicy, TargetHeight},
};
use zcash_client_sqlite::{AccountUuid, error::SqliteClientError};
use zcash_keys::address::TransparentReceiver;
use zcash_protocol::value::{BalanceError, Zatoshis};

/// The value an account holds at its post-quantum P2SH receivers.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct PqTransparentBalance {
    spendable: Zatoshis,
    pending: Zatoshis,
    total: Zatoshis,
}

impl PqTransparentBalance {
    /// No post-quantum value.
    pub(crate) const ZERO: Self = Self {
        spendable: Zatoshis::ZERO,
        pending: Zatoshis::ZERO,
        total: Zatoshis::ZERO,
    };

    /// The value of the coins the wallet counts as spendable.
    pub(crate) fn spendable(&self) -> Zatoshis {
        self.spendable
    }

    /// The value of the coins that are not spendable yet.
    pub(crate) fn pending(&self) -> Zatoshis {
        self.pending
    }

    /// The whole post-quantum value: the part of the account's unshielded total that it holds at
    /// its post-quantum receivers.
    pub(crate) fn total(&self) -> Zatoshis {
        self.total
    }

    fn from_balance(balance: &Balance) -> Result<Self, PqBalanceError> {
        let spendable = balance.spendable_value();
        let total = balance.total();
        let pending = (total - spendable).ok_or(PqBalanceError::Inconsistent)?;
        Ok(Self {
            spendable,
            pending,
            total,
        })
    }
}

/// The post-quantum balances of the accounts of one wallet summary.
pub(crate) type PqTransparentBalances = HashMap<AccountUuid, PqTransparentBalance>;

/// Why the post-quantum part of the balances could not be read.
#[derive(Debug)]
#[non_exhaustive]
pub(crate) enum PqBalanceError {
    /// The wallet could not be read.
    Wallet(SqliteClientError),
    /// The balances of the post-quantum receivers do not add up to a valid value.
    Overflow(BalanceError),
    /// A balance reported less in total than it reported as spendable.
    Inconsistent,
}

impl fmt::Display for PqBalanceError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Wallet(e) => write!(f, "Error while fetching transparent balances: {e}"),
            Self::Overflow(e) => write!(f, "Post-quantum transparent balance overflow: {e}"),
            Self::Inconsistent => {
                write!(f, "A transparent balance is less than its spendable value")
            }
        }
    }
}

impl std::error::Error for PqBalanceError {}

/// The post-quantum balance of every account in `summary`, read at the target height of the
/// summary (the block after its chain tip, as `zcash_client_sqlite` reads the account balances)
/// under the `confirmations_policy` the summary was read with.
pub(crate) fn pq_transparent_balances<DbT>(
    db: &DbT,
    summary: &WalletSummary<AccountUuid>,
    confirmations_policy: ConfirmationsPolicy,
) -> Result<PqTransparentBalances, PqBalanceError>
where
    DbT: WalletRead<AccountId = AccountUuid, Error = SqliteClientError>,
{
    let target_height = TargetHeight::from(summary.chain_tip_height() + 1);
    summary
        .account_balances()
        .keys()
        .map(|account| {
            let pq = db
                .get_transparent_balances(*account, target_height, confirmations_policy)
                .map_err(PqBalanceError::Wallet)?
                .into_iter()
                .filter(|(receiver, _)| matches!(receiver, TransparentReceiver::PqP2sh(_)))
                .try_fold(Balance::ZERO, |sum, (_, (_, balance))| sum + balance)
                .map_err(PqBalanceError::Overflow)?;
            Ok((*account, PqTransparentBalance::from_balance(&pq)?))
        })
        .collect()
}

/// The unshielded total of `balance` without the post-quantum value `pq`: the funds held at the
/// account's P2PKH and P2SH receivers, which are the funds to shield.
///
/// The summary and the per-receiver balances are two reads, so a coin the wallet stores between
/// them can be in one and not the other; when that makes `pq` larger than the unshielded total,
/// this is zero, and the next summary is consistent again.
pub(crate) fn unshielded_excluding_pq(
    balance: &AccountBalance,
    pq: &PqTransparentBalance,
) -> Zatoshis {
    let unshielded = balance.unshielded_balance().total();
    (unshielded - pq.total()).unwrap_or_else(|| {
        tracing::warn!(
            "The post-quantum transparent balance exceeds the unshielded balance it is part of"
        );
        Zatoshis::ZERO
    })
}

#[cfg(test)]
mod tests;
