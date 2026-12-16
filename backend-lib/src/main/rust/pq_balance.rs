//! The post-quantum transparent part of each account's balance.
//!
//! `zcash_client_sqlite` stores the coins paid to an account's post-quantum P2SH receivers
//! (zcash/librustzcash#3649) and reports them in the account balance on their own
//! ([`AccountBalance::pq_balance`], zcash/librustzcash#3668), outside the unshielded balance, so
//! every coin is counted once and none is offered for shielding.
//!
//! The Kotlin SDK reports that part as `AccountBalance.pqTransparent`, with a spendable value the
//! wallet's product rule decides rather than upstream's: post-quantum transparent funds count as
//! transparent and spendable funds. Upstream reports a post-quantum coin that is neither locked
//! nor uneconomic as pending (`value_pending_spendability`), confirmed or not, because its spend
//! needs a post-quantum signer. [`PqTransparentBalance::spendable`] counts that value as
//! spendable from the moment the wallet sees the coin, and [`PqTransparentBalance::pending`]
//! holds only the value an in-flight proposal locks. Uneconomic coins are in neither, as they
//! are in no other pool's total.

use std::fmt;

use zcash_client_backend::data_api::{AccountBalance, Balance};
use zcash_protocol::value::Zatoshis;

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

    /// The post-quantum part of `balance`.
    pub(crate) fn of(balance: &AccountBalance) -> Result<Self, PqBalanceError> {
        Self::from_balance(balance.pq_balance())
    }

    /// The value of the coins the wallet counts as spendable.
    pub(crate) fn spendable(&self) -> Zatoshis {
        self.spendable
    }

    /// The value locked by an in-flight proposal.
    pub(crate) fn pending(&self) -> Zatoshis {
        self.pending
    }

    fn from_balance(balance: &Balance) -> Result<Self, PqBalanceError> {
        let pending = balance.locked_value();
        let spendable = (balance.total() - pending).ok_or(PqBalanceError::Inconsistent)?;
        Ok(Self { spendable, pending })
    }
}

/// Why the post-quantum part of a balance could not be read.
#[derive(Debug)]
#[non_exhaustive]
pub(crate) enum PqBalanceError {
    /// A balance reported less in total than it reported as locked.
    Inconsistent,
}

impl fmt::Display for PqBalanceError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Inconsistent => {
                write!(
                    f,
                    "The post-quantum transparent balance is less than its locked value"
                )
            }
        }
    }
}

impl std::error::Error for PqBalanceError {}

#[cfg(test)]
mod tests;
