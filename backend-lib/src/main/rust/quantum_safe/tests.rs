//! Tests for [`super::quantum_safe_conditions`].
//!
//! The wallets are `zcash_client_backend`'s synthetic test wallets. The wallet database and the
//! parameters the conditions are judged on are separate arguments, so one wallet is judged under
//! several networks: parameters that activate NU8 at chosen heights around the wallet's chain tip
//! for the upgrade rule, and mainnet parameters to show that mainnet follows the same rule.

use zcash_client_backend::data_api::{AccountBirthday, AccountPurpose, WalletWrite as _};
use zcash_client_sqlite::AccountUuid;
use zcash_protocol::{
    consensus::{BlockHeight, Network, NetworkType, NetworkUpgrade},
    local_consensus::LocalNetwork,
};

use super::*;
use crate::send_max::tests::{TestWallet, nu8_network, scanned_wallet_on, unscanned_wallet};

/// A wallet on [`nu8_network`] that has scanned one empty block, so it knows its chain tip.
pub(super) fn scanned_wallet() -> TestWallet {
    scanned_wallet_on(nu8_network())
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

/// Parameters that are NU8 from `nu8`, and otherwise those of [`nu8_network`]. A network's upgrades
/// activate in order, so when `nu8` is below the NU7 height of [`nu8_network`], Blossom through NU7
/// activate at `nu8` as well; the conditions read only the NU8 height.
pub(crate) fn network_with_nu8_at(nu8: Option<BlockHeight>) -> LocalNetwork {
    let base = nu8_network();
    let height = |upgrade| {
        base.activation_height(upgrade)
            .expect("the NU8 test network activates every upgrade")
    };
    let nu7 = height(NetworkUpgrade::Nu7);
    let mut steps = vec![
        (
            NetworkUpgrade::Overwinter,
            height(NetworkUpgrade::Overwinter),
        ),
        (NetworkUpgrade::Sapling, height(NetworkUpgrade::Sapling)),
        (NetworkUpgrade::Nu7, nu8.map_or(nu7, |nu8| nu7.min(nu8))),
    ];
    if let Some(nu8) = nu8 {
        steps.push((NetworkUpgrade::Nu8, nu8));
    }
    LocalNetwork::new(&steps).expect("the activation heights are in activation order")
}

/// Parameters that report mainnet as their network type, with the activation heights of the
/// wrapped parameters, so that a test wallet's chain tip can be judged as mainnet at or after NU8.
#[derive(Clone)]
pub(crate) struct AsMainnet<P>(pub(crate) P);

impl<P: Parameters> Parameters for AsMainnet<P> {
    fn network_type(&self) -> NetworkType {
        NetworkType::Main
    }

    fn activation_height(&self, nu: NetworkUpgrade) -> Option<BlockHeight> {
        self.0.activation_height(nu)
    }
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

    assert_eq!(conditions.account_origin, AccountOrigin::Imported);
    assert_eq!(
        quantum_safe_conditions(st.wallet(), &nu8_network(), seed_account(&st))
            .unwrap()
            .account_origin,
        AccountOrigin::Seed,
        "the seed account of the same wallet still is one"
    );
}

#[test]
fn the_upgrade_is_not_active_on_a_network_without_it() {
    let st = scanned_wallet();
    let conditions =
        quantum_safe_conditions(st.wallet(), &network_with_nu8_at(None), seed_account(&st))
            .unwrap();
    assert_eq!(conditions.nu8_status, Nu8Status::Inactive);
}

#[test]
fn the_upgrade_is_not_active_on_a_wallet_that_has_not_scanned() {
    let st = unscanned_wallet(nu8_network());
    assert_eq!(st.wallet().chain_height().unwrap(), None);
    let conditions =
        quantum_safe_conditions(st.wallet(), &nu8_network(), seed_account(&st)).unwrap();
    assert_eq!(conditions.nu8_status, Nu8Status::Inactive);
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
        .nu8_status
    };
    assert_eq!(
        judged(next),
        Nu8Status::Active,
        "activating at the next block is active"
    );
    assert_eq!(
        judged(next - 1),
        Nu8Status::Active,
        "activating at the tip is active"
    );
    assert_eq!(
        judged(next + 1),
        Nu8Status::Inactive,
        "activating one block after the next is not"
    );
}

#[test]
fn on_mainnet_both_conditions_hold_once_nu8_is_active() {
    let st = scanned_wallet();
    let mainnet = AsMainnet(network_with_nu8_at(Some(chain_tip(&st))));
    assert_eq!(
        quantum_safe_conditions(st.wallet(), &mainnet, seed_account(&st)).unwrap(),
        QuantumSafeConditions {
            account_origin: AccountOrigin::Seed,
            nu8_status: Nu8Status::Active,
        }
    );
}

#[test]
fn on_mainnet_the_upgrade_is_not_active_below_nu8() {
    let st = scanned_wallet();
    let account = seed_account(&st);
    assert_eq!(
        quantum_safe_conditions(st.wallet(), &Network::MainNetwork, account)
            .unwrap()
            .nu8_status,
        Nu8Status::Inactive,
        "the test wallet's chain tip is far below mainnet's NU8 height"
    );
    assert_eq!(
        quantum_safe_conditions(
            st.wallet(),
            &AsMainnet(network_with_nu8_at(Some(chain_tip(&st) + 2))),
            account,
        )
        .unwrap()
        .nu8_status,
        Nu8Status::Inactive,
        "activating one block after the next is not active on mainnet either"
    );
}

#[test]
fn an_unknown_account_is_an_error() {
    let st = scanned_wallet();
    let unknown = AccountUuid::from_uuid(uuid::Uuid::from_bytes([9; 16]));
    assert!(quantum_safe_conditions(st.wallet(), &nu8_network(), unknown).is_err());
}
