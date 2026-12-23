//! Tests for the ZIP 317 fees.

use zcash_client_backend::fees::StandardFeeRule;
use zcash_primitives::transaction::fees::{FeeRule, transparent::InputSize, zip317::GRACE_ACTIONS};
use zcash_protocol::consensus::{BlockHeight, Network, NetworkUpgrade, Parameters as _};

use super::*;

/// The height from which ZIP 2009 applies on Mainnet (`FEE_REDUCTION_HEIGHT`).
const MAINNET_REDUCTION_HEIGHT: u32 = 3_590_000;

/// The height from which ZIP 2009 applies on Testnet: the Testnet NU7 activation height.
const TESTNET_REDUCTION_HEIGHT: u32 = 4_465_026;

/// For each network: the last height before the fee reduction, and the first height of it.
fn heights_around_the_reduction() -> [(Network, BlockHeight, BlockHeight); 2] {
    [
        (Network::MainNetwork, MAINNET_REDUCTION_HEIGHT),
        (Network::TestNetwork, TESTNET_REDUCTION_HEIGHT),
    ]
    .map(|(network, reduction)| {
        (
            network,
            BlockHeight::from_u32(reduction - 1),
            BlockHeight::from_u32(reduction),
        )
    })
}

/// The fee [`StandardFeeRule::Zip317`], the rule every proposal in this backend is built with,
/// requires at `target_height` for a transaction of `orchard_actions` Orchard actions and nothing
/// else.
fn standard_fee_for_orchard_actions(
    network: &Network,
    target_height: BlockHeight,
    orchard_actions: usize,
) -> u64 {
    StandardFeeRule::Zip317
        .fee_required(
            network,
            target_height,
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
fn the_marginal_fee_is_5000_zatoshis_before_zip_2009_and_1000_from_it() {
    for (network, before, from) in heights_around_the_reduction() {
        assert_eq!(
            marginal_fee_zatoshis(&network, before),
            5_000,
            "{network:?}"
        );
        assert_eq!(marginal_fee_zatoshis(&network, from), 1_000, "{network:?}");
    }
}

/// The value exposed to Kotlin is what the proposals' fee rule actually charges per logical
/// action beyond the grace actions at the same height, not merely a value that shares its name.
#[test]
fn the_marginal_fee_is_what_the_standard_fee_rule_charges_per_action() {
    for (network, before, from) in heights_around_the_reduction() {
        for height in [before, from] {
            for actions in 2..6 {
                assert_eq!(
                    standard_fee_for_orchard_actions(&network, height, actions + 1)
                        - standard_fee_for_orchard_actions(&network, height, actions),
                    marginal_fee_zatoshis(&network, height),
                    "{network:?} at {height:?}, between {actions} and {} actions",
                    actions + 1
                );
            }
        }
    }
}

/// The grace actions are charged as if they were used: a transaction of up to two logical actions
/// costs the minimum fee, and the fee only grows with the third.
#[test]
fn the_minimum_fee_is_what_the_standard_fee_rule_charges_for_the_grace_actions() {
    for (network, before, from) in heights_around_the_reduction() {
        for height in [before, from] {
            let marginal = marginal_fee_zatoshis(&network, height);
            let minimum = minimum_fee_zatoshis(&network, height);
            assert_eq!(minimum, marginal * GRACE_ACTIONS as u64);
            for actions in 0..=GRACE_ACTIONS {
                assert_eq!(
                    standard_fee_for_orchard_actions(&network, height, actions),
                    minimum,
                    "{network:?} at {height:?}, {actions} actions"
                );
            }
            assert_eq!(
                standard_fee_for_orchard_actions(&network, height, GRACE_ACTIONS + 1),
                minimum + marginal
            );
        }
    }
}

#[test]
fn the_fees_fit_the_jni_return_type() {
    for (network, before, from) in heights_around_the_reduction() {
        for height in [before, from] {
            assert!(jlong::try_from(marginal_fee_zatoshis(&network, height)).is_ok());
            assert!(jlong::try_from(minimum_fee_zatoshis(&network, height)).is_ok());
        }
    }
}

/// One single-key PQ coin spent in full to one transparent address costs ZIP 273's 53 logical
/// actions before NU8: 265,000 zatoshis before ZIP 2009 and 53,000 from it, on both networks. Both
/// heights are before the NU8 activation height of either network.
#[test]
fn the_tpq_coin_spend_fee_is_53_logical_actions() {
    for (network, before, from) in heights_around_the_reduction() {
        let fee = |height| {
            tpq_coin_spend_fee(&network, height)
                .expect("the fee is computable")
                .into_u64()
        };
        assert_eq!(fee(before), 265_000, "{network:?}");
        assert_eq!(fee(from), 53_000, "{network:?}");
        for height in [before, from] {
            assert_eq!(
                fee(height),
                53 * marginal_fee_zatoshis(&network, height),
                "{network:?} at {height:?}"
            );
        }
    }
}

/// From NU8, ZIP 317 Revision 3 counts a post-quantum input byte as one fifth of a legacy input
/// byte, against 160 legacy input bytes per logical action: the 7,903-byte single-key input counts
/// as 10 logical actions, so the coin costs 10,000 zatoshis, and 53 actions at the block before.
#[test]
fn the_tpq_coin_spend_fee_is_10_logical_actions_from_nu8() {
    for network in [Network::MainNetwork, Network::TestNetwork] {
        let nu8 = network
            .activation_height(NetworkUpgrade::Nu8)
            .expect("NU8 has an activation height on both networks");
        let fee = |height| {
            tpq_coin_spend_fee(&network, height)
                .expect("the fee is computable")
                .into_u64()
        };
        assert_eq!(fee(nu8), 10_000, "{network:?}");
        assert_eq!(fee(nu8), 10 * marginal_fee_zatoshis(&network, nu8));
        assert_eq!(fee(nu8 - 1), 53 * marginal_fee_zatoshis(&network, nu8 - 1));
    }
}

/// A target height that is not a block height fails with the typed error, which names it.
#[test]
fn a_target_height_that_is_not_a_block_height_is_named() {
    for invalid in [-1, i64::from(u32::MAX) + 1] {
        let error = target_height_from_jni(invalid).unwrap_err();
        assert_eq!(error, InvalidTargetHeight(invalid));
        assert!(error.to_string().contains(&invalid.to_string()), "{error}");
    }
    assert_eq!(
        target_height_from_jni(3_685_000),
        Ok(BlockHeight::from_u32(3_685_000))
    );
}

/// The grace actions reach Kotlin unchanged: they are the ZIP 317 value and convert to the JNI
/// return type (`jint`) without loss.
#[test]
fn the_grace_actions_are_the_zip_317_value_and_fit_the_jni_return_type() {
    assert_eq!(grace_actions(), GRACE_ACTIONS);
    assert_eq!(jint::try_from(grace_actions()).unwrap(), 2);
}
