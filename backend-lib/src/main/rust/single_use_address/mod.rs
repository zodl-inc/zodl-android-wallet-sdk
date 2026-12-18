//! Reserving a single-use (ephemeral) transparent address, and telling a reached gap limit apart
//! from every other reason that can fail.

use std::fmt;

use tracing::debug;
use transparent::address::TransparentAddress;
use zcash_client_backend::data_api::{TransactionExpiry, WalletWrite};
use zcash_client_backend::wallet::{Exposure, GapMetadata};
use zcash_client_sqlite::{AccountUuid, WalletDb, error::SqliteClientError, util::Clock};
use zcash_protocol::consensus;

#[cfg(test)]
mod tests;

/// The account has reached its gap limit of single-use addresses: earlier ones must be paid and
/// their payments confirmed before another can be issued.
///
/// The JNI layer throws it as the typed `SingleUseAddressGapLimitReachedException`. Its message
/// carries neither an address nor an index.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct GapLimitReached;

impl fmt::Display for GapLimitReached {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(
            f,
            "the account reached its gap limit of single-use addresses; earlier ones must be paid \
             and confirmed first"
        )
    }
}

impl std::error::Error for GapLimitReached {}

/// Why [`reserve_single_use_address`] could not reserve an address.
#[derive(Debug)]
#[non_exhaustive]
pub(crate) enum ReserveError {
    /// The account has reached its gap limit of single-use addresses.
    GapLimitReached(GapLimitReached),
    /// The wallet reported success but reserved no address.
    NothingReserved,
    /// A fresh reservation reported an address that is not in the gap.
    NotInGap,
    /// The wallet failed while reserving the address.
    Wallet(SqliteClientError),
}

impl fmt::Display for ReserveError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::GapLimitReached(e) => write!(f, "{e}"),
            Self::NothingReserved => f.write_str("Unable to reserve a new one-time-use address"),
            Self::NotInGap => f.write_str(
                "A fresh reservation reported a one-time-use address that is not in the gap",
            ),
            Self::Wallet(e) => write!(f, "Error while generating one-time-use address: {e}"),
        }
    }
}

impl std::error::Error for ReserveError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::GapLimitReached(e) => Some(e),
            Self::Wallet(e) => Some(e),
            Self::NothingReserved | Self::NotInGap => None,
        }
    }
}

/// Reserves the next single-use address of `account`, returning it with its position in the gap
/// and the gap limit.
///
/// The deposit comes from outside the wallet, so no expiry is known and the reservation is never
/// released: an unpaid single-use address keeps counting toward the gap limit, and a paid one
/// frees the window only after its payment has 100 confirmations. A wallet that has reached its
/// gap limit fails with [`ReserveError::GapLimitReached`]; every other failure is one of the
/// other [`ReserveError`] variants.
pub(crate) fn reserve_single_use_address<P, CL, R>(
    db: &mut WalletDb<rusqlite::Connection, P, CL, R>,
    account: AccountUuid,
) -> Result<(TransparentAddress, u32, u32), ReserveError>
where
    P: consensus::Parameters,
    CL: Clock,
    R: rand::Rng,
{
    match db.reserve_next_n_ephemeral_addresses(account, 1, TransactionExpiry::NEVER) {
        Ok(addrs) => {
            let Some((addr, meta)) = addrs.first() else {
                return Err(ReserveError::NothingReserved);
            };
            match meta.exposure() {
                Exposure::Exposed {
                    gap_metadata:
                        GapMetadata::InGap {
                            gap_position,
                            gap_limit,
                        },
                    ..
                } => Ok((*addr, gap_position, gap_limit)),
                // Upstream picks the addresses it reserves from inside the issue window, so a
                // fresh reservation cannot report anything else. Reporting it as an address the
                // app may use would hand out one a restore could miss.
                _ => Err(ReserveError::NotInGap),
            }
        }
        Err(SqliteClientError::ReachedGapLimit(scope, index)) => {
            debug!("getSingleUseTaddr: reached the gap limit in scope {scope:?} at index {index}");
            Err(ReserveError::GapLimitReached(GapLimitReached))
        }
        Err(e) => Err(ReserveError::Wallet(e)),
    }
}
