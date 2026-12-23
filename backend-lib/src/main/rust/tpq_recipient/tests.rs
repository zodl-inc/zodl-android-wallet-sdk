//! Tests for [`super::recipient_route`], and of the payment the wallet builds to an address it
//! routes through a post-quantum output.
//!
//! The detector tests encode addresses for the public test network. The payment tests use
//! `zcash_client_backend`'s synthetic test wallets on the NU8 test network of `send_max::tests`,
//! propose through [`crate::propose_transfer_inner`] (the body of the JNI `proposeTransfer`), and
//! build the proposal after a round trip through the protobuf encoding the JNI hands Kotlin, as
//! the JNI `createProposedTransactions` does.

use std::convert::Infallible;

use prost::Message as _;
use transparent::address::TransparentAddress;
use zcash_address::{
    ZcashAddress,
    unified::{self, Encoding as _},
};
use zcash_client_backend::{
    data_api::{
        Account as _, WalletRead as _,
        wallet::{SpendingKeys, create_proposed_transactions},
    },
    proto::proposal::Proposal,
    wallet::OvkPolicy,
};
use zcash_keys::address::{Address, UnifiedAddress};
use zcash_primitives::transaction::{TxVersion, fees::transparent::PQ_OUTPUT_DUST_THRESHOLD};
use zcash_protocol::{
    consensus::{MAIN_NETWORK, NetworkType, TEST_NETWORK},
    memo::MemoBytes,
    value::Zatoshis,
};

use super::*;
use crate::{
    proposal_error::ProposalRejection,
    propose_transfer_inner,
    proving::NoSaplingProver,
    send_max::tests::{
        NOTE_VALUE, OUTSIDE_TRANSPARENT, Received, TestWallet, nu8_network, outside_orchard,
        outside_orchard_key, outside_sapling, outside_tpq_receiver, post_quantum_only,
        post_quantum_only_recipient, transparent_only_r2, wallet_with,
    },
    size_bound::TransactionSizeBound,
    system_rng,
};

/// The Orchard full viewing key of the account of [`outside_orchard`].
fn outside_orchard_fvk() -> orchard::keys::FullViewingKey {
    orchard::keys::FullViewingKey::from(&outside_orchard_key())
}

/// A unified address for `network` with an Orchard receiver beside [`outside_tpq_receiver`], the
/// only receiver ZIP 273 lets a producer place beside it.
fn orchard_and_post_quantum<P: Parameters>(network: &P) -> String {
    UnifiedAddress::from_pq_p2sh_receiver(
        Some(outside_orchard()),
        outside_tpq_receiver(),
        None,
        None,
    )
    .encode(network)
}

/// A unified address for the test network from the given receivers.
fn unified_from(
    orchard: Option<orchard::Address>,
    sapling: Option<sapling::PaymentAddress>,
    transparent: Option<TransparentAddress>,
) -> String {
    UnifiedAddress::from_receivers(orchard, sapling, transparent, None, None)
        .expect("at least one receiver")
        .encode(&TEST_NETWORK)
}

#[test]
fn a_post_quantum_only_address_is_paid_through_a_post_quantum_output() {
    let address = post_quantum_only(NetworkType::Test);
    assert!(
        address.starts_with("tutest1"),
        "a transparent-including revision 2 address: {address}"
    );

    assert_eq!(
        recipient_route(&TEST_NETWORK, &address),
        RecipientRoute::PostQuantum
    );
}

/// The wallet pays the Orchard receiver (an Ironwood output once Ironwood is active) of an
/// address that has one, so the post-quantum receiver beside it is never paid.
#[test]
fn an_orchard_receiver_beside_the_post_quantum_one_is_paid_instead() {
    let address = orchard_and_post_quantum(&TEST_NETWORK);
    assert!(
        matches!(
            Address::decode(&TEST_NETWORK, &address),
            Some(Address::Unified(ua)) if ua.has_pq_p2sh() && ua.has_orchard()
        ),
        "precondition: the address decodes with both receivers"
    );

    assert_eq!(
        recipient_route(&TEST_NETWORK, &address),
        RecipientRoute::Other
    );
}

#[test]
fn addresses_without_a_post_quantum_receiver_are_paid_otherwise() {
    let transparent = TransparentAddress::PublicKeyHash(OUTSIDE_TRANSPARENT);
    let addresses = [
        (
            "ordinary unified address",
            unified_from(Some(outside_orchard()), Some(outside_sapling()), None),
        ),
        (
            "unified address with every legacy receiver",
            unified_from(
                Some(outside_orchard()),
                Some(outside_sapling()),
                Some(transparent),
            ),
        ),
        (
            "transparent-only unified address",
            unified_from(None, None, Some(transparent)),
        ),
        (
            "Sapling address",
            Address::Sapling(Box::new(outside_sapling())).encode(&TEST_NETWORK),
        ),
        (
            "transparent address",
            Address::Transparent(transparent).encode(&TEST_NETWORK),
        ),
        (
            "TEX address",
            Address::Tex(OUTSIDE_TRANSPARENT).encode(&TEST_NETWORK),
        ),
    ];

    for (kind, address) in addresses {
        assert!(
            Address::decode(&TEST_NETWORK, &address).is_some(),
            "precondition: the {kind} decodes"
        );
        assert_eq!(
            recipient_route(&TEST_NETWORK, &address),
            RecipientRoute::Other,
            "{kind}"
        );
    }
}

/// ZIP 273 lets no unified address carry a P2PKH or P2SH receiver beside a post-quantum one, so
/// the wallet never has to choose between them: `zcash_address` refuses to build such an address
/// (a revision 0 address may not carry a post-quantum receiver at all), its decoder refuses the
/// same items, and `zcash_keys`' `UnifiedAddress` holds a single transparent receiver, legacy or
/// post-quantum. A post-quantum
/// receiver therefore always stands alone or beside an Orchard receiver, both of which
/// [`recipient_route`] routes as its other tests show.
#[test]
fn a_post_quantum_receiver_beside_a_legacy_transparent_receiver_is_not_an_address() {
    for (legacy, legacy_typecode) in [
        (
            unified::Receiver::P2pkh(OUTSIDE_TRANSPARENT),
            unified::DataTypecode::P2pkh,
        ),
        (
            unified::Receiver::P2sh(OUTSIDE_TRANSPARENT),
            unified::DataTypecode::P2sh,
        ),
    ] {
        let items = vec![
            unified::Uitem::Data(legacy),
            unified::Uitem::Data(unified::Receiver::PqP2sh(outside_tpq_receiver())),
        ];
        let refused = unified::Address::try_from_items(unified::Revision::R2, items.clone());
        assert!(
            matches!(
                refused,
                Err(unified::ParseError::NotPermittedBesidePqP2sh(typecode))
                    if typecode == legacy_typecode
            ),
            "{legacy_typecode:?} beside a post-quantum receiver: {refused:?}"
        );
        assert!(
            unified::Address::try_from_items(unified::Revision::R0, items).is_err(),
            "{legacy_typecode:?} beside a post-quantum receiver at revision 0"
        );
    }

    let tpq_only = Address::decode(&TEST_NETWORK, &post_quantum_only(NetworkType::Test));
    assert!(
        matches!(
            tpq_only,
            Some(Address::Unified(ref ua))
                if ua.has_pq_p2sh() && ua.transparent().is_some_and(|t| t.legacy().is_none())
        ),
        "the post-quantum receiver fills the address's only transparent slot: {tpq_only:?}"
    );
}

/// A revision 2 unified address with only a transparent receiver shares the `tutest1` prefix of
/// a post-quantum-only one, but has no post-quantum receiver to pay.
#[test]
fn a_transparent_only_revision_2_address_is_paid_otherwise() {
    let address = transparent_only_r2(NetworkType::Test);
    assert!(
        address.starts_with("tutest1"),
        "a transparent-including revision 2 address: {address}"
    );

    assert_eq!(
        recipient_route(&TEST_NETWORK, &address),
        RecipientRoute::Other
    );
}

#[test]
fn text_that_is_not_an_address_is_paid_otherwise() {
    let truncated = post_quantum_only(NetworkType::Test);
    let truncated = &truncated[..truncated.len() - 1];

    for text in ["", "not an address", truncated] {
        assert_eq!(
            recipient_route(&TEST_NETWORK, text),
            RecipientRoute::Other,
            "{text:?}"
        );
    }
}

#[test]
fn a_post_quantum_only_address_for_another_network_is_paid_otherwise() {
    assert_eq!(
        recipient_route(&MAIN_NETWORK, &post_quantum_only(NetworkType::Test)),
        RecipientRoute::Other
    );
    assert_eq!(
        recipient_route(&TEST_NETWORK, &post_quantum_only(NetworkType::Main)),
        RecipientRoute::Other
    );
}

/// Proposes a transfer of `amount` to `recipient` with `memo` from the test account, exactly as
/// the JNI `proposeTransfer` does.
fn propose(
    st: &mut TestWallet,
    recipient: ZcashAddress,
    amount: Zatoshis,
    memo: Option<MemoBytes>,
) -> anyhow::Result<Proposal> {
    let account = st.test_account().unwrap().id();
    let network = *st.network();
    propose_transfer_inner(
        st.wallet_mut(),
        &network,
        account,
        recipient,
        amount,
        memo,
        &TransactionSizeBound::CONSENSUS,
    )
}

/// Builds the transactions of `proposal` with the test account's spending key after a round trip
/// through the protobuf encoding, and returns the one it builds.
fn build(st: &mut TestWallet, proposal: &Proposal) -> zcash_primitives::transaction::Transaction {
    let network = *st.network();
    let proposal = Proposal::decode(proposal.encode_to_vec().as_slice())
        .expect("the proposal decodes")
        .try_into_standard_proposal(&network, st.wallet().db())
        .expect("the proposal is one the wallet can build");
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
    .unwrap_or_else(|e| panic!("the payment builds: {e}"));
    assert_eq!(txids.len(), 1, "one transaction");
    st.wallet()
        .get_transaction(*txids.first())
        .unwrap()
        .expect("the wallet stored the transaction it built")
}

/// Pays half of a [`NOTE_VALUE`] note received as `note` to a post-quantum only address, and
/// checks that the built transaction is version 7 and pays that amount through exactly one
/// post-quantum output to the address's receiver, with no legacy transparent output.
fn assert_builds_a_version_7_post_quantum_payment(note: fn(u64) -> Received) {
    let mut st = wallet_with(nu8_network(), &[note(NOTE_VALUE)]);
    let recipient = post_quantum_only_recipient(&st);
    assert_eq!(
        recipient_route(st.network(), &recipient.encode()),
        RecipientRoute::PostQuantum,
        "precondition: the detector routes the recipient through a post-quantum output"
    );
    let amount = Zatoshis::const_from_u64(NOTE_VALUE / 2);

    let proposal = propose(&mut st, recipient, amount, None)
        .unwrap_or_else(|e| panic!("the payment proposes: {e:#}"));
    let tx = build(&mut st, &proposal);

    assert_eq!(tx.version(), TxVersion::V7);
    let bundle = tx
        .transparent_bundle()
        .expect("a post-quantum output is in the transparent bundle");
    assert!(bundle.vout().is_empty(), "no legacy transparent output");
    let outputs = bundle.pq_outputs();
    assert_eq!(outputs.len(), 1, "exactly one post-quantum output");
    assert_eq!(
        outputs[0].commitment().as_bytes(),
        outside_tpq_receiver().commitment(),
        "the output pays the recipient's receiver"
    );
    assert_eq!(outputs[0].value(), amount);
}

#[test]
fn a_payment_from_an_orchard_note_to_a_post_quantum_only_address_builds_a_version_7_transaction() {
    assert_builds_a_version_7_post_quantum_payment(Received::Orchard);
}

#[test]
fn a_payment_from_an_ironwood_note_to_a_post_quantum_only_address_builds_a_version_7_transaction() {
    assert_builds_a_version_7_post_quantum_payment(Received::Ironwood);
}

/// The wallet's real payment path pays the Orchard receiver of an address that also carries a
/// post-quantum receiver, through an Orchard or Ironwood output, and builds no post-quantum
/// output, as [`recipient_route`] reports it.
#[test]
fn a_payment_to_an_orchard_and_post_quantum_address_builds_no_post_quantum_output() {
    let mut st = wallet_with(nu8_network(), &[Received::Orchard(NOTE_VALUE)]);
    let recipient = orchard_and_post_quantum(st.network());
    assert_eq!(
        recipient_route(st.network(), &recipient),
        RecipientRoute::Other,
        "precondition: the detector does not route the recipient through a post-quantum output"
    );
    let amount = Zatoshis::const_from_u64(NOTE_VALUE / 2);

    let proposal = propose(&mut st, recipient.parse().unwrap(), amount, None)
        .unwrap_or_else(|e| panic!("the payment proposes: {e:#}"));
    let tx = build(&mut st, &proposal);

    if let Some(bundle) = tx.transparent_bundle() {
        assert!(bundle.pq_outputs().is_empty(), "no post-quantum output");
        assert!(bundle.vout().is_empty(), "no legacy transparent output");
    }
    let recipient_ivk = outside_orchard_fvk().to_ivk(orchard::keys::Scope::External);
    let received = [tx.orchard_bundle(), tx.ironwood_bundle()]
        .into_iter()
        .flatten()
        .flat_map(|bundle| bundle.decrypt_outputs_with_keys(std::slice::from_ref(&recipient_ivk)))
        .collect::<Vec<_>>();
    assert_eq!(
        received.len(),
        1,
        "exactly one Orchard or Ironwood output to the recipient"
    );
    let (_, _, note, address, _) = &received[0];
    assert_eq!(
        *address,
        outside_orchard(),
        "the output pays the recipient's Orchard receiver"
    );
    assert_eq!(note.value().inner(), amount.into_u64());
}

/// The smallest amount a post-quantum output may carry is proposed and built.
#[test]
fn a_payment_of_the_post_quantum_dust_threshold_builds() {
    let mut st = wallet_with(nu8_network(), &[Received::Orchard(NOTE_VALUE)]);
    let recipient = post_quantum_only_recipient(&st);

    let proposal = propose(&mut st, recipient, PQ_OUTPUT_DUST_THRESHOLD, None)
        .unwrap_or_else(|e| panic!("the payment proposes: {e:#}"));
    let tx = build(&mut st, &proposal);

    let outputs = tx.transparent_bundle().unwrap().pq_outputs();
    assert_eq!(outputs.len(), 1);
    assert_eq!(outputs[0].value(), PQ_OUTPUT_DUST_THRESHOLD);
}

/// The rejection `propose` reports for a payment of `amount` with `memo` to a post-quantum only
/// address.
fn rejection(amount: Zatoshis, memo: Option<MemoBytes>) -> ProposalRejection {
    let mut st = wallet_with(nu8_network(), &[Received::Orchard(NOTE_VALUE)]);
    let recipient = post_quantum_only_recipient(&st);
    propose(&mut st, recipient, amount, memo)
        .expect_err("the payment is refused before anything is built")
        .downcast::<ProposalRejection>()
        .unwrap_or_else(|error| panic!("a classified rejection, not {error:#}"))
}

#[test]
fn a_memo_to_a_post_quantum_only_address_is_refused() {
    let memo = MemoBytes::from_bytes(b"hello").expect("a short memo");

    assert_eq!(
        rejection(Zatoshis::const_from_u64(NOTE_VALUE / 2), Some(memo)),
        ProposalRejection::TransparentMemo
    );
}

#[test]
fn a_zero_payment_to_a_post_quantum_only_address_is_an_invalid_amount() {
    assert_eq!(
        rejection(Zatoshis::ZERO, None),
        ProposalRejection::InvalidAmount
    );
}
