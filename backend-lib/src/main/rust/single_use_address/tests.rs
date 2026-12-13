//! Tests for [`super::reserve_single_use_address`] against a synthetic wallet.

use zcash_client_backend::{
    data_api::{Account as _, testing::TestBuilder},
    encoding::AddressCodec as _,
};
use zcash_client_sqlite::AccountUuid;

use super::*;
use crate::send_max::tests::{TestWallet, scanned_wallet_on};

/// A wallet with one account that has scanned one empty block, so it knows the chain tip.
fn wallet() -> (TestWallet, AccountUuid) {
    let st = scanned_wallet_on(TestBuilder::<(), ()>::DEFAULT_NETWORK);
    let account = st.test_account().unwrap().id();
    (st, account)
}

#[test]
fn a_fresh_reservation_is_in_the_gap() {
    let (mut st, account) = wallet();
    let (_, gap_position, gap_limit) =
        reserve_single_use_address(st.wallet_mut().db_mut(), account).unwrap();
    assert_eq!(gap_position, 0);
    assert!(gap_limit > 0);
}

/// Reservations never expire, so reserving without paying any of them reaches the gap limit, and
/// that failure is the typed [`GapLimitReached`], with no address in its message.
#[test]
fn reserving_past_the_gap_limit_is_gap_limit_reached() {
    let (mut st, account) = wallet();
    let mut reserved = vec![];
    let error = loop {
        match reserve_single_use_address(st.wallet_mut().db_mut(), account) {
            Ok((addr, _, _)) => reserved.push(addr.encode(st.network())),
            Err(e) => break e,
        }
    };
    assert!(!reserved.is_empty());
    assert_eq!(
        error.downcast_ref::<GapLimitReached>(),
        Some(&GapLimitReached),
        "{error}"
    );
    let rendered = format!("{error:#}");
    assert!(
        reserved.iter().all(|a| !rendered.contains(a.as_str())),
        "the message names an address"
    );
}

/// Any other failure stays a plain description, not the typed gap-limit error.
#[test]
fn an_unknown_account_is_not_gap_limit_reached() {
    let (mut st, _) = wallet();
    let unknown = AccountUuid::from_uuid(uuid::Uuid::from_bytes([0x42; 16]));
    let error = reserve_single_use_address(st.wallet_mut().db_mut(), unknown)
        .expect_err("an unknown account cannot reserve");
    assert!(error.downcast_ref::<GapLimitReached>().is_none(), "{error}");
}
