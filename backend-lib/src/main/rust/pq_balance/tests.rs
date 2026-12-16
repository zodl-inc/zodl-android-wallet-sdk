//! Tests for [`super::PqTransparentBalance`], and for the proposals that leave the post-quantum
//! coins it counts untouched.
//!
//! The wallets are `zcash_client_backend`'s synthetic test wallets on a network where NU8 is
//! active, with one account derived from the test seed. Coins are stored the way the wallet
//! stores the UTXOs it fetches, as upstream's `received_pq_coin_is_counted_but_not_spendable`
//! test stores a post-quantum coin.

use transparent::bundle::{
    OutPoint, TxOut,
    pq::{self, Commitment, Scheme},
};
use zcash_address::unified::PqP2shReceiver;
use zcash_client_backend::{
    data_api::{
        Account as _, WalletRead as _, WalletSummary, WalletWrite as _, wallet::ConfirmationsPolicy,
    },
    proto::proposal::proposed_input,
    wallet::WalletTransparentOutput,
};
use zcash_client_sqlite::AccountUuid;
use zcash_keys::keys::{
    UnifiedAddressRequest,
    transparent::{TransparentKeyScope, pq::PqKeyIndex},
};
use zcash_protocol::consensus::BlockHeight;

use super::*;
use crate::send_max::tests::{
    NOTE_VALUE, Received, TestWallet, external_recipient, nu8_network, scanned_wallet_on,
    wallet_with,
};

const LEGACY_VALUE: u64 = 50_000;
const PQ_VALUE: u64 = 70_000;
const PQ_COMMITMENT: [u8; 32] = [3; 32];

fn seed_account(st: &TestWallet) -> AccountUuid {
    st.test_account().unwrap().id()
}

fn chain_tip(st: &TestWallet) -> BlockHeight {
    st.wallet().chain_height().unwrap().unwrap()
}

/// Stores a coin of `value` paid to the P2PKH receiver of the account's default address.
fn receive_legacy(st: &mut TestWallet, value: u64) {
    let account = seed_account(st);
    let address = st
        .wallet()
        .get_last_generated_address_matching(account, UnifiedAddressRequest::AllAvailableKeys)
        .unwrap()
        .unwrap();
    let taddr = *address
        .transparent()
        .and_then(|receiver| receiver.legacy())
        .unwrap();
    let utxo = WalletTransparentOutput::from_parts(
        OutPoint::new([1; 32], 0),
        TxOut::new(Zatoshis::const_from_u64(value), taddr.script().into()),
        Some(chain_tip(st)),
        Some(account),
        Some(TransparentKeyScope::EXTERNAL),
        None,
    )
    .unwrap();
    st.wallet_mut()
        .put_received_transparent_utxo(&utxo)
        .unwrap();
}

/// Stores a post-quantum P2SH receiver of the account and a coin of `value` paid to it.
fn receive_pq(st: &mut TestWallet, value: u64) {
    let account = seed_account(st);
    let mut receiver_bytes = [Scheme::BONSAI.to_byte(); 33];
    receiver_bytes[1..].copy_from_slice(&PQ_COMMITMENT);
    let receiver = PqP2shReceiver::from_bytes(receiver_bytes);
    st.wallet_mut()
        .store_pq_p2sh_receivers(account, PqKeyIndex::ZERO, &[receiver])
        .unwrap();
    let coin = pq::Output::new(
        Zatoshis::const_from_u64(value),
        Scheme::BONSAI,
        Commitment::from_bytes(PQ_COMMITMENT),
    );
    let utxo = WalletTransparentOutput::from_pq_parts(
        OutPoint::new([2; 32], 0),
        coin,
        receiver,
        Some(chain_tip(st)),
        None,
        None,
        None,
    )
    .unwrap();
    st.wallet_mut()
        .put_received_transparent_utxo(&utxo)
        .unwrap();
}

/// The wallet summary under the policy `getWalletSummary` reads it with.
fn summary(st: &TestWallet) -> WalletSummary<AccountUuid> {
    st.wallet()
        .get_wallet_summary(ConfirmationsPolicy::default())
        .unwrap()
        .unwrap()
}

/// The post-quantum part of the test account's balance, as `getWalletSummary` reports it.
fn pq_of(st: &TestWallet) -> PqTransparentBalance {
    PqTransparentBalance::of(&summary(st).account_balances()[&seed_account(st)]).unwrap()
}

#[test]
fn a_pq_coin_counts_once_and_outside_the_funds_to_shield() {
    let mut st = scanned_wallet_on(nu8_network());
    receive_legacy(&mut st, LEGACY_VALUE);
    receive_pq(&mut st, PQ_VALUE);
    let account = seed_account(&st);

    let summary = summary(&st);

    let balance = &summary.account_balances()[&account];
    assert_eq!(
        balance.unshielded_balance().total(),
        Zatoshis::const_from_u64(LEGACY_VALUE),
        "upstream leaves the post-quantum coin out of the unshielded balance"
    );
    assert_eq!(
        PqTransparentBalance::of(balance).unwrap().spendable(),
        Zatoshis::const_from_u64(PQ_VALUE)
    );
    assert_eq!(
        balance.total(),
        Zatoshis::const_from_u64(LEGACY_VALUE + PQ_VALUE),
        "the account total counts each coin once"
    );
}

#[test]
fn an_unconfirmed_pq_coin_counts_as_spendable() {
    let mut st = scanned_wallet_on(nu8_network());
    receive_pq(&mut st, PQ_VALUE);

    assert_eq!(
        pq_of(&st),
        PqTransparentBalance {
            spendable: Zatoshis::const_from_u64(PQ_VALUE),
            pending: Zatoshis::ZERO,
        }
    );
}

/// Upstream reports a post-quantum coin as pending until the wallet can spend it: the SDK's own
/// rule counts it as spendable.
#[test]
fn upstream_pending_pq_value_counts_as_spendable() {
    let mut st = scanned_wallet_on(nu8_network());
    receive_pq(&mut st, PQ_VALUE);
    let account = seed_account(&st);

    let summary = summary(&st);
    let upstream = summary.account_balances()[&account].pq_balance();

    assert_eq!(
        (upstream.spendable_value(), upstream.total()),
        (Zatoshis::ZERO, Zatoshis::const_from_u64(PQ_VALUE)),
        "upstream does not count the coin as spendable"
    );
    assert_eq!(pq_of(&st).spendable(), upstream.total());
}

#[test]
fn locked_pq_value_is_pending_and_uneconomic_value_is_in_neither() {
    let mut balance = Balance::ZERO;
    balance
        .add_pending_spendable_value(Zatoshis::const_from_u64(PQ_VALUE))
        .unwrap();
    balance
        .add_locked_value(Zatoshis::const_from_u64(LEGACY_VALUE))
        .unwrap();
    balance
        .add_uneconomic_value(Zatoshis::const_from_u64(1_000))
        .unwrap();

    assert_eq!(
        PqTransparentBalance::from_balance(&balance).unwrap(),
        PqTransparentBalance {
            spendable: Zatoshis::const_from_u64(PQ_VALUE),
            pending: Zatoshis::const_from_u64(LEGACY_VALUE),
        }
    );
}

#[test]
fn an_account_without_pq_coins_keeps_its_unshielded_total() {
    let mut st = scanned_wallet_on(nu8_network());
    receive_legacy(&mut st, LEGACY_VALUE);
    let account = seed_account(&st);

    let summary = summary(&st);

    let balance = &summary.account_balances()[&account];
    assert_eq!(
        PqTransparentBalance::of(balance).unwrap(),
        PqTransparentBalance::ZERO
    );
    assert_eq!(
        balance.unshielded_balance().total(),
        Zatoshis::const_from_u64(LEGACY_VALUE)
    );
}

/// Proposes shielding all of the account's transparent funds of at least 10 000 zatoshis per
/// receiver, as `proposeShielding` does when no receiver is given.
fn propose_shielding(st: &mut TestWallet) -> Option<crate::Proposal> {
    let account = seed_account(st);
    let network = *st.network();
    crate::propose_shielding_inner(
        st.wallet_mut(),
        &network,
        account,
        Zatoshis::const_from_u64(10_000),
        None,
        None,
    )
    .unwrap_or_else(|e| panic!("the shielding must propose: {e:#}"))
}

#[test]
fn shielding_never_offers_a_pq_coin() {
    let mut st = scanned_wallet_on(nu8_network());
    receive_pq(&mut st, PQ_VALUE);

    assert!(
        propose_shielding(&mut st).is_none(),
        "a post-quantum coin alone leaves nothing to shield"
    );
}

#[test]
fn shielding_spends_only_the_legacy_coins() {
    let mut st = scanned_wallet_on(nu8_network());
    receive_legacy(&mut st, LEGACY_VALUE);
    receive_pq(&mut st, PQ_VALUE);

    let proposal = propose_shielding(&mut st).expect("the legacy coin is to be shielded");

    let inputs = proposal
        .steps
        .iter()
        .flat_map(|step| step.inputs.iter())
        .map(|input| match &input.value {
            Some(proposed_input::Value::ReceivedOutput(output)) => {
                (output.txid.clone(), output.value)
            }
            other => panic!("a shielding step spends only received coins, not {other:?}"),
        })
        .collect::<Vec<_>>();
    assert_eq!(inputs, vec![(vec![1; 32], LEGACY_VALUE)]);
}

/// A transfer that the Orchard note alone cannot pay, and the note and the post-quantum coin
/// together could, fails when the wallet holds no public key for the coin's receiver: the wallet
/// counts the coin as spendable, but selects a post-quantum coin only once
/// `register_pq_spending_key` stored the key of its receiver (zcash/librustzcash#3673), which
/// provisioning does for external key index zero (see `quantum_safe::pq_spend`'s tests for a
/// coin that is spent).
#[test]
fn a_transfer_that_needs_an_unregistered_pq_coin_fails() {
    let mut st = wallet_with(nu8_network(), &[Received::Orchard(NOTE_VALUE)]);
    receive_pq(&mut st, PQ_VALUE);
    let account = seed_account(&st);
    let network = *st.network();
    let to = external_recipient(&st);

    let error = crate::propose_transfer_inner(
        st.wallet_mut(),
        &network,
        account,
        to,
        Zatoshis::const_from_u64(NOTE_VALUE + PQ_VALUE / 2),
        None,
        &crate::size_bound::TransactionSizeBound::CONSENSUS,
    )
    .expect_err("the transfer proposal does not select the post-quantum coin");

    assert!(
        format!("{error:#}").contains("Insufficient balance"),
        "unexpected error: {error:#}"
    );
}
