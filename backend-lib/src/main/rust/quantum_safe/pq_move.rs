//! The move of an account's funds to its own post-quantum P2SH receiver (zcash/librustzcash#3679).
//!
//! [`propose_pq_move`] proposes the move as one version 7 transaction that pays the receiver at
//! external key index zero, and [`quote_pq_move`] returns the fee that proposal would charge.
//! Both are `zcash_client_backend`'s `propose_move_to_pq_receiver` and
//! `quote_move_to_pq_receiver`, run only while the account's Quantum Safe conditions hold, and
//! with their failures sorted into the categories the Kotlin SDK reports as typed exceptions
//! ([`PqMoveError::reason`]). Upstream does not check the move against the ZIP 218 shielded
//! action limits when proposing or quoting it, so both do ([`within_action_limits`]).
//!
//! The fee comes out of the post-quantum payment, and the change of a partial shielded move goes
//! to the account's Ironwood pool. The move spends no post-quantum coin, so the post-quantum
//! signer that the SDK's `createProposedTransactions` derives from the seed signs nothing in it:
//! the account's spending key, derived from the same seed, signs the move.

use std::fmt;

use zcash_client_backend::{
    data_api::{
        InputSource, MaxSpendMode, WalletRead,
        error::Error as DataApiError,
        wallet::{
            ConfirmationsPolicy,
            pq_transfer::{
                PqTransferAmount, PqTransferSources, propose_move_to_pq_receiver,
                quote_move_to_pq_receiver,
            },
        },
    },
    fees::{ChangeError, StandardFeeRule},
    proposal::{Proposal, ProposalError},
};
use zcash_client_sqlite::{AccountUuid, error::SqliteClientError};
use zcash_protocol::{ShieldedPool, consensus::Parameters, value::Zatoshis};

use super::receivers::{PqReceiversError, require_conditions};

#[cfg(test)]
mod tests;

/// The value of a draw that leaves its pool out of the move.
pub(crate) const DRAW_OMITTED: i64 = -1;

/// The value of a draw that moves everything spendable in its pool.
pub(crate) const DRAW_ALL: i64 = -2;

/// The number of draws the Kotlin SDK sends: one per source pool, in the order transparent
/// (P2PKH and P2SH), Sapling, Orchard, Ironwood.
const DRAW_COUNT: usize = 4;

/// A source pool of the move.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum MovePool {
    /// The account's P2PKH and P2SH coins.
    Transparent,
    /// A shielded pool.
    Shielded(ShieldedPool),
}

impl MovePool {
    /// The name the pool crosses JNI as, matching the Kotlin `TransactionPool` constants.
    pub(crate) fn name(self) -> &'static str {
        match self {
            Self::Transparent => "TRANSPARENT",
            Self::Shielded(pool) => crate::shielded_pool_name(pool),
        }
    }
}

/// Reads the draws the Kotlin SDK sends over JNI: one per source pool, in the order transparent,
/// Sapling, Orchard, Ironwood. Each is [`DRAW_OMITTED`], [`DRAW_ALL`] (everything spendable) or
/// an exact non-negative amount in zatoshis.
///
/// Fails with [`InvalidDraws`] for a wrong number of draws or a value that is none of these.
pub(crate) fn sources_from_draws(draws: &[i64]) -> Result<PqTransferSources, InvalidDraws> {
    let [transparent, sapling, orchard, ironwood] =
        <[i64; DRAW_COUNT]>::try_from(draws).map_err(|_| InvalidDraws)?;
    Ok(PqTransferSources::new(
        draw(transparent)?,
        draw(sapling)?,
        draw(orchard)?,
        draw(ironwood)?,
    ))
}

fn draw(value: i64) -> Result<Option<PqTransferAmount>, InvalidDraws> {
    match value {
        DRAW_OMITTED => Ok(None),
        DRAW_ALL => Ok(Some(PqTransferAmount::All(MaxSpendMode::MaxSpendable))),
        exact => Zatoshis::from_nonnegative_i64(exact)
            .map(|amount| Some(PqTransferAmount::Exact(amount)))
            .map_err(|_| InvalidDraws),
    }
}

/// The draws sent over JNI are not one per source pool, or one of them is not a draw.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct InvalidDraws;

impl fmt::Display for InvalidDraws {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("The post-quantum move draws are not one valid draw per source pool")
    }
}

impl std::error::Error for InvalidDraws {}

/// Why the move could not be proposed or priced.
///
/// No variant and no message carries an address or a key.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub(crate) enum PqMoveError {
    /// The move is not available for the account: a Quantum Safe condition does not hold, NU8 is
    /// not active at the target height, the account's post-quantum receiver at index zero is not
    /// provisioned, or the account has no Ironwood receiver for the change of the move.
    NotAvailable,
    /// What the move draws does not cover its fee and a post-quantum payment of at least the
    /// relay dust threshold.
    BelowFee,
    /// The move asks a pool for more than the wallet can spend from it.
    ExceedsSpendable(MovePool),
    /// The pool cannot be drawn from with the requested amount: an exact transparent amount, or a
    /// pool this build cannot spend.
    InvalidSource(MovePool),
    /// The selection cannot be spent in one transaction without linking an ephemeral address to
    /// other wallet activity.
    MixedInputs(String),
    /// The wallet has not scanned enough of the chain.
    SyncRequired,
    /// The move's transaction would not fit in a block, or from NU7 exceeds a ZIP 218 shielded
    /// action limit, with the upstream description.
    TooLarge(String),
    /// The wallet has no such account.
    UnknownAccount,
    /// Any other failure, described by `zcash_client_backend`.
    Other(String),
}

impl PqMoveError {
    /// The stable category the Kotlin `PqMoveRejectedException.reason` carries for this failure,
    /// or `None` for a failure reported as the generic exception.
    ///
    /// These strings are the JNI contract with the `PqMoveRejectedException` constants.
    pub(crate) fn reason(&self) -> Option<&'static str> {
        match self {
            Self::NotAvailable => Some("not_active"),
            Self::BelowFee => Some("below_fee"),
            Self::ExceedsSpendable(_) => Some("exceeds_spendable"),
            Self::InvalidSource(_) => Some("invalid_source"),
            Self::MixedInputs(_) => Some("mixed_inputs"),
            Self::SyncRequired => Some("sync_required"),
            Self::TooLarge(_) => Some("too_large"),
            Self::UnknownAccount | Self::Other(_) => None,
        }
    }

    /// The pool the failure is about, if it is about one.
    pub(crate) fn pool(&self) -> Option<MovePool> {
        match self {
            Self::ExceedsSpendable(pool) | Self::InvalidSource(pool) => Some(*pool),
            _ => None,
        }
    }
}

impl fmt::Display for PqMoveError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::NotAvailable => f.write_str("The post-quantum move is not available."),
            Self::BelowFee => f.write_str("The post-quantum move does not cover its fee."),
            Self::ExceedsSpendable(pool) => write!(
                f,
                "The post-quantum move asks {} for more than is spendable.",
                pool.name()
            ),
            Self::InvalidSource(pool) => write!(
                f,
                "{} cannot be a source of the post-quantum move with this amount.",
                pool.name()
            ),
            Self::MixedInputs(detail) | Self::TooLarge(detail) => f.write_str(detail),
            Self::SyncRequired => {
                f.write_str("The wallet must sync before proposing the post-quantum move.")
            }
            Self::UnknownAccount => f.write_str("The wallet has no such account."),
            Self::Other(description) => {
                write!(f, "Error proposing the post-quantum move: {description}")
            }
        }
    }
}

impl std::error::Error for PqMoveError {}

impl From<PqReceiversError> for PqMoveError {
    fn from(e: PqReceiversError) -> Self {
        match e {
            PqReceiversError::UnknownAccount => Self::UnknownAccount,
            e if e.unavailable().is_some() => Self::NotAvailable,
            e => Self::Other(e.to_string()),
        }
    }
}

/// Proposes moving `sources` of `account` to its own post-quantum P2SH receiver at external key
/// index zero, in one version 7 transaction.
///
/// Preconditions: None.
///
/// Inputs:
/// - `db`: the wallet.
/// - `params`: the network the conditions are judged on. The JNI passes the network the wallet
///   was opened for.
/// - `account`: the account whose funds move.
/// - `sources`: how much moves from each pool ([`sources_from_draws`]).
///
/// Outputs: a single-step proposal whose only payment is to the receiver, carrying what the
/// sources draw minus the fee, with any change of an exact shielded draw in one Ironwood note.
/// Errors: any [`PqMoveError`] variant; [`PqMoveError::TooLarge`] also from NU7 for a proposal
/// over a ZIP 218 shielded action limit ([`within_action_limits`]).
///
/// Side effects: none; the wallet is only read.
pub(crate) fn propose_pq_move<DbT, P>(
    db: &DbT,
    params: &P,
    account: AccountUuid,
    sources: PqTransferSources,
) -> Result<Proposal<StandardFeeRule, DbT::NoteRef>, PqMoveError>
where
    DbT: WalletRead<AccountId = AccountUuid, Error = SqliteClientError>
        + InputSource<AccountId = AccountUuid, Error = SqliteClientError>,
    DbT::NoteRef: fmt::Display,
    P: Parameters,
{
    require_conditions(db, params, account)?;
    let proposal =
        propose_move_to_pq_receiver(db, params, account, sources, ConfirmationsPolicy::default())
            .map_err(classify)?;
    within_action_limits(&proposal, params)?;
    Ok(proposal)
}

/// Returns the fee [`propose_pq_move`] would charge for the same arguments, also when that fee
/// would leave no payment.
///
/// Upstream's quote returns the fee alone, without the proposal the ZIP 218 limits are checked
/// on, so this proposes the same move as well and checks that proposal
/// ([`within_action_limits`]). When the move would not cover its fee no proposal exists, and the
/// quote is returned unchecked, as [`propose_pq_move`] refuses that move anyway
/// ([`PqMoveError::BelowFee`]).
///
/// Preconditions, inputs and side effects are those of [`propose_pq_move`]. Errors: any
/// [`PqMoveError`] variant but [`PqMoveError::BelowFee`].
pub(crate) fn quote_pq_move<DbT, P>(
    db: &DbT,
    params: &P,
    account: AccountUuid,
    sources: PqTransferSources,
) -> Result<Zatoshis, PqMoveError>
where
    DbT: WalletRead<AccountId = AccountUuid, Error = SqliteClientError>
        + InputSource<AccountId = AccountUuid, Error = SqliteClientError>,
    DbT::NoteRef: fmt::Display,
    P: Parameters,
{
    require_conditions(db, params, account)?;
    let fee =
        quote_move_to_pq_receiver(db, params, account, sources, ConfirmationsPolicy::default())
            .map_err(classify)?;
    if let Ok(proposal) =
        propose_move_to_pq_receiver(db, params, account, sources, ConfirmationsPolicy::default())
    {
        within_action_limits(&proposal, params)?;
    }
    Ok(fee)
}

/// Refuses `proposal` as [`PqMoveError::TooLarge`] when, from NU7 at its target height, a step
/// exceeds a ZIP 218 shielded action limit, which upstream's post-quantum transfer does not check
/// (`Proposal::check_shielded_action_limits`).
fn within_action_limits<NoteRef, P: Parameters>(
    proposal: &Proposal<StandardFeeRule, NoteRef>,
    params: &P,
) -> Result<(), PqMoveError> {
    proposal
        .check_shielded_action_limits(params)
        .map_err(classify_proposal_error)
}

/// Sorts a failure of `zcash_client_backend`'s post-quantum transfer into the [`PqMoveError`] it
/// describes.
pub(crate) fn classify<DE, TE, SE, FE, CE, N>(
    error: DataApiError<DE, TE, SE, FE, CE, N>,
) -> PqMoveError
where
    DataApiError<DE, TE, SE, FE, CE, N>: fmt::Display,
{
    match error {
        DataApiError::ScanRequired => PqMoveError::SyncRequired,
        DataApiError::InsufficientFunds { .. }
        | DataApiError::Change(ChangeError::InsufficientFunds { .. }) => PqMoveError::BelowFee,
        DataApiError::Proposal(error) => classify_proposal_error(error),
        other => PqMoveError::Other(other.to_string()),
    }
}

fn classify_proposal_error(error: ProposalError) -> PqMoveError {
    match error {
        ProposalError::IncompatibleTxVersion(_)
        | ProposalError::PqTransferNoReceiver
        | ProposalError::PqTransferNoIronwoodReceiver => PqMoveError::NotAvailable,
        ProposalError::PqPaymentBelowDustThreshold { .. } => PqMoveError::BelowFee,
        ProposalError::PqTransferInsufficientSource { pool, .. } => {
            PqMoveError::ExceedsSpendable(MovePool::Shielded(pool))
        }
        ProposalError::PqTransferExactLegacyUnsupported => {
            PqMoveError::InvalidSource(MovePool::Transparent)
        }
        ProposalError::PqTransferSourceUnsupported(pool) => {
            PqMoveError::InvalidSource(MovePool::Shielded(pool))
        }
        error @ ProposalError::EphemeralAddressLinkability => {
            PqMoveError::MixedInputs(error.to_string())
        }
        error @ (ProposalError::TransactionTooLarge { .. }
        | ProposalError::ShieldedActionLimitExceeded(_)) => {
            PqMoveError::TooLarge(error.to_string())
        }
        other => PqMoveError::Other(other.to_string()),
    }
}
