//! Spending an account's post-quantum transparent coins ([ZIP 333]) with the wallet's seed
//! (zcash/librustzcash#3673).
//!
//! A [`UnifiedSpendingKey`] carries no post-quantum key: ZIP 333 derives those from the seed
//! alone. So a software account, derived from the wallet's seed, builds its transactions from
//! the seed: [`spending_keys`] derives the account's spending key from it and adds a
//! [`SeedPqSigner`] that holds every post-quantum key the wallet registered for the account, with
//! the key origin upstream reports for it ([`WalletRead::get_pq_spending_key_origins`],
//! zcash/librustzcash#3710).
//! [`spend_policy`] lets the proposals of such an account select its post-quantum coins after
//! its shielded funds; every other account (Ledger, Keystone, view-only) keeps the shielded-only
//! policy and never selects them.
//!
//! [ZIP 333]: https://zips.z.cash/zip-0333

use std::fmt;

use secrecy::{ExposeSecret, SecretVec};
use zcash_client_backend::data_api::{
    Account, AccountSource, WalletRead,
    error::Error as DataApiError,
    wallet::{
        SpendingKeys,
        input_selection::{SpendPolicy, TransparentSpendPolicy},
    },
};
use zcash_client_sqlite::{AccountUuid, error::SqliteClientError};
use zcash_keys::keys::{
    DerivationError, UnifiedSpendingKey,
    transparent::pq::{PqDerivationError, PqSignError, SeedPqSigner},
};
use zcash_protocol::consensus::Parameters;
use zip32::fingerprint::SeedFingerprint;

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
    /// ZIP 32 refused to derive the account's unified spending key.
    Derivation(DerivationError),
    /// ZIP 333 refused to derive the account's post-quantum signer.
    PqDerivation(PqDerivationError),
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
            Self::UnknownAccount
            | Self::Derivation(_)
            | Self::PqDerivation(_)
            | Self::Wallet(_) => None,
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
            Self::PqDerivation(e) => {
                write!(f, "Unable to derive a post-quantum key of the account: {e}")
            }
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
            Self::Derivation(e) => Some(e),
            Self::PqDerivation(e) => Some(e),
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
        Self::PqDerivation(e)
    }
}

/// Derives from `seed` the keys that build the transactions of a proposal for `account`.
///
/// Preconditions: None.
///
/// Inputs:
/// - `db`: the wallet.
/// - `params`: the network the account's spending key is derived for.
/// - `account`: the account the proposal was made for.
/// - `seed`: the seed `account` was derived from. It moves into the returned signer, which holds
///   it in a [`SecretVec`] and so erases it when it is dropped; on an error it is dropped, and so
///   erased, before this returns. It never reaches a log or an error.
///
/// Outputs: the account's [`UnifiedSpendingKey`] at its ZIP 32 index, with a [`SeedPqSigner`]
/// that holds every post-quantum key the wallet registered for the account, each with the ZIP 333
/// key origin [`WalletRead::get_pq_spending_key_origins`] gives for it. A post-quantum coin of the
/// proposal whose key is not registered gets no key: building the proposal then fails with
/// `PqSigningKeyUnavailable`, as `zcash_client_backend` reports it. Errors: `UnknownAccount`,
/// `NoSeedDerivation` for an account with no recorded seed derivation, `SeedMismatch` for a seed
/// whose fingerprint is not the account's (including a seed of a length ZIP 32 gives no
/// fingerprint), `Derivation`, `PqDerivation` or `Wallet`.
///
/// Side effects: None. The signer derives each key when it signs, and refuses a key whose public
/// key is not the registered one.
pub(crate) fn spending_keys<DbT, P>(
    db: &DbT,
    params: &P,
    account: AccountUuid,
    seed: SecretVec<u8>,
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
    let usk =
        UnifiedSpendingKey::from_seed(params, seed.expose_secret(), derivation.account_index())
            .map_err(PqSpendError::Derivation)?;

    let signer = registered_signer(db, account, seed)?;
    Ok(SpendingKeys::from_unified_spending_key(usk).with_pq_signer(signer))
}

/// A [`SeedPqSigner`] for `seed` holding every post-quantum key the wallet registered for
/// `account`, each with the key origin [`WalletRead::get_pq_spending_key_origins`] gives for it.
///
/// Errors: `PqDerivation` for a seed of a length ZIP 32 does not accept, `Wallet` when the origins
/// cannot be read.
fn registered_signer<DbT>(
    db: &DbT,
    account: AccountUuid,
    seed: SecretVec<u8>,
) -> Result<SeedPqSigner, PqSpendError>
where
    DbT: WalletRead<AccountId = AccountUuid, Error = SqliteClientError>,
{
    let mut signer = SeedPqSigner::new(seed)?;
    for (public_key, origin) in db.get_pq_spending_key_origins(account)? {
        signer.register(origin, public_key);
    }
    Ok(signer)
}
