//! JNI surface of [`crate::coinbase_onramp`]: the signed buy session request (wallet database and
//! spending key) and the reading of the gateway's answers (pure).
//!
//! No error thrown from here carries caller input or answer content: every message is one of the
//! fixed [`OnrampError`] texts.

use std::ptr;
use std::time::{SystemTime, UNIX_EPOCH};

use jni::{
    JNIEnv,
    objects::{JByteArray, JClass, JString, JValue},
    sys::{jint, jobject, jobjectArray, jstring},
};

use crate::coinbase_onramp::{self, OnrampError, Preset, SessionAnswer};
use crate::utils::{self, catch_unwind, exception::unwrap_exc_or, java_nullable_string_to_rust};
use crate::{account_id_from_jni, decode_usk, parse_network, system_rng, wallet_db_for_write};

const JNI_ANSWER: &str = "cash/z/ecc/android/sdk/internal/model/JniCoinbaseOnrampAnswer";

/// The `refusal` code of a `JniCoinbaseOnrampAnswer` that carries a session
/// (`JniCoinbaseOnrampAnswer.REFUSAL_NONE` on the Kotlin side). The refusals take the codes of
/// [`coinbase_onramp::Refusal`], 1 to 7.
const ANSWER_SESSION: jint = 0;

/// Returns the `POST /v1/session` body of a buy session for an external transparent address of
/// the account, signed with that address's key at the current time.
///
/// `fiat` and `amount` are both null (no preset) or both set. `previous` is null or the body of
/// the account's last request: its address is used again while it has received no funds;
/// otherwise the call takes the account's next address within its gap limit. Every call takes a
/// new partner reference.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustBackend_createCoinbaseOnrampBuyRequest<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    db_data: JString<'local>,
    account_uuid: JByteArray<'local>,
    usk: JByteArray<'local>,
    fiat: JString<'local>,
    amount: JString<'local>,
    previous: JString<'local>,
    network_id: jint,
) -> jstring {
    let res = catch_unwind(&mut env, |env| {
        let _span = tracing::info_span!("RustBackend.createCoinbaseOnrampBuyRequest").entered();
        // Every failure is one of the fixed texts: the helpers' own messages name paths and values.
        let network = parse_network(network_id).map_err(|_| OnrampError::Database)?;
        // IMMEDIATE: reserving the address reads and then writes, so a deferred transaction could
        // fail with "database is locked" when a sync commit lands in between.
        let mut db_data = wallet_db_for_write(system_rng(), env, network, db_data)
            .map_err(|_| OnrampError::Database)?;
        let account_uuid =
            account_id_from_jni(env, account_uuid).map_err(|_| OnrampError::KeyMismatch)?;
        let usk = decode_usk(env, usk).map_err(|_| OnrampError::KeyMismatch)?;
        let fiat = java_nullable_string_to_rust(env, &fiat)?;
        let amount = java_nullable_string_to_rust(env, &amount)?;
        let previous = java_nullable_string_to_rust(env, &previous)?;
        let preset = match (fiat.as_deref(), amount.as_deref()) {
            (None, None) => None,
            (Some(fiat), Some(amount)) => Some(Preset::new(fiat, amount)?),
            _ => return Err(OnrampError::InvalidPreset.into()),
        };
        let timestamp = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_err(|_| OnrampError::ClockBeforeUnixEpoch)?
            .as_secs();
        let body = coinbase_onramp::buy_request(
            &mut db_data,
            &network,
            account_uuid,
            &usk,
            preset,
            previous.as_deref(),
            timestamp,
            &mut system_rng(),
        )?;
        Ok(env.new_string(body)?.into_raw())
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// Reads the gateway's answer to `POST /v1/session` (inner status and body) into a
/// `JniCoinbaseOnrampAnswer`: `refusal` 0 with the hosted page URL and its expiry, or a refusal
/// code with neither. Throws when a 200 answer is not of the documented shape or leads anywhere
/// but the hosted Coinbase page.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustCoinbaseOnramp_readSessionAnswer<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    status: jint,
    body: JByteArray<'local>,
) -> jobject {
    let res = catch_unwind(&mut env, |env| {
        let status = u16::try_from(status).map_err(|_| OnrampError::MalformedAnswer)?;
        let body = utils::java_bytes_to_rust(env, &body)?;
        let (refusal, url, expires_at) = match coinbase_onramp::read_session_answer(status, &body)?
        {
            SessionAnswer::Session(session) => {
                let (url, expires_at) = session.into_parts();
                (ANSWER_SESSION, Some(url), expires_at)
            }
            SessionAnswer::Refused(refusal) => (refusal.code(), None, 0),
        };
        let url = match url {
            Some(url) => env.new_string(url.into_string())?.into(),
            None => jni::objects::JObject::null(),
        };
        let expires_at = i64::try_from(expires_at).map_err(|_| OnrampError::MalformedAnswer)?;
        let answer = env.new_object(
            JNI_ANSWER,
            "(ILjava/lang/String;J)V",
            &[
                JValue::Int(refusal),
                (&url).into(),
                JValue::Long(expires_at),
            ],
        )?;
        Ok(answer.into_raw())
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}

/// Reads the gateway's answer to `GET /v1/availability` into the countries where buying is
/// offered (empty when switched off). Throws when the answer is not a 200 of the documented
/// shape.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustCoinbaseOnramp_readAvailability<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    status: jint,
    body: JByteArray<'local>,
) -> jobjectArray {
    let res = catch_unwind(&mut env, |env| {
        let status = u16::try_from(status).map_err(|_| OnrampError::MalformedAnswer)?;
        let body = utils::java_bytes_to_rust(env, &body)?;
        let countries = coinbase_onramp::read_availability(status, &body)?;
        Ok(
            utils::rust_vec_to_java(env, countries, "java/lang/String", |env, code| {
                env.new_string(code)
            })?
            .into_raw(),
        )
    });
    unwrap_exc_or(&mut env, res, ptr::null_mut())
}
