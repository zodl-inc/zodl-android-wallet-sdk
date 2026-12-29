//! Locking and unlocking the balance a migration leaves behind, one shielded pool at a time.

use jni::sys::jint;
use rand::Rng;
use zcash_client_backend::{
    data_api::{
        InputSource, OutputLockStore, WalletRead,
        locking::LockError,
        wallet::{
            TargetHeight,
            input_selection::{LockFilter, LockedInputPolicy},
        },
    },
    wallet::{LockOwner, OutputRef},
};
use zcash_client_sqlite::{AccountUuid, WalletDb, error::SqliteClientError, util::Clock};
use zcash_pool_migration::engine::{MigrationState, MigrationTxState};
use zcash_protocol::{
    PoolType, ShieldedPool,
    consensus::{self, BlockHeight},
    value::{BalanceError, Zatoshis},
};

/// The JNI code of [`ResidualPool::Orchard`], `MigrationRustBackend.LOCK_POOL_ORCHARD` in Kotlin.
pub(crate) const ORCHARD_POOL_CODE: jint = 0;

/// The JNI code of [`ResidualPool::Sapling`], `MigrationRustBackend.LOCK_POOL_SAPLING` in Kotlin.
pub(crate) const SAPLING_POOL_CODE: jint = 1;

/// The owner of every lock [`lock_residual`] places. Wallets hold locks under it, so changing it
/// would leave those locks with no way to release them. One owner for every pool and account is
/// enough: [`unlock_residual`] picks the outputs to release by account and pool.
const DUST_LOCK_OWNER: LockOwner = LockOwner::new(*b"zashi-migration-dust-lock-owner!");

/// The lock expiry that no chain height reaches, so only an explicit unlock releases the lock.
const RESIDUAL_LOCK_EXPIRY: BlockHeight = BlockHeight::from_u32(u32::MAX);

/// A pool a migration can leave a balance behind in.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum ResidualPool {
    Orchard,
    Sapling,
}

impl ResidualPool {
    pub(crate) fn shielded_pool(self) -> ShieldedPool {
        match self {
            ResidualPool::Orchard => ShieldedPool::Orchard,
            ResidualPool::Sapling => ShieldedPool::Sapling,
        }
    }
}

/// Why a JNI pool code names no [`ResidualPool`].
#[derive(Clone, Copy, Debug, PartialEq, Eq, thiserror::Error)]
#[non_exhaustive]
pub(crate) enum ResidualPoolError {
    /// The code is neither [`ORCHARD_POOL_CODE`] nor [`SAPLING_POOL_CODE`].
    #[error("the pool code names no pool a remaining balance can be locked in")]
    UnknownCode,
}

impl TryFrom<jint> for ResidualPool {
    type Error = ResidualPoolError;

    fn try_from(code: jint) -> Result<Self, Self::Error> {
        match code {
            ORCHARD_POOL_CODE => Ok(ResidualPool::Orchard),
            SAPLING_POOL_CODE => Ok(ResidualPool::Sapling),
            _ => Err(ResidualPoolError::UnknownCode),
        }
    }
}

/// Whether the notes a migration spends are already held for it, so that [`lock_residual`] can
/// tell them from a remaining balance.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum MigrationNotes {
    /// At least one transaction is not proved yet. The engine locks a transaction's notes only
    /// when it proves it, so until then they look like a remaining balance, and proving fails once
    /// another owner has locked them.
    Unclaimed,
    /// Every transaction is proved, and so holds its own locks, or has already spent its notes.
    Claimed,
}

impl From<MigrationTxState> for MigrationNotes {
    fn from(state: MigrationTxState) -> Self {
        match state {
            MigrationTxState::Planned
            | MigrationTxState::AwaitingSignature
            | MigrationTxState::Signed => MigrationNotes::Unclaimed,
            MigrationTxState::Proved
            | MigrationTxState::Broadcast { .. }
            | MigrationTxState::Mined { .. } => MigrationNotes::Claimed,
        }
    }
}

impl From<&MigrationState> for MigrationNotes {
    /// Preparation transactions count as well as transfers. A run in a terminal status proves
    /// nothing more, so it needs no notes whatever state its transactions stopped in.
    fn from(run: &MigrationState) -> Self {
        if run.is_terminal() {
            return MigrationNotes::Claimed;
        }
        let unclaimed = run
            .transactions()
            .iter()
            .any(|tx| MigrationNotes::from(tx.state()) == MigrationNotes::Unclaimed);
        if unclaimed {
            MigrationNotes::Unclaimed
        } else {
            MigrationNotes::Claimed
        }
    }
}

/// Why [`lock_residual`] locked nothing.
#[derive(Debug, thiserror::Error)]
#[non_exhaustive]
pub(crate) enum LockResidualError<S> {
    /// The account's migration run still has transactions to prove, and locking the pool it spends
    /// from would take their notes.
    #[error("the remaining balance cannot be locked while a migration has unproved transactions")]
    MigrationUnfinished,
    /// The notes to lock could not be read.
    #[error("reading the remaining balance failed: {0}")]
    Selection(#[source] S),
    /// The selected notes could not all be locked.
    #[error("locking the remaining balance failed: {0}")]
    Lock(#[source] LockError<S>),
    /// A selected note's value is not a valid amount.
    #[error("a remaining note has an out-of-range value")]
    NoteValue(#[source] BalanceError),
    /// The selected notes' total is not a valid amount.
    #[error("the remaining balance overflows")]
    TotalOverflow,
}

/// Locks every unspent, not-already-locked note in a scanned block worth more than the marginal
/// fee that the account holds in `pool`, including notes still confirming at `chain_tip`, and
/// returns their total value. The wallet's own change from a transaction not yet mined is not
/// locked. Writes nothing and returns zero when there is no such note. Notes another owner has
/// locked are passed over and stay theirs. A wallet with no chain tip (`chain_tip` is `None`) has
/// scanned nothing, so there is nothing to lock.
///
/// `pending_run` is the account's migration run as the migration store reports it
/// ([`PoolMigrationRead::get_migration`]), or `None` when it has none. While that run has a
/// transaction that is not proved yet, locking Orchard is refused with
/// [`LockResidualError::MigrationUnfinished`], see [`MigrationNotes::Unclaimed`]. The store holds
/// Orchard to Ironwood runs only, so a run never needs a Sapling note and does not block locking
/// Sapling; a run that spends Sapling would need the same check.
///
/// [`PoolMigrationRead::get_migration`]: zcash_pool_migration::engine::PoolMigrationRead::get_migration
///
/// [`OutputLockStore::lock_outputs`] reads the chain tip before it writes, so `wallet` must start
/// its transactions `IMMEDIATE` (see [`crate::migration::open_at_for_write`]) to wait for a
/// concurrent writer instead of failing at once.
pub(crate) fn lock_residual<W>(
    wallet: &mut W,
    account: AccountUuid,
    pool: ResidualPool,
    pending_run: Option<&MigrationState>,
    chain_tip: Option<BlockHeight>,
) -> Result<Zatoshis, LockResidualError<<W as InputSource>::Error>>
where
    W: InputSource<AccountId = AccountUuid>
        + OutputLockStore<AccountId = AccountUuid, Error = <W as InputSource>::Error>,
{
    match (pool, pending_run.map(MigrationNotes::from)) {
        (ResidualPool::Orchard, Some(MigrationNotes::Unclaimed)) => {
            return Err(LockResidualError::MigrationUnfinished);
        }
        (ResidualPool::Orchard, Some(MigrationNotes::Claimed) | None)
        | (ResidualPool::Sapling, _) => {}
    }
    let Some(chain_tip) = chain_tip else {
        return Ok(Zatoshis::ZERO);
    };
    let pool_type = PoolType::Shielded(pool.shielded_pool());
    let received = wallet
        .select_unspent_notes(
            account,
            &[pool.shielded_pool()],
            TargetHeight::from(chain_tip + 1),
            &[],
            LockFilter::Policy(&LockedInputPolicy::Exclude),
        )
        .map_err(LockResidualError::Selection)?;
    let notes: Vec<_> = match pool {
        ResidualPool::Orchard => received
            .orchard()
            .iter()
            .map(|note| {
                let output =
                    OutputRef::new(*note.txid(), pool_type, u32::from(note.output_index()));
                (output, Zatoshis::from_u64(note.note().value().inner()))
            })
            .collect(),
        ResidualPool::Sapling => received
            .sapling()
            .iter()
            .map(|note| {
                let output =
                    OutputRef::new(*note.txid(), pool_type, u32::from(note.output_index()));
                (output, Zatoshis::from_u64(note.note().value().inner()))
            })
            .collect(),
    };

    let mut outputs = Vec::with_capacity(notes.len());
    let mut total = Zatoshis::ZERO;
    for (output, value) in notes {
        let value = value.map_err(LockResidualError::NoteValue)?;
        total = (total + value).ok_or(LockResidualError::TotalOverflow)?;
        outputs.push(output);
    }
    if !outputs.is_empty() {
        wallet
            .lock_outputs(&outputs, DUST_LOCK_OWNER, RESIDUAL_LOCK_EXPIRY)
            .map_err(LockResidualError::Lock)?;
    }
    Ok(total)
}

/// Releases, in one database transaction, the account's locks in `pool` that [`lock_residual`]
/// placed, and returns how many it released. Locks another owner holds stay, as do the locks in
/// every other pool.
///
/// Returns zero when the wallet has no chain tip: locking needs one, so no lock can exist, and
/// listing the locks would fail.
pub(crate) fn unlock_residual<P, CL, R>(
    wallet: &mut WalletDb<rusqlite::Connection, P, CL, R>,
    account: AccountUuid,
    pool: ResidualPool,
) -> Result<usize, SqliteClientError>
where
    P: consensus::Parameters,
    CL: Clock,
    R: Rng,
{
    if wallet.chain_height()?.is_none() {
        return Ok(0);
    }
    let pool_type = PoolType::Shielded(pool.shielded_pool());
    // Listed outside the transaction, so that the transaction starts with a write: SQLite does not
    // run the busy handler when a transaction that has already read goes on to write, and a
    // concurrent writer would fail the unlock at once. An entry that is stale by the time of the
    // release is harmless, since `unlock_output` releases only a lock this owner still holds.
    let outputs: Vec<OutputRef> = wallet
        .get_locked_outputs(account)?
        .into_iter()
        .filter(|output| output.pool() == pool_type)
        .collect();
    if outputs.is_empty() {
        return Ok(0);
    }
    wallet.transactionally(|wdb| {
        let mut unlocked = 0;
        for output in &outputs {
            if wdb.unlock_output(output, DUST_LOCK_OWNER)? {
                unlocked += 1;
            }
        }
        Ok(unlocked)
    })
}

#[cfg(test)]
mod tests;
