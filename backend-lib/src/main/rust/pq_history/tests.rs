//! Tests for [`super::storage_order`] and [`super::notify_pq_history_checked`].
//!
//! The wallets are `zcash_client_backend`'s synthetic test wallets on a network where NU8 is
//! active, with one account derived from the test seed and one post-quantum P2SH receiver stored
//! for it the way `pq_balance`'s tests store one.

use transparent::bundle::pq::Scheme;
use zcash_address::unified::{Encoding, PqP2shReceiver, Revision};
use zcash_client_backend::data_api::{Account as _, TransactionsInvolvingAddress};
use zcash_keys::keys::transparent::pq::PqKeyIndex;
use zcash_protocol::consensus::BlockHeight;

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

/// A wallet that knows its chain tip, with a post-quantum receiver stored for its account.
fn wallet_with_pq_receiver() -> TestWallet {
    let mut st = scanned_wallet_on(nu8_network());
    let account = st.test_account().unwrap().id();
    let mut receiver_bytes = [Scheme::BONSAI.to_byte(); 33];
    receiver_bytes[1..].copy_from_slice(&[3; 32]);
    st.wallet_mut()
        .store_pq_p2sh_receivers(
            account,
            PqKeyIndex::ZERO,
            &[PqP2shReceiver::from_bytes(receiver_bytes)],
        )
        .unwrap();
    st
}

/// The pending history requests for post-quantum receivers.
fn pq_requests(st: &TestWallet) -> Vec<TransactionsInvolvingAddress> {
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

fn the_pq_request(st: &TestWallet) -> TransactionsInvolvingAddress {
    let mut requests = pq_requests(st);
    assert_eq!(requests.len(), 1, "one request for the one receiver");
    requests.remove(0)
}

fn notify(st: &mut TestWallet, request: &TransactionsInvolvingAddress) -> bool {
    let network = nu8_network();
    let address = request.lookup_address(&network).encode();
    notify_pq_history_checked(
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
    let st = wallet_with_pq_receiver();
    let request = the_pq_request(&st);

    let (_, revision, _) =
        zcash_address::unified::Address::decode(&request.lookup_address(&nu8_network()).encode())
            .expect("a unified address");

    assert_eq!(revision, Revision::R2);
}

#[test]
fn a_completed_request_advances_the_history_of_the_receiver() {
    let mut st = wallet_with_pq_receiver();
    let first = the_pq_request(&st);
    let tip = st.wallet().chain_height().unwrap().unwrap();
    assert_eq!(
        first.block_range_end(),
        Some(tip + 1),
        "the first request reaches the chain tip"
    );

    assert!(notify(&mut st, &first));

    assert!(
        pq_requests(&st).is_empty(),
        "nothing is left to check up to the chain tip"
    );
    mine_empty_blocks(&mut st, 1);
    scan_from(&mut st, tip + 1);
    let next = the_pq_request(&st);
    assert_eq!(
        next.block_range_start(),
        tip + 1,
        "the next request starts after the checked range"
    );
}

#[test]
fn a_request_that_is_no_longer_pending_records_nothing() {
    let mut st = wallet_with_pq_receiver();
    let request = the_pq_request(&st);
    let network = nu8_network();
    let address = request.lookup_address(&network).encode();
    let end = request.block_range_end().unwrap();

    let notified = notify_pq_history_checked(
        st.wallet_mut().db_mut(),
        &network,
        &address,
        request.block_range_start() + 1,
        end,
    )
    .unwrap();

    assert!(!notified);
    assert_eq!(the_pq_request(&st), request, "the range is still unchecked");
}

#[test]
fn a_request_for_another_address_records_nothing() {
    let mut st = wallet_with_pq_receiver();
    let request = the_pq_request(&st);
    let network = nu8_network();

    let notified = notify_pq_history_checked(
        st.wallet_mut().db_mut(),
        &network,
        "tmEZhbWHTpdKMw5it8YDspUXSMGQyFwovpU",
        request.block_range_start(),
        request.block_range_end().unwrap(),
    )
    .unwrap();

    assert!(!notified);
    assert_eq!(the_pq_request(&st), request, "the range is still unchecked");
}
