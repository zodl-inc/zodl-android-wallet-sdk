//! Tests for the ZIP 317 fees.

use zcash_client_backend::fees::StandardFeeRule;
use zcash_primitives::transaction::fees::{FeeRule, transparent::InputSize, zip317::GRACE_ACTIONS};
use zcash_protocol::consensus::{BlockHeight, Network};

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
/// actions: 265,000 zatoshis before ZIP 2009 and 53,000 from it, on both networks.
#[test]
fn the_pq_coin_spend_fee_is_53_logical_actions() {
    for (network, before, from) in heights_around_the_reduction() {
        let fee = |height| {
            pq_coin_spend_fee(&network, height)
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

/// The JNI path gives the same fee for the network codes the Kotlin layer sends.
#[test]
fn the_pq_coin_spend_fee_of_a_network_code_is_the_fee_of_that_network() {
    for (network_id, network) in [(0, Network::TestNetwork), (1, Network::MainNetwork)] {
        for (_, before, from) in heights_around_the_reduction() {
            for height in [before, from] {
                let expected = pq_coin_spend_fee(&network, height)
                    .expect("the fee is computable")
                    .into_u64();
                assert_eq!(
                    pq_coin_spend_fee_zatoshis(network_id, i64::from(u32::from(height)))
                        .expect("the fee is computable"),
                    jlong::try_from(expected).expect("the fee fits a jlong"),
                );
            }
        }
    }
}

/// An unknown network and a height that no block can have are refused with an error, never a fee,
/// by the PQ coin spend fee and by the parsing every fee export shares.
#[test]
fn the_pq_coin_spend_fee_of_an_unknown_network_or_height_is_refused() {
    let marginal_fee = |network_id, height| {
        fee_for_jni(network_id, height, |network, height| {
            Ok(marginal_fee_zatoshis(network, height))
        })
    };
    for network_id in [-1, 2, jint::MAX] {
        assert!(pq_coin_spend_fee_zatoshis(network_id, 3_590_000).is_err());
        assert!(marginal_fee(network_id, 3_590_000).is_err());
    }
    for height in [-1, i64::from(u32::MAX) + 1] {
        assert!(pq_coin_spend_fee_zatoshis(1, height).is_err());
        assert!(marginal_fee(1, height).is_err());
    }
}
