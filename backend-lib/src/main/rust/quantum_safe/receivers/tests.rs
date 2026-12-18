//! Tests for [`super::provision_tpq_receivers`] and [`super::tpq_address`], and for the
//! provisioning librustzcash does on its own that they rely on.
//!
//! The wallets are `zcash_client_backend`'s synthetic test wallets on a network where NU8 is
//! active, with one account derived from the test seed, which librustzcash provisions when it
//! creates the account.

use secrecy::{ExposeSecret, SecretVec};
use transparent::bundle::pq::{Scheme, bonsai::KeyMode};
use zcash_client_backend::{
    data_api::{
        AccountBirthday, AccountPurpose, WalletTest,
        wallet::{ConfirmationsPolicy, SpendingKeys, create_proposed_transactions},
    },
    wallet::OvkPolicy,
};
use zcash_client_sqlite::AccountUuid;
use zcash_keys::{
    address::Address,
    keys::transparent::pq::{PqKeyOrigin, SeedPqSigner, pq_receiver},
};
use zcash_protocol::consensus::{Network, NetworkType};
use zip32::Scope;

use super::*;
use crate::{
    proving::NoSaplingProver,
    quantum_safe::tests::{AsMainnet, network_with_nu8_at, scanned_wallet},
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

fn provision(st: &mut TestWallet) -> Result<(), TpqReceiversError> {
    let account = seed_account(st);
    let seed = test_seed(st);
    provision_tpq_receivers(st.wallet_mut().db_mut(), &nu8_network(), account, seed)
}

fn address(st: &mut TestWallet) -> Result<Option<UnifiedAddress>, TpqReceiversError> {
    let account = seed_account(st);
    tpq_address(st.wallet_mut().db_mut(), &nu8_network(), account)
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
    let origin = PqKeyOrigin::zip333(
        NetworkType::Regtest,
        zip32::AccountId::ZERO,
        Scope::External,
        PqKeyIndex::from_u32(index).unwrap(),
        Scheme::BONSAI,
        KeyMode::default(),
    );
    pq_receiver(&signer.public_key(&origin).unwrap())
}

/// Whether the key of index zero of `account` is registered.
fn key_registered_for(st: &mut TestWallet, account: AccountUuid) -> Option<bool> {
    st.wallet_mut()
        .db_mut()
        .transactionally_with_extension(|_, ext| index_zero_key_registered(ext, account))
        .unwrap()
}

/// Whether the key of index zero of the test account is registered.
fn key_registered(st: &mut TestWallet) -> Option<bool> {
    let account = seed_account(st);
    key_registered_for(st, account)
}

/// Drops the registered key of the receiver at index zero, as a wallet provisioned before the SDK
/// registered that key holds the receiver.
fn drop_index_zero_key(st: &mut TestWallet) {
    let changed = st
        .wallet()
        .conn()
        .execute(
            "UPDATE addresses SET pq_public_key = NULL, pq_key_mode = NULL
             WHERE pq_key_index = 0",
            [],
        )
        .unwrap();
    assert_eq!(
        changed, 1,
        "the test wallet holds one post-quantum receiver"
    );
}

/// Imports account 1 of the test seed from its viewing key, with the seed derivation recorded, so
/// that no seed reaches the wallet when the account is added and its receivers are not stored.
fn import_account_without_receivers(st: &mut TestWallet) -> AccountUuid {
    let seed = test_seed(st);
    let account_index = zip32::AccountId::try_from(1).unwrap();
    let ufvk = zcash_keys::keys::UnifiedSpendingKey::from_seed(
        &nu8_network(),
        seed.expose_secret(),
        account_index,
    )
    .unwrap()
    .to_unified_full_viewing_key();
    let fingerprint = zip32::fingerprint::SeedFingerprint::from_seed(seed.expose_secret()).unwrap();
    let birthday: AccountBirthday = st.test_account().unwrap().birthday().clone();
    st.wallet_mut()
        .import_account_ufvk(
            "without receivers",
            &ufvk,
            &birthday,
            AccountPurpose::Spending {
                derivation: Some(zcash_client_backend::data_api::Zip32Derivation::new(
                    fingerprint,
                    account_index,
                )),
            },
            None,
        )
        .unwrap()
        .id()
}

/// librustzcash stores the receivers of an account it creates from the seed, and registers their
/// keys, so a seed account is provisioned before the SDK asks for anything.
#[test]
fn upstream_provisions_a_new_seed_account() {
    let mut st = scanned_wallet();

    assert!(!missing_receivers(&st));
    assert_eq!(key_registered(&mut st), Some(true));
    assert_eq!(
        address(&mut st).unwrap().and_then(|a| a.pq_p2sh().cloned()),
        Some(derived_receiver(&st, 0))
    );
}

/// Opening the wallet with the seed, as the SDK's `initDataDb` does whenever its setup carries the
/// seed, stores the receivers of every account of that seed that lacks them and registers their
/// keys.
#[test]
fn opening_the_wallet_with_the_seed_provisions_the_accounts_of_the_seed() {
    let mut st = scanned_wallet();
    let account = import_account_without_receivers(&mut st);
    assert!(
        st.wallet()
            .pq_p2sh_receiver_request(account)
            .unwrap()
            .is_some(),
        "precondition: the imported account lacks its receivers"
    );

    let seed = test_seed(&st);
    init_wallet_db(st.wallet_mut().db_mut(), Some(seed)).unwrap();

    assert_eq!(
        st.wallet().pq_p2sh_receiver_request(account).unwrap(),
        None,
        "the receivers are stored"
    );
    assert_eq!(key_registered_for(&mut st, account), Some(true));
}

/// librustzcash registers the key of a stored receiver that has none (zcash/librustzcash#3734).
#[test]
fn provisioning_registers_the_key_of_receivers_stored_without_it() {
    let mut st = scanned_wallet();
    drop_index_zero_key(&mut st);
    assert!(!missing_receivers(&st));
    assert_eq!(key_registered(&mut st), Some(false));

    provision(&mut st).unwrap();

    assert_eq!(key_registered(&mut st), Some(true));
}

/// Opening the wallet with the seed registers the key of index zero that a wallet from an earlier
/// SDK build holds its receiver without, so it heals without the app calling
/// `provisionTPQReceivers`.
#[test]
fn opening_the_wallet_with_the_seed_registers_a_missing_key_of_index_zero() {
    let mut st = scanned_wallet();
    drop_index_zero_key(&mut st);
    assert_eq!(key_registered(&mut st), Some(false));

    let seed = test_seed(&st);
    provision_on_open(st.wallet_mut().db_mut(), seed).unwrap();

    assert_eq!(key_registered(&mut st), Some(true));
}

#[test]
fn a_provisioned_account_gets_a_post_quantum_only_address_from_its_seed() {
    let mut st = scanned_wallet();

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
    assert_eq!(address(&mut st).unwrap(), Some(first.clone()));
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
fn another_seed_is_refused_and_stores_nothing() {
    let mut st = scanned_wallet();
    let account = seed_account(&st);

    let error = provision_tpq_receivers(
        st.wallet_mut().db_mut(),
        &nu8_network(),
        account,
        SecretVec::new(vec![7u8; 32]),
    )
    .unwrap_err();

    assert!(
        matches!(error, TpqReceiversError::SeedMismatch),
        "{error:?}"
    );
    assert_eq!(error.unavailable(), None);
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

    let error = provision_tpq_receivers(
        st.wallet_mut().db_mut(),
        &nu8_network(),
        imported,
        SecretVec::new(vec![7u8; 32]),
    )
    .unwrap_err();
    assert!(
        matches!(error, TpqReceiversError::NotSeedAccount),
        "{error:?}"
    );
    assert_eq!(error.unavailable(), Some(Unavailable::NotSeedAccount));

    let error = tpq_address(st.wallet_mut().db_mut(), &nu8_network(), imported).unwrap_err();
    assert!(
        matches!(error, TpqReceiversError::NotSeedAccount),
        "{error:?}"
    );
}

#[test]
fn nothing_is_provisioned_before_nu8() {
    let mut st = scanned_wallet();
    let account = seed_account(&st);
    let seed = test_seed(&st);

    let error = provision_tpq_receivers(
        st.wallet_mut().db_mut(),
        &network_with_nu8_at(None),
        account,
        seed,
    )
    .unwrap_err();
    assert!(
        matches!(error, TpqReceiversError::UpgradeInactive),
        "{error:?}"
    );
    assert_eq!(error.unavailable(), Some(Unavailable::UpgradeInactive));

    let error = tpq_address(
        st.wallet_mut().db_mut(),
        &network_with_nu8_at(None),
        account,
    )
    .unwrap_err();
    assert!(
        matches!(error, TpqReceiversError::UpgradeInactive),
        "{error:?}"
    );
}

#[test]
fn nothing_is_provisioned_on_a_wallet_that_has_not_scanned() {
    let mut st = unscanned_wallet(nu8_network());

    let error = provision(&mut st).unwrap_err();

    assert!(
        matches!(error, TpqReceiversError::UpgradeInactive),
        "{error:?}"
    );
}

#[test]
fn on_mainnet_the_account_is_provisioned_and_gets_its_address_once_nu8_is_active() {
    let mut st = scanned_wallet();
    let account = seed_account(&st);
    let seed = test_seed(&st);
    let tip = st
        .wallet()
        .chain_height()
        .unwrap()
        .expect("a scanned wallet has a tip");
    let mainnet = AsMainnet(network_with_nu8_at(Some(tip)));

    provision_tpq_receivers(st.wallet_mut().db_mut(), &mainnet, account, seed).unwrap();
    assert!(!missing_receivers(&st));

    let address = tpq_address(st.wallet_mut().db_mut(), &mainnet, account)
        .unwrap()
        .expect("a provisioned account has an address");
    assert_eq!(address.pq_p2sh(), Some(&derived_receiver(&st, 0)));
}

#[test]
fn on_mainnet_nothing_is_provisioned_below_nu8() {
    let mut st = scanned_wallet();
    let account = seed_account(&st);
    let seed = test_seed(&st);

    let error = provision_tpq_receivers(
        st.wallet_mut().db_mut(),
        &Network::MainNetwork,
        account,
        seed,
    )
    .unwrap_err();
    assert!(
        matches!(error, TpqReceiversError::UpgradeInactive),
        "{error:?}"
    );
    assert_eq!(error.unavailable(), Some(Unavailable::UpgradeInactive));

    let error = tpq_address(st.wallet_mut().db_mut(), &Network::MainNetwork, account).unwrap_err();
    assert!(
        matches!(error, TpqReceiversError::UpgradeInactive),
        "{error:?}"
    );
}

#[test]
fn an_unknown_account_is_an_error() {
    let mut st = scanned_wallet();
    let unknown = AccountUuid::from_uuid(uuid::Uuid::from_bytes([9; 16]));
    let seed = test_seed(&st);

    let error = provision_tpq_receivers(st.wallet_mut().db_mut(), &nu8_network(), unknown, seed)
        .unwrap_err();
    assert!(
        matches!(error, TpqReceiversError::UnknownAccount),
        "{error:?}"
    );

    let error = tpq_address(st.wallet_mut().db_mut(), &nu8_network(), unknown).unwrap_err();
    assert!(
        matches!(error, TpqReceiversError::UnknownAccount),
        "{error:?}"
    );
}

/// A payment to the account's own post-quantum address builds with the account's spending key
/// alone (a post-quantum output needs no post-quantum key), and once mined the wallet keeps the
/// paid value as its own post-quantum coin (zcash/librustzcash#3649, #3668): the account balance
/// still holds it, in the post-quantum part the SDK reports as `AccountBalance.tpq`, and
/// the wallet's history of the transaction counts it as received.
#[test]
fn a_payment_to_the_own_post_quantum_address_stays_in_the_balance() {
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
    .expect("a seed account builds the payment without any post-quantum key");
    let txid = *txids.first();

    let tx = st.wallet().get_transaction(txid).unwrap().unwrap();
    let outputs = tx.transparent_bundle().unwrap().pq_outputs();
    assert_eq!(outputs.len(), 1);
    assert_eq!(
        outputs[0].commitment().as_bytes(),
        address.pq_p2sh().unwrap().commitment(),
        "the payment pays the account's own post-quantum receiver"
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
    let paid = outputs[0].value();
    assert_eq!(
        crate::tpq_balance::TpqBalance::of(balance)
            .unwrap()
            .spendable(),
        paid,
        "the paid value is the account's post-quantum balance"
    );
    assert_eq!(balance.total(), paid, "and all of the account's balance");
    let history = st.wallet().get_tx_history().unwrap();
    let summary = history
        .iter()
        .find(|summary| summary.txid() == txid)
        .expect("the payment is in the wallet's history");
    assert_eq!(
        summary.total_received(),
        paid,
        "the wallet owns the post-quantum output"
    );
}
