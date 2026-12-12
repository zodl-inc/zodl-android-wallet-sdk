//! The ZIP 317 fees, exposed so that clients do not restate them.
//!
//! The fees depend on the network and on the height at which a transaction is expected to be
//! mined: ZIP 2009 reduces the marginal fee from a fixed height on each network.
//!
//! [`pq_coin_spend_fee`] gives, for a network and a height, the fee to spend one post-quantum
//! transparent coin.

use std::fmt;

use jni::{
    JNIEnv,
    objects::JClass,
    sys::{jint, jlong},
};
use transparent::{
    builder::{PqInputError, PqInputInfo},
    bundle::{
        OutPoint,
        pq::{self, bonsai},
    },
};
use zcash_primitives::transaction::fees::{FeeRule, transparent::InputView, zip317};
use zcash_protocol::{
    consensus::{self, BlockHeight, Network},
    value::Zatoshis,
};
use zcash_script::script;

use crate::utils::{catch_unwind, exception::unwrap_exc_or};

#[cfg(test)]
mod tests;

/// The ZIP 317 marginal fee, in zatoshis: the fee per logical action of a transaction that is
/// expected to be mined at `target_height` on the network `params` describes.
pub(crate) fn marginal_fee_zatoshis<P: consensus::Parameters>(
    params: &P,
    target_height: BlockHeight,
) -> u64 {
    zip317::marginal_fee(params, target_height).into_u64()
}

/// The ZIP 317 minimum fee, in zatoshis: the smallest fee of a transaction that is expected to
/// be mined at `target_height` on the network `params` describes (the marginal fee times the
/// grace actions).
pub(crate) fn minimum_fee_zatoshis<P: consensus::Parameters>(
    params: &P,
    target_height: BlockHeight,
) -> u64 {
    zip317::minimum_fee(params, target_height).into_u64()
}

/// Why the fee to spend a post-quantum coin could not be computed.
#[derive(Debug)]
#[non_exhaustive]
pub(crate) enum PqCoinSpendFeeError {
    /// The placeholder post-quantum input could not be built.
    Input(PqInputError),
    /// The ZIP 317 fee rule rejected the transaction shape.
    Fee(zip317::FeeError),
}

impl fmt::Display for PqCoinSpendFeeError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            PqCoinSpendFeeError::Input(e) => write!(f, "cannot build the PQ input: {e}"),
            PqCoinSpendFeeError::Fee(e) => write!(f, "cannot compute the ZIP 317 fee: {e}"),
        }
    }
}

impl std::error::Error for PqCoinSpendFeeError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            PqCoinSpendFeeError::Input(e) => Some(e),
            PqCoinSpendFeeError::Fee(_) => None,
        }
    }
}

/// The ZIP 317 fee to spend one single-key (Bonsai) post-quantum coin in full to one transparent
/// address, for a transaction expected to be mined at `target_height` on the network `params`
/// describes.
///
/// The input is librustzcash's own [`PqInputInfo`], so its size is the one the fee rule of a real
/// proposal would see ([`InputView::serialized_size`]); the fee is what
/// [`zip317::FeeRule::standard`] charges for it and one P2PKH-standard output. Nothing here is
/// gated on NU8.
pub(crate) fn pq_coin_spend_fee<P: consensus::Parameters>(
    params: &P,
    target_height: BlockHeight,
) -> Result<Zatoshis, PqCoinSpendFeeError> {
    // Every placeholder below leaves the size unchanged. The key bytes are not validated, and the
    // size depends only on the shape of the body, which is fixed for a single Bonsai key. The
    // coin's value is not part of the serialized input. The outpoint only has to be non-null.
    let key = bonsai::PublicKey::from_array([1; bonsai::PUBLIC_KEY_BYTES]);
    let body = script::Code(key.single_key_body().to_vec());
    let coin = pq::Output::new(
        Zatoshis::ZERO,
        pq::Scheme::BONSAI,
        pq::Commitment::from_body(&body.0),
    );
    let input = PqInputInfo::from_parts(OutPoint::new([1; 32], 0), coin, body)
        .map_err(PqCoinSpendFeeError::Input)?;
    zip317::FeeRule::standard()
        .fee_required(
            params,
            target_height,
            [InputView::serialized_size(&input)],
            [zip317::P2PKH_STANDARD_OUTPUT_SIZE],
            0,
            0,
            0,
            0,
        )
        .map_err(PqCoinSpendFeeError::Fee)
}

/// The fee `fee` computes for the network `network_id` and the height `target_height`, as the JNI
/// exports receive them, converted to the JNI return type.
fn fee_for_jni(
    network_id: jint,
    target_height: jlong,
    fee: impl FnOnce(&Network, BlockHeight) -> anyhow::Result<u64>,
) -> anyhow::Result<jlong> {
    let network = crate::parse_network(network_id)?;
    let target_height = BlockHeight::try_from(target_height)?;
    // Every ZIP 317 fee is far below `i64::MAX`.
    Ok(jlong::try_from(fee(&network, target_height)?)?)
}

/// [`pq_coin_spend_fee`] for the network `network_id` and the height `target_height`, as the JNI
/// export receives them, in zatoshis.
fn pq_coin_spend_fee_zatoshis(network_id: jint, target_height: jlong) -> anyhow::Result<jlong> {
    fee_for_jni(network_id, target_height, |network, target_height| {
        Ok(pq_coin_spend_fee(network, target_height)?.into_u64())
    })
}

/// Returns `zcash_primitives::transaction::fees::zip317::marginal_fee` for the network
/// `network_id` and the height `target_height`, in zatoshis.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustZip317_getMarginalFee<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    network_id: jint,
    target_height: jlong,
) -> jlong {
    let res = catch_unwind(&mut env, |_| {
        fee_for_jni(network_id, target_height, |network, target_height| {
            Ok(marginal_fee_zatoshis(network, target_height))
        })
    });
    unwrap_exc_or(&mut env, res, 0)
}

/// Returns `zcash_primitives::transaction::fees::zip317::minimum_fee` for the network
/// `network_id` and the height `target_height`, in zatoshis.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustZip317_getMinimumFee<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    network_id: jint,
    target_height: jlong,
) -> jlong {
    let res = catch_unwind(&mut env, |_| {
        fee_for_jni(network_id, target_height, |network, target_height| {
            Ok(minimum_fee_zatoshis(network, target_height))
        })
    });
    unwrap_exc_or(&mut env, res, 0)
}

/// Returns the ZIP 317 fee, in zatoshis, of a transaction expected to be mined at `target_height`
/// on the network `network_id` that spends one coin of a post-quantum transparent address with a
/// single-key (Bonsai) body, in full, to one transparent address ([`pq_coin_spend_fee`]).
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustZip317_getPqCoinSpendFee<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    network_id: jint,
    target_height: jlong,
) -> jlong {
    let res = catch_unwind(&mut env, |_| {
        pq_coin_spend_fee_zatoshis(network_id, target_height)
    });
    unwrap_exc_or(&mut env, res, 0)
}
