//! The evaluation of the history requests `zcash_client_sqlite` issues for the account's
//! post-quantum P2SH receivers (zcash/librustzcash#3669).
//!
//! Upstream records how far it has checked a receiver's mined history only through
//! [`WalletWrite::notify_address_checked`], and requires the caller to store a response in
//! increasing block height, with each funding transaction before the transactions of the same
//! block that spend it, and to notify only once the whole response is stored (see
//! [`TransactionDataRequest::TransactionsInvolvingAddress`]). [`storage_order`] gives that order
//! and [`notify_pq_history_checked`] records a completed request.
//!
//! No post-quantum output exists below NU8 activation, so a window that ends there is recorded
//! without asking the server, and [`notify_pq_history_before_nu8`] records the receiver's
//! following windows below it in the same database transaction, so a wallet with an old birthday
//! does not cross JNI once per window.

use zcash_client_backend::data_api::{TransactionDataRequest, WalletRead, WalletWrite};
use zcash_primitives::transaction::{Transaction, TxId};
use zcash_protocol::consensus::{BlockHeight, NetworkUpgrade, Parameters};

/// The most windows [`notify_pq_history_before_nu8`] records in one call, which bounds how long
/// it holds the database transaction; the next call goes on from there.
pub(crate) const PRE_NU8_WINDOWS_PER_CALL: usize = 2_000;

#[cfg(test)]
mod tests;

/// What [`storage_order`] needs to know about one transaction of a history response.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct ResponseTransaction {
    txid: TxId,
    mined_height: Option<BlockHeight>,
    spends: Vec<TxId>,
}

impl ResponseTransaction {
    /// The transaction `tx`, mined at `mined_height` (`None` for a transaction in the mempool).
    pub(crate) fn of(tx: &Transaction, mined_height: Option<BlockHeight>) -> Self {
        let spends = tx
            .transparent_bundle()
            .map(|bundle| {
                bundle
                    .prevouts()
                    .map(|prevout| TxId::from_bytes(*prevout.hash()))
                    .collect()
            })
            .unwrap_or_default();
        Self::new(tx.txid(), mined_height, spends)
    }

    /// A transaction `txid`, mined at `mined_height`, whose transparent inputs spend outputs of
    /// the transactions `spends`.
    pub(crate) fn new(txid: TxId, mined_height: Option<BlockHeight>, spends: Vec<TxId>) -> Self {
        Self {
            txid,
            mined_height,
            spends,
        }
    }

    fn spends_output_of(&self, other: &Self) -> bool {
        self.txid != other.txid && self.spends.contains(&other.txid)
    }
}

/// Returns the positions of `transactions` in the order upstream requires them stored: by
/// increasing mined height, transactions without one last, and within one height each
/// transaction after every transaction of that height whose outputs it spends. Transactions
/// that need no particular order keep their order in `transactions`.
///
/// Preconditions: None. A set of transactions that spend each other's outputs in a cycle, which
/// no valid chain holds, is stored in its given order from the first transaction of the cycle.
pub(crate) fn storage_order(transactions: &[ResponseTransaction]) -> Vec<usize> {
    let height_key = |i: &usize| match transactions[*i].mined_height {
        Some(height) => (false, u32::from(height)),
        None => (true, 0),
    };
    let mut by_height: Vec<usize> = (0..transactions.len()).collect();
    by_height.sort_by_key(height_key);

    let mut order = Vec::with_capacity(transactions.len());
    for block in by_height.chunk_by(|a, b| height_key(a) == height_key(b)) {
        let mut pending = block.to_vec();
        while !pending.is_empty() {
            let ready = pending
                .iter()
                .position(|&i| {
                    !pending
                        .iter()
                        .any(|&j| transactions[i].spends_output_of(&transactions[j]))
                })
                .unwrap_or(0);
            order.push(pending.remove(ready));
        }
    }
    order
}

/// Records that the history request for the post-quantum receiver looked up as
/// `lookup_address`, over the blocks from `start` up to but excluding `end`, has been evaluated
/// and its whole response stored, by calling [`WalletWrite::notify_address_checked`] with
/// `end - 1` as upstream requires.
///
/// The request is looked up among the wallet's pending requests, so a request that is no longer
/// pending as given (a chain change or a birthday change moved its range, or another evaluation
/// completed it) records nothing.
///
/// Preconditions: every transaction of the response was stored, in [`storage_order`].
///
/// Outputs: `true` when the request was pending and its progress recorded, `false` when no such
/// post-quantum request is pending. Fails with the wallet's error if reading the pending
/// requests or recording the progress fails.
///
/// Side effects: advances the receiver's checked history in the wallet database.
pub(crate) fn notify_pq_history_checked<DbT, P>(
    db: &mut DbT,
    params: &P,
    lookup_address: &str,
    start: BlockHeight,
    end: BlockHeight,
) -> Result<bool, <DbT as WalletRead>::Error>
where
    DbT: WalletWrite,
    P: Parameters,
{
    let Some(checked_through) = u32::from(end).checked_sub(1).map(BlockHeight::from) else {
        return Ok(false);
    };
    let request = db
        .transaction_data_requests()?
        .into_iter()
        .find_map(|request| match request {
            TransactionDataRequest::TransactionsInvolvingAddress(request)
                if request.address().pq_p2sh().is_some()
                    && request.block_range_start() == start
                    && request.block_range_end() == Some(end)
                    && request.lookup_address(params).encode() == lookup_address =>
            {
                Some(request)
            }
            _ => None,
        });
    match request {
        Some(request) => {
            db.notify_address_checked(request, checked_through)?;
            Ok(true)
        }
        None => Ok(false),
    }
}

/// Records the pending history windows of the post-quantum receiver looked up as
/// `lookup_address` that end at or below the NU8 activation height of `params`, as checked with
/// an empty response, at most `max_windows` of them, one after the other.
///
/// Preconditions: none. No post-quantum output can be mined below NU8 activation, so nothing is
/// missed.
///
/// Outputs: how many windows were recorded: none on a network without an NU8 activation height,
/// or when the receiver's next pending window ends above it. Fails with the wallet's error if
/// reading the pending requests or recording the progress fails.
///
/// Side effects: advances the receiver's checked history. Run it inside one database transaction
/// (`WalletDb::transactionally`) to commit all of the windows at once.
pub(crate) fn notify_pq_history_before_nu8<DbT, P>(
    db: &mut DbT,
    params: &P,
    lookup_address: &str,
    max_windows: usize,
) -> Result<usize, <DbT as WalletRead>::Error>
where
    DbT: WalletWrite,
    P: Parameters,
{
    let Some(nu8) = params.activation_height(NetworkUpgrade::Nu8) else {
        return Ok(0);
    };
    let mut recorded = 0;
    while recorded < max_windows {
        let next = db
            .transaction_data_requests()?
            .into_iter()
            .find_map(|request| match request {
                TransactionDataRequest::TransactionsInvolvingAddress(request)
                    if request.address().pq_p2sh().is_some()
                        && request.block_range_end().is_some_and(|end| end <= nu8)
                        && request.lookup_address(params).encode() == lookup_address =>
                {
                    Some(request)
                }
                _ => None,
            });
        let Some((request, checked_through)) = next.and_then(|request| {
            let end = request.block_range_end()?;
            let checked_through = u32::from(end).checked_sub(1).map(BlockHeight::from)?;
            Some((request, checked_through))
        }) else {
            break;
        };
        db.notify_address_checked(request, checked_through)?;
        recorded += 1;
    }
    Ok(recorded)
}
