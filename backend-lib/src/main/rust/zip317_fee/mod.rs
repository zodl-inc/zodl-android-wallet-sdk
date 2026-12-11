//! The ZIP 317 fees, exposed so that clients do not restate them.
//!
//! The fees depend on the network and on the height at which a transaction is expected to be
//! mined: ZIP 2009 reduces the marginal fee from a fixed height on each network.

use jni::{
    JNIEnv,
    objects::JClass,
    sys::{jint, jlong},
};
use zcash_primitives::transaction::fees::zip317;
use zcash_protocol::consensus::{self, BlockHeight};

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
        let target_height = BlockHeight::try_from(target_height)?;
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
        let target_height = BlockHeight::try_from(target_height)?;
        // The minimum fee is far below `i64::MAX`.
        Ok(jlong::try_from(minimum_fee_zatoshis(
            &network,
            target_height,
        ))?)
    });
    unwrap_exc_or(&mut env, res, 0)
}
