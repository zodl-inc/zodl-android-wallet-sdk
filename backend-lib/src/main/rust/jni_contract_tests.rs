//! Pins the constants that cross JNI to the Kotlin declarations they must match, so that a
//! change on either side fails here instead of degrading silently at run time (a renamed reason,
//! for example, turns a typed Kotlin exception into the generic one).
//!
//! The Kotlin sources are read as text at compile time, so a moved Kotlin file fails the build of
//! these tests.

use std::collections::HashSet;

use zcash_client_backend::proposal::ProposalError;
use zcash_client_sqlite::error::SqliteClientError;
use zcash_keys::keys::{DerivationError, transparent::pq::PqDerivationError};
use zcash_protocol::value::Zatoshis;

use crate::migration_gate::{EXPIRED_CODE, SUBMITTABLE_CODE, WRONG_BRANCH_CODE};
use crate::migration_residual::{ORCHARD_POOL_CODE, SAPLING_POOL_CODE};
use crate::quantum_safe::receivers::TpqReceiversError;
use crate::quantum_safe::tpq_move::{DRAW_ALL, DRAW_COUNT, DRAW_OMITTED, MovePool, TpqMoveError};
use crate::quantum_safe::tpq_spend::TpqSpendError;

const JNI_TPQ_MOVE_DRAWS: &str =
    include_str!("../java/cash/z/ecc/android/sdk/internal/model/JniTPQMoveDraws.kt");
const JNI_ACCOUNT_BALANCE: &str =
    include_str!("../java/cash/z/ecc/android/sdk/internal/model/JniAccountBalance.kt");
const JNI_MINED_HEIGHT: &str =
    include_str!("../java/cash/z/ecc/android/sdk/internal/model/JniMinedHeight.kt");
const MIGRATION_RUST_BACKEND: &str =
    include_str!("../java/cash/z/ecc/android/sdk/internal/jni/MigrationRustBackend.kt");
const TPQ_MOVE_REJECTED_EXCEPTION: &str =
    include_str!("../java/cash/z/ecc/android/sdk/internal/jni/TPQMoveRejectedException.kt");
const SEED_SPEND_EXCEPTION: &str =
    include_str!("../java/cash/z/ecc/android/sdk/internal/jni/SeedSpendException.kt");
const NETWORK_UPGRADE: &str = include_str!(
    "../../../../sdk-lib/src/main/java/cash/z/ecc/android/sdk/internal/NetworkUpgrade.kt"
);
const MIGRATION_UPGRADE_GATE: &str = include_str!(
    "../../../../sdk-lib/src/main/java/cash/z/ecc/android/sdk/internal/MigrationUpgradeGate.kt"
);
#[cfg(feature = "slipstream")]
const SLIPSTREAM_WALLET_SUMMARY: &str = include_str!(
    "../../../../slipstream-lib/src/main/java/com/zodl/slipstream/model/SlipstreamWalletSummary.kt"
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

/// Every value `next` yields, starting from `None`, until it returns `None`.
fn walk<E>(next: fn(Option<&E>) -> Option<E>) -> Vec<E> {
    let mut all = Vec::new();
    while let Some(error) = next(all.last()) {
        all.push(error);
        assert!(all.len() <= 64, "the walk over the variants does not end");
    }
    all
}

/// The variant after `error` in a walk over every variant of [`TpqMoveError`], or `None` after the
/// last. The `match` has no wildcard, so a new variant does not compile until it has an arm here;
/// give it its place in the walk, so its reason is compared with the Kotlin constants.
fn next_tpq_move_error(error: Option<&TpqMoveError>) -> Option<TpqMoveError> {
    match error {
        None => Some(TpqMoveError::NotAvailable),
        Some(TpqMoveError::NotAvailable) => Some(TpqMoveError::BelowFee),
        Some(TpqMoveError::BelowFee) => Some(TpqMoveError::ExceedsSpendable(MovePool::Transparent)),
        Some(TpqMoveError::ExceedsSpendable(_)) => {
            Some(TpqMoveError::InvalidSource(MovePool::Transparent))
        }
        Some(TpqMoveError::InvalidSource(_)) => Some(TpqMoveError::MixedInputs(
            ProposalError::EphemeralAddressLinkability,
        )),
        Some(TpqMoveError::MixedInputs(_)) => Some(TpqMoveError::SyncRequired),
        Some(TpqMoveError::SyncRequired) => {
            Some(TpqMoveError::TooLarge(ProposalError::ShieldingIncomplete {
                value_left: Zatoshis::ZERO,
            }))
        }
        Some(TpqMoveError::TooLarge(_)) => Some(TpqMoveError::UnknownAccount),
        Some(TpqMoveError::UnknownAccount) => {
            Some(TpqMoveError::Receivers(TpqReceiversError::UnknownAccount))
        }
        Some(TpqMoveError::Receivers(_)) => Some(TpqMoveError::Proposal(
            ProposalError::EphemeralAddressLinkability,
        )),
        Some(TpqMoveError::Proposal(_)) => Some(TpqMoveError::Other(String::new())),
        Some(TpqMoveError::Other(_)) => None,
    }
}

/// The variant after `error` in a walk over every variant of [`TpqSpendError`], or `None` after the
/// last. The `match` has no wildcard, so a new variant does not compile until it has an arm here;
/// give it its place in the walk, so its reason is compared with the Kotlin constants.
fn next_tpq_spend_error(error: Option<&TpqSpendError>) -> Option<TpqSpendError> {
    match error {
        None => Some(TpqSpendError::UnknownAccount),
        Some(TpqSpendError::UnknownAccount) => Some(TpqSpendError::NoSeedDerivation),
        Some(TpqSpendError::NoSeedDerivation) => Some(TpqSpendError::SeedMismatch),
        Some(TpqSpendError::SeedMismatch) => {
            Some(TpqSpendError::Derivation(DerivationError::Empty))
        }
        Some(TpqSpendError::Derivation(_)) => {
            Some(TpqSpendError::TpqDerivation(PqDerivationError::InvalidSeed))
        }
        Some(TpqSpendError::TpqDerivation(_)) => Some(TpqSpendError::TpqKeyUnavailable),
        Some(TpqSpendError::TpqKeyUnavailable) => Some(TpqSpendError::TpqSigningFailed),
        Some(TpqSpendError::TpqSigningFailed) => {
            Some(TpqSpendError::Wallet(SqliteClientError::AccountUnknown))
        }
        Some(TpqSpendError::Wallet(_)) => None,
    }
}

/// The distinct reasons the variants of an error report, sorted, after checking that the walk
/// visited each variant once.
fn reasons<E>(all: &[E], reason: fn(&E) -> Option<&'static str>) -> Vec<String> {
    let variants: HashSet<_> = all.iter().map(std::mem::discriminant).collect();
    assert_eq!(variants.len(), all.len(), "the walk visits a variant twice");
    let mut reasons: Vec<String> = all.iter().filter_map(reason).map(str::to_owned).collect();
    reasons.sort();
    reasons.dedup();
    reasons
}

/// The descriptor JNI gives a parameter of the Kotlin type `ty`, declared in `package`.
fn jni_descriptor(package: &str, ty: &str) -> String {
    match ty.trim_end_matches('?') {
        "Long" => "J".to_owned(),
        "Int" => "I".to_owned(),
        "Boolean" => "Z".to_owned(),
        "ByteArray" => "[B".to_owned(),
        ty => match ty.strip_prefix("Array<").and_then(|t| t.strip_suffix('>')) {
            Some(element) => format!("[{}", jni_descriptor(package, element)),
            None => format!("L{package}/{ty};"),
        },
    }
}

/// The JNI signature of the primary constructor of the Kotlin `class <class>(...)` in
/// `source`, read from its `val <name>: <Type>` parameters.
fn kotlin_ctor_signature(source: &str, class: &str) -> String {
    let package = source
        .lines()
        .find_map(|line| line.strip_prefix("package "))
        .expect("a Kotlin package")
        .trim()
        .replace('.', "/");
    let header = format!("class {class}(");
    let start = source
        .find(&header)
        .unwrap_or_else(|| panic!("no `{header}` in the Kotlin source"))
        + header.len();
    let parameters: String = source[start..]
        .lines()
        .take_while(|line| !line.starts_with(')'))
        .filter_map(|line| line.trim().strip_prefix("val "))
        .map(|parameter| {
            let (_, ty) = parameter
                .split_once(": ")
                .unwrap_or_else(|| panic!("`val {parameter}` has no type"));
            jni_descriptor(&package, ty.trim_end_matches(','))
        })
        .collect();
    format!("({parameters})V")
}

#[test]
fn the_tpq_move_draws_match_the_kotlin_draws() {
    assert_eq!(
        kotlin_int_const(JNI_TPQ_MOVE_DRAWS, "OMITTED"),
        DRAW_OMITTED
    );
    assert_eq!(kotlin_int_const(JNI_TPQ_MOVE_DRAWS, "ALL"), DRAW_ALL);
    assert_eq!(
        kotlin_int_const(JNI_TPQ_MOVE_DRAWS, "COUNT"),
        i64::try_from(DRAW_COUNT).unwrap()
    );
    assert_eq!(
        ["TRANSPARENT", "SAPLING", "ORCHARD", "IRONWOOD"]
            .map(|pool| kotlin_int_const(JNI_TPQ_MOVE_DRAWS, pool)),
        [0, 1, 2, 3],
        "the draws are read in the order transparent, Sapling, Orchard, Ironwood"
    );
}

#[test]
fn the_tpq_move_reasons_match_the_kotlin_reasons() {
    let rust = reasons(&walk(next_tpq_move_error), TpqMoveError::reason);
    let mut kotlin = kotlin_string_consts(TPQ_MOVE_REJECTED_EXCEPTION);
    kotlin.sort();
    assert_eq!(rust, kotlin);
}

#[test]
fn the_tpq_spend_reasons_match_the_kotlin_reasons() {
    let rust = reasons(&walk(next_tpq_spend_error), TpqSpendError::reason);
    let mut kotlin = kotlin_string_consts(SEED_SPEND_EXCEPTION);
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
fn the_remaining_balance_pool_codes_match_the_kotlin_codes() {
    assert_eq!(
        kotlin_int_const(MIGRATION_RUST_BACKEND, "LOCK_POOL_ORCHARD"),
        i64::from(ORCHARD_POOL_CODE)
    );
    assert_eq!(
        kotlin_int_const(MIGRATION_RUST_BACKEND, "LOCK_POOL_SAPLING"),
        i64::from(SAPLING_POOL_CODE)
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

#[test]
fn the_account_balance_constructor_matches_the_kotlin_class() {
    assert_eq!(
        kotlin_ctor_signature(JNI_ACCOUNT_BALANCE, "JniAccountBalance"),
        crate::ACCOUNT_BALANCE_CTOR
    );
    assert!(
        JNI_ACCOUNT_BALANCE.contains(&format!(
            "package {}\n",
            crate::JNI_ACCOUNT_BALANCE
                .rsplit_once('/')
                .expect("a qualified class name")
                .0
                .replace('/', ".")
        )),
        "JniAccountBalance is not in the package the Rust layer names"
    );
}

#[cfg(feature = "slipstream")]
#[test]
fn the_wallet_summary_constructors_match_the_kotlin_classes() {
    use crate::slipstream::summary::{
        ACCOUNT_BALANCE_CTOR, JNI_ACCOUNT_BALANCE, JNI_POOL_BALANCE, JNI_SCAN_PROGRESS,
        JNI_WALLET_SUMMARY, POOL_BALANCE_CTOR, SCAN_PROGRESS_CTOR, WALLET_SUMMARY_CTOR,
    };

    for (class, signature) in [
        (JNI_POOL_BALANCE, POOL_BALANCE_CTOR),
        (JNI_ACCOUNT_BALANCE, ACCOUNT_BALANCE_CTOR),
        (JNI_SCAN_PROGRESS, SCAN_PROGRESS_CTOR),
        (JNI_WALLET_SUMMARY, WALLET_SUMMARY_CTOR),
    ] {
        let (package, name) = class.rsplit_once('/').expect("a qualified class name");
        assert!(
            SLIPSTREAM_WALLET_SUMMARY.contains(&format!("package {}\n", package.replace('/', "."))),
            "{class} is not in the package of SlipstreamWalletSummary.kt"
        );
        assert_eq!(
            kotlin_ctor_signature(SLIPSTREAM_WALLET_SUMMARY, name),
            signature,
            "the constructor of {name}"
        );
    }
}
