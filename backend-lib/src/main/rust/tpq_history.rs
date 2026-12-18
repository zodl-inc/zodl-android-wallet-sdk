//! The evaluation of the history requests `zcash_client_sqlite` issues for the account's
//! post-quantum P2SH receivers (zcash/librustzcash#3669).
//!
//! Upstream records how far it has checked a receiver's mined history only through
//! [`WalletWrite::notify_address_checked`], and requires the caller to store a response in
//! increasing block height, with each funding transaction before the transactions of the same
//! block that spend it, and to notify only once the whole response is stored (see
//! [`TransactionDataRequest::TransactionsInvolvingAddress`]). [`storage_order`] gives that order
//! and [`notify_tpq_history_checked`] records a completed request, or a completed first part of
//! it.
//!
//! Upstream requests a receiver's history from NU8 activation, or from where it was last checked,
//! to the chain tip, and issues no request on a network without NU8 or while the chain tip is
//! below it (zcash/librustzcash#3735).

use zcash_client_backend::data_api::{TransactionDataRequest, WalletRead, WalletWrite};
use zcash_primitives::transaction::{Transaction, TxId};
use zcash_protocol::consensus::{BlockHeight, Parameters};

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

/// Records that the history of the post-quantum receiver looked up as `lookup_address`, over the
/// blocks from `start` up to but excluding `end`, has been evaluated and its whole response
/// stored, by calling [`WalletWrite::notify_address_checked`] with `end - 1` as upstream requires.
///
/// The receiver's pending request that starts at `start` is looked up among the wallet's pending
/// requests. Its end may lie past `end`: upstream ends each request at the chain tip, which can
/// move while the response is fetched, and a caller may evaluate a first part of the request
/// only. Upstream's `notify_address_checked` requires the notified height to be the last of the
/// request's range, so this notifies the pending request narrowed to end at `end`, with its
/// other fields unchanged. Upstream then records the receiver's history as checked up to the
/// lower of `end - 1` and the chain tip (`complete_history_request` records any contiguous part
/// that starts at or before the first unchecked height), so the receiver's next request starts
/// at `end`. A request that is no longer pending from `start` (a chain change or a birthday
/// change moved it, or another evaluation completed it) records nothing.
///
/// Preconditions: every transaction of the response was stored, in [`storage_order`].
///
/// Outputs: `true` when such a request was pending and its progress recorded, `false` when no
/// such post-quantum request is pending. Fails with the wallet's error if reading the pending
/// requests or recording the progress fails.
///
/// Side effects: advances the receiver's checked history in the wallet database.
pub(crate) fn notify_tpq_history_checked<DbT, P>(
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
                    && request
                        .block_range_end()
                        .is_some_and(|pending_end| end <= pending_end)
                    && request.lookup_address(params).encode() == lookup_address =>
            {
                Some(request)
            }
            _ => None,
        });
    let Some(TransactionDataRequest::TransactionsInvolvingAddress(evaluated)) =
        request.map(|request| {
            TransactionDataRequest::transactions_involving_address(
                request.address(),
                start,
                Some(end),
                request.request_at(),
                request.tx_status_filter().clone(),
                request.output_status_filter().clone(),
            )
        })
    else {
        return Ok(false);
    };
    db.notify_address_checked(evaluated, checked_through)?;
    Ok(true)
}
