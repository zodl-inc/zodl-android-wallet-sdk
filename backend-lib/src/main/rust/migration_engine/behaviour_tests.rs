//! Characterization tests for the two Orchard to Ironwood migration lanes that send the maximum:
//! the immediate migration ([`super::propose_immediate_send_max`]) and the engine's one-shot
//! crossing ([`crate::migration_send_max::propose_orchard_to_ironwood`]).
//!
//! They pin the behaviour both lanes have on `main`, so that no change to the user's Send Max
//! (`crate::send_max`) or to proposal error classification (`crate::proposal_error`) reaches
//! a migration: each lane keeps its own spend mode and gate, and its own failure text, as an
//! [`ImmediateSweepError`] from the immediate lane and untyped `anyhow` text from the engine
//! lane. The one exception is a sweep no block could hold: since
//! zcash/librustzcash#3737 upstream refuses one when proposing it, over the block's size or, from
//! NU7, over a ZIP 218 shielded action limit, and both lanes report that as
//! [`ProposalRejection::TransactionTooLarge`], so that it reaches Kotlin as the typed "too large"
//! exception an ordinary send gets.
//!
//! The immediate Sapling to Ironwood migration ([`super::propose_immediate_sapling_send_max`])
//! shares the immediate lane's body, but spends Sapling only, is gated on NU6.3, refuses a
//! view-only account, and is bounded by the ZIP 273 relay size rather than the block size.

use std::collections::BTreeSet;
use std::convert::Infallible;

use zcash_address::{
    ZcashAddress,
    unified::{self, Encoding as _},
};
use zcash_client_backend::data_api::{
    Account as _, AccountPurpose, WalletWrite as _,
    locking::{LockOwner, LockRequest},
    testing::{AddressType, FakeCompactOutput, TestBuilder},
    wallet::{ConfirmationsPolicy, input_selection::SpendPolicy, propose_transfer},
};
use zcash_client_backend::proposal::MaxTransactionSize;
use zcash_client_backend::zip321::{Payment, TransactionRequest};
use zcash_client_sqlite::AccountUuid;
use zcash_keys::keys::{UnifiedFullViewingKey, UnifiedSpendingKey};
use zcash_protocol::{
    PoolType, ShieldedPool, consensus::Parameters, local_consensus::LocalNetwork, value::Zatoshis,
};

use super::ImmediateSweepError;
use crate::proposal_error::ProposalRejection;
use crate::send_max::tests::{
    CONFIRMATIONS, NOTE_VALUE, OVER_THE_ACTION_LIMIT, Received, TestProposal, TestWallet,
    ironwood_active_network, mine_empty_blocks, nu8_network, receive, sapling_recipient, scan_from,
    small_note_value, spent_notes, spent_pools, unscanned_wallet, wallet_with,
    wallet_with_orchard_notes_on, wallet_with_too_many_notes_on,
};

/// The default test network, on which NU6.3 (Ironwood) is not active.
const PRE_NU6_3: LocalNetwork = TestBuilder::<(), ()>::DEFAULT_NETWORK;

/// The immediate migration's proposal for the test wallet's account.
fn propose_immediate(st: &mut TestWallet) -> Result<TestProposal, ImmediateSweepError> {
    let account = st.test_account().unwrap().id();
    let network = *st.network();
    super::propose_immediate_send_max(&network, st.wallet_mut(), account)
}

/// The engine lane's one-shot crossing proposal for the test wallet's account.
fn propose_engine(st: &mut TestWallet) -> anyhow::Result<TestProposal> {
    let account = st.test_account().unwrap().id();
    let network = *st.network();
    crate::migration_send_max::propose_orchard_to_ironwood(st.wallet_mut(), &network, account)
}

/// The account's own internal Orchard receiver, which both lanes pay.
fn own_internal_receiver(st: &TestWallet) -> ZcashAddress {
    let fvk =
        orchard::keys::FullViewingKey::from(st.test_account().unwrap().usk().orchard().unwrap());
    zcash_client_backend::address::Receiver::Orchard(
        fvk.address_at(0u32, orchard::keys::Scope::Internal),
    )
    .to_zcash_address(st.network().network_type())
}

/// Asserts `proposal` is a single transaction paying only `recipient`, with no memo.
fn assert_pays_only_without_memo(proposal: &TestProposal, recipient: &ZcashAddress) {
    assert_eq!(proposal.steps().len(), 1);
    let payments = proposal.steps().head.transaction_request().payments();
    assert_eq!(payments.len(), 1);
    let payment = payments.values().next().unwrap();
    assert_eq!(payment.recipient_address(), recipient);
    assert_eq!(payment.memo(), None);
}

/// Asserts that `error` is plain `anyhow` text starting with `prefix`, carrying no
/// [`ProposalRejection`] for the JNI layer to throw as a typed exception.
fn assert_untyped(error: &anyhow::Error, prefix: &str) {
    assert!(
        error.to_string().starts_with(prefix),
        "expected {prefix:?}, got {error}"
    );
    assert!(
        error.downcast_ref::<ProposalRejection>().is_none(),
        "a migration error must not be a classified ProposalRejection: {error:?}"
    );
}

/// Asserts that `error` is the typed [`ProposalRejection::TransactionTooLarge`], which the JNI
/// entry point throws as the `transaction_too_large` rejection.
fn assert_too_large(error: &anyhow::Error) {
    let rejection = error
        .downcast_ref::<ProposalRejection>()
        .unwrap_or_else(|| panic!("expected a typed rejection, got {error:?}"));
    assert_eq!(rejection, &ProposalRejection::TransactionTooLarge);
    assert_eq!(rejection.rejection_reason(), Some("transaction_too_large"));
}

/// Asserts that the immediate lane's `error` is the "too large" rejection, and that the JNI layer
/// can still downcast it once converted to its own error type.
fn assert_immediate_too_large(error: ImmediateSweepError) {
    assert!(
        matches!(
            error,
            ImmediateSweepError::Rejected(ProposalRejection::TransactionTooLarge)
        ),
        "expected the too large rejection, got {error:?}"
    );
    assert_too_large(&error.into_anyhow());
}

/// Asserts that the immediate lane's `error` converts to the JNI layer's error type with exactly
/// `message`, carrying no [`ProposalRejection`] to be thrown as a typed exception.
fn assert_immediate_unclassified(error: ImmediateSweepError, message: &str) {
    let error = error.into_anyhow();
    assert_eq!(error.to_string(), message);
    assert!(error.downcast_ref::<ProposalRejection>().is_none());
}

/// Asserts that the immediate lane's `error` reports insufficient funds as a proposal failure.
fn assert_immediate_insufficient_funds(error: ImmediateSweepError) {
    assert!(
        matches!(&error, ImmediateSweepError::Proposal(cause) if cause.starts_with("InsufficientFunds")),
        "expected a proposal failure, got {error:?}"
    );
    let message = error.to_string();
    assert!(message.starts_with("Error proposing immediate send-max: InsufficientFunds"));
    assert_immediate_unclassified(error, &message);
}

/// A wallet on `network` with one spendable Orchard note, then one Orchard and one Sapling note
/// that are not yet spendable.
fn wallet_with_an_unconfirmed_orchard_note(network: LocalNetwork) -> TestWallet {
    let mut st = unscanned_wallet(network);
    let first = receive(&mut st, Received::Orchard(NOTE_VALUE));
    mine_empty_blocks(&mut st, CONFIRMATIONS);
    receive(&mut st, Received::Orchard(NOTE_VALUE));
    receive(&mut st, Received::Sapling(NOTE_VALUE));
    scan_from(&mut st, first);
    st
}

// Immediate lane: `MaxSpendable`, no NU6.3 gate.

/// `MaxSpendable` over Orchard only: the spendable Orchard note is swept to the account's own
/// internal receiver without a memo, and the unconfirmed Orchard note and the Sapling note are
/// left behind rather than failing the proposal.
#[test]
fn immediate_lane_sweeps_spendable_orchard_only_and_leaves_the_rest() {
    let mut st = wallet_with_an_unconfirmed_orchard_note(ironwood_active_network());

    let proposal = propose_immediate(&mut st).expect("MaxSpendable leaves the unconfirmed note");

    assert_eq!(spent_notes(&proposal).len(), 1);
    assert_eq!(
        spent_pools(&proposal),
        BTreeSet::from([ShieldedPool::Orchard])
    );
    assert_pays_only_without_memo(&proposal, &own_internal_receiver(&st));
}

/// The immediate lane has no NU6.3 activation gate.
#[test]
fn immediate_lane_proposes_before_nu6_3() {
    let mut st = wallet_with(PRE_NU6_3, &[Received::Orchard(NOTE_VALUE)]);

    let proposal = propose_immediate(&mut st).expect("no NU6.3 gate on the immediate lane");

    assert_eq!(
        spent_pools(&proposal),
        BTreeSet::from([ShieldedPool::Orchard])
    );
}

/// A sweep of more notes than fit in a block is refused when proposed: since
/// zcash/librustzcash#3737 `propose_send_max_transfer` checks the transaction size itself. The
/// immediate lane reports the refusal as the typed "too large" rejection.
#[test]
fn immediate_lane_refuses_a_sweep_too_large_for_a_block() {
    let mut st = wallet_with_too_many_notes_on(PRE_NU6_3);

    let error = propose_immediate(&mut st).expect_err("the sweep exceeds the block size");

    assert_immediate_too_large(error);
}

/// From NU7 a sweep over a ZIP 218 shielded action limit is refused when proposed, although it
/// fits in a block, and the immediate lane reports it as the typed "too large" rejection too.
#[test]
fn immediate_lane_refuses_a_sweep_over_a_zip_218_action_limit() {
    let mut st = wallet_with_orchard_notes_on(nu8_network(), OVER_THE_ACTION_LIMIT);

    let error = propose_immediate(&mut st).expect_err("the sweep exceeds an action limit");

    assert_immediate_too_large(error);
}

/// Nothing spendable: the immediate lane's own `Debug`-formatted text, not a classified rejection.
#[test]
fn immediate_lane_reports_insufficient_funds_as_its_own_text() {
    let mut st = wallet_with(PRE_NU6_3, &[]);

    let error = propose_immediate(&mut st).expect_err("nothing to sweep");

    assert_immediate_insufficient_funds(error);
}

// Engine lane: `Everything`, NU6.3 gate.

/// `Everything` over Orchard only: a spendable note is swept to the account's own internal
/// receiver without a memo, but an unconfirmed Orchard note fails the proposal rather than being
/// left behind; an unconfirmed Sapling note does not.
#[test]
fn engine_lane_refuses_to_leave_an_orchard_note_behind() {
    let mut st = wallet_with(ironwood_active_network(), &[Received::Orchard(NOTE_VALUE)]);
    let proposal = propose_engine(&mut st).expect("everything in Orchard is spendable");
    assert_eq!(
        spent_pools(&proposal),
        BTreeSet::from([ShieldedPool::Orchard])
    );
    assert_pays_only_without_memo(&proposal, &own_internal_receiver(&st));

    let mut st = wallet_with_an_unconfirmed_orchard_note(ironwood_active_network());
    let error = propose_engine(&mut st).expect_err("Everything refuses the unconfirmed note");
    assert_untyped(&error, "Error creating the migration proposal: ");
}

/// The engine lane refuses to propose before NU6.3 is active.
#[test]
fn engine_lane_is_gated_on_nu6_3() {
    let mut st = wallet_with(PRE_NU6_3, &[Received::Orchard(NOTE_VALUE)]);

    let error = propose_engine(&mut st).expect_err("NU6.3 is not active");

    assert_eq!(
        error.to_string(),
        "Ironwood (NU6.3) is not active yet; there is nothing to migrate to."
    );
    assert!(error.downcast_ref::<ProposalRejection>().is_none());
}

/// The engine lane refuses a sweep too large for a block when proposed as well, as the typed
/// "too large" rejection.
#[test]
fn engine_lane_refuses_a_sweep_too_large_for_a_block() {
    let mut st = wallet_with_too_many_notes_on(ironwood_active_network());

    let error = propose_engine(&mut st).expect_err("the sweep exceeds the block size");

    assert_too_large(&error);
}

/// From NU7 the engine lane refuses a sweep over a ZIP 218 shielded action limit as the typed
/// "too large" rejection.
#[test]
fn engine_lane_refuses_a_sweep_over_a_zip_218_action_limit() {
    let mut st = wallet_with_orchard_notes_on(nu8_network(), OVER_THE_ACTION_LIMIT);

    let error = propose_engine(&mut st).expect_err("the sweep exceeds an action limit");

    assert_too_large(&error);
}

/// Nothing spendable: the engine lane's own `Display`-formatted text, not a typed rejection.
#[test]
fn engine_lane_reports_insufficient_funds_as_its_own_text() {
    let mut st = wallet_with(ironwood_active_network(), &[]);

    let error = propose_engine(&mut st).expect_err("nothing to migrate");

    assert_untyped(
        &error,
        "Error creating the migration proposal: Insufficient balance",
    );
}

// Size bounds: never applied to a migration lane.

/// More Orchard notes than the largest shielded-action bound a phone applies to the user's Send
/// Max (75).
const MORE_NOTES_THAN_A_SEND_BOUND: usize = 80;

/// A wallet holding more Orchard notes than a phone's bound lets the user's Send Max spend still
/// migrates them all, in either lane: a transaction size bound is applied to the user's sends
/// only, never to a migration. The user's Send Max of the same wallet under that bound is
/// refused, so the wallet is one the bound would act on.
#[test]
fn both_lanes_still_propose_more_notes_than_a_send_bound_allows() {
    let bound = crate::size_bound::TransactionSizeBound::CONSENSUS.with_max_shielded_actions(75);
    let mut st =
        wallet_with_orchard_notes_on(ironwood_active_network(), MORE_NOTES_THAN_A_SEND_BOUND);

    let recipient = crate::send_max::tests::external_recipient(&st);
    let error = crate::send_max::tests::propose_max(
        &mut st,
        crate::send_max::SendMaxRequest::spendable_to(recipient, None).within(bound),
    )
    .expect_err("the bounded Send Max is refused");
    assert!(matches!(error, ProposalRejection::ExceedsSizeBound { .. }));

    let immediate = propose_immediate(&mut st).expect("the immediate lane proposes");
    assert_eq!(spent_notes(&immediate).len(), MORE_NOTES_THAN_A_SEND_BOUND);
    let engine = propose_engine(&mut st).expect("the engine lane proposes");
    assert_eq!(spent_notes(&engine).len(), MORE_NOTES_THAN_A_SEND_BOUND);
}

// Immediate Sapling lane: `MaxSpendable` over Sapling only, NU6.3 gate, ZIP 273 relay size.

/// The immediate Sapling lane's proposal for the test wallet's account.
fn propose_immediate_sapling(st: &mut TestWallet) -> Result<TestProposal, ImmediateSweepError> {
    let account = st.test_account().unwrap().id();
    let network = *st.network();
    super::propose_immediate_sapling_send_max(&network, st.wallet_mut(), account)
}

/// Asserts that the proposal's only payment is an Ironwood output.
fn assert_pays_into_ironwood(proposal: &TestProposal) {
    assert_eq!(
        proposal.steps().head.payment_pools().get(&0),
        Some(&PoolType::IRONWOOD)
    );
}

/// A wallet on `network` holding `count` spendable Sapling notes, each worth
/// [`small_note_value`]: more than the marginal fee it costs to spend.
fn wallet_with_sapling_notes_on(network: LocalNetwork, count: usize) -> TestWallet {
    const NOTES_PER_BLOCK: usize = 50;
    let mut st = unscanned_wallet(network);
    let fvk = st
        .test_account()
        .unwrap()
        .usk()
        .sapling()
        .unwrap()
        .to_diversifiable_full_viewing_key();
    let output = FakeCompactOutput::new(
        fvk,
        AddressType::DefaultExternal,
        Zatoshis::const_from_u64(small_note_value()),
    );
    let first = (0..count)
        .step_by(NOTES_PER_BLOCK)
        .map(|received| {
            let block = vec![output.clone(); NOTES_PER_BLOCK.min(count - received)];
            st.generate_next_block_multi(&block).0
        })
        .min()
        .expect("at least one note");
    mine_empty_blocks(&mut st, CONFIRMATIONS);
    scan_from(&mut st, first);
    st
}

/// More Sapling notes than one transaction can spend within the ZIP 273 default relay size of
/// 320,000 bytes (a Sapling spend is 352 bytes), but far fewer than a block could hold.
const SAPLING_OVER_THE_RELAY_SIZE: usize = 1_000;

/// More Sapling notes than the ZIP 218 Sapling limit of 300 spends and outputs allows, few enough
/// that their transaction stays within the ZIP 273 relay size.
const SAPLING_OVER_THE_IO_LIMIT: usize = 310;

/// A wallet on `network` with one spendable Sapling note, then one Sapling note that is not yet
/// spendable.
fn wallet_with_an_unconfirmed_sapling_note(network: LocalNetwork) -> TestWallet {
    let mut st = unscanned_wallet(network);
    let first = receive(&mut st, Received::Sapling(NOTE_VALUE));
    mine_empty_blocks(&mut st, CONFIRMATIONS);
    receive(&mut st, Received::Sapling(NOTE_VALUE));
    scan_from(&mut st, first);
    st
}

/// Locks the inputs of an ordinary payment of half a note to an outside Sapling address, as an
/// in-flight foreground send would, returning the notes it locked.
fn lock_a_payment(st: &mut TestWallet) -> BTreeSet<zcash_client_sqlite::ReceivedNoteId> {
    let account = st.test_account().unwrap().id();
    let network = *st.network();
    let recipient = sapling_recipient(st);
    let (change_strategy, input_selector) =
        crate::zip317_helper(None, crate::change_split_policy(None));
    let request = TransactionRequest::new(vec![
        Payment::new(
            recipient,
            Some(Zatoshis::const_from_u64(NOTE_VALUE / 2)),
            None,
            None,
            None,
            vec![],
        )
        .unwrap(),
    ])
    .unwrap();
    let in_flight = propose_transfer::<_, _, _, _, Infallible>(
        st.wallet_mut(),
        &network,
        account,
        &input_selector,
        &change_strategy,
        request,
        ConfirmationsPolicy::default(),
        &SpendPolicy::default(),
        MaxTransactionSize::BLOCK,
        Some(LockRequest::new(LockOwner::new([1; 32]), 100)),
        None,
    )
    .unwrap_or_else(|e| panic!("proposes the in-flight payment: {e}"));
    spent_notes(&in_flight)
}

/// With Sapling and Orchard funds, the Sapling lane sweeps every spendable Sapling note, and only
/// those, into an Ironwood output at the account's own internal receiver without a memo. The
/// Orchard lane on the same wallet still sweeps Orchard only.
#[test]
fn immediate_sapling_lane_sweeps_sapling_only_into_ironwood() {
    let mut st = wallet_with(
        ironwood_active_network(),
        &[
            Received::Sapling(NOTE_VALUE),
            Received::Orchard(NOTE_VALUE),
            Received::Sapling(NOTE_VALUE),
        ],
    );

    let sapling = propose_immediate_sapling(&mut st).expect("the Sapling lane proposes");
    assert_eq!(spent_notes(&sapling).len(), 2);
    assert_eq!(
        spent_pools(&sapling),
        BTreeSet::from([ShieldedPool::Sapling])
    );
    assert_pays_only_without_memo(&sapling, &own_internal_receiver(&st));
    assert_pays_into_ironwood(&sapling);

    let orchard = propose_immediate(&mut st).expect("the Orchard lane proposes");
    assert_eq!(spent_notes(&orchard).len(), 1);
    assert_eq!(
        spent_pools(&orchard),
        BTreeSet::from([ShieldedPool::Orchard])
    );
}

/// `MaxSpendable`: an unconfirmed Sapling note is left behind rather than failing the proposal.
#[test]
fn immediate_sapling_lane_leaves_an_unconfirmed_note_behind() {
    let mut st = wallet_with_an_unconfirmed_sapling_note(ironwood_active_network());

    let proposal =
        propose_immediate_sapling(&mut st).expect("MaxSpendable leaves the unconfirmed note");

    assert_eq!(spent_notes(&proposal).len(), 1);
    assert_eq!(
        spent_pools(&proposal),
        BTreeSet::from([ShieldedPool::Sapling])
    );
}

/// A Sapling note locked by another in-flight proposal is never selected.
#[test]
fn immediate_sapling_lane_excludes_locked_notes() {
    let mut st = wallet_with(
        ironwood_active_network(),
        &[Received::Sapling(NOTE_VALUE), Received::Sapling(NOTE_VALUE)],
    );
    let locked = lock_a_payment(&mut st);
    assert_eq!(locked.len(), 1);

    let proposal = propose_immediate_sapling(&mut st).expect("the unlocked note is swept");

    let swept = spent_notes(&proposal);
    assert_eq!(swept.len(), 1);
    assert!(swept.is_disjoint(&locked), "a locked note was selected");
}

/// No spendable Sapling note, although Orchard funds and an unconfirmed Sapling note exist: the
/// lane's own `Debug`-formatted text, not a classified rejection.
#[test]
fn immediate_sapling_lane_reports_no_spendable_sapling_as_its_own_text() {
    let mut st = wallet_with_an_unconfirmed_orchard_note(ironwood_active_network());

    let error = propose_immediate_sapling(&mut st).expect_err("nothing spendable in Sapling");

    assert_immediate_insufficient_funds(error);
}

/// Unlike the Orchard lane, the Sapling lane refuses to propose before NU6.3 is active: the
/// payment would be built as an Orchard output.
#[test]
fn immediate_sapling_lane_is_gated_on_nu6_3() {
    let mut st = wallet_with(PRE_NU6_3, &[Received::Sapling(NOTE_VALUE)]);

    let error = propose_immediate_sapling(&mut st).expect_err("NU6.3 is not active");

    assert!(matches!(error, ImmediateSweepError::IronwoodNotActive));
    assert_immediate_unclassified(
        error,
        "Ironwood (NU6.3) is not active yet; there is nothing to migrate to.",
    );
}

/// A view-only account has no authority to spend its Sapling funds.
#[test]
fn immediate_sapling_lane_refuses_a_view_only_account() {
    let network = ironwood_active_network();
    let mut st = wallet_with(network, &[Received::Sapling(NOTE_VALUE)]);
    let ufvk = zcash_keys::keys::UnifiedSpendingKey::from_seed(
        &network,
        &[7u8; 32],
        zip32::AccountId::ZERO,
    )
    .unwrap()
    .to_unified_full_viewing_key();
    let birthday = st.test_account().unwrap().birthday().clone();
    let imported = st
        .wallet_mut()
        .import_account_ufvk("imported", &ufvk, &birthday, AccountPurpose::ViewOnly, None)
        .unwrap()
        .id();

    let error = super::propose_immediate_sapling_send_max(&network, st.wallet_mut(), imported)
        .expect_err("a view-only account cannot spend");

    assert!(matches!(error, ImmediateSweepError::ViewOnlyAccount));
    assert_immediate_unclassified(
        error,
        "account is view-only, so it has no authority to spend its Sapling funds",
    );
}

/// A spending account on the test wallet whose viewing key holds only the item `item` picks.
fn import_single_item_account(
    st: &mut TestWallet,
    item: impl FnOnce(&UnifiedFullViewingKey) -> unified::Fvk,
) -> AccountUuid {
    let network = *st.network();
    let ufvk = UnifiedSpendingKey::from_seed(&network, &[7u8; 32], zip32::AccountId::ZERO)
        .unwrap()
        .to_unified_full_viewing_key();
    let encoded = unified::Ufvk::try_from_items(
        unified::Revision::R0,
        vec![unified::Uitem::Data(item(&ufvk))],
    )
    .unwrap()
    .encode(&network.network_type());
    let single = UnifiedFullViewingKey::decode(&network, &encoded).unwrap();
    let birthday = st.test_account().unwrap().birthday().clone();
    st.wallet_mut()
        .import_account_ufvk(
            "single item",
            &single,
            &birthday,
            AccountPurpose::Spending { derivation: None },
            None,
        )
        .unwrap()
        .id()
}

/// An account without a Sapling viewing key has no Sapling funds to sweep.
#[test]
fn immediate_sapling_lane_refuses_an_account_without_a_sapling_key() {
    let network = ironwood_active_network();
    let mut st = wallet_with(network, &[Received::Sapling(NOTE_VALUE)]);
    let account = import_single_item_account(&mut st, |ufvk| {
        unified::Fvk::Orchard(ufvk.orchard().unwrap().to_bytes())
    });

    let error = super::propose_immediate_sapling_send_max(&network, st.wallet_mut(), account)
        .expect_err("no Sapling viewing key");

    assert!(matches!(error, ImmediateSweepError::NoSaplingViewingKey));
    assert_immediate_unclassified(error, "account has no Sapling full viewing key");
}

/// An account without an Orchard viewing key has no Ironwood destination.
#[test]
fn immediate_sapling_lane_refuses_an_account_without_an_orchard_key() {
    let network = ironwood_active_network();
    let mut st = wallet_with(network, &[Received::Sapling(NOTE_VALUE)]);
    let account = import_single_item_account(&mut st, |ufvk| {
        unified::Fvk::Sapling(ufvk.sapling().unwrap().to_bytes())
    });

    let error = super::propose_immediate_sapling_send_max(&network, st.wallet_mut(), account)
        .expect_err("no Orchard viewing key");

    assert!(matches!(error, ImmediateSweepError::NoOrchardViewingKey));
    assert_immediate_unclassified(error, "account has no Orchard full viewing key");
}

/// An account the wallet does not have.
#[test]
fn immediate_sapling_lane_refuses_an_unknown_account() {
    let network = ironwood_active_network();
    let mut st = wallet_with(network, &[Received::Sapling(NOTE_VALUE)]);
    let unknown = AccountUuid::from_uuid(uuid::Uuid::from_bytes([9; 16]));

    let error = super::propose_immediate_sapling_send_max(&network, st.wallet_mut(), unknown)
        .expect_err("no such account");

    assert!(matches!(error, ImmediateSweepError::UnknownAccount));
    assert_immediate_unclassified(error, "unknown account");
}

/// Without a chain tip NU6.3 activation cannot be checked, so the Sapling lane refuses.
#[test]
fn immediate_sapling_lane_refuses_a_wallet_without_a_chain_tip() {
    let mut st = unscanned_wallet(ironwood_active_network());

    let error = propose_immediate_sapling(&mut st).expect_err("no chain tip");

    assert!(matches!(error, ImmediateSweepError::NoChainTip));
    assert_immediate_unclassified(error, "wallet has no chain tip yet");
}

/// A Sapling sweep over the ZIP 273 relay size is refused whole, as the typed "too large"
/// rejection, although it would fit in a block: no partial sweep is proposed in its place.
#[test]
fn immediate_sapling_lane_refuses_a_sweep_over_the_zip_273_relay_size() {
    let mut st =
        wallet_with_sapling_notes_on(ironwood_active_network(), SAPLING_OVER_THE_RELAY_SIZE);

    let error = propose_immediate_sapling(&mut st).expect_err("the sweep exceeds the relay size");

    assert_immediate_too_large(error);
}

/// From NU7 a Sapling sweep over the ZIP 218 Sapling limit is refused whole, as the typed "too
/// large" rejection, although it is within the relay size.
#[test]
fn immediate_sapling_lane_refuses_a_sweep_over_a_zip_218_action_limit() {
    let mut st = wallet_with_sapling_notes_on(nu8_network(), SAPLING_OVER_THE_IO_LIMIT);

    let error = propose_immediate_sapling(&mut st).expect_err("the sweep exceeds an action limit");

    assert_immediate_too_large(error);
}
