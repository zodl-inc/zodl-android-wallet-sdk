//! A PCZT whose bytes decode but fail librustzcash's validation must give a clear error from every
//! path that takes PCZT bytes, and never panic.
//!
//! `Pczt::parse` validates what it decodes, so such bytes are refused where the JNI entry points
//! parse them (`parse_pczt_bytes`, which every PCZT-taking entry point of `RustBackend` uses, and
//! the parses of the transaction id, the migration gate and the Keystone batch). The roles that
//! take a parsed PCZT (`Prover::new`, `Updater::new` and the rest) re-validate it and are fallible
//! too, but cannot be reached with bytes. The JNI functions themselves need a JVM; these tests pin
//! the Rust layer each of them reports through.

use onramp_secp256k1::{PublicKey, SecretKey};
use pczt::{Pczt, ValidationError};
use transparent::{
    address::TransparentAddress,
    bundle::{OutPoint, TxOut},
};
use zcash_primitives::transaction::{
    builder::{BuildConfig, Builder, BundlePadding},
    fees::zip317,
};
use zcash_protocol::{
    consensus::{BlockHeight, Network},
    value::Zatoshis,
};

/// Bytes `Pczt::parse` refuses with [`ValidationError::RepeatedOutpoint`]: a transparent-only
/// PCZT whose two inputs spend the same outpoint.
///
/// The valid PCZT is built with two distinct outpoints, since the builder and `Pczt::serialize`
/// both refuse the repeat. The repeat is then written into the JSON form of its v2 encoding, which
/// is not validated when it is serialized.
pub(crate) fn pczt_with_a_repeated_outpoint() -> Vec<u8> {
    let secret = SecretKey::from_secret_bytes([0x42; 32]).expect("a valid secret key");
    let pubkey = PublicKey::from_secret_key(&secret);
    let spent_from = TransparentAddress::from_pubkey(&pubkey);

    let mut builder = Builder::new(
        Network::TestNetwork,
        BlockHeight::from_u32(1_900_000),
        BuildConfig::Standard {
            sapling_anchor: None,
            orchard_anchor: None,
            ironwood_anchor: None,
            orchard_padding: BundlePadding {
                bundle_required: false,
                pad_to_minimum: None,
            },
            ironwood_padding: BundlePadding {
                bundle_required: false,
                pad_to_minimum: None,
            },
        },
    );
    for index in 0..2 {
        builder
            .add_transparent_p2pkh_input(
                pubkey,
                OutPoint::new([1u8; 32], index),
                TxOut::new(
                    Zatoshis::const_from_u64(100_000),
                    spent_from.script().into(),
                ),
            )
            .expect("a transparent input");
    }
    builder
        .add_transparent_output(&spent_from, Zatoshis::const_from_u64(190_000))
        .expect("a transparent output");
    let parts = builder
        .build_for_pczt(crate::system_rng(), &zip317::FeeRule::standard())
        .expect("build_for_pczt");
    let valid =
        pczt::roles::creator::Creator::build_from_parts(parts.pczt_parts).expect("a valid PCZT");

    let v2 = pczt::v2::Pczt::try_from(valid).expect("encodes as PCZT v2");
    let mut json = serde_json::to_value(&v2).expect("a PCZT without transparent maps is JSON");
    let inputs = &mut json["transparent"]["inputs"];
    assert_eq!(inputs.as_array().map(Vec::len), Some(2));
    inputs[1]["prevout_index"] = inputs[0]["prevout_index"].clone();
    let patched: pczt::v2::Pczt = serde_json::from_value(json).expect("the patched form decodes");

    let bytes = patched.serialize();
    assert!(
        matches!(
            Pczt::parse(&bytes),
            Err(pczt::ParseError::InvalidPczt(
                ValidationError::RepeatedOutpoint
            ))
        ),
        "the fixture must be refused for the repeated outpoint, and for nothing else"
    );
    bytes
}

/// The [`ValidationError`] `Pczt::parse` gives for [`pczt_with_a_repeated_outpoint`], for tests
/// elsewhere that need a real one.
pub(crate) fn a_validation_error() -> ValidationError {
    match Pczt::parse(&pczt_with_a_repeated_outpoint()) {
        Err(pczt::ParseError::InvalidPczt(error)) => error,
        other => panic!("the fixture must be refused as an invalid PCZT, got {other:?}"),
    }
}

fn assert_says_the_pczt_is_invalid(error: &anyhow::Error) {
    let message = format!("{error:#}").to_lowercase();
    assert!(message.contains("invalid"), "unexpected message: {message}");
}

#[test]
fn the_fixture_is_a_pczt_that_parses_only_as_an_error() {
    // Asserted by the helper; this makes a regression in the fixture fail on its own.
    assert!(!pczt_with_a_repeated_outpoint().is_empty());
}

/// `redactPcztForSignerRole`, `requiresSaplingProofs`, `addProofsToPczt` and
/// `extractAndStoreTxFromPczt` all parse through this.
#[test]
fn the_jni_parse_refuses_an_invalid_pczt_with_a_clear_error() {
    let error = crate::parse_pczt_bytes(&pczt_with_a_repeated_outpoint())
        .expect_err("an invalid PCZT is refused");
    assert_says_the_pczt_is_invalid(&error);
}

#[test]
fn the_transaction_id_of_an_invalid_pczt_is_an_error() {
    assert!(crate::pczt_txid::pczt_transaction_id(&pczt_with_a_repeated_outpoint()).is_err());
}

#[test]
fn the_migration_gate_reads_no_branch_from_an_invalid_pczt() {
    assert_eq!(
        crate::migration_gate::pczt_consensus_branch_id(&pczt_with_a_repeated_outpoint()),
        None
    );
}

#[test]
fn a_keystone_batch_of_an_invalid_pczt_fails_cleanly() {
    let bytes = pczt_with_a_repeated_outpoint();
    let error =
        crate::migration_keystone::build_sign_batch_qr_parts(vec![1; 16], None, &[bytes], 200)
            .expect_err("an invalid PCZT is refused");
    assert_says_the_pczt_is_invalid(&error);
}
