//! Tests for [`super::classify`] and its companions, of constructed `zcash_client_backend`
//! errors. The same classification against a synthetic wallet, for both a send-max and the
//! ordinary transfer that re-proposes it, is tested in `send_max::tests`.

use std::convert::Infallible;

use transparent::address::TransparentAddress;
use zcash_address::ZcashAddress;
use zcash_client_backend::{
    data_api::{error::Error as DataApiError, wallet::input_selection::GreedyInputSelectorError},
    fees::ChangeError,
    proposal::ProposalError,
    zip321::{Payment, PaymentError, TransactionRequest, Zip321Error},
};
use zcash_keys::address::Address;
use zcash_protocol::{consensus::MAIN_NETWORK, memo::MemoBytes, value::Zatoshis};

use super::*;
use crate::send_max::tests::{Received, external_recipient, funded_wallet};

// With the `orchard`
// feature enabled every unified address has a payable receiver, so an unsupported recipient
// cannot be produced from a synthetic wallet.

/// A `zcash_client_backend` proposal failure with display-only type parameters.
type BackendError =
    DataApiError<String, Infallible, GreedyInputSelectorError, String, String, String>;

#[test]
fn an_oversized_transaction_is_classified_as_too_large() {
    let too_large = || ProposalError::TransactionTooLarge {
        estimated_size: 2_000_001,
        limit: 2_000_000,
        sapling_input_count: 0,
        orchard_input_count: 3_000,
        ironwood_input_count: 0,
    };
    let error: BackendError = DataApiError::Proposal(too_large());

    assert_eq!(classify(error), ProposalRejection::TransactionTooLarge);
    assert_eq!(
        classify_proposal_error(too_large()),
        ProposalRejection::TransactionTooLarge
    );
}

/// From NU7 upstream refuses a transaction over a ZIP 218 shielded action limit; no block could
/// hold it, so the SDK reports it as the typed "too large" rejection.
#[test]
fn a_transaction_over_a_zip_218_action_limit_is_classified_as_too_large() {
    let over_limit = || {
        let exceeded = zcash_protocol::zip218::ShieldedCounts::new(0, 0, 331, 0, 0)
            .check_transaction_limits()
            .expect_err("331 Orchard actions exceed the ZIP 218 limit");
        ProposalError::ShieldedActionLimitExceeded(exceeded)
    };
    let error: BackendError = DataApiError::Proposal(over_limit());

    assert_eq!(classify(error), ProposalRejection::TransactionTooLarge);
    assert_eq!(
        classify_proposal_error(over_limit()),
        ProposalRejection::TransactionTooLarge
    );
}

/// The migration sweeps type only a failure no block could hold: over the block's size or over a
/// ZIP 218 shielded action limit. Every other failure, insufficient funds included, is left to
/// the lane's own text.
#[test]
fn only_a_transaction_no_block_could_hold_is_a_too_large_rejection() {
    let too_large: BackendError = DataApiError::Proposal(ProposalError::TransactionTooLarge {
        estimated_size: 2_000_001,
        limit: 2_000_000,
        sapling_input_count: 0,
        orchard_input_count: 3_000,
        ironwood_input_count: 0,
    });
    assert_eq!(
        too_large_rejection(&too_large),
        Some(ProposalRejection::TransactionTooLarge)
    );

    let exceeded = zcash_protocol::zip218::ShieldedCounts::new(0, 0, 331, 0, 0)
        .check_transaction_limits()
        .expect_err("331 Orchard actions exceed the ZIP 218 limit");
    let over_limit: BackendError =
        DataApiError::Proposal(ProposalError::ShieldedActionLimitExceeded(exceeded));
    assert_eq!(
        too_large_rejection(&over_limit),
        Some(ProposalRejection::TransactionTooLarge)
    );

    let insufficient: BackendError = DataApiError::InsufficientFunds {
        available: Zatoshis::ZERO,
        required: Zatoshis::const_from_u64(10_000),
    };
    assert_eq!(too_large_rejection(&insufficient), None);
    let sync_required: BackendError = DataApiError::ScanRequired;
    assert_eq!(too_large_rejection(&sync_required), None);
}

#[test]
fn an_unpayable_recipient_is_classified_as_unsupported() {
    let st = funded_wallet(Received::Orchard);
    let Address::Unified(ua) =
        Address::try_from_zcash_address(st.network(), external_recipient(&st))
            .expect("decodes the test address")
    else {
        unreachable!("the test recipient is a unified address");
    };

    let errors: [BackendError; 3] = [
        DataApiError::NoteSelection(GreedyInputSelectorError::UnsupportedAddress(ua.clone())),
        DataApiError::NoteSelection(GreedyInputSelectorError::UnsupportedTexAddress),
        DataApiError::NoSupportedReceivers(ua),
    ];

    for error in errors {
        assert_eq!(classify(error), ProposalRejection::UnsupportedAddress);
    }
}

/// A post-quantum receiver that needs a version 7 transaction is a recipient this wallet cannot
/// pay with the proposal it was asked for; the version is not reported.
#[test]
fn a_post_quantum_receiver_requiring_v7_is_classified_as_unsupported() {
    let error: BackendError = DataApiError::Proposal(ProposalError::PqReceiverRequiresV7(
        zcash_primitives::transaction::TxVersion::V6,
    ));

    let classified = classify(error);

    assert_eq!(classified, ProposalRejection::UnsupportedAddress);
    assert!(!classified.to_string().contains("V6"), "{classified}");
}

/// A post-quantum payment below the dust threshold is an invalid amount, and neither the amount
/// nor the payment's index reaches the message.
#[test]
fn a_post_quantum_payment_below_the_dust_threshold_is_an_invalid_amount() {
    let below = || ProposalError::PqPaymentBelowDustThreshold {
        payment_index: 3,
        value: Zatoshis::const_from_u64(56),
    };
    let error: BackendError = DataApiError::Proposal(below());

    let classified = classify(error);

    assert_eq!(classified, ProposalRejection::InvalidAmount);
    assert_eq!(
        classify_proposal_error(below()),
        ProposalRejection::InvalidAmount
    );
    let rendered = classified.to_string();
    assert!(!rendered.contains("56"), "{rendered}");
    assert!(!rendered.contains('3'), "{rendered}");
}

#[test]
fn every_form_of_a_transparent_memo_is_classified_alike() {
    let errors: [BackendError; 2] = [
        DataApiError::Payment(PaymentError::TransparentMemo),
        DataApiError::Proposal(ProposalError::Zip321(Zip321Error::TransparentMemo(0))),
    ];

    for error in errors {
        assert_eq!(classify(error), ProposalRejection::TransparentMemo);
    }
}

#[test]
fn every_form_of_insufficient_funds_is_classified_alike() {
    let available = Zatoshis::const_from_u64(1);
    let required = Zatoshis::const_from_u64(2);
    let errors: [BackendError; 2] = [
        DataApiError::InsufficientFunds {
            available,
            required,
        },
        DataApiError::Change(ChangeError::InsufficientFunds {
            available,
            required,
        }),
    ];

    for error in errors {
        assert_eq!(
            classify(error),
            ProposalRejection::InsufficientFunds {
                available,
                required
            }
        );
    }
}

#[test]
fn any_other_failure_keeps_the_backend_description() {
    let error: BackendError = DataApiError::DataSource("the database is locked".to_owned());

    let classified = classify(error);

    assert!(matches!(classified, ProposalRejection::Other(_)));
    assert!(
        classified
            .to_string()
            .starts_with("Error creating transaction proposal: "),
        "{classified}"
    );
    assert!(classified.to_string().contains("the database is locked"));
}

/// The categories are the JNI contract with the Kotlin `ProposalRejectedException` constants.
#[test]
fn rejections_cross_the_jni_boundary_as_their_fixed_categories() {
    let available = Zatoshis::ZERO;
    let cases = [
        (
            ProposalRejection::TransactionTooLarge,
            Some("transaction_too_large"),
        ),
        (ProposalRejection::TransparentMemo, Some("transparent_memo")),
        (
            ProposalRejection::UnsupportedAddress,
            Some("unsupported_address"),
        ),
        (ProposalRejection::SyncRequired, Some("sync_required")),
        (ProposalRejection::InvalidAmount, Some("invalid_amount")),
        (
            ProposalRejection::InsufficientFunds {
                available,
                required: available,
            },
            None,
        ),
        (ProposalRejection::Other("anything".to_owned()), None),
        // Thrown as its own class, carrying the exceeded limit (see `size_bound`).
        (
            ProposalRejection::ExceedsSizeBound {
                step_index: 0,
                violation: crate::size_bound::SizeBoundViolation::ShieldedActions {
                    count: 2,
                    limit: 1,
                },
            },
            None,
        ),
    ];

    for (error, reason) in cases {
        assert_eq!(error.rejection_reason(), reason, "{error:?}");
    }
}

/// A transparent P2PKH address that belongs to nobody.
fn transparent_recipient() -> ZcashAddress {
    Address::Transparent(TransparentAddress::PublicKeyHash([7; 20])).to_zcash_address(&MAIN_NETWORK)
}

/// The JNI `proposeTransfer` builds its single payment before proposing it, so a memo for a
/// recipient that cannot receive one fails there, and must be the same category a send-max
/// reports for it.
#[test]
fn a_payment_with_a_memo_to_a_transparent_recipient_is_classified_as_a_transparent_memo() {
    let memo = MemoBytes::from_bytes(b"gift").unwrap();
    let error = Payment::new(
        transparent_recipient(),
        Some(Zatoshis::const_from_u64(1)),
        Some(memo),
        None,
        None,
        vec![],
    )
    .expect_err("a transparent recipient cannot receive a memo");

    assert_eq!(
        classify_payment_error(error),
        ProposalRejection::TransparentMemo
    );
}

/// The JNI `proposeTransferFromUri` parses the request before proposing it, so a URI asking for
/// a memo to a recipient that cannot receive one fails there.
#[test]
fn a_uri_with_a_memo_to_a_transparent_recipient_is_classified_as_a_transparent_memo() {
    let uri = format!(
        "zcash:{}?amount=1&memo=Z2lmdA",
        transparent_recipient().encode()
    );

    let error = TransactionRequest::from_uri(&uri).expect_err("the memo is refused");

    assert_eq!(
        classify_zip321_error(error),
        ProposalRejection::TransparentMemo
    );
}

/// The JNI `proposeTransfer` builds its single payment before proposing it, so a zero payment to
/// a recipient paid only through a transparent output fails there, as an invalid amount.
#[test]
fn a_zero_payment_to_a_transparent_recipient_is_classified_as_an_invalid_amount() {
    let error = Payment::new(
        transparent_recipient(),
        Some(Zatoshis::ZERO),
        None,
        None,
        None,
        vec![],
    )
    .expect_err("consensus forbids a zero-valued transparent output");

    assert_eq!(error, PaymentError::ZeroValuedTransparentOutput);
    assert_eq!(
        classify_payment_error(error),
        ProposalRejection::InvalidAmount
    );
}

/// The JNI `proposeTransferFromUri` parses the request before proposing it, so a URI asking for
/// a zero payment to a recipient paid only through a transparent output fails there, as an
/// invalid amount whose message names neither the payment's index nor the recipient.
#[test]
fn a_uri_with_a_zero_payment_to_a_transparent_recipient_is_classified_as_an_invalid_amount() {
    let recipient = transparent_recipient().encode();
    let uri = format!("zcash:{recipient}?amount=0");

    let error = TransactionRequest::from_uri(&uri).expect_err("the zero payment is refused");

    assert_eq!(error, Zip321Error::ZeroValuedTransparentOutput(0));
    let classified = classify_zip321_error(error);
    assert_eq!(classified, ProposalRejection::InvalidAmount);
    let rendered = classified.to_string();
    assert!(!rendered.contains(&recipient), "{rendered}");
    assert!(!rendered.contains('0'), "{rendered}");
}

#[test]
fn other_request_failures_keep_their_description() {
    assert!(matches!(
        classify_payment_error(PaymentError::SproutAddress),
        ProposalRejection::Other(_)
    ));
    assert!(matches!(
        classify_zip321_error(Zip321Error::TooManyPayments(10_000)),
        ProposalRejection::Other(_)
    ));
}
