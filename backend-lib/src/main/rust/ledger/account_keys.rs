//! What a Ledger device derives for an account, recomputed on the phone from the account's unified
//! full viewing key, so that the wallet can check the device's answers against its own keys.
//!
//! - [`check_ufvk_device_identity`] binds a UFVK exported for ZIP 32 account 0 to the identity the
//!   device answered before the export. The identity hashes the public key at
//!   `m/44'/coin'/0'/0/0`, which is the external address key at index 0 under the UFVK's P2PKH
//!   item. A UFVK of any other account carries no key on that path, so nothing here can bind it.
//! - [`displayed_unified_address`] builds the address `GET_SHIELD_ADDR` shows on the device, for
//!   the user to compare with the device's screen and for the wallet to compare with the reply.
//! - [`displayed_transparent_address`] derives the transparent address the device shows next to
//!   it for transparent address index 0, for the user to compare with the device's screen. It
//!   accepts only a UFVK shaped as the Zcash app exports it: an Orchard item and a P2PKH item.

use orchard::keys::Scope;
use pczt_ledger::pairing::{DEVICE_UNIFIED_REVISION, DeviceIdentity};
use zcash_address::unified::{self, Container as _, Encoding};
use zcash_client_backend::keys::UnifiedFullViewingKey;
use zcash_keys::{
    encoding::AddressCodec as _,
    keys::transparent::{IncomingViewingKey as _, NonHardenedChildIndex, TransparentKeyScope},
};
use zcash_protocol::consensus::Parameters;

use super::error::LedgerError;

/// Checks that `ufvk`, exported by the device for ZIP 32 account 0, belongs to the device whose
/// identity is `device_identity`.
///
/// The check derives the compressed public key at external index 0 from the UFVK's P2PKH item,
/// hashes it as [`DeviceIdentity::from_compressed_pubkey`] does, and compares the result with
/// `device_identity`. Call it only for account 0: the identity path is in account 0, so the UFVK
/// of another account never matches.
///
/// # Errors
///
/// - `DeviceMismatch` when the UFVK derives another identity.
/// - `MalformedReply` when the UFVK does not decode for `network`, or has no P2PKH item. The
///   Zcash app always exports a P2PKH item next to the Orchard one, so a UFVK without it did not
///   come from the app.
/// - `InvalidInput` when `device_identity` is not a device identity.
pub(crate) fn check_ufvk_device_identity<P: Parameters>(
    network: &P,
    ufvk: &str,
    device_identity: &str,
) -> Result<(), LedgerError> {
    let expected =
        DeviceIdentity::parse(device_identity).map_err(|e| LedgerError::from_identity(&e))?;
    let ufvk = UnifiedFullViewingKey::decode(network, ufvk).map_err(|_| {
        LedgerError::malformed_reply("the device's reply is not a valid viewing key")
    })?;
    let account_key = ufvk.p2pkh().ok_or_else(|| {
        LedgerError::malformed_reply(
            "the exported viewing key has no transparent component, which the Zcash app always \
             exports",
        )
    })?;
    let pubkey = account_key
        .derive_address_pubkey(TransparentKeyScope::EXTERNAL, NonHardenedChildIndex::ZERO)
        .map_err(|_| {
            LedgerError::malformed_reply(
                "the exported viewing key does not derive a transparent address key",
            )
        })?;
    if DeviceIdentity::from_compressed_pubkey(&pubkey.serialize()) == expected {
        Ok(())
    } else {
        Err(LedgerError::device_mismatch(
            "the exported viewing key does not belong to the device that answered the identity \
             probe; the key was discarded",
        ))
    }
}

/// The unified address the device shows for the account whose viewing key is `ufvk`: the
/// account's Orchard receiver at diversifier index 0 of the external scope, alone in a unified
/// address of the revision the Zcash app encodes.
///
/// This is the encoding `handler_get_shielded_addr` produces, so the string is equal to the one
/// the device shows and replies with.
///
/// # Errors
///
/// `InvalidInput` when `ufvk` does not decode for `network`, or has no Orchard item.
pub(crate) fn displayed_unified_address<P: Parameters>(
    network: &P,
    ufvk: &str,
) -> Result<String, LedgerError> {
    let ufvk = UnifiedFullViewingKey::decode(network, ufvk).map_err(|_| {
        LedgerError::invalid_input("the value is not a unified full viewing key for this network")
    })?;
    let orchard = ufvk
        .orchard()
        .ok_or_else(|| LedgerError::invalid_input("the viewing key has no Orchard component"))?;
    let receiver = orchard
        .address_at(0u32, Scope::External)
        .to_raw_address_bytes();
    let address = unified::Address::try_from_items(
        DEVICE_UNIFIED_REVISION,
        vec![unified::Uitem::Data(unified::Receiver::Orchard(receiver))],
    )
    .map_err(|_| LedgerError::internal("the device's address could not be built"))?;
    Ok(address.encode(&network.network_type()))
}

/// The transparent address the device shows next to [`displayed_unified_address`] when it is asked
/// for transparent address index 0: the account's external P2PKH address at child index 0, the
/// address at `m/44'/coin'/account'/0/0`.
///
/// The device's reply carries only the unified address, so nothing but the user comparing this
/// address with the device's screen ties the UFVK's P2PKH item to the device. For account 0 the
/// pairing's identity check binds it too; for any other account nothing else does.
///
/// The Zcash app always exports exactly an Orchard item and a P2PKH item, so any other shape did
/// not come from the app as it is: an item added, swapped in or left out on the way. Such a UFVK
/// is refused rather than shown with part of it, because the device's reply checks only the
/// Orchard item.
///
/// # Errors
///
/// `InvalidInput` when `ufvk` does not decode for `network`, its data items are not exactly one
/// Orchard item and one P2PKH item (a Sapling, P2SH or unknown item, or a missing one, is
/// refused), or its P2PKH item does not derive the address.
pub(crate) fn displayed_transparent_address<P: Parameters>(
    network: &P,
    ufvk: &str,
) -> Result<String, LedgerError> {
    let not_a_key = || {
        LedgerError::invalid_input("the value is not a unified full viewing key for this network")
    };
    let decoded = UnifiedFullViewingKey::decode(network, ufvk).map_err(|_| not_a_key())?;
    let (_, _, container) = unified::Ufvk::decode(ufvk).map_err(|_| not_a_key())?;
    let items = container.items();
    let is_app_shape = items.len() == 2
        && items
            .iter()
            .any(|item| matches!(item, unified::Fvk::Orchard(_)))
        && items
            .iter()
            .any(|item| matches!(item, unified::Fvk::P2pkh(_)));
    let account_key = decoded.p2pkh().filter(|_| is_app_shape).ok_or_else(|| {
        LedgerError::invalid_input(
            "the viewing key is not an Orchard item and a P2PKH item, as the Zcash app exports it",
        )
    })?;
    let address = account_key
        .derive_external_ivk()
        .and_then(|ivk| ivk.derive_address(NonHardenedChildIndex::ZERO))
        .map_err(|_| {
            LedgerError::invalid_input("the viewing key does not derive a transparent address")
        })?;
    Ok(address.encode(network))
}
