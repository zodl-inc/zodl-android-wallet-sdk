//! Tests for [`super::storage_order`] and [`super::notify_tpq_history_checked`].
//!
//! The wallets are `zcash_client_backend`'s synthetic test wallets on a network where NU8 is
//! active, with one account derived from the test seed, which librustzcash provisions with one
//! post-quantum P2SH receiver when it creates the account.

use zcash_address::unified::{Encoding, Revision};
use zcash_client_backend::data_api::TransactionsInvolvingAddress;
use zcash_protocol::consensus::{BlockHeight, NetworkUpgrade};

use super::*;
use crate::send_max::tests::{
    TestWallet, mine_empty_blocks, nu8_network, scan_from, scanned_wallet_on,
};

fn txid(byte: u8) -> TxId {
    TxId::from_bytes([byte; 32])
}

fn mined(byte: u8, height: u32, spends: &[u8]) -> ResponseTransaction {
    ResponseTransaction::new(
        txid(byte),
        Some(BlockHeight::from_u32(height)),
        spends.iter().copied().map(txid).collect(),
    )
}

#[test]
fn transactions_are_stored_by_increasing_height() {
    let transactions = [mined(1, 30, &[]), mined(2, 10, &[]), mined(3, 20, &[])];

    assert_eq!(storage_order(&transactions), vec![1, 2, 0]);
}

#[test]
fn a_funding_transaction_is_stored_before_its_spend_in_the_same_block() {
    let transactions = [
        mined(1, 10, &[2]),
        mined(2, 10, &[3]),
        mined(3, 10, &[]),
        mined(4, 10, &[]),
    ];

    assert_eq!(storage_order(&transactions), vec![2, 1, 0, 3]);
}

#[test]
fn a_spend_of_an_earlier_block_needs_no_reordering() {
    let transactions = [mined(1, 20, &[]), mined(2, 10, &[1]), mined(3, 20, &[1])];

    assert_eq!(
        storage_order(&transactions),
        vec![1, 0, 2],
        "a spend of a later block's output is still ordered by height first"
    );
}

#[test]
fn unmined_transactions_are_stored_last() {
    let transactions = [
        ResponseTransaction::new(txid(1), None, vec![]),
        mined(2, 10, &[]),
    ];

    assert_eq!(storage_order(&transactions), vec![1, 0]);
}

#[test]
fn spends_in_a_cycle_keep_their_order() {
    let transactions = [mined(1, 10, &[2]), mined(2, 10, &[1])];

    assert_eq!(storage_order(&transactions), vec![0, 1]);
}

#[test]
fn an_empty_response_has_nothing_to_order() {
    assert!(storage_order(&[]).is_empty());
}

/// A wallet whose chain tip is at or above NU8 activation, with the post-quantum receiver
/// librustzcash stored for its account.
fn wallet_with_tpq_receiver() -> TestWallet {
    let mut st = scanned_wallet_on(nu8_network());
    let tip = st.wallet().chain_height().unwrap().unwrap();
    mine_empty_blocks(&mut st, 1);
    scan_from(&mut st, tip + 1);
    st
}

/// NU8 activation on the test network.
fn nu8() -> BlockHeight {
    nu8_network()
        .activation_height(NetworkUpgrade::Nu8)
        .unwrap()
}

/// The pending history requests for post-quantum receivers.
fn tpq_requests(st: &TestWallet) -> Vec<TransactionsInvolvingAddress> {
    st.wallet()
        .transaction_data_requests()
        .unwrap()
        .into_iter()
        .filter_map(|request| match request {
            TransactionDataRequest::TransactionsInvolvingAddress(request)
                if request.address().pq_p2sh().is_some() =>
            {
                Some(request)
            }
            _ => None,
        })
        .collect()
}

fn the_tpq_request(st: &TestWallet) -> TransactionsInvolvingAddress {
    let mut requests = tpq_requests(st);
    assert_eq!(requests.len(), 1, "one request for the one receiver");
    requests.remove(0)
}

fn notify(st: &mut TestWallet, request: &TransactionsInvolvingAddress) -> bool {
    let network = nu8_network();
    let address = request.lookup_address(&network).encode();
    notify_tpq_history_checked(
        st.wallet_mut().db_mut(),
        &network,
        &address,
        request.block_range_start(),
        request.block_range_end().unwrap(),
    )
    .unwrap()
}

#[test]
fn the_request_is_looked_up_by_the_revision_2_address_of_the_receiver_alone() {
    let st = wallet_with_tpq_receiver();
    let request = the_tpq_request(&st);

    let (_, revision, _) =
        zcash_address::unified::Address::decode(&request.lookup_address(&nu8_network()).encode())
            .expect("a unified address");

    assert_eq!(revision, Revision::R2);
}

#[test]
fn a_completed_request_advances_the_history_of_the_receiver() {
    let mut st = wallet_with_tpq_receiver();
    let first = the_tpq_request(&st);
    let tip = st.wallet().chain_height().unwrap().unwrap();
    assert_eq!(
        first.block_range_end(),
        Some(tip + 1),
        "the first request reaches the chain tip"
    );

    assert!(notify(&mut st, &first));

    assert!(
        tpq_requests(&st).is_empty(),
        "nothing is left to check up to the chain tip"
    );
    mine_empty_blocks(&mut st, 1);
    scan_from(&mut st, tip + 1);
    let next = the_tpq_request(&st);
    assert_eq!(
        next.block_range_start(),
        tip + 1,
        "the next request starts after the checked range"
    );
}

#[test]
fn a_request_that_is_no_longer_pending_records_nothing() {
    let mut st = wallet_with_tpq_receiver();
    let request = the_tpq_request(&st);
    let network = nu8_network();
    let address = request.lookup_address(&network).encode();
    let end = request.block_range_end().unwrap();

    let notified = notify_tpq_history_checked(
        st.wallet_mut().db_mut(),
        &network,
        &address,
        request.block_range_start() + 1,
        end,
    )
    .unwrap();

    assert!(!notified);
    assert_eq!(
        the_tpq_request(&st),
        request,
        "the range is still unchecked"
    );
}

#[test]
fn a_request_for_another_address_records_nothing() {
    let mut st = wallet_with_tpq_receiver();
    let request = the_tpq_request(&st);
    let network = nu8_network();

    let notified = notify_tpq_history_checked(
        st.wallet_mut().db_mut(),
        &network,
        "tmEZhbWHTpdKMw5it8YDspUXSMGQyFwovpU",
        request.block_range_start(),
        request.block_range_end().unwrap(),
    )
    .unwrap();

    assert!(!notified);
    assert_eq!(
        the_tpq_request(&st),
        request,
        "the range is still unchecked"
    );
}

/// A wallet whose receiver's history from NU8 activation spans 200 blocks and more.
fn wallet_with_a_long_history() -> TestWallet {
    let mut st = wallet_with_tpq_receiver();
    let tip = st.wallet().chain_height().unwrap().unwrap();
    mine_empty_blocks(&mut st, 200);
    scan_from(&mut st, tip + 1);
    st
}

/// No post-quantum output exists below NU8 activation, so upstream issues no history request
/// while the chain tip is below it, and starts the first one at activation
/// (zcash/librustzcash#3735).
#[test]
fn history_is_requested_from_nu8_activation_only() {
    let st = scanned_wallet_on(nu8_network());
    assert!(st.wallet().chain_height().unwrap().unwrap() < nu8());
    assert!(tpq_requests(&st).is_empty(), "no request below NU8");

    let st = wallet_with_tpq_receiver();
    assert_eq!(the_tpq_request(&st).block_range_start(), nu8());
}

/// A first part of the request is recorded, and the receiver's next request starts right after
/// it and still reaches the chain tip.
#[test]
fn a_first_part_of_the_request_is_recorded_and_the_rest_stays_pending() {
    let mut st = wallet_with_a_long_history();
    let request = the_tpq_request(&st);
    let network = nu8_network();
    let address = request.lookup_address(&network).encode();
    let start = request.block_range_start();
    let middle = start + 100;

    assert!(
        notify_tpq_history_checked(st.wallet_mut().db_mut(), &network, &address, start, middle)
            .unwrap()
    );

    let next = the_tpq_request(&st);
    assert_eq!(next.block_range_start(), middle);
    assert_eq!(next.block_range_end(), request.block_range_end());
}

/// Upstream ends each request at the chain tip. A response for a request whose end has since
/// moved with the tip is still recorded, up to the end it was fetched for.
#[test]
fn a_request_whose_end_moved_with_the_chain_tip_is_recorded() {
    let mut st = wallet_with_tpq_receiver();
    let request = the_tpq_request(&st);
    let end = request.block_range_end().unwrap();
    let tip = st.wallet().chain_height().unwrap().unwrap();
    mine_empty_blocks(&mut st, 5);
    scan_from(&mut st, tip + 1);
    assert_eq!(
        the_tpq_request(&st).block_range_end(),
        Some(end + 5),
        "precondition: the pending request reaches the new tip"
    );

    assert!(notify(&mut st, &request));

    let next = the_tpq_request(&st);
    assert_eq!(next.block_range_start(), end);
}
