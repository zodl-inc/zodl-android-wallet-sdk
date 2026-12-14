//! The account's post-quantum P2SH receivers ([ZIP 333]) and its post-quantum address.
//!
//! No party can derive a post-quantum public key from public data, so the wallet holds only the
//! receivers that the holder of the seed gives it. [`provision_pq_receivers`] derives the
//! receivers the wallet asks for from the seed and stores them; [`pq_address`] then returns the
//! account's post-quantum-only Unified Address, issuing the first one from the stored receivers.
//!
//! Both require the [`QuantumSafeConditions`](super::QuantumSafeConditions) of the account to
//! hold, as the Kotlin SDK's gate does: a seed-derived account, NU8 active at the block after the
//! chain tip, and a network other than mainnet (ZIP 333 derives no mainnet key while its context
//! string is provisional).
//!
//! [ZIP 333]: https://zips.z.cash/zip-0333

use std::fmt;

use secrecy::{ExposeSecret, SecretVec};
use transparent::bundle::pq::{Scheme, bonsai::KeyMode};
use zcash_client_backend::data_api::{Account, AccountSource, WalletRead, WalletWrite};
use zcash_client_sqlite::{AccountUuid, WalletDb, error::SqliteClientError, util::Clock};
use zcash_keys::{
    address::UnifiedAddress,
    keys::{
        UnifiedAddressRequest,
        transparent::pq::{PqDerivationError, PqKeyIndex, PqKeyOrigin, SeedPqSigner, pq_receiver},
    },
};
use zcash_protocol::consensus::Parameters;
use zip32::{Scope, fingerprint::SeedFingerprint};

use super::{AccountOrigin, ConditionsError, NetworkSupport, Nu8Status, quantum_safe_conditions};

#[cfg(test)]
mod tests;

/// Why the account's post-quantum receivers could not be stored, or its post-quantum address
/// could not be returned.
///
/// No variant and no message carries the seed or any key material.
#[derive(Debug)]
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
    /// ZIP 333 refused to derive a key of the account.
    Derivation(PqDerivationError),
    /// The wallet could not be read or written.
    Wallet(SqliteClientError),
}

impl PqReceiversError {
    /// Whether the error says the move is not available for the account, rather than that
    /// something failed: the Kotlin SDK reports these as its "not active" exception.
    pub(crate) fn is_unavailable(&self) -> bool {
        matches!(
            self,
            Self::NotSeedAccount | Self::UpgradeInactive | Self::UnsupportedNetwork
        )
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
            Self::Derivation(e) => write!(f, "Unable to derive a post-quantum key: {e}"),
            Self::Wallet(e) => write!(f, "Error while accessing post-quantum receivers: {e}"),
        }
    }
}

impl std::error::Error for PqReceiversError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Derivation(e) => Some(e),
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
fn require_conditions<DbT, P>(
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
        debug_assert!(conditions.all_hold());
        Ok(())
    }
}

/// Stores the post-quantum P2SH receivers that the wallet lacks for `account`, derived from
/// `seed` under [ZIP 333].
///
/// Preconditions: None.
///
/// Inputs:
/// - `db`: the wallet.
/// - `params`: the network the conditions are judged on and the keys are derived for. The JNI
///   passes the network the wallet was opened for; tests pass others.
/// - `account`: the account to provision.
/// - `seed`: the seed `account` was derived from. It is dropped, and so erased, before this
///   returns, and it never reaches a log or an error.
///
/// Outputs: `Ok(())` once the wallet holds every receiver it asks for, including when it already
/// held them all. Errors:
/// - [`PqReceiversError::UnknownAccount`] for an account the wallet does not know.
/// - [`PqReceiversError::NotSeedAccount`], [`PqReceiversError::UpgradeInactive`],
///   [`PqReceiversError::UnsupportedNetwork`] when a condition does not hold.
/// - [`PqReceiversError::SeedMismatch`] when the fingerprint of `seed` is not the account's.
/// - [`PqReceiversError::Derivation`] when ZIP 333 refuses to derive a key (such as a seed that is
///   not a ZIP 32 seed).
/// - [`PqReceiversError::Wallet`] when the wallet cannot be read or written, including a receiver
///   that differs from the one stored at the same key index.
///
/// Side effects: in one database transaction, reads the wallet's
/// [`WalletRead::pq_p2sh_receiver_request`] and stores the requested receivers with
/// [`WalletWrite::store_pq_p2sh_receivers`]. On an error nothing is stored. Calling it again is
/// harmless: a wallet that lacks no receiver stores nothing.
///
/// [ZIP 333]: https://zips.z.cash/zip-0333
pub(crate) fn provision_pq_receivers<PDb, P, CL, R>(
    db: &mut WalletDb<rusqlite::Connection, PDb, CL, R>,
    params: &P,
    account: AccountUuid,
    seed: SecretVec<u8>,
) -> Result<(), PqReceiversError>
where
    PDb: Parameters,
    P: Parameters,
    CL: Clock,
    R: rand::Rng,
{
    db.transactionally(|wdb| {
        require_conditions(wdb, params, account)?;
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

        let Some(request) = wdb.pq_p2sh_receiver_request(account)? else {
            return Ok(());
        };
        let signer = SeedPqSigner::new(seed).map_err(PqReceiversError::Derivation)?;
        let start = *request.indices().start();
        // Every integer between two key indices is a key index, so nothing is filtered out.
        let receivers = (start.to_u32()..=request.indices().end().to_u32())
            .filter_map(PqKeyIndex::from_u32)
            .map(|index| {
                let origin = PqKeyOrigin::new(
                    params.network_type(),
                    derivation.account_index(),
                    Scope::External,
                    index,
                    Scheme::BONSAI,
                    KeyMode::default(),
                );
                signer
                    .public_key(&origin)
                    .map(|public_key| pq_receiver(&public_key))
                    .map_err(PqReceiversError::Derivation)
            })
            .collect::<Result<Vec<_>, _>>()?;
        wdb.store_pq_p2sh_receivers(account, start, &receivers)?;
        Ok(())
    })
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
/// - [`PqReceiversError::UnknownAccount`] for an account the wallet does not know.
/// - [`PqReceiversError::NotSeedAccount`], [`PqReceiversError::UpgradeInactive`],
///   [`PqReceiversError::UnsupportedNetwork`] when a condition does not hold.
/// - [`PqReceiversError::Wallet`] when the wallet cannot be read or written.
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
