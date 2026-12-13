//! The conditions for the move to a post-quantum (Quantum Safe) address to be available for an
//! account.
//!
//! The move is available for an account only when all three hold: the account is derived from the
//! wallet's seed, the network upgrade that introduces post-quantum transparent addresses (NU8)
//! is active, and the network is not mainnet. This module computes them from the wallet database
//! and the network parameters; it neither derives the account's post-quantum address nor builds
//! the move.
//!
//! UPSTREAM(lrz): account post-quantum address in the wallet (COR-3357) and the move (COR-3362).
//! Until librustzcash can give the address and build the move, the Kotlin SDK keeps the move
//! unavailable whatever these conditions say (`QuantumSafeGate` in `sdk-lib`).

use zcash_client_backend::data_api::{Account, AccountSource, WalletRead};
use zcash_protocol::consensus::{NetworkType, NetworkUpgrade, Parameters};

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

/// Computes the [`QuantumSafeConditions`] of `account`, judging NU8 at the chain tip plus one, as
/// the pool migration's gate does.
///
/// Fails when the wallet has no such account, or when the wallet cannot be read.
pub(crate) fn quantum_safe_conditions<DbT, P>(
    db: &DbT,
    params: &P,
    account: DbT::AccountId,
) -> anyhow::Result<QuantumSafeConditions>
where
    DbT: WalletRead,
    DbT::Error: std::fmt::Display,
    P: Parameters,
{
    let account = db
        .get_account(account)
        .map_err(|e| anyhow::anyhow!("Error while fetching the account: {}", e))?
        .ok_or_else(|| anyhow::anyhow!("The wallet has no such account."))?;
    let account_origin = match account.source() {
        AccountSource::Derived { .. } => AccountOrigin::Seed,
        AccountSource::Imported { .. } => AccountOrigin::Imported,
    };

    let next_height = db
        .chain_height()
        .map_err(|e| anyhow::anyhow!("Error while fetching chain height: {}", e))?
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
