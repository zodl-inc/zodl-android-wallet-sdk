//! The account's post-quantum P2SH receivers ([ZIP 333]) and its post-quantum address.
//!
//! No party can derive a post-quantum public key from public data, so the wallet holds only the
//! receivers that the holder of the seed gives it. With its `pq-transparent` feature,
//! `zcash_client_sqlite` does that itself whenever it is given the seed: `init_wallet_db` stores
//! the receivers each account of the seed lacks and registers their public keys
//! (zcash/librustzcash#3703), and registers the keys of stored receivers that have none, as a
//! wallet provisioned by an earlier SDK build holds (#3734); `create_account` and
//! `import_account_hd` store and register the receiver at key index zero of the account they add
//! (#3723). [`provision_pq_receivers`] and [`provision_on_open`] are thin calls into the first;
//! [`pq_address`] returns the account's post-quantum-only Unified Address, issuing the first one
//! from the stored receivers.
//!
//! Both require the [`QuantumSafeConditions`](super::QuantumSafeConditions) of the account to
//! hold, as the Kotlin SDK's gate does: a seed-derived account, NU8 active at the block after the
//! chain tip, and a network other than mainnet.
//!
//! [ZIP 333]: https://zips.z.cash/zip-0333

use std::fmt;

#[cfg(test)]
use rusqlite::{OptionalExtension, named_params};
use secrecy::{ExposeSecret, SecretVec};
use zcash_client_backend::data_api::{Account, AccountSource, WalletRead, WalletWrite};
#[cfg(test)]
use zcash_client_sqlite::ExtensionTransaction;
use zcash_client_sqlite::{
    AccountUuid, WalletDb, error::SqliteClientError, util::Clock, wallet::init::init_wallet_db,
};
#[cfg(test)]
use zcash_keys::keys::transparent::pq::PqKeyIndex;
use zcash_keys::{address::UnifiedAddress, keys::UnifiedAddressRequest};
use zcash_protocol::consensus::Parameters;
use zip32::fingerprint::SeedFingerprint;

use super::{AccountOrigin, ConditionsError, NetworkSupport, Nu8Status, quantum_safe_conditions};

#[cfg(test)]
mod tests;

/// Why the account's post-quantum receivers could not be stored, or its post-quantum address
/// could not be returned.
///
/// No variant and no message carries the seed or any key material.
#[derive(Debug)]
#[non_exhaustive]
pub(crate) enum PqReceiversError {
    /// The wallet has no such account.
    UnknownAccount,
    /// The account is imported from a viewing key, so the wallet's seed derives no key of it.
    NotSeedAccount,
    /// NU8 is not active at the block after the wallet's chain tip, or the wallet has not scanned.
    UpgradeInactive,
    /// The network is mainnet, where ZIP 333 derives no key yet.
    UnsupportedNetwork,
    /// The seed is not the one the account was derived from.
    SeedMismatch,
    /// `init_wallet_db` failed while it provisioned the receivers. The text is upstream's
    /// description of the failure, which carries no seed or key.
    Provisioning(String),
    /// The wallet could not be read or written.
    Wallet(SqliteClientError),
}

/// Which Quantum Safe condition does not hold for the account, so that the move is not available
/// for it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Unavailable {
    /// The account is imported from a viewing key.
    NotSeedAccount,
    /// NU8 is not active at the block after the wallet's chain tip, or the wallet has not scanned.
    UpgradeInactive,
    /// The network is mainnet.
    UnsupportedNetwork,
}

impl PqReceiversError {
    /// The condition that does not hold when the error says the move is not available for the
    /// account, or `None` when something failed instead: the Kotlin SDK reports the former as its
    /// "not active" exception.
    pub(crate) fn unavailable(&self) -> Option<Unavailable> {
        match self {
            Self::NotSeedAccount => Some(Unavailable::NotSeedAccount),
            Self::UpgradeInactive => Some(Unavailable::UpgradeInactive),
            Self::UnsupportedNetwork => Some(Unavailable::UnsupportedNetwork),
            Self::UnknownAccount | Self::SeedMismatch | Self::Provisioning(_) | Self::Wallet(_) => {
                None
            }
        }
    }
}

impl fmt::Display for PqReceiversError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::UnknownAccount => f.write_str("The wallet has no such account."),
            Self::NotSeedAccount => {
                f.write_str("The account is not derived from the wallet's seed.")
            }
            Self::UpgradeInactive => {
                f.write_str("NU8 is not active at the block after the wallet's chain tip.")
            }
            Self::UnsupportedNetwork => {
                f.write_str("Post-quantum receivers are not supported on this network.")
            }
            Self::SeedMismatch => {
                f.write_str("The seed is not the one the account was derived from.")
            }
            Self::Provisioning(e) => {
                write!(f, "Error while provisioning post-quantum receivers: {e}")
            }
            Self::Wallet(e) => write!(f, "Error while accessing post-quantum receivers: {e}"),
        }
    }
}

impl std::error::Error for PqReceiversError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Wallet(e) => Some(e),
            _ => None,
        }
    }
}

impl From<rusqlite::Error> for PqReceiversError {
    fn from(e: rusqlite::Error) -> Self {
        Self::Wallet(SqliteClientError::DbError(e))
    }
}

impl From<SqliteClientError> for PqReceiversError {
    fn from(e: SqliteClientError) -> Self {
        match e {
            SqliteClientError::AccountUnknown => Self::UnknownAccount,
            e => Self::Wallet(e),
        }
    }
}

impl From<ConditionsError<SqliteClientError>> for PqReceiversError {
    fn from(e: ConditionsError<SqliteClientError>) -> Self {
        match e {
            ConditionsError::UnknownAccount => Self::UnknownAccount,
            ConditionsError::Wallet(e) => e.into(),
        }
    }
}

/// Fails unless the [`QuantumSafeConditions`](super::QuantumSafeConditions) of `account` hold,
/// with the first condition that does not, in the order: account origin, network, NU8. The
/// network comes before NU8 so that mainnet is refused as a network ZIP 333 derives no key on,
/// whatever the chain tip.
pub(super) fn require_conditions<DbT, P>(
    db: &DbT,
    params: &P,
    account: AccountUuid,
) -> Result<(), PqReceiversError>
where
    DbT: WalletRead<AccountId = AccountUuid, Error = SqliteClientError>,
    P: Parameters,
{
    let conditions = quantum_safe_conditions(db, params, account)?;
    if conditions.account_origin != AccountOrigin::Seed {
        Err(PqReceiversError::NotSeedAccount)
    } else if conditions.network_support != NetworkSupport::Supported {
        Err(PqReceiversError::UnsupportedNetwork)
    } else if conditions.nu8_status != Nu8Status::Active {
        Err(PqReceiversError::UpgradeInactive)
    } else {
        Ok(())
    }
}

/// Stores the post-quantum P2SH receivers that the wallet lacks for `account`, and registers
/// their spending keys, through upstream's provisioning in `init_wallet_db`.
///
/// Preconditions: None.
///
/// Inputs:
/// - `db`: the wallet.
/// - `params`: the network the conditions are judged on. The JNI passes the network the wallet
///   was opened for; tests pass others. Upstream derives the keys for the wallet's own network.
/// - `account`: the account to provision.
/// - `seed`: the seed `account` was derived from. It is dropped, and so erased, before this
///   returns, and it never reaches a log or an error.
///
/// Outputs: `Ok(())` once the wallet holds every receiver it asks for, and the public key of each
/// receiver it watches. Errors: any [`PqReceiversError`] variant; `SeedMismatch`
/// also covers a `seed` that has no ZIP 32 seed fingerprint.
///
/// Side effects: a first database transaction checks the conditions and the seed. Then
/// `init_wallet_db` with the seed answers the post-quantum receiver request of every account the
/// seed derives: it derives, stores and registers each requested receiver (zcash/librustzcash
/// #3703), and registers the key of each watched receiver stored without one, as a wallet
/// provisioned by an earlier SDK build holds at index zero (#3734). The SDK already passes the
/// seed to `init_wallet_db` whenever it opens the wallet with one, so this usually finds nothing
/// to do. Calling it again is harmless.
pub(crate) fn provision_pq_receivers<PDb, P, CL, R>(
    db: &mut WalletDb<rusqlite::Connection, PDb, CL, R>,
    params: &P,
    account: AccountUuid,
    seed: SecretVec<u8>,
) -> Result<(), PqReceiversError>
where
    PDb: Parameters + 'static,
    P: Parameters,
    CL: Clock + Clone + 'static,
    R: rand::Rng + Clone + 'static,
{
    db.transactionally(|wdb| {
        require_conditions(wdb, params, account)?;
        check_seed(wdb, account, &seed)
    })?;
    provision_on_open(db, seed)
}

/// Provisions the accounts of `seed` when the wallet is opened with it: `init_wallet_db` with the
/// seed stores the receivers each of them lacks and registers the keys of its receivers that
/// have none (see [`provision_pq_receivers`]).
///
/// Preconditions: the wallet's migrations have run.
///
/// Inputs: `db` is the wallet; `seed` the seed the wallet was opened with. It is erased when this
/// returns and never reaches a log or an error.
///
/// Outputs: `Ok(())`, or `Provisioning` with upstream's description of the failure. Unlike
/// [`provision_pq_receivers`] this checks no Quantum Safe condition: the caller decides on which
/// networks it runs.
///
/// Side effects: stores receivers and registers keys in the wallet database.
pub(crate) fn provision_on_open<P, CL, R>(
    db: &mut WalletDb<rusqlite::Connection, P, CL, R>,
    seed: SecretVec<u8>,
) -> Result<(), PqReceiversError>
where
    P: Parameters + 'static,
    CL: Clock + Clone + 'static,
    R: rand::Rng + Clone + 'static,
{
    init_wallet_db(db, Some(seed)).map_err(|e| PqReceiversError::Provisioning(e.to_string()))
}

/// Fails unless `seed` is the seed `account` was derived from.
fn check_seed<DbT>(
    wdb: &DbT,
    account: AccountUuid,
    seed: &SecretVec<u8>,
) -> Result<(), PqReceiversError>
where
    DbT: WalletRead<AccountId = AccountUuid, Error = SqliteClientError>,
{
    let derivation = match wdb
        .get_account(account)?
        .ok_or(PqReceiversError::UnknownAccount)?
        .source()
    {
        AccountSource::Derived { derivation, .. } => derivation.clone(),
        AccountSource::Imported { .. } => return Err(PqReceiversError::NotSeedAccount),
    };
    if SeedFingerprint::from_seed(seed.expose_secret()).as_ref()
        != Some(derivation.seed_fingerprint())
    {
        return Err(PqReceiversError::SeedMismatch);
    }
    Ok(())
}

/// Whether the wallet holds the spending key of the post-quantum receiver of `account` at
/// external key index zero: `Some(true)` when the key is registered, `Some(false)` when the
/// wallet holds the receiver without its key, as a wallet provisioned before the SDK registered
/// it does, and `None` when the wallet holds no such receiver.
///
/// The wallet's address metadata ([`WalletRead::get_transparent_address_metadata`]) does not
/// say whether a key is registered, so this reads the `pq_public_key` column that
/// [`WalletWrite::register_pq_spending_key`] sets and post-quantum coin selection requires,
/// through the read-only `ext` handle of the caller's database transaction.
#[cfg(test)]
pub(crate) fn index_zero_key_registered(
    ext: &ExtensionTransaction<'_>,
    account: AccountUuid,
) -> Result<Option<bool>, rusqlite::Error> {
    ext.query_row(
        "SELECT a.pq_public_key IS NOT NULL
         FROM addresses a
         JOIN accounts ON accounts.id = a.account_id
         WHERE accounts.uuid = :account_uuid
         AND a.pq_key_index = :key_index",
        named_params![
            ":account_uuid": &account.expose_uuid().as_bytes()[..],
            ":key_index": PqKeyIndex::ZERO.to_u32(),
        ],
        |row| row.get(0),
    )
    .optional()
}

/// Returns the account's most recently issued post-quantum-only Unified Address, and issues the
/// first one from its stored receivers when none is issued yet.
///
/// Preconditions: None.
///
/// Inputs:
/// - `db`: the wallet.
/// - `params`: the network the conditions are judged on and the keys are derived for. The JNI
///   passes the network the wallet was opened for; tests pass others.
/// - `account`: the account.
///
/// Outputs: `Ok(Some(address))`, or `Ok(None)` when the wallet holds no receiver it can issue
/// because [`provision_pq_receivers`] has not stored the account's receivers. Errors:
/// `UnknownAccount`, `NotSeedAccount`, `UpgradeInactive`, `UnsupportedNetwork` or `Wallet` of
/// [`PqReceiversError`].
///
/// Side effects: when no post-quantum address is issued yet and a stored receiver can be issued,
/// records it as issued at the chain tip, in the same database transaction as the read. Later
/// calls return that address again.
pub(crate) fn pq_address<PDb, P, CL, R>(
    db: &mut WalletDb<rusqlite::Connection, PDb, CL, R>,
    params: &P,
    account: AccountUuid,
) -> Result<Option<UnifiedAddress>, PqReceiversError>
where
    PDb: Parameters,
    P: Parameters,
    CL: Clock,
    R: rand::Rng,
{
    db.transactionally(|wdb| {
        require_conditions(wdb, params, account)?;
        if let Some(address) =
            wdb.get_last_generated_address_matching(account, UnifiedAddressRequest::PQ_P2SH_ONLY)?
        {
            return Ok(Some(address));
        }
        match wdb.get_next_available_address(account, UnifiedAddressRequest::PQ_P2SH_ONLY) {
            Ok(Some((address, _))) => Ok(Some(address)),
            Ok(None) => Err(PqReceiversError::UnknownAccount),
            Err(SqliteClientError::PqReceiversNotProvisioned(_)) => Ok(None),
            Err(e) => Err(e.into()),
        }
    })
}
