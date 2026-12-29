//! The engine's broadcast guard over JNI (engine `HOSTING.md`, `slipstream_core::BroadcastGuard`).
//!
//! With Tor on, the engine fetches the details of the wallet's own transactions by txid after it has
//! reported a pass complete. A transaction broadcast next to those fetches can be linked to the
//! wallet's history by their timing, so the host holds a guard while it broadcasts: no such fetch
//! runs from the moment the guard is ready until it is released.
//!
//! ## The three calls
//! - `broadcastGuardWaiter(handle)` counts the guard and returns at once. It is the only one that
//!   reads the handle, so it is the only one bound to the single Slipstream dispatcher thread.
//! - `broadcastGuardWait(waiter)` blocks until the fetches in progress have stopped (one slice of at
//!   most 256 transactions, or the session's stop). It MUST NOT run on the Slipstream dispatcher:
//!   a stop, a snapshot or a free would queue behind it.
//! - `broadcastGuardRelease(guard)` drops the guard.
//!
//! ## Ownership
//! Each returned `jlong` is a box the host owns and hands back exactly once: the waiter to
//! `broadcastGuardWait`, the guard to `broadcastGuardRelease`. Neither borrows the handle, so both
//! stay valid after `free`. The sign of the `jlong` means nothing (Android tags heap pointers in the
//! top byte); only zero is not a pointer.

use jni::JNIEnv;
use jni::objects::JClass;
use jni::sys::jlong;

use slipstream_core::{BroadcastGuard, BroadcastGuardWaiter};

use super::{catch_unwind, handle_from_jlong, unwrap_exc_or};

/// The `jlong` that points at nothing: what an export returns next to a thrown exception.
const NULL_POINTER: jlong = 0;

/// Why a `jlong` from the host could not be taken back as a guard object.
#[derive(Clone, Copy, Debug, PartialEq, Eq, thiserror::Error)]
#[non_exhaustive]
enum GuardPointerError {
    /// `broadcastGuardWait` was called with a null waiter.
    #[error("broadcast guard waiter is null")]
    NullWaiter,
    /// `broadcastGuardRelease` was called with a null guard.
    #[error("broadcast guard is null")]
    NullGuard,
}

/// Moves `value` to the heap and gives its ownership to the host.
fn into_jlong<T>(value: T) -> jlong {
    // Lossless: a pointer has at most 64 bits on every ABI, and `take_boxed` reverses the cast.
    Box::into_raw(Box::new(value)).expose_provenance() as jlong
}

/// Takes back what [`into_jlong`] gave away, or `None` for a null pointer.
///
/// # Safety
/// `pointer` must be [`NULL_POINTER`] or a value [`into_jlong`] returned for the same `T` that has
/// not been taken back yet.
unsafe fn take_boxed<T>(pointer: jlong) -> Option<Box<T>> {
    if pointer == NULL_POINTER {
        return None;
    }
    // Lossless: `pointer` holds the bits of an address of this process (see `into_jlong`).
    let raw = std::ptr::with_exposed_provenance_mut::<T>(pointer as usize);
    // SAFETY: by this function's contract `raw` came from `Box::into_raw` and is owned here.
    Some(unsafe { Box::from_raw(raw) })
}

/// Consumes the waiter `broadcastGuardWaiter` returned.
///
/// # Safety
/// As [`take_boxed`], for a waiter.
unsafe fn take_waiter(pointer: jlong) -> Result<BroadcastGuardWaiter, GuardPointerError> {
    // SAFETY: the caller upholds the same contract.
    unsafe { take_boxed::<BroadcastGuardWaiter>(pointer) }
        .map(|waiter| *waiter)
        .ok_or(GuardPointerError::NullWaiter)
}

/// Consumes the guard `broadcastGuardWait` returned.
///
/// # Safety
/// As [`take_boxed`], for a guard.
unsafe fn take_guard(pointer: jlong) -> Result<BroadcastGuard, GuardPointerError> {
    // SAFETY: the caller upholds the same contract.
    unsafe { take_boxed::<BroadcastGuard>(pointer) }
        .map(|guard| *guard)
        .ok_or(GuardPointerError::NullGuard)
}

/// `broadcastGuardWaiter`: counts a guard for the handle's sessions and returns at once with its
/// waiter, which the host passes to `broadcastGuardWait` exactly once. Slipstream dispatcher only,
/// like every call that takes the handle.
#[unsafe(no_mangle)]
pub extern "C" fn Java_com_zodl_slipstream_SlipstreamNative_broadcastGuardWaiter<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    handle: jlong,
) -> jlong {
    let res = catch_unwind(&mut env, |_env| {
        // SAFETY: the host passes a handle `open` returned and `free` has not taken, on the one
        // Slipstream dispatcher thread.
        let h = unsafe { handle_from_jlong(handle) }?;
        Ok(into_jlong(h.inner.broadcast_guard_waiter()))
    });
    unwrap_exc_or(&mut env, res, NULL_POINTER)
}

/// `broadcastGuardWait`: consumes the waiter, blocks the calling thread until the guard is ready and
/// returns it for `broadcastGuardRelease`. Any background thread except the Slipstream dispatcher's.
#[unsafe(no_mangle)]
pub extern "C" fn Java_com_zodl_slipstream_SlipstreamNative_broadcastGuardWait<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    waiter: jlong,
) -> jlong {
    let res = catch_unwind(&mut env, |_env| {
        // SAFETY: the host passes each waiter here exactly once.
        let waiter = unsafe { take_waiter(waiter) }?;
        Ok(into_jlong(waiter.wait()))
    });
    unwrap_exc_or(&mut env, res, NULL_POINTER)
}

/// `broadcastGuardRelease`: consumes and drops the guard; the engine resumes its fetches a few
/// seconds later. Does not block; any thread.
#[unsafe(no_mangle)]
pub extern "C" fn Java_com_zodl_slipstream_SlipstreamNative_broadcastGuardRelease<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    guard: jlong,
) {
    let res = catch_unwind(&mut env, |_env| {
        // SAFETY: the host passes each guard here exactly once.
        drop(unsafe { take_guard(guard) }?);
        Ok(())
    });
    unwrap_exc_or(&mut env, res, ())
}

// Hermetic host tests (no JVM): the ownership round trip behind the three exports.
#[cfg(test)]
mod tests {
    use slipstream_core::ffi_handle::SyncState;

    use super::super::tests::handle_in;
    use super::*;

    #[test]
    fn a_guard_makes_the_round_trip_through_the_host() {
        let handle = handle_in(SyncState::Done);

        let waiter = into_jlong(handle.inner.broadcast_guard_waiter());
        assert_ne!(waiter, NULL_POINTER);
        let guard = into_jlong(unsafe { take_waiter(waiter) }.expect("a waiter").wait());
        assert_ne!(guard, NULL_POINTER);
        drop(unsafe { take_guard(guard) }.expect("a guard"));
    }

    /// The host may still be waiting for, or holding, a guard when it frees the handle.
    #[test]
    fn a_waiter_and_its_guard_outlive_the_handle() {
        let handle = handle_in(SyncState::Done);
        let waiter = into_jlong(handle.inner.broadcast_guard_waiter());
        drop(handle);

        let guard = into_jlong(unsafe { take_waiter(waiter) }.expect("a waiter").wait());
        drop(unsafe { take_guard(guard) }.expect("a guard"));
    }

    #[test]
    fn a_null_pointer_is_refused() {
        assert_eq!(
            unsafe { take_waiter(NULL_POINTER) }.map(drop),
            Err(GuardPointerError::NullWaiter)
        );
        assert_eq!(
            unsafe { take_guard(NULL_POINTER) }.map(drop),
            Err(GuardPointerError::NullGuard)
        );
    }
}
