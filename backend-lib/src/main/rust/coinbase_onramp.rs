//! Coinbase Onramp buy sessions through the wallet's OHTTP gateway: the signed session request
//! and the reading of the gateway's answers.
//!
//! The gateway mints the Coinbase session itself; the wallet only proves that it holds the key of
//! the transparent address the session pays to. The request body is
//! `{"flow":"buy","address":"t1...","ref":"<base32>","fiat"?:"USD","amount"?:"50",
//! "timestamp":"<unix seconds>","signature":"<base64>"}`, where `signature` signs the text
//! `zodl-onramp-session-v1` LF `<address>` LF `<timestamp>` as a Zcash signed message
//! (double SHA-256 of `0x16 "Zcash Signed Message:\n" compactsize(len) message`), encoded as
//! 65 bytes `31 + recovery id || r || s` (compressed key, low `s`) in padded standard base64.
//!
//! The address is an external transparent address of the account, never the Unified Address and
//! never one that is already known to have received funds: the address of the account's previous
//! request when the caller passes that request and the address is still unfunded, otherwise the
//! account's next address. The signature is only ever made here, over this fixed message: nothing
//! lets a caller sign text of its choosing.
//!
//! Nothing in this module logs, and no error it returns carries the address, the signature, the
//! reference or any part of an answer.

use base64::{Engine as _, engine::general_purpose::STANDARD as BASE64};
use onramp_secp256k1::{Message, PublicKey, SecretKey, ecdsa::RecoverableSignature};
use rand::Rng;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use transparent::address::TransparentAddress;
use zcash_client_backend::{
    data_api::{Account as _, WalletRead, WalletWrite},
    wallet::{Exposure, GapMetadata},
};
use zcash_client_sqlite::AccountUuid;
use zcash_encoding::CompactSize;
use zcash_keys::keys::transparent::TransparentKeyScope;
use zcash_keys::{
    address::TransparentReceiver,
    encoding::AddressCodec,
    keys::{ReceiverRequirement, UnifiedAddressRequest, UnifiedSpendingKey},
};
use zcash_protocol::consensus::Parameters;

/// The first line of every signed session message.
pub(crate) const MESSAGE_DOMAIN: &str = "zodl-onramp-session-v1";

/// The `signmessage` prefix of a Zcash signed message.
const SIGNED_MESSAGE_MAGIC: &[u8] = b"Zcash Signed Message:\n";

/// The only page an answer's URL may lead to.
pub(crate) const HOSTED_PAGE_PREFIX: &str = "https://pay.coinbase.com/";

/// The longest URL taken from an answer.
const MAX_URL_LEN: usize = 4096;

/// The longest encoding of a compact size: a marker byte and eight bytes of value.
const MAX_COMPACT_SIZE_LEN: usize = 9;

/// The length of a compact signature: the header byte, then `r` and `s` (32 bytes each).
const COMPACT_SIGNATURE_LEN: usize = 65;

/// The header byte of a compact signature is this plus the recovery id (0 to 3): 27, the base of
/// the Bitcoin `signmessage` encoding, plus 4 because the signing key is a compressed key.
const COMPACT_SIGNATURE_HEADER_COMPRESSED: u8 = 31;

/// The fewest cents a preset amount may be (1.00).
const MIN_PRESET_CENTS: u32 = 100;

/// The most cents a preset amount may be (10000.00).
const MAX_PRESET_CENTS: u32 = 1_000_000;

/// The most digits of a preset amount's whole part (10000 has five).
const MAX_WHOLE_DIGITS: usize = 5;

/// The most digits of a preset amount's fraction (cents).
const MAX_FRACTION_DIGITS: usize = 2;

/// Cents in one unit of a fiat currency: the whole part of an amount times this is its cents.
const CENTS_PER_UNIT: u32 = 100;

/// Cents in a tenth: a one-digit fraction times this is its cents.
const CENTS_PER_TENTH: u32 = 10;

/// The most countries taken from an availability document (ISO 3166-1 has fewer).
const MAX_COUNTRIES: usize = 300;

/// The random bytes of a partner reference (128 bits, 26 base32 characters).
const REF_BYTES: usize = 16;

/// RFC 4648 base32 alphabet, upper case.
const BASE32: &[u8; 32] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

/// The bits one base32 character carries.
const BASE32_BITS: u32 = 5;

/// The mask of the low [`BASE32_BITS`] bits of a byte: an index into [`BASE32`].
const BASE32_MASK: u8 = 0b1_1111;

/// Why a session request could not be made or an answer could not be read. The messages are
/// fixed: none carries caller input or answer content.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[non_exhaustive]
pub(crate) enum OnrampError {
    /// The preset fiat currency or amount is not one the gateway takes.
    InvalidPreset,
    /// The account has no fresh transparent address to give (for example at the gap limit).
    NoAddress,
    /// The spending key is not the account's, or the address is not derived from it.
    KeyMismatch,
    /// The wallet database could not be read or written.
    Database,
    /// An answer of the gateway is not of the documented shape.
    MalformedAnswer,
    /// The device clock is before the Unix epoch, so no timestamp can be signed.
    ClockBeforeUnixEpoch,
}

impl std::fmt::Display for OnrampError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            OnrampError::InvalidPreset => "the preset fiat currency or amount is not supported",
            OnrampError::NoAddress => "no fresh transparent address is available for the account",
            OnrampError::KeyMismatch => "the spending key does not match the account's address",
            OnrampError::Database => "the wallet database could not be used",
            OnrampError::MalformedAnswer => "the onramp answer is not of the expected shape",
            OnrampError::ClockBeforeUnixEpoch => "the device clock is before 1970",
        })
    }
}

impl std::error::Error for OnrampError {}

/// A fiat currency a preset amount may be in.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Fiat {
    Usd,
    Cad,
    Gbp,
    Eur,
}

impl Fiat {
    /// The currency of the ISO 4217 code `code` (upper case), if a preset may be in it.
    fn from_code(code: &str) -> Option<Self> {
        match code {
            "USD" => Some(Fiat::Usd),
            "CAD" => Some(Fiat::Cad),
            "GBP" => Some(Fiat::Gbp),
            "EUR" => Some(Fiat::Eur),
            _ => None,
        }
    }

    /// The ISO 4217 code of the currency, as the gateway takes it.
    pub(crate) fn code(self) -> &'static str {
        match self {
            Fiat::Usd => "USD",
            Fiat::Cad => "CAD",
            Fiat::Gbp => "GBP",
            Fiat::Eur => "EUR",
        }
    }
}

/// A preset amount for the hosted page that the gateway takes: a [`Fiat`] currency and an amount
/// between 1 and 10000 with at most two decimals, kept as the caller wrote it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct Preset<'a> {
    fiat: Fiat,
    amount: &'a str,
}

impl<'a> Preset<'a> {
    /// The preset of the currency code `fiat` and the decimal `amount`, or
    /// [`OnrampError::InvalidPreset`] when the gateway does not take it.
    pub(crate) fn new(fiat: &str, amount: &'a str) -> Result<Self, OnrampError> {
        let fiat = Fiat::from_code(fiat).ok_or(OnrampError::InvalidPreset)?;
        if !is_preset_amount(amount) {
            return Err(OnrampError::InvalidPreset);
        }
        Ok(Preset { fiat, amount })
    }

    /// The currency of the amount.
    pub(crate) fn fiat(&self) -> Fiat {
        self.fiat
    }

    /// The amount, as the caller wrote it.
    pub(crate) fn amount(&self) -> &'a str {
        self.amount
    }
}

/// The session message of `address` at `timestamp` (decimal Unix seconds).
pub(crate) fn session_message(address: &str, timestamp: u64) -> String {
    format!("{MESSAGE_DOMAIN}\n{address}\n{timestamp}")
}

/// Appends the compact size of `len` to `out`.
fn push_compact_size(out: &mut Vec<u8>, len: usize) {
    // `usize` is at most 64 bits wide on every target Rust supports.
    let len = u64::try_from(len).expect("a usize fits in a u64");
    // Unbounded: the consensus limit of `CompactSize::write` is about transaction fields, not
    // signed messages. Writing to a `Vec` does not fail.
    CompactSize::write_unbounded(out, len).expect("writing to a Vec does not fail");
}

/// The hash a Zcash signed message is signed over.
pub(crate) fn signed_message_hash(message: &[u8]) -> [u8; 32] {
    let mut data = Vec::with_capacity(
        MAX_COMPACT_SIZE_LEN + SIGNED_MESSAGE_MAGIC.len() + MAX_COMPACT_SIZE_LEN + message.len(),
    );
    push_compact_size(&mut data, SIGNED_MESSAGE_MAGIC.len());
    data.extend_from_slice(SIGNED_MESSAGE_MAGIC);
    push_compact_size(&mut data, message.len());
    data.extend_from_slice(message);
    Sha256::digest(Sha256::digest(&data)).into()
}

/// The session signature of `address` at `timestamp` with `key`, the key of `address` (its
/// compressed public key hashes to it): padded standard base64 of `31 + recovery id || r || s`.
/// The signature is deterministic (RFC 6979) and its `s` is low.
pub(crate) fn sign_session(key: &SecretKey, address: &str, timestamp: u64) -> String {
    let hash = signed_message_hash(session_message(address, timestamp).as_bytes());
    let signature = RecoverableSignature::sign_ecdsa_recoverable(Message::from_digest(hash), key);
    let (recovery_id, rs) = signature.serialize_compact();
    let mut bytes = [0u8; COMPACT_SIGNATURE_LEN];
    // The recovery id is 0 to 3, so the sum is at most 34.
    bytes[0] = COMPACT_SIGNATURE_HEADER_COMPRESSED + recovery_id.to_u8();
    bytes[1..].copy_from_slice(&rs);
    BASE64.encode(bytes)
}

/// A new partner reference: 128 random bits in base32 (26 characters, no padding).
pub(crate) fn new_partner_ref<R: Rng + ?Sized>(rng: &mut R) -> String {
    let mut bytes = [0u8; REF_BYTES];
    rng.fill_bytes(&mut bytes);
    base32(&bytes)
}

fn base32(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len().div_ceil(5) * 8);
    // The low byte of a shifted buffer, masked to the bits of one character.
    let symbol =
        |shifted: u32| char::from(BASE32[usize::from(shifted.to_le_bytes()[0] & BASE32_MASK)]);
    let mut buffer: u32 = 0;
    let mut bits: u32 = 0;
    for &byte in bytes {
        buffer = (buffer << u8::BITS) | u32::from(byte);
        bits += u8::BITS;
        while bits >= BASE32_BITS {
            bits -= BASE32_BITS;
            out.push(symbol(buffer >> bits));
        }
    }
    if bits > 0 {
        out.push(symbol(buffer << (BASE32_BITS - bits)));
    }
    out
}

/// Whether `amount` is a fiat amount the gateway takes: digits, at most two decimals, between 1
/// and 10000.
fn is_preset_amount(amount: &str) -> bool {
    let (whole, fraction) = match amount.split_once('.') {
        Some((whole, fraction)) => (whole, Some(fraction)),
        None => (amount, None),
    };
    let digits = |s: &str| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit());
    if !digits(whole)
        || (whole.len() > 1 && whole.starts_with('0'))
        || whole.len() > MAX_WHOLE_DIGITS
    {
        return false;
    }
    if fraction.is_some_and(|f| !digits(f) || f.len() > MAX_FRACTION_DIGITS) {
        return false;
    }
    // Neither parse can fail: the checks above leave a whole part of one to five ASCII digits and
    // a fraction of one or two, which fit in a `u32`.
    let whole: u32 = whole.parse().expect("one to five ASCII digits");
    let cents: u32 = fraction.map_or(0, |f| {
        let v: u32 = f.parse().expect("one or two ASCII digits");
        if f.len() == 1 { v * CENTS_PER_TENTH } else { v }
    });
    // At most 99999 * 100 + 99: no overflow.
    let total = whole * CENTS_PER_UNIT + cents;
    (MIN_PRESET_CENTS..=MAX_PRESET_CENTS).contains(&total)
}

#[derive(Serialize)]
struct SessionBody<'a> {
    flow: &'static str,
    address: &'a str,
    #[serde(rename = "ref")]
    partner_ref: &'a str,
    #[serde(skip_serializing_if = "Option::is_none")]
    fiat: Option<&'a str>,
    #[serde(skip_serializing_if = "Option::is_none")]
    amount: Option<&'a str>,
    timestamp: String,
    signature: String,
}

/// The `POST /v1/session` body of a buy session for `address`, signed with `key` at `timestamp`.
pub(crate) fn buy_session_body(
    key: &SecretKey,
    address: &str,
    partner_ref: &str,
    preset: Option<Preset<'_>>,
    timestamp: u64,
) -> Result<String, OnrampError> {
    let body = SessionBody {
        flow: "buy",
        address,
        partner_ref,
        fiat: preset.map(|p| p.fiat().code()),
        amount: preset.map(|p| p.amount()),
        timestamp: timestamp.to_string(),
        signature: sign_session(key, address, timestamp),
    };
    serde_json::to_string(&body).map_err(|_| OnrampError::MalformedAnswer)
}

/// The key of `address` under `usk`, when `address` is an external transparent address of
/// `account` derived from `usk`.
pub(crate) fn address_key<W>(
    wallet: &W,
    account: AccountUuid,
    usk: &UnifiedSpendingKey,
    address: &TransparentAddress,
) -> Result<SecretKey, OnrampError>
where
    W: WalletRead<AccountId = AccountUuid>,
{
    let metadata = wallet
        .get_transparent_address_metadata(account, &TransparentReceiver::Legacy(*address))
        .map_err(|_| OnrampError::Database)?
        .ok_or(OnrampError::KeyMismatch)?;
    let (scope, index) = match (metadata.scope(), metadata.address_index()) {
        (Some(scope), Some(index)) if scope == TransparentKeyScope::EXTERNAL => (scope, index),
        _ => return Err(OnrampError::KeyMismatch),
    };
    let key = usk
        .transparent()
        .ok_or(OnrampError::KeyMismatch)?
        .derive_secret_key(scope, index)
        .map_err(|_| OnrampError::KeyMismatch)?;
    let public = PublicKey::from_secret_key(&key);
    if TransparentAddress::from_pubkey(&public) != *address {
        return Err(OnrampError::KeyMismatch);
    }
    Ok(key)
}

/// The address of `previous` (an earlier request body of this module) when it can be used again:
/// an external transparent address of `account` that the wallet has not seen receive funds (it is
/// in the gap, as is every address after it). `None` otherwise, whatever the reason.
fn reusable_address<W>(
    wallet: &W,
    params: &impl Parameters,
    account: AccountUuid,
    previous: &str,
) -> Option<TransparentAddress>
where
    W: WalletRead<AccountId = AccountUuid>,
{
    #[derive(Deserialize)]
    struct Previous {
        address: String,
    }
    let previous: Previous = serde_json::from_str(previous).ok()?;
    let address = TransparentAddress::decode(params, &previous.address).ok()?;
    let metadata = wallet
        .get_transparent_address_metadata(account, &TransparentReceiver::Legacy(address))
        .ok()??;
    let unfunded = matches!(
        metadata.exposure(),
        Exposure::Exposed {
            gap_metadata: GapMetadata::InGap { .. },
            ..
        }
    );
    (metadata.scope() == Some(TransparentKeyScope::EXTERNAL) && unfunded).then_some(address)
}

/// A signed buy session request for an external transparent address of `account`: the
/// `POST /v1/session` body.
///
/// With `previous` (the body of the account's last onramp request), its address is used again
/// while the wallet has not seen it receive funds, so abandoned or failed attempts take no new
/// address. Otherwise the address is the transparent receiver of the account's next Unified
/// Address (which advances the account's address index, within the gap limit the wallet keeps
/// for restores). Every call takes a new partner reference and a new timestamp.
#[allow(clippy::too_many_arguments)]
pub(crate) fn buy_request<P, W, R>(
    wallet: &mut W,
    params: &P,
    account: AccountUuid,
    usk: &UnifiedSpendingKey,
    preset: Option<Preset<'_>>,
    previous: Option<&str>,
    timestamp: u64,
    rng: &mut R,
) -> Result<String, OnrampError>
where
    P: Parameters,
    W: WalletRead<AccountId = AccountUuid> + WalletWrite,
    R: Rng + ?Sized,
{
    // A `Preset` is valid by construction, so a bad preset fails before this call and burns no
    // address.
    // The key must be the account's before an address is taken, so a wrong key burns none.
    let account_key = wallet
        .get_account(account)
        .map_err(|_| OnrampError::Database)?
        .ok_or(OnrampError::KeyMismatch)?
        .ufvk()
        .and_then(|ufvk| ufvk.p2pkh().cloned());
    let usk_key = usk
        .transparent()
        .ok_or(OnrampError::KeyMismatch)?
        .to_account_pubkey();
    if account_key.as_ref() != Some(&usk_key) {
        return Err(OnrampError::KeyMismatch);
    }
    let address = match previous.and_then(|p| reusable_address(wallet, params, account, p)) {
        Some(address) => address,
        None => {
            let request = UnifiedAddressRequest::custom(
                ReceiverRequirement::Require,
                ReceiverRequirement::Omit,
                ReceiverRequirement::Require,
            )
            .map_err(|_| OnrampError::NoAddress)?;
            let (ua, _) = wallet
                .get_next_available_address(account, request)
                .map_err(|_| OnrampError::NoAddress)?
                .ok_or(OnrampError::NoAddress)?;
            *ua.transparent()
                .and_then(|receiver| receiver.legacy())
                .ok_or(OnrampError::NoAddress)?
        }
    };
    let mut key = address_key(wallet, account, usk, &address)?;
    let encoded = address.encode(params);
    let partner_ref = new_partner_ref(rng);
    let body = buy_session_body(&key, &encoded, &partner_ref, preset, timestamp);
    key.non_secure_erase();
    body
}

/// The URL of a hosted Coinbase page: [`HOSTED_PAGE_PREFIX`] and then visible ASCII but `\`
/// only, at most [`MAX_URL_LEN`] bytes.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct HostedPageUrl(String);

impl HostedPageUrl {
    /// `url` as a hosted page URL, or [`OnrampError::MalformedAnswer`] when it is not one.
    pub(crate) fn new(url: String) -> Result<Self, OnrampError> {
        let hosted = url.len() <= MAX_URL_LEN
            && url.starts_with(HOSTED_PAGE_PREFIX)
            && url.bytes().all(|b| b.is_ascii_graphic() && b != b'\\');
        if hosted {
            Ok(HostedPageUrl(url))
        } else {
            Err(OnrampError::MalformedAnswer)
        }
    }

    /// The URL.
    pub(crate) fn into_string(self) -> String {
        self.0
    }
}

/// A session the gateway minted: the hosted page to open, and when its session token expires.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct Session {
    url: HostedPageUrl,
    expires_at: u64,
}

impl Session {
    /// The session of the hosted page `url` whose token expires at `expires_at` (Unix seconds).
    pub(crate) fn new(url: HostedPageUrl, expires_at: u64) -> Self {
        Session { url, expires_at }
    }

    /// The hosted page URL and the expiry.
    pub(crate) fn into_parts(self) -> (HostedPageUrl, u64) {
        (self.url, self.expires_at)
    }
}

/// The outcome of a `POST /v1/session`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum SessionAnswer {
    /// The gateway minted a session.
    Session(Session),
    /// One of the gateway's fixed refusals, or an answer outside them.
    Refused(Refusal),
}

/// The fixed refusals of the alias. The values cross the FFI as a Java `int` (see [`Refusal::code`]);
/// 0 is not one of them, it stands for a session there.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub(crate) enum Refusal {
    /// The gateway refused the address.
    InvalidAddress = 1,
    /// The gateway refused the request body.
    InvalidRequest = 2,
    /// The signature or its timestamp was refused: often the device clock is off.
    InvalidSignature = 3,
    /// Switched off, not offered, or the gateway is busy.
    Unavailable = 4,
    /// A cap was reached; the `retry-after` header says when to try again.
    RateLimited = 5,
    /// Coinbase answered with an error or not at all.
    Upstream = 6,
    /// Any other answer.
    Unexpected = 7,
}

impl Refusal {
    /// The code of the refusal across the FFI.
    pub(crate) fn code(self) -> i32 {
        // Lossless: the enum is `#[repr(i32)]`, so this is its discriminant.
        self as i32
    }
}

#[derive(Deserialize)]
struct SessionOk {
    url: String,
    expires_at: u64,
}

#[derive(Deserialize)]
struct ErrorBody {
    error: String,
}

/// The meaning of the gateway's answer `status` / `body` to a `POST /v1/session`.
pub(crate) fn read_session_answer(status: u16, body: &[u8]) -> Result<SessionAnswer, OnrampError> {
    if status == 200 {
        let ok: SessionOk =
            serde_json::from_slice(body).map_err(|_| OnrampError::MalformedAnswer)?;
        let url = HostedPageUrl::new(ok.url)?;
        return Ok(SessionAnswer::Session(Session::new(url, ok.expires_at)));
    }
    let code = serde_json::from_slice::<ErrorBody>(body)
        .ok()
        .map(|e| e.error);
    let refusal = match (status, code.as_deref()) {
        (400, Some("invalid_address")) => Refusal::InvalidAddress,
        (400, Some("invalid_request")) => Refusal::InvalidRequest,
        (401, Some("invalid_signature")) => Refusal::InvalidSignature,
        (503, Some("unavailable")) => Refusal::Unavailable,
        // The inner `403 policy denied`: the gateway does not serve the alias.
        (403, _) => Refusal::Unavailable,
        (429, _) => Refusal::RateLimited,
        (502, Some("upstream")) => Refusal::Upstream,
        _ => Refusal::Unexpected,
    };
    Ok(SessionAnswer::Refused(refusal))
}

#[derive(Deserialize)]
struct CountryOffer {
    buy: bool,
}

#[derive(Deserialize)]
struct AvailabilityBody {
    enabled: bool,
    countries: std::collections::BTreeMap<String, CountryOffer>,
}

/// The countries (ISO 3166-1 alpha-2, upper case) where buying is offered, from the gateway's
/// answer to `GET /v1/availability`: empty when the feature is switched off. Any answer but a
/// 200 of the documented shape is an error; a country code that is not two upper-case letters is
/// skipped, and at most [`MAX_COUNTRIES`] are taken.
pub(crate) fn read_availability(status: u16, body: &[u8]) -> Result<Vec<String>, OnrampError> {
    if status != 200 {
        return Err(OnrampError::MalformedAnswer);
    }
    let doc: AvailabilityBody =
        serde_json::from_slice(body).map_err(|_| OnrampError::MalformedAnswer)?;
    if !doc.enabled {
        return Ok(vec![]);
    }
    Ok(doc
        .countries
        .into_iter()
        .filter(|(code, offer)| {
            offer.buy && code.len() == 2 && code.bytes().all(|b| b.is_ascii_uppercase())
        })
        .map(|(code, _)| code)
        .take(MAX_COUNTRIES)
        .collect())
}

#[cfg(test)]
mod tests {
    use onramp_secp256k1::ecdsa::RecoveryId;
    use rand::SeedableRng;

    use super::*;

    const VECTOR_KEY: &str = "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20";
    const VECTOR_PUBKEY: &str =
        "0284bf7562262bbd6940085748f3be6afa52ae317155181ece31b66351ccffa4b0";
    const VECTOR_ADDRESS: &str = "t1RwUkDxFKCydymAzBtTwHtVyH9Tvf6CiiL";
    const VECTOR_TIMESTAMP: u64 = 1_700_000_000;
    const VECTOR_MESSAGE: &str = "7a6f646c2d6f6e72616d702d73657373696f6e2d76310a74315277556b4478464b437964796d417a42745477487456794839547666364369694c0a31373030303030303030";
    const VECTOR_HASH: &str = "3e0f90d09a41b6cc3a720cf740dbfc68abe90013111494f05aa170cd4143c7fa";
    const VECTOR_SIGNATURE: &str =
        "IJdQ6f64QRlbvvFp2dTb33IU8GeRNmRVE1/re+l6yGVkeTv0Lvbid7DGQ3JxOVXZZ4GpXl24i75ZzDQe1Z5jZAs=";
    const VECTOR_BODY: &str = r#"{"flow":"buy","address":"t1RwUkDxFKCydymAzBtTwHtVyH9Tvf6CiiL","ref":"ABCDEFGHIJKLMNOPQRSTUVWXYZ","timestamp":"1700000000","signature":"IJdQ6f64QRlbvvFp2dTb33IU8GeRNmRVE1/re+l6yGVkeTv0Lvbid7DGQ3JxOVXZZ4GpXl24i75ZzDQe1Z5jZAs="}"#;

    fn vector_key() -> SecretKey {
        SecretKey::from_secret_bytes(hex::decode(VECTOR_KEY).unwrap().try_into().unwrap()).unwrap()
    }

    #[test]
    fn the_published_vector() {
        let key = vector_key();
        let public = PublicKey::from_secret_key(&key);
        assert_eq!(hex::encode(public.serialize()), VECTOR_PUBKEY);
        assert_eq!(
            TransparentAddress::from_pubkey(&public)
                .encode(&zcash_protocol::consensus::MainNetwork),
            VECTOR_ADDRESS
        );
        let message = session_message(VECTOR_ADDRESS, VECTOR_TIMESTAMP);
        assert_eq!(hex::encode(message.as_bytes()), VECTOR_MESSAGE);
        assert_eq!(
            hex::encode(signed_message_hash(message.as_bytes())),
            VECTOR_HASH
        );
        assert_eq!(
            sign_session(&key, VECTOR_ADDRESS, VECTOR_TIMESTAMP),
            VECTOR_SIGNATURE
        );
        assert_eq!(
            buy_session_body(
                &key,
                VECTOR_ADDRESS,
                "ABCDEFGHIJKLMNOPQRSTUVWXYZ",
                None,
                VECTOR_TIMESTAMP
            )
            .unwrap(),
            VECTOR_BODY
        );
    }

    #[test]
    fn the_signature_recovers_to_the_address_with_a_low_s() {
        let key = vector_key();
        for timestamp in [0, 1, VECTOR_TIMESTAMP, 9_999_999_999] {
            let bytes = BASE64
                .decode(sign_session(&key, VECTOR_ADDRESS, timestamp))
                .unwrap();
            assert_eq!(bytes.len(), 65);
            assert!((31..=34).contains(&bytes[0]));
            let recovery_id = RecoveryId::try_from(i32::from(bytes[0] - 31)).unwrap();
            let signature = RecoverableSignature::from_compact(&bytes[1..], recovery_id).unwrap();
            let hash = signed_message_hash(session_message(VECTOR_ADDRESS, timestamp).as_bytes());
            let public = signature.recover_ecdsa(Message::from_digest(hash)).unwrap();
            assert_eq!(
                TransparentAddress::from_pubkey(&public)
                    .encode(&zcash_protocol::consensus::MainNetwork),
                VECTOR_ADDRESS
            );
            let mut normalized = signature.to_standard();
            let before = normalized.serialize_compact();
            normalized.normalize_s();
            assert_eq!(before, normalized.serialize_compact());
        }
    }

    #[test]
    fn a_preset_is_taken_only_in_the_gateway_bounds() {
        let key = vector_key();
        let body = |fiat, amount| {
            buy_session_body(
                &key,
                VECTOR_ADDRESS,
                "ABCDEFGHIJKLMNOPQRSTUVWXYZ",
                Some(Preset::new(fiat, amount)?),
                VECTOR_TIMESTAMP,
            )
        };
        let ok = body("USD", "50").unwrap();
        assert!(ok.contains(r#""fiat":"USD","amount":"50","timestamp""#));
        for amount in ["1", "10000", "10000.00", "49.9", "49.99", "1.00"] {
            assert!(body("EUR", amount).is_ok(), "{amount}");
        }
        for amount in [
            "0", "0.99", "10000.01", "050", "", ".5", "5.", "5.555", "1e3", "-5", "+5", " 5",
            "100000",
        ] {
            assert_eq!(
                body("USD", amount),
                Err(OnrampError::InvalidPreset),
                "{amount}"
            );
        }
        assert_eq!(body("usd", "50"), Err(OnrampError::InvalidPreset));
        assert_eq!(body("JPY", "50"), Err(OnrampError::InvalidPreset));
    }

    #[test]
    fn a_preset_is_built_only_from_a_taken_currency_and_amount() {
        let preset = Preset::new("CAD", "49.9").unwrap();
        assert_eq!(preset.fiat(), Fiat::Cad);
        assert_eq!(preset.fiat().code(), "CAD");
        assert_eq!(preset.amount(), "49.9");
        for fiat in [Fiat::Usd, Fiat::Cad, Fiat::Gbp, Fiat::Eur] {
            assert_eq!(Fiat::from_code(fiat.code()), Some(fiat));
        }
        for (fiat, amount) in [
            ("", "50"),
            ("usd", "50"),
            ("JPY", "50"),
            ("USD ", "50"),
            ("USD", "0"),
            ("USD", "10000.01"),
            ("USD", "5.555"),
            ("USD", "050"),
            ("USD", ""),
        ] {
            assert_eq!(
                Preset::new(fiat, amount),
                Err(OnrampError::InvalidPreset),
                "{fiat} {amount}"
            );
        }
    }

    #[test]
    fn a_hosted_page_url_is_built_only_from_a_coinbase_page() {
        let url = "https://pay.coinbase.com/buy/select-asset?sessionToken=x";
        assert_eq!(HostedPageUrl::new(url.into()).unwrap().into_string(), url);
        let longest = format!(
            "{HOSTED_PAGE_PREFIX}{}",
            "a".repeat(MAX_URL_LEN - HOSTED_PAGE_PREFIX.len())
        );
        assert!(HostedPageUrl::new(longest).is_ok());
        for url in [
            String::new(),
            "https://pay.coinbase.com".into(),
            "http://pay.coinbase.com/buy".into(),
            "https://pay.coinbase.com.evil.example/buy".into(),
            "https://pay.coinbase.com/buy\\x".into(),
            "https://pay.coinbase.com/buy\tx".into(),
            "https://pay.coinbase.com/b\u{e9}".into(),
            format!("{HOSTED_PAGE_PREFIX}{}", "a".repeat(MAX_URL_LEN)),
        ] {
            assert_eq!(
                HostedPageUrl::new(url.clone()),
                Err(OnrampError::MalformedAnswer),
                "{url}"
            );
        }
    }

    #[test]
    fn a_partner_ref_is_26_base32_characters() {
        let mut rng = rand::rngs::StdRng::seed_from_u64(7);
        let a = new_partner_ref(&mut rng);
        let b = new_partner_ref(&mut rng);
        assert_eq!(a.len(), 26);
        assert!(a.bytes().all(|c| BASE32.contains(&c)));
        assert_ne!(a, b);
        assert_eq!(base32(&[0xff; 5]), "77777777");
        assert_eq!(base32(b"f"), "MY");
        assert_eq!(base32(b"foobar"), "MZXW6YTBOI");
    }

    #[test]
    fn a_session_answer_leads_to_the_hosted_page_only() {
        let ok = br#"{"url":"https://pay.coinbase.com/buy/select-asset?sessionToken=x","expires_at":1700000300}"#;
        assert_eq!(
            read_session_answer(200, ok).unwrap(),
            SessionAnswer::Session(Session::new(
                HostedPageUrl::new(
                    "https://pay.coinbase.com/buy/select-asset?sessionToken=x".into()
                )
                .unwrap(),
                1_700_000_300,
            ))
        );
        for url in [
            "http://pay.coinbase.com/buy",
            "https://pay.coinbase.com.evil.example/buy",
            "https://pay.coinbase.com@evil.example/buy",
            "https://evil.example/https://pay.coinbase.com/",
            "https://pay.coinbase.com",
            "https://pay.coinbase.com/buy\\x",
            "https://pay.coinbase.com/buy x",
            "javascript:alert(1)",
        ] {
            let body = format!(
                r#"{{"url":{},"expires_at":1}}"#,
                serde_json::to_string(url).unwrap()
            );
            assert_eq!(
                read_session_answer(200, body.as_bytes()),
                Err(OnrampError::MalformedAnswer),
                "{url}"
            );
        }
        let long = format!("{HOSTED_PAGE_PREFIX}{}", "a".repeat(MAX_URL_LEN));
        assert_eq!(HostedPageUrl::new(long), Err(OnrampError::MalformedAnswer));
        assert_eq!(
            read_session_answer(200, b"not json"),
            Err(OnrampError::MalformedAnswer)
        );
        assert_eq!(
            read_session_answer(200, br#"{"url":"https://pay.coinbase.com/x"}"#),
            Err(OnrampError::MalformedAnswer)
        );
    }

    #[test]
    fn the_refusals_are_read_from_status_and_code() {
        let refusal = |status, body: &str| match read_session_answer(status, body.as_bytes()) {
            Ok(SessionAnswer::Refused(r)) => r,
            other => panic!("{other:?}"),
        };
        assert_eq!(
            refusal(400, r#"{"error":"invalid_address"}"#),
            Refusal::InvalidAddress
        );
        assert_eq!(
            refusal(400, r#"{"error":"invalid_request"}"#),
            Refusal::InvalidRequest
        );
        assert_eq!(
            refusal(401, r#"{"error":"invalid_signature"}"#),
            Refusal::InvalidSignature
        );
        assert_eq!(
            refusal(503, r#"{"error":"unavailable"}"#),
            Refusal::Unavailable
        );
        assert_eq!(refusal(403, "policy denied"), Refusal::Unavailable);
        assert_eq!(
            refusal(429, r#"{"error":"rate_limited"}"#),
            Refusal::RateLimited
        );
        assert_eq!(refusal(502, r#"{"error":"upstream"}"#), Refusal::Upstream);
        assert_eq!(refusal(401, r#"{"error":"other"}"#), Refusal::Unexpected);
        assert_eq!(refusal(500, ""), Refusal::Unexpected);
        assert_eq!(refusal(201, "{}"), Refusal::Unexpected);
    }

    #[test]
    fn the_availability_lists_the_buy_countries() {
        let doc = br#"{"enabled":true,"countries":{"US":{"buy":true,"sell":true},"DE":{"buy":false,"sell":true},"GB":{"buy":true,"sell":false},"us":{"buy":true,"sell":true},"USA":{"buy":true,"sell":true}}}"#;
        assert_eq!(read_availability(200, doc).unwrap(), vec!["GB", "US"]);
        assert!(
            read_availability(200, br#"{"enabled":false,"countries":{}}"#)
                .unwrap()
                .is_empty()
        );
        assert!(
            read_availability(
                200,
                br#"{"enabled":false,"countries":{"US":{"buy":true,"sell":true}}}"#
            )
            .unwrap()
            .is_empty()
        );
        assert_eq!(
            read_availability(503, br#"{"error":"unavailable"}"#),
            Err(OnrampError::MalformedAnswer)
        );
        assert_eq!(
            read_availability(200, br#"{"countries":{}}"#),
            Err(OnrampError::MalformedAnswer)
        );
    }

    #[test]
    fn a_buy_request_signs_for_a_fresh_address_of_the_account() {
        use zcash_client_backend::data_api::{Account as _, testing::TestBuilder};
        use zcash_client_sqlite::testing::{BlockCache, db::TestDbFactory};
        use zcash_primitives::block::BlockHash;

        #[derive(Deserialize)]
        struct Body {
            flow: String,
            address: String,
            #[serde(rename = "ref")]
            partner_ref: String,
            timestamp: String,
            signature: String,
        }

        let mut st = TestBuilder::new()
            .with_data_store_factory(TestDbFactory::default())
            .with_block_cache(BlockCache::new())
            .with_account_from_sapling_activation(BlockHash([0; 32]))
            .build();
        let account = st.test_account().unwrap().clone();
        let account_id = account.account().id();
        // Taking a new address needs the chain tip.
        let (tip, _) = st.generate_empty_block();
        st.scan_cached_blocks(tip, 1);
        let network = *st.network();
        let mut rng = rand::rngs::StdRng::seed_from_u64(1);
        let mut request = |st: &mut zcash_client_backend::data_api::testing::TestState<_, _, _>| {
            let body = buy_request(
                st.wallet_mut(),
                &network,
                account_id,
                account.usk(),
                None,
                None,
                VECTOR_TIMESTAMP,
                &mut rng,
            )
            .unwrap();
            serde_json::from_str::<Body>(&body).unwrap()
        };
        let first = request(&mut st);
        let second = request(&mut st);
        assert_ne!(first.address, second.address);
        assert_ne!(first.partner_ref, second.partner_ref);
        let receivers = st
            .wallet()
            .get_transparent_receivers(account_id, false, false)
            .unwrap();
        for body in [&first, &second] {
            assert_eq!(body.flow, "buy");
            assert_eq!(body.timestamp, "1700000000");
            let address = TransparentAddress::decode(&network, &body.address).unwrap();
            assert!(receivers.contains_key(&TransparentReceiver::Legacy(address)));
            let bytes = BASE64.decode(&body.signature).unwrap();
            let recovery_id = RecoveryId::try_from(i32::from(bytes[0] - 31)).unwrap();
            let signature = RecoverableSignature::from_compact(&bytes[1..], recovery_id).unwrap();
            let hash =
                signed_message_hash(session_message(&body.address, VECTOR_TIMESTAMP).as_bytes());
            let public = signature.recover_ecdsa(Message::from_digest(hash)).unwrap();
            assert_eq!(TransparentAddress::from_pubkey(&public), address);
        }

        // Another seed's key does not sign for this account's address and takes no address.
        let other =
            UnifiedSpendingKey::from_seed(&network, &[7u8; 32], zip32::AccountId::ZERO).unwrap();
        let address = TransparentAddress::decode(&network, &second.address).unwrap();
        assert_eq!(
            address_key(st.wallet(), account_id, &other, &address).err(),
            Some(OnrampError::KeyMismatch)
        );
        let taken = st
            .wallet()
            .get_transparent_receivers(account_id, false, false)
            .unwrap()
            .len();
        assert_eq!(
            buy_request(
                st.wallet_mut(),
                &network,
                account_id,
                &other,
                None,
                None,
                VECTOR_TIMESTAMP,
                &mut rng,
            ),
            Err(OnrampError::KeyMismatch)
        );
        assert_eq!(
            st.wallet()
                .get_transparent_receivers(account_id, false, false)
                .unwrap()
                .len(),
            taken
        );
    }

    #[test]
    fn an_unfunded_previous_address_is_used_again() {
        use zcash_client_backend::data_api::{Account as _, testing::TestBuilder};
        use zcash_client_sqlite::testing::{BlockCache, db::TestDbFactory};
        use zcash_primitives::block::BlockHash;

        #[derive(Deserialize)]
        struct Body {
            address: String,
            #[serde(rename = "ref")]
            partner_ref: String,
        }

        let mut st = TestBuilder::new()
            .with_data_store_factory(TestDbFactory::default())
            .with_block_cache(BlockCache::new())
            .with_account_from_sapling_activation(BlockHash([0; 32]))
            .build();
        let account = st.test_account().unwrap().clone();
        let account_id = account.account().id();
        let (tip, _) = st.generate_empty_block();
        st.scan_cached_blocks(tip, 1);
        let network = *st.network();
        let mut rng = rand::rngs::StdRng::seed_from_u64(3);
        let mut request = |st: &mut zcash_client_backend::data_api::testing::TestState<_, _, _>,
                           previous: Option<&str>| {
            buy_request(
                st.wallet_mut(),
                &network,
                account_id,
                account.usk(),
                None,
                previous,
                VECTOR_TIMESTAMP,
                &mut rng,
            )
            .unwrap()
        };
        let first = request(&mut st, None);
        let taken = st
            .wallet()
            .get_transparent_receivers(account_id, false, false)
            .unwrap()
            .len();
        let again = request(&mut st, Some(&first));
        let (a, b): (Body, Body) = (
            serde_json::from_str(&first).unwrap(),
            serde_json::from_str(&again).unwrap(),
        );
        assert_eq!(a.address, b.address);
        assert_ne!(a.partner_ref, b.partner_ref);
        assert_eq!(
            st.wallet()
                .get_transparent_receivers(account_id, false, false)
                .unwrap()
                .len(),
            taken
        );

        // A previous body that is not this account's unfunded address takes a new one.
        for previous in [VECTOR_BODY, "not json", r#"{"address":"t1"}"#] {
            let next: Body = serde_json::from_str(&request(&mut st, Some(previous))).unwrap();
            assert_ne!(next.address, VECTOR_ADDRESS);
            assert_ne!(next.address, a.address);
        }
    }

    #[test]
    fn no_error_message_carries_input() {
        for e in [
            OnrampError::InvalidPreset,
            OnrampError::NoAddress,
            OnrampError::KeyMismatch,
            OnrampError::Database,
            OnrampError::MalformedAnswer,
            OnrampError::ClockBeforeUnixEpoch,
        ] {
            let text = e.to_string();
            assert!(!text.contains("t1"), "{text}");
        }
    }
}
