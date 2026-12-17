//! Tests for the Ledger JNI surface's Rust half: the handle registry, the error mapping, and the
//! signing session built from a real wallet database and driven against a software device.
//!
//! The JNI exports themselves are thin wrappers over what is tested here; their Kotlin signatures
//! are exercised by the sdk-lib instrumentation tests.

use std::convert::Infallible;

use incrementalmerkletree::frontier::Frontier;
use orchard::keys::SpendAuthorizingKey;
use pczt::{
    Pczt,
    roles::{
        combiner::Combiner, signer::Signer, spend_finalizer::SpendFinalizer, updater::Updater,
        verifier::Verifier,
    },
};
use pczt_ledger::{
    Network as LedgerNetwork,
    apdu::{
        Ins, StatusWord,
        encode::{MAX_DECLARED_ACCOUNT_INDEX, OUTPUT_EXTENSION_USER_ADDRESS, SIGHASH_ALL},
    },
    apply::ApplyError,
    framing::{self, BleFrameSize, Deframer},
    limits::{
        FIRMWARE_PIN, LimitViolation, MIN_VERSION_SPLIT_CHANGE, MIN_VERSION_USER_ADDRESS, Section,
    },
    pairing::{self, DeviceIdentity, PairingError},
    plan::{PlanError, UserAddressRefusal},
    session::{LedgerViolation, PumpStep, SessionError, SessionStatus, Stage, UserAction},
    shape::ShapeError,
    viewing::OtherAccount,
};
use transparent::bundle::{OutPoint, TxOut};
use zcash_address::unified::{self, Encoding as _};
use zcash_client_backend::{
    data_api::{
        AccountBirthday, AccountPurpose, CoinbaseFilter, WalletWrite,
        chain::ChainState,
        testing::{
            AddressType, InitialChainState, TestBuilder, TestState, single_output_change_strategy,
        },
        wallet::{
            ConfirmationsPolicy, create_pczt_from_proposal, input_selection::GreedyInputSelector,
        },
    },
    fees::StandardFeeRule,
    keys::{UnifiedFullViewingKey, UnifiedSpendingKey},
    wallet::{OvkPolicy, WalletTransparentOutput},
    zip321::{Payment, TransactionRequest},
};
use zcash_client_sqlite::{
    AccountUuid,
    testing::{BlockCache, db::TestDbFactory},
};
use zcash_keys::{
    address::TransparentReceiver,
    encoding::AddressCodec as _,
    keys::transparent::{NonHardenedChildIndex, TransparentKeyScope},
};
use zcash_primitives::{block::BlockHash, transaction::builder::BundlePadding};
use zcash_protocol::{
    ShieldedPool,
    consensus::{
        MAIN_NETWORK, NetworkType, NetworkUpgrade, Parameters, TEST_NETWORK, ZIP212_GRACE_PERIOD,
    },
    local_consensus::LocalNetwork,
    value::Zatoshis,
};

use super::{
    account_keys::{
        check_ufvk_device_identity, displayed_transparent_address, displayed_unified_address,
    },
    error::{INVALID_PCZT, Kind, LedgerError, UNPARSED_PCZT},
    handles::Registry,
    session::{
        MIN_LEDGER_APP_VERSION, PreparedSession, SessionRequest, SiblingAccount, app_can_sign,
        new_sign_session, next_step_announces_review, other_accounts,
    },
};

// ---------------------------------------------------------------------------
// Handles and framing
// ---------------------------------------------------------------------------

/// A reply split into BLE frames the way the device sends it comes back whole through a
/// registry-held deframer, and a freed handle is refused rather than reused.
#[test]
fn a_framed_reply_reassembles_through_a_registry_handle() {
    static DEFRAMERS: Registry<Deframer> = Registry::new();

    // A reply longer than one frame: 300 data bytes and `9000`.
    let mut reply = (0..300u16).map(|i| i as u8).collect::<Vec<_>>();
    reply.extend_from_slice(&StatusWord::Ok.to_u16().to_be_bytes());
    let size = BleFrameSize::new(23).expect("a usable frame size");
    let frames = framing::ble_frames(&reply, size).expect("the reply frames");
    assert!(frames.len() > 1, "the reply spans several frames");

    let handle = DEFRAMERS.insert(Deframer::ble()).expect("handle");
    let mut reassembled = None;
    for (i, frame) in frames.iter().enumerate() {
        let out = DEFRAMERS
            .with(handle, |deframer| {
                deframer
                    .push(frame)
                    .map_err(|e| LedgerError::from_framing(&e))
            })
            .expect("every frame is accepted");
        if i + 1 < frames.len() {
            assert!(out.is_none(), "no reply before the last frame");
        } else {
            reassembled = out;
        }
    }
    assert_eq!(reassembled.as_deref(), Some(reply.as_slice()));

    DEFRAMERS.remove(handle);
    assert!(!DEFRAMERS.contains(handle));
    let err = DEFRAMERS
        .with(handle, |_| Ok(()))
        .expect_err("a freed handle is refused");
    assert_eq!(err.kind, Kind::Internal);
}

/// A frame that does not belong to the reply poisons the reassembly, and the refusal maps to a
/// malformed reply.
#[test]
fn a_frame_out_of_sequence_is_a_malformed_reply() {
    let mut reply = vec![0xAB; 64];
    reply.extend_from_slice(&StatusWord::Ok.to_u16().to_be_bytes());
    let frames = framing::ble_frames(&reply, BleFrameSize::new(20).expect("size")).expect("frames");
    let mut deframer = Deframer::ble();
    deframer.push(&frames[0]).expect("frame 0");
    let err = deframer
        .push(&frames[2])
        .expect_err("frame 2 before frame 1");
    let mapped = LedgerError::from_framing(&err);
    assert_eq!(mapped.kind, Kind::MalformedReply);
    assert!(
        deframer.push(&frames[1]).is_err(),
        "the reassembly stays dead"
    );
}

/// The MTU handshake reply's byte 5 is the frame size.
#[test]
fn the_mtu_handshake_reply_names_the_frame_size() {
    let size = framing::parse_ble_mtu_response(&[0x08, 0x00, 0x00, 0x99, 0x01, 153])
        .expect("a real device's reply");
    assert_eq!(size.get(), 153);
    let err = framing::parse_ble_mtu_response(&[0x05, 0, 0, 0, 0, 153]).expect_err("wrong tag");
    assert_eq!(LedgerError::from_framing(&err).kind, Kind::MalformedReply);
}

// ---------------------------------------------------------------------------
// Device identity and error mapping
// ---------------------------------------------------------------------------

/// The key the software device answers the identity probe with.
fn device_secret_key() -> secp256k1::SecretKey {
    secp256k1::SecretKey::from_slice(&[0x5D; 32]).expect("a valid secret key")
}

fn device_public_key() -> secp256k1::PublicKey {
    secp256k1::PublicKey::from_secret_key(
        &secp256k1::Secp256k1::signing_only(),
        &device_secret_key(),
    )
}

fn device_identity() -> DeviceIdentity {
    DeviceIdentity::from_compressed_pubkey(&device_public_key().serialize())
}

/// `pk_len ‖ pk ‖ addr_len ‖ addr ‖ chain_code ‖ 9000`, the shape `handler_get_public_key`
/// replies with.
fn wallet_public_key_reply(key: &secp256k1::PublicKey) -> Vec<u8> {
    let pk = key.serialize_uncompressed();
    let address = b"tmSoftwareDeviceFirstAddress";
    let mut reply = vec![pk.len() as u8];
    reply.extend_from_slice(&pk);
    reply.push(address.len() as u8);
    reply.extend_from_slice(address);
    reply.extend_from_slice(&[0x11; 32]);
    reply.extend_from_slice(&StatusWord::Ok.to_u16().to_be_bytes());
    reply
}

fn firmware_version_reply(version: (u8, u8, u8)) -> Vec<u8> {
    let mut reply = vec![0x38, 0x30, version.0, version.1, version.2, 2, 3, 22];
    reply.extend_from_slice(&StatusWord::Ok.to_u16().to_be_bytes());
    reply
}

fn status_reply(status: StatusWord) -> Vec<u8> {
    status.to_u16().to_be_bytes().to_vec()
}

/// The output extensions `parseFirmwareVersion` reports to Kotlin start where the SDK's
/// `LedgerAppVersion` documents them: the destination-account extension at 3.10.0, the user
/// address extension at 3.11.0.
#[test]
fn the_firmware_version_reply_reports_the_output_extensions_the_app_reads() {
    let (major, minor, patch) = MIN_VERSION_SPLIT_CHANGE;
    assert_eq!(MIN_VERSION_SPLIT_CHANGE, (3, 10, 0));
    assert_eq!(MIN_VERSION_USER_ADDRESS, (3, 11, 0));
    let cases = [
        ((major, minor - 1, patch), false, false),
        (MIN_VERSION_SPLIT_CHANGE, true, false),
        (MIN_VERSION_USER_ADDRESS, true, true),
        (FIRMWARE_PIN, true, true),
    ];
    for (version, account, user_address) in cases {
        let caps = pairing::device_caps(&firmware_version_reply(version)).expect("caps");
        assert_eq!(caps.account_extension(), account, "{version:?}");
        assert_eq!(caps.user_address_extension(), user_address, "{version:?}");
    }
}

/// `LedgerDevice.exportUfvk` loops on `UfvkExportStep.RetrySameApdu` with no cap of its own, so
/// the bound it relies on is the engine's: a `0x6901` refusal is absorbed and the same command
/// handed out again at most `MAX_CMD_NOT_ACCEPTED_RETRIES` times, and the next one fails the export
/// as a device refusal. This pins that behavior of `pczt_ledger`, which the Kotlin loop would spin
/// on forever if it ever went away.
#[test]
fn a_viewing_key_export_gives_up_after_the_engines_refusal_budget() {
    use pczt_ledger::apdu::MAX_CMD_NOT_ACCEPTED_RETRIES;
    use pczt_ledger::pairing::{VkExchange, VkStep};

    let mut export = VkExchange::ufvk(LedgerNetwork::Test, zip32::AccountId::ZERO).expect("export");
    let first = export
        .next_apdu()
        .expect("the export starts with a command");
    let refusal = status_reply(StatusWord::CmdNotAccepted);

    for attempt in 0..MAX_CMD_NOT_ACCEPTED_RETRIES {
        assert!(
            matches!(export.process_response(&refusal), Ok(VkStep::RetrySameApdu)),
            "refusal {attempt} is absorbed and the command is to be resent"
        );
        assert_eq!(
            export.next_apdu().as_deref(),
            Some(first.as_slice()),
            "the resend is the identical command"
        );
    }

    let err = export
        .process_response(&refusal)
        .expect_err("one refusal past the budget ends the export");
    assert_eq!(LedgerError::from_pairing(&err).kind, Kind::DeviceRefused);
    assert!(
        export.next_apdu().is_none(),
        "a failed export hands out nothing more, so the loop cannot continue"
    );
}

#[test]
fn a_device_identity_round_trips_through_its_string_form() {
    let identity = pczt_ledger::pairing::parse_device_identity_response(&wallet_public_key_reply(
        &device_public_key(),
    ))
    .expect("the reply parses");
    assert_eq!(identity, device_identity());
    let encoded = identity.to_string();
    assert!(encoded.starts_with("tpk0-"));
    assert_eq!(DeviceIdentity::parse(&encoded), Ok(identity));

    let upper = encoded.to_uppercase();
    let err = DeviceIdentity::parse(&upper).expect_err("the prefix and hex are case-sensitive");
    let mapped = LedgerError::from_identity(&err);
    assert_eq!(mapped.kind, Kind::InvalidInput);
    assert!(
        !mapped
            .reason
            .as_deref()
            .unwrap_or_default()
            .contains(&upper[5..]),
        "the reason never echoes the input"
    );
}

/// The mapping keeps device identities out of the reason and carries the verdicts the Kotlin
/// layer switches on.
#[test]
fn session_errors_map_to_structured_kinds() {
    let other = DeviceIdentity::from_compressed_pubkey(
        &secp256k1::PublicKey::from_secret_key(
            &secp256k1::Secp256k1::signing_only(),
            &secp256k1::SecretKey::from_slice(&[0x42; 32]).expect("key"),
        )
        .serialize(),
    );
    let mismatch = LedgerError::from_session(
        &SessionError::DeviceMismatch {
            expected: device_identity(),
            found: other,
        },
        false,
    );
    assert_eq!(mismatch.kind, Kind::DeviceMismatch);
    let reason = mismatch.reason.expect("a reason");
    assert!(!reason.contains("tpk0-"), "no identity in the reason");
    assert!(!reason.contains(&device_identity().to_string()[5..]));

    let rejected = LedgerError::from_session(
        &SessionError::UserRejected {
            stage: Stage::Streaming,
        },
        true,
    );
    assert_eq!(rejected.kind, Kind::UserRejected);
    assert!(rejected.restartable);

    let bad_state = LedgerError::from_session(
        &SessionError::Device {
            stage: Stage::SigningOrchard,
            status: StatusWord::BadState,
        },
        true,
    );
    assert_eq!(bad_state.kind, Kind::DeviceRefused);
    assert_eq!(bad_state.status_word, Some(0xB007));
    assert!(bad_state.transient);

    let incorrect = LedgerError::from_session(
        &SessionError::Device {
            stage: Stage::Streaming,
            status: StatusWord::IncorrectData,
        },
        false,
    );
    assert!(!incorrect.transient);
    assert!(!incorrect.restartable);

    let wrong_app = LedgerError::from_session(
        &SessionError::WrongApp {
            status: StatusWord::ClaNotSupported,
        },
        false,
    );
    assert_eq!(wrong_app.kind, Kind::WrongApp);
    assert_eq!(wrong_app.status_word, Some(0x6E00));

    assert_eq!(
        LedgerError::from_session(&SessionError::Parse("garbage".into()), false).kind,
        Kind::InvalidInput
    );

    for too_old in [
        LimitViolation::PcztUnsupported {
            version: (3, 3, 0),
            required: (3, 4, 0),
        },
        LimitViolation::IronwoodUnsupported {
            version: (3, 9, 3),
            required: (3, 10, 0),
        },
    ] {
        let mapped = LedgerError::from_session(
            &SessionError::Validation(vec![LedgerViolation::Limit(too_old.clone())]),
            false,
        );
        assert_eq!(mapped.kind, Kind::AppTooOld, "{too_old:?}");
    }
}

/// Every app from the 3.12.0 floor reviews a hashed memo, so a memo the device would hash is never
/// the app's age: updating cannot help, and the refusal is `TransactionNotSignable`.
#[test]
fn a_memo_the_device_would_hash_is_not_signable_rather_than_app_too_old() {
    let mapped = LedgerError::from_session(
        &SessionError::Validation(vec![LedgerViolation::Limit(
            LimitViolation::HashedMemoUnsupported {
                section: Section::Orchard,
                index: 0,
            },
        )]),
        false,
    );
    assert_eq!(mapped.kind, Kind::TransactionNotSignable);
}

fn zero_valued_output_not_reviewed() -> LedgerViolation {
    LedgerViolation::Limit(LimitViolation::ZeroValuedOutputNotReviewed {
        section: Section::Ironwood,
        index: 0,
    })
}

/// A zero-valued output to another address goes unreviewed on every app the SDK accepts, so its
/// refusal is `TransactionNotSignable`, even beside an output a newer app could review: updating
/// the app would not make the transaction signable. A refused user address still comes first.
#[test]
fn a_zero_valued_output_to_another_address_is_not_signable() {
    assert_eq!(
        validation_kind_of(vec![zero_valued_output_not_reviewed()]),
        Kind::TransactionNotSignable
    );
    assert_eq!(
        validation_kind_of(vec![
            unsupported_extension(),
            zero_valued_output_not_reviewed()
        ]),
        Kind::TransactionNotSignable
    );
    assert_eq!(
        validation_kind_of(vec![
            zero_valued_output_not_reviewed(),
            user_address_refused()
        ]),
        Kind::UserAddressRefused
    );
}

/// Only a refusal made entirely of app-age violations is `AppTooOld`: if the plan also breaks a
/// rule an app update does not lift, updating the app would not make it signable.
#[test]
fn only_app_age_violations_map_to_app_too_old() {
    let ironwood_unsupported = LedgerViolation::Limit(LimitViolation::IronwoodUnsupported {
        version: (3, 9, 3),
        required: (3, 10, 0),
    });
    let pczt_unsupported = LedgerViolation::Limit(LimitViolation::PcztUnsupported {
        version: (3, 3, 0),
        required: (3, 4, 0),
    });
    let map = |violations: Vec<LedgerViolation>| {
        LedgerError::from_session(&SessionError::Validation(violations), false).kind
    };

    assert_eq!(
        map(vec![ironwood_unsupported.clone(), pczt_unsupported]),
        Kind::AppTooOld,
        "only app-age violations"
    );
    assert_eq!(
        map(vec![LedgerViolation::SaplingPresent, ironwood_unsupported]),
        Kind::TransactionNotSignable,
        "an app-age violation alongside a shape violation"
    );
    assert_eq!(
        map(vec![LedgerViolation::SaplingPresent]),
        Kind::TransactionNotSignable,
        "only a shape violation"
    );
    assert_eq!(
        map(vec![]),
        Kind::TransactionNotSignable,
        "no violations at all"
    );
}

fn unsupported_extension() -> LedgerViolation {
    LedgerViolation::Limit(LimitViolation::OutputExtensionUnsupported {
        section: Section::Orchard,
        index: 1,
        tag: OUTPUT_EXTENSION_USER_ADDRESS,
        version: MIN_VERSION_SPLIT_CHANGE,
    })
}

fn unreadable_declared() -> LedgerViolation {
    LedgerViolation::Limit(LimitViolation::DeclaredOutputUnreadable {
        section: Section::Orchard,
        index: 0,
    })
}

fn too_many_declared() -> LedgerViolation {
    LedgerViolation::Limit(LimitViolation::TooManyDeclaredAccounts { got: 5, max: 4 })
}

fn user_address_refused() -> LedgerViolation {
    LedgerViolation::Plan(PlanError::UserAddressRefused {
        section: Section::Orchard,
        index: 0,
        reason: UserAddressRefusal::MissingPaidReceiver,
    })
}

fn validation_kind_of(violations: Vec<LedgerViolation>) -> Kind {
    LedgerError::from_session(&SessionError::Validation(violations), false).kind
}

/// Value entering the Orchard pool under a branch that closes it to deposits is a transaction the
/// device cannot sign, whatever app is connected: it has to be built again, so it is
/// `TransactionNotSignable` alone, and it keeps an app-age violation beside it from reading as
/// `AppTooOld`.
#[test]
fn an_orchard_deposit_where_the_branch_closes_the_pool_is_not_signable() {
    use zcash_protocol::consensus::BranchId;

    for branch in [BranchId::Nu6_3, BranchId::Nu7, BranchId::Nu8] {
        let closed = LedgerViolation::Limit(LimitViolation::OrchardPoolClosedToDeposits { branch });
        assert_eq!(
            validation_kind_of(vec![closed.clone()]),
            Kind::TransactionNotSignable,
            "{branch:?}"
        );
        let too_old = LedgerViolation::Limit(LimitViolation::PcztUnsupported {
            version: (3, 3, 0),
            required: (3, 4, 0),
        });
        assert_eq!(
            validation_kind_of(vec![too_old, closed]),
            Kind::TransactionNotSignable,
            "{branch:?}"
        );
    }
}

/// An output the connected app cannot review — one carrying an output extension the app does not
/// read, one paying another account of the device that only a newer app is told about, or more
/// declared accounts than the app takes — has a kind of its own, alone or beside a shape
/// violation. It is not restartable, and its reason names outputs, not addresses.
#[test]
fn an_output_the_app_cannot_review_maps_to_its_own_kind() {
    for violation in [
        unsupported_extension(),
        unreadable_declared(),
        too_many_declared(),
    ] {
        let mapped =
            LedgerError::from_session(&SessionError::Validation(vec![violation.clone()]), false);
        assert_eq!(mapped.kind, Kind::OutputNotReviewable, "{violation:?}");
        assert!(!mapped.restartable);
        assert!(mapped.reason.is_some());
    }
    assert_eq!(
        validation_kind_of(vec![
            unsupported_extension(),
            unreadable_declared(),
            too_many_declared()
        ]),
        Kind::OutputNotReviewable
    );
    assert_eq!(
        validation_kind_of(vec![LedgerViolation::SaplingPresent, unreadable_declared()]),
        Kind::OutputNotReviewable,
        "beside a shape violation"
    );
}

/// The precedence the swift SDK classifies a refusal with: an app too old to sign at all, then a
/// refused user address, then an output the app cannot review, then a sibling that is the account
/// being spent, then anything else.
#[test]
fn a_refusal_is_classified_by_its_most_actionable_violation() {
    let ironwood_unsupported = LedgerViolation::Limit(LimitViolation::IronwoodUnsupported {
        version: (3, 9, 3),
        required: (3, 10, 0),
    });
    let pczt_unsupported = LedgerViolation::Limit(LimitViolation::PcztUnsupported {
        version: (3, 3, 0),
        required: (3, 4, 0),
    });
    let declared_is_spent = LedgerViolation::Plan(PlanError::DeclaredAccountIsSpent {
        section: Section::Orchard,
        index: 0,
        account: zip32::AccountId::ZERO,
    });

    // Updating the app is all that stands in the way: the age wins over the unreviewable output.
    assert_eq!(
        validation_kind_of(vec![pczt_unsupported.clone(), unsupported_extension()]),
        Kind::AppTooOld
    );
    assert_eq!(
        validation_kind_of(vec![ironwood_unsupported, too_many_declared()]),
        Kind::AppTooOld
    );
    // A refused user address wins over everything an app update would not fix.
    assert_eq!(
        validation_kind_of(vec![pczt_unsupported, user_address_refused()]),
        Kind::UserAddressRefused
    );
    assert_eq!(
        validation_kind_of(vec![unreadable_declared(), user_address_refused()]),
        Kind::UserAddressRefused
    );
    assert_eq!(
        validation_kind_of(vec![declared_is_spent.clone(), unreadable_declared()]),
        Kind::OutputNotReviewable
    );
    assert_eq!(
        validation_kind_of(vec![declared_is_spent.clone()]),
        Kind::InvalidInput,
        "the spent account was passed as one of its own siblings"
    );
    assert_eq!(
        validation_kind_of(vec![declared_is_spent, LedgerViolation::SaplingPresent]),
        Kind::InvalidInput
    );
}

/// A user address that is not the address being paid has a kind of its own, whatever the refusal
/// reason and whatever else the plan breaks, and its reason names the output, not an address.
#[test]
fn a_refused_user_address_maps_to_its_own_kind() {
    let refused = |reason: UserAddressRefusal| {
        LedgerViolation::Plan(PlanError::UserAddressRefused {
            section: Section::Orchard,
            index: 0,
            reason,
        })
    };
    for reason in [
        UserAddressRefusal::MissingPaidReceiver,
        UserAddressRefusal::NotAnAddress,
        UserAddressRefusal::WrongNetwork {
            expected: NetworkType::Main,
            actual: NetworkType::Test,
        },
        UserAddressRefusal::UnknownNetwork,
    ] {
        let mapped = LedgerError::from_session(
            &SessionError::Validation(vec![refused(reason.clone())]),
            false,
        );
        assert_eq!(mapped.kind, Kind::UserAddressRefused, "{reason:?}");
        assert!(!mapped.restartable);
        let text = mapped.reason.expect("a reason");
        assert!(
            text.contains("records the address the user entered"),
            "{text}"
        );
    }

    assert_eq!(
        validation_kind_of(vec![
            LedgerViolation::SaplingPresent,
            user_address_refused()
        ]),
        Kind::UserAddressRefused
    );
}

#[test]
fn pairing_errors_map_to_structured_kinds() {
    let not_accepted = LedgerError::from_pairing(&PairingError::CmdNotAccepted);
    assert_eq!(not_accepted.kind, Kind::CmdNotAccepted);
    assert_eq!(not_accepted.status_word, Some(0x6901));

    let budget = LedgerError::from_pairing(&PairingError::DerivationBudgetExhausted);
    assert_eq!(budget.kind, Kind::DerivationBudgetExhausted);

    let rejected = LedgerError::from_pairing(&PairingError::UserRejected);
    assert_eq!(rejected.kind, Kind::UserRejected);

    // The decode message is `zcash_address`'s and is not passed through.
    let secret_looking = "uviewtest1qqqqsecret";
    let key = LedgerError::from_pairing(&PairingError::UnifiedViewingKey(secret_looking.into()));
    assert_eq!(key.kind, Kind::MalformedReply);
    assert!(!key.reason.expect("a reason").contains(secret_looking));

    let locked = LedgerError::from_pairing(&PairingError::Device {
        status: StatusWord::DeviceLocked,
    });
    assert_eq!(locked.kind, Kind::DeviceRefused);
    assert!(locked.transient && locked.restartable);
}

/// A `0x6985` from the device is a user rejection, as the one-shot parsers and the session both
/// see it.
#[test]
fn a_deny_status_word_is_a_user_rejection() {
    let deny = status_reply(StatusWord::Deny);
    let err = pczt_ledger::pairing::parse_device_identity_response(&deny).expect_err("denied");
    assert_eq!(LedgerError::from_pairing(&err).kind, Kind::UserRejected);
    let err = pczt_ledger::pairing::parse_unified_address(&deny, LedgerNetwork::Test)
        .expect_err("denied");
    assert_eq!(LedgerError::from_pairing(&err).kind, Kind::UserRejected);
}

// ---------------------------------------------------------------------------
// The device's answers against the account's viewing key
// ---------------------------------------------------------------------------

/// The seed of the device the account-key checks run against.
const PAIRING_SEED: [u8; 32] = [0x3C; 32];

fn pairing_usk(seed: &[u8; 32], account: zip32::AccountId) -> UnifiedSpendingKey {
    UnifiedSpendingKey::from_seed(&TEST_NETWORK, seed, account).expect("a spending key")
}

/// The UFVK the Zcash app exports for `usk`'s account, built the way `handler_get_vk` builds it:
/// an Orchard item and, when `with_p2pkh`, a P2PKH item, in a revision 0 container.
fn exported_ufvk(usk: &UnifiedSpendingKey, with_p2pkh: bool) -> String {
    let ufvk = usk.to_unified_full_viewing_key();
    let mut items = vec![unified::Uitem::Data(unified::Fvk::Orchard(
        ufvk.orchard().expect("an Orchard key").to_bytes(),
    ))];
    if with_p2pkh {
        let p2pkh: [u8; 65] = ufvk
            .p2pkh()
            .expect("a transparent key")
            .serialize()
            .try_into()
            .expect("65 bytes");
        items.push(unified::Uitem::Data(unified::Fvk::P2pkh(p2pkh)));
    }
    unified::Ufvk::try_from_items(pczt_ledger::pairing::DEVICE_UNIFIED_REVISION, items)
        .expect("a valid container")
        .encode(&TEST_NETWORK.network_type())
}

/// A UFVK of `usk`'s account in a `revision` container with `items`, encoded for `network`.
fn ufvk_with_items<P: Parameters>(
    network: &P,
    revision: unified::Revision,
    items: Vec<unified::Fvk>,
) -> String {
    unified::Ufvk::try_from_items(
        revision,
        items.into_iter().map(unified::Uitem::Data).collect(),
    )
    .expect("a valid container")
    .encode(&network.network_type())
}

fn orchard_item(usk: &UnifiedSpendingKey) -> unified::Fvk {
    unified::Fvk::Orchard(
        usk.to_unified_full_viewing_key()
            .orchard()
            .expect("an Orchard key")
            .to_bytes(),
    )
}

fn p2pkh_bytes(usk: &UnifiedSpendingKey) -> [u8; 65] {
    usk.to_unified_full_viewing_key()
        .p2pkh()
        .expect("a transparent key")
        .serialize()
        .try_into()
        .expect("65 bytes")
}

fn p2pkh_item(usk: &UnifiedSpendingKey) -> unified::Fvk {
    unified::Fvk::P2pkh(p2pkh_bytes(usk))
}

fn sapling_item(usk: &UnifiedSpendingKey) -> unified::Fvk {
    unified::Fvk::Sapling(
        usk.to_unified_full_viewing_key()
            .sapling()
            .expect("a Sapling key")
            .to_bytes(),
    )
}

/// A ZIP 48 P2SH item, a 1-of-1 policy over `usk`'s transparent account key, laid out as ZIP 316
/// revision 2 defines it: the descriptor template and the key information, each after its
/// CompactSize length.
fn p2sh_item(usk: &UnifiedSpendingKey) -> unified::Fvk {
    let template = b"sh(sortedmulti(1,@0/**))";
    let mut payload = vec![u8::try_from(template.len()).expect("a short template")];
    payload.extend_from_slice(template);
    payload.push(1);
    payload.extend_from_slice(&p2pkh_bytes(usk));
    unified::Fvk::P2sh(payload)
}

/// The identity a device holding `seed` answers the identity probe with: the secret key at
/// `m/44'/1'/0'/0/0`, derived from the seed, put in a `GET_WALLET_PUBLIC_KEY` reply and parsed the
/// way pairing parses it. This route uses no viewing key.
fn probed_identity(seed: &[u8; 32]) -> DeviceIdentity {
    let secret = pairing_usk(seed, zip32::AccountId::ZERO)
        .transparent()
        .expect("a transparent key")
        .derive_external_secret_key(NonHardenedChildIndex::ZERO)
        .expect("a secret key");
    let secret =
        secp256k1::SecretKey::from_slice(&secret.to_secret_bytes()).expect("a valid secret key");
    let public =
        secp256k1::PublicKey::from_secret_key(&secp256k1::Secp256k1::signing_only(), &secret);
    pczt_ledger::pairing::parse_device_identity_response(&wallet_public_key_reply(&public))
        .expect("the reply parses")
}

/// The identity a device holding [`PAIRING_SEED`] answers on testnet, computed once through
/// [`probed_identity`] and pinned, so a change to how either side derives it fails here.
const PAIRING_SEED_TESTNET_IDENTITY: &str =
    "tpk0-b4a1180c3fadd98030a1da376059b394b5fac9c6970abe1d4ff98a7ccd0445c9";

#[test]
fn an_account_0_ufvk_derives_the_identity_of_the_device_that_exported_it() {
    let identity = probed_identity(&PAIRING_SEED);
    assert_eq!(identity.to_string(), PAIRING_SEED_TESTNET_IDENTITY);

    let ufvk = exported_ufvk(&pairing_usk(&PAIRING_SEED, zip32::AccountId::ZERO), true);
    assert_eq!(
        check_ufvk_device_identity(&TEST_NETWORK, &ufvk, PAIRING_SEED_TESTNET_IDENTITY),
        Ok(())
    );
}

#[test]
fn a_ufvk_of_another_device_is_a_device_mismatch() {
    let identity = probed_identity(&PAIRING_SEED).to_string();
    let other = exported_ufvk(&pairing_usk(&[0x3D; 32], zip32::AccountId::ZERO), true);

    let err = check_ufvk_device_identity(&TEST_NETWORK, &other, &identity)
        .expect_err("another device's key");
    assert_eq!(err.kind, Kind::DeviceMismatch);
    let reason = err.reason.expect("a reason");
    assert!(
        !reason.contains(&identity[5..]),
        "the reason never echoes the identity"
    );
    assert!(!reason.contains(&other), "the reason never echoes the key");
}

/// The identity path is in account 0, so the same device's key for another account never binds.
#[test]
fn a_ufvk_of_another_account_never_matches_the_identity() {
    let identity = probed_identity(&PAIRING_SEED).to_string();
    let account_1 = exported_ufvk(
        &pairing_usk(
            &PAIRING_SEED,
            zip32::AccountId::try_from(1).expect("account 1"),
        ),
        true,
    );

    let err = check_ufvk_device_identity(&TEST_NETWORK, &account_1, &identity)
        .expect_err("account 1 carries no key on the identity path");
    assert_eq!(err.kind, Kind::DeviceMismatch);
}

/// The Zcash app always exports a P2PKH item, so a key without one is refused rather than
/// accepted unchecked.
#[test]
fn a_ufvk_without_a_transparent_component_is_refused() {
    let identity = probed_identity(&PAIRING_SEED).to_string();
    let orchard_only = exported_ufvk(&pairing_usk(&PAIRING_SEED, zip32::AccountId::ZERO), false);

    let err = check_ufvk_device_identity(&TEST_NETWORK, &orchard_only, &identity)
        .expect_err("no transparent component");
    assert_eq!(err.kind, Kind::MalformedReply);
}

#[test]
fn an_undecodable_ufvk_or_identity_is_refused() {
    let identity = probed_identity(&PAIRING_SEED).to_string();
    let ufvk = exported_ufvk(&pairing_usk(&PAIRING_SEED, zip32::AccountId::ZERO), true);

    let err = check_ufvk_device_identity(&TEST_NETWORK, "uviewtest1garbage", &identity)
        .expect_err("not a key");
    assert_eq!(err.kind, Kind::MalformedReply);
    assert!(!err.reason.expect("a reason").contains("garbage"));

    let err = check_ufvk_device_identity(&MAIN_NETWORK, &ufvk, &identity)
        .expect_err("a testnet key on mainnet");
    assert_eq!(err.kind, Kind::MalformedReply);

    let err = check_ufvk_device_identity(&TEST_NETWORK, &ufvk, "tpk0-nothex")
        .expect_err("not an identity");
    assert_eq!(err.kind, Kind::InvalidInput);
}

/// The reply the Zcash app sends to `GET_SHIELD_ADDR` for `usk`'s account, built the way
/// `handler_get_shielded_addr` builds it, from the Orchard spending key rather than a viewing key.
fn shielded_address_reply(usk: &UnifiedSpendingKey) -> Vec<u8> {
    let receiver = orchard::keys::FullViewingKey::from(usk.orchard().expect("an Orchard key"))
        .address_at(0u32, orchard::keys::Scope::External)
        .to_raw_address_bytes();
    let address = unified::Address::try_from_items(
        unified::Revision::R0,
        vec![unified::Uitem::Data(unified::Receiver::Orchard(receiver))],
    )
    .expect("a valid container")
    .encode(&TEST_NETWORK.network_type());
    let mut reply = u16::try_from(address.len())
        .expect("short")
        .to_be_bytes()
        .to_vec();
    reply.extend_from_slice(address.as_bytes());
    reply.extend_from_slice(&StatusWord::Ok.to_u16().to_be_bytes());
    reply
}

/// The address string the SDK hands Kotlin for a `GET_SHIELD_ADDR` reply, as
/// `parseUnifiedAddressNative` produces it.
fn parsed_shielded_address(reply: &[u8]) -> String {
    pczt_ledger::pairing::parse_unified_address(reply, LedgerNetwork::Test)
        .expect("the reply parses")
        .encode(&TEST_NETWORK.network_type())
}

#[test]
fn the_displayed_address_is_the_one_the_device_replies_with() {
    let usk = pairing_usk(&PAIRING_SEED, zip32::AccountId::ZERO);
    let ufvk = exported_ufvk(&usk, true);

    let displayed = displayed_unified_address(&TEST_NETWORK, &ufvk).expect("an address");

    assert_eq!(
        displayed,
        parsed_shielded_address(&shielded_address_reply(&usk))
    );
    let (network, revision, address) = unified::Address::decode(&displayed).expect("decodes");
    assert_eq!(network, TEST_NETWORK.network_type());
    assert_eq!(revision, unified::Revision::R0);
    assert!(matches!(
        unified::Container::items(&address).as_slice(),
        [unified::Receiver::Orchard(_)]
    ));
}

/// The address depends only on the Orchard item, so a key without a transparent component gives
/// the same address, and another account or device gives another one.
#[test]
fn the_displayed_address_differs_for_another_account_or_device() {
    let usk = pairing_usk(&PAIRING_SEED, zip32::AccountId::ZERO);
    let displayed =
        displayed_unified_address(&TEST_NETWORK, &exported_ufvk(&usk, true)).expect("an address");
    assert_eq!(
        displayed_unified_address(&TEST_NETWORK, &exported_ufvk(&usk, false)),
        Ok(displayed.clone())
    );

    let other_device = pairing_usk(&[0x3D; 32], zip32::AccountId::ZERO);
    assert_ne!(
        displayed,
        parsed_shielded_address(&shielded_address_reply(&other_device))
    );
    let account_1 = pairing_usk(
        &PAIRING_SEED,
        zip32::AccountId::try_from(1).expect("account 1"),
    );
    assert_ne!(
        displayed,
        parsed_shielded_address(&shielded_address_reply(&account_1))
    );
}

#[test]
fn the_displayed_address_needs_an_orchard_key_for_the_network() {
    let usk = pairing_usk(&PAIRING_SEED, zip32::AccountId::ZERO);
    let err = displayed_unified_address(&MAIN_NETWORK, &exported_ufvk(&usk, true))
        .expect_err("a testnet key on mainnet");
    assert_eq!(err.kind, Kind::InvalidInput);

    let p2pkh: [u8; 65] = usk
        .to_unified_full_viewing_key()
        .p2pkh()
        .expect("a transparent key")
        .serialize()
        .try_into()
        .expect("65 bytes");
    // Revision 0 forbids a transparent-only container; revision 2 allows it.
    let transparent_only = unified::Ufvk::try_from_items(
        unified::Revision::R2,
        vec![unified::Uitem::Data(unified::Fvk::P2pkh(p2pkh))],
    )
    .expect("a valid container")
    .encode(&TEST_NETWORK.network_type());
    let err =
        displayed_unified_address(&TEST_NETWORK, &transparent_only).expect_err("no Orchard key");
    assert_eq!(err.kind, Kind::InvalidInput);

    let err = displayed_unified_address(&TEST_NETWORK, "uviewtest1garbage").expect_err("not a key");
    assert_eq!(err.kind, Kind::InvalidInput);
}

/// A known vector, shared with `TransparentTest` in the SDK's instrumented tests: the external
/// P2PKH address at index 0 of account 0 for this phrase.
const TRANSPARENT_VECTOR_PHRASE: &str = "deputy visa gentle among clean scout farm drive comfort patch \
     skin salt ranch cool ramp warrior drink narrow normal lunch behind salt deal person";
const TRANSPARENT_VECTOR_MAINNET: &str = "t1PKtYdJJHhc3Pxowmznkg7vdTwnhEsCvR4";
const TRANSPARENT_VECTOR_TESTNET: &str = "tm9v3KTsjXK8XWSqiwFjic6Vda6eHY9Mjjq";

#[test]
fn the_displayed_transparent_address_matches_a_known_vector() {
    let seed = bip0039::Mnemonic::<bip0039::English>::from_phrase(TRANSPARENT_VECTOR_PHRASE)
        .expect("a valid phrase")
        .to_seed("");
    // The key as the Zcash app exports it: an Orchard item and a P2PKH item.
    let main_usk = UnifiedSpendingKey::from_seed(&MAIN_NETWORK, &seed, zip32::AccountId::ZERO)
        .expect("a spending key");
    let test_usk = UnifiedSpendingKey::from_seed(&TEST_NETWORK, &seed, zip32::AccountId::ZERO)
        .expect("a spending key");
    let mainnet = ufvk_with_items(
        &MAIN_NETWORK,
        pczt_ledger::pairing::DEVICE_UNIFIED_REVISION,
        vec![orchard_item(&main_usk), p2pkh_item(&main_usk)],
    );
    let testnet = ufvk_with_items(
        &TEST_NETWORK,
        pczt_ledger::pairing::DEVICE_UNIFIED_REVISION,
        vec![orchard_item(&test_usk), p2pkh_item(&test_usk)],
    );

    assert_eq!(
        displayed_transparent_address(&MAIN_NETWORK, &mainnet),
        Ok(TRANSPARENT_VECTOR_MAINNET.to_owned())
    );
    assert_eq!(
        displayed_transparent_address(&TEST_NETWORK, &testnet),
        Ok(TRANSPARENT_VECTOR_TESTNET.to_owned())
    );
}

/// For a key without a Sapling item, as the Zcash app exports it, the default unified address is at
/// diversifier index 0, so its transparent receiver is the one at index 0: the same address.
#[test]
fn the_displayed_transparent_address_is_the_default_address_receiver_for_a_key_without_sapling() {
    for account in [0u32, 1, 7] {
        let usk = pairing_usk(
            &PAIRING_SEED,
            zip32::AccountId::try_from(account).expect("an account"),
        );
        let exported = exported_ufvk(&usk, true);
        let decoded = UnifiedFullViewingKey::decode(&TEST_NETWORK, &exported).expect("decodes");
        assert!(decoded.sapling().is_none());
        let (default_address, index) = decoded
            .default_address(zcash_client_backend::keys::UnifiedAddressRequest::AllAvailableKeys)
            .expect("a default address");
        assert_eq!(u128::from(index), 0, "account {account}");
        let receiver = default_address
            .transparent()
            .and_then(|receiver| receiver.legacy())
            .expect("a transparent receiver")
            .encode(&TEST_NETWORK);

        assert_eq!(
            displayed_transparent_address(&TEST_NETWORK, &exported),
            Ok(receiver),
            "account {account}"
        );
    }
}

/// The address hashes the key at external index 0, the key the identity check reads for account 0.
#[test]
fn the_displayed_transparent_address_hashes_the_external_key_at_index_0() {
    let usk = pairing_usk(&PAIRING_SEED, zip32::AccountId::ZERO);
    let pubkey = usk
        .to_unified_full_viewing_key()
        .p2pkh()
        .expect("a transparent key")
        .derive_address_pubkey(TransparentKeyScope::EXTERNAL, NonHardenedChildIndex::ZERO)
        .expect("a key");

    assert_eq!(
        displayed_transparent_address(&TEST_NETWORK, &exported_ufvk(&usk, true)),
        Ok(transparent::address::TransparentAddress::from_pubkey(&pubkey).encode(&TEST_NETWORK))
    );
}

#[test]
fn the_displayed_transparent_address_differs_for_another_account_or_device() {
    let address = |seed: &[u8; 32], account: u32| {
        let usk = pairing_usk(
            seed,
            zip32::AccountId::try_from(account).expect("an account"),
        );
        displayed_transparent_address(&TEST_NETWORK, &exported_ufvk(&usk, true))
            .expect("an address")
    };

    let account_0 = address(&PAIRING_SEED, 0);
    assert_ne!(account_0, address(&PAIRING_SEED, 1));
    assert_ne!(account_0, address(&[0x3D; 32], 0));
}

/// The Zcash app always exports exactly an Orchard item and a P2PKH item. Any other shape is
/// refused, so that a key with an item added, swapped in or left out on the way is never shown in
/// part. Each refused key decodes as a UFVK, so the shape is what refuses it.
#[test]
fn only_a_key_shaped_as_the_app_exports_it_has_a_displayed_transparent_address() {
    let usk = pairing_usk(&PAIRING_SEED, zip32::AccountId::ZERO);
    let other = pairing_usk(&[0x3D; 32], zip32::AccountId::ZERO);
    let r0 = pczt_ledger::pairing::DEVICE_UNIFIED_REVISION;
    let r2 = unified::Revision::R2;

    let app_shaped = ufvk_with_items(
        &TEST_NETWORK,
        r0,
        vec![orchard_item(&usk), p2pkh_item(&usk)],
    );
    assert!(displayed_transparent_address(&TEST_NETWORK, &app_shaped).is_ok());
    // In another container revision the same two items are still the app's shape.
    let app_shaped_r2 = ufvk_with_items(
        &TEST_NETWORK,
        r2,
        vec![orchard_item(&usk), p2pkh_item(&usk)],
    );
    assert!(displayed_transparent_address(&TEST_NETWORK, &app_shaped_r2).is_ok());

    let refused = [
        (
            "an added Sapling item",
            ufvk_with_items(
                &TEST_NETWORK,
                r0,
                vec![orchard_item(&usk), sapling_item(&usk), p2pkh_item(&usk)],
            ),
        ),
        (
            "no P2PKH item",
            ufvk_with_items(&TEST_NETWORK, r0, vec![orchard_item(&usk)]),
        ),
        (
            "a Sapling item in place of the P2PKH item",
            ufvk_with_items(
                &TEST_NETWORK,
                r0,
                vec![orchard_item(&usk), sapling_item(&usk)],
            ),
        ),
        (
            "no Orchard item",
            ufvk_with_items(
                &TEST_NETWORK,
                r0,
                vec![sapling_item(&usk), p2pkh_item(&usk)],
            ),
        ),
        (
            "an unknown item",
            ufvk_with_items(
                &TEST_NETWORK,
                r0,
                vec![
                    orchard_item(&usk),
                    p2pkh_item(&usk),
                    unified::Fvk::Unknown {
                        typecode: 0x30,
                        data: vec![0x5A; 32],
                    },
                ],
            ),
        ),
        (
            // A container never holds both a P2PKH and a P2SH item, so P2SH can only replace it.
            "a P2SH item in place of the P2PKH item",
            ufvk_with_items(
                &TEST_NETWORK,
                r2,
                vec![orchard_item(&usk), p2sh_item(&other)],
            ),
        ),
    ];
    for (shape, ufvk) in refused {
        assert!(
            UnifiedFullViewingKey::decode(&TEST_NETWORK, &ufvk).is_ok(),
            "{shape}: decodes as a UFVK"
        );
        let err = displayed_transparent_address(&TEST_NETWORK, &ufvk)
            .expect_err(&format!("{shape}: refused"));
        assert_eq!(err.kind, Kind::InvalidInput, "{shape}");
    }
}

#[test]
fn the_displayed_transparent_address_needs_a_key_for_the_network() {
    let usk = pairing_usk(&PAIRING_SEED, zip32::AccountId::ZERO);
    let err = displayed_transparent_address(&MAIN_NETWORK, &exported_ufvk(&usk, true))
        .expect_err("a testnet key on mainnet");
    assert_eq!(err.kind, Kind::InvalidInput);

    let err =
        displayed_transparent_address(&TEST_NETWORK, "uviewtest1garbage").expect_err("not a key");
    assert_eq!(err.kind, Kind::InvalidInput);
}

// ---------------------------------------------------------------------------
// Signing sessions over a real wallet database
// ---------------------------------------------------------------------------

type TestWallet = TestState<BlockCache, zcash_client_sqlite::testing::db::TestDb, LocalNetwork>;

/// The seed whose keys the software device holds.
const DEVICE_SEED: [u8; 32] = [7; 32];

/// A wallet holding one account imported from the device's UFVK, the way a Ledger pairing
/// imports it: no ZIP 32 derivation, key source `"ledger"` unless [`tagged_wallet`] says otherwise.
struct LedgerWallet {
    st: TestWallet,
    account: AccountUuid,
    usk: UnifiedSpendingKey,
    birthday: AccountBirthday,
}

fn ledger_wallet() -> LedgerWallet {
    tagged_wallet(Some("ledger"))
}

/// A [`LedgerWallet`] whose account is imported under `key_source` instead of `"ledger"`.
fn tagged_wallet(key_source: Option<&str>) -> LedgerWallet {
    wallet_on(TestBuilder::<(), ()>::DEFAULT_NETWORK, key_source)
}

/// The test chain with every upgrade through NU8 active from height 100,000, so a transaction
/// built past the wallet's birthday is built for the NU8 consensus branch.
fn nu8_network() -> LocalNetwork {
    let default = TestBuilder::<(), ()>::DEFAULT_NETWORK;
    let at = default
        .activation_height(NetworkUpgrade::Nu5)
        .expect("the default test network activates NU5");
    default
        .activating_through(NetworkUpgrade::Nu8, at)
        .expect("NU6 through NU8 activate at the NU5 height")
}

/// A [`LedgerWallet`] on `network`, its account imported under `key_source`.
fn wallet_on(network: LocalNetwork, key_source: Option<&str>) -> LedgerWallet {
    // Past Canopy's ZIP 212 grace period, so the Sapling fixture can be built as a PCZT at all,
    // and past NU5, so Orchard notes can be received; the upstream `pczt_single_step` test sets
    // its chain up the same way.
    let mut chain_state = None;
    let mut st = TestBuilder::new()
        .with_network(network)
        .with_data_store_factory(TestDbFactory::default())
        .with_block_cache(BlockCache::new())
        .with_initial_chain_state(|_, network| {
            let birthday_height = std::cmp::max(
                network
                    .activation_height(NetworkUpgrade::Nu5)
                    .expect("NU5 is active"),
                network
                    .activation_height(NetworkUpgrade::Canopy)
                    .expect("Canopy is active")
                    + ZIP212_GRACE_PERIOD,
            );
            let state = ChainState::new(
                birthday_height - 1,
                BlockHash([5; 32]),
                Frontier::empty(),
                Frontier::empty(),
                Frontier::empty(),
            );
            chain_state = Some(state.clone());
            InitialChainState {
                chain_state: state,
                prior_sapling_roots: vec![],
                prior_orchard_roots: vec![],
            }
        })
        .build();
    let usk = UnifiedSpendingKey::from_seed(st.network(), &DEVICE_SEED, zip32::AccountId::ZERO)
        .expect("a spending key");
    let ufvk = usk.to_unified_full_viewing_key();
    let birthday =
        AccountBirthday::from_parts(chain_state.expect("the chain state was built"), None);
    let account = st
        .wallet_mut()
        .import_account_ufvk(
            "Ledger",
            &ufvk,
            &birthday,
            AccountPurpose::Spending { derivation: None },
            key_source,
        )
        .expect("the UFVK imports");
    let account = zcash_client_backend::data_api::Account::id(&account);
    LedgerWallet {
        st,
        account,
        usk,
        birthday,
    }
}

/// Imports into `wallet` the device's ZIP 32 account `index` under `key_source`, the way pairing
/// imports a further account of the same device, with its Orchard key or without one.
fn import_sibling(
    wallet: &mut LedgerWallet,
    index: u32,
    key_source: Option<&str>,
    with_orchard: bool,
) -> AccountUuid {
    let network = *wallet.st.network();
    let usk = UnifiedSpendingKey::from_seed(
        &network,
        &DEVICE_SEED,
        zip32::AccountId::try_from(index).expect("a ZIP 32 index"),
    )
    .expect("a spending key");
    let full = usk.to_unified_full_viewing_key();
    let ufvk = if with_orchard {
        full
    } else {
        let sapling = full.sapling().expect("a Sapling key").to_bytes();
        let encoded = unified::Ufvk::try_from_items(
            pczt_ledger::pairing::DEVICE_UNIFIED_REVISION,
            vec![unified::Uitem::Data(unified::Fvk::Sapling(sapling))],
        )
        .expect("a valid container")
        .encode(&network.network_type());
        UnifiedFullViewingKey::decode(&network, &encoded).expect("a Sapling-only UFVK")
    };
    let account = wallet
        .st
        .wallet_mut()
        .import_account_ufvk(
            &format!("Ledger {index}"),
            &ufvk,
            &wallet.birthday,
            AccountPurpose::Spending { derivation: None },
            key_source,
        )
        .expect("the UFVK imports");
    zcash_client_backend::data_api::Account::id(&account)
}

fn sibling(account: AccountUuid, index: u32) -> SiblingAccount {
    SiblingAccount {
        account,
        zip32_account: zip32::AccountId::try_from(index).expect("a ZIP 32 index"),
    }
}

/// A PCZT paying `value` from the wallet's Orchard funds to an address of another seed.
fn orchard_transfer_pczt(wallet: &mut LedgerWallet, value: u64) -> Pczt {
    let recipient =
        UnifiedSpendingKey::from_seed(wallet.st.network(), &[9; 32], zip32::AccountId::ZERO)
            .expect("another key")
            .to_unified_full_viewing_key()
            .default_address(zcash_client_backend::keys::UnifiedAddressRequest::AllAvailableKeys)
            .expect("an address")
            .0;
    orchard_transfer_pczt_to(wallet, value, &recipient)
}

/// A PCZT paying `value` from the wallet's Orchard funds to `recipient`.
fn orchard_transfer_pczt_to(
    wallet: &mut LedgerWallet,
    value: u64,
    recipient: &zcash_keys::address::UnifiedAddress,
) -> Pczt {
    orchard_transfer_pczt_with_memo(wallet, value, recipient, None)
}

/// A PCZT paying `value` from the wallet's Orchard funds to `recipient`, with `memo` on the payment.
fn orchard_transfer_pczt_with_memo(
    wallet: &mut LedgerWallet,
    value: u64,
    recipient: &zcash_keys::address::UnifiedAddress,
    memo: Option<zcash_protocol::memo::MemoBytes>,
) -> Pczt {
    let fvk = wallet
        .usk
        .to_unified_full_viewing_key()
        .orchard()
        .cloned()
        .expect("an Orchard key");
    let (height, _, _) = wallet.st.generate_next_block(
        &fvk,
        AddressType::DefaultExternal,
        Zatoshis::const_from_u64(500_000),
    );
    wallet.st.scan_cached_blocks(height, 1);

    let request = TransactionRequest::new(vec![
        Payment::new(
            recipient.to_zcash_address(wallet.st.network().network_type()),
            Some(Zatoshis::const_from_u64(value)),
            memo,
            None,
            None,
            vec![],
        )
        .expect("a payment"),
    ])
    .expect("a request");
    let proposal = wallet
        .st
        .propose_transfer(
            wallet.account,
            &GreedyInputSelector::new(),
            &single_output_change_strategy(StandardFeeRule::Zip317, None, ShieldedPool::Orchard),
            request,
            ConfirmationsPolicy::MIN,
        )
        .expect("a proposal");
    let pczt = wallet
        .st
        .create_pczt_from_proposal::<Infallible, _, Infallible>(
            wallet.account,
            OvkPolicy::Sender,
            &proposal,
            None,
        )
        .expect("a PCZT");
    user_addresses_on_testnet(
        pczt,
        &recipient
            .to_zcash_address(TEST_NETWORK.network_type())
            .encode(),
    )
}

/// `pczt` with every Orchard output that records a user address recording `address` instead.
///
/// The test chain is a `LocalNetwork`, which only pays Regtest addresses, so `create_pczt_from_proposal`
/// records the payment's address in its Regtest encoding; but the PCZT carries the testnet coin
/// type, and the engine refuses a user address for another network than the transaction's. On
/// mainnet and testnet the two always agree. This records the same receivers in the testnet
/// encoding, as a testnet wallet would.
fn user_addresses_on_testnet(pczt: Pczt, address: &str) -> Pczt {
    let mut recorded = Vec::new();
    let pczt = Verifier::new(pczt)
        .expect("the PCZT passes validation")
        .with_orchard::<Infallible, _>(|bundle| {
            recorded = bundle
                .actions()
                .iter()
                .enumerate()
                .filter(|(_, action)| action.output().user_address().is_some())
                .map(|(index, _)| index)
                .collect();
            Ok(())
        })
        .expect("the Orchard bundle parses")
        .finish();
    Updater::new(pczt)
        .expect("the PCZT passes validation")
        .update_orchard_with(|mut updater| {
            for index in recorded {
                updater.update_action_with(index, |mut action| {
                    action.set_output_user_address(address.to_owned());
                    Ok(())
                })?;
            }
            Ok(())
        })
        .expect("the user addresses are set")
        .finish()
}

/// A PCZT shielding a transparent coin received at the account's first external address.
fn shielding_pczt(wallet: &mut LedgerWallet) -> Pczt {
    shielding_pczt_into(wallet, ShieldedPool::Orchard)
}

/// [`shielding_pczt`] into `pool`.
fn shielding_pczt_into(wallet: &mut LedgerWallet, pool: ShieldedPool) -> Pczt {
    let fvk = wallet
        .usk
        .to_unified_full_viewing_key()
        .orchard()
        .cloned()
        .expect("an Orchard key");
    // A block, so the wallet has a chain tip to target.
    let (height, _, _) = wallet.st.generate_next_block(
        &fvk,
        AddressType::Internal,
        Zatoshis::const_from_u64(50_000),
    );
    wallet.st.scan_cached_blocks(height, 1);

    let taddr = *wallet
        .usk
        .to_unified_full_viewing_key()
        .default_address(zcash_client_backend::keys::UnifiedAddressRequest::AllAvailableKeys)
        .expect("an address")
        .0
        .transparent()
        .and_then(|receiver| receiver.legacy())
        .expect("a transparent receiver");
    let utxo = WalletTransparentOutput::from_parts(
        OutPoint::fake(),
        TxOut::new(Zatoshis::const_from_u64(100_000), taddr.script().into()),
        Some(height),
        Some(wallet.account),
        Some(TransparentKeyScope::EXTERNAL),
        None,
    )
    .expect("a UTXO");
    wallet
        .st
        .wallet_mut()
        .put_received_transparent_utxo(&utxo)
        .expect("the UTXO is stored");

    let proposal = wallet
        .st
        .propose_shielding(
            &GreedyInputSelector::new(),
            &single_output_change_strategy(StandardFeeRule::Zip317, None, pool),
            Zatoshis::const_from_u64(10_000),
            &[TransparentReceiver::from(taddr)],
            wallet.account,
            ConfirmationsPolicy::MIN,
            CoinbaseFilter::AllTransparentOutputs,
        )
        .expect("a shielding proposal");
    let network = *wallet.st.network();
    create_pczt_from_proposal::<_, _, Infallible, _, Infallible, _>(
        wallet.st.wallet_mut(),
        &network,
        &zcash_client_backend::util::SystemClock,
        &mut crate::system_rng(),
        wallet.account,
        OvkPolicy::Sender,
        &proposal,
        None,
        BundlePadding::DEFAULT,
    )
    .expect("a PCZT")
}

fn request<'a>(
    wallet: &LedgerWallet,
    pczt: &'a [u8],
    identity: &'a str,
    firmware: &'a [u8],
) -> SessionRequest<'a> {
    SessionRequest {
        network: LedgerNetwork::Test,
        account: wallet.account,
        pczt,
        device_identity: identity,
        zip32_account: zip32::AccountId::ZERO,
        firmware_version_reply: firmware,
        other_accounts: &[],
    }
}

/// A software Ledger holding `usk`: it answers the two probes, acknowledges every stream packet,
/// and signs with the account's keys over the session's own shaped PCZT, the way the device
/// signs what it was streamed.
struct SoftwareDevice {
    identity_key: secp256k1::PublicKey,
    version: (u8, u8, u8),
    usk: UnifiedSpendingKey,
    /// The network the pczt `Signer` checks the PCZT against: testnet, the network of the
    /// PCZT's coin type and of the user addresses [`user_addresses_on_testnet`] records. The
    /// test chain itself is a Regtest `LocalNetwork`.
    network: NetworkType,
    shaped: Pczt,
    /// Exchange index answered with this status word and no data.
    fail_at: Option<(usize, StatusWord)>,
    exchanges: usize,
}

impl SoftwareDevice {
    fn exchange(&mut self, apdu: &[u8]) -> Vec<u8> {
        let index = self.exchanges;
        self.exchanges += 1;
        if let Some((at, status)) = self.fail_at
            && at == index
        {
            return status_reply(status);
        }
        let (ins, p2) = (apdu[1], apdu[3]);
        let mut reply = match ins {
            x if x == Ins::GetFirmwareVersion.code() => {
                firmware_version_reply(self.version)[..8].to_vec()
            }
            x if x == Ins::GetWalletPublicKey.code() => {
                let full = wallet_public_key_reply(&self.identity_key);
                full[..full.len() - 2].to_vec()
            }
            x if x == Ins::PcztSignOrchard.code() => {
                let index = usize::from(p2);
                let mut signer = Signer::new(self.shaped.clone(), self.network).expect("a signer");
                signer
                    .sign_orchard(
                        crate::system_rng(),
                        index,
                        &SpendAuthorizingKey::from(self.usk.orchard().expect("an Orchard key")),
                    )
                    .expect("the account signs its own spend");
                signer.finish().orchard().actions()[index]
                    .spend()
                    .spend_auth_sig()
                    .expect("signed")
                    .to_vec()
            }
            x if x == Ins::PcztSignTransparent.code() => {
                let index = usize::from(p2);
                // The device signs with the key at the input's derivation path and nothing else.
                let (scope, address_index) = input_scope_and_index(&self.shaped, index);
                let signer = Signer::new(self.shaped.clone(), self.network).expect("a signer");
                let sighash = signer.transparent_sighash(index).expect("a sighash");
                // `derive_secret_key` returns a key of `zcash_transparent`'s own secp256k1, a
                // newer major version than this test's `secp256k1` dev-dependency, so its 32
                // secret bytes are carried across to this crate's `SecretKey`: the same key and
                // the same signature either way.
                let sk_bytes = self
                    .usk
                    .transparent()
                    .expect("a transparent key")
                    .derive_secret_key(scope, address_index)
                    .expect("the key at the input's path")
                    .to_secret_bytes();
                let sk = secp256k1::SecretKey::from_slice(&sk_bytes).expect("secret key bytes");
                let signature = secp256k1::Secp256k1::signing_only()
                    .sign_ecdsa(&secp256k1::Message::from_digest(sighash), &sk);
                let mut der = signature.serialize_der().to_vec();
                der.push(SIGHASH_ALL);
                der
            }
            _ => Vec::new(),
        };
        reply.extend_from_slice(&StatusWord::Ok.to_u16().to_be_bytes());
        reply
    }
}

/// The scope and address index of a transparent input's sole BIP 44 derivation.
fn input_scope_and_index(
    pczt: &Pczt,
    index: usize,
) -> (TransparentKeyScope, NonHardenedChildIndex) {
    let mut found = None;
    Verifier::new(pczt.clone())
        .expect("the PCZT passes validation")
        .with_transparent::<Infallible, _>(|bundle| {
            let derivation = bundle.inputs()[index]
                .bip32_derivation()
                .values()
                .next()
                .expect("the shaped input carries a derivation");
            if let [_, _, _, scope, address_index] = derivation.derivation_path().as_slice() {
                found = Some((
                    TransparentKeyScope::custom(scope.index()).expect("an unhardened scope"),
                    NonHardenedChildIndex::from_index(address_index.index())
                        .expect("an unhardened index"),
                ));
            }
            Ok(())
        })
        .expect("the transparent bundle parses");
    found.expect("a BIP 44 path")
}

fn software_device(wallet: &LedgerWallet, shaped: Pczt) -> SoftwareDevice {
    SoftwareDevice {
        identity_key: device_public_key(),
        version: MIN_LEDGER_APP_VERSION,
        usk: wallet.usk.clone(),
        network: TEST_NETWORK.network_type(),
        shaped,
        fail_at: None,
        exchanges: 0,
    }
}

/// Drives a prepared session against `device` the way the Kotlin runner does, and returns the
/// statuses and whether the review was announced exactly once, before its packet.
fn drive(
    prepared: &mut PreparedSession,
    device: &mut SoftwareDevice,
) -> Result<Vec<SessionStatus>, LedgerError> {
    let session = &mut prepared.session;
    let mut statuses = Vec::new();
    let mut announcements = 0;
    loop {
        if next_step_announces_review(session) {
            announcements += 1;
        }
        let apdu = match session.next_step() {
            PumpStep::Send(apdu) => apdu,
            PumpStep::AwaitingReply => return Err(LedgerError::internal("not resumable")),
            PumpStep::Done => break,
        };
        let reply = device.exchange(&apdu);
        let status = session
            .process_response(&reply)
            .map_err(|e| LedgerError::from_session(&e, session.is_restartable()))?;
        statuses.push(status);
        if status == SessionStatus::Complete {
            break;
        }
    }
    assert!(announcements <= 1, "the review is announced at most once");
    Ok(statuses)
}

/// The whole flow the app runs for a Ledger account: a PCZT from the SDK's own proposal code,
/// a session built from the wallet, a ceremony against the device, and the device-signed PCZT
/// combined with the one the prover receives. The combine is what
/// `createTransactionFromPczt` does first, so its success here is the proof that the
/// Ledger-signed PCZT — which carries stamped derivations besides the signatures — is
/// accepted next to the proven one.
#[test]
fn a_ledger_account_signs_an_orchard_transfer_that_combines_with_the_proven_pczt() {
    let mut wallet = ledger_wallet();
    let pczt = orchard_transfer_pczt(&mut wallet, 200_000);
    let bytes = pczt.clone().serialize().expect("serializes");
    let identity = device_identity().to_string();
    let firmware = firmware_version_reply(MIN_LEDGER_APP_VERSION);

    let mut prepared = new_sign_session(
        wallet.st.wallet(),
        request(&wallet, &bytes, &identity, &firmware),
    )
    .expect("the session builds from the wallet");
    assert!(prepared.total_commands > 2);
    let mut device = software_device(&wallet, prepared.session.shaped_pczt().clone());

    let statuses = drive(&mut prepared, &mut device).expect("the ceremony completes");
    assert_eq!(statuses.last(), Some(&SessionStatus::Complete));
    assert_eq!(
        device.exchanges, prepared.total_commands,
        "the progress total counts every command"
    );
    let outcome = prepared.session.finish().expect("the signatures apply");
    assert_eq!(outcome.orchard_sigs().len(), 1);

    let signed = Pczt::parse(outcome.pczt_with_sigs()).expect("the signed PCZT parses");
    let combined = Combiner::new(vec![pczt, signed])
        .combine()
        .expect("the Ledger-signed PCZT combines with the wallet's PCZT");
    let (index, sig) = outcome.orchard_sigs()[0];
    assert_eq!(
        combined.orchard().actions()[index].spend().spend_auth_sig(),
        &Some(sig),
        "the device's signature survives the combine"
    );
}

/// A shielding transaction from a UFVK-imported account: the wallet stamps the transparent
/// input's derivation (which `create_pczt_from_proposal` leaves out for an account without a
/// ZIP 32 derivation), the engine checks it against the account's key and the input's script,
/// and the device's transparent signature applies and finalizes after the combine.
#[test]
fn a_ledger_account_signs_a_shielding_transaction() {
    let mut wallet = ledger_wallet();
    let pczt = shielding_pczt(&mut wallet);
    let bytes = pczt.clone().serialize().expect("serializes");
    let identity = device_identity().to_string();
    let firmware = firmware_version_reply(MIN_LEDGER_APP_VERSION);

    let mut prepared = new_sign_session(
        wallet.st.wallet(),
        request(&wallet, &bytes, &identity, &firmware),
    )
    .expect("the session builds with the stamped input derivation");
    assert_eq!(
        prepared.session.plan().stream().transparent_inputs().len(),
        1
    );
    let mut device = software_device(&wallet, prepared.session.shaped_pczt().clone());
    drive(&mut prepared, &mut device).expect("the ceremony completes");
    let outcome = prepared.session.finish().expect("the signature applies");
    assert_eq!(outcome.transparent_sigs().len(), 1);

    let signed = Pczt::parse(outcome.pczt_with_sigs()).expect("parses");
    let combined = Combiner::new(vec![pczt, signed])
        .combine()
        .expect("the Ledger-signed PCZT combines with the wallet's PCZT");
    SpendFinalizer::new(combined)
        .finalize_spends()
        .expect("the combined PCZT carries what the Spend Finalizer needs");
}

/// The SDK's floor is Zcash app v3.12.0, the first that accepts the NU8 branch, and it is the
/// engine's firmware pin.
#[test]
fn the_oldest_app_the_sdk_signs_with_is_3_12_0() {
    assert_eq!(MIN_LEDGER_APP_VERSION, (3, 12, 0));
    assert_eq!(MIN_LEDGER_APP_VERSION, FIRMWARE_PIN);
}

/// Pairing reads `supportsPczt` from the firmware version reply and refuses the app when it is
/// false, so an app below v3.12.0 is refused at pairing; v3.12.0 and any newer app pass.
#[test]
fn pairing_refuses_an_app_older_than_3_12_0() {
    for version in [
        (3, 3, 0),
        (3, 9, 3),
        (3, 10, 0),
        (3, 11, 1),
        (3, 11, 2),
        (3, 11, 3),
    ] {
        let caps = pairing::device_caps(&firmware_version_reply(version)).expect("caps");
        assert!(!app_can_sign(&caps), "app {version:?} is accepted");
    }
    for version in [(3, 12, 0), (3, 12, 1), (3, 13, 0), (4, 0, 0)] {
        let caps = pairing::device_caps(&firmware_version_reply(version)).expect("caps");
        assert!(app_can_sign(&caps), "app {version:?} is refused");
    }
}

/// Signing refuses an app below v3.12.0 before any device I/O, as `AppTooOld`, whose reason names
/// the version the user has to update to.
#[test]
fn a_session_is_refused_for_an_app_older_than_3_12_0() {
    let mut wallet = ledger_wallet();
    let bytes = orchard_transfer_pczt(&mut wallet, 100_000)
        .serialize()
        .expect("serializes");
    let identity = device_identity().to_string();
    for version in [
        (3, 3, 0),
        (3, 9, 3),
        (3, 10, 0),
        (3, 11, 1),
        (3, 11, 2),
        (3, 11, 3),
    ] {
        let firmware = firmware_version_reply(version);
        let err = new_sign_session(
            wallet.st.wallet(),
            request(&wallet, &bytes, &identity, &firmware),
        )
        .err()
        .unwrap_or_else(|| panic!("app {version:?} is accepted"));
        assert_eq!(err.kind, Kind::AppTooOld, "app {version:?}");
        let reason = err.reason.expect("a reason");
        assert!(
            reason.contains("older than v3.12.0"),
            "app {version:?}: {reason}"
        );
    }
}

/// Apps from v3.12.0 get a session, and so do apps newer than the engine's firmware pin: those
/// are held to the pinned version's limits (`DeviceBounds::V3_12_0`) instead of being refused as an
/// unknown version.
#[test]
fn a_session_is_built_for_3_12_0_and_for_an_app_newer_than_the_firmware_pin() {
    let mut wallet = ledger_wallet();
    let bytes = orchard_transfer_pczt(&mut wallet, 100_000)
        .serialize()
        .expect("serializes");
    let identity = device_identity().to_string();
    let (major, minor, patch) = FIRMWARE_PIN;
    for version in [
        MIN_LEDGER_APP_VERSION,
        (major, minor, patch + 1),
        (major, minor + 1, 0),
        (major + 1, 0, 0),
    ] {
        let firmware = firmware_version_reply(version);
        let result = new_sign_session(
            wallet.st.wallet(),
            request(&wallet, &bytes, &identity, &firmware),
        );
        assert!(
            result.is_ok(),
            "app {version:?} is refused: {:?}",
            result.err().map(|e| e.kind)
        );
    }
}

/// A session is built only for an account tagged as Ledger-imported, under the comparison that
/// also gives its proposals a single change output: an account imported under any other tag,
/// or none, is refused before any device I/O, so a mis-tagged account fails at its first
/// signature rather than on a transaction the device cannot sign.
#[test]
fn a_session_is_built_only_for_a_ledger_tagged_account() {
    let identity = device_identity().to_string();
    let firmware = firmware_version_reply(MIN_LEDGER_APP_VERSION);

    for tag in ["ledger", "Ledger"] {
        let mut wallet = tagged_wallet(Some(tag));
        let bytes = orchard_transfer_pczt(&mut wallet, 100_000)
            .serialize()
            .expect("serializes");
        let prepared = new_sign_session(
            wallet.st.wallet(),
            request(&wallet, &bytes, &identity, &firmware),
        );
        if let Err(err) = prepared {
            panic!("a {tag:?}-tagged account must start a session: {err:?}");
        }
    }

    for tag in [None, Some("Ledger Nano"), Some("keystone")] {
        let mut wallet = tagged_wallet(tag);
        let bytes = orchard_transfer_pczt(&mut wallet, 100_000)
            .serialize()
            .expect("serializes");
        let err = new_sign_session(
            wallet.st.wallet(),
            request(&wallet, &bytes, &identity, &firmware),
        )
        .err()
        .unwrap_or_else(|| panic!("a {tag:?}-tagged account must be refused"));
        assert_eq!(err.kind, Kind::InvalidInput, "tag {tag:?}");
        assert_eq!(
            err.reason.as_deref(),
            Some("the account is not a Ledger account"),
            "tag {tag:?}"
        );
    }
}

/// A PCZT spending Sapling funds cannot be reviewed or signed by the device, and is refused
/// before a single command is handed out.
#[test]
fn a_session_is_refused_for_a_pczt_the_device_cannot_sign() {
    let mut wallet = ledger_wallet();
    let sapling = wallet
        .usk
        .to_unified_full_viewing_key()
        .sapling()
        .cloned()
        .expect("a Sapling key");
    let (height, _, _) = wallet.st.generate_next_block(
        &sapling,
        AddressType::DefaultExternal,
        Zatoshis::const_from_u64(500_000),
    );
    wallet.st.scan_cached_blocks(height, 1);
    let recipient =
        UnifiedSpendingKey::from_seed(wallet.st.network(), &[9; 32], zip32::AccountId::ZERO)
            .expect("another key")
            .to_unified_full_viewing_key()
            .sapling()
            .expect("a Sapling key")
            .default_address()
            .1;
    let request_tx = TransactionRequest::new(vec![Payment::without_memo(
        zcash_client_backend::address::Address::Sapling(Box::new(recipient))
            .to_zcash_address(wallet.st.network()),
        Zatoshis::const_from_u64(100_000),
    )])
    .expect("a request");
    let proposal = wallet
        .st
        .propose_transfer(
            wallet.account,
            &GreedyInputSelector::new(),
            &single_output_change_strategy(StandardFeeRule::Zip317, None, ShieldedPool::Sapling),
            request_tx,
            ConfirmationsPolicy::MIN,
        )
        .expect("a proposal");
    let bytes = wallet
        .st
        .create_pczt_from_proposal::<Infallible, _, Infallible>(
            wallet.account,
            OvkPolicy::Sender,
            &proposal,
            None,
        )
        .expect("a PCZT")
        .serialize()
        .expect("serializes");

    let identity = device_identity().to_string();
    let firmware = firmware_version_reply(MIN_LEDGER_APP_VERSION);
    let err = new_sign_session(
        wallet.st.wallet(),
        request(&wallet, &bytes, &identity, &firmware),
    )
    .err()
    .expect("refused");
    assert_eq!(err.kind, Kind::TransactionNotSignable);
    assert!(
        err.reason.expect("a reason").contains("Sapling"),
        "the reason names what the device cannot sign"
    );
}

/// A different device answering the identity probe ends the session before any transaction byte.
#[test]
fn a_different_device_is_refused_before_the_transaction_is_streamed() {
    let mut wallet = ledger_wallet();
    let bytes = orchard_transfer_pczt(&mut wallet, 100_000)
        .serialize()
        .expect("serializes");
    let identity = device_identity().to_string();
    let firmware = firmware_version_reply(MIN_LEDGER_APP_VERSION);
    let mut prepared = new_sign_session(
        wallet.st.wallet(),
        request(&wallet, &bytes, &identity, &firmware),
    )
    .expect("session");
    let mut device = software_device(&wallet, prepared.session.shaped_pczt().clone());
    device.identity_key = secp256k1::PublicKey::from_secret_key(
        &secp256k1::Secp256k1::signing_only(),
        &secp256k1::SecretKey::from_slice(&[0x42; 32]).expect("key"),
    );
    let err = drive(&mut prepared, &mut device).expect_err("refused");
    assert_eq!(err.kind, Kind::DeviceMismatch);
    assert_eq!(device.exchanges, 2, "only the two probes went out");
}

/// A user rejection at the review is restartable; a `0x6901` on a stream packet is a resend of
/// the same bytes, not an error.
#[test]
fn a_rejected_review_is_restartable_and_a_refused_frame_is_resent() {
    let mut wallet = ledger_wallet();
    let bytes = orchard_transfer_pczt(&mut wallet, 100_000)
        .serialize()
        .expect("serializes");
    let identity = device_identity().to_string();
    let firmware = firmware_version_reply(MIN_LEDGER_APP_VERSION);

    // 0x6901 on the header packet (exchange 2), then success.
    let mut prepared = new_sign_session(
        wallet.st.wallet(),
        request(&wallet, &bytes, &identity, &firmware),
    )
    .expect("session");
    let mut device = software_device(&wallet, prepared.session.shaped_pczt().clone());
    device.fail_at = Some((2, StatusWord::CmdNotAccepted));
    let statuses = drive(&mut prepared, &mut device).expect("the ceremony completes");
    assert!(statuses.contains(&SessionStatus::RetrySameApdu));
    assert_eq!(statuses.last(), Some(&SessionStatus::Complete));

    // Deny on the review packet.
    let mut prepared = new_sign_session(
        wallet.st.wallet(),
        request(&wallet, &bytes, &identity, &firmware),
    )
    .expect("session");
    let review = prepared.total_commands
        - prepared.session.plan().orchard_real_spends().len()
        - prepared.session.plan().ironwood_real_spends().len()
        - prepared.session.plan().stream().transparent_inputs().len()
        - 1;
    let mut device = software_device(&wallet, prepared.session.shaped_pczt().clone());
    device.fail_at = Some((review, StatusWord::Deny));
    let err = drive(&mut prepared, &mut device).expect_err("rejected");
    assert_eq!(err.kind, Kind::UserRejected);
    assert!(err.restartable);
    assert_eq!(prepared.session.stage(), Stage::Failed);
}

/// The fixture wallet's account is what a Ledger pairing imports: the software device's UFVK, no
/// ZIP 32 derivation, key source `"ledger"`.
#[test]
fn the_software_device_holds_the_imported_accounts_keys() {
    let wallet = ledger_wallet();
    let account = wallet
        .st
        .wallet()
        .get_account(wallet.account)
        .expect("readable")
        .expect("present");
    use zcash_client_backend::data_api::{Account, WalletRead};
    assert_eq!(
        account.ufvk().expect("a UFVK").encode(wallet.st.network()),
        wallet
            .usk
            .to_unified_full_viewing_key()
            .encode(wallet.st.network())
    );
    assert!(account.source().key_derivation().is_none());
    assert_eq!(account.source().key_source(), Some("ledger"));
}

/// [`a_ledger_account_signs_an_orchard_transfer_that_combines_with_the_proven_pczt`] carried
/// through proving and extraction: the wallet's PCZT is proven the way `addProofsToPczt` proves
/// it, combined with the Ledger-signed PCZT, and extracted and stored by the very function
/// `createTransactionFromPczt` calls — which verifies the proof and every signature.
///
/// Building the Orchard proving key is the slow part; `Cargo.toml`'s test profile optimizes the
/// circuit crates so this runs in seconds with the rest of the suite instead of minutes.
#[test]
fn proven_and_ledger_signed_pczts_extract_to_a_stored_transaction() {
    use pczt::roles::prover::Prover;
    use zcash_client_backend::data_api::wallet::extract_and_store_transaction_from_pczt;
    use zcash_primitives::transaction::{
        builder::cached_orchard_proving_key, components::orchard::bundle_version_for_branch,
    };
    use zcash_protocol::consensus::BranchId;

    let mut wallet = ledger_wallet();
    let pczt = orchard_transfer_pczt(&mut wallet, 200_000);
    let bytes = pczt.clone().serialize().expect("serializes");
    let identity = device_identity().to_string();
    let firmware = firmware_version_reply(MIN_LEDGER_APP_VERSION);

    let mut prepared = new_sign_session(
        wallet.st.wallet(),
        request(&wallet, &bytes, &identity, &firmware),
    )
    .expect("session");
    let mut device = software_device(&wallet, prepared.session.shaped_pczt().clone());
    drive(&mut prepared, &mut device).expect("the ceremony completes");
    let signed =
        Pczt::parse(prepared.session.finish().expect("finish").pczt_with_sigs()).expect("parses");

    let branch = BranchId::try_from(*pczt.global().consensus_branch_id()).expect("a branch");
    let circuit_version = bundle_version_for_branch(branch, orchard::ValuePool::Orchard)
        .expect("Orchard is active")
        .circuit_version();
    let proven = Prover::new(pczt)
        .expect("the PCZT passes validation")
        .create_orchard_proof(
            crate::system_rng(),
            cached_orchard_proving_key(circuit_version),
        )
        .expect("the Orchard proof")
        .finish();

    let combined = Combiner::new(vec![proven, signed])
        .combine()
        .expect("the proven and Ledger-signed PCZTs combine");
    let vk = orchard::circuit::VerifyingKey::build(circuit_version);
    extract_and_store_transaction_from_pczt::<_, ()>(
        wallet.st.wallet_mut(),
        &zcash_client_backend::util::SystemClock,
        &mut crate::system_rng(),
        combined,
        None,
        Some(&vk),
    )
    .expect("the transaction extracts, verifies and is stored");
}

// ---------------------------------------------------------------------------
// Invalid PCZTs
// ---------------------------------------------------------------------------

/// A PCZT librustzcash's validation refuses is invalid input, whichever stage of the session found
/// it, and never a malformed device reply.
#[test]
fn an_invalid_pczt_in_planning_is_invalid_input() {
    let error = LedgerError::from_session(
        &SessionError::Validation(vec![LedgerViolation::Plan(PlanError::InvalidPczt(
            crate::pczt_validation_tests::a_validation_error(),
        ))]),
        false,
    );
    assert_eq!(error.kind, Kind::InvalidInput);
    assert_eq!(error.reason.as_deref(), Some(INVALID_PCZT));
}

/// PCZT bytes that decode but fail librustzcash's validation are refused when the session parses
/// them, as an invalid PCZT; bytes that are not a PCZT at all are refused as unparsed. Both are
/// invalid input, before any device I/O.
#[test]
fn a_session_refuses_an_invalid_pczt_when_it_parses_the_bytes() {
    let wallet = ledger_wallet();
    let identity = device_identity().to_string();
    let firmware = firmware_version_reply(MIN_LEDGER_APP_VERSION);

    let invalid = crate::pczt_validation_tests::pczt_with_a_repeated_outpoint();
    let err = new_sign_session(
        wallet.st.wallet(),
        request(&wallet, &invalid, &identity, &firmware),
    )
    .err()
    .expect("an invalid PCZT is refused");
    assert_eq!(err.kind, Kind::InvalidInput);
    assert_eq!(err.reason.as_deref(), Some(INVALID_PCZT));

    let not_a_pczt = [0xff; 16];
    let err = new_sign_session(
        wallet.st.wallet(),
        request(&wallet, &not_a_pczt, &identity, &firmware),
    )
    .err()
    .expect("bytes that are not a PCZT are refused");
    assert_eq!(err.kind, Kind::InvalidInput);
    assert_eq!(err.reason.as_deref(), Some(UNPARSED_PCZT));
}

#[test]
fn an_invalid_pczt_outranks_the_other_violations_in_planning() {
    let error = LedgerError::from_session(
        &SessionError::Validation(vec![
            LedgerViolation::Limit(LimitViolation::PcztUnsupported {
                version: (1, 0, 0),
                required: (2, 0, 0),
            }),
            LedgerViolation::Plan(PlanError::InvalidPczt(
                crate::pczt_validation_tests::a_validation_error(),
            )),
        ]),
        false,
    );
    assert_eq!(error.kind, Kind::InvalidInput);
}

#[test]
fn an_invalid_pczt_in_shaping_is_invalid_input() {
    let error = LedgerError::from_session(
        &SessionError::Shape(ShapeError::InvalidPczt(
            crate::pczt_validation_tests::a_validation_error(),
        )),
        false,
    );
    assert_eq!(error.kind, Kind::InvalidInput);
}

#[test]
fn an_invalid_pczt_in_applying_is_invalid_input() {
    let error = LedgerError::from_session(
        &SessionError::Apply(ApplyError::InvalidPczt(
            crate::pczt_validation_tests::a_validation_error(),
        )),
        false,
    );
    assert_eq!(error.kind, Kind::InvalidInput);
}

#[test]
fn an_apply_error_that_is_not_an_invalid_pczt_stays_a_malformed_reply() {
    let error = LedgerError::from_session(
        &SessionError::Apply(ApplyError::DerTooShort { got: 1 }),
        false,
    );
    assert_eq!(error.kind, Kind::MalformedReply);
}

// ---------------------------------------------------------------------------
// Sibling accounts (the destination-account output extension)
// ---------------------------------------------------------------------------

/// The device's other accounts a caller names by wallet account and ZIP 32 index are loaded from
/// the wallet's own UFVKs, each as the Orchard key of that account, and the signing account is
/// skipped wherever it appears in the list.
#[test]
fn sibling_accounts_load_as_the_orchard_keys_the_wallet_holds() {
    let mut wallet = ledger_wallet();
    let first = import_sibling(&mut wallet, 1, Some("ledger"), true);
    let second = import_sibling(&mut wallet, 2, Some("Ledger"), true);
    let expected = |index: u32| {
        let account = zip32::AccountId::try_from(index).expect("a ZIP 32 index");
        let fvk = UnifiedSpendingKey::from_seed(wallet.st.network(), &DEVICE_SEED, account)
            .expect("a spending key")
            .to_unified_full_viewing_key()
            .orchard()
            .cloned()
            .expect("an Orchard key");
        OtherAccount::new(account, fvk).expect("a valid index")
    };

    let loaded = other_accounts(
        wallet.st.wallet(),
        wallet.account,
        &[
            sibling(first, 1),
            sibling(wallet.account, 0),
            sibling(second, 2),
        ],
    )
    .expect("the siblings load");
    assert_eq!(loaded, vec![expected(1), expected(2)]);

    assert!(
        other_accounts(wallet.st.wallet(), wallet.account, &[])
            .expect("no siblings")
            .is_empty()
    );
}

/// A sibling the wallet cannot load as a device account is refused before any device I/O, with
/// fixed text that names no account: never silently dropped from the list.
#[test]
fn a_sibling_the_wallet_cannot_load_is_refused() {
    let mut wallet = ledger_wallet();
    let untagged = import_sibling(&mut wallet, 1, None, true);
    let keystone = import_sibling(&mut wallet, 2, Some("keystone"), true);
    let sapling_only = import_sibling(&mut wallet, 3, Some("ledger"), false);
    let unknown = AccountUuid::from_uuid(uuid::Uuid::from_bytes([0xAB; 16]));

    for (sibling, reason) in [
        (
            sibling(unknown, 4),
            "a sibling account is not in this wallet",
        ),
        (
            sibling(untagged, 1),
            "a sibling account is not a Ledger account",
        ),
        (
            sibling(keystone, 2),
            "a sibling account is not a Ledger account",
        ),
        (
            sibling(sapling_only, 3),
            "a sibling account's viewing key has no Orchard component",
        ),
    ] {
        let err = other_accounts(wallet.st.wallet(), wallet.account, &[sibling])
            .expect_err("the sibling is refused");
        assert_eq!(err.kind, Kind::InvalidInput, "{reason}");
        assert_eq!(err.reason.as_deref(), Some(reason));
    }
}

/// The device takes an output's destination account up to index
/// [`MAX_DECLARED_ACCOUNT_INDEX`]; a sibling above it is refused rather than left out.
#[test]
fn a_sibling_above_the_highest_declarable_index_is_refused() {
    let mut wallet = ledger_wallet();
    let account = import_sibling(&mut wallet, 1, Some("ledger"), true);

    let highest = other_accounts(
        wallet.st.wallet(),
        wallet.account,
        &[sibling(account, MAX_DECLARED_ACCOUNT_INDEX)],
    )
    .expect("the highest index is accepted");
    assert_eq!(
        highest
            .iter()
            .map(|other| u32::from(other.account()))
            .collect::<Vec<_>>(),
        vec![MAX_DECLARED_ACCOUNT_INDEX]
    );

    let above = MAX_DECLARED_ACCOUNT_INDEX + 1;
    let err = other_accounts(
        wallet.st.wallet(),
        wallet.account,
        &[sibling(account, above)],
    )
    .expect_err("an index above the highest is refused");
    assert_eq!(err.kind, Kind::InvalidInput);
    let reason = err.reason.expect("a reason");
    assert!(reason.starts_with("invalid sibling account: "), "{reason}");
    assert!(reason.contains(&above.to_string()), "{reason}");
}

/// A transaction paying another account of the device builds a session when that account is
/// declared, for every app the SDK signs with (all of them read the destination-account
/// extension), and a sibling that cannot be loaded stops the session before it is built.
#[test]
fn a_session_declares_a_sibling_the_transaction_pays() {
    let mut wallet = ledger_wallet();
    let first = import_sibling(&mut wallet, 1, Some("ledger"), true);
    let sapling_only = import_sibling(&mut wallet, 2, Some("ledger"), false);
    let recipient = UnifiedSpendingKey::from_seed(
        wallet.st.network(),
        &DEVICE_SEED,
        sibling(first, 1).zip32_account,
    )
    .expect("a spending key")
    .to_unified_full_viewing_key()
    .default_address(zcash_client_backend::keys::UnifiedAddressRequest::AllAvailableKeys)
    .expect("an address")
    .0;
    let bytes = orchard_transfer_pczt_to(&mut wallet, 100_000, &recipient)
        .serialize()
        .expect("serializes");
    let identity = device_identity().to_string();
    let siblings = [sibling(first, 1)];

    let (major, minor, patch) = FIRMWARE_PIN;
    for version in [MIN_LEDGER_APP_VERSION, (major, minor, patch + 1)] {
        let firmware = firmware_version_reply(version);
        let result = new_sign_session(
            wallet.st.wallet(),
            SessionRequest {
                other_accounts: &siblings,
                ..request(&wallet, &bytes, &identity, &firmware)
            },
        );
        assert!(
            result.is_ok(),
            "app {version:?}: {:?}",
            result.err().map(|e| (e.kind, e.reason))
        );
    }

    let firmware = firmware_version_reply(FIRMWARE_PIN);
    let err = new_sign_session(
        wallet.st.wallet(),
        SessionRequest {
            other_accounts: &[sibling(first, 1), sibling(sapling_only, 2)],
            ..request(&wallet, &bytes, &identity, &firmware)
        },
    )
    .err()
    .expect("a sibling without an Orchard key is refused");
    assert_eq!(err.kind, Kind::InvalidInput);
}

// ---------------------------------------------------------------------------
// The review signal
// ---------------------------------------------------------------------------

/// From v3.11.x the device asks to check another account an output pays
/// (`UserAction::CheckAccount`) before it derives that account's keys, mid-stream. That wait is
/// not the transaction review: `announcesReview` is true only on the packet of
/// `UserAction::ReviewTransaction`, once, after every account check.
#[test]
fn an_account_check_does_not_announce_the_review() {
    let mut wallet = ledger_wallet();
    let first = import_sibling(&mut wallet, 1, Some("ledger"), true);
    let recipient = UnifiedSpendingKey::from_seed(
        wallet.st.network(),
        &DEVICE_SEED,
        sibling(first, 1).zip32_account,
    )
    .expect("a spending key")
    .to_unified_full_viewing_key()
    .default_address(zcash_client_backend::keys::UnifiedAddressRequest::AllAvailableKeys)
    .expect("an address")
    .0;
    let bytes = orchard_transfer_pczt_to(&mut wallet, 100_000, &recipient)
        .serialize()
        .expect("serializes");
    let identity = device_identity().to_string();
    let firmware = firmware_version_reply(MIN_LEDGER_APP_VERSION);
    let siblings = [sibling(first, 1)];
    let mut prepared = new_sign_session(
        wallet.st.wallet(),
        SessionRequest {
            other_accounts: &siblings,
            ..request(&wallet, &bytes, &identity, &firmware)
        },
    )
    .expect("the session builds");
    let mut device = software_device(&wallet, prepared.session.shaped_pczt().clone());

    // (pending action, announces review) for every command handed out.
    let mut seen = Vec::new();
    let session = &mut prepared.session;
    loop {
        let entry = (
            session.pending_user_action(),
            next_step_announces_review(session),
        );
        let apdu = match session.next_step() {
            PumpStep::Send(apdu) => apdu,
            PumpStep::AwaitingReply => panic!("a reply is outstanding"),
            PumpStep::Done => break,
        };
        seen.push(entry);
        let status = session
            .process_response(&device.exchange(&apdu))
            .expect("the device answers");
        if status == SessionStatus::Complete {
            break;
        }
    }

    let account_checks: Vec<_> = seen
        .iter()
        .filter(|(action, _)| matches!(action, Some(UserAction::CheckAccount { .. })))
        .collect();
    assert!(
        !account_checks.is_empty(),
        "the device is asked to check the sibling account"
    );
    assert!(
        account_checks.iter().all(|(_, announces)| !announces),
        "an account check announces the review"
    );
    let announced: Vec<_> = seen.iter().filter(|(_, announces)| *announces).collect();
    assert_eq!(announced.len(), 1, "the review is announced once");
    assert_eq!(announced[0].0, Some(UserAction::ReviewTransaction));
    let check = seen
        .iter()
        .position(|(action, _)| matches!(action, Some(UserAction::CheckAccount { .. })))
        .expect("an account check");
    let review = seen
        .iter()
        .position(|(_, announces)| *announces)
        .expect("the review");
    assert!(check < review, "the account check comes before the review");
}

// ---------------------------------------------------------------------------
// NU8
// ---------------------------------------------------------------------------

/// Under NU8 the wallet builds its transactions for the NU8 consensus branch (`0x42E13092`), and
/// app v3.12.0 signs them. A shielding transaction into Ironwood (no value enters the Orchard pool
/// under NU8, as under NU7): the session builds, the device signs the transparent input, and the
/// signed PCZT combines with the wallet's own and finalizes.
#[test]
fn app_3_12_0_signs_a_shielding_transaction_built_for_nu8() {
    use zcash_protocol::consensus::BranchId;

    let mut wallet = wallet_on(nu8_network(), Some("ledger"));
    let pczt = shielding_pczt_into(&mut wallet, ShieldedPool::Ironwood);
    assert_eq!(
        BranchId::try_from(*pczt.global().consensus_branch_id()),
        Ok(BranchId::Nu8),
        "the transaction is built for NU8"
    );
    let bytes = pczt.clone().serialize().expect("serializes");
    let identity = device_identity().to_string();
    let firmware = firmware_version_reply(MIN_LEDGER_APP_VERSION);
    let mut prepared = new_sign_session(
        wallet.st.wallet(),
        request(&wallet, &bytes, &identity, &firmware),
    )
    .unwrap_or_else(|e| panic!("{:?} {:?}", e.kind, e.reason));
    let mut device = software_device(&wallet, prepared.session.shaped_pczt().clone());
    drive(&mut prepared, &mut device).expect("the ceremony completes");
    let outcome = prepared.session.finish().expect("the signature applies");
    assert_eq!(outcome.transparent_sigs().len(), 1);

    let signed = Pczt::parse(outcome.pczt_with_sigs()).expect("parses");
    let combined = Combiner::new(vec![pczt, signed])
        .combine()
        .expect("the Ledger-signed PCZT combines with the wallet's PCZT");
    SpendFinalizer::new(combined)
        .finalize_spends()
        .expect("the combined PCZT carries what the Spend Finalizer needs");
}

/// A version above v3.12.0 passes the version floor and is held to the pinned version's limits
/// (`DeviceBounds::V3_12_0`); the engine decides NU7 and NU8 acceptance from the app version: such
/// an app signs a transaction built for NU8 like v3.12.0 does.
#[test]
fn an_app_above_3_12_0_signs_for_nu8_under_the_pinned_bounds() {
    let (major, minor, patch) = FIRMWARE_PIN;
    for version in [
        (major, minor, patch + 1),
        (major, minor + 1, 0),
        (major + 1, 0, 0),
    ] {
        let mut wallet = wallet_on(nu8_network(), Some("ledger"));
        let pczt = shielding_pczt_into(&mut wallet, ShieldedPool::Ironwood);
        let bytes = pczt.clone().serialize().expect("serializes");
        let identity = device_identity().to_string();
        let firmware = firmware_version_reply(version);
        let mut prepared = new_sign_session(
            wallet.st.wallet(),
            request(&wallet, &bytes, &identity, &firmware),
        )
        .unwrap_or_else(|e| panic!("app {version:?}: {:?} {:?}", e.kind, e.reason));
        let mut device = software_device(&wallet, prepared.session.shaped_pczt().clone());
        device.version = version;
        drive(&mut prepared, &mut device)
            .unwrap_or_else(|e| panic!("app {version:?}: {:?} {:?}", e.kind, e.reason));
        let signed = Pczt::parse(prepared.session.finish().expect("finish").pczt_with_sigs())
            .expect("parses");
        Combiner::new(vec![pczt, signed])
            .combine()
            .unwrap_or_else(|e| panic!("app {version:?}: {e:?}"));
    }
}

/// An app newer than the pin reviews a memo it shows as a hash, as v3.12.0 does: a transfer whose
/// memo has a line break, an emoji or an accented letter signs for v3.12.1 and v3.12.0 alike,
/// instead of being refused as `AppTooOld` under the strictest set, which has no hashed memo review.
#[test]
fn an_app_above_3_12_0_signs_a_transfer_whose_memo_the_device_shows_as_a_hash() {
    let (major, minor, patch) = FIRMWARE_PIN;
    for memo in ["two\nlines", "thanks \u{1F600}", "caf\u{e9}"] {
        for version in [MIN_LEDGER_APP_VERSION, (major, minor, patch + 1)] {
            let mut wallet = ledger_wallet();
            let recipient = UnifiedSpendingKey::from_seed(
                wallet.st.network(),
                &[9; 32],
                zip32::AccountId::ZERO,
            )
            .expect("another key")
            .to_unified_full_viewing_key()
            .default_address(zcash_client_backend::keys::UnifiedAddressRequest::AllAvailableKeys)
            .expect("an address")
            .0;
            let memo_bytes =
                zcash_protocol::memo::MemoBytes::from_bytes(memo.as_bytes()).expect("a memo");
            let pczt =
                orchard_transfer_pczt_with_memo(&mut wallet, 100_000, &recipient, Some(memo_bytes));
            let bytes = pczt.clone().serialize().expect("serializes");
            let identity = device_identity().to_string();
            let firmware = firmware_version_reply(version);
            let mut prepared = new_sign_session(
                wallet.st.wallet(),
                request(&wallet, &bytes, &identity, &firmware),
            )
            .unwrap_or_else(|e| {
                panic!(
                    "app {version:?}, memo {memo:?}: {:?} {:?}",
                    e.kind, e.reason
                )
            });
            let mut device = software_device(&wallet, prepared.session.shaped_pczt().clone());
            device.version = version;
            drive(&mut prepared, &mut device).unwrap_or_else(|e| {
                panic!(
                    "app {version:?}, memo {memo:?}: {:?} {:?}",
                    e.kind, e.reason
                )
            });
            let signed = Pczt::parse(prepared.session.finish().expect("finish").pczt_with_sigs())
                .expect("parses");
            Combiner::new(vec![pczt, signed])
                .combine()
                .unwrap_or_else(|e| panic!("app {version:?}, memo {memo:?}: {e:?}"));
        }
    }
}

/// A zero-valued payment with a memo to another address, from a Ledger account on app 3.12.0 (and
/// on an app above it), is refused before the device: the app would settle the output as a dummy
/// and sign without showing it or its memo. A Maya swap's memo note has this shape.
#[test]
fn a_zero_valued_payment_with_a_memo_is_refused_before_the_device() {
    let (major, minor, patch) = FIRMWARE_PIN;
    for version in [MIN_LEDGER_APP_VERSION, (major, minor, patch + 1)] {
        let mut wallet = ledger_wallet();
        let recipient =
            UnifiedSpendingKey::from_seed(wallet.st.network(), &[9; 32], zip32::AccountId::ZERO)
                .expect("another key")
                .to_unified_full_viewing_key()
                .default_address(
                    zcash_client_backend::keys::UnifiedAddressRequest::AllAvailableKeys,
                )
                .expect("an address")
                .0;
        let memo = zcash_protocol::memo::MemoBytes::from_bytes(b"=:ETH.ETH:0xabc").expect("a memo");
        let pczt = orchard_transfer_pczt_with_memo(&mut wallet, 0, &recipient, Some(memo));
        let bytes = pczt.serialize().expect("serializes");
        let identity = device_identity().to_string();
        let firmware = firmware_version_reply(version);

        let error = match new_sign_session(
            wallet.st.wallet(),
            request(&wallet, &bytes, &identity, &firmware),
        ) {
            Ok(_) => panic!("app {version:?}: a session was built for an unreviewed output"),
            Err(error) => error,
        };
        assert_eq!(error.kind, Kind::TransactionNotSignable, "app {version:?}");
        assert!(
            error
                .reason
                .as_deref()
                .is_some_and(|reason| reason.contains("does not show zero-valued outputs")),
            "app {version:?}: {:?}",
            error.reason
        );
    }
}
