//! The account's post-quantum P2SH receivers ([ZIP 333]) and its post-quantum address.
//!
//! No party can derive a post-quantum public key from public data, so the wallet holds only the
//! receivers that the holder of the seed gives it. [`provision_pq_receivers`] derives the
//! receivers the wallet asks for from the seed and stores them, and registers the public key of
//! the receiver at external key index zero so that the wallet can spend its coins;
//! [`pq_address`] then returns the account's post-quantum-only Unified Address, issuing the first
//! one from the stored receivers.
//!
//! Both require the [`QuantumSafeConditions`](super::QuantumSafeConditions) of the account to
//! hold, as the Kotlin SDK's gate does: a seed-derived account, NU8 active at the block after the
//! chain tip, and a network other than mainnet (ZIP 333 derives no mainnet key while its context
//! string is provisional).
//!
//! [ZIP 333]: https://zips.z.cash/zip-0333

use std::{collections::BTreeMap, fmt, ops::RangeInclusive};

use rusqlite::{OptionalExtension, named_params};
use secrecy::{ExposeSecret, SecretVec};
use transparent::bundle::pq::{
    Scheme,
    bonsai::{KeyMode, PublicKey},
};
use zcash_client_backend::data_api::{
    Account, AccountSource, PqReceiverRequest, WalletRead, WalletWrite,
};
use zcash_client_sqlite::{
    AccountUuid, ExtensionTransaction, WalletDb, error::SqliteClientError, util::Clock,
};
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
    /// ZIP 333 refused to derive a key of the account.
    Derivation(PqDerivationError),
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
            Self::UnknownAccount | Self::SeedMismatch | Self::Derivation(_) | Self::Wallet(_) => {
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
/// held them all, and holds the public key of the receiver at external key index zero. Errors:
/// any [`PqReceiversError`] variant; `SeedMismatch` also covers a `seed` that has no ZIP 32 seed
/// fingerprint.
///
/// Side effects: a first database transaction checks the conditions and the seed, reads the
/// wallet's [`WalletRead::pq_p2sh_receiver_request`] and reads whether the key of index zero is
/// registered ([`index_zero_key_registered`]). When the wallet lacks no receiver and the key is
/// registered, nothing more is done: the usual call, which derives no key. Otherwise the missing
/// receivers, and the key of index zero if it is not registered, are derived with no database
/// transaction open, so the slow ZIP 333 derivation holds no SQLite lock; it still occupies the
/// calling thread, which in the Kotlin SDK is its single database thread. A second transaction
/// checks the conditions again, reads the request again, stores the requested receivers with
/// [`WalletWrite::store_pq_p2sh_receivers`], deriving inside it only the receivers of key
/// indices that the request gained in between, and registers the public key of index zero with
/// [`WalletWrite::register_pq_spending_key`] unless it is registered by then. Only index zero is
/// registered: ZIP 333's initial restrictions keep a wallet on the receiver of external key index
/// zero, so the wallet spends only the coins paid to it. On an error nothing is stored. Calling it
/// again is harmless.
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
    let (account_index, request, key_registered) =
        db.transactionally_with_extension(|wdb, ext| {
            let (account_index, request) = pending_request(wdb, params, account, &seed)?;
            let key_registered = index_zero_key_registered(ext, account)? == Some(true);
            Ok::<_, PqReceiversError>((account_index, request, key_registered))
        })?;
    if request.is_none() && key_registered {
        return Ok(());
    }
    let deriver = Deriver::new(seed, params, account_index)?;
    let mut derived = DerivedReceivers::new();
    if let Some(request) = &request {
        deriver.derive_missing(request.indices(), &mut derived)?;
    }
    if !key_registered {
        deriver.derive_missing(&(PqKeyIndex::ZERO..=PqKeyIndex::ZERO), &mut derived)?;
    }
    store_derived(db, params, account, &deriver, &mut derived)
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
pub(super) fn index_zero_key_registered(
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

/// The public key ZIP 333 derives from `seed` for the post-quantum receiver at external key
/// index zero of the account at ZIP 32 index `account_index` on `params`, in the key mode the SDK
/// provisions. `seed` is erased when this returns.
pub(super) fn index_zero_public_key<P: Parameters>(
    seed: SecretVec<u8>,
    params: &P,
    account_index: zip32::AccountId,
) -> Result<PublicKey, PqReceiversError> {
    let deriver = Deriver::new(seed, params, account_index)?;
    let mut derived = DerivedReceivers::new();
    deriver.derive_missing(&(PqKeyIndex::ZERO..=PqKeyIndex::ZERO), &mut derived)?;
    Ok(derived[&PqKeyIndex::ZERO.to_u32()])
}

/// The public keys derived so far, by key index.
type DerivedReceivers = BTreeMap<u32, PublicKey>;

/// Derives the external-scope post-quantum P2SH receivers of one account from its seed.
///
/// It holds the seed in a [`SecretVec`] inside the [`SeedPqSigner`], so the seed is erased when
/// it is dropped.
struct Deriver<'a, P> {
    signer: SeedPqSigner,
    params: &'a P,
    account_index: zip32::AccountId,
}

impl<'a, P: Parameters> Deriver<'a, P> {
    /// Takes `seed` for the account at ZIP 32 index `account_index` on `params`.
    ///
    /// Fails with [`PqReceiversError::Derivation`] if `seed` is not a ZIP 32 seed; `seed` is
    /// erased either way.
    fn new(
        seed: SecretVec<u8>,
        params: &'a P,
        account_index: zip32::AccountId,
    ) -> Result<Self, PqReceiversError> {
        Ok(Self {
            signer: SeedPqSigner::new(seed).map_err(PqReceiversError::Derivation)?,
            params,
            account_index,
        })
    }

    /// Derives into `derived` the public key of every index in `indices` that it lacks.
    fn derive_missing(
        &self,
        indices: &RangeInclusive<PqKeyIndex>,
        derived: &mut DerivedReceivers,
    ) -> Result<(), PqReceiversError> {
        for index in indices.start().to_u32()..=indices.end().to_u32() {
            if derived.contains_key(&index) {
                continue;
            }
            let key_index = PqKeyIndex::from_u32(index).ok_or_else(|| {
                PqReceiversError::Wallet(SqliteClientError::CorruptedData(format!(
                    "{index} is not a post-quantum key index"
                )))
            })?;
            let origin = PqKeyOrigin::zip333(
                self.params.network_type(),
                self.account_index,
                Scope::External,
                key_index,
                Scheme::BONSAI,
                KeyMode::default(),
            );
            let public_key = self
                .signer
                .public_key(&origin)
                .map_err(PqReceiversError::Derivation)?;
            derived.insert(index, public_key);
        }
        Ok(())
    }
}

/// In one database transaction: fails unless the conditions of `account` hold and `seed` is the
/// seed it was derived from, and returns its ZIP 32 account index with the receivers the wallet
/// requests, `None` if the wallet lacks none.
fn pending_request<DbT, P>(
    wdb: &DbT,
    params: &P,
    account: AccountUuid,
    seed: &SecretVec<u8>,
) -> Result<(zip32::AccountId, Option<PqReceiverRequest<AccountUuid>>), PqReceiversError>
where
    DbT: WalletRead<AccountId = AccountUuid, Error = SqliteClientError>,
    P: Parameters,
{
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
    Ok((
        derivation.account_index(),
        wdb.pq_p2sh_receiver_request(account)?,
    ))
}

/// In one database transaction: checks the conditions of `account` again, reads the wallet's
/// request again, derives into `derived` the keys of the indices it lacks (only those the request
/// gained since `derived` was filled), stores the requested receivers and, unless it is
/// registered already, registers the public key of external key index zero, derived into
/// `derived` too if it lacks it.
fn store_derived<PDb, P, CL, R>(
    db: &mut WalletDb<rusqlite::Connection, PDb, CL, R>,
    params: &P,
    account: AccountUuid,
    deriver: &Deriver<'_, P>,
    derived: &mut DerivedReceivers,
) -> Result<(), PqReceiversError>
where
    PDb: Parameters,
    P: Parameters,
    CL: Clock,
    R: rand::Rng,
{
    db.transactionally_with_extension(|wdb, ext| {
        require_conditions(wdb, params, account)?;
        if let Some(request) = wdb.pq_p2sh_receiver_request(account)? {
            deriver.derive_missing(request.indices(), derived)?;
            let receivers = derived
                .range(request.indices().start().to_u32()..=request.indices().end().to_u32())
                .map(|(_, public_key)| pq_receiver(public_key))
                .collect::<Vec<_>>();
            wdb.store_pq_p2sh_receivers(account, *request.indices().start(), &receivers)?;
        }
        if index_zero_key_registered(ext, account)? == Some(true) {
            return Ok(());
        }
        let index_zero = PqKeyIndex::ZERO..=PqKeyIndex::ZERO;
        deriver.derive_missing(&index_zero, derived)?;
        let public_key = derived[&PqKeyIndex::ZERO.to_u32()];
        wdb.register_pq_spending_key(account, PqKeyIndex::ZERO, public_key, KeyMode::default())?;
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
