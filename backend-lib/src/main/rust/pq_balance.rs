//! The post-quantum transparent part of each account's balance.
//!
//! `zcash_client_sqlite` stores the coins paid to an account's post-quantum P2SH receivers and
//! reports them in the account balance on their own ([`AccountBalance::pq_balance`]), outside the
//! unshielded balance, so every coin is counted once and none is offered for shielding. It counts
//! an unlocked coin as spendable once the wallet holds the public key of its receiver
//! (zcash/librustzcash#3705), from the confirmations its policy asks of transparent coins: none
//! under a policy that allows zero-confirmation shielding, as the default one does.
//!
//! The Kotlin SDK reports that part as `AccountBalance.pqTransparent`, with upstream's figures:
//! [`PqTransparentBalance::spendable`] is upstream's spendable value, and
//! [`PqTransparentBalance::pending`] is the rest of upstream's total, that is the value of coins
//! whose key is not registered, of coins an in-flight proposal locks and, under a policy that
//! asks for confirmations, of coins without them. Uneconomic coins are in neither, as they are in
//! no other pool's total.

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

    /// The value upstream counts as spendable.
    pub(crate) fn spendable(&self) -> Zatoshis {
        self.spendable
    }

    /// The value that is not spendable yet.
    pub(crate) fn pending(&self) -> Zatoshis {
        self.pending
    }

    fn from_balance(balance: &Balance) -> Result<Self, PqBalanceError> {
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
        }
    }
}

impl std::error::Error for PqBalanceError {}

#[cfg(test)]
mod tests;
