//! Tests for [`super::quantum_safe_conditions`].
//!
//! The wallets are `zcash_client_backend`'s synthetic test wallets. The wallet database and the
//! parameters the conditions are judged on are separate arguments, so one wallet is judged under
//! several networks: mainnet parameters for the network rule, and parameters that activate NU8
//! at chosen heights around the wallet's chain tip for the upgrade rule.

use zcash_client_backend::data_api::{
    AccountBirthday, AccountPurpose, WalletWrite as _,
    testing::{TestBuilder, TestState},
};
use zcash_client_sqlite::{
    AccountUuid,
    testing::{
        BlockCache,
        db::{TestDb, TestDbFactory},
    },
};
use zcash_primitives::block::BlockHash;
use zcash_protocol::{
    consensus::{BlockHeight, Network},
    local_consensus::LocalNetwork,
};

use super::*;
use crate::send_max::tests::nu8_network;

type TestWallet = TestState<BlockCache, TestDb, LocalNetwork>;

/// A wallet on `network` with one seed-derived account that has scanned nothing.
fn unscanned_wallet_on(network: LocalNetwork) -> TestWallet {
    TestBuilder::new()
        .with_data_store_factory(TestDbFactory::default())
        .with_block_cache(BlockCache::new())
        .with_network(network)
        .with_account_from_sapling_activation(BlockHash([0; 32]))
        .build()
}

/// A wallet on [`nu8_network`] that has scanned one empty block, so it knows its chain tip.
fn scanned_wallet() -> TestWallet {
    let mut st = unscanned_wallet_on(nu8_network());
    let (height, _) = st.generate_empty_block();
    st.scan_cached_blocks(height, 1);
    st
}

fn seed_account(st: &TestWallet) -> AccountUuid {
    st.test_account().unwrap().id()
}

fn chain_tip(st: &TestWallet) -> BlockHeight {
    st.wallet()
        .chain_height()
        .unwrap()
        .expect("a scanned wallet has a tip")
}

/// Parameters that are NU8 from `nu8`, and otherwise those of [`nu8_network`].
fn network_with_nu8_at(nu8: Option<BlockHeight>) -> LocalNetwork {
    LocalNetwork {
        nu8,
        ..nu8_network()
    }
}

#[test]
fn a_seed_derived_account_is_a_seed_account() {
    let st = scanned_wallet();
    let conditions =
        quantum_safe_conditions(st.wallet(), &nu8_network(), seed_account(&st)).unwrap();
    assert!(conditions.is_seed_account);
}

#[test]
fn an_imported_account_is_not_a_seed_account() {
    let mut st = scanned_wallet();
    // A key from another seed, so that it overlaps no account of the wallet.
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
        .unwrap();

    let conditions = quantum_safe_conditions(st.wallet(), &nu8_network(), imported.id()).unwrap();

    assert!(!conditions.is_seed_account);
    assert!(
        quantum_safe_conditions(st.wallet(), &nu8_network(), seed_account(&st))
            .unwrap()
            .is_seed_account,
        "the seed account of the same wallet still is one"
    );
}

#[test]
fn the_upgrade_is_active_on_a_network_that_has_activated_it_after_a_scanned_block() {
    let st = scanned_wallet();
    let conditions =
        quantum_safe_conditions(st.wallet(), &nu8_network(), seed_account(&st)).unwrap();
    assert!(conditions.is_upgrade_active);
}

#[test]
fn the_upgrade_is_not_active_on_a_network_without_it() {
    let st = scanned_wallet();
    let conditions =
        quantum_safe_conditions(st.wallet(), &network_with_nu8_at(None), seed_account(&st))
            .unwrap();
    assert!(!conditions.is_upgrade_active);
}

#[test]
fn the_upgrade_is_not_active_on_a_wallet_that_has_not_scanned() {
    let st = unscanned_wallet_on(nu8_network());
    assert_eq!(st.wallet().chain_height().unwrap(), None);
    let conditions =
        quantum_safe_conditions(st.wallet(), &nu8_network(), seed_account(&st)).unwrap();
    assert!(!conditions.is_upgrade_active);
}

#[test]
fn the_upgrade_is_judged_at_the_block_after_the_chain_tip() {
    let st = scanned_wallet();
    let next = chain_tip(&st) + 1;
    let judged = |nu8: BlockHeight| {
        quantum_safe_conditions(
            st.wallet(),
            &network_with_nu8_at(Some(nu8)),
            seed_account(&st),
        )
        .unwrap()
        .is_upgrade_active
    };
    assert!(judged(next), "activating at the next block is active");
    assert!(judged(next - 1), "activating at the tip is active");
    assert!(
        !judged(next + 1),
        "activating one block after the next is not"
    );
}

#[test]
fn mainnet_is_not_a_supported_network() {
    let st = scanned_wallet();
    let conditions =
        quantum_safe_conditions(st.wallet(), &Network::MainNetwork, seed_account(&st)).unwrap();
    assert!(!conditions.is_network_supported);
}

#[test]
fn testnet_and_regtest_are_supported_networks() {
    let st = scanned_wallet();
    let account = seed_account(&st);
    assert!(
        quantum_safe_conditions(st.wallet(), &Network::TestNetwork, account)
            .unwrap()
            .is_network_supported
    );
    assert!(
        quantum_safe_conditions(st.wallet(), &nu8_network(), account)
            .unwrap()
            .is_network_supported,
        "a local network is a regtest network"
    );
}

#[test]
fn an_unknown_account_is_an_error() {
    let st = scanned_wallet();
    let unknown = AccountUuid::from_uuid(uuid::Uuid::from_bytes([9; 16]));
    assert!(quantum_safe_conditions(st.wallet(), &nu8_network(), unknown).is_err());
}
