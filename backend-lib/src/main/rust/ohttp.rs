//! JNI surface of the shared Oblivious HTTP client core (`zodl-ohttp-client`), for the Android
//! preset (`ClientProfile::ANDROID`, profile id 1).
//!
//! The Kotlin transport (`OhttpTransport`) keeps the I/O, the key cache and the relay loop; everything protocol-shaped (key selection, signed-envelope verification,
//! Binary HTTP, HPKE, outer-status classification, size caps) is done here, by the core.
//!
//! Per request there are two native calls (a streamed answer: one more per read), plus one per
//! key fetch:
//!
//! - `verifyKeyConfig`: the signed envelope fetched from the relay, checked and reduced to the
//!   33 public bytes of the gateway key (`KeyConfig::to_bytes`).
//! - `encapsulate`: a request sealed to that key. The `ChunkedResponseOpener` (which holds the
//!   secret that opens the answer) is boxed and only an opaque `jlong` handle leaves Rust, so the
//!   secret is never copied into the JVM heap, where it could not be zeroized.
//! - `complete`: the relay's answer, classified and opened. It takes the handle **by value**
//!   (it reclaims the `Box` before anything else can fail), so the single-use rule of the core
//!   holds across the boundary. `openerFree` is the abandon path (the post itself failed).
//! - `streamOpen`, `streamPush`, `streamFinish`, `streamFree`: the same answer opened as it is
//!   read (`ChunkedResponseDecoder`). `streamOpen` spends the opener like `complete` and returns
//!   the handle of a stream; every chunk is opened as soon as it is complete and the head, body
//!   bytes and trailers it carried come back at once, so a server-streaming call delivers its
//!   first message long before the response ends.
//!
//! Every attempt must call `encapsulate` again: the gateway answers a repeated nonce with 409.
//! An outer `400`/`422` (`OUTCOME_REFETCH_KEY_CONFIG`) means: drop the kept key so that the next
//! request fetches it afresh, and fail this one. It is never sent again.
//!
//! A network's relay may be a list. `nativeRelayUrlFor` is the stable first relay: an identity
//! (gateway checks, the health route's key, the transport's own name), never a permission to
//! send. Whatever goes to a relay, that one included, is checked with `nativeRelayPermitted`
//! right before it is sent (a version 2 relay weights object may exclude any relay).
//! `nativeRelaysFor` gives all of them in configuration order, `nativeKeySourcesFor` the order a
//! key fetch tries them in, `nativeChooseRelayFor` the relay for one post, and
//! `nativeRelayNoteFailure` / `nativeRelayNoteSuccess` / `nativeRelayNoteAnswered` report how
//! that post went to the process-wide `RelaySelector`. `nativeChooseRelayForWhere` passes over the
//! relays the caller cannot send to now (its own pause of a relay).
//!
//! Error text is only ever the fixed `Display` of a core `Error` variant (plus names of the
//! arguments), never request or response content.

use std::ptr;
use std::time::{Duration, Instant};

use anyhow::anyhow;
use jni::{
    JNIEnv,
    objects::{JByteArray, JClass, JObject, JString, JValue},
    sys::{JNI_FALSE, JNI_TRUE, jboolean, jint, jlong, jobject, jobjectArray, jstring},
};
use zodl_ohttp_client::{
    BhttpRequest, ChunkedResponseDecoder, ChunkedResponseOpener, ClientProfile, Error, Field,
    KeyConfig, Network, OhttpNetworks, OuterOutcome, OuterResponse, PqFloor, RelayProbe,
    RelaySelector, ResponseEvent, SizeGuard, SuiteKeyConfig, check_size, classify_outer_response,
    encapsulate_chunked_request, encode_bhttp_request_for_suite, envelope_v2_url, pack_fields,
    signed_config_url, unpack_fields, verify_signed_config, verify_signed_config_with,
};

use crate::ohttp_config::installed_networks;
use crate::ohttp_pq;

use crate::utils::{
    self, catch_unwind, exception::unwrap_exc_or, java_bytes_to_rust, java_nullable_string_to_rust,
    java_string_to_rust,
};

/// Raised on the JVM for every failure of the core. The `(int, String)` constructor is part of
/// the JNI contract with the Kotlin class.
const OHTTP_EXCEPTION_CLASS: &str = "cash/z/ecc/android/sdk/internal/model/JniOhttpException";
const JNI_OHTTP_KEY: &str = "cash/z/ecc/android/sdk/internal/model/JniOhttpKey";
const JNI_OHTTP_SEALED: &str = "cash/z/ecc/android/sdk/internal/model/JniOhttpSealed";
const JNI_OHTTP_OUTCOME: &str = "cash/z/ecc/android/sdk/internal/model/JniOhttpOutcome";
const JNI_OHTTP_PROFILE: &str = "cash/z/ecc/android/sdk/internal/model/JniOhttpProfile";
const JNI_OHTTP_STREAM_EVENTS: &str = "cash/z/ecc/android/sdk/internal/model/JniOhttpStreamEvents";
const JNI_RELAY_CHOICE: &str = "cash/z/ecc/android/sdk/internal/model/JniRelayChoice";

// What failed, as the `kind` of `JniOhttpException`. Mirrored by `RustOhttpTool.kt`.
const KIND_OTHER: jint = 0;
const KIND_KEY_CONFIG: jint = 1;
const KIND_SEAL: jint = 2;
const KIND_OPEN: jint = 3;
const KIND_NOT_A_RESPONSE: jint = 4;
const KIND_BHTTP_FORMAT: jint = 5;
const KIND_TOO_LARGE: jint = 6;
const KIND_REFUSED: jint = 7;
const KIND_MEDIA_TYPE: jint = 8;
const KIND_ARGUMENT: jint = 9;
/// The anti-rollback state of the version 2 envelope failed: no source can give a key until the
/// app repairs it.
const KIND_ENVELOPE_STATE: jint = 10;

// What `complete` found, as the `kind` of `JniOhttpOutcome`. Mirrored by `RustOhttpTool.kt`.
const OUTCOME_RESPONSE: jint = 0;
const OUTCOME_REFETCH_KEY_CONFIG: jint = 1;
const OUTCOME_REFUSED: jint = 2;
const OUTCOME_WRONG_MEDIA_TYPE: jint = 3;

/// A failure to report to the JVM.
#[derive(Debug)]
struct Failure {
    kind: jint,
    message: String,
}

impl Failure {
    fn argument(message: &str) -> Self {
        Failure {
            kind: KIND_ARGUMENT,
            message: message.to_string(),
        }
    }
}

impl From<Error> for Failure {
    fn from(error: Error) -> Self {
        let kind = match &error {
            Error::KeyConfig(_) => KIND_KEY_CONFIG,
            Error::Seal(_) => KIND_SEAL,
            Error::Open => KIND_OPEN,
            Error::NotAResponse => KIND_NOT_A_RESPONSE,
            Error::BhttpFormat(_) => KIND_BHTTP_FORMAT,
            Error::TooLarge { .. } => KIND_TOO_LARGE,
            Error::Refused { .. } => KIND_REFUSED,
            Error::MediaType(_) => KIND_MEDIA_TYPE,
            _ => KIND_OTHER,
        };
        Failure {
            kind,
            message: error.to_string(),
        }
    }
}

impl From<ohttp_pq::AcceptError> for Failure {
    fn from(error: ohttp_pq::AcceptError) -> Self {
        match error {
            ohttp_pq::AcceptError::State(_) => Failure {
                kind: KIND_ENVELOPE_STATE,
                message: error.to_string(),
            },
            ohttp_pq::AcceptError::Refused(error) => error.into(),
            // `AcceptError` is non-exhaustive only for the lint: it has no other case.
            #[allow(unreachable_patterns)]
            _ => Failure {
                kind: KIND_OTHER,
                message: error.to_string(),
            },
        }
    }
}

/// Throws the typed `JniOhttpException` for `failure` and returns the error for the generic path
/// (which does not override the typed exception once one is pending).
fn raise(env: &mut JNIEnv, failure: Failure) -> anyhow::Error {
    utils::exception::throw_object(env, OHTTP_EXCEPTION_CLASS, |env| {
        let message = env.new_string(&failure.message)?;
        env.new_object(
            OHTTP_EXCEPTION_CLASS,
            "(ILjava/lang/String;)V",
            &[JValue::Int(failure.kind), JValue::Object(&message)],
        )
    });
    anyhow!("{}", failure.message)
}

fn profile_by_id(id: jint) -> Result<ClientProfile, Failure> {
    u32::try_from(id)
        .ok()
        .and_then(ClientProfile::by_id)
        .ok_or_else(|| Failure::argument("unknown OHTTP client profile"))
}

/// The response opener behind a handle returned by `encapsulate`.
fn opener_handle(opener: ChunkedResponseOpener) -> jlong {
    Box::into_raw(Box::new(opener)).expose_provenance() as jlong
}

/// Reclaims the opener behind `handle`, or `None` for the null handle.
///
/// # Safety
///
/// `handle` must be 0 or a handle returned by [`opener_handle`] that has not been passed to this
/// function before. The Kotlin wrapper guarantees it by swapping its handle field for 0 before
/// every call (`AtomicLong.getAndSet(0)`).
unsafe fn take_opener(handle: jlong) -> Option<ChunkedResponseOpener> {
    let ptr = ptr::with_exposed_provenance_mut::<ChunkedResponseOpener>(handle as usize);
    if ptr.is_null() {
        None
    } else {
        // SAFETY: by the contract above, `ptr` came from `Box::into_raw` and is reclaimed once.
        Some(*unsafe { Box::from_raw(ptr) })
    }
}

/// The network the gateway at `host` serves, under `profile`'s rule.
///
/// The gateway hosts are the configuration the app installed (`ohttp_config.rs`); a host that is
/// the gateway of no configured network (every host, while none is installed) is a
/// key-configuration failure: OHTTP is unavailable for it.
fn network_of(
    profile: &ClientProfile,
    networks: &OhttpNetworks,
    host: &str,
) -> Result<Network, Failure> {
    Ok(profile.network_rule.network_for(networks, host)?)
}

/// [`network_of`] under the rule every preset uses (`NetworkRule::KnownHosts`).
fn known_network_of(networks: &OhttpNetworks, host: &str) -> Result<Network, Failure> {
    network_of(&ClientProfile::ANDROID, networks, host)
}

/// The failure for a network without an installed configuration: the DNS source is off for it.
fn no_dns_name(network: Network) -> Failure {
    Failure {
        kind: KIND_KEY_CONFIG,
        message: format!(
            "OHTTP unavailable: no key configuration DNS name configured for {}",
            network.as_str()
        ),
    }
}

/// A checked gateway key: `SuiteKeyConfig::to_bytes` of the configuration (33 bytes classic,
/// as before; `HYBRID_KEY_BYTES` hybrid), the floor it was checked under and its suite's KEM id.
struct VerifiedKey {
    key: Vec<u8>,
    config: SuiteKeyConfig,
    floor: PqFloor,
    suite: ohttp_pq::SuiteCode,
    not_after: u64,
    network: &'static str,
    /// Whether the envelope gave a version 2 relay weights object that was taken (or is the one
    /// held): a key fetch whose envelope gave none looks for the object alone elsewhere.
    weights_supplied: ohttp_pq::WeightsObject,
}

impl VerifiedKey {
    fn new(config: SuiteKeyConfig, floor: PqFloor, not_after: u64, network: Network) -> Self {
        VerifiedKey {
            key: config.to_bytes(),
            suite: ohttp_pq::SuiteCode::of(config.suite()),
            config,
            floor,
            not_after,
            network: network.as_str(),
            weights_supplied: ohttp_pq::WeightsObject::NotSupplied,
        }
    }
}

/// The gateway key in the signed envelope `json` fetched from the relay, for the gateway
/// `host` of `networks`. `signer` replaces the network's configured signing key (tests only; the
/// JNI entry point always passes `None`).
fn verify_key_config_with(
    profile: &ClientProfile,
    networks: &OhttpNetworks,
    host: &str,
    json: &[u8],
    now_secs: u64,
    signer: Option<&zodl_ohttp_client::VerifyingKey>,
) -> Result<VerifiedKey, Failure> {
    let network = network_of(profile, networks, host)?;
    let signed = match signer {
        None => verify_signed_config(networks, json, network, now_secs, &profile.signed_config)?,
        Some(signer) => verify_signed_config_with(
            json,
            network.as_str(),
            signer,
            now_secs,
            &profile.signed_config,
        )?,
    };
    // A document without a hybrid entry is read exactly as `KeyConfig::select_with` reads it.
    let floor = networks
        .get(network)
        .map_or(PqFloor::None, |c| c.pq_floor())
        .max(ohttp_pq::pq_floor(network));
    let key = ohttp_pq::select_key(&signed.document, &profile.key_selection, floor)?;
    Ok(VerifiedKey::new(key, floor, signed.not_after, network))
}

/// The gateway key in the key-configuration envelope `body` fetched for the gateway `host`: the
/// version 2 envelope for a network that requires it (`ohttp_pq::configure_envelope_v2`; a
/// version 1 envelope is then refused), else the signed version 1 envelope. The key is recorded
/// as the network's (`ohttp_pq::register_key_at`).
fn verify_key_config(
    profile: &ClientProfile,
    networks: &OhttpNetworks,
    host: &str,
    body: &[u8],
    now_secs: u64,
) -> Result<VerifiedKey, Failure> {
    let network = network_of(profile, networks, host)?;
    // The epoch is read first: a key verified under settings replaced meanwhile is returned
    // but not registered (its floor may be that of the settings before), and a sealing to it
    // is then held to the floor of an unregistered key (`ohttp_pq::floor_for`).
    let epoch = ohttp_pq::config_epoch();
    let verified = match ohttp_pq::envelope_v2_with_state(network) {
        Some((verifier, state)) => {
            let key = ohttp_pq::accept_envelope_v2(
                &verifier,
                &state,
                body,
                now_secs,
                &profile.key_selection,
                networks.get(network),
            )?;
            VerifiedKey {
                weights_supplied: key.weights_supplied,
                ..VerifiedKey::new(key.config, key.floor, key.not_after, network)
            }
        }
        None => verify_key_config_with(profile, networks, host, body, now_secs, None)?,
    };
    ohttp_pq::register_key_at(epoch, network, &verified.config, verified.floor);
    Ok(verified)
}

/// The key-configuration envelope `body` of another source, taken for its version 2 relay
/// weights object alone (`ohttp_relay_sources`): verified and accepted like any other envelope
/// of the gateway `host`'s network (both signatures, the anti-rollback state), its object handed
/// to the configuration, its key neither returned nor recorded. Whether it gave a valid object.
/// False for a network without the version 2 envelope.
fn take_relay_weights(
    profile: &ClientProfile,
    networks: &OhttpNetworks,
    host: &str,
    body: &[u8],
    now_secs: u64,
) -> Result<ohttp_pq::WeightsObject, Failure> {
    let network = network_of(profile, networks, host)?;
    let Some((verifier, state)) = ohttp_pq::envelope_v2_with_state(network) else {
        return Ok(ohttp_pq::WeightsObject::NotSupplied);
    };
    let accepted = ohttp_pq::accept_envelope_v2(
        &verifier,
        &state,
        body,
        now_secs,
        &profile.key_selection,
        networks.get(network),
    )?;
    Ok(accepted.weights_supplied)
}

/// The relays to fetch the signed key configuration of the gateway `host` through, in the order
/// to try them (`ohttp_relay_sources::key_sources`). Empty for a host that is no configured
/// gateway.
fn key_sources_of(profile: &ClientProfile, networks: &OhttpNetworks, host: &str) -> Vec<String> {
    networks
        .network_of_host(host)
        .and_then(|network| networks.get(network))
        .map(|config| crate::ohttp_relay_sources::key_sources(config, profile.signed_config_url))
        .unwrap_or_default()
}

/// The relays to ask for the relay weights object alone after a key fetch for the gateway
/// `host` (`ohttp_relay_sources::weights_only_sources`): empty unless one is due.
fn weights_only_sources_of(networks: &OhttpNetworks, host: &str, now_secs: u64) -> Vec<String> {
    networks
        .network_of_host(host)
        .and_then(|network| networks.get(network))
        .map(|config| crate::ohttp_relay_sources::weights_only_sources(config, now_secs))
        .unwrap_or_default()
}

/// Why a `String[]` could not be passed over the JNI boundary.
#[derive(Debug)]
#[non_exhaustive]
enum StringArrayError {
    /// A JNI call failed (a Java exception may be pending).
    Jni(jni::errors::Error),
    /// The array has more elements than the other side of the boundary can index.
    Length,
}

impl std::fmt::Display for StringArrayError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Jni(error) => write!(f, "a JNI call on a String[] failed: {error}"),
            Self::Length => f.write_str("a String[] is too long to cross the JNI boundary"),
        }
    }
}

impl std::error::Error for StringArrayError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Jni(error) => Some(error),
            Self::Length => None,
        }
    }
}

impl From<jni::errors::Error> for StringArrayError {
    fn from(error: jni::errors::Error) -> Self {
        Self::Jni(error)
    }
}

/// `strings` as a Java `String[]`.
fn new_string_array(
    env: &mut JNIEnv<'_>,
    strings: &[String],
) -> Result<jobjectArray, StringArrayError> {
    let length = jint::try_from(strings.len()).map_err(|_| StringArrayError::Length)?;
    let array = env.new_object_array(length, "java/lang/String", JObject::null())?;
    for (i, string) in (0..length).zip(strings) {
        let string = env.new_string(string)?;
        env.set_object_array_element(&array, i, &string)?;
        env.delete_local_ref(string)?;
    }
    Ok(array.into_raw())
}

/// [`key_sources_of`] for the JVM, as a `String[]`.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeKeySourcesFor<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    profile: jint,
    gateway_host: JString<'local>,
) -> jobjectArray {
    let res = catch_unwind(&mut env, |env| {
        let profile = profile_by_id(profile).map_err(|f| raise(env, f))?;
        let gateway_host = java_string_to_rust(env, &gateway_host)?;
        let sources = key_sources_of(&profile, &installed_networks(), &gateway_host);
        Ok(new_string_array(env, &sources)?)
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// [`weights_only_sources_of`] for the JVM, as a `String[]`.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeRelayWeightsSources<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    gateway_host: JString<'local>,
    now_secs: jlong,
) -> jobjectArray {
    let res = catch_unwind(&mut env, |env| {
        let gateway_host = java_string_to_rust(env, &gateway_host)?;
        let now_secs = u64::try_from(now_secs)
            .map_err(|_| raise(env, Failure::argument("a negative time")))?;
        let sources = weights_only_sources_of(&installed_networks(), &gateway_host, now_secs);
        Ok(new_string_array(env, &sources)?)
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// [`take_relay_weights`] for the JVM. An envelope that is refused throws as a key
/// configuration that fails verification does.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeTakeRelayWeights<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    profile: jint,
    gateway_host: JString<'local>,
    envelope: JByteArray<'local>,
    now_secs: jlong,
) -> jboolean {
    let res = catch_unwind(&mut env, |env| {
        let profile = profile_by_id(profile).map_err(|f| raise(env, f))?;
        let host = java_string_to_rust(env, &gateway_host)?;
        let envelope = java_bytes_to_rust(env, &envelope)?;
        let now_secs = u64::try_from(now_secs)
            .map_err(|_| raise(env, Failure::argument("a negative time")))?;
        let supplied =
            take_relay_weights(&profile, &installed_networks(), &host, &envelope, now_secs)
                .map_err(|f| raise(env, f))?;
        Ok(if supplied == ohttp_pq::WeightsObject::Supplied {
            JNI_TRUE
        } else {
            JNI_FALSE
        })
    });
    unwrap_exc_or(&mut env, res, JNI_FALSE)
}

/// The request the Kotlin side describes, with its headers unpacked.
fn request_from_parts(
    method: Vec<u8>,
    scheme: Vec<u8>,
    authority: Vec<u8>,
    path: Vec<u8>,
    packed_headers: &[u8],
    body: Vec<u8>,
) -> Result<BhttpRequest, Failure> {
    Ok(BhttpRequest {
        method,
        scheme,
        authority,
        path,
        headers: unpack_fields(packed_headers)?,
        body,
    })
}

/// `request` sealed to `key` (a `VerifiedKey::key`), and the handle of what opens its answer:
/// [`encapsulate_pinned`] of a request not sealed before.
#[cfg(test)]
fn encapsulate(
    profile: &ClientProfile,
    key: &[u8],
    request: &BhttpRequest,
) -> Result<(Vec<u8>, jlong), Failure> {
    encapsulate_pinned(profile, key, request, ohttp_pq::SuiteCode::UNPINNED, None)
        .map(|(sealed, handle, _)| (sealed, handle))
}

/// `request` sealed to `key` (a `VerifiedKey::key`: 33 bytes classic, `HYBRID_KEY_BYTES`
/// hybrid), the handle of what opens its answer and the KEM id of the suite it was sealed under.
/// `pinned` is the KEM id an earlier attempt of the same request returned
/// (`ohttp_pq::SuiteCode::UNPINNED` for the first): an attempt under another suite is refused, and so
/// is a suite below the floor of the key's network. `network` is the network of the gateway the
/// request goes to, when the caller names it: a key that is not a network's registered one is
/// then held to that network's floor (`ohttp_pq::floor_for`), not to the strictest one.
///
/// A classic key is sealed exactly as before (the same encoding, padding and HPKE calls). A
/// hybrid key is sealed with a prepared context of the pool when one is ready, else inline.
fn encapsulate_pinned(
    profile: &ClientProfile,
    key: &[u8],
    request: &BhttpRequest,
    pinned: ohttp_pq::SuiteCode,
    network: Option<Network>,
) -> Result<(Vec<u8>, jlong, ohttp_pq::SuiteCode), Failure> {
    let config = SuiteKeyConfig::from_bytes(key).ok_or_else(|| {
        Failure::argument("a gateway key is the 33 bytes of a classic key or a hybrid key")
    })?;
    let mut pin = pinned.pin()?;
    let floor = ohttp_pq::floor_for(&config, network);
    let suite = ohttp_pq::SuiteCode::of(config.suite());
    let max = profile.limits.max_sealed_request_bytes;
    let (sealed, opener) = match &config {
        SuiteKeyConfig::X25519(_) => {
            ohttp_pq::admit_classic(floor, &mut pin)?;
            let key = KeyConfig::from_bytes(key)
                .ok_or_else(|| Failure::argument("a gateway key is 33 bytes long"))?;
            let bhttp = zodl_ohttp_client::encode_bhttp_request(request, &profile.encode)?;
            // The gateway and the relay answer 413 above the cap: refuse here, before the HPKE
            // work on the plaintext (the sealed body is longer still) and exactly on the sealed
            // body.
            check_size(bhttp.len(), max)?;
            encapsulate_chunked_request(&key, &bhttp)?
        }
        _ => {
            let bhttp = encode_bhttp_request_for_suite(request, &profile.encode, config.suite())?;
            check_size(bhttp.len(), max)?;
            ohttp_pq::seal(&config, floor, &mut pin, &bhttp)?
        }
    };
    check_size(sealed.len(), max)?;
    Ok((sealed, opener_handle(opener), suite))
}

/// What `complete` found.
struct Outcome {
    kind: jint,
    status: jint,
    headers: Vec<u8>,
    trailers: Vec<u8>,
    body: Vec<u8>,
    detail: Option<String>,
}

impl Outcome {
    fn without_response(kind: jint, status: jint, detail: Option<String>) -> Self {
        Outcome {
            kind,
            status,
            headers: Vec::new(),
            trailers: Vec::new(),
            body: Vec::new(),
            detail,
        }
    }
}

/// The relay's answer (`status`, `content_type`, `body`), classified under the profile and, if
/// sealed, opened with `opener`, which is spent whatever the outcome.
fn complete(
    profile: &ClientProfile,
    opener: Option<ChunkedResponseOpener>,
    status: jint,
    content_type: Option<&str>,
    body: &[u8],
    attempt: jint,
) -> Result<Outcome, Failure> {
    let opener = opener.ok_or_else(|| Failure::argument("the response opener is already spent"))?;
    let status = u16::try_from(status).map_err(|_| Failure::argument("not an HTTP status"))?;
    let attempt =
        u32::try_from(attempt).map_err(|_| Failure::argument("a negative attempt number"))?;

    // Classify the outer response
    let outer_outcome = classify_outer_response(
        &profile.outer,
        &OuterResponse {
            status,
            content_type,
            body,
        },
        attempt,
    );

    Ok(match outer_outcome {
        OuterOutcome::Sealed => {
            // Whether a 200 without the chunked media type is still opened is the outer
            // policy's call (`OuterPolicy::ANDROID` does not require it), made above; here the
            // sealed body is opened, and one that does not open is an error.
            check_size(body.len(), profile.limits.max_sealed_response_bytes)?;
            let response = opener.open_response(body)?;

            Outcome {
                kind: OUTCOME_RESPONSE,
                status: jint::from(response.status),
                headers: packed(response.headers)?,
                trailers: pack_fields(&[])?, // Trailers are already appended to headers
                body: response.body,
                detail: None,
            }
        }
        OuterOutcome::RefetchKeyConfig => {
            Outcome::without_response(OUTCOME_REFETCH_KEY_CONFIG, status.into(), None)
        }
        OuterOutcome::Refused { status, detail } => {
            Outcome::without_response(OUTCOME_REFUSED, status.into(), Some(detail))
        }
        OuterOutcome::WrongMediaType { content_type } => {
            Outcome::without_response(OUTCOME_WRONG_MEDIA_TYPE, status.into(), Some(content_type))
        }
    })
}

/// The sealed answer of an outer 200, opened as it is read: the decoder and the running size
/// of what has been read, against the profile's cap.
struct ResponseStream {
    decoder: ChunkedResponseDecoder,
    guard: SizeGuard,
}

/// The events one `push` or `finish` produced, gathered for the JVM: the head (at most one per
/// response), the body bytes, the trailer section and whether the response ended.
#[derive(Debug, Default)]
struct StreamEvents {
    head: Option<(u16, Vec<u8>)>,
    body: Vec<u8>,
    trailers: Option<Vec<u8>>,
    end: bool,
}

fn packed(fields: Vec<(String, String)>) -> Result<Vec<u8>, Failure> {
    let fields: Vec<Field> = fields
        .into_iter()
        .map(|(name, value)| (name.into_bytes(), value.into_bytes()))
        .collect();
    Ok(pack_fields(&fields)?)
}

fn gather(events: Vec<ResponseEvent>) -> Result<StreamEvents, Failure> {
    let mut gathered = StreamEvents::default();
    for event in events {
        match event {
            ResponseEvent::Head { status, headers } => {
                gathered.head = Some((status, packed(headers)?));
            }
            ResponseEvent::Data(data) => gathered.body.extend_from_slice(&data),
            ResponseEvent::Trailers(trailers) => gathered.trailers = Some(packed(trailers)?),
            ResponseEvent::End => gathered.end = true,
        }
    }
    Ok(gathered)
}

/// Starts opening the relay's answer as it arrives. The outer response is classified first
/// (`status`, `content_type`; the body is not read yet), and `opener` is spent whatever happens.
fn open_stream(
    profile: &ClientProfile,
    opener: Option<ChunkedResponseOpener>,
    status: jint,
    content_type: Option<&str>,
    attempt: jint,
) -> Result<ResponseStream, Failure> {
    let opener = opener.ok_or_else(|| Failure::argument("the response opener is already spent"))?;
    let status = u16::try_from(status).map_err(|_| Failure::argument("not an HTTP status"))?;
    let attempt =
        u32::try_from(attempt).map_err(|_| Failure::argument("a negative attempt number"))?;
    let outcome = classify_outer_response(
        &profile.outer,
        &OuterResponse {
            status,
            content_type,
            body: &[],
        },
        attempt,
    );
    match outcome {
        OuterOutcome::Sealed => Ok(ResponseStream {
            decoder: opener.decoder(),
            guard: profile.limits.response_guard(),
        }),
        OuterOutcome::WrongMediaType { .. } => Err(Failure {
            kind: KIND_MEDIA_TYPE,
            message: "the relay's answer is not a sealed response".to_string(),
        }),
        OuterOutcome::RefetchKeyConfig | OuterOutcome::Refused { .. } => Err(Failure {
            kind: KIND_REFUSED,
            message: "the relay refused the request".to_string(),
        }),
    }
}

impl ResponseStream {
    /// More sealed bytes: counted against the cap before they are buffered, then opened as far
    /// as they complete chunks.
    fn push(&mut self, bytes: &[u8]) -> Result<StreamEvents, Failure> {
        self.guard.push(bytes.len())?;
        gather(self.decoder.push(bytes)?)
    }

    /// The body ended: the final chunk is opened and the message must be complete.
    fn finish(&mut self) -> Result<StreamEvents, Failure> {
        gather(self.decoder.finish()?)
    }
}

fn stream_handle(stream: ResponseStream) -> jlong {
    Box::into_raw(Box::new(stream)).expose_provenance() as jlong
}

/// The stream behind `handle`, borrowed for one call.
///
/// # Safety
///
/// `handle` must be 0 or a handle returned by [`stream_handle`] that has not been freed, and no
/// other call may use it at the same time. The Kotlin wrapper holds a lock around every call
/// and swaps its handle for 0 when it frees it.
unsafe fn borrow_stream<'a>(handle: jlong) -> Result<&'a mut ResponseStream, Failure> {
    let ptr = ptr::with_exposed_provenance_mut::<ResponseStream>(handle as usize);
    // SAFETY: by the contract above, `ptr` is null or a live `Box` used by this call alone.
    unsafe { ptr.as_mut() }.ok_or_else(|| Failure::argument("the response stream is closed"))
}

/// Frees the stream behind `handle`; 0 is a no-op.
///
/// # Safety
///
/// As for [`borrow_stream`], and `handle` is not used again.
unsafe fn free_stream(handle: jlong) {
    let ptr = ptr::with_exposed_provenance_mut::<ResponseStream>(handle as usize);
    if !ptr.is_null() {
        // SAFETY: by the contract above, `ptr` came from `Box::into_raw` and is reclaimed once.
        drop(unsafe { Box::from_raw(ptr) });
    }
}

/// What the Kotlin transport needs to know about the preset.
struct ProfileInfo {
    post_headers: Vec<u8>,
    key_fetch_headers: Vec<u8>,
    max_sealed_response: jlong,
    max_key_config: jlong,
    cache_refresh_margin_secs: jlong,
    drop_before_refetch: bool,
    trace_on_key_fetch: bool,
    body_window: jint,
}

fn profile_info(profile: &ClientProfile) -> Result<ProfileInfo, Failure> {
    let fields = |headers: Vec<(&'static str, String)>| -> Result<Vec<u8>, Failure> {
        let fields: Vec<Field> = headers
            .into_iter()
            .map(|(name, value)| (name.as_bytes().to_vec(), value.into_bytes()))
            .collect();
        Ok(pack_fields(&fields)?)
    };
    let limit =
        |limit: Option<usize>| limit.map_or(-1, |n| jlong::try_from(n).unwrap_or(jlong::MAX));
    Ok(ProfileInfo {
        post_headers: fields(profile.headers.relay_post(None))?,
        key_fetch_headers: fields(profile.headers.key_fetch_signed(None))?,
        max_sealed_response: limit(profile.limits.max_sealed_response_bytes),
        // The version 2 envelope may be up to `MAX_ENVELOPE_V2_BYTES`; a version 1 envelope is
        // still held to the profile's limit when it is verified.
        max_key_config: limit(
            profile
                .limits
                .max_key_config_bytes
                .map(|n| n.max(zodl_ohttp_client::MAX_ENVELOPE_V2_BYTES)),
        ),
        cache_refresh_margin_secs: jlong::try_from(profile.cache.refresh_margin_secs)
            .unwrap_or(jlong::MAX),
        drop_before_refetch: profile.cache.drop_before_refetch,
        trace_on_key_fetch: profile.headers.trace_on_key_fetch,
        body_window: profile
            .outer
            .body_window
            .map_or(-1, |n| jint::try_from(n).unwrap_or(jint::MAX)),
    })
}

fn jboolean_of(value: bool) -> JValue<'static, 'static> {
    JValue::Bool(if value { JNI_TRUE } else { JNI_FALSE })
}

/// Checks the key configuration envelope fetched from the relay (or DNS) and returns the gateway
/// key: `JniOhttpKey(key: ByteArray /* 33 classic, HYBRID_KEY_BYTES hybrid */, notAfter: Long,
/// network: String, suite: Int /* the KEM id */)`. A network that requires the version 2
/// envelope accepts only that one.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_verifyKeyConfig<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    profile: jint,
    gateway_host: JString<'local>,
    json: JByteArray<'local>,
    now_secs: jlong,
) -> jobject {
    let res = catch_unwind(&mut env, |env| {
        let profile = profile_by_id(profile).map_err(|f| raise(env, f))?;
        let host = java_string_to_rust(env, &gateway_host)?;
        let json = java_bytes_to_rust(env, &json)?;
        let now_secs = u64::try_from(now_secs)
            .map_err(|_| raise(env, Failure::argument("a negative time")))?;
        let networks = installed_networks();
        let verified = verify_key_config(&profile, &networks, &host, &json, now_secs)
            .map_err(|f| raise(env, f))?;

        let key = env.byte_array_from_slice(&verified.key)?;
        let network = env.new_string(verified.network)?;
        Ok(env
            .new_object(
                JNI_OHTTP_KEY,
                "([BJLjava/lang/String;IZ)V",
                &[
                    (&key).into(),
                    JValue::Long(jlong::try_from(verified.not_after).unwrap_or(jlong::MAX)),
                    (&network).into(),
                    JValue::Int(jint::from(verified.suite.kem_id())),
                    // A plain flag across the JNI boundary.
                    JValue::Bool(u8::from(
                        verified.weights_supplied == ohttp_pq::WeightsObject::Supplied,
                    )),
                ],
            )?
            .into_raw())
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// Seals a request to the gateway key: `JniOhttpSealed(body: ByteArray, opener: Long, suite:
/// Int)`. Every attempt calls this again, with `pinnedSuite` the `suite` the request's first
/// attempt returned (0 for the first): a later attempt is never sealed under another suite.
/// `opener` is spent by `complete` or freed by `openerFree`.
#[allow(clippy::too_many_arguments)]
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_encapsulate<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    profile: jint,
    key: JByteArray<'local>,
    method: JByteArray<'local>,
    scheme: JByteArray<'local>,
    authority: JByteArray<'local>,
    path: JByteArray<'local>,
    headers: JByteArray<'local>,
    body: JByteArray<'local>,
    pinned_suite: jint,
    gateway_host: JString<'local>,
) -> jobject {
    let res = catch_unwind(&mut env, |env| {
        let profile = profile_by_id(profile).map_err(|f| raise(env, f))?;
        let pinned = u16::try_from(pinned_suite)
            .map(ohttp_pq::SuiteCode::from_kem_id)
            .map_err(|_| raise(env, Failure::argument("not a suite")))?;
        // The network of the gateway the request goes to, when the caller names it (null: not
        // named): a host that is no configured gateway names none.
        let network = if gateway_host.is_null() {
            None
        } else {
            let host = java_string_to_rust(env, &gateway_host)?;
            installed_networks().network_of_host(&host.to_ascii_lowercase())
        };
        let key = java_bytes_to_rust(env, &key)?;
        let request = request_from_parts(
            java_bytes_to_rust(env, &method)?,
            java_bytes_to_rust(env, &scheme)?,
            java_bytes_to_rust(env, &authority)?,
            java_bytes_to_rust(env, &path)?,
            &java_bytes_to_rust(env, &headers)?,
            java_bytes_to_rust(env, &body)?,
        )
        .map_err(|f| raise(env, f))?;
        let (sealed, handle, suite) = encapsulate_pinned(&profile, &key, &request, pinned, network)
            .map_err(|f| raise(env, f))?;

        // From here on the handle is owned by this function: free it if the result cannot be
        // built, or it would leak.
        let built = env
            .byte_array_from_slice(&sealed)
            .map_err(anyhow::Error::from)
            .and_then(|sealed| {
                env.new_object(
                    JNI_OHTTP_SEALED,
                    "([BJI)V",
                    &[
                        (&sealed).into(),
                        JValue::Long(handle),
                        JValue::Int(jint::from(suite.kem_id())),
                    ],
                )
                .map_err(anyhow::Error::from)
            });
        match built {
            Ok(object) => Ok(object.into_raw()),
            Err(e) => {
                drop(unsafe { take_opener(handle) });
                Err(e)
            }
        }
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// Classifies the relay's answer and opens it:
/// `JniOhttpOutcome(kind, status, headers, trailers, body, detail)`. Spends `opener` whatever
/// happens, a thrown exception included.
#[allow(clippy::too_many_arguments)]
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_complete<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    profile: jint,
    opener: jlong,
    outer_status: jint,
    content_type: JString<'local>,
    body: JByteArray<'local>,
    attempt: jint,
) -> jobject {
    let res = catch_unwind(&mut env, |env| {
        // Before anything else can fail: the handle is spent from here on.
        // SAFETY: the Kotlin wrapper passes each handle once (see `take_opener`).
        let opener = unsafe { take_opener(opener) };
        let profile = profile_by_id(profile).map_err(|f| raise(env, f))?;
        let content_type = java_nullable_string_to_rust(env, &content_type)?;
        let body = java_bytes_to_rust(env, &body)?;
        let outcome = complete(
            &profile,
            opener,
            outer_status,
            content_type.as_deref(),
            &body,
            attempt,
        )
        .map_err(|f| raise(env, f))?;
        drop(body);

        let headers = env.byte_array_from_slice(&outcome.headers)?;
        let trailers = env.byte_array_from_slice(&outcome.trailers)?;
        let content = env.byte_array_from_slice(&outcome.body)?;
        let detail: JObject = match &outcome.detail {
            Some(detail) => env.new_string(detail)?.into(),
            None => JObject::null(),
        };
        Ok(env
            .new_object(
                JNI_OHTTP_OUTCOME,
                "(II[B[B[BLjava/lang/String;)V",
                &[
                    JValue::Int(outcome.kind),
                    JValue::Int(outcome.status),
                    (&headers).into(),
                    (&trailers).into(),
                    (&content).into(),
                    (&detail).into(),
                ],
            )?
            .into_raw())
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// Frees an opener whose `complete` will never be called (the post failed). 0 is a no-op.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_openerFree<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    opener: jlong,
) {
    let res = catch_unwind(&mut env, |_| {
        // SAFETY: the Kotlin wrapper passes each handle once (see `take_opener`).
        drop(unsafe { take_opener(opener) });
        Ok(())
    });
    unwrap_exc_or(&mut env, res, ())
}

/// Starts opening an outer 200 as it is read; returns the handle of the stream, which
/// `streamPush` and `streamFinish` use and `streamFree` frees. Spends `opener` whatever happens.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_streamOpen<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    profile: jint,
    opener: jlong,
    outer_status: jint,
    content_type: JString<'local>,
    attempt: jint,
) -> jlong {
    let res = catch_unwind(&mut env, |env| {
        // SAFETY: the Kotlin wrapper passes each handle once (see `take_opener`).
        let opener = unsafe { take_opener(opener) };
        let profile = profile_by_id(profile).map_err(|f| raise(env, f))?;
        let content_type = java_nullable_string_to_rust(env, &content_type)?;
        let stream = open_stream(
            &profile,
            opener,
            outer_status,
            content_type.as_deref(),
            attempt,
        )
        .map_err(|f| raise(env, f))?;
        Ok(stream_handle(stream))
    });
    unwrap_exc_or(&mut env, res, 0)
}

fn stream_events_object(env: &mut JNIEnv, events: StreamEvents) -> anyhow::Result<jobject> {
    let (status, headers): (jint, JObject) = match &events.head {
        Some((status, headers)) => (
            jint::from(*status),
            env.byte_array_from_slice(headers)?.into(),
        ),
        None => (-1, JObject::null()),
    };
    let trailers: JObject = match &events.trailers {
        Some(trailers) => env.byte_array_from_slice(trailers)?.into(),
        None => JObject::null(),
    };
    let body = env.byte_array_from_slice(&events.body)?;
    Ok(env
        .new_object(
            JNI_OHTTP_STREAM_EVENTS,
            "(I[B[B[BZ)V",
            &[
                JValue::Int(status),
                (&headers).into(),
                (&body).into(),
                (&trailers).into(),
                jboolean_of(events.end),
            ],
        )?
        .into_raw())
}

/// More of the sealed body: `JniOhttpStreamEvents(status, headers, body, trailers, end)` for
/// what it completed (`status` -1 and `headers` null until the head has been read).
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_streamPush<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    stream: jlong,
    bytes: JByteArray<'local>,
) -> jobject {
    let res = catch_unwind(&mut env, |env| {
        let bytes = java_bytes_to_rust(env, &bytes)?;
        // SAFETY: the Kotlin wrapper serialises the calls on a handle (see `borrow_stream`).
        let events = unsafe { borrow_stream(stream) }
            .and_then(|stream| stream.push(&bytes))
            .map_err(|f| raise(env, f))?;
        stream_events_object(env, events)
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// The sealed body ended: the events of the final chunk, `end` true, or the failure of an
/// incomplete or unauthenticated response.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_streamFinish<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    stream: jlong,
) -> jobject {
    let res = catch_unwind(&mut env, |env| {
        // SAFETY: the Kotlin wrapper serialises the calls on a handle (see `borrow_stream`).
        let events = unsafe { borrow_stream(stream) }
            .and_then(|stream| stream.finish())
            .map_err(|f| raise(env, f))?;
        stream_events_object(env, events)
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// Frees a stream (finished, failed or abandoned). 0 is a no-op.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_streamFree<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    stream: jlong,
) {
    let res = catch_unwind(&mut env, |_| {
        // SAFETY: the Kotlin wrapper frees each handle once, outside any other call on it.
        unsafe { free_stream(stream) };
        Ok(())
    });
    unwrap_exc_or(&mut env, res, ())
}

/// The URL of the signed key configuration of the relay at `relay_url`.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_signedConfigUrl<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    profile: jint,
    relay_url: JString<'local>,
) -> jstring {
    let res = catch_unwind(&mut env, |env| {
        let profile = profile_by_id(profile).map_err(|f| raise(env, f))?;
        let relay_url = java_string_to_rust(env, &relay_url)?;
        let url = signed_config_url(&relay_url, profile.signed_config_url)
            .map_err(|e| raise(env, e.into()))?;
        Ok(env.new_string(url)?.into_raw())
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// Returns the relay URL for a given gateway host, in its canonical form
/// (`OhttpConfig::relay_url`), or null if the host is not the gateway of a network the installed
/// configuration turns on (OHTTP unavailable for it). There are no built-in values: the app
/// installs them (`ohttp_config.rs`).
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeRelayUrlFor<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    gateway_host: JString<'local>,
) -> jstring {
    let res = catch_unwind(&mut env, |env| {
        let gateway_host = java_string_to_rust(env, &gateway_host)?;
        match installed_networks().relay_for(&gateway_host) {
            Some(relay_url) => Ok(env.new_string(relay_url)?.into_raw()),
            None => Ok(ptr::null_mut()),
        }
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// The relays of the network whose gateway is `gateway_host`, canonical and in configuration
/// order: the first is `relay_for(gateway_host)`, the stable relay, and the others are where
/// its signed key configuration is fetched when it fails there. Empty when the host is the
/// gateway of no configured network.
fn relays_of(networks: &OhttpNetworks, gateway_host: &str) -> Vec<String> {
    networks
        .network_of_host(gateway_host)
        .and_then(|network| networks.get(network))
        .map(|config| {
            config
                .relays()
                .iter()
                .map(|relay| relay.url().to_owned())
                .collect()
        })
        .unwrap_or_default()
}

/// The instant a request was sent, `sent_nanos_ago` before `now`. The JVM measures the age on
/// its own monotonic clock and passes it as it reports, so no clock is shared across the
/// boundary; a negative age is `now`, and so is one longer than this clock can go back.
fn sent_at(now: Instant, sent_nanos_ago: jlong) -> Instant {
    let ago = Duration::from_nanos(u64::try_from(sent_nanos_ago).unwrap_or(0));
    now.checked_sub(ago).unwrap_or(now)
}

/// How one request posted through a relay went, as the relay selector is told.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum RelayOutcome {
    /// The sealed answer completed: ends that relay's hold.
    Success,
    /// The relay failed: holds it out of the choice (only where its list has another relay).
    Failure,
    /// An outer status about the request itself (`relay_status_answered`): the relay answered,
    /// which ends its probe after a hold, neither a success nor a failure.
    Answered,
}

/// The `RelayProbe` whose raw bits the JVM holds as a `long` (the same 64 bits, never a new value).
fn probe_from_jni(raw: jlong) -> RelayProbe {
    RelayProbe::from_raw(raw as u64)
}

/// The raw bits of `probe` as the JVM holds them: a `long` with the same 64 bits.
fn probe_to_jni(probe: RelayProbe) -> jlong {
    probe.to_raw() as jlong
}

/// Reports `outcome` of one request posted through `relay_url` with the `RelayProbe` of its
/// choice, sent `sent_nanos_ago` before now, to `selector`. Only the report of a relay's current
/// probe ends that probe; with `RelayProbe::NONE`, the report counts as one without a probe.
fn note_relay_outcome(
    selector: &RelaySelector,
    relay_url: &str,
    outcome: RelayOutcome,
    sent_nanos_ago: jlong,
    probe: RelayProbe,
) {
    let sent_at = sent_at(Instant::now(), sent_nanos_ago);
    match outcome {
        RelayOutcome::Success => selector.note_success_of_probe(relay_url, sent_at, probe),
        RelayOutcome::Failure => selector.note_failure_of_probe(relay_url, sent_at, probe),
        RelayOutcome::Answered => selector.note_answered_of(relay_url, probe),
    }
}

/// The relay to post one request to the gateway `gateway_host` through
/// (`OhttpNetworks::choose_relay_for_where`), passing over the relays in `ineligible`, which the
/// caller cannot send to now (its own pause of a relay, which the selector does not see): such a
/// relay is never returned and never let through as the probe after its hold. `None` when no
/// eligible relay can take the request now, or the host is not a configured gateway. The
/// `RelayProbe` goes with the request to its report.
fn choose_relay_excluding<'a>(
    networks: &'a OhttpNetworks,
    gateway_host: &str,
    ineligible: &[String],
) -> Option<(&'a str, RelayProbe)> {
    networks.choose_relay_for_where(gateway_host, |url| !ineligible.iter().any(|i| i == url))
}

/// The relays of the gateway `gateway_host` (see [`relays_of`]), as a `String[]`: empty when
/// the host is not the gateway of a network the installed configuration turns on.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeRelaysFor<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    gateway_host: JString<'local>,
) -> jobjectArray {
    let res = catch_unwind(&mut env, |env| {
        let gateway_host = java_string_to_rust(env, &gateway_host)?;
        let relays = relays_of(&installed_networks(), &gateway_host);
        let array = env.new_object_array(
            jint::try_from(relays.len())?,
            "java/lang/String",
            JObject::null(),
        )?;
        for (i, relay) in relays.iter().enumerate() {
            let relay = env.new_string(relay)?;
            env.set_object_array_element(&array, jint::try_from(i)?, relay)?;
        }
        Ok(array.into_raw())
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// The relay to post ONE request to the gateway `gateway_host` through
/// (`OhttpNetworks::choose_relay_for`): with a relay list a fresh random choice on every call,
/// passed on while the relay drawn is held out or paused; with one relay, that relay. Null when
/// the host is not a configured gateway. Never a key for a cache or a connection pool.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeChooseRelayFor<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    gateway_host: JString<'local>,
) -> jstring {
    let res = catch_unwind(&mut env, |env| {
        let gateway_host = java_string_to_rust(env, &gateway_host)?;
        match installed_networks().choose_relay_for(&gateway_host) {
            Some(relay_url) => Ok(env.new_string(relay_url)?.into_raw()),
            None => Ok(ptr::null_mut()),
        }
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// Whether a request or a key fetch may go through `relay_url` to the gateway `gateway_host` now:
/// one of the relays of its network and not excluded by a version 2 relay weights object
/// (`OhttpConfig::relay_permitted`). False for a host that is no configured gateway.
fn relay_permitted(networks: &OhttpNetworks, gateway_host: &str, relay_url: &str) -> bool {
    networks
        .network_of_host(gateway_host)
        .and_then(|network| networks.get(network))
        .is_some_and(|config| config.relay_permitted(relay_url))
}

/// [`relay_permitted`] for the JVM: checked immediately before a post or a key fetch goes out.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeRelayPermitted<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    gateway_host: JString<'local>,
    relay_url: JString<'local>,
) -> jboolean {
    let res = catch_unwind(&mut env, |env| {
        let gateway_host = java_string_to_rust(env, &gateway_host)?;
        let relay_url = java_string_to_rust(env, &relay_url)?;
        Ok(
            if relay_permitted(&installed_networks(), &gateway_host, &relay_url) {
                JNI_TRUE
            } else {
                JNI_FALSE
            },
        )
    });
    unwrap_exc_or(&mut env, res, JNI_FALSE)
}

/// Reports that the request posted through `relay_url` `sent_nanos_ago` nanoseconds ago, with the
/// raw `RelayProbe` bits `probe` of its choice, failed at the relay
/// (`RelaySelector::note_failure_of_probe`): no connection, a broken exchange, a
/// status for which `relay_status_fails_over` holds, an answer that is no sealed response or
/// does not open. The process-wide selector is the one the Slipstream engine's transport uses.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeRelayNoteFailure<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    relay_url: JString<'local>,
    sent_nanos_ago: jlong,
    probe: jlong,
) {
    let res = catch_unwind(&mut env, |env| {
        let relay_url = java_string_to_rust(env, &relay_url)?;
        note_relay_outcome(
            RelaySelector::global(),
            &relay_url,
            RelayOutcome::Failure,
            sent_nanos_ago,
            probe_from_jni(probe),
        );
        Ok(())
    });
    unwrap_exc_or(&mut env, res, ())
}

/// Reports that the sealed answer to the request posted through `relay_url` `sent_nanos_ago`
/// nanoseconds ago, with the raw `RelayProbe` bits `probe` of its choice, completed
/// (`RelaySelector::note_success_of_probe`).
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeRelayNoteSuccess<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    relay_url: JString<'local>,
    sent_nanos_ago: jlong,
    probe: jlong,
) {
    let res = catch_unwind(&mut env, |env| {
        let relay_url = java_string_to_rust(env, &relay_url)?;
        note_relay_outcome(
            RelaySelector::global(),
            &relay_url,
            RelayOutcome::Success,
            sent_nanos_ago,
            probe_from_jni(probe),
        );
        Ok(())
    });
    unwrap_exc_or(&mut env, res, ())
}

/// The relay for one post to the gateway `gateway_host`, passing over the relays of `ineligible`
/// (a `String[]` of relay URLs the caller cannot send to now): see [`choose_relay_excluding`].
/// `JniRelayChoice(url, probe)`, `probe` the raw bits of the choice's `RelayProbe` for the report;
/// null when no eligible relay can take the request now: the request fails locally, nothing sent.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeChooseRelayForWhere<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    gateway_host: JString<'local>,
    ineligible: jni::objects::JObjectArray<'local>,
) -> jobject {
    let res = catch_unwind(&mut env, |env| {
        let gateway_host = java_string_to_rust(env, &gateway_host)?;
        let count = env.get_array_length(&ineligible)?;
        let mut excluded = Vec::with_capacity(usize::try_from(count)?);
        for i in 0..count {
            let url = JString::from(env.get_object_array_element(&ineligible, i)?);
            excluded.push(java_string_to_rust(env, &url)?);
            env.delete_local_ref(url)?;
        }
        let networks = installed_networks();
        match choose_relay_excluding(&networks, &gateway_host, &excluded) {
            Some((relay_url, probe)) => {
                let url = JObject::from(env.new_string(relay_url)?);
                Ok(env
                    .new_object(
                        JNI_RELAY_CHOICE,
                        "(Ljava/lang/String;J)V",
                        &[(&url).into(), JValue::Long(probe_to_jni(probe))],
                    )?
                    .into_raw())
            }
            None => Ok(ptr::null_mut()),
        }
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// Reports that the request posted through `relay_url` with the raw `RelayProbe` bits `probe` of
/// its choice got an outer status about the request itself (`relay_status_answered`):
/// `RelaySelector::note_answered_of`, which ends the relay's probe after a hold and is neither a
/// success nor a failure. The request itself is not sent again.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeRelayNoteAnswered<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    relay_url: JString<'local>,
    probe: jlong,
) {
    let res = catch_unwind(&mut env, |env| {
        let relay_url = java_string_to_rust(env, &relay_url)?;
        note_relay_outcome(
            RelaySelector::global(),
            &relay_url,
            RelayOutcome::Answered,
            0,
            probe_from_jni(probe),
        );
        Ok(())
    });
    unwrap_exc_or(&mut env, res, ())
}

/// Whether an outer answer with `status` is a refusal about the request itself, reported with
/// `nativeRelayNoteAnswered` (`relay_status_answered`: `400`, `409`, `413`, `415`, `422`, `426`).
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeRelayStatusAnswered<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    status: jint,
) -> jboolean {
    let res = catch_unwind(&mut env, |_| {
        let answered = u16::try_from(status).is_ok_and(zodl_ohttp_client::relay_status_answered);
        Ok(if answered { JNI_TRUE } else { JNI_FALSE })
    });
    unwrap_exc_or(&mut env, res, JNI_FALSE)
}

/// Whether an outer answer with `status` holds its relay out of the choice
/// (`relay_status_fails_over`): `429`, any `5xx`, a redirect and the refusals that say the relay
/// cannot deliver (`401`, `403`, `404`, `405`, `407`, `421`).
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeRelayStatusFailsOver<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    status: jint,
) -> jboolean {
    let res = catch_unwind(&mut env, |_| {
        let fails_over =
            u16::try_from(status).is_ok_and(zodl_ohttp_client::relay_status_fails_over);
        Ok(if fails_over { JNI_TRUE } else { JNI_FALSE })
    });
    unwrap_exc_or(&mut env, res, JNI_FALSE)
}

/// The OHTTP client trace prefix a caller asked for, as this library honours it: only a build
/// with the `ohttp-trace` feature (QA and E2E, never a release library) sends trace ids at all.
#[cfg(feature = "ohttp-trace")]
pub(crate) fn gated_trace_prefix(prefix: Option<String>) -> Option<String> {
    prefix
}

/// The OHTTP client trace prefix a caller asked for, as this library honours it: only a build
/// with the `ohttp-trace` feature (QA and E2E, never a release library) sends trace ids at all.
#[cfg(not(feature = "ohttp-trace"))]
pub(crate) fn gated_trace_prefix(_prefix: Option<String>) -> Option<String> {
    None
}

/// Records that the relay at `relay_url` asked for `delay_ms` before the next request (an outer
/// 429's `Retry-After`), in the process-wide table the Slipstream engine's OHTTP transport reads
/// too. A shorter pause never cuts a running one short.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeRelayBackoffNote<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    relay_url: JString<'local>,
    delay_ms: jlong,
) {
    let res = catch_unwind(&mut env, |env| {
        let relay_url = java_string_to_rust(env, &relay_url)?;
        let delay = Duration::from_millis(u64::try_from(delay_ms).unwrap_or(0));
        zodl_ohttp_client::RelayBackoff::global().note(&relay_url, delay);
        Ok(())
    });
    unwrap_exc_or(&mut env, res, ())
}

/// What is left, in milliseconds, of the pause the relay at `relay_url` asked for (from either
/// transport); 0 when a request may be sent now.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeRelayBackoffRemainingMs<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    relay_url: JString<'local>,
) -> jlong {
    let res = catch_unwind(&mut env, |env| {
        let relay_url = java_string_to_rust(env, &relay_url)?;
        Ok(zodl_ohttp_client::RelayBackoff::global()
            .remaining(&relay_url)
            .map_or(0, |left| {
                jlong::try_from(left.as_millis()).unwrap_or(jlong::MAX)
            }))
    });
    unwrap_exc_or(&mut env, res, 0)
}

/// The preset's headers, limits and cache rules:
/// `JniOhttpProfile(postHeaders, keyFetchHeaders, maxSealedResponse, maxKeyConfig,
/// cacheRefreshMarginSecs, dropBeforeRefetch, traceOnKeyFetch, bodyWindow)`, a limit of -1
/// meaning none. The headers do not include `X-Client-Trace-Id`, which the wrapper appends.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_profileInfo<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    profile: jint,
) -> jobject {
    let res = catch_unwind(&mut env, |env| {
        let profile = profile_by_id(profile).map_err(|f| raise(env, f))?;
        let info = profile_info(&profile).map_err(|f| raise(env, f))?;

        let post_headers = env.byte_array_from_slice(&info.post_headers)?;
        let key_fetch_headers = env.byte_array_from_slice(&info.key_fetch_headers)?;
        Ok(env
            .new_object(
                JNI_OHTTP_PROFILE,
                "([B[BJJJZZI)V",
                &[
                    (&post_headers).into(),
                    (&key_fetch_headers).into(),
                    JValue::Long(info.max_sealed_response),
                    JValue::Long(info.max_key_config),
                    JValue::Long(info.cache_refresh_margin_secs),
                    jboolean_of(info.drop_before_refetch),
                    jboolean_of(info.trace_on_key_fetch),
                    JValue::Int(info.body_window),
                ],
            )?
            .into_raw())
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// Returns the DNS name of the signed Key Configuration TXT record for the gateway at
/// `gateway_host`, from the installed configuration of its network. Throws a key-configuration
/// `JniOhttpException` when the host is not a configured gateway.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeKeyConfigDnsName<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    gateway_host: JString<'local>,
) -> jstring {
    let res = catch_unwind(&mut env, |env| {
        let host = java_string_to_rust(env, &gateway_host)?;
        let networks = installed_networks();
        let network = known_network_of(&networks, &host).map_err(|f| raise(env, f))?;
        let dns_name = networks
            .get(network)
            .map(|config| config.keys_dns_name())
            .ok_or_else(|| raise(env, no_dns_name(network)))?;
        Ok(env.new_string(dns_name)?.into_raw())
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// Returns the DoH query URL for the resolver and gateway: the JSON API URL to fetch the TXT record.
/// Throws a key-configuration `JniOhttpException` when the host is not a configured gateway.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeDohQueryUrl<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    resolver: JString<'local>,
    gateway_host: JString<'local>,
) -> jstring {
    let res = catch_unwind(&mut env, |env| {
        use zodl_ohttp_client::doh_query_url;
        let resolver = java_string_to_rust(env, &resolver)?;
        let host = java_string_to_rust(env, &gateway_host)?;
        let networks = installed_networks();
        let network = known_network_of(&networks, &host).map_err(|f| raise(env, f))?;
        let url = doh_query_url(&networks, &resolver, network)
            .ok_or_else(|| raise(env, no_dns_name(network)))?;
        Ok(env.new_string(url)?.into_raw())
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// Parses a DoH JSON response (the body of `GET <doh_query_url>`) and extracts the signed envelope.
/// The envelope can then be verified with `verifyKeyConfig`.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeEnvelopeFromDohJson<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    doh_body: JByteArray<'local>,
    gateway_host: JString<'local>,
) -> jobject {
    let res = catch_unwind(&mut env, |env| {
        use zodl_ohttp_client::envelope_from_doh_json;
        let body = java_bytes_to_rust(env, &doh_body)?;
        let host = java_string_to_rust(env, &gateway_host)?;
        let networks = installed_networks();
        let network = known_network_of(&networks, &host).map_err(|f| raise(env, f))?;
        let envelope = envelope_from_doh_json(&networks, &body, network)
            .map_err(|e| raise(env, Failure::from(e)))?;
        Ok(env.byte_array_from_slice(&envelope)?.into_raw())
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// Returns the DNS-over-HTTPS resolvers as a string array (Cloudflare, then Google).
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeDohResolvers<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
) -> jobject {
    let res = catch_unwind(&mut env, |env| {
        use zodl_ohttp_client::DOH_RESOLVERS;
        let array = env.new_object_array(
            DOH_RESOLVERS.len() as i32,
            "java/lang/String",
            env.new_string("")?,
        )?;
        for (i, resolver) in DOH_RESOLVERS.iter().enumerate() {
            let jstr = env.new_string(*resolver)?;
            env.set_object_array_element(&array, i as i32, jstr)?;
        }
        Ok(array.into_raw())
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// The failure of a version 2 DNS call for a gateway whose network does not use the version 2
/// envelope.
fn not_v2() -> Failure {
    Failure {
        kind: KIND_KEY_CONFIG,
        message: "OHTTP: the gateway's network does not use the version 2 envelope".to_string(),
    }
}

/// The keys DNS name of `host`'s network when that network requires the version 2 envelope.
fn dns_v2_keys_name(networks: &OhttpNetworks, host: &str) -> Option<String> {
    let network = known_network_of(networks, host).ok()?;
    ohttp_pq::envelope_v2(network)?;
    networks
        .get(network)
        .map(|config| config.keys_dns_name().to_owned())
}

/// The DoH query URL at `resolver` of the version 2 manifest of `gatewayHost`'s network, or null
/// when that network uses the version 1 envelope (then its DNS source is the version 1 record).
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeDohV2ManifestUrl<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    resolver: JString<'local>,
    gateway_host: JString<'local>,
) -> jstring {
    let res = catch_unwind(&mut env, |env| {
        let resolver = java_string_to_rust(env, &resolver)?;
        let host = java_string_to_rust(env, &gateway_host)?;
        match dns_v2_keys_name(&installed_networks(), &host) {
            Some(name) => Ok(env
                .new_string(ohttp_pq::dns_v2_manifest_url(&name, &resolver))?
                .into_raw()),
            None => Ok(ptr::null_mut()),
        }
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// The DoH query URLs at `resolver` of the parts the version 2 manifest in the DoH answer
/// `manifestBody` names, in index order. Throws a key-configuration `JniOhttpException` for a
/// manifest that does not check out.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeDohV2PartUrls<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    resolver: JString<'local>,
    gateway_host: JString<'local>,
    manifest_body: JByteArray<'local>,
) -> jobjectArray {
    let res = catch_unwind(&mut env, |env| {
        let resolver = java_string_to_rust(env, &resolver)?;
        let host = java_string_to_rust(env, &gateway_host)?;
        let manifest = java_bytes_to_rust(env, &manifest_body)?;
        let name =
            dns_v2_keys_name(&installed_networks(), &host).ok_or_else(|| raise(env, not_v2()))?;
        let urls = ohttp_pq::dns_v2_part_urls(&name, &resolver, &manifest)
            .map_err(|e| raise(env, Failure::from(e)))?;
        Ok(new_string_array(env, &urls)?)
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// The version 2 envelope assembled from the DoH answers to the manifest (`manifestBody`) and to
/// its parts (`partBodies`, in index order); verify it with `verifyKeyConfig` like one fetched
/// through the relay (the same verifier, budget and anti-rollback state). Throws a
/// key-configuration `JniOhttpException` when the parts do not assemble.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeDohV2Assemble<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    gateway_host: JString<'local>,
    manifest_body: JByteArray<'local>,
    part_bodies: jni::objects::JObjectArray<'local>,
) -> jobject {
    let res = catch_unwind(&mut env, |env| {
        let host = java_string_to_rust(env, &gateway_host)?;
        let manifest = java_bytes_to_rust(env, &manifest_body)?;
        let count = env.get_array_length(&part_bodies)?;
        let mut parts = Vec::with_capacity(usize::try_from(count)?);
        for i in 0..count {
            let part = JByteArray::from(env.get_object_array_element(&part_bodies, i)?);
            parts.push(java_bytes_to_rust(env, &part)?);
            env.delete_local_ref(part)?;
        }
        let name =
            dns_v2_keys_name(&installed_networks(), &host).ok_or_else(|| raise(env, not_v2()))?;
        let refs: Vec<&[u8]> = parts.iter().map(Vec::as_slice).collect();
        let envelope = ohttp_pq::dns_v2_assemble(&name, &manifest, &refs)
            .map_err(|e| raise(env, Failure::from(e)))?;
        Ok(env.byte_array_from_slice(&envelope)?.into_raw())
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// The URL of the key configuration of the gateway `gateway_host` behind the relay `relay_url`:
/// [`signed_config_url`], with the version 2 segment added (`/ohttp-configs/signed/v2`) when
/// the gateway's network requires the version 2 envelope.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeKeyConfigUrl<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    profile: jint,
    gateway_host: JString<'local>,
    relay_url: JString<'local>,
) -> jstring {
    let res = catch_unwind(&mut env, |env| {
        let profile = profile_by_id(profile).map_err(|f| raise(env, f))?;
        let gateway_host = java_string_to_rust(env, &gateway_host)?;
        let relay_url = java_string_to_rust(env, &relay_url)?;
        let networks = installed_networks();
        let mut url = signed_config_url(&relay_url, profile.signed_config_url)
            .map_err(|e| raise(env, e.into()))?;
        // A host that is no configured gateway keeps the version 1 URL: its envelope is refused
        // when it is verified, as before.
        let v2 = network_of(&profile, &networks, &gateway_host)
            .ok()
            .and_then(ohttp_pq::envelope_v2)
            .is_some();
        if v2 {
            url = envelope_v2_url(&url).map_err(|e| raise(env, e.into()))?;
        }
        Ok(env.new_string(url)?.into_raw())
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// The `Accept` value of the key configuration fetch of the gateway `gateway_host` when it
/// differs from the profile's (`ENVELOPE_V2_MEDIA_TYPE` for a network that requires the version
/// 2 envelope), else null.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeKeyFetchAccept<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    gateway_host: JString<'local>,
) -> jstring {
    let res = catch_unwind(&mut env, |env| {
        let gateway_host = java_string_to_rust(env, &gateway_host)?;
        let networks = installed_networks();
        let v2 = known_network_of(&networks, &gateway_host)
            .ok()
            .and_then(ohttp_pq::envelope_v2)
            .is_some();
        if v2 {
            Ok(env
                .new_string(zodl_ohttp_client::ENVELOPE_V2_MEDIA_TYPE)?
                .into_raw())
        } else {
            Ok(ptr::null_mut())
        }
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// The `minSigningGeneration` the JVM passes (a `long`): refused when negative, never read as 0.
fn min_signing_generation(value: jlong) -> Result<u64, Error> {
    u64::try_from(value).map_err(|_| Error::Setup {
        what: "min_signing_generation",
        rule: "must not be negative",
    })
}

/// The strings of a Java `String[]`, or `None` for null.
fn string_array(
    env: &mut JNIEnv,
    array: &jni::objects::JObjectArray,
) -> Result<Option<Vec<String>>, StringArrayError> {
    if array.is_null() {
        return Ok(None);
    }
    let count = env.get_array_length(array)?;
    let mut values =
        Vec::with_capacity(usize::try_from(count).map_err(|_| StringArrayError::Length)?);
    for i in 0..count {
        let value = JString::from(env.get_object_array_element(array, i)?);
        values.push(String::from(env.get_string(&value)?));
        env.delete_local_ref(value)?;
    }
    Ok(Some(values))
}

/// Applies the networks' post-quantum settings for the process. The sync engine reads the version 2
/// envelope through the same verifiers (`slipstream/envelope.rs`): settings that would turn it off
/// under the engine are refused, and new ones reach the engine once the base configuration is
/// installed.
#[cfg(feature = "slipstream")]
fn apply_envelope_v2(
    state_dir: Option<&std::path::Path>,
    mainnet: Option<&ohttp_pq::EnvelopeV2Values>,
    testnet: Option<&ohttp_pq::EnvelopeV2Values>,
) -> Result<(), ohttp_pq::ConfigureError> {
    crate::slipstream::envelope::HANDED.configure(
        &crate::slipstream::envelope::Slipstream,
        crate::ohttp_config::is_installed,
        state_dir,
        mainnet,
        testnet,
        || {
            ohttp_pq::configure_envelope_v2(
                &crate::ohttp_state_files::SystemStateFiles,
                state_dir,
                mainnet,
                testnet,
            )
        },
    )
}

/// Applies the networks' post-quantum settings for the process (no sync engine in this build).
#[cfg(not(feature = "slipstream"))]
fn apply_envelope_v2(
    state_dir: Option<&std::path::Path>,
    mainnet: Option<&ohttp_pq::EnvelopeV2Values>,
    testnet: Option<&ohttp_pq::EnvelopeV2Values>,
) -> Result<(), ohttp_pq::ConfigureError> {
    ohttp_pq::configure_envelope_v2(
        &crate::ohttp_state_files::SystemStateFiles,
        state_dir,
        mainnet,
        testnet,
    )
    .map_err(ohttp_pq::ConfigureError::Refused)
}

/// Installs the networks' post-quantum settings: for each network null (the defaults: version 1,
/// no floor) or its six values `[signingPublicKeyV2Ed25519, signingPublicKeyPq,
/// signingPublicKeyV2Ed25519Next, signingPublicKeyPqNext, pqFloor, relayWeightsPublicKeyPq]`
/// (empty: not set) with its `minSigningGeneration`. A network with version 2 keys requires the
/// version 2 envelope, its anti-rollback state in the app-private directory `stateDir`; with
/// `stateDir` null (the default) version 2 is off. Throws `IllegalArgumentException` naming the
/// field and the rule broken (never a value); nothing changes then.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeConfigureEnvelopeV2<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    state_dir: JString<'local>,
    mainnet: jni::objects::JObjectArray<'local>,
    mainnet_min_signing_generation: jlong,
    testnet: jni::objects::JObjectArray<'local>,
    testnet_min_signing_generation: jlong,
) {
    let res = catch_unwind(&mut env, |env| {
        let state_dir = java_nullable_string_to_rust(env, &state_dir)?;
        let values = |strings: Option<Vec<String>>,
                      min: jlong|
         -> Result<Option<ohttp_pq::EnvelopeV2Values>, Error> {
            let Some(v) = strings else { return Ok(None) };
            let [ed, pq, ed_next, pq_next, floor, relay_pq] = v.as_slice() else {
                return Err(Error::Setup {
                    what: "post-quantum settings",
                    rule: "must be six values",
                });
            };
            ohttp_pq::EnvelopeV2Values::from_config(
                ed,
                pq,
                ed_next,
                pq_next,
                min_signing_generation(min)?,
                floor,
                relay_pq,
            )
            .map(Some)
        };
        let mainnet = string_array(env, &mainnet)?;
        let testnet = string_array(env, &testnet)?;
        let configured = values(mainnet, mainnet_min_signing_generation)
            .map_err(ohttp_pq::ConfigureError::Refused)
            .and_then(|mainnet| {
                let testnet = values(testnet, testnet_min_signing_generation)?;
                apply_envelope_v2(
                    state_dir.as_deref().map(std::path::Path::new),
                    mainnet.as_ref(),
                    testnet.as_ref(),
                )
            });
        if let Err(e) = configured {
            // A pending exception wins over the generic one `unwrap_exc_or` would throw. Settings
            // refused because the ones in force are set are not a value that breaks its rule:
            // `IllegalStateException`, as a different base configuration.
            let class = match &e {
                ohttp_pq::ConfigureError::SetOnce => "java/lang/IllegalStateException",
                _ => "java/lang/IllegalArgumentException",
            };
            let _ = env.throw_new(class, e.to_string());
            return Err(e.into());
        }
        Ok(())
    });
    unwrap_exc_or(&mut env, res, ())
}

/// The sender-context pool's counters: `[hits, misses, prepared, expired, discarded,
/// prepareFailures, ready]`. Counts only, nothing about a request.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativePoolStats<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
) -> jni::sys::jlongArray {
    let res = catch_unwind(&mut env, |env| {
        let s = ohttp_pq::POOL.stats();
        let values: Vec<jlong> = [
            s.hits,
            s.misses,
            s.prepared,
            s.expired,
            s.discarded,
            s.prepare_failures,
            s.ready,
        ]
        .iter()
        .map(|&n| jlong::try_from(n).unwrap_or(jlong::MAX))
        .collect();
        let array = env.new_long_array(jint::try_from(values.len())?)?;
        env.set_long_array_region(&array, 0, &values)?;
        Ok(array.into_raw())
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// Lets the sender-context pool fill, and fills it for the networks' hybrid keys on background
/// threads of low priority (the app comes to the foreground, a sync starts); from then on it
/// refills only when a request asks it for one. Returns at once; nothing is prepared for classic keys.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativePoolWarm<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
) {
    let res = catch_unwind(&mut env, |_| {
        ohttp_pq::POOL.warm();
        Ok(())
    });
    unwrap_exc_or(&mut env, res, ())
}

/// Drops every prepared sender context (the keys stay) and stops refilling until the next warm:
/// when the app goes to the background. The sync engine's pool too.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativePoolClear<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
) {
    let res = catch_unwind(&mut env, |_| {
        ohttp_pq::POOL.clear();
        // The sync engine's own pool of the same kind (its OHTTP clients, OHTTP over Tor and
        // voting): emptied with its fill threads stopped; it fills again at its next key load or
        // request, never on a timer.
        #[cfg(feature = "slipstream")]
        slipstream_core::ohttp::sender_pool::clear();
        Ok(())
    });
    unwrap_exc_or(&mut env, res, ())
}

fn network_of_flag(is_testnet: jboolean) -> Network {
    if is_testnet == JNI_FALSE {
        Network::Mainnet
    } else {
        Network::Testnet
    }
}

/// The condition of testnet's (`isTestnet`) or mainnet's version 2 anti-rollback state
/// (`ohttp_pq::EnvelopeV2State::code`): 0 off, 1 ready, 2 unreadable, 3 of the other network,
/// 4 storage failure. The SDK's transport and the sync engine read the same state, so this is
/// the answer for both: an `OhttpEnvelopeStateException` from the transport, or a sync error of
/// the engine, with 2, 3 or 4 here is that state's failure.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeEnvelopeV2State<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    is_testnet: jboolean,
) -> jint {
    let res = catch_unwind(&mut env, |_| {
        Ok(ohttp_pq::envelope_v2_state(network_of_flag(is_testnet)).code())
    });
    // A failure here reports a failing storage (fail closed), as an unknown code does in Kotlin.
    unwrap_exc_or(
        &mut env,
        res,
        ohttp_pq::EnvelopeV2State::StorageFailed.code(),
    )
}

/// Removes testnet's (`isTestnet`) or mainnet's anti-rollback state file only when the state is
/// unreadable (`ohttp_pq::reset_unreadable_envelope_v2_state`); returns whether it did. Its next
/// request fetches the envelope afresh, in the SDK's transport and in the sync engine. Throws
/// `IllegalStateException` when the file cannot be removed.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeResetUnreadableEnvelopeV2State<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    is_testnet: jboolean,
) -> jboolean {
    let res = catch_unwind(&mut env, |env| {
        match ohttp_pq::reset_unreadable_envelope_v2_state(
            &crate::ohttp_state_files::SystemStateFiles,
            network_of_flag(is_testnet),
        ) {
            Ok(ohttp_pq::StateRepair::Removed) => {
                // The engine reads the same state through the same verifier: a fresh
                // installation of it there clears the engine's record of the failure.
                #[cfg(feature = "slipstream")]
                crate::slipstream::envelope::after_state_reset(network_of_flag(is_testnet));
                Ok(JNI_TRUE)
            }
            Ok(ohttp_pq::StateRepair::Kept) => Ok(JNI_FALSE),
            Err(e) => {
                // A pending exception wins over the generic one `unwrap_exc_or` would throw.
                let _ = env.throw_new("java/lang/IllegalStateException", e.to_string());
                Err(e.into())
            }
        }
    });
    unwrap_exc_or(&mut env, res, JNI_FALSE)
}

/// The sync engine's sealing statistics as one JSON object
/// (`slipstream_core::ohttp::sender_pool::seal_stats_json`: counts and durations only, no request,
/// host, key or transaction data). Only in libraries built with the `ohttp-trace` feature (QA and
/// E2E builds; Gradle refuses it for release builds): a release library has no such entry point.
#[cfg(all(feature = "slipstream", feature = "ohttp-trace"))]
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeEngineSealStats<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
) -> jstring {
    let res = catch_unwind(&mut env, |env| {
        let json = slipstream_core::ohttp::sender_pool::seal_stats_json();
        Ok(env.new_string(json)?.into_raw())
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// Starts the sync engine's sealing statistics afresh (before the sync a measurement measures).
/// Only in libraries built with the `ohttp-trace` feature, as `nativeEngineSealStats`.
#[cfg(all(feature = "slipstream", feature = "ohttp-trace"))]
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeEngineSealStatsReset<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
) {
    let res = catch_unwind(&mut env, |_| {
        slipstream_core::ohttp::sender_pool::reset_seal_stats();
        Ok(())
    });
    unwrap_exc_or(&mut env, res, ())
}

/// The sealing benchmark (`ohttp_pq::seal_benchmark`), in nanoseconds: `[classic inline p50,
/// p95, hybrid inline p50, p95, hybrid pooled p50, p95, hybrid prepare p50, p95]`. Blocks for
/// `iterations` sealings of each kind; for a benchmark build or a test, never the request path.
/// Only in debug builds and those with test fixtures.
#[cfg(any(debug_assertions, feature = "android-test-fixtures"))]
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeSealBenchmark<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    iterations: jint,
) -> jni::sys::jlongArray {
    let res = catch_unwind(&mut env, |env| {
        let iterations = usize::try_from(iterations).unwrap_or(1);
        let result = ohttp_pq::seal_benchmark(iterations).map_err(|e| raise(env, e.into()))?;
        let values: Vec<jlong> = result
            .iter()
            .map(|&n| jlong::try_from(n).unwrap_or(jlong::MAX))
            .collect();
        let array = env.new_long_array(jint::try_from(values.len())?)?;
        env.set_long_array_region(&array, 0, &values)?;
        Ok(array.into_raw())
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

#[cfg(test)]
mod tests {
    use base64::{Engine as _, engine::general_purpose::STANDARD};
    use bytes::Bytes;
    use ed25519_dalek::{Signer, SigningKey};
    use futures_util::StreamExt;
    use ohttp_gateway::{
        chunked_stream::{ChunkSealer, UpFrame, encode_response_stream},
        config::Config,
        hpke::{KeyState, ResponseContext},
        ohttp_chunked::decapsulate_chunked_request,
    };
    use sha2::{Digest, Sha256};
    use std::{collections::HashMap, time::Duration};
    use zodl_ohttp_client::{
        CONTENT_TYPE_CHUNKED_RES, EncodeOptions, RelayWeightsStatus, encode_bhttp_request,
    };

    use super::*;

    const TESTNET_HOST: &str = "ohttp-gateway-testnet.example";
    const NOW: u64 = 1_800_000_000;

    fn android() -> ClientProfile {
        profile_by_id(1).unwrap()
    }

    fn signer() -> SigningKey {
        SigningKey::from_bytes(&[2; 32])
    }

    /// The gateway's configuration, as its own tests build it.
    fn gateway_config() -> Config {
        // Use the same seed as the old test: [7; 32]
        let private_key =
            "0707070707070707070707070707070707070707070707070707070707070707".to_string();
        Config {
            port: 0,
            lwd_addr: String::new(),
            mode: "ohttp".to_string(),
            relay_secrets: vec![],
            hpke_private_key: None,
            hpke_key_id: 1,
            hpke_keys: vec![(1, private_key)],
            lwd_timeout_secs: 80,
            long_poll_idle_secs: 3,
            long_poll_max_initial_silence_secs: 25,
            sse_keepalive_secs: 20,
            redis_url: String::new(),
            redis_security_url: String::new(),
            backends: HashMap::new(),
            backend_headers: HashMap::new(),
            backends_policy: HashMap::new(),
            backends_policy_default_allow: false,
            max_inflight_lwd: 128,
            max_inflight_lwd_heavy: 32,
            lwd_heavy_block_range: 100,
            redis_op_timeout_ms: 250,
            max_cache_get_concurrency: 64,
            max_large_response_concurrency: 2,
            large_response_threshold: 8 * 1024 * 1024,
            max_upstream_response_bytes: 64 * 1024 * 1024,
            max_inflight_upstream: 256,
            max_inflight_per_backend: 64,
            max_block_range: 1000,
            allow_unauthenticated_relay: false,
            proxy_allow_suffixes: vec![],
            network: "testnet".to_string(),
            log_outer_header_names: false,
            gateway_hosts: vec![],
            configs_signing_seed: None,
            chunk_size: 16384,
            chunk_flush_ms: 50,
            flexa_publishable_key: None,
            flexa_alias: None,
            near_alias: None,
            relay_secret_on_key_config: ohttp_gateway::config::RelaySecretOnKeyConfig::Off,
            lwd_permit_wait_ms: 2000,
            lwd_permit_max_waiters: 0,
        }
    }

    fn gateway_key_state() -> KeyState {
        KeyState::new(&gateway_config()).unwrap()
    }

    /// The gateway's `application/ohttp-keys` document: one configuration,
    /// `length(2) || key_id(1) || kem_id(2) || public_key(32) || suites_len(2) || suites`.
    fn gateway_public_config() -> Vec<u8> {
        gateway_key_state().public_config()
    }

    /// The gateway's X25519 public key, as `KeyConfig::to_bytes` keeps it after the key id.
    fn gateway_public_key() -> [u8; 32] {
        gateway_public_config()[5..37].try_into().unwrap()
    }

    /// An `application/ohttp-keys` document: a configuration of a KEM this client does not
    /// speak (which `KeySelection::ANDROID` skips unread), then the gateway's X25519 one.
    fn key_document() -> Vec<u8> {
        let mut other = vec![9u8, 0x00, 0x10];
        other.extend_from_slice(&[0; 20]);
        let mut document = (other.len() as u16).to_be_bytes().to_vec();
        document.extend(other);
        document.extend(gateway_public_config());
        document
    }

    fn envelope(signer: &SigningKey, network: &str, not_before: u64, not_after: u64) -> Vec<u8> {
        let configs = key_document();
        let mut message = b"zodl-ohttp-configs-v1".to_vec();
        message.push(0);
        message.extend_from_slice(network.as_bytes());
        message.push(0);
        message.extend_from_slice(&not_before.to_be_bytes());
        message.extend_from_slice(&not_after.to_be_bytes());
        message.extend_from_slice(&configs);
        let signature = signer.sign(&message).to_bytes();
        let key_id = hex::encode(&Sha256::digest(signer.verifying_key().as_bytes())[..4]);
        format!(
            r#"{{"v":1,"network":"{network}","configs":"{}","not_before":{not_before},"not_after":{not_after},"key_id":"{key_id}","sig":"{}"}}"#,
            STANDARD.encode(&configs),
            STANDARD.encode(signature),
        )
        .into_bytes()
    }

    fn verified_key() -> VerifiedKey {
        verify_key_config_with(
            &android(),
            &crate::ohttp_config::example::networks(),
            TESTNET_HOST,
            &envelope(&signer(), "testnet", NOW - 3600, NOW + 3600),
            NOW,
            Some(&signer().verifying_key()),
        )
        .unwrap()
    }

    fn request() -> BhttpRequest {
        BhttpRequest::new(
            "POST",
            TESTNET_HOST,
            "/cash.z.wallet.sdk.rpc.CompactTxStreamer/GetLightdInfo",
        )
        .header("Content-Type", "application/grpc")
        .header("TE", "trailers")
        .body(vec![0, 0, 0, 0, 0])
    }

    /// What a gateway does with a sealed chunked request: the Binary HTTP message inside it and
    /// the response context for sealing the answer.
    fn gateway_opens(sealed: &[u8]) -> (Vec<u8>, ohttp_gateway::hpke::ResponseContext) {
        let rt = tokio::runtime::Runtime::new().unwrap();
        rt.block_on(async {
            let key_state = gateway_key_state();
            decapsulate_chunked_request(sealed, &key_state)
                .await
                .unwrap()
        })
    }

    /// What a gateway does to seal a chunked answer (draft-ietf-ohai-chunked-ohttp-08 §6.2).
    fn gateway_seals(bhttp: &[u8], response_ctx: &ohttp_gateway::hpke::ResponseContext) -> Vec<u8> {
        let response_nonce = [9u8; 16];
        let mut sealer = ChunkSealer::new(response_ctx, &response_nonce).unwrap();
        let mut out = response_nonce.to_vec();
        // Seal the entire bhttp message as the first (non-final) chunk
        out.extend_from_slice(&sealer.seal(bhttp, false).unwrap());
        // Seal an empty final chunk
        out.extend_from_slice(&sealer.seal(&[], true).unwrap());
        out
    }

    /// What the gateway really sends for a plain HTTP backend (cmc, near, voting): its own
    /// `encode_response_stream` over the backend's `status`, `headers` and `body` (one upstream
    /// frame, no trailers), in `chunk_size` chunks, the last one zero-padded to `chunk_size`.
    fn gateway_streams(
        response_ctx: ResponseContext,
        status: u16,
        headers: &[(&str, &str)],
        body: &[u8],
        chunk_size: usize,
    ) -> Vec<u8> {
        let headers = headers
            .iter()
            .map(|(name, value)| (name.to_string(), value.to_string()))
            .collect();
        let upstream = futures_util::stream::iter([Ok::<UpFrame, anyhow::Error>(UpFrame::Data(
            Bytes::copy_from_slice(body),
        ))]);
        let rt = tokio::runtime::Runtime::new().unwrap();
        let frames: Vec<Bytes> = rt.block_on(
            encode_response_stream(
                response_ctx,
                status,
                headers,
                upstream,
                chunk_size,
                Duration::from_millis(50),
                "testnet".to_string(),
            )
            .map(|frame| frame.unwrap())
            .collect(),
        );
        frames
            .iter()
            .flat_map(|frame| frame.iter().copied())
            .collect()
    }

    /// An indeterminate-length Binary HTTP response (RFC 9292 §3.2, what the gateway's
    /// `encode_response_stream` writes): framing indicator 3, status 200, `grpc-status: 0` in
    /// the header section, the content 1, 2, 3 and no trailers. Field sections and the content
    /// are not length-prefixed but terminated by a zero varint.
    fn grpc_answer() -> Vec<u8> {
        let mut response = vec![3u8, 0x40, 200];
        for part in [&b"grpc-status"[..], b"0"] {
            response.push(part.len() as u8);
            response.extend_from_slice(part);
        }
        response.push(0); // end of the header section
        response.extend_from_slice(&[3, 1, 2, 3]); // one content chunk
        response.push(0); // end of the content
        response.push(0); // an empty trailer section
        response
    }

    /// Without the `ohttp-trace` feature (every release library) a trace prefix is never honoured,
    /// whatever the caller passes.
    #[cfg(not(feature = "ohttp-trace"))]
    #[test]
    fn a_trace_prefix_is_ignored_without_the_ohttp_trace_feature() {
        assert_eq!(
            super::gated_trace_prefix(Some("qa-wallet".to_string())),
            None
        );
        assert_eq!(super::gated_trace_prefix(None), None);
    }

    #[cfg(feature = "ohttp-trace")]
    #[test]
    fn a_trace_prefix_is_honoured_with_the_ohttp_trace_feature() {
        assert_eq!(
            super::gated_trace_prefix(Some("qa-wallet".to_string())).as_deref(),
            Some("qa-wallet")
        );
    }

    #[test]
    fn the_profile_is_the_android_preset() {
        let info = profile_info(&android()).unwrap();
        assert_eq!(
            unpack_fields(&info.post_headers).unwrap(),
            vec![
                (
                    b"Content-Type".to_vec(),
                    b"message/ohttp-chunked-req".to_vec()
                ),
                (b"Accept".to_vec(), b"message/ohttp-chunked-res".to_vec()),
                (b"Accept-Encoding".to_vec(), b"identity".to_vec()),
                (b"Accept-Language".to_vec(), b"en".to_vec()),
                (b"User-Agent".to_vec(), b"zodl-ohttp/1".to_vec()),
            ]
        );
        assert_eq!(
            unpack_fields(&info.key_fetch_headers).unwrap(),
            vec![
                (b"Accept".to_vec(), b"application/json".to_vec()),
                (b"Accept-Encoding".to_vec(), b"identity".to_vec()),
                (b"Accept-Language".to_vec(), b"en".to_vec()),
                (b"User-Agent".to_vec(), b"zodl-ohttp/1".to_vec()),
            ]
        );
        assert_eq!(info.max_sealed_response, 268_435_456 + 1024 * 1024);
        assert_eq!(info.max_key_config, 98_304);
        assert_eq!(info.cache_refresh_margin_secs, 0);
        assert!(info.drop_before_refetch);
        assert!(!info.trace_on_key_fetch);
        assert_eq!(info.body_window, 200);
        assert!(profile_by_id(0).is_err());
        assert!(profile_by_id(-1).is_err());
    }

    #[test]
    fn a_signed_envelope_yields_the_key_and_skips_other_kems() {
        let key = verified_key();
        assert_eq!(key.network, "testnet");
        assert_eq!(key.not_after, NOW + 3600);
        assert_eq!(key.key[0], 1);
        assert_eq!(key.key[1..], gateway_public_key()[..]);
    }

    #[test]
    fn a_bad_envelope_is_a_key_configuration_failure() {
        let good = envelope(&signer(), "testnet", NOW - 3600, NOW + 3600);
        let attempts: [(&str, Vec<u8>, SigningKey); 5] = [
            // Signed by somebody else.
            (
                TESTNET_HOST,
                envelope(
                    &SigningKey::from_bytes(&[3; 32]),
                    "testnet",
                    NOW - 3600,
                    NOW + 3600,
                ),
                signer(),
            ),
            // Expired.
            (
                TESTNET_HOST,
                envelope(&signer(), "testnet", NOW - 7200, NOW - 3600),
                signer(),
            ),
            // Signed for the other network.
            (
                TESTNET_HOST,
                envelope(&signer(), "mainnet", NOW - 3600, NOW + 3600),
                signer(),
            ),
            // Not JSON.
            (TESTNET_HOST, b"not json".to_vec(), signer()),
            // A gateway host this client has no network for.
            ("example.org", good.clone(), signer()),
        ];
        for (host, json, trusted) in attempts {
            let failure = verify_key_config_with(
                &android(),
                &crate::ohttp_config::example::networks(),
                host,
                &json,
                NOW,
                Some(&trusted.verifying_key()),
            )
            .err()
            .unwrap();
            assert_eq!(failure.kind, KIND_KEY_CONFIG, "{}", failure.message);
        }
    }

    #[test]
    fn a_request_is_sealed_afresh_for_every_attempt() {
        // The floor of a sealing is process state that other tests change.
        let _installed = crate::ohttp_config::lock_installed();
        let key = verified_key().key;
        let (first, first_handle) = encapsulate(&android(), &key, &request()).unwrap();
        let (second, second_handle) = encapsulate(&android(), &key, &request()).unwrap();
        assert_ne!(first, second);
        assert_ne!(first_handle, 0);
        assert_ne!(first_handle, second_handle);
        drop(unsafe { take_opener(first_handle) });
        drop(unsafe { take_opener(second_handle) });
    }

    #[test]
    fn a_wrong_sized_key_is_an_argument_error() {
        // The floor of a sealing is process state that other tests change.
        let _installed = crate::ohttp_config::lock_installed();
        let failure = encapsulate(&android(), &[1; 32], &request()).err().unwrap();
        assert_eq!(failure.kind, KIND_ARGUMENT);
    }

    /// The gateway and the relay answer 413 above 10 MiB (`Limits::WALLET`): the request is
    /// refused here instead, which `RustOhttpToolTest` relies on.
    #[test]
    fn a_request_over_the_cap_is_too_large_before_it_is_sealed() {
        // The floor of a sealing is process state that other tests change.
        let _installed = crate::ohttp_config::lock_installed();
        let key = verified_key().key;
        let too_large = request().body(vec![0; 10 * 1024 * 1024]);
        let failure = encapsulate(&android(), &key, &too_large).err().unwrap();
        assert_eq!(failure.kind, KIND_TOO_LARGE);
        assert_eq!(
            android().limits.max_sealed_request_bytes,
            Some(10 * 1024 * 1024)
        );
    }

    /// `OuterPolicy::ANDROID` does not require the response media type: a 200 is opened
    /// whatever its `Content-Type` says, and one that does not open is an error (not a
    /// `WrongMediaType` outcome). `RustOhttpToolTest` relies on this too.
    #[test]
    fn a_200_is_opened_whatever_its_media_type_and_garbage_does_not_open() {
        for content_type in [None, Some("text/plain"), Some(CONTENT_TYPE_CHUNKED_RES)] {
            let failure = complete(
                &android(),
                unsafe { take_opener(sealed_handle()) },
                200,
                content_type,
                &[0; 64],
                0,
            )
            .err()
            .unwrap();
            assert_eq!(failure.kind, KIND_OPEN, "{content_type:?}");
        }
    }

    #[test]
    fn a_sealed_request_opens_at_the_gateway_and_its_answer_completes() {
        // The floor of a sealing is process state that other tests change.
        let _installed = crate::ohttp_config::lock_installed();
        let key = verified_key().key;
        let (sealed, handle) = encapsulate(&android(), &key, &request()).unwrap();
        assert_eq!(&sealed[..7], [1, 0, 0x20, 0, 1, 0, 1]);

        let (plain, response_ctx) = gateway_opens(&sealed);
        // The ANDROID profile lower-cases the names and appends `ohttp-freshness` (the gateway
        // refuses requests without it once it enforces freshness): read the stamped value back.
        let name = b"ohttp-freshness";
        let at = plain
            .windows(name.len())
            .position(|w| w == name)
            .expect("freshness field written")
            + name.len();
        let len = plain[at] as usize;
        let stamp = plain[at + 1..at + 1 + len].to_vec();
        let ts: i64 = std::str::from_utf8(&stamp).unwrap().parse().unwrap();
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_secs() as i64;
        assert!((ts - now).abs() <= 5, "timestamp {ts} vs now {now}");
        let mut lowercased = request();
        lowercased.headers = vec![
            (b"content-type".to_vec(), b"application/grpc".to_vec()),
            (b"te".to_vec(), b"trailers".to_vec()),
            (name.to_vec(), stamp),
        ];
        assert_eq!(
            plain,
            encode_bhttp_request(&lowercased, &EncodeOptions::PRESERVE).unwrap()
        );

        let answer = gateway_seals(&grpc_answer(), &response_ctx);
        let outcome = complete(
            &android(),
            unsafe { take_opener(handle) },
            200,
            Some(CONTENT_TYPE_CHUNKED_RES),
            &answer,
            0,
        )
        .unwrap();
        assert_eq!(outcome.kind, OUTCOME_RESPONSE);
        assert_eq!(outcome.status, 200);
        assert_eq!(
            unpack_fields(&outcome.headers).unwrap(),
            vec![(b"grpc-status".to_vec(), b"0".to_vec())]
        );
        assert!(unpack_fields(&outcome.trailers).unwrap().is_empty());
        assert_eq!(outcome.body, [1, 2, 3]);
        assert_eq!(outcome.detail, None);
    }

    /// The third-party path of the app (cmc, near, voting), as the Kotlin transport drives it:
    /// `OhttpTransport.exchange` passes a 200 with **no content type**
    /// (`opener.open(HTTP_OK, null, answer, attempt)`), and the gateway's answer is its real
    /// streaming encoder's output for a plain HTTP response (JSON, no trailers), spanning
    /// several chunks with a padded final one. A 404 with a text body is an answer too.
    #[test]
    fn a_plain_http_answer_of_the_gateway_completes_as_the_kotlin_transport_calls_it() {
        // The floor of a sealing is process state that other tests change.
        let _installed = crate::ohttp_config::lock_installed();
        /// A backend answer and the gateway's chunk size: status, headers, body, chunk size.
        type Answer<'a> = (u16, &'a [(&'a str, &'a str)], &'a [u8], usize);
        let key = verified_key().key;
        let json = br#"{"data":[{"id":2781,"symbol":"USD","name":"United States Dollar"}]}"#;
        let cases: [Answer; 3] = [
            (
                200,
                &[
                    ("content-type", "application/json"),
                    ("cache-control", "max-age=60"),
                ],
                json,
                16,
            ),
            (200, &[("content-type", "application/json")], json, 16384),
            (404, &[("content-type", "text/plain")], b"not found", 16384),
        ];
        for (status, headers, body, chunk_size) in cases {
            let request = BhttpRequest::new("GET", "cmc.zodl.com", "/v1/fiat/map")
                .header("Accept", "application/json");
            let (sealed, handle) = encapsulate(&android(), &key, &request).unwrap();
            let (_, response_ctx) = gateway_opens(&sealed);
            let answer = gateway_streams(response_ctx, status, headers, body, chunk_size);

            let outcome = complete(
                &android(),
                unsafe { take_opener(handle) },
                200,
                None,
                &answer,
                0,
            )
            .unwrap();
            assert_eq!(outcome.kind, OUTCOME_RESPONSE, "{status} / {chunk_size}");
            assert_eq!(outcome.status, jint::from(status));
            let expected: Vec<Field> = headers
                .iter()
                .map(|(name, value)| (name.as_bytes().to_vec(), value.as_bytes().to_vec()))
                .collect();
            assert_eq!(unpack_fields(&outcome.headers).unwrap(), expected);
            assert!(unpack_fields(&outcome.trailers).unwrap().is_empty());
            assert_eq!(outcome.body, body);
            assert_eq!(outcome.detail, None);
        }
    }

    fn sealed_handle() -> jlong {
        encapsulate(&android(), &verified_key().key, &request())
            .unwrap()
            .1
    }

    #[test]
    fn an_outer_400_or_422_asks_for_a_new_key_on_the_first_attempt_only() {
        for status in [400, 422] {
            let outcome = complete(
                &android(),
                unsafe { take_opener(sealed_handle()) },
                status,
                None,
                &[],
                0,
            )
            .unwrap();
            assert_eq!(outcome.kind, OUTCOME_REFETCH_KEY_CONFIG);
            assert_eq!(outcome.status, status);

            let outcome = complete(
                &android(),
                unsafe { take_opener(sealed_handle()) },
                status,
                None,
                b"problem",
                1,
            )
            .unwrap();
            assert_eq!(outcome.kind, OUTCOME_REFUSED);
            assert_eq!(outcome.status, status);
            // The size of the relay's body, never its text.
            assert_eq!(outcome.detail.as_deref(), Some("<7 bytes>"));
        }
    }

    #[test]
    fn other_outer_statuses_are_refused_with_the_size_of_their_body() {
        let body = vec![b'x'; 500];
        let outcome = complete(
            &android(),
            unsafe { take_opener(sealed_handle()) },
            503,
            None,
            &body,
            0,
        )
        .unwrap();
        assert_eq!(outcome.kind, OUTCOME_REFUSED);
        assert_eq!(outcome.status, 503);
        // The body window is 200 bytes; the detail is their count, never their text.
        assert_eq!(outcome.detail.as_deref(), Some("<200 bytes>"));
    }

    #[test]
    fn a_tampered_answer_does_not_open_and_still_spends_the_opener() {
        // The floor of a sealing is process state that other tests change.
        let _installed = crate::ohttp_config::lock_installed();
        let key = verified_key().key;
        let (sealed, handle) = encapsulate(&android(), &key, &request()).unwrap();
        let (_, response_ctx) = gateway_opens(&sealed);
        let mut answer = gateway_seals(&grpc_answer(), &response_ctx);
        let last = answer.len() - 1;
        answer[last] ^= 1;
        let failure = complete(
            &android(),
            unsafe { take_opener(handle) },
            200,
            Some(CONTENT_TYPE_CHUNKED_RES),
            &answer,
            0,
        )
        .err()
        .unwrap();
        // Flipping the last byte tampers with the AEAD tag of the final chunk, so
        // decapsulation fails during AEAD verification (KIND_OPEN).
        assert_eq!(failure.kind, KIND_OPEN);
    }

    #[test]
    fn a_spent_or_null_handle_is_an_argument_error_and_freeing_it_is_a_no_op() {
        // The floor of a sealing is process state that other tests change.
        let _installed = crate::ohttp_config::lock_installed();
        let failure = complete(&android(), None, 200, None, &[], 0).err().unwrap();
        assert_eq!(failure.kind, KIND_ARGUMENT);
        assert!(unsafe { take_opener(0) }.is_none());
        drop(unsafe { take_opener(0) });
    }

    fn streamed_answer(body: &[u8]) -> (jlong, Vec<u8>) {
        let request = BhttpRequest::new("GET", "cmc.zodl.com", "/v1/fiat/map");
        let (sealed, handle) = encapsulate(&android(), &verified_key().key, &request).unwrap();
        let (_, response_ctx) = gateway_opens(&sealed);
        let answer = gateway_streams(
            response_ctx,
            200,
            &[("content-type", "application/grpc")],
            body,
            16,
        );
        (handle, answer)
    }

    fn opened_stream(handle: jlong) -> ResponseStream {
        open_stream(&android(), unsafe { take_opener(handle) }, 200, None, 0).unwrap()
    }

    #[test]
    fn a_streamed_answer_yields_its_head_and_body_before_it_ends() {
        let body: Vec<u8> = (0..200u8).collect();
        let (handle, answer) = streamed_answer(&body);
        let mut stream = opened_stream(handle);

        let (early, late) = answer.split_at(answer.len() / 2);
        let mut seen = StreamEvents::default();
        for byte in early {
            let events = stream.push(&[*byte]).unwrap();
            assert!(!events.end);
            if events.head.is_some() {
                seen.head = events.head;
            }
            seen.body.extend(events.body);
        }
        let (status, headers) = seen.head.expect("the head comes out with the first chunks");
        assert_eq!(status, 200);
        assert_eq!(
            unpack_fields(&headers).unwrap(),
            vec![(b"content-type".to_vec(), b"application/grpc".to_vec())]
        );
        assert!(!seen.body.is_empty(), "body bytes come out before the end");
        assert_eq!(seen.body, body[..seen.body.len()]);

        let rest = stream.push(late).unwrap();
        assert!(rest.head.is_none());
        seen.body.extend(rest.body);
        let last = stream.finish().unwrap();
        assert!(last.end);
        seen.body.extend(last.body);
        assert_eq!(seen.body, body);
    }

    #[test]
    fn a_streamed_answer_cut_before_its_final_chunk_is_truncated() {
        let (handle, answer) = streamed_answer(&[7; 200]);
        let mut stream = opened_stream(handle);
        let events = stream.push(&answer[..answer.len() / 2]).unwrap();
        assert!(events.head.is_some());
        let failure = stream.finish().err().unwrap();
        assert_eq!(failure.kind, KIND_OTHER);
        assert_eq!(failure.message, Error::Truncated.to_string());
    }

    /// Whole, as streamed: the core's `Error::Truncated` is `KIND_OTHER` (gRPC `UNAVAILABLE`).
    #[test]
    fn a_whole_answer_cut_before_its_final_chunk_is_truncated() {
        let (handle, answer) = streamed_answer(&[7; 200]);
        let failure = complete(
            &android(),
            unsafe { take_opener(handle) },
            200,
            Some(CONTENT_TYPE_CHUNKED_RES),
            &answer[..answer.len() / 2],
            0,
        )
        .err()
        .unwrap();
        assert_eq!(failure.kind, KIND_OTHER);
        assert_eq!(failure.message, Error::Truncated.to_string());
    }

    /// A non-final chunk that does not open is `KIND_OPEN` (gRPC `INTERNAL`) as the final one is,
    /// streamed or whole: the core reports it as `Error::Open` itself.
    #[test]
    fn a_tampered_chunk_fails_as_soon_as_it_is_complete() {
        let (handle, mut answer) = streamed_answer(&[7; 200]);
        answer[20] ^= 1;
        let mut stream = opened_stream(handle);
        let failure = stream.push(&answer[..answer.len() / 2]).err().unwrap();
        assert_eq!(failure.kind, KIND_OPEN);

        let (handle, mut answer) = streamed_answer(&[7; 200]);
        answer[20] ^= 1;
        let failure = complete(
            &android(),
            unsafe { take_opener(handle) },
            200,
            None,
            &answer,
            0,
        )
        .err()
        .unwrap();
        assert_eq!(failure.kind, KIND_OPEN);
    }

    #[test]
    fn a_streamed_answer_over_the_cap_fails_before_it_is_buffered() {
        let (handle, answer) = streamed_answer(&[7; 200]);
        let mut stream = opened_stream(handle);
        stream.guard = SizeGuard::new(Some(64));
        stream.push(&answer[..64]).unwrap();
        let failure = stream.push(&answer[64..65]).err().unwrap();
        assert_eq!(failure.kind, KIND_TOO_LARGE);
    }

    #[test]
    fn opening_a_stream_spends_the_opener_and_needs_a_live_one() {
        let failure = open_stream(&android(), None, 200, None, 0).err().unwrap();
        assert_eq!(failure.kind, KIND_ARGUMENT);
        let failure = open_stream(
            &android(),
            unsafe { take_opener(sealed_handle()) },
            503,
            None,
            0,
        )
        .err()
        .unwrap();
        assert_eq!(failure.kind, KIND_REFUSED);
        assert!(unsafe { borrow_stream(0) }.is_err());
        unsafe { free_stream(0) };
        let handle = stream_handle(opened_stream(sealed_handle()));
        assert!(unsafe { borrow_stream(handle) }.is_ok());
        unsafe { free_stream(handle) };
    }

    #[test]
    fn a_request_with_a_torn_header_list_is_a_binary_http_failure() {
        let failure = request_from_parts(
            b"GET".to_vec(),
            b"https".to_vec(),
            b"a.example".to_vec(),
            b"/".to_vec(),
            &[0, 0, 0, 9, 1],
            Vec::new(),
        )
        .err()
        .unwrap();
        assert_eq!(failure.kind, KIND_BHTTP_FORMAT);
    }

    #[test]
    fn without_a_configuration_no_host_is_a_gateway() {
        let off = OhttpNetworks::default();
        let failure = verify_key_config_with(
            &android(),
            &off,
            TESTNET_HOST,
            &envelope(&signer(), "testnet", NOW - 3600, NOW + 3600),
            NOW,
            Some(&signer().verifying_key()),
        )
        .err()
        .unwrap();
        assert_eq!(failure.kind, KIND_KEY_CONFIG);
        assert!(known_network_of(&off, TESTNET_HOST).is_err());
        assert!(off.relay_for(TESTNET_HOST).is_none());
    }

    #[test]
    fn the_installed_configuration_decides_the_network_of_a_gateway() {
        let guard = crate::ohttp_config::lock_installed();
        assert!(known_network_of(&installed_networks(), TESTNET_HOST).is_err());
        guard.set(Some(crate::ohttp_config::example::networks()));
        let networks = installed_networks();
        assert_eq!(
            known_network_of(&networks, TESTNET_HOST).unwrap(),
            Network::Testnet
        );
        assert_eq!(
            known_network_of(&networks, "ohttp-gateway.example").unwrap(),
            Network::Mainnet
        );
        assert!(known_network_of(&networks, "lightwalletd.example").is_err());
    }

    #[test]
    fn the_signed_config_url_follows_the_android_rule() {
        let rule = android().signed_config_url;
        assert_eq!(
            signed_config_url("https://relay.example/relay/", rule).unwrap(),
            "https://relay.example/ohttp-configs/signed"
        );
        assert_eq!(
            signed_config_url("https://relay.example", rule).unwrap(),
            "https://relay.example/ohttp-configs/signed"
        );
    }

    /// A testnet configuration whose relay value is `relay_url` (one relay or a list).
    fn testnet_with_relays(relay_url: &str) -> OhttpNetworks {
        let testnet = zodl_ohttp_client::OhttpConfig::new(zodl_ohttp_client::OhttpConfigParams {
            relay_url,
            ..crate::ohttp_config::example::TESTNET
        })
        .expect("valid relay list");
        OhttpNetworks::new(None, Some(testnet)).expect("one network")
    }

    #[test]
    fn the_relays_of_a_gateway_are_listed_in_configuration_order() {
        let list = testnet_with_relays(
            "https://relay-order-a.example/relay,https://relay-order-b.example/gateway",
        );
        assert_eq!(
            relays_of(&list, TESTNET_HOST),
            [
                "https://relay-order-a.example/relay",
                "https://relay-order-b.example/gateway"
            ]
        );
        // The stable relay is the first one listed.
        assert_eq!(
            list.relay_for(TESTNET_HOST),
            Some("https://relay-order-a.example/relay")
        );

        let single = testnet_with_relays("https://relay-order-single.example/relay");
        assert_eq!(
            relays_of(&single, TESTNET_HOST),
            ["https://relay-order-single.example/relay"]
        );
        assert!(relays_of(&single, "ohttp-gateway.example").is_empty());
        assert!(relays_of(&OhttpNetworks::default(), TESTNET_HOST).is_empty());
    }

    #[test]
    fn one_relay_is_always_the_relay_chosen() {
        let single = testnet_with_relays("https://relay-choice-single.example/relay");
        for _ in 0..50 {
            assert_eq!(
                single.choose_relay_for(TESTNET_HOST),
                Some("https://relay-choice-single.example/relay")
            );
        }
        assert_eq!(single.choose_relay_for("lightwalletd.example"), None);
    }

    #[test]
    fn a_reported_failure_holds_a_relay_out_of_the_choice_until_a_success() {
        // Relay names of this test alone: the selector is process-wide.
        let a = "https://relay-hold-a.example/relay";
        let b = "https://relay-hold-b.example/relay";
        let list = testnet_with_relays(&format!("{a},{b}"));
        let draws = |n| {
            (0..n)
                .map(|_| list.choose_relay_for(TESTNET_HOST).unwrap().to_owned())
                .collect::<Vec<_>>()
        };
        let both = draws(200);
        assert!(both.iter().any(|r| r == a) && both.iter().any(|r| r == b));

        note_relay_outcome(
            RelaySelector::global(),
            a,
            RelayOutcome::Failure,
            0,
            RelayProbe::NONE,
        );
        assert!(draws(200).iter().all(|r| r == b), "a is held out");

        note_relay_outcome(
            RelaySelector::global(),
            a,
            RelayOutcome::Success,
            0,
            RelayProbe::NONE,
        );
        assert!(
            draws(200).iter().any(|r| r == a),
            "the success ended the hold"
        );
    }

    #[test]
    fn a_late_success_does_not_end_a_hold_that_began_after_its_request_was_sent() {
        let a = "https://relay-late-a.example/relay";
        let b = "https://relay-late-b.example/relay";
        let list = testnet_with_relays(&format!("{a},{b}"));

        note_relay_outcome(
            RelaySelector::global(),
            a,
            RelayOutcome::Failure,
            0,
            RelayProbe::NONE,
        );
        // Sent a second before the failure that began the hold.
        note_relay_outcome(
            RelaySelector::global(),
            a,
            RelayOutcome::Success,
            1_000_000_000,
            RelayProbe::NONE,
        );

        for _ in 0..200 {
            assert_eq!(list.choose_relay_for(TESTNET_HOST), Some(b));
        }
        note_relay_outcome(
            RelaySelector::global(),
            a,
            RelayOutcome::Success,
            0,
            RelayProbe::NONE,
        );
    }

    #[test]
    fn the_sent_instant_is_the_age_the_jvm_measured_before_now() {
        let now = Instant::now();
        assert_eq!(sent_at(now, 0), now);
        assert_eq!(sent_at(now, -5), now, "a negative age is now");
        assert_eq!(sent_at(now, 1_500_000), now - Duration::from_micros(1_500));
        // An age longer than the clock can go back is now, not a panic.
        let _ = sent_at(now, jlong::MAX);
    }

    #[test]
    fn an_ineligible_relay_is_never_chosen_and_none_is_left_when_every_relay_is() {
        let a = "https://relay-where-a.example/relay";
        let b = "https://relay-where-b.example/relay";
        let list = testnet_with_relays(&format!("{a},{b}"));
        let only_b = [a.to_owned()];
        for _ in 0..200 {
            assert_eq!(
                choose_relay_excluding(&list, TESTNET_HOST, &only_b).map(|(r, _)| r),
                Some(b)
            );
        }
        // Every relay out: no relay, the request fails locally with nothing sent.
        let none = [a.to_owned(), b.to_owned()];
        assert_eq!(choose_relay_excluding(&list, TESTNET_HOST, &none), None);
        // Nothing excluded: both share the choice.
        let both: Vec<&str> = (0..200)
            .filter_map(|_| choose_relay_excluding(&list, TESTNET_HOST, &[]).map(|(r, _)| r))
            .collect();
        assert!(both.contains(&a) && both.contains(&b));
        assert_eq!(
            choose_relay_excluding(&list, "lightwalletd.example", &[]),
            None
        );
    }

    #[test]
    fn an_answered_status_neither_holds_a_relay_nor_ends_its_hold() {
        let a = "https://relay-answered-a.example/relay";
        let b = "https://relay-answered-b.example/relay";
        let list = testnet_with_relays(&format!("{a},{b}"));
        for status in [400, 409, 413, 415, 422, 426] {
            assert!(zodl_ohttp_client::relay_status_answered(status), "{status}");
            assert!(
                !zodl_ohttp_client::relay_status_fails_over(status),
                "{status}"
            );
        }

        // Not a failure: the relay keeps its share.
        note_relay_outcome(
            RelaySelector::global(),
            a,
            RelayOutcome::Answered,
            0,
            RelayProbe::NONE,
        );
        let drawn: Vec<&str> = (0..200)
            .filter_map(|_| list.choose_relay_for(TESTNET_HOST))
            .collect();
        assert!(drawn.contains(&a));

        // Not a success: a running hold stays.
        note_relay_outcome(
            RelaySelector::global(),
            a,
            RelayOutcome::Failure,
            0,
            RelayProbe::NONE,
        );
        note_relay_outcome(
            RelaySelector::global(),
            a,
            RelayOutcome::Answered,
            0,
            RelayProbe::NONE,
        );
        for _ in 0..200 {
            assert_eq!(list.choose_relay_for(TESTNET_HOST), Some(b));
        }
        note_relay_outcome(
            RelaySelector::global(),
            a,
            RelayOutcome::Success,
            0,
            RelayProbe::NONE,
        );
    }

    #[test]
    fn a_relay_probe_survives_the_rust_jlong_cast_round_trip_bit_for_bit() {
        for raw in [0, 1, 0x7fff_ffff_ffff_ffff, 0x8000_0000_0000_0000, u64::MAX] {
            let probe = RelayProbe::from_raw(raw);
            assert_eq!(probe_from_jni(probe_to_jni(probe)).to_raw(), raw);
        }
        assert_eq!(probe_to_jni(RelayProbe::NONE), 0);
        assert_eq!(probe_from_jni(0).to_raw(), RelayProbe::NONE.to_raw());
    }

    #[test]
    fn a_choice_that_is_no_probe_hands_out_none() {
        // No relay of this list was ever held: no choice is a probe.
        let list = testnet_with_relays(
            "https://relay-noprobe-a.example/relay,https://relay-noprobe-b.example/relay",
        );
        for _ in 0..50 {
            let (_, probe) = choose_relay_excluding(&list, TESTNET_HOST, &[]).unwrap();
            assert_eq!(probe.to_raw(), RelayProbe::NONE.to_raw());
            assert!(!probe.is_probe());
        }
    }

    /// The relay weights test vector of `zodl-ohttp-client` (its
    /// `docs/relay-weights-test-vector.json`, copied unchanged).
    fn relay_weights_vector() -> serde_json::Value {
        serde_json::from_str(include_str!("fixtures/relay-weights-test-vector.json"))
            .expect("the relay weights test vector")
    }

    /// `envelope` carrying `block` (raw JSON, as the gateway serves it) as its `relay_weights`
    /// field. The envelope's signature does not cover the block, so it stays valid.
    fn with_relay_weights(envelope: &[u8], block: &str) -> Vec<u8> {
        let text = std::str::from_utf8(envelope).unwrap();
        let open = text.strip_suffix('}').expect("a JSON object");
        format!(r#"{open},"relay_weights":{block}}}"#).into_bytes()
    }

    /// A signed relay weights block in a real envelope is taken through the path the JNI uses:
    /// the configuration installed by `ohttp_config::install` (as `nativeConfigure` does) and
    /// the envelope checked by `verify_key_config_with` without a test signer (as the JNI entry
    /// point does), at the vector's `seq`. Without a key the block is not taken, and a tampered
    /// block is ignored while the envelope still opens.
    #[test]
    fn a_signed_relay_weights_block_is_taken_through_the_installed_configuration() {
        let vector = relay_weights_vector();
        let field = |name: &str| vector[name].as_str().unwrap().to_owned();
        let now = vector["seq"].as_u64().unwrap();
        let relays = vector["relay_urls_canonical"]
            .as_array()
            .unwrap()
            .iter()
            .map(|url| url.as_str().unwrap())
            .collect::<Vec<_>>()
            .join(",");
        let block = field("block_json");
        let values = |weights_key: &str| {
            Some([
                TESTNET_HOST.to_string(),
                relays.clone(),
                "testnet.ohttp-keys.example".to_string(),
                hex::encode(signer().verifying_key().as_bytes()),
                weights_key.to_string(),
            ])
        };
        let envelope = envelope(&signer(), "testnet", now - 3600, now + 3600);
        let verify = |json: &[u8]| {
            verify_key_config_with(
                &android(),
                &installed_networks(),
                TESTNET_HOST,
                json,
                now,
                None,
            )
        };
        let weights_at_seq = || {
            installed_networks()
                .get(Network::Testnet)
                .unwrap()
                .relay_weights_at(now)
        };

        // No relay weights key: the envelope opens and its block is not read.
        {
            let _guard = crate::ohttp_config::lock_installed();
            crate::ohttp_config::install(
                &crate::ohttp_state_files::SystemStateFiles,
                None,
                values(""),
            )
            .unwrap();
            assert!(verify(&with_relay_weights(&envelope, &block)).is_ok());
            assert_eq!(weights_at_seq(), RelayWeightsStatus::AppDefaults);
        }

        let _guard = crate::ohttp_config::lock_installed();
        crate::ohttp_config::install(
            &crate::ohttp_state_files::SystemStateFiles,
            None,
            values(&field("public_key_hex")),
        )
        .unwrap();

        // A tampered block (other weights under the same signature): ignored, and the
        // envelope still opens.
        let tampered = block.replace(r#""weights":[70,30]"#, r#""weights":[30,70]"#);
        assert_ne!(tampered, block);
        assert!(verify(&with_relay_weights(&envelope, &tampered)).is_ok());
        assert_eq!(weights_at_seq(), RelayWeightsStatus::AppDefaults);

        // The signed block: taken, with the vector's block id.
        assert!(verify(&with_relay_weights(&envelope, &block)).is_ok());
        let RelayWeightsStatus::Block(held) = weights_at_seq() else {
            panic!("the signed block was not taken");
        };
        assert_eq!(held.id(), field("block_id"));
        assert_eq!(held.weights(), [70, 30]);
        // The vector's block expired long before the wall clock now: the diagnostic, which reads
        // the clock, shows the app's own shares.
        assert_eq!(crate::ohttp_config::relay_weights_block_id(true), "");
    }

    #[test]
    fn a_negative_minimum_signing_generation_is_refused() {
        assert_eq!(min_signing_generation(0).unwrap(), 0);
        assert_eq!(min_signing_generation(7).unwrap(), 7);
        assert!(matches!(
            min_signing_generation(-1),
            Err(Error::Setup {
                what: "min_signing_generation",
                ..
            })
        ));
    }

    #[test]
    fn a_version_2_network_refuses_a_version_1_envelope() {
        let _guard = crate::ohttp_config::lock_installed();
        let dir = crate::ohttp_pq::tests::temp_dir("v1-refused");
        ohttp_pq::configure_envelope_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            Some(&dir),
            None,
            Some(&crate::ohttp_pq::tests::values(1)),
        )
        .unwrap();
        let networks = crate::ohttp_config::example::networks();
        let v1 = envelope(&signer(), "testnet", NOW - 3600, NOW + 3600);
        let refused = verify_key_config(&android(), &networks, TESTNET_HOST, &v1, NOW);
        ohttp_pq::configure_envelope_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            None,
            None,
            None,
        )
        .unwrap();
        assert!(refused.is_err());
    }

    #[test]
    fn a_classic_key_held_to_pq1_is_never_sealed() {
        let _guard = crate::ohttp_config::lock_installed();
        let key = verified_key();
        let config = SuiteKeyConfig::from_bytes(&key.key).unwrap();
        ohttp_pq::register_key_at(
            ohttp_pq::config_epoch(),
            Network::Testnet,
            &config,
            PqFloor::Pq1,
        );
        let refused = encapsulate_pinned(
            &android(),
            &key.key,
            &request(),
            ohttp_pq::SuiteCode::UNPINNED,
            None,
        );
        ohttp_pq::register_key_at(
            ohttp_pq::config_epoch(),
            Network::Testnet,
            &config,
            PqFloor::None,
        );
        assert!(refused.is_err());
    }

    #[test]
    fn an_excluded_relay_is_not_permitted() {
        use crate::ohttp_config::weights_v2_fixtures as w;
        let tag = "permitted";
        let config = w::config(tag, Some(0x81))
            .with_relay_weights_pq_key(1, &w::ml_pub_hex(0x82))
            .unwrap();
        let networks = OhttpNetworks::new(None, Some(config.clone())).unwrap();
        let [a, b, _] = w::relays(tag);
        let gateway = w::gateway(tag);
        assert!(relay_permitted(&networks, &gateway, &a));
        assert!(!relay_permitted(&networks, "not-a-gateway.example", &a));
        assert!(!relay_permitted(
            &networks,
            &gateway,
            "https://elsewhere.example/relay"
        ));
        let object = w::object(&config, w::now() - 60, &[0, 100, 0], &[1, 0, 0], 0x81, 0x82);
        config
            .take_relay_weights_v2(Network::Testnet, &object)
            .unwrap();
        assert!(!relay_permitted(&networks, &gateway, &a));
        assert!(relay_permitted(&networks, &gateway, &b));
    }
}
