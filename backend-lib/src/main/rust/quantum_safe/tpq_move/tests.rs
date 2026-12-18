//! Tests for [`super::propose_tpq_move`], [`super::quote_tpq_move`] and the reading of the draws
//! the Kotlin SDK sends.
//!
//! The wallets are `zcash_client_backend`'s synthetic test wallets on a network where NU8 is
//! active, with one account derived from the test seed whose post-quantum receivers are
//! provisioned unless a test says otherwise.

use std::convert::Infallible;

use secrecy::{ExposeSecret, SecretVec};
use zcash_client_backend::{
    data_api::{
        Account as _,
        wallet::{
            SpendingKeys, create_proposed_transactions, input_selection::GreedyInputSelectorError,
        },
    },
    wallet::OvkPolicy,
};
use zcash_client_sqlite::ReceivedNoteId;
use zcash_keys::{address::Receiver, keys::transparent::pq::PqKeyIndex};
use zcash_primitives::transaction::TxVersion;
use zcash_protocol::{PoolType, consensus::BlockHeight};

use super::*;
use crate::{
    proving::NoSaplingProver,
    quantum_safe::{receivers::provision_tpq_receivers, tests::network_with_nu8_at},
    send_max::tests::{
        NOTE_VALUE, OVER_THE_ACTION_LIMIT, Received, TestProposal, TestWallet, nu8_network,
        wallet_with, wallet_with_orchard_notes_on,
    },
    system_rng,
    tpq_balance::TpqBalance,
};

fn account(st: &TestWallet) -> AccountUuid {
    st.test_account().unwrap().id()
}

/// A wallet on [`nu8_network`] holding `notes`, with the account's receivers provisioned.
fn provisioned(notes: &[Received]) -> TestWallet {
    provision(wallet_with(nu8_network(), notes))
}

/// `st` with the account's receivers provisioned on [`nu8_network`].
fn provision(mut st: TestWallet) -> TestWallet {
    let account = account(&st);
    let seed = SecretVec::new(st.test_seed().unwrap().expose_secret().clone());
    provision_tpq_receivers(st.wallet_mut().db_mut(), &nu8_network(), account, seed).unwrap();
    st
}

fn sources(
    transparent: Option<PqTransferAmount>,
    orchard: Option<PqTransferAmount>,
) -> PqTransferSources {
    PqTransferSources::new(transparent, None, orchard, None)
}

fn all() -> Option<PqTransferAmount> {
    Some(PqTransferAmount::All(MaxSpendMode::MaxSpendable))
}

fn exact(value: u64) -> Option<PqTransferAmount> {
    Some(PqTransferAmount::Exact(Zatoshis::const_from_u64(value)))
}

fn propose(st: &TestWallet, sources: PqTransferSources) -> Result<TestProposal, TpqMoveError> {
    propose_tpq_move(st.wallet(), &nu8_network(), account(st), sources)
}

fn quote(st: &TestWallet, sources: PqTransferSources) -> Result<Zatoshis, TpqMoveError> {
    quote_tpq_move(st.wallet(), &nu8_network(), account(st), sources)
}

/// The account's own post-quantum receiver at key index zero, as an address.
fn own_receiver(st: &TestWallet) -> zcash_address::ZcashAddress {
    let receiver = st
        .wallet()
        .get_pq_receiver_for_index(account(st), PqKeyIndex::ZERO)
        .unwrap()
        .expect("the receiver is provisioned");
    Receiver::PqP2sh(receiver).to_zcash_address(st.network().network_type())
}

/// The one payment of `proposal`, which has one step.
fn payment(proposal: &TestProposal) -> (zcash_address::ZcashAddress, Zatoshis) {
    assert_eq!(proposal.steps().len(), 1, "the move is one transaction");
    let step = proposal.steps().first();
    let payments = step.transaction_request().payments();
    assert_eq!(payments.len(), 1, "the move has one payment");
    let payment = payments.get(&0).unwrap();
    assert_eq!(step.payment_pools().get(&0), Some(&PoolType::TRANSPARENT));
    (
        payment.recipient_address().clone(),
        payment.amount().expect("the payment has an amount"),
    )
}

fn fee(proposal: &TestProposal) -> Zatoshis {
    proposal.steps().first().balance().fee_required()
}

#[test]
fn draws_are_read_per_pool_in_order() {
    let sources = sources_from_draws(&[DRAW_ALL, DRAW_OMITTED, 7, 0]).unwrap();

    assert_eq!(
        format!("{sources:?}"),
        format!(
            "{:?}",
            PqTransferSources::new(
                Some(PqTransferAmount::All(MaxSpendMode::MaxSpendable)),
                None,
                Some(PqTransferAmount::Exact(Zatoshis::const_from_u64(7))),
                Some(PqTransferAmount::Exact(Zatoshis::ZERO)),
            )
        )
    );
}

#[test]
fn draws_that_are_not_one_per_pool_are_refused() {
    assert_eq!(sources_from_draws(&[]).err(), Some(InvalidDraws));
    assert_eq!(
        sources_from_draws(&[DRAW_ALL, DRAW_ALL, DRAW_ALL]).err(),
        Some(InvalidDraws)
    );
    assert_eq!(
        sources_from_draws(&[DRAW_ALL, DRAW_ALL, DRAW_ALL, DRAW_ALL, DRAW_ALL]).err(),
        Some(InvalidDraws)
    );
}

#[test]
fn a_negative_value_that_is_no_draw_is_refused() {
    assert_eq!(
        sources_from_draws(&[-3, DRAW_OMITTED, DRAW_OMITTED, DRAW_OMITTED]).err(),
        Some(InvalidDraws)
    );
    assert_eq!(
        sources_from_draws(&[DRAW_OMITTED, DRAW_OMITTED, i64::MIN, DRAW_OMITTED]).err(),
        Some(InvalidDraws)
    );
}

/// A move of a whole pool pays the account's own receiver at index zero in a version 7
/// transaction, with the fee its quote names taken from the payment and no change. It builds with
/// the account's spending key alone, and once mined the moved value is the account's
/// post-quantum balance.
#[test]
fn a_whole_pool_moves_to_the_own_post_quantum_receiver() {
    let mut st = provisioned(&[Received::Orchard(NOTE_VALUE)]);

    let proposal = propose(&st, sources(None, all())).unwrap();

    let (recipient, paid) = payment(&proposal);
    let fee = fee(&proposal);
    assert_eq!(recipient, own_receiver(&st));
    assert_eq!(proposal.proposed_version(), Some(TxVersion::V7));
    assert_eq!(
        (paid + fee).unwrap(),
        Zatoshis::const_from_u64(NOTE_VALUE),
        "the fee comes out of the payment"
    );
    assert!(
        proposal
            .steps()
            .first()
            .balance()
            .proposed_change()
            .is_empty()
    );
    assert_eq!(quote(&st, sources(None, all())).unwrap(), fee);

    let network = *st.network();
    let usk = st.test_account().unwrap().usk().clone();
    let clock = st.clock().clone();
    let txids = create_proposed_transactions::<_, _, Infallible, _, Infallible, _>(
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
    .expect("the move builds with the account's spending key");
    let (height, _) = st.generate_next_block_including(*txids.first());
    st.scan_cached_blocks(height, 1);

    let summary = st
        .get_wallet_summary(ConfirmationsPolicy::MIN)
        .expect("a scanned wallet has a summary");
    let balance = summary.account_balances().get(&account(&st)).unwrap();
    assert_eq!(TpqBalance::of(balance).unwrap().spendable(), paid);
    assert_eq!(balance.total(), paid, "nothing but the moved value is left");
}

/// An exact draw from a shielded pool moves that amount less the fee, and returns the rest of the
/// spent note as Ironwood change.
#[test]
fn an_exact_draw_returns_the_rest_as_ironwood_change() {
    let st = provisioned(&[Received::Orchard(NOTE_VALUE)]);
    let amount = NOTE_VALUE / 2;

    let proposal = propose(&st, sources(None, exact(amount))).unwrap();

    let (_, paid) = payment(&proposal);
    let fee = fee(&proposal);
    assert_eq!((paid + fee).unwrap(), Zatoshis::const_from_u64(amount));
    let change = proposal.steps().first().balance().proposed_change();
    assert_eq!(change.len(), 1);
    assert_eq!(change[0].output_pool(), PoolType::IRONWOOD);
    assert_eq!(
        change[0].value(),
        Zatoshis::const_from_u64(NOTE_VALUE - amount)
    );
    assert_eq!(quote(&st, sources(None, exact(amount))).unwrap(), fee);
}

/// A draw that does not cover the fee is refused as such, and its quote still names the fee.
#[test]
fn a_draw_below_the_fee_is_refused_but_priced() {
    let st = provisioned(&[Received::Orchard(NOTE_VALUE)]);
    let fee = quote(&st, sources(None, exact(1_000))).unwrap();
    assert!(fee > Zatoshis::const_from_u64(1_000));

    let error = propose(&st, sources(None, exact(1_000))).unwrap_err();

    assert!(matches!(error, TpqMoveError::BelowFee), "{error:?}");
    assert_eq!(error.reason(), Some("below_fee"));
}

#[test]
fn a_draw_above_the_spendable_value_of_a_pool_names_the_pool() {
    let st = provisioned(&[Received::Orchard(NOTE_VALUE)]);

    let error = propose(&st, sources(None, exact(NOTE_VALUE + 1))).unwrap_err();

    assert!(
        matches!(
            error,
            TpqMoveError::ExceedsSpendable(MovePool::Shielded(ShieldedPool::Orchard))
        ),
        "{error:?}"
    );
    assert_eq!(error.reason(), Some("exceeds_spendable"));
    assert_eq!(error.pool().map(MovePool::name), Some("ORCHARD"));
    let quoted = quote(&st, sources(None, exact(NOTE_VALUE + 1)));
    assert!(
        matches!(
            quoted,
            Err(TpqMoveError::ExceedsSpendable(MovePool::Shielded(
                ShieldedPool::Orchard
            )))
        ),
        "{quoted:?}"
    );
}

#[test]
fn an_exact_transparent_draw_is_an_invalid_source() {
    let st = provisioned(&[Received::Orchard(NOTE_VALUE)]);

    let error = propose(&st, sources(exact(1_000), None)).unwrap_err();

    assert!(
        matches!(error, TpqMoveError::InvalidSource(MovePool::Transparent)),
        "{error:?}"
    );
    assert_eq!(error.reason(), Some("invalid_source"));
    assert_eq!(error.pool().map(MovePool::name), Some("TRANSPARENT"));
}

/// Before provisioning there is no receiver to move to, so the move is not available.
/// Judged under parameters on which NU8 never activates, the conditions do not hold.
#[test]
fn the_move_is_not_available_before_nu8() {
    let st = provisioned(&[Received::Orchard(NOTE_VALUE)]);
    let network = network_with_nu8_at(None);

    let error =
        propose_tpq_move(st.wallet(), &network, account(&st), sources(None, all())).unwrap_err();

    assert!(matches!(error, TpqMoveError::NotAvailable), "{error:?}");
    assert_eq!(error.reason(), Some("not_active"));
}

#[test]
fn an_unknown_account_is_an_error() {
    let st = provisioned(&[Received::Orchard(NOTE_VALUE)]);
    let unknown = AccountUuid::from_uuid(uuid::Uuid::from_bytes([9; 16]));

    let error =
        propose_tpq_move(st.wallet(), &nu8_network(), unknown, sources(None, all())).unwrap_err();

    assert!(matches!(error, TpqMoveError::UnknownAccount), "{error:?}");
    assert_eq!(error.reason(), None, "reported as the generic exception");
}

type TestError = DataApiError<
    SqliteClientError,
    Infallible,
    GreedyInputSelectorError,
    Infallible,
    Infallible,
    ReceivedNoteId,
>;

#[test]
fn a_wallet_that_must_scan_is_sync_required() {
    let error = classify(TestError::ScanRequired);

    assert!(matches!(error, TpqMoveError::SyncRequired), "{error:?}");
    assert_eq!(error.reason(), Some("sync_required"));
}

#[test]
fn an_ephemeral_address_link_is_a_mixed_selection() {
    let error = classify(TestError::Proposal(
        ProposalError::EphemeralAddressLinkability,
    ));

    assert!(matches!(error, TpqMoveError::MixedInputs(_)), "{error:?}");
    assert_eq!(error.reason(), Some("mixed_inputs"));
}

#[test]
fn a_dust_payment_is_below_the_fee() {
    let error = classify(TestError::Proposal(
        ProposalError::PqPaymentBelowDustThreshold {
            payment_index: 0,
            value: Zatoshis::const_from_u64(1),
        },
    ));

    assert!(matches!(error, TpqMoveError::BelowFee), "{error:?}");
}

#[test]
fn a_transaction_version_the_target_height_cannot_carry_is_not_available() {
    let branch =
        zcash_protocol::consensus::BranchId::for_height(&nu8_network(), BlockHeight::from_u32(1));

    let error = classify(TestError::Proposal(ProposalError::IncompatibleTxVersion(
        branch,
    )));

    assert!(matches!(error, TpqMoveError::NotAvailable), "{error:?}");
}

#[test]
fn an_account_without_an_ironwood_receiver_for_change_cannot_move() {
    let error = classify(TestError::Proposal(
        ProposalError::PqTransferNoIronwoodReceiver,
    ));

    assert!(matches!(error, TpqMoveError::NotAvailable), "{error:?}");
    assert_eq!(error.reason(), Some("not_active"));
}

#[test]
fn a_move_that_does_not_fit_in_a_block_is_too_large() {
    let error = classify(TestError::Proposal(ProposalError::TransactionTooLarge {
        estimated_size: 3_000_000,
        limit: 2_000_000,
        sapling_input_count: 0,
        orchard_input_count: 0,
        ironwood_input_count: 5_000,
    }));

    assert!(matches!(error, TpqMoveError::TooLarge(_)), "{error:?}");
    assert_eq!(error.reason(), Some("too_large"));
    assert_eq!(error.pool(), None);
}

/// From NU7 a move that would spend more notes than the ZIP 218 action limits allow is refused
/// as too large when proposed and when quoted, although upstream's post-quantum transfer checks
/// neither.
#[test]
fn a_move_over_a_zip_218_action_limit_is_too_large() {
    let st = provision(wallet_with_orchard_notes_on(
        nu8_network(),
        OVER_THE_ACTION_LIMIT,
    ));

    let error = propose(&st, sources(None, all())).expect_err("the move is refused");
    assert!(matches!(error, TpqMoveError::TooLarge(_)), "{error:?}");
    assert_eq!(error.reason(), Some("too_large"));

    let error = quote(&st, sources(None, all())).expect_err("the quote is refused");
    assert!(matches!(error, TpqMoveError::TooLarge(_)), "{error:?}");
}

/// The classification of an upstream ZIP 218 refusal, as a move proposed by another path would
/// report it.
#[test]
fn a_move_over_a_zip_218_action_limit_is_classified_as_too_large() {
    let exceeded = zcash_protocol::zip218::ShieldedCounts::new(0, 0, 331, 0, 0)
        .check_transaction_limits()
        .expect_err("331 Orchard actions exceed the ZIP 218 limit");

    let error = classify(TestError::Proposal(
        ProposalError::ShieldedActionLimitExceeded(exceeded),
    ));

    assert!(matches!(error, TpqMoveError::TooLarge(_)), "{error:?}");
    assert_eq!(error.reason(), Some("too_large"));
}

#[test]
fn an_incomplete_shielding_stays_generic() {
    let error = classify(TestError::Proposal(ProposalError::ShieldingIncomplete {
        value_left: Zatoshis::const_from_u64(1),
    }));

    assert!(
        matches!(
            error,
            TpqMoveError::Proposal(ProposalError::ShieldingIncomplete { .. })
        ),
        "{error:?}"
    );
    assert_eq!(error.reason(), None);
}
