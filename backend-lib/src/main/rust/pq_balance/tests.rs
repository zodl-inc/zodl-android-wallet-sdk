//! Tests for [`super::pq_transparent_balances`] and [`super::unshielded_excluding_pq`], and for
//! the proposals that leave the post-quantum coins these balances count untouched.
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
    data_api::{Account as _, WalletWrite as _, wallet::ConfirmationsPolicy},
    proto::proposal::proposed_input,
    wallet::WalletTransparentOutput,
};
use zcash_keys::keys::{
    UnifiedAddressRequest,
    transparent::{TransparentKeyScope, pq::PqKeyIndex},
};
use zcash_protocol::{consensus::BlockHeight, value::Zatoshis};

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

/// The wallet summary under the policy `getWalletSummary` reads it with, and the post-quantum
/// balances read alongside it.
fn balances(st: &TestWallet) -> (WalletSummary<AccountUuid>, PqTransparentBalances) {
    let policy = ConfirmationsPolicy::default();
    let summary = st.wallet().get_wallet_summary(policy).unwrap().unwrap();
    let pq = pq_transparent_balances(st.wallet().db(), &summary, policy).unwrap();
    (summary, pq)
}

#[test]
fn a_pq_coin_counts_once_and_outside_the_funds_to_shield() {
    let mut st = scanned_wallet_on(nu8_network());
    receive_legacy(&mut st, LEGACY_VALUE);
    receive_pq(&mut st, PQ_VALUE);
    let account = seed_account(&st);

    let (summary, pq) = balances(&st);

    let balance = &summary.account_balances()[&account];
    assert_eq!(
        balance.unshielded_balance().total(),
        Zatoshis::const_from_u64(LEGACY_VALUE + PQ_VALUE),
        "upstream counts the post-quantum coin in the unshielded balance"
    );
    let pq = pq[&account];
    assert_eq!(pq.total(), Zatoshis::const_from_u64(PQ_VALUE));
    assert_eq!(
        unshielded_excluding_pq(balance, &pq),
        Zatoshis::const_from_u64(LEGACY_VALUE)
    );
}

#[test]
fn an_unconfirmed_pq_coin_counts_as_spendable() {
    let mut st = scanned_wallet_on(nu8_network());
    receive_pq(&mut st, PQ_VALUE);
    let account = seed_account(&st);

    let (_, pq) = balances(&st);

    assert_eq!(
        pq[&account],
        PqTransparentBalance {
            spendable: Zatoshis::const_from_u64(PQ_VALUE),
            pending: Zatoshis::ZERO,
            total: Zatoshis::const_from_u64(PQ_VALUE),
        }
    );
}

#[test]
fn an_account_without_pq_coins_keeps_its_unshielded_total() {
    let mut st = scanned_wallet_on(nu8_network());
    receive_legacy(&mut st, LEGACY_VALUE);
    let account = seed_account(&st);

    let (summary, pq) = balances(&st);

    let pq = pq[&account];
    assert_eq!(pq, PqTransparentBalance::ZERO);
    assert_eq!(
        unshielded_excluding_pq(&summary.account_balances()[&account], &pq),
        Zatoshis::const_from_u64(LEGACY_VALUE)
    );
}

#[test]
fn a_pq_balance_above_the_unshielded_total_leaves_nothing_to_shield() {
    let mut st = scanned_wallet_on(nu8_network());
    receive_legacy(&mut st, LEGACY_VALUE);
    let account = seed_account(&st);
    let (summary, _) = balances(&st);
    let larger = PqTransparentBalance {
        spendable: Zatoshis::const_from_u64(LEGACY_VALUE + 1),
        pending: Zatoshis::ZERO,
        total: Zatoshis::const_from_u64(LEGACY_VALUE + 1),
    };

    assert_eq!(
        unshielded_excluding_pq(&summary.account_balances()[&account], &larger),
        Zatoshis::ZERO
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
/// together could, fails: the wallet counts the coin as spendable but cannot select it yet
/// (zcash/librustzcash#3673).
#[test]
fn a_transfer_that_needs_a_pq_coin_fails() {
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
    .expect_err("the wallet cannot spend its post-quantum coin yet");

    assert!(
        format!("{error:#}").contains("Insufficient balance"),
        "unexpected error: {error:#}"
    );
}
