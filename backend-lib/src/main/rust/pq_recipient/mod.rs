//! Whether the wallet pays a recipient address through a post-quantum output.
//!
//! A unified address may carry a post-quantum P2SH receiver (ZIP 273, typecode `0x04`). The
//! wallet's input selector pays a unified address to its Orchard receiver first (an Ironwood
//! output once Ironwood is active), then to its Sapling receiver, and only then to its
//! transparent receiver. So the post-quantum receiver is paid only when the address has neither
//! an Orchard nor a Sapling receiver: such a payment is a post-quantum output in a version 7
//! transaction once NU8 is active, cannot carry a memo, and must be at least the post-quantum
//! dust threshold of 57 zatoshis.
//!
//! This is a pure check of the address text against a network: it reads no wallet and does not
//! say whether NU8 is active.

use zcash_keys::address::{Address, UnifiedAddress};
use zcash_protocol::consensus::Parameters;

#[cfg(test)]
mod tests;

/// How the wallet pays a recipient address.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum RecipientRoute {
    /// Through a post-quantum P2SH output: the address is a unified address for the network
    /// whose post-quantum P2SH receiver is the receiver the wallet pays.
    PostQuantum,
    /// Any other way, or not at all: a unified address the wallet pays to its Orchard or Sapling
    /// receiver or to a legacy transparent receiver, a Sapling, transparent or TEX address, an
    /// address for another network, or text that is not an address.
    Other,
}

/// The [`RecipientRoute`] of `address` on `network`.
pub(crate) fn recipient_route<P: Parameters>(network: &P, address: &str) -> RecipientRoute {
    match Address::decode(network, address) {
        Some(Address::Unified(unified)) => unified_route(&unified),
        Some(Address::Sapling(_) | Address::Transparent(_) | Address::Tex(_)) | None => {
            RecipientRoute::Other
        }
    }
}

/// The [`RecipientRoute`] of a unified address, following the order in which the input selector
/// picks the receiver it pays.
fn unified_route(address: &UnifiedAddress) -> RecipientRoute {
    match (
        address.has_orchard(),
        address.has_sapling(),
        address.pq_p2sh(),
    ) {
        (false, false, Some(_)) => RecipientRoute::PostQuantum,
        (true, _, _) | (_, true, _) | (_, _, None) => RecipientRoute::Other,
    }
}
