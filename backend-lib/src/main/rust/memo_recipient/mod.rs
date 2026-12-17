//! Whether a recipient address can receive a memo.
//!
//! The rule is core's own, [`ZcashAddress::can_receive_memo`], the one the wallet applies when
//! it refuses a memo to a recipient: a Sapling address can receive one, a unified address can
//! only when it has a Sapling or an Orchard receiver, and a transparent or TEX address cannot.
//! So a unified address whose receivers are all transparent, post-quantum or of an unknown
//! typecode cannot receive a memo either, whatever its revision.
//!
//! This is a pure check of the address text against a network: it reads no wallet.

use std::convert::Infallible;

use zcash_address::{ConversionError, TryFromAddress, ZcashAddress, unified};
use zcash_protocol::consensus::{NetworkType, Parameters};

#[cfg(test)]
mod tests;

/// An address of any kind, decoded only to learn whether it is for the expected network.
struct OnNetwork;

impl TryFromAddress for OnNetwork {
    type Error = Infallible;

    fn try_from_sprout(_: NetworkType, _: [u8; 64]) -> Result<Self, ConversionError<Self::Error>> {
        Ok(OnNetwork)
    }

    fn try_from_sapling(_: NetworkType, _: [u8; 43]) -> Result<Self, ConversionError<Self::Error>> {
        Ok(OnNetwork)
    }

    fn try_from_unified(
        _: NetworkType,
        _: unified::Address,
    ) -> Result<Self, ConversionError<Self::Error>> {
        Ok(OnNetwork)
    }

    fn try_from_transparent_p2pkh(
        _: NetworkType,
        _: [u8; 20],
    ) -> Result<Self, ConversionError<Self::Error>> {
        Ok(OnNetwork)
    }

    fn try_from_transparent_p2sh(
        _: NetworkType,
        _: [u8; 20],
    ) -> Result<Self, ConversionError<Self::Error>> {
        Ok(OnNetwork)
    }

    fn try_from_tex(_: NetworkType, _: [u8; 20]) -> Result<Self, ConversionError<Self::Error>> {
        Ok(OnNetwork)
    }
}

/// Whether `address` is an address for `network` that can receive a memo, by
/// [`ZcashAddress::can_receive_memo`]. Text that is not an address for `network` cannot.
pub(crate) fn can_receive_memo<P: Parameters>(network: &P, address: &str) -> bool {
    match ZcashAddress::try_from_encoded(address) {
        Ok(decoded) => {
            let can_receive_memo = decoded.can_receive_memo();
            decoded
                .convert_if_network::<OnNetwork>(network.network_type())
                .is_ok()
                && can_receive_memo
        }
        Err(_) => false,
    }
}
