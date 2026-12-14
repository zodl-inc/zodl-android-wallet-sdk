//! Tests for [`super::provision_pq_receivers`] and [`super::pq_address`].
//!
//! The wallets are `zcash_client_backend`'s synthetic test wallets on a network where NU8 is
//! active, with one account derived from the test seed.

use secrecy::{ExposeSecret, SecretVec};
use zcash_client_backend::{
    data_api::{
        AccountBirthday, AccountPurpose, WalletTest,
        wallet::{ConfirmationsPolicy, SpendingKeys, create_proposed_transactions},
    },
    wallet::OvkPolicy,
};
use zcash_client_sqlite::AccountUuid;
use zcash_keys::address::Address;
use zcash_protocol::consensus::{Network, NetworkType};

use super::*;
use crate::{
    proving::NoSaplingProver,
    quantum_safe::tests::{network_with_nu8_at, scanned_wallet},
    send_max::tests::{
        NOTE_VALUE, Received, TestWallet, nu8_network, propose_max_to, unscanned_wallet,
        wallet_with,
    },
    system_rng,
};

fn seed_account(st: &TestWallet) -> AccountUuid {
    st.test_account().unwrap().id()
}

fn test_seed(st: &TestWallet) -> SecretVec<u8> {
    SecretVec::new(st.test_seed().unwrap().expose_secret().clone())
}

fn provision(st: &mut TestWallet) -> Result<(), PqReceiversError> {
    let account = seed_account(st);
    let seed = test_seed(st);
    provision_pq_receivers(st.wallet_mut().db_mut(), &nu8_network(), account, seed)
}

fn address(st: &mut TestWallet) -> Result<Option<UnifiedAddress>, PqReceiversError> {
    let account = seed_account(st);
    pq_address(st.wallet_mut().db_mut(), &nu8_network(), account)
}

fn missing_receivers(st: &TestWallet) -> bool {
    st.wallet()
        .pq_p2sh_receiver_request(seed_account(st))
        .unwrap()
        .is_some()
}

/// The receiver ZIP 333 derives from the test seed at key index `index` of the test account.
fn derived_receiver(st: &TestWallet, index: u32) -> zcash_address::unified::PqP2shReceiver {
    let signer = SeedPqSigner::new(test_seed(st)).unwrap();
    let origin = PqKeyOrigin::new(
        NetworkType::Regtest,
        zip32::AccountId::ZERO,
        Scope::External,
        PqKeyIndex::from_u32(index).unwrap(),
        Scheme::BONSAI,
        KeyMode::default(),
    );
    pq_receiver(&signer.public_key(&origin).unwrap())
}

/// The ZIP 32 index of the test account and the receivers its wallet requests, read as
/// [`provision_pq_receivers`] reads them before deriving.
fn pending(st: &TestWallet) -> (zip32::AccountId, PqReceiverRequest<AccountUuid>) {
    pending_request(
        st.wallet().db(),
        &nu8_network(),
        seed_account(st),
        &test_seed(st),
    )
    .unwrap()
    .expect("a fresh account lacks its receivers")
}

/// The receivers of the test account at every index of `indices`, derived from the test seed.
fn derived_for(st: &TestWallet, indices: &RangeInclusive<PqKeyIndex>) -> DerivedReceivers {
    let network = nu8_network();
    let deriver = Deriver::new(test_seed(st), &network, zip32::AccountId::ZERO).unwrap();
    let mut derived = DerivedReceivers::new();
    deriver.derive_missing(indices, &mut derived).unwrap();
    derived
}

/// Runs the storing transaction of [`provision_pq_receivers`] with the receivers in `derived`.
fn store(st: &mut TestWallet, derived: &mut DerivedReceivers) -> Result<(), PqReceiversError> {
    let account = seed_account(st);
    let network = nu8_network();
    let deriver = Deriver::new(test_seed(st), &network, zip32::AccountId::ZERO).unwrap();
    store_derived(
        st.wallet_mut().db_mut(),
        &network,
        account,
        &deriver,
        derived,
    )
}

#[test]
fn a_provisioned_account_gets_a_post_quantum_only_address_from_its_seed() {
    let mut st = scanned_wallet();
    assert!(
        missing_receivers(&st),
        "a fresh account lacks its receivers"
    );

    provision(&mut st).unwrap();
    assert!(!missing_receivers(&st));

    let address = address(&mut st)
        .unwrap()
        .expect("a provisioned account has an address");
    assert_eq!(address.pq_p2sh(), Some(&derived_receiver(&st, 0)));
    assert!(address.orchard().is_none());
    assert!(address.sapling().is_none());
    assert!(
        Address::decode(&nu8_network(), &address.encode(&nu8_network())).is_some(),
        "the address encodes and decodes on the wallet's network"
    );
}

#[test]
fn provisioning_again_is_harmless() {
    let mut st = scanned_wallet();
    provision(&mut st).unwrap();
    let first = address(&mut st).unwrap().unwrap();

    provision(&mut st).unwrap();
    provision(&mut st).unwrap();

    assert!(!missing_receivers(&st));
    assert_eq!(address(&mut st).unwrap(), Some(first));
}

#[test]
fn the_address_is_the_same_on_every_call() {
    let mut st = scanned_wallet();
    provision(&mut st).unwrap();

    let first = address(&mut st).unwrap().unwrap();
    let second = address(&mut st).unwrap().unwrap();

    assert_eq!(first, second);
    assert_eq!(
        st.wallet()
            .get_last_generated_address_matching(
                seed_account(&st),
                UnifiedAddressRequest::PQ_P2SH_ONLY
            )
            .unwrap(),
        Some(first),
        "the address is recorded as issued"
    );
}

#[test]
fn an_unprovisioned_account_has_no_address_and_issues_none() {
    let mut st = scanned_wallet();

    assert_eq!(address(&mut st).unwrap(), None);
    assert_eq!(
        st.wallet()
            .get_last_generated_address_matching(
                seed_account(&st),
                UnifiedAddressRequest::PQ_P2SH_ONLY
            )
            .unwrap(),
        None
    );
}

#[test]
fn another_seed_is_refused_and_stores_nothing() {
    let mut st = scanned_wallet();
    let account = seed_account(&st);

    let error = provision_pq_receivers(
        st.wallet_mut().db_mut(),
        &nu8_network(),
        account,
        SecretVec::new(vec![7u8; 32]),
    )
    .unwrap_err();

    assert!(matches!(error, PqReceiversError::SeedMismatch), "{error:?}");
    assert!(!error.is_unavailable());
    assert!(missing_receivers(&st));
    assert_eq!(address(&mut st).unwrap(), None);
}

#[test]
fn an_imported_account_is_not_provisioned() {
    let mut st = scanned_wallet();
    let ufvk = zcash_keys::keys::UnifiedSpendingKey::from_seed(
        &nu8_network(),
        &[7u8; 32],
        zip32::AccountId::ZERO,
    )
    .unwrap()
    .to_unified_full_viewing_key();
    let birthday: AccountBirthday = st.test_account().unwrap().birthday().clone();
    let imported = st
        .wallet_mut()
        .import_account_ufvk("imported", &ufvk, &birthday, AccountPurpose::ViewOnly, None)
        .unwrap()
        .id();

    let error = provision_pq_receivers(
        st.wallet_mut().db_mut(),
        &nu8_network(),
        imported,
        SecretVec::new(vec![7u8; 32]),
    )
    .unwrap_err();
    assert!(
        matches!(error, PqReceiversError::NotSeedAccount),
        "{error:?}"
    );
    assert!(error.is_unavailable());

    let error = pq_address(st.wallet_mut().db_mut(), &nu8_network(), imported).unwrap_err();
    assert!(
        matches!(error, PqReceiversError::NotSeedAccount),
        "{error:?}"
    );
}

#[test]
fn nothing_is_provisioned_before_nu8() {
    let mut st = scanned_wallet();
    let account = seed_account(&st);
    let seed = test_seed(&st);

    let error = provision_pq_receivers(
        st.wallet_mut().db_mut(),
        &network_with_nu8_at(None),
        account,
        seed,
    )
    .unwrap_err();
    assert!(
        matches!(error, PqReceiversError::UpgradeInactive),
        "{error:?}"
    );
    assert!(error.is_unavailable());
    assert!(missing_receivers(&st));

    let error = pq_address(
        st.wallet_mut().db_mut(),
        &network_with_nu8_at(None),
        account,
    )
    .unwrap_err();
    assert!(
        matches!(error, PqReceiversError::UpgradeInactive),
        "{error:?}"
    );
}

#[test]
fn nothing_is_provisioned_on_a_wallet_that_has_not_scanned() {
    let mut st = unscanned_wallet(nu8_network());

    let error = provision(&mut st).unwrap_err();

    assert!(
        matches!(error, PqReceiversError::UpgradeInactive),
        "{error:?}"
    );
}

#[test]
fn nothing_is_provisioned_on_mainnet() {
    let mut st = scanned_wallet();
    let account = seed_account(&st);
    let seed = test_seed(&st);

    let error = provision_pq_receivers(
        st.wallet_mut().db_mut(),
        &Network::MainNetwork,
        account,
        seed,
    )
    .unwrap_err();
    assert!(
        matches!(error, PqReceiversError::UnsupportedNetwork),
        "{error:?}"
    );
    assert!(error.is_unavailable());
    assert!(missing_receivers(&st));

    let error = pq_address(st.wallet_mut().db_mut(), &Network::MainNetwork, account).unwrap_err();
    assert!(
        matches!(error, PqReceiversError::UnsupportedNetwork),
        "{error:?}"
    );
}

#[test]
fn an_unknown_account_is_an_error() {
    let mut st = scanned_wallet();
    let unknown = AccountUuid::from_uuid(uuid::Uuid::from_bytes([9; 16]));
    let seed = test_seed(&st);

    let error = provision_pq_receivers(st.wallet_mut().db_mut(), &nu8_network(), unknown, seed)
        .unwrap_err();
    assert!(
        matches!(error, PqReceiversError::UnknownAccount),
        "{error:?}"
    );

    let error = pq_address(st.wallet_mut().db_mut(), &nu8_network(), unknown).unwrap_err();
    assert!(
        matches!(error, PqReceiversError::UnknownAccount),
        "{error:?}"
    );
}

#[test]
fn receivers_derived_outside_the_transaction_are_stored() {
    let mut st = scanned_wallet();
    let (account_index, request) = pending(&st);
    assert_eq!(account_index, zip32::AccountId::ZERO);
    let mut derived = derived_for(&st, request.indices());

    store(&mut st, &mut derived).unwrap();

    assert!(!missing_receivers(&st));
    assert_eq!(
        address(&mut st).unwrap().unwrap().pq_p2sh(),
        Some(&derived_receiver(&st, 0))
    );
}

#[test]
fn receivers_stored_by_another_call_in_between_are_harmless() {
    let mut st = scanned_wallet();
    let (_, request) = pending(&st);
    let mut derived = derived_for(&st, request.indices());
    provision(&mut st).unwrap();
    let first = address(&mut st).unwrap().unwrap();

    store(&mut st, &mut derived).unwrap();

    assert!(!missing_receivers(&st));
    assert_eq!(address(&mut st).unwrap(), Some(first));
}

/// The request gains key indices when a scan widens the watch window between the derivation and
/// the store. The test wallet requests one index, so nothing derived beforehand stands in for a
/// request that gained every index.
#[test]
fn receivers_the_request_gained_in_between_are_derived_in_the_store() {
    let mut st = scanned_wallet();
    let mut derived = DerivedReceivers::new();

    store(&mut st, &mut derived).unwrap();

    assert!(!missing_receivers(&st));
    assert_eq!(
        address(&mut st).unwrap().unwrap().pq_p2sh(),
        Some(&derived_receiver(&st, 0)),
        "the receiver the store derived itself is the one ZIP 333 derives"
    );
}

#[test]
fn conditions_that_stop_holding_before_the_store_store_nothing() {
    let mut st = scanned_wallet();
    let account = seed_account(&st);
    let (_, request) = pending(&st);
    let mut derived = derived_for(&st, request.indices());
    let network = network_with_nu8_at(None);
    let deriver = Deriver::new(test_seed(&st), &network, zip32::AccountId::ZERO).unwrap();

    let error = store_derived(
        st.wallet_mut().db_mut(),
        &network,
        account,
        &deriver,
        &mut derived,
    )
    .unwrap_err();

    assert!(
        matches!(error, PqReceiversError::UpgradeInactive),
        "{error:?}"
    );
    assert_eq!(pending(&st).1, request, "nothing is stored");
}

/// UPSTREAM(lrz): post-quantum wallet coins (zcash/librustzcash#3614). The move to the account's
/// own post-quantum address builds, but the wallet records its output only as a payment to an
/// outside address: once mined, the moved value is gone from the account's balance. This is why
/// the Kotlin SDK keeps the move unavailable. When this test fails because the wallet records the
/// moved value as its own, upstream tracks post-quantum coins and the move can be reconsidered.
///
/// The test checks both the balance and that the wallet's history of the move counts no output
/// the wallet owns, because `AccountBalance::total` need not include a post-quantum balance once
/// upstream adds one. (`WalletRead::get_received_outputs` is no such check: it lists every output
/// of the transaction, the payment included.)
/// Revisit both checks on every bump of the librustzcash pin: a new balance field or another way
/// of recording the output can make this test pass although the wallet tracks the moved value.
#[test]
fn a_move_to_the_own_post_quantum_address_leaves_the_balance_until_upstream_tracks_pq_coins() {
    let mut st = wallet_with(nu8_network(), &[Received::Orchard(NOTE_VALUE)]);
    provision(&mut st).unwrap();
    let address = address(&mut st).unwrap().unwrap();
    let recipient = Address::from(address.clone()).to_zcash_address(st.network());

    let proposal = propose_max_to(&mut st, recipient);
    let network = *st.network();
    let usk = st.test_account().unwrap().usk().clone();
    let clock = st.clock().clone();
    let txids = create_proposed_transactions::<
        _,
        _,
        std::convert::Infallible,
        _,
        std::convert::Infallible,
        _,
    >(
        st.wallet_mut(),
        &network,
        &clock,
        &mut system_rng(),
        &NoSaplingProver,
        &NoSaplingProver,
        &SpendingKeys::from_unified_spending_key(usk),
        OvkPolicy::Sender,
        &proposal,
        None,
    )
    .expect("a seed account builds the move without any post-quantum key");
    let txid = *txids.first();

    let tx = st.wallet().get_transaction(txid).unwrap().unwrap();
    let outputs = tx.transparent_bundle().unwrap().pq_outputs();
    assert_eq!(outputs.len(), 1);
    assert_eq!(
        outputs[0].commitment().as_bytes(),
        address.pq_p2sh().unwrap().commitment(),
        "the move pays the account's own post-quantum receiver"
    );

    let (height, _) = st.generate_next_block_including(txid);
    st.scan_cached_blocks(height, 1);

    let summary = st
        .get_wallet_summary(ConfirmationsPolicy::MIN)
        .expect("a scanned wallet has a summary");
    let balance = summary
        .account_balances()
        .get(&seed_account(&st))
        .expect("the account has a balance");
    assert_eq!(
        balance.total(),
        zcash_protocol::value::Zatoshis::ZERO,
        "the moved value is not in the account's balance"
    );
    let history = st.wallet().get_tx_history().unwrap();
    let summary = history
        .iter()
        .find(|summary| summary.txid() == txid)
        .expect("the move is in the wallet's history");
    assert_eq!(
        (summary.received_note_count(), summary.total_received()),
        (0, zcash_protocol::value::Zatoshis::ZERO),
        "the wallet owns no output of the move"
    );
}
