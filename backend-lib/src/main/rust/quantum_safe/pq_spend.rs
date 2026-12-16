//! Spending an account's post-quantum transparent coins ([ZIP 333]) with the wallet's seed
//! (zcash/librustzcash#3673).
//!
//! A [`UnifiedSpendingKey`] carries no post-quantum key: ZIP 333 derives those from the seed
//! alone. So a software account, derived from the wallet's seed, builds its transactions from
//! the seed: [`spending_keys`] derives the account's spending key from it and adds a
//! [`SeedPqSigner`] that holds the key origin of every post-quantum coin the proposal spends.
//! [`spend_policy`] lets the proposals of such an account select its post-quantum coins after
//! its shielded funds; every other account (Ledger, Keystone, view-only) keeps the shielded-only
//! policy and never selects them.
//!
//! [ZIP 333]: https://zips.z.cash/zip-0333

use std::{collections::BTreeSet, fmt};

use secrecy::{ExposeSecret, SecretVec};
use transparent::bundle::pq::{Scheme, bonsai::KeyMode};
use zcash_client_backend::{
    data_api::{
        Account, AccountSource, WalletRead, WalletWrite,
        error::Error as DataApiError,
        wallet::{
            SpendingKeys,
            input_selection::{SpendPolicy, TransparentSpendPolicy},
        },
    },
    proposal::Proposal,
};
use zcash_client_sqlite::{AccountUuid, WalletDb, error::SqliteClientError, util::Clock};
use zcash_keys::{
    address::TransparentReceiver,
    keys::{
        UnifiedSpendingKey,
        transparent::pq::{PqDerivationError, PqKeyIndex, PqKeyOrigin, PqSignError, SeedPqSigner},
    },
};
use zcash_protocol::consensus::Parameters;
use zip32::{Scope, fingerprint::SeedFingerprint};

use super::receivers::{PqReceiversError, index_zero_key_registered, index_zero_public_key};

#[cfg(test)]
mod tests;

/// The spend policy of the proposals of an account with the given source.
///
/// An account derived from the wallet's seed may spend its post-quantum coins, after its
/// shielded funds ([`TransparentSpendPolicy::any_account_pq_receiver`]): its transactions are
/// built from the seed, which derives their keys. Every other account keeps the shielded-only
/// default and so never selects a post-quantum coin: a hardware wallet signs through a PCZT, and
/// a view-only account cannot sign at all.
pub(crate) fn spend_policy(source: &AccountSource) -> SpendPolicy {
    match source {
        AccountSource::Derived { .. } => SpendPolicy::default()
            .with_transparent(TransparentSpendPolicy::any_account_pq_receiver()),
        AccountSource::Imported { .. } => SpendPolicy::default(),
    }
}

/// Why the keys for a proposal could not be derived from the seed, or why building it failed
/// while signing its post-quantum inputs.
///
/// No variant and no message carries the seed, a key or an outpoint.
#[derive(Debug)]
#[non_exhaustive]
pub(crate) enum PqSpendError {
    /// The wallet has no such account.
    UnknownAccount,
    /// The account records no derivation from a seed, so no seed derives its keys.
    NoSeedDerivation,
    /// The seed is not the one the account was derived from.
    SeedMismatch,
    /// ZIP 32 or ZIP 333 refused to derive a key of the account.
    Derivation(String),
    /// A post-quantum coin of the proposal has no key the signer could sign it with: the wallet
    /// holds no spending data for it, or its key is not the one the seed derives.
    PqKeyUnavailable,
    /// The post-quantum signer failed while signing.
    PqSigningFailed,
    /// The wallet could not be read.
    Wallet(SqliteClientError),
}

impl PqSpendError {
    /// The stable category the Kotlin `SeedSpendException.reason` carries for this failure, or
    /// `None` for a failure reported as the generic exception.
    ///
    /// These strings are the JNI contract with the `SeedSpendException` constants.
    pub(crate) fn reason(&self) -> Option<&'static str> {
        match self {
            Self::NoSeedDerivation => Some("no_seed_derivation"),
            Self::SeedMismatch => Some("seed_mismatch"),
            Self::PqKeyUnavailable => Some("pq_key_unavailable"),
            Self::PqSigningFailed => Some("pq_signing_failed"),
            Self::UnknownAccount | Self::Derivation(_) | Self::Wallet(_) => None,
        }
    }

    /// The failure that `error`, returned while the transactions of a proposal were built, is
    /// when it concerns the keys of the post-quantum inputs, or `None` for any other failure.
    ///
    /// A proposal whose post-quantum change has no receiver to go to
    /// (`PqChangeReceiverUnavailable`) is not a missing key, so it stays a generic failure.
    pub(crate) fn of_create_error<DE, TE, SE, FE, CE, N>(
        error: &DataApiError<DE, TE, SE, FE, CE, N>,
    ) -> Option<Self> {
        match error {
            DataApiError::PqSpendingDataUnavailable(_)
            | DataApiError::PqSignerNotConfigured
            | DataApiError::PqSigningKeyUnavailable(_) => Some(Self::PqKeyUnavailable),
            DataApiError::PqSigner(error) => match error.downcast_ref::<PqSignError>() {
                Some(PqSignError::KeyMismatch) => Some(Self::PqKeyUnavailable),
                _ => Some(Self::PqSigningFailed),
            },
            _ => None,
        }
    }
}

impl fmt::Display for PqSpendError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::UnknownAccount => f.write_str("The wallet has no such account."),
            Self::NoSeedDerivation => {
                f.write_str("The account is not derived from a seed, so a seed cannot sign for it.")
            }
            Self::SeedMismatch => {
                f.write_str("The seed is not the one the account was derived from.")
            }
            Self::Derivation(e) => write!(f, "Unable to derive a key of the account: {e}"),
            Self::PqKeyUnavailable => f.write_str(
                "A post-quantum coin of the proposal has no key the wallet's seed can sign it with.",
            ),
            Self::PqSigningFailed => {
                f.write_str("The post-quantum signer failed to sign the transaction.")
            }
            Self::Wallet(e) => write!(f, "Error while reading the account: {e}"),
        }
    }
}

impl std::error::Error for PqSpendError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Wallet(e) => Some(e),
            _ => None,
        }
    }
}

impl From<SqliteClientError> for PqSpendError {
    fn from(e: SqliteClientError) -> Self {
        match e {
            SqliteClientError::AccountUnknown => Self::UnknownAccount,
            e => Self::Wallet(e),
        }
    }
}

impl From<rusqlite::Error> for PqSpendError {
    fn from(e: rusqlite::Error) -> Self {
        Self::Wallet(SqliteClientError::DbError(e))
    }
}

impl From<PqDerivationError> for PqSpendError {
    fn from(e: PqDerivationError) -> Self {
        Self::Derivation(e.to_string())
    }
}

/// Derives from `seed` the keys that build the transactions of `proposal` for `account`.
///
/// Preconditions: None.
///
/// Inputs:
/// - `db`: the wallet.
/// - `params`: the network the keys are derived for.
/// - `account`: the account the proposal was made for.
/// - `seed`: the seed `account` was derived from. It moves into the returned signer, which holds
///   it in a [`SecretVec`] and so erases it when it is dropped; on an error it is dropped, and so
///   erased, before this returns. It never reaches a log or an error.
/// - `proposal`: the proposal to build.
///
/// Outputs: the account's [`UnifiedSpendingKey`] at its ZIP 32 index, with a [`SeedPqSigner`]
/// that holds the ZIP 333 key origin of every post-quantum coin the proposal spends, at the key
/// index the wallet records for the coin's receiver and in the regular key mode the SDK
/// provisions. A coin whose receiver has no recorded key index gets no origin: building the
/// proposal then fails with `PqSpendingDataUnavailable`, as `zcash_client_backend` reports it.
/// Errors: `UnknownAccount`, `NoSeedDerivation` for an account with no recorded seed derivation,
/// `SeedMismatch` for a seed whose fingerprint is not the account's (including a seed of a
/// length ZIP 32 gives no fingerprint), `Derivation` or `Wallet`.
///
/// Side effects: None. Each post-quantum key is derived once here and again when the signer
/// signs, which checks the registered public key against it.
pub(crate) fn spending_keys<DbT, P, FeeRuleT, NoteRef>(
    db: &DbT,
    params: &P,
    account: AccountUuid,
    seed: SecretVec<u8>,
    proposal: &Proposal<FeeRuleT, NoteRef>,
) -> Result<SpendingKeys, PqSpendError>
where
    DbT: WalletRead<AccountId = AccountUuid, Error = SqliteClientError>,
    P: Parameters,
{
    let derivation = db
        .get_account(account)?
        .ok_or(PqSpendError::UnknownAccount)?
        .source()
        .key_derivation()
        .cloned()
        .ok_or(PqSpendError::NoSeedDerivation)?;
    if SeedFingerprint::from_seed(seed.expose_secret()).as_ref()
        != Some(derivation.seed_fingerprint())
    {
        return Err(PqSpendError::SeedMismatch);
    }
    let account_index = derivation.account_index();
    let usk = UnifiedSpendingKey::from_seed(params, seed.expose_secret(), account_index)
        .map_err(|e| PqSpendError::Derivation(e.to_string()))?;

    let mut key_indices = BTreeSet::new();
    for step in proposal.steps() {
        for input in step.transparent_inputs() {
            let receiver = input.recipient();
            if matches!(receiver, TransparentReceiver::PqP2sh(_))
                && let Some(index) = db
                    .get_transparent_address_metadata(account, &receiver)?
                    .and_then(|metadata| metadata.pq_key_index())
            {
                key_indices.insert(index);
            }
        }
    }

    let mut signer = SeedPqSigner::new(seed)?;
    for index in key_indices {
        let origin = PqKeyOrigin::zip333(
            params.network_type(),
            account_index,
            Scope::External,
            index,
            Scheme::BONSAI,
            KeyMode::default(),
        );
        let public_key = signer.public_key(&origin)?;
        signer.register(origin, public_key);
    }

    Ok(SpendingKeys::from_unified_spending_key(usk).with_pq_signer(signer))
}

/// Registers the spending key of the post-quantum receiver of `account` at external key index
/// zero when the wallet holds that receiver without its key.
///
/// A wallet whose receivers were provisioned before the SDK registered that key holds its
/// post-quantum coins with no registered key, and `zcash_client_backend` selects no coin without
/// one, so they were never spendable. Registering the key here, from the seed of a send, makes
/// them selectable by the proposals made after it. It cannot add them to the proposal being
/// built, which was made before; that is why apps call `provisionPqReceivers` once after the
/// update, which registers the key as well.
///
/// Preconditions: None.
///
/// Inputs:
/// - `db`: the wallet.
/// - `params`: the network the key is derived for.
/// - `account`: the account of the proposal being built.
/// - `seed`: the seed of the send. A copy of it is held in a [`SecretVec`] while the key is
///   derived, and so erased when this returns; neither reaches a log or an error.
///
/// Outputs: `Ok(true)` when the key was registered, `Ok(false)` when there was nothing to do: an
/// unknown account, one not derived from a seed, a seed that is not the account's (the build
/// that follows reports it), no receiver at index zero, or its key registered already. Errors:
/// `Derivation` or `Wallet`.
///
/// Side effects: one database transaction reads the account and whether the key is registered.
/// Only when it is not, the key is derived with no transaction open, then registered with
/// [`WalletWrite::register_pq_spending_key`] in a second one.
pub(crate) fn register_missing_pq_spending_key<PDb, P, CL, R>(
    db: &mut WalletDb<rusqlite::Connection, PDb, CL, R>,
    params: &P,
    account: AccountUuid,
    seed: &SecretVec<u8>,
) -> Result<bool, PqSpendError>
where
    PDb: Parameters,
    P: Parameters,
    CL: Clock,
    R: rand::Rng,
{
    let account_index = db.transactionally_with_extension(|wdb, ext| {
        let Some(account) = wdb.get_account(account)? else {
            return Ok::<_, PqSpendError>(None);
        };
        let AccountSource::Derived { derivation, .. } = account.source() else {
            return Ok(None);
        };
        if SeedFingerprint::from_seed(seed.expose_secret()).as_ref()
            != Some(derivation.seed_fingerprint())
        {
            return Ok(None);
        }
        let registered = index_zero_key_registered(ext, account.id())?;
        Ok((registered == Some(false)).then(|| derivation.account_index()))
    })?;
    let Some(account_index) = account_index else {
        return Ok(false);
    };
    let public_key = index_zero_public_key(
        SecretVec::new(seed.expose_secret().clone()),
        params,
        account_index,
    )
    .map_err(|e| match e {
        PqReceiversError::Wallet(e) => PqSpendError::Wallet(e),
        e => PqSpendError::Derivation(e.to_string()),
    })?;
    db.transactionally(|wdb| {
        wdb.register_pq_spending_key(account, PqKeyIndex::ZERO, public_key, KeyMode::default())
    })?;
    Ok(true)
}
