//! Pins the constants that cross JNI to the Kotlin declarations they must match, so that a
//! change on either side fails here instead of degrading silently at run time (a renamed reason,
//! for example, turns a typed Kotlin exception into the generic one).
//!
//! The Kotlin sources are read as text at compile time, so a moved Kotlin file fails the build of
//! these tests.

use zcash_client_backend::proposal::ProposalError;
use zcash_protocol::value::Zatoshis;

use crate::migration_gate::{EXPIRED_CODE, SUBMITTABLE_CODE, WRONG_BRANCH_CODE};
use crate::quantum_safe::pq_move::{DRAW_ALL, DRAW_COUNT, DRAW_OMITTED, MovePool, PqMoveError};
use crate::quantum_safe::pq_spend::PqSpendError;

const JNI_PQ_MOVE_DRAWS: &str =
    include_str!("../java/cash/z/ecc/android/sdk/internal/model/JniPqMoveDraws.kt");
const JNI_MINED_HEIGHT: &str =
    include_str!("../java/cash/z/ecc/android/sdk/internal/model/JniMinedHeight.kt");
const PQ_MOVE_REJECTED_EXCEPTION: &str =
    include_str!("../java/cash/z/ecc/android/sdk/internal/jni/PqMoveRejectedException.kt");
const SEED_SPEND_EXCEPTION: &str =
    include_str!("../java/cash/z/ecc/android/sdk/internal/jni/SeedSpendException.kt");
const NETWORK_UPGRADE: &str = include_str!(
    "../../../../sdk-lib/src/main/java/cash/z/ecc/android/sdk/internal/NetworkUpgrade.kt"
);
const MIGRATION_UPGRADE_GATE: &str = include_str!(
    "../../../../sdk-lib/src/main/java/cash/z/ecc/android/sdk/internal/MigrationUpgradeGate.kt"
);

/// The right-hand side of `const val <name> = <value>` in `source`, trimmed.
fn kotlin_const<'a>(source: &'a str, name: &str) -> &'a str {
    let declaration = format!("const val {name} = ");
    let start = source
        .find(&declaration)
        .unwrap_or_else(|| panic!("no `{declaration}` in the Kotlin source"))
        + declaration.len();
    source[start..].lines().next().unwrap_or_default().trim()
}

/// A Kotlin integer constant, with or without the `L` suffix of a `Long`.
fn kotlin_int_const(source: &str, name: &str) -> i64 {
    let value = kotlin_const(source, name);
    value
        .trim_end_matches('L')
        .parse()
        .unwrap_or_else(|_| panic!("`{name} = {value}` is not an integer"))
}

/// Every string constant (`const val <NAME> = "<value>"`) declared in `source`.
fn kotlin_string_consts(source: &str) -> Vec<String> {
    source
        .lines()
        .filter_map(|line| line.trim().strip_prefix("const val "))
        .filter_map(|rest| rest.split_once(" = \""))
        .filter_map(|(_, value)| value.strip_suffix('"'))
        .map(str::to_owned)
        .collect()
}

/// The code of the Kotlin enum entry `<entry>(<code>)` in `source`.
fn kotlin_enum_code(source: &str, entry: &str) -> i64 {
    let declaration = format!("{entry}(");
    let start = source
        .lines()
        .map(str::trim)
        .find(|line| line.starts_with(&declaration))
        .unwrap_or_else(|| panic!("no enum entry `{entry}` in the Kotlin source"));
    let code = &start[declaration.len()..];
    let code = &code[..code.find(')').expect("an enum entry with a code")];
    code.parse()
        .unwrap_or_else(|_| panic!("`{entry}({code})` has no integer code"))
}

/// Every reason [`PqMoveError::reason`] reports, one per refusal category.
fn pq_move_reasons() -> Vec<String> {
    [
        PqMoveError::NotAvailable,
        PqMoveError::BelowFee,
        PqMoveError::ExceedsSpendable(MovePool::Transparent),
        PqMoveError::InvalidSource(MovePool::Transparent),
        PqMoveError::MixedInputs(ProposalError::EphemeralAddressLinkability),
        PqMoveError::SyncRequired,
        PqMoveError::TooLarge(ProposalError::ShieldingIncomplete {
            value_left: Zatoshis::ZERO,
        }),
    ]
    .iter()
    .map(|error| error.reason().expect("a refusal category").to_owned())
    .collect()
}

/// Every reason [`PqSpendError::reason`] reports, one per refusal category.
fn pq_spend_reasons() -> Vec<String> {
    [
        PqSpendError::NoSeedDerivation,
        PqSpendError::SeedMismatch,
        PqSpendError::PqKeyUnavailable,
        PqSpendError::PqSigningFailed,
    ]
    .iter()
    .map(|error| error.reason().expect("a refusal category").to_owned())
    .collect()
}

#[test]
fn the_pq_move_draws_match_the_kotlin_draws() {
    assert_eq!(kotlin_int_const(JNI_PQ_MOVE_DRAWS, "OMITTED"), DRAW_OMITTED);
    assert_eq!(kotlin_int_const(JNI_PQ_MOVE_DRAWS, "ALL"), DRAW_ALL);
    assert_eq!(
        kotlin_int_const(JNI_PQ_MOVE_DRAWS, "COUNT"),
        i64::try_from(DRAW_COUNT).unwrap()
    );
    assert_eq!(
        ["TRANSPARENT", "SAPLING", "ORCHARD", "IRONWOOD"]
            .map(|pool| kotlin_int_const(JNI_PQ_MOVE_DRAWS, pool)),
        [0, 1, 2, 3],
        "the draws are read in the order transparent, Sapling, Orchard, Ironwood"
    );
}

#[test]
fn the_pq_move_reasons_match_the_kotlin_reasons() {
    let mut rust = pq_move_reasons();
    let mut kotlin = kotlin_string_consts(PQ_MOVE_REJECTED_EXCEPTION);
    rust.sort();
    kotlin.sort();
    assert_eq!(rust, kotlin);
}

#[test]
fn the_pq_spend_reasons_match_the_kotlin_reasons() {
    let mut rust = pq_spend_reasons();
    let mut kotlin = kotlin_string_consts(SEED_SPEND_EXCEPTION);
    rust.sort();
    kotlin.sort();
    assert_eq!(rust, kotlin);
}

#[test]
fn the_submittability_codes_match_the_kotlin_refusals() {
    assert_eq!(
        kotlin_enum_code(MIGRATION_UPGRADE_GATE, "WRONG_BRANCH"),
        i64::from(WRONG_BRANCH_CODE)
    );
    assert_eq!(
        kotlin_enum_code(MIGRATION_UPGRADE_GATE, "EXPIRED"),
        i64::from(EXPIRED_CODE)
    );
    assert_eq!(
        SUBMITTABLE_CODE, 0,
        "Kotlin reads any code it has no refusal for as submittable"
    );
}

#[test]
fn the_nu8_upgrade_code_matches_the_kotlin_upgrade() {
    assert_eq!(
        kotlin_enum_code(NETWORK_UPGRADE, "Nu8"),
        i64::from(crate::NU8_UPGRADE_CODE)
    );
}

#[test]
fn the_mempool_height_matches_the_kotlin_mined_height() {
    assert_eq!(
        kotlin_int_const(JNI_MINED_HEIGHT, "MEMPOOL"),
        crate::MEMPOOL_HEIGHT
    );
}
