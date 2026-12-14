//! The conditions for the move to a post-quantum (Quantum Safe) address to be available for an
//! account.
//!
//! The move is available for an account only when all three hold: the account is derived from the
//! wallet's seed, the network upgrade that introduces post-quantum transparent addresses (NU8)
//! is active, and the network is not mainnet. This module computes them from the wallet database
//! and the network parameters. [`receivers`] stores the account's post-quantum receivers and
//! issues its post-quantum address; nothing here builds the move.
//!
//! UPSTREAM(lrz): post-quantum wallet coins (zcash/librustzcash#3614). A move to the account's
//! own post-quantum address can be built at this librustzcash revision, but the wallet records
//! the post-quantum output only as a payment to an outside address: the moved funds would leave
//! the account's balance and could not be spent. So the Kotlin SDK keeps the move unavailable
//! whatever these conditions say (`QuantumSafeGate` in `sdk-lib`).

use std::fmt;

use zcash_client_backend::data_api::{Account, AccountSource, WalletRead};
use zcash_protocol::consensus::{NetworkType, NetworkUpgrade, Parameters};

pub(crate) mod receivers;

#[cfg(test)]
mod tests;

/// Where an account's keys come from.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum AccountOrigin {
    /// Derived from the wallet's seed.
    Seed,
    /// Imported from a viewing key.
    Imported,
}

/// Whether NU8 is active at the next block, the one after the wallet's chain tip.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Nu8Status {
    /// Active at the next block.
    Active,
    /// Not yet active at the next block, never activating on this network, or not known to be
    /// active because the wallet has not scanned and so has no chain tip.
    Inactive,
}

/// Whether the network supports the move.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum NetworkSupport {
    /// Any network but mainnet.
    Supported,
    /// Mainnet.
    Unsupported,
}

/// The three conditions for the move to be available for an account.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct QuantumSafeConditions {
    /// Whether the account is derived from the wallet's seed or imported from a viewing key.
    pub(crate) account_origin: AccountOrigin,
    /// Whether NU8 is active at the next block, the one after the wallet's chain tip.
    pub(crate) nu8_status: Nu8Status,
    /// Whether the network is not mainnet.
    pub(crate) network_support: NetworkSupport,
}

impl QuantumSafeConditions {
    /// Whether all three conditions hold.
    pub(crate) fn all_hold(&self) -> bool {
        self.account_origin == AccountOrigin::Seed
            && self.nu8_status == Nu8Status::Active
            && self.network_support == NetworkSupport::Supported
    }
}

/// Why [`quantum_safe_conditions`] could not compute the conditions.
#[derive(Debug)]
pub(crate) enum ConditionsError<E> {
    /// The wallet has no such account.
    UnknownAccount,
    /// The wallet could not be read.
    Wallet(E),
}

impl<E: fmt::Display> fmt::Display for ConditionsError<E> {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::UnknownAccount => f.write_str("The wallet has no such account."),
            Self::Wallet(e) => write!(f, "Error while reading the Quantum Safe conditions: {e}"),
        }
    }
}

impl<E: std::error::Error + 'static> std::error::Error for ConditionsError<E> {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::UnknownAccount => None,
            Self::Wallet(e) => Some(e),
        }
    }
}

/// Computes the [`QuantumSafeConditions`] of `account`, judging NU8 at the chain tip plus one, as
/// the pool migration's gate does.
///
/// Fails with [`ConditionsError::UnknownAccount`] when the wallet has no such account, and with
/// [`ConditionsError::Wallet`] when the wallet cannot be read.
pub(crate) fn quantum_safe_conditions<DbT, P>(
    db: &DbT,
    params: &P,
    account: DbT::AccountId,
) -> Result<QuantumSafeConditions, ConditionsError<DbT::Error>>
where
    DbT: WalletRead,
    P: Parameters,
{
    let account = db
        .get_account(account)
        .map_err(ConditionsError::Wallet)?
        .ok_or(ConditionsError::UnknownAccount)?;
    let account_origin = match account.source() {
        AccountSource::Derived { .. } => AccountOrigin::Seed,
        AccountSource::Imported { .. } => AccountOrigin::Imported,
    };

    let next_height = db
        .chain_height()
        .map_err(ConditionsError::Wallet)?
        .map(|tip| tip + 1);
    let nu8_status = match (next_height, params.activation_height(NetworkUpgrade::Nu8)) {
        (Some(next), Some(activation)) if next >= activation => Nu8Status::Active,
        _ => Nu8Status::Inactive,
    };
    let network_support = match params.network_type() {
        NetworkType::Main => NetworkSupport::Unsupported,
        NetworkType::Test | NetworkType::Regtest => NetworkSupport::Supported,
    };

    Ok(QuantumSafeConditions {
        account_origin,
        nu8_status,
        network_support,
    })
}
