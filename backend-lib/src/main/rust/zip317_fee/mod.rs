//! The ZIP 317 fees, exposed so that clients do not restate them.
//!
//! The fees depend on the network and on the height at which a transaction is expected to be
//! mined: ZIP 2009 reduces the marginal fee from a fixed height on each network, and from NU8
//! ZIP 317 Revision 3 counts a post-quantum input byte as one fifth of a legacy input byte.
//!
//! [`tpq_coin_spend_fee`] gives, for a network and a height, the fee to spend one post-quantum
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
use zcash_primitives::transaction::{
    TxVersion,
    fees::{FeeRule, transparent::InputView, zip317},
};
use zcash_protocol::{
    consensus::{self, BlockHeight},
    value::Zatoshis,
};
use zcash_script::script;

use crate::utils::{catch_unwind, exception::unwrap_exc_or};

#[cfg(test)]
mod tests;

/// The ZIP 317 marginal fee: the fee per logical action of a transaction that is expected to be
/// mined at `target_height` on the network `params` describes.
pub(crate) fn marginal_fee<P: consensus::Parameters>(
    params: &P,
    target_height: BlockHeight,
) -> Zatoshis {
    zip317::marginal_fee(params, target_height)
}

/// [`marginal_fee`] in zatoshis, as the JNI returns it.
pub(crate) fn marginal_fee_zatoshis<P: consensus::Parameters>(
    params: &P,
    target_height: BlockHeight,
) -> u64 {
    marginal_fee(params, target_height).into_u64()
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

/// The ZIP 317 grace actions: the number of logical actions the minimum fee covers. It is the same
/// at every height.
pub(crate) fn grace_actions() -> usize {
    zip317::GRACE_ACTIONS
}

/// Why the fee to spend a post-quantum coin could not be computed.
#[derive(Debug)]
#[non_exhaustive]
pub(crate) enum TpqCoinSpendFeeError {
    /// The placeholder post-quantum input could not be built.
    Input(PqInputError),
    /// The ZIP 317 fee rule rejected the transaction shape.
    Fee(zip317::FeeError),
}

impl fmt::Display for TpqCoinSpendFeeError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            TpqCoinSpendFeeError::Input(e) => write!(f, "cannot build the PQ input: {e}"),
            TpqCoinSpendFeeError::Fee(e) => write!(f, "cannot compute the ZIP 317 fee: {e}"),
        }
    }
}

impl std::error::Error for TpqCoinSpendFeeError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            TpqCoinSpendFeeError::Input(e) => Some(e),
            TpqCoinSpendFeeError::Fee(_) => None,
        }
    }
}

/// The ZIP 317 fee to spend one single-key (Bonsai) post-quantum coin in full to one transparent
/// address, for a transaction expected to be mined at `target_height` on the network `params`
/// describes.
///
/// The input is librustzcash's own [`PqInputInfo`], so its size is the one the fee rule of a real
/// proposal would see ([`InputView::serialized_size`], for the version 7 transaction that is the
/// only one a post-quantum input can occur in); the fee is what [`zip317::FeeRule::standard`]
/// charges for it and one P2PKH-standard output. The fee rule follows the NU8 activation height
/// of `params`: before it, the input's 7,903 bytes count as 53 logical actions; from it, ZIP 317
/// Revision 3 (<https://zips.z.cash/zip-0317>) counts each post-quantum input byte as one fifth
/// of a legacy input byte against 160 legacy input bytes per action, so the input counts as 10.
pub(crate) fn tpq_coin_spend_fee<P: consensus::Parameters>(
    params: &P,
    target_height: BlockHeight,
) -> Result<Zatoshis, TpqCoinSpendFeeError> {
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
        .map_err(TpqCoinSpendFeeError::Input)?;
    zip317::FeeRule::standard()
        .fee_required(
            params,
            target_height,
            [InputView::serialized_size(&input, TxVersion::V7)],
            [zip317::P2PKH_STANDARD_OUTPUT_SIZE],
            0,
            0,
            0,
            0,
        )
        .map_err(TpqCoinSpendFeeError::Fee)
}

/// A target height the Kotlin SDK passed that is not a block height.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct InvalidTargetHeight(pub(crate) jlong);

impl fmt::Display for InvalidTargetHeight {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "Invalid target height: {}", self.0)
    }
}

impl std::error::Error for InvalidTargetHeight {}

/// Converts the target height a ZIP 317 JNI entry point receives, failing with
/// [`InvalidTargetHeight`], which names the value, for one that is not a block height.
pub(crate) fn target_height_from_jni(
    target_height: jlong,
) -> Result<BlockHeight, InvalidTargetHeight> {
    BlockHeight::try_from(target_height).map_err(|_| InvalidTargetHeight(target_height))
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
        let network = crate::parse_network(network_id)?;
        let target_height = target_height_from_jni(target_height)?;
        // The marginal fee is far below `i64::MAX`.
        Ok(jlong::try_from(marginal_fee_zatoshis(
            &network,
            target_height,
        ))?)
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
        let network = crate::parse_network(network_id)?;
        let target_height = target_height_from_jni(target_height)?;
        // The minimum fee is far below `i64::MAX`.
        Ok(jlong::try_from(minimum_fee_zatoshis(
            &network,
            target_height,
        ))?)
    });
    unwrap_exc_or(&mut env, res, 0)
}

/// Returns `zcash_primitives::transaction::fees::zip317::GRACE_ACTIONS`.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustZip317_getGraceActions<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
) -> jint {
    let res = catch_unwind(&mut env, |_| {
        // The grace actions are far below `i32::MAX`.
        Ok(jint::try_from(grace_actions())?)
    });
    unwrap_exc_or(&mut env, res, 0)
}

/// Returns the ZIP 317 fee, in zatoshis, of a transaction expected to be mined at `target_height`
/// on the network `network_id` that spends one coin of a post-quantum transparent address with a
/// single-key (Bonsai) body, in full, to one transparent address ([`tpq_coin_spend_fee`]).
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustZip317_getTPQCoinSpendFee<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    network_id: jint,
    target_height: jlong,
) -> jlong {
    let res = catch_unwind(&mut env, |_| {
        let network = crate::parse_network(network_id)?;
        let target_height = target_height_from_jni(target_height)?;
        let fee = tpq_coin_spend_fee(&network, target_height)?;
        // The fee is far below `i64::MAX`.
        Ok(jlong::try_from(fee.into_u64())?)
    });
    unwrap_exc_or(&mut env, res, 0)
}
