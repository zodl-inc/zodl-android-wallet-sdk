//! Tests for [`super::TpqBalance`], and for the proposals that leave the post-quantum
//! coins it counts untouched.
//!
//! The wallets are `zcash_client_backend`'s synthetic test wallets on a network where NU8 is
//! active, with one account derived from the test seed, which librustzcash provisions with its
//! post-quantum receiver at key index zero and that receiver's key. Coins are stored the way the
//! wallet stores the UTXOs it fetches.

use transparent::bundle::{
    OutPoint, TxOut,
    pq::{self, Commitment, Scheme},
};
use zcash_client_backend::{
    data_api::{
        Account as _, Balance, WalletRead as _, WalletSummary, WalletWrite as _,
        wallet::ConfirmationsPolicy,
    },
    proto::proposal::proposed_input,
    wallet::WalletTransparentOutput,
};
use zcash_client_sqlite::AccountUuid;
use zcash_keys::keys::{UnifiedAddressRequest, transparent::TransparentKeyScope};
use zcash_protocol::consensus::{BlockHeight, COINBASE_MATURITY_BLOCKS};

use super::*;
use crate::send_max::tests::{
    CONFIRMATIONS, NOTE_VALUE, Received, TestWallet, external_recipient, mine_empty_blocks,
    nu8_network, scan_from, scanned_wallet_on, wallet_with,
};

const LEGACY_VALUE: u64 = 50_000;
const TPQ_VALUE: u64 = 70_000;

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

/// Stores a coin of `value` paid to the post-quantum receiver librustzcash provisioned for the
/// account, mined at the chain tip.
fn receive_tpq(st: &mut TestWallet, value: u64) {
    let account = seed_account(st);
    let (address, _) = st
        .wallet_mut()
        .get_next_available_address(account, UnifiedAddressRequest::PQ_P2SH_ONLY)
        .unwrap()
        .expect("librustzcash provisioned the account's post-quantum receiver");
    let receiver = *address
        .pq_p2sh()
        .expect("a post-quantum-only address has a post-quantum receiver");
    let coin = pq::Output::new(
        Zatoshis::const_from_u64(value),
        Scheme::BONSAI,
        Commitment::from_bytes(*receiver.commitment()),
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

/// Drops the registered key of the account's post-quantum receiver, as a wallet provisioned
/// before its key was registered holds the receiver.
fn drop_tpq_key(st: &mut TestWallet) {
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

/// The wallet summary under the policy `getWalletSummary` reads it with.
fn summary(st: &TestWallet) -> WalletSummary<AccountUuid> {
    summary_under(st, ConfirmationsPolicy::default())
}

fn summary_under(st: &TestWallet, policy: ConfirmationsPolicy) -> WalletSummary<AccountUuid> {
    st.wallet().get_wallet_summary(policy).unwrap().unwrap()
}

/// The post-quantum part of the test account's balance under `policy`, as `getWalletSummary`
/// reports it.
fn tpq_under(st: &TestWallet, policy: ConfirmationsPolicy) -> TpqBalance {
    TpqBalance::of(&summary_under(st, policy).account_balances()[&seed_account(st)]).unwrap()
}

/// Proposes paying [`NOTE_VALUE`] plus half of [`TPQ_VALUE`] to an address outside the wallet,
/// which the Orchard note alone cannot fund, as the JNI `proposeTransfer` proposes it.
fn propose_beyond_the_note(st: &mut TestWallet) -> anyhow::Result<crate::Proposal> {
    let account = seed_account(st);
    let network = *st.network();
    let to = external_recipient(st);
    crate::propose_transfer_inner(
        st.wallet_mut(),
        &network,
        account,
        to,
        Zatoshis::const_from_u64(NOTE_VALUE + TPQ_VALUE / 2),
        None,
        &crate::size_bound::TransactionSizeBound::CONSENSUS,
    )
}

#[test]
fn a_tpq_coin_counts_once_and_outside_the_funds_to_shield() {
    let mut st = scanned_wallet_on(nu8_network());
    receive_legacy(&mut st, LEGACY_VALUE);
    receive_tpq(&mut st, TPQ_VALUE);
    let account = seed_account(&st);

    let summary = summary(&st);

    let balance = &summary.account_balances()[&account];
    assert_eq!(
        balance.unshielded_balance().total(),
        Zatoshis::const_from_u64(LEGACY_VALUE),
        "upstream leaves the post-quantum coin out of the unshielded balance"
    );
    let pq = TpqBalance::of(balance).unwrap();
    assert_eq!(
        (pq.spendable() + pq.pending()).unwrap(),
        Zatoshis::const_from_u64(TPQ_VALUE)
    );
    assert_eq!(
        balance.total(),
        Zatoshis::const_from_u64(LEGACY_VALUE + TPQ_VALUE),
        "the account total counts each coin once"
    );
}

/// Under the policy `getWalletSummary` reads the balance with, which allows zero-confirmation
/// shielding, upstream counts a post-quantum coin as spendable only once it has the
/// confirmations a payment requires (zcash/librustzcash#3742): pending, and no proposal selects
/// it, until it has them; then spendable.
///
/// The coin here is stored as a fetched UTXO, without its funding transaction. Selection also
/// requires evidence that such a coin is not a coinbase output, or coinbase maturity
/// (zcash/librustzcash#3726), which the summary does not check, so a payment selects this coin
/// only at maturity. The SDK finds its post-quantum coins through the receivers' history, which
/// stores each funding transaction, so a payment selects them from the confirmations on (see the
/// `quantum_safe::tpq_spend` tests).
#[test]
fn a_tpq_coin_is_pending_until_it_has_the_confirmations_of_a_payment() {
    let mut st = wallet_with(nu8_network(), &[Received::Orchard(NOTE_VALUE)]);
    receive_tpq(&mut st, TPQ_VALUE);
    let policy = ConfirmationsPolicy::default();

    assert_eq!(
        tpq_under(&st, policy),
        TpqBalance {
            spendable: Zatoshis::ZERO,
            pending: Zatoshis::const_from_u64(TPQ_VALUE),
        },
        "one confirmation"
    );
    let error = propose_beyond_the_note(&mut st)
        .expect_err("a payment does not select the coin with one confirmation");
    assert!(
        format!("{error:#}").contains("Insufficient balance"),
        "unexpected error: {error:#}"
    );

    let next = st.latest_cached_block().unwrap().height() + 1;
    mine_empty_blocks(&mut st, CONFIRMATIONS - 1);
    scan_from(&mut st, next);

    assert_eq!(
        tpq_under(&st, policy),
        TpqBalance {
            spendable: Zatoshis::const_from_u64(TPQ_VALUE),
            pending: Zatoshis::ZERO,
        },
        "ten confirmations"
    );

    let next = st.latest_cached_block().unwrap().height() + 1;
    mine_empty_blocks(&mut st, COINBASE_MATURITY_BLOCKS as usize - CONFIRMATIONS);
    scan_from(&mut st, next);
    propose_beyond_the_note(&mut st).expect("a payment selects the mature coin");
}

/// The total reported is the post-quantum total of the summary: spendable and pending add up to
/// it whatever the confirmations.
#[test]
fn spendable_and_pending_add_up_to_the_post_quantum_total() {
    let mut st = scanned_wallet_on(nu8_network());
    receive_tpq(&mut st, TPQ_VALUE);

    let pq = tpq_under(&st, ConfirmationsPolicy::default());

    assert_eq!(
        (pq.spendable() + pq.pending()).unwrap(),
        summary(&st).account_balances()[&seed_account(&st)]
            .pq_balance()
            .total()
    );
}

/// A coin at a receiver whose key the wallet does not hold cannot be selected, so upstream does
/// not count it as spendable, however confirmed it is.
#[test]
fn a_tpq_coin_without_its_key_is_pending() {
    let mut st = scanned_wallet_on(nu8_network());
    receive_tpq(&mut st, TPQ_VALUE);
    drop_tpq_key(&mut st);

    let next = st.latest_cached_block().unwrap().height() + 1;
    mine_empty_blocks(&mut st, CONFIRMATIONS - 1);
    scan_from(&mut st, next);

    assert_eq!(
        tpq_under(&st, ConfirmationsPolicy::default()),
        TpqBalance {
            spendable: Zatoshis::ZERO,
            pending: Zatoshis::const_from_u64(TPQ_VALUE),
        }
    );
}

#[test]
fn locked_and_pending_tpq_value_is_pending_and_uneconomic_value_is_in_neither() {
    let mut balance = Balance::ZERO;
    balance
        .add_spendable_value(Zatoshis::const_from_u64(NOTE_VALUE))
        .unwrap();
    balance
        .add_pending_spendable_value(Zatoshis::const_from_u64(TPQ_VALUE))
        .unwrap();
    balance
        .add_locked_value(Zatoshis::const_from_u64(LEGACY_VALUE))
        .unwrap();
    balance
        .add_uneconomic_value(Zatoshis::const_from_u64(1_000))
        .unwrap();

    assert_eq!(
        TpqBalance::from_balance(&balance).unwrap(),
        TpqBalance {
            spendable: Zatoshis::const_from_u64(NOTE_VALUE),
            pending: Zatoshis::const_from_u64(TPQ_VALUE + LEGACY_VALUE),
        }
    );
}

#[test]
fn an_account_without_tpq_coins_keeps_its_unshielded_total() {
    let mut st = scanned_wallet_on(nu8_network());
    receive_legacy(&mut st, LEGACY_VALUE);
    let account = seed_account(&st);

    let summary = summary(&st);

    let balance = &summary.account_balances()[&account];
    assert_eq!(TpqBalance::of(balance).unwrap(), TpqBalance::ZERO);
    assert_eq!(
        balance.unshielded_balance().total(),
        Zatoshis::const_from_u64(LEGACY_VALUE)
    );
}

/// Without post-quantum coins every split is zero.
#[test]
fn without_tpq_coins_the_split_is_all_zero() {
    let mut st = wallet_with(nu8_network(), &[Received::Orchard(NOTE_VALUE)]);
    receive_legacy(&mut st, LEGACY_VALUE);

    for balance in summary(&st).account_balances().values() {
        assert_eq!(TpqBalance::of(balance).unwrap(), TpqBalance::ZERO);
    }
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
fn shielding_never_offers_a_tpq_coin() {
    let mut st = scanned_wallet_on(nu8_network());
    receive_tpq(&mut st, TPQ_VALUE);

    assert!(
        propose_shielding(&mut st).is_none(),
        "a post-quantum coin alone leaves nothing to shield"
    );
}

#[test]
fn shielding_spends_only_the_legacy_coins() {
    let mut st = scanned_wallet_on(nu8_network());
    receive_legacy(&mut st, LEGACY_VALUE);
    receive_tpq(&mut st, TPQ_VALUE);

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
/// selects a post-quantum coin only once the key of its receiver is registered, as it counts it
/// as spendable only then (see `quantum_safe::tpq_spend`'s tests for a coin that is spent).
#[test]
fn a_transfer_that_needs_an_unregistered_tpq_coin_fails() {
    let mut st = wallet_with(nu8_network(), &[Received::Orchard(NOTE_VALUE)]);
    receive_tpq(&mut st, TPQ_VALUE);
    drop_tpq_key(&mut st);
    let account = seed_account(&st);
    let network = *st.network();
    let to = external_recipient(&st);

    let error = crate::propose_transfer_inner(
        st.wallet_mut(),
        &network,
        account,
        to,
        Zatoshis::const_from_u64(NOTE_VALUE + TPQ_VALUE / 2),
        None,
        &crate::size_bound::TransactionSizeBound::CONSENSUS,
    )
    .expect_err("the transfer proposal does not select the post-quantum coin");

    assert!(
        format!("{error:#}").contains("Insufficient balance"),
        "unexpected error: {error:#}"
    );
}

/// The transparent figures `JniAccountBalance` carries for the test account, under the policy
/// `getWalletSummary` reads the balance with.
fn unshielded_figures(st: &TestWallet) -> crate::UnshieldedFigures {
    crate::UnshieldedFigures::of(&summary(st).account_balances()[&seed_account(st)])
}

/// `JniAccountBalance.unshieldedSpendable` leaves out a legacy transparent coin until it has the
/// confirmations a payment requires of a coin received from someone else (10), while
/// `unshieldedBalance` counts it from the first. Immature coinbase outputs are left out of
/// `spendable_value()` too; upstream tests that split
/// (`zcash_client_backend::data_api::testing::transparent::transparent_coinbase_balance_split`),
/// and a fetched UTXO, as stored here, carries no coinbase flag to test it with.
#[test]
fn the_spendable_unshielded_value_leaves_unconfirmed_coins_out() {
    let mut st = wallet_with(nu8_network(), &[Received::Orchard(NOTE_VALUE)]);
    receive_legacy(&mut st, LEGACY_VALUE);

    assert_eq!(
        unshielded_figures(&st),
        crate::UnshieldedFigures {
            total: Zatoshis::const_from_u64(LEGACY_VALUE),
            spendable: Zatoshis::ZERO,
        },
        "one confirmation"
    );

    let next = st.latest_cached_block().unwrap().height() + 1;
    mine_empty_blocks(&mut st, CONFIRMATIONS - 2);
    scan_from(&mut st, next);
    assert_eq!(
        unshielded_figures(&st).spendable,
        Zatoshis::ZERO,
        "nine confirmations"
    );

    let next = st.latest_cached_block().unwrap().height() + 1;
    mine_empty_blocks(&mut st, 1);
    scan_from(&mut st, next);
    assert_eq!(
        unshielded_figures(&st),
        crate::UnshieldedFigures {
            total: Zatoshis::const_from_u64(LEGACY_VALUE),
            spendable: Zatoshis::const_from_u64(LEGACY_VALUE),
        },
        "ten confirmations"
    );
}
