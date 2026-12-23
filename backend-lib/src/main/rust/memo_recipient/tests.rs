//! Tests for [`super::can_receive_memo`], on addresses encoded for the public test network.

use transparent::address::TransparentAddress;
use zcash_address::unified::{self, Encoding as _};
use zcash_keys::address::{Address, UnifiedAddress};
use zcash_protocol::consensus::{MAIN_NETWORK, NetworkType, TEST_NETWORK};

use super::*;
use crate::send_max::tests::{
    OUTSIDE_TRANSPARENT, outside_orchard, outside_sapling, outside_tpq_receiver, post_quantum_only,
    transparent_only_r2,
};

/// A unified address for `network` with an Orchard receiver beside [`outside_tpq_receiver`].
fn orchard_and_post_quantum<P: Parameters>(network: &P) -> String {
    UnifiedAddress::from_pq_p2sh_receiver(
        Some(outside_orchard()),
        outside_tpq_receiver(),
        None,
        None,
    )
    .encode(network)
}

/// A revision 2 unified address for the test network whose only receiver has a typecode this
/// wallet does not know.
fn unknown_receiver_only() -> String {
    unified::Address::try_from_items(
        unified::Revision::R2,
        vec![unified::Uitem::Data(unified::Receiver::Unknown {
            typecode: 0x10,
            data: vec![0x5A; 32],
        })],
    )
    .expect("an unknown receiver alone is valid at revision 2")
    .encode(&NetworkType::Test)
}

fn sapling_address<P: Parameters>(network: &P) -> String {
    Address::Sapling(Box::new(outside_sapling())).encode(network)
}

#[test]
fn a_post_quantum_only_address_cannot_receive_a_memo() {
    assert!(!can_receive_memo(
        &TEST_NETWORK,
        &post_quantum_only(NetworkType::Test)
    ));
}

#[test]
fn a_transparent_only_revision_2_address_cannot_receive_a_memo() {
    let address = transparent_only_r2(NetworkType::Test);
    assert!(
        address.starts_with("tutest1"),
        "a transparent-including revision 2 address: {address}"
    );

    assert!(!can_receive_memo(&TEST_NETWORK, &address));
}

#[test]
fn an_address_with_only_an_unknown_receiver_cannot_receive_a_memo() {
    assert!(!can_receive_memo(&TEST_NETWORK, &unknown_receiver_only()));
}

#[test]
fn an_orchard_receiver_beside_the_post_quantum_one_can_receive_a_memo() {
    assert!(can_receive_memo(
        &TEST_NETWORK,
        &orchard_and_post_quantum(&TEST_NETWORK)
    ));
}

#[test]
fn a_sapling_address_can_receive_a_memo() {
    assert!(can_receive_memo(
        &TEST_NETWORK,
        &sapling_address(&TEST_NETWORK)
    ));
}

#[test]
fn transparent_and_tex_addresses_cannot_receive_a_memo() {
    let addresses = [
        (
            "transparent address",
            Address::Transparent(TransparentAddress::PublicKeyHash(OUTSIDE_TRANSPARENT))
                .encode(&TEST_NETWORK),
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
        assert!(!can_receive_memo(&TEST_NETWORK, &address), "{kind}");
    }
}

#[test]
fn an_address_for_another_network_cannot_receive_a_memo() {
    assert!(!can_receive_memo(
        &MAIN_NETWORK,
        &sapling_address(&TEST_NETWORK)
    ));
    assert!(!can_receive_memo(
        &TEST_NETWORK,
        &sapling_address(&MAIN_NETWORK)
    ));
    assert!(!can_receive_memo(
        &MAIN_NETWORK,
        &orchard_and_post_quantum(&TEST_NETWORK)
    ));
    assert!(can_receive_memo(
        &MAIN_NETWORK,
        &orchard_and_post_quantum(&MAIN_NETWORK)
    ));
}

#[test]
fn text_that_is_not_an_address_cannot_receive_a_memo() {
    let truncated = sapling_address(&TEST_NETWORK);
    let truncated = &truncated[..truncated.len() - 1];

    for text in ["", "not an address", truncated] {
        assert!(!can_receive_memo(&TEST_NETWORK, text), "{text:?}");
    }
}
