//! Tests for the ZIP 317 fee constants.

use zcash_client_backend::fees::StandardFeeRule;
use zcash_primitives::transaction::fees::{FeeRule, transparent::InputSize};
use zcash_protocol::consensus::{BlockHeight, MAIN_NETWORK};

use super::*;

/// The fee [`StandardFeeRule::Zip317`], the rule every proposal in this backend is built with,
/// requires for a transaction of `orchard_actions` Orchard actions and nothing else.
fn standard_fee_for_orchard_actions(orchard_actions: usize) -> u64 {
    StandardFeeRule::Zip317
        .fee_required(
            &MAIN_NETWORK,
            BlockHeight::from_u32(3_000_000),
            std::iter::empty::<InputSize>(),
            std::iter::empty::<usize>(),
            0,
            0,
            orchard_actions,
            0,
        )
        .expect("the fee is computable")
        .into_u64()
}

#[test]
fn the_constants_are_the_zip_317_values() {
    assert_eq!(marginal_fee_zatoshis(), zip317::MARGINAL_FEE.into_u64());
    assert_eq!(minimum_fee_zatoshis(), zip317::MINIMUM_FEE.into_u64());
    assert_eq!(grace_actions(), zip317::GRACE_ACTIONS);
}

/// The minimum fee is the marginal fee times the grace actions, as ZIP 317 defines it.
#[test]
fn the_minimum_fee_is_the_marginal_fee_times_the_grace_actions() {
    assert_eq!(
        minimum_fee_zatoshis(),
        marginal_fee_zatoshis() * u64::try_from(grace_actions()).unwrap()
    );
}

/// The minimum fee exposed to Kotlin is what the proposals' fee rule actually charges for every
/// transaction within the grace actions, including one with no action at all.
#[test]
fn the_minimum_fee_is_what_the_standard_fee_rule_charges_within_the_grace_actions() {
    for actions in 0..=grace_actions() {
        assert_eq!(
            standard_fee_for_orchard_actions(actions),
            minimum_fee_zatoshis(),
            "{actions} actions"
        );
    }
    assert!(standard_fee_for_orchard_actions(grace_actions() + 1) > minimum_fee_zatoshis());
}

/// The value exposed to Kotlin is what the proposals' fee rule actually charges per logical
/// action beyond the grace actions, not merely a constant that happens to share its name.
#[test]
fn the_marginal_fee_is_what_the_standard_fee_rule_charges_per_action() {
    for actions in 2..6 {
        assert_eq!(
            standard_fee_for_orchard_actions(actions + 1)
                - standard_fee_for_orchard_actions(actions),
            marginal_fee_zatoshis(),
            "between {actions} and {} actions",
            actions + 1
        );
    }
}

#[test]
fn the_marginal_fee_fits_the_jni_return_type() {
    let fee = marginal_fee_zatoshis();

    assert_eq!(
        fee, 5_000,
        "ZIP 317 fixes the marginal fee at 5000 zatoshis"
    );
    assert!(fee <= jlong::MAX as u64);
    assert_eq!(jlong::try_from(fee).unwrap(), 5_000);
}

/// The grace actions are charged as if they were used: a transaction of up to two logical actions
/// costs two marginal fees, and the fee only grows with the third.
#[test]
fn the_grace_actions_cost_two_marginal_fees() {
    for actions in 0..=2 {
        assert_eq!(
            standard_fee_for_orchard_actions(actions),
            2 * marginal_fee_zatoshis(),
            "{actions} actions"
        );
    }
    assert_eq!(
        standard_fee_for_orchard_actions(3),
        3 * marginal_fee_zatoshis()
    );
}

/// The minimum fee and the grace actions reach Kotlin unchanged: each converts to its JNI return
/// type (`jlong` for the fee, `jint` for the grace actions) without loss.
#[test]
fn the_minimum_fee_and_the_grace_actions_fit_their_jni_return_types() {
    let minimum = jlong::try_from(minimum_fee_zatoshis()).expect("fits a jlong");
    assert_eq!(
        minimum, 10_000,
        "ZIP 317 fixes the minimum fee at 10000 zatoshis"
    );

    let grace = jint::try_from(grace_actions()).expect("fits a jint");
    assert_eq!(grace, 2, "ZIP 317 fixes the grace actions at 2");
}
