//! Post-quantum OHTTP on the client: the hybrid suite, the pool of prepared sender contexts and
//! the version 2 key-configuration envelope (`zodl-ohttp-client`).
//!
//! - **Suite selection.** A verified key document is read with `SuiteKeyConfig::select_with`:
//!   the hybrid suite MLKEM1024-P384 (`0x0051`, HKDF-SHA384, AES-256-GCM) when the document lists
//!   it, else the classic suite, chosen exactly as before (a document without a hybrid entry is
//!   read by the classic rules, the same key). The key crosses the native boundary as
//!   `SuiteKeyConfig::to_bytes` (33 bytes classic, unchanged; `HYBRID_KEY_BYTES` hybrid). The
//!   network's post-quantum floor is kept with the key ([`register_key_at`]) and checked before
//!   every sealing; each request keeps the suite of its first sealing across its attempts
//!   (`SuitePin`, passed over the boundary as the suite's KEM id, [`SuiteCode`]).
//! - **Sender-context pool.** Nearly all of a hybrid sealing is the KEM, which does not depend on
//!   the request. [`SenderPool`] keeps up to [`POOL_CAPACITY`] contexts per network, prepared
//!   ahead of the requests on low-priority background threads (`prepare_chunked_request_for`),
//!   so that a request seals with AEAD alone. It fills after [`SenderPool::warm`] (app
//!   foreground, sync start) and refills only when a request asks it for one. A context is single use,
//!   dropped when the network's key changes, or with [`SenderPool::clear`] (app background, which
//!   also stops a refill that is running); one older than [`POOL_TTL`] (by the monotonic clock or
//!   by the wall clock, so that time the device spent suspended counts) is never used and is
//!   dropped at the next take, refill, [`SenderPool::stats`] or clear; it is never persisted and
//!   never leaves the process. With no context ready the request is sealed inline with the
//!   checked sealing, never an unchecked one. Classic keys are not pooled (their sealing is as
//!   cheap as an AEAD and stays byte for byte as before). [`SenderPool::stats`] counts hits,
//!   misses and discards; nothing about a request is recorded.
//! - **Version 2 envelope** (off unless the app configures it, [`configure_envelope_v2`]): a
//!   network with version 2 keys fetches `/ohttp-configs/signed/v2` only, accepts an envelope only
//!   through `EnvelopeV2Verifier` (Ed25519 and SLH-DSA-SHA2-256s with the configured pair of its
//!   signing generation, then the anti-rollback state, persisted first) and seals under the
//!   higher of the configured floor (`pq_floor`) and the floor the envelope signs: with `pq1`
//!   only the hybrid suite, never classic. Its anti-rollback state is a
//!   file per network in the app-private directory the app passes (`FileRollbackStorage`: a
//!   compare-and-swap under a file lock, written to a temporary file, synced and renamed). The
//!   version 1 envelope, from the relay or DNS, is refused for such a network.
//! - **Relay weights version 2** (with the version 2 envelope and the network's
//!   `relay_weights_pubkey_pq`): the object a policy version 2 envelope carries is taken after the
//!   envelope is accepted (`OhttpConfig::take_relay_weights_v2_from_envelope_v2_for`); see
//!   `ohttp_config.rs` for the key and the state file.
//!
//! **Process state and effects.** The JNI functions carry no handle, so what a later call needs
//! is kept once per process: the networks' keys, floors and version 2 settings and the pool
//! (the statics of this module), each behind its own lock and reset together when a network's
//! configuration changes. What this code does to the system goes through a capability the
//! entry point hands in or the pool is built with: the clock, the cores and the threads through
//! [`PoolHost`], the state directory and the relay weights state file through
//! `ohttp_state_files::StateFiles`.

use std::collections::VecDeque;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, PoisonError, RwLock};
use std::time::{Duration, Instant, SystemTime};

use zodl_ohttp_client::{
    AntiRollback, ChunkedResponseOpener, CompiledFloors, ENVELOPE_V2_VERIFICATION_WINDOW,
    EnvelopeV2Keys, EnvelopeV2Manifest, EnvelopeV2Verifier, Error, FileRollbackStorage,
    KeySelection, Network, OhttpConfig, PqFloor, PreparedChunkedRequest, RelayWeightsV2Refused,
    RollbackError, Suite, SuiteKeyConfig, SuitePin, encapsulate_chunked_request_checked,
    envelope_v2_manifest_name, prepare_chunked_request_for,
};

/// How many prepared contexts the pool keeps per network.
pub(crate) const POOL_CAPACITY: usize = 16;

/// How long a prepared context is kept: one older than this, by the monotonic clock or by the
/// wall clock (the monotonic clock may not advance while the device is suspended), is dropped
/// unused (a key change drops them at once).
pub(crate) const POOL_TTL: Duration = Duration::from_secs(5 * 60);

/// The most threads one refill prepares contexts on.
const MAX_REFILL_THREADS: usize = 4;

/// A device of at most this many cores is a small one: a refill takes fewer threads on it.
const SMALL_DEVICE_CORES: usize = 4;

/// The most threads one refill prepares contexts on, on a small device.
const SMALL_DEVICE_REFILL_THREADS: usize = 2;

/// The nice value of a refill thread: below the app's threads (0), above the lowest (19).
#[cfg(any(target_os = "android", target_os = "linux"))]
const REFILL_NICE: libc::c_int = 10;

/// The most decimal digits of a 64-bit generation (`u64::MAX` has 20).
const MAX_GENERATION_DIGITS: usize = 20;

/// A suite as it crosses the native boundary: its KEM id, or [`SuiteCode::UNPINNED`] for a
/// request not sealed yet.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct SuiteCode(u16);

impl SuiteCode {
    /// No suite: the request was not sealed yet.
    pub(crate) const UNPINNED: Self = Self(0);

    /// The code of `suite`.
    pub(crate) fn of(suite: Suite) -> Self {
        Self(suite.kem_id())
    }

    /// The code the other side of the boundary passed (checked when it is used, [`Self::pin`]).
    pub(crate) fn from_kem_id(kem_id: u16) -> Self {
        Self(kem_id)
    }

    /// The KEM id (0 for [`Self::UNPINNED`]).
    pub(crate) fn kem_id(self) -> u16 {
        self.0
    }

    /// The pin of a request whose earlier attempts were sealed under this suite
    /// ([`Self::UNPINNED`]: none were). A code that is no suite of this client is refused.
    pub(crate) fn pin(self) -> Result<SuitePin, Error> {
        if self == Self::UNPINNED {
            return Ok(SuitePin::new());
        }
        Suite::PREFERENCE
            .into_iter()
            .find(|suite| suite.kem_id() == self.0)
            .map(|suite| SuitePin::from_suite(Some(suite)))
            .ok_or(Error::Setup {
                what: "pinned suite",
                rule: "must be 0 or the KEM id of a suite this client speaks",
            })
    }
}

fn slot(network: Network) -> usize {
    match network {
        Network::Mainnet => 0,
        Network::Testnet => 1,
    }
}

// --- The verified keys -------------------------------------------------------------------------

/// A network's key as it was last verified, with the floor it was verified under.
#[derive(Clone)]
struct RegisteredKey {
    config: SuiteKeyConfig,
    floor: PqFloor,
}

static KEYS: Mutex<[Option<RegisteredKey>; 2]> = Mutex::new([None, None]);

/// Per network (mainnet, testnet): the highest floor a version 2 envelope accepted in this
/// process signed, whatever the envelope was accepted for (a key fetch, or a lookup of the relay
/// weights object alone, whose key is not registered). A key in use is held to it too, so a
/// floor that a newer envelope raised reaches a key verified before it. Reset with the
/// network's key when its configuration changes.
static SIGNED_FLOORS: Mutex<[PqFloor; 2]> = Mutex::new([PqFloor::None, PqFloor::None]);

/// Raises `network`'s signed floor to `floor` (never lowers it).
fn raise_signed_floor(network: Network, floor: PqFloor) {
    // `slot` is 0 or 1 (one per network), the length of the array.
    let mut floors = SIGNED_FLOORS.lock().unwrap_or_else(PoisonError::into_inner);
    floors[slot(network)] = floors[slot(network)].max(floor);
}

#[cfg(test)]
/// The signed floor of the network in `slot`: 0 or 1, an index of [`KEYS`], which has the same
/// length.
fn signed_floor_at(slot: usize) -> PqFloor {
    SIGNED_FLOORS.lock().unwrap_or_else(PoisonError::into_inner)[slot]
}

/// Moves on each time the post-quantum settings are installed: a key verified under earlier
/// settings is not registered ([`register_key_at`]).
static CONFIG_EPOCH: AtomicU64 = AtomicU64::new(0);

/// The configuration epoch now: read it before the settings a key is verified under.
pub(crate) fn config_epoch() -> u64 {
    CONFIG_EPOCH.load(Ordering::Acquire)
}

/// Whether a verified key was recorded as its network's ([`register_key_at`]).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Registration {
    /// It is the network's key now.
    Registered,
    /// Other settings were installed since the key's fetch began: nothing was recorded.
    Superseded,
}

/// The configuration a verified key document offers under `floor`: `SuiteKeyConfig::select_with`.
pub(crate) fn select_key(
    document: &[u8],
    selection: &KeySelection,
    floor: PqFloor,
) -> Result<SuiteKeyConfig, Error> {
    SuiteKeyConfig::select_with(document, selection, floor)
}

/// Records `config` as `network`'s verified key under `floor`, verified under the settings of
/// `epoch` ([`config_epoch`]): the pool drops the contexts of the network's previous key and,
/// for a hybrid key, prepares new ones in the background. Nothing is registered when other
/// settings were installed since (the key's floor may be that of the earlier ones).
pub(crate) fn register_key_at(
    epoch: u64,
    network: Network,
    config: &SuiteKeyConfig,
    floor: PqFloor,
) -> Registration {
    // The pool's bucket is installed under the keys' lock, so that two registrations for one
    // network leave the key and the bucket of the same one (nothing takes the pool's lock and
    // then the keys').
    let fill = {
        let mut keys = KEYS.lock().unwrap_or_else(PoisonError::into_inner);
        if config_epoch() != epoch {
            return Registration::Superseded;
        }
        keys[slot(network)] = Some(RegisteredKey {
            config: config.clone(),
            floor,
        });
        POOL.install(network, config)
    };
    if fill == PoolBucket::Hybrid && POOL.is_warm() {
        POOL.request_refill();
    }
    Registration::Registered
}

/// Forgets `network`'s key (its configuration changed) and the contexts prepared for it.
fn forget_key(network: Network) {
    {
        // Both under the keys' lock, so that no sealing reads the key of one configuration with
        // the signed floor of another (`floor_for`).
        let mut keys = KEYS.lock().unwrap_or_else(PoisonError::into_inner);
        keys[slot(network)] = None;
        SIGNED_FLOORS.lock().unwrap_or_else(PoisonError::into_inner)[slot(network)] = PqFloor::None;
    }
    POOL.remove(network);
}

/// The floor a sealing to `config` is held to: the floor of the network whose verified key it is.
/// For a key that is not a network's registered one (rotated out while a transport still holds
/// it, say):
/// - of a known `network` without the version 2 envelope: that network's own floor, the higher
///   of its configured floor and the floor its registered key was verified under;
/// - of a known `network` with the version 2 envelope: `pq1` (fail closed);
/// - of no known network: `pq1` as soon as any network requires the version 2 envelope or has
///   a floor (fail closed), else none.
pub(crate) fn floor_for(config: &SuiteKeyConfig, network: Option<Network>) -> PqFloor {
    // The lock on the keys is released before the version 2 settings are read: their writer
    // (`configure_envelope_v2`) takes the keys' lock while it holds theirs.
    let (registered, of_network) = {
        let keys = KEYS.lock().unwrap_or_else(PoisonError::into_inner);
        // The signed floors are read under the keys' lock (always in this order, as
        // `forget_key` resets them), so that a key and its network's signed floor are those of
        // one configuration.
        let signed = SIGNED_FLOORS.lock().unwrap_or_else(PoisonError::into_inner);
        // A registered key is held to the floor it was verified under and to any higher floor
        // an envelope of its network signed since. `i` is 0 or 1, an index of both arrays.
        let held = |i: usize| {
            keys[i]
                .as_ref()
                .filter(|k| k.config == *config)
                .map(|k| k.floor.max(signed[i]))
        };
        // The registration of the network the caller names, when the key is that network's;
        // else the strictest of the networks the key is registered for (one key may be both
        // networks').
        let registered = network
            .and_then(|n| held(slot(n)))
            .or_else(|| (0..keys.len()).filter_map(held).max());
        (
            registered,
            network.and_then(|n| keys[slot(n)].as_ref().map(|k| k.floor)),
        )
    };
    if let Some(floor) = registered {
        return floor;
    }
    match network {
        Some(network) if envelope_v2(network).is_none() => {
            pq_floor(network).max(of_network.unwrap_or(PqFloor::None))
        }
        Some(_) => PqFloor::Pq1,
        None => {
            if envelope_v2_any()
                || FLOORS
                    .read()
                    .unwrap_or_else(PoisonError::into_inner)
                    .iter()
                    .any(|f| *f > PqFloor::None)
            {
                PqFloor::Pq1
            } else {
                PqFloor::None
            }
        }
    }
}

/// Whether the classic suite may seal a request held to `floor` and pinned by `pin`: the same
/// checks as the crate's checked sealing, before the classic path seals as it always did. Pins
/// the classic suite.
pub(crate) fn admit_classic(floor: PqFloor, pin: &mut SuitePin) -> Result<(), Error> {
    let classic = Suite::X25519HkdfSha256Aes128Gcm;
    if !floor.admits(classic) {
        return Err(Error::KeyConfig(format!(
            "the {classic} suite is below the post-quantum floor {floor}"
        )));
    }
    pin.pin(classic)
}

/// Seals the Binary HTTP request `bhttp` (encoded for `config`'s suite) to `config` under
/// `floor` and `pin`, with a prepared context of the pool when one is ready (the pool then refills
/// in the background), else inline with the checked sealing.
pub(crate) fn seal(
    config: &SuiteKeyConfig,
    floor: PqFloor,
    pin: &mut SuitePin,
    bhttp: &[u8],
) -> Result<(Vec<u8>, ChunkedResponseOpener), Error> {
    seal_with(&POOL, config, floor, pin, bhttp)
}

fn seal_with(
    pool: &'static SenderPool,
    config: &SuiteKeyConfig,
    floor: PqFloor,
    pin: &mut SuitePin,
    bhttp: &[u8],
) -> Result<(Vec<u8>, ChunkedResponseOpener), Error> {
    let prepared = pool.take(config);
    // Refilled only when a request asked the pool for a context (a hit, or a miss: its contexts
    // may all have expired since the last one): an idle pool prepares nothing.
    if pool.is_warm() {
        pool.request_refill();
    }
    match prepared {
        // A refusal (the floor, the pin) is final: the inline sealing would refuse it the same.
        Some(prepared) => prepared.seal_for(config, floor, pin, bhttp),
        None => encapsulate_chunked_request_checked(config, floor, pin, bhttp),
    }
}

// --- The sender-context pool -------------------------------------------------------------------

/// The process-wide pool of prepared sender contexts.
pub(crate) static POOL: SenderPool = SenderPool::new(&SystemPoolHost, POOL_CAPACITY, POOL_TTL);

/// The prepared contexts of one network's key.
struct Bucket {
    config: SuiteKeyConfig,
    /// Changes with every key installed, so that a context prepared for an earlier key is never
    /// added to a later one's bucket.
    epoch: u64,
    /// The contexts, oldest first, each with the wall-clock time it was prepared at.
    contexts: VecDeque<(PreparedChunkedRequest, SystemTime)>,
}

/// What the pool did since the process started. Counts only: nothing about a request.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(crate) struct PoolStats {
    /// Sealings that used a prepared context.
    pub(crate) hits: u64,
    /// Hybrid sealings that found no context ready and sealed inline.
    pub(crate) misses: u64,
    /// Contexts prepared and added to the pool.
    pub(crate) prepared: u64,
    /// Contexts dropped unused because they were older than the pool's limit (or not for the key).
    pub(crate) expired: u64,
    /// Contexts dropped unused because the key changed, the pool was cleared or was full.
    pub(crate) discarded: u64,
    /// Preparations that failed (the random source), and fill threads that could not be
    /// started.
    pub(crate) prepare_failures: u64,
    /// Contexts ready now.
    pub(crate) ready: u64,
}

/// Whether a network has a bucket of prepared contexts once its key is installed
/// ([`SenderPool::install`]).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum PoolBucket {
    /// A hybrid key: the network has a bucket to fill.
    Hybrid,
    /// A classic key: no bucket.
    None,
}

/// What became of a prepared context handed to the pool ([`SenderPool::put`]).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Put {
    /// It is in its bucket.
    Added,
    /// It was dropped: the key changed, the pool was cleared, or the bucket is full.
    Refused,
}

/// Whether an accepted version 2 envelope gave a relay weights object that was taken (or is the
/// one held).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum WeightsObject {
    /// It gave one that is in force now.
    Supplied,
    /// It carried none, or one that was refused, or the network reads none.
    NotSupplied,
}

/// Clears the refill flag when the refill thread unwinds. On its normal ways out the thread has
/// given the flag up already, or another refill holds it.
struct ReleaseOnPanic<'a>(&'a AtomicBool);

impl Drop for ReleaseOnPanic<'_> {
    fn drop(&mut self) {
        if std::thread::panicking() {
            self.0.store(false, Ordering::SeqCst);
        }
    }
}

/// A pool of single-use prepared sender contexts, per network, for the hybrid suite.
pub(crate) struct SenderPool {
    capacity: usize,
    ttl: Duration,
    buckets: Mutex<[Option<Bucket>; 2]>,
    epochs: AtomicU64,
    refilling: AtomicBool,
    /// The device: the wall clock the contexts' lifetime is counted on, and the threads of a
    /// refill.
    host: &'static dyn PoolHost,
    /// Whether the pool may fill: set by [`SenderPool::warm`], cleared by [`SenderPool::clear`].
    warm: AtomicBool,
    /// How many times the pool was cleared. A refill notes it before it checks [`Self::warm`], and
    /// nothing it prepares is added once the count has moved on.
    clears: AtomicU64,
    hits: AtomicU64,
    misses: AtomicU64,
    prepared: AtomicU64,
    expired: AtomicU64,
    discarded: AtomicU64,
    prepare_failures: AtomicU64,
}

impl SenderPool {
    /// An empty pool of `capacity` contexts per network, each kept at most `ttl`, on the device
    /// `host`.
    pub(crate) const fn new(host: &'static dyn PoolHost, capacity: usize, ttl: Duration) -> Self {
        Self {
            capacity,
            ttl,
            buckets: Mutex::new([None, None]),
            epochs: AtomicU64::new(0),
            refilling: AtomicBool::new(false),
            host,
            warm: AtomicBool::new(false),
            clears: AtomicU64::new(0),
            hits: AtomicU64::new(0),
            misses: AtomicU64::new(0),
            prepared: AtomicU64::new(0),
            expired: AtomicU64::new(0),
            discarded: AtomicU64::new(0),
            prepare_failures: AtomicU64::new(0),
        }
    }

    fn buckets(&self) -> std::sync::MutexGuard<'_, [Option<Bucket>; 2]> {
        self.buckets.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn count(counter: &AtomicU64, n: usize) {
        // Lossless: `usize` is at most 64 bits on every target.
        counter.fetch_add(n as u64, Ordering::Relaxed);
    }

    /// Whether a context prepared at `wall` (its age `prepared.age()` on the monotonic clock) is
    /// past the limit by either clock. A wall clock set back before `wall` counts as past.
    fn expired(&self, prepared: &PreparedChunkedRequest, wall: SystemTime) -> bool {
        prepared.age() > self.ttl
            || self
                .host
                .now()
                .duration_since(wall)
                .map_or(true, |age| age > self.ttl)
    }

    /// Drops the expired contexts of `bucket`.
    fn purge(&self, bucket: &mut Bucket) {
        let before = bucket.contexts.len();
        bucket.contexts.retain(|(p, wall)| !self.expired(p, *wall));
        Self::count(&self.expired, before - bucket.contexts.len());
    }

    fn next_epoch(&self) -> u64 {
        self.epochs.fetch_add(1, Ordering::Relaxed) + 1
    }

    /// Makes `config` the key of `network`'s bucket: the contexts of another key are dropped. A
    /// classic key has no bucket.
    pub(crate) fn install(&self, network: Network, config: &SuiteKeyConfig) -> PoolBucket {
        let mut buckets = self.buckets();
        let bucket = &mut buckets[slot(network)];
        if config.suite() == Suite::X25519HkdfSha256Aes128Gcm {
            if let Some(old) = bucket.take() {
                Self::count(&self.discarded, old.contexts.len());
            }
            return PoolBucket::None;
        }
        if bucket.as_ref().is_some_and(|b| b.config == *config) {
            return PoolBucket::Hybrid;
        }
        if let Some(old) = bucket.take() {
            Self::count(&self.discarded, old.contexts.len());
        }
        *bucket = Some(Bucket {
            config: config.clone(),
            epoch: self.next_epoch(),
            contexts: VecDeque::with_capacity(self.capacity),
        });
        PoolBucket::Hybrid
    }

    /// Drops `network`'s bucket and its contexts.
    pub(crate) fn remove(&self, network: Network) {
        if let Some(old) = self.buckets()[slot(network)].take() {
            Self::count(&self.discarded, old.contexts.len());
        }
    }

    /// Drops every prepared context (the keys stay) and stops refilling until the next
    /// [`SenderPool::warm`]: when the app goes to the background, and before the process's memory
    /// may be copied. A refill running now, or requested before this call and not started yet,
    /// adds nothing more: the count of clears moves on (and every bucket to a new epoch), so the
    /// contexts it prepares are dropped, and it does not go on.
    pub(crate) fn clear(&self) {
        self.warm.store(false, Ordering::SeqCst);
        let mut buckets = self.buckets();
        self.clears.fetch_add(1, Ordering::AcqRel);
        for bucket in buckets.iter_mut().flatten() {
            Self::count(&self.discarded, bucket.contexts.len());
            bucket.contexts.clear();
            bucket.epoch = self.next_epoch();
        }
    }

    /// A ready context for `config`, the oldest first; contexts past the limit are dropped on the
    /// way. `None` (a miss) when there is none.
    pub(crate) fn take(&self, config: &SuiteKeyConfig) -> Option<PreparedChunkedRequest> {
        let mut buckets = self.buckets();
        let found = buckets
            .iter_mut()
            .flatten()
            .find(|bucket| bucket.config == *config);
        if let Some(bucket) = found {
            while let Some((prepared, wall)) = bucket.contexts.pop_front() {
                if self.expired(&prepared, wall) || !prepared.is_for(config) {
                    Self::count(&self.expired, 1);
                    continue;
                }
                Self::count(&self.hits, 1);
                return Some(prepared);
            }
        }
        Self::count(&self.misses, 1);
        None
    }

    /// The contexts to prepare: per bucket its slot, epoch, key and how many are missing (the
    /// expired ones dropped first).
    fn wanted(&self) -> Vec<(usize, u64, SuiteKeyConfig, usize)> {
        let mut buckets = self.buckets();
        let mut wanted = Vec::new();
        for (index, bucket) in buckets.iter_mut().enumerate() {
            let Some(bucket) = bucket else { continue };
            self.purge(bucket);
            let missing = self.capacity.saturating_sub(bucket.contexts.len());
            if missing > 0 {
                wanted.push((index, bucket.epoch, bucket.config.clone(), missing));
            }
        }
        wanted
    }

    /// Adds `prepared` to the bucket of `index` if the pool was not cleared since `cleared` (the
    /// count of clears its refill noted), the bucket still holds the key of `epoch` and has room;
    /// else drops it.
    fn put(&self, index: usize, epoch: u64, cleared: u64, prepared: PreparedChunkedRequest) -> Put {
        let mut buckets = self.buckets();
        // Read under the lock `clear` counts under: a clear is either seen here, or empties the
        // bucket after this context went in.
        let current = self.clears.load(Ordering::Acquire) == cleared;
        match &mut buckets[index] {
            Some(bucket)
                if current && bucket.epoch == epoch && bucket.contexts.len() < self.capacity =>
            {
                bucket.contexts.push_back((prepared, self.host.now()));
                Self::count(&self.prepared, 1);
                Put::Added
            }
            _ => {
                Self::count(&self.discarded, 1);
                Put::Refused
            }
        }
    }

    /// Fills every bucket up to the capacity, on up to `cores - 1` threads (at least one) of low
    /// priority. Returns how many contexts were added, and whether one was refused (the key
    /// changed or the pool was cleared since the jobs were drawn up; the threads then stop).
    /// Blocks until done. For a refill that noted the count of clears `cleared` before it was
    /// allowed to run: once the pool was cleared after that, nothing is added.
    fn fill_since(&self, cleared: u64) -> (usize, bool) {
        let jobs: Vec<(usize, u64, SuiteKeyConfig)> = self
            .wanted()
            .into_iter()
            .flat_map(|(index, epoch, config, missing)| {
                std::iter::repeat_n((index, epoch, config), missing)
            })
            .collect();
        if jobs.is_empty() {
            return (0, false);
        }
        let threads = refill_threads_for(self.host.cores()).min(jobs.len());
        let jobs = Mutex::new(jobs);
        let done = AtomicU64::new(0);
        let refused = AtomicBool::new(false);
        std::thread::scope(|scope| {
            for _ in 0..threads {
                // A thread the system cannot start is passed over (`Scope::spawn` would panic):
                // the others, or the next refill, prepare what is missing.
                let work = || {
                    self.host.lower_priority();
                    loop {
                        let job = jobs.lock().unwrap_or_else(PoisonError::into_inner).pop();
                        let Some((index, epoch, config)) = job else {
                            break;
                        };
                        match prepare_chunked_request_for(&config) {
                            Ok(prepared) => {
                                // Refused: the key changed or the pool was cleared since the
                                // jobs were drawn up; this thread stops.
                                if self.put(index, epoch, cleared, prepared) == Put::Added {
                                    done.fetch_add(1, Ordering::Relaxed);
                                } else {
                                    refused.store(true, Ordering::Relaxed);
                                    break;
                                }
                            }
                            Err(_) => Self::count(&self.prepare_failures, 1),
                        }
                    }
                };
                if self.host.spawn_scoped(scope, Box::new(work)).is_err() {
                    Self::count(&self.prepare_failures, 1);
                }
            }
        });
        // Lossless: at most the pool capacity (16 per network) was counted.
        (done.into_inner() as usize, refused.into_inner())
    }

    /// [`SenderPool::fill_since`] now, for the tests: how many contexts were added.
    #[cfg(test)]
    pub(crate) fn fill(&self) -> usize {
        self.fill_since(self.clears.load(Ordering::Acquire)).0
    }

    /// Fills the pool on a background thread of low priority, unless a refill is running. Never
    /// blocks the caller.
    pub(crate) fn request_refill(&'static self) {
        // Noted before the pool is found warm: a clear after this point is seen by every `put`.
        let mut cleared = self.clears.load(Ordering::Acquire);
        if !self.is_warm()
            || self.wanted().is_empty()
            || self.refilling.swap(true, Ordering::SeqCst)
        {
            return;
        }
        let work = move || {
            // A panic on this thread (a fill thread's, raised again by its scope) must not
            // leave the flag set: no refill would ever run again.
            let _release = ReleaseOnPanic(&self.refilling);
            self.host.lower_priority();
            loop {
                let (prepared, refused) = self.fill_since(cleared);
                let stats = self.stats();
                tracing::debug!(
                    prepared,
                    ready = stats.ready,
                    hits = stats.hits,
                    misses = stats.misses,
                    "OHTTP sender pool refilled"
                );
                // The flag is given up and `warm` read in one total order with the
                // `warm` store and the flag's swap of a request made meanwhile (all four
                // sequentially consistent): either this thread sees the pool warm and goes
                // on, or that request sees the flag free and starts a refill.
                self.refilling.store(false, Ordering::SeqCst);
                // A request taken meanwhile found the refill running; go on unless the pool
                // is not warm, nothing is missing, nothing could be prepared, or another
                // refill took over. A round with a refused context (a key change, a clear)
                // says nothing about what can be prepared: the next round draws its jobs up
                // afresh. The count of clears is noted again first, as above.
                cleared = self.clears.load(Ordering::Acquire);
                if (prepared == 0 && !refused)
                    || !self.is_warm()
                    || self.wanted().is_empty()
                    || self.refilling.swap(true, Ordering::SeqCst)
                {
                    break;
                }
            }
        };
        if self.host.spawn("ohttp-pool", Box::new(work)).is_err() {
            self.refilling.store(false, Ordering::SeqCst);
        }
    }

    /// Lets the pool fill (when the app comes to the foreground or a sync starts) and fills it
    /// now for the hybrid keys already known, in the background. From then on it refills only
    /// when a request asks it for one, and when a new hybrid key arrives.
    pub(crate) fn warm(&'static self) {
        self.warm.store(true, Ordering::SeqCst);
        self.request_refill();
    }

    /// Whether [`SenderPool::warm`] was called since the last [`SenderPool::clear`].
    pub(crate) fn is_warm(&self) -> bool {
        self.warm.load(Ordering::SeqCst)
    }

    /// The counters, and how many contexts are ready now (the expired ones dropped first).
    pub(crate) fn stats(&self) -> PoolStats {
        let mut buckets = self.buckets();
        let mut ready = 0;
        for bucket in buckets.iter_mut().flatten() {
            self.purge(bucket);
            // Lossless: `usize` is at most 64 bits on every target.
            ready += bucket.contexts.len() as u64;
        }
        drop(buckets);
        PoolStats {
            hits: self.hits.load(Ordering::Relaxed),
            misses: self.misses.load(Ordering::Relaxed),
            prepared: self.prepared.load(Ordering::Relaxed),
            expired: self.expired.load(Ordering::Relaxed),
            discarded: self.discarded.load(Ordering::Relaxed),
            prepare_failures: self.prepare_failures.load(Ordering::Relaxed),
            ready,
        }
    }
}

/// The threads of one refill on a device of `cores` cores: at most
/// [`SMALL_DEVICE_REFILL_THREADS`] up to [`SMALL_DEVICE_CORES`] cores, else at most
/// [`MAX_REFILL_THREADS`], and never more than `cores - 1` (at least 1): one core stays free
/// for the app.
pub(crate) fn refill_threads_for(cores: usize) -> usize {
    let cap = if cores <= SMALL_DEVICE_CORES {
        SMALL_DEVICE_REFILL_THREADS
    } else {
        MAX_REFILL_THREADS
    };
    cores.saturating_sub(1).clamp(1, cap)
}

/// The device as the pool needs it: its wall clock, its cores and its threads. A capability the
/// pool is built with ([`SystemPoolHost`] for the process's pool), so that the pool's own code
/// makes no system call.
pub(crate) trait PoolHost: Sync {
    /// The wall clock.
    fn now(&self) -> SystemTime;

    /// How many cores the device has (1 when it does not say).
    fn cores(&self) -> usize;

    /// Lowers the calling thread's scheduling priority, so that a refill never competes with
    /// the UI or the sync.
    fn lower_priority(&self);

    /// Starts the thread `name` on `work`. An error: the system could not start it.
    fn spawn(&self, name: &str, work: Box<dyn FnOnce() + Send + 'static>) -> std::io::Result<()>;

    /// Starts a thread of `scope` on `work`. An error: the system could not start it.
    fn spawn_scoped<'scope>(
        &self,
        scope: &'scope std::thread::Scope<'scope, '_>,
        work: Box<dyn FnOnce() + Send + 'scope>,
    ) -> std::io::Result<()>;
}

/// The device the process runs on.
pub(crate) struct SystemPoolHost;

impl PoolHost for SystemPoolHost {
    fn now(&self) -> SystemTime {
        SystemTime::now()
    }

    fn cores(&self) -> usize {
        std::thread::available_parallelism().map_or(1, |n| n.get())
    }

    fn lower_priority(&self) {
        // On Linux (Android) `setpriority` with `who` 0 sets the calling thread's nice value
        // only. A failure leaves the default priority: the refill still runs off the request
        // path.
        #[cfg(any(target_os = "android", target_os = "linux"))]
        // SAFETY: a plain system call on the calling thread; no memory is passed.
        unsafe {
            libc::setpriority(libc::PRIO_PROCESS, 0, REFILL_NICE);
        }
    }

    fn spawn(&self, name: &str, work: Box<dyn FnOnce() + Send + 'static>) -> std::io::Result<()> {
        std::thread::Builder::new()
            .name(name.to_owned())
            .spawn(work)
            .map(drop)
    }

    fn spawn_scoped<'scope>(
        &self,
        scope: &'scope std::thread::Scope<'scope, '_>,
        work: Box<dyn FnOnce() + Send + 'scope>,
    ) -> std::io::Result<()> {
        std::thread::Builder::new()
            .spawn_scoped(scope, work)
            .map(drop)
    }
}

// --- The version 2 envelope --------------------------------------------------------------------

/// A network's post-quantum settings as the app passes them (the field names of the app
/// configuration in brackets): the version 2 envelope's key pairs (`signing_pubkey_v2_ed25519`
/// `ed25519:<g>:<64 hex>` with `signing_pubkey_pq` `slh-dsa-sha2-256s:<g>:<128 hex>`, then
/// optionally the successor pair `signing_pubkey_v2_ed25519_next`, `signing_pubkey_pq_next`; none:
/// the version 1 envelope), the lowest signing generation the release accepts
/// (`min_signing_generation`), the release's post-quantum floor (`pq_floor`, `none` or `pq1`) and
/// (`pq1` only together with the version 2 envelope: [`configure_envelope_v2`] refuses it
/// otherwise) and the relay weights ML-DSA-87 key (`relay_weights_pubkey_pq`,
/// `ml-dsa-87:<g>:<5184 hex>`): with it, and with the version 2 envelope on, the network reads
/// version 2 relay weights objects (`ohttp_config::set_relay_weights_v2`). A key that is malformed
/// is not a configuration error: it is logged by name and left out (version 1 relay weights, as
/// without it).
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub(crate) struct EnvelopeV2Values {
    pub(crate) keys: SigningKeys,
    pub(crate) min_signing_generation: u64,
    pub(crate) pq_floor: PqFloor,
    pub(crate) relay_weights_pq_key: Option<String>,
}

/// One signing key pair of the version 2 envelope, as the app configuration gives it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct SigningKeyPair {
    /// `ed25519:<generation>:<64 hex>`.
    pub(crate) ed25519: String,
    /// `slh-dsa-sha2-256s:<generation>:<128 hex>`.
    pub(crate) slh_dsa: String,
}

impl SigningKeyPair {
    /// The pair as the verifier takes it.
    fn as_strs(&self) -> (&str, &str) {
        (self.ed25519.as_str(), self.slh_dsa.as_str())
    }

    /// The highest signing generation the two keys carry in a readable form (the verifier
    /// checks the rest).
    fn generation(&self) -> Option<u64> {
        key_generation(&self.ed25519).max(key_generation(&self.slh_dsa))
    }
}

/// The version 2 envelope's signing keys of a network.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub(crate) enum SigningKeys {
    /// None: the network reads the version 1 envelope.
    #[default]
    None,
    /// The current pair.
    Current(SigningKeyPair),
    /// The current pair and its successor.
    CurrentAndNext(SigningKeyPair, SigningKeyPair),
}

impl SigningKeys {
    /// Whether the network has version 2 keys (it then requires the version 2 envelope).
    pub(crate) fn is_configured(&self) -> bool {
        !matches!(self, Self::None)
    }

    /// The pairs, the current one first.
    fn pairs(&self) -> Vec<&SigningKeyPair> {
        match self {
            Self::None => Vec::new(),
            Self::Current(current) => vec![current],
            Self::CurrentAndNext(current, next) => vec![current, next],
        }
    }

    /// The highest signing generation a configured key carries.
    fn highest_generation(&self) -> Option<u64> {
        self.pairs()
            .into_iter()
            .filter_map(SigningKeyPair::generation)
            .max()
    }
}

/// The length of an ML-DSA-87 public key, in bytes.
const ML_DSA_87_PUBLIC_KEY_BYTES: usize = 2592;

impl EnvelopeV2Values {
    /// The settings of one network out of the app configuration's text values (empty: not set).
    /// [`Error::Setup`] names the field and the rule, never a value.
    pub(crate) fn from_config(
        signing_pubkey_v2_ed25519: &str,
        signing_pubkey_pq: &str,
        signing_pubkey_v2_ed25519_next: &str,
        signing_pubkey_pq_next: &str,
        min_signing_generation: u64,
        pq_floor: &str,
        relay_weights_pubkey_pq: &str,
    ) -> Result<Self, Error> {
        let pair = |ed: &str, pq: &str, what: &'static str| match (ed.trim(), pq.trim()) {
            ("", "") => Ok(None),
            (ed, pq) if !ed.is_empty() && !pq.is_empty() => Ok(Some(SigningKeyPair {
                ed25519: ed.to_ascii_lowercase(),
                slh_dsa: pq.to_ascii_lowercase(),
            })),
            _ => Err(Error::Setup {
                what,
                rule: "must be given with its other half (ed25519 and slh-dsa-sha2-256s) or not at all",
            }),
        };
        let current = pair(
            signing_pubkey_v2_ed25519,
            signing_pubkey_pq,
            "signing_pubkey_v2_ed25519 / signing_pubkey_pq",
        )?;
        let next = pair(
            signing_pubkey_v2_ed25519_next,
            signing_pubkey_pq_next,
            "signing_pubkey_v2_ed25519_next / signing_pubkey_pq_next",
        )?;
        let keys = match (current, next) {
            (None, None) => SigningKeys::None,
            (Some(current), None) => SigningKeys::Current(current),
            (Some(current), Some(next)) => SigningKeys::CurrentAndNext(current, next),
            (None, Some(_)) => {
                return Err(Error::Setup {
                    what: "signing_pubkey_v2_ed25519_next",
                    rule: "needs the current pair (signing_pubkey_v2_ed25519, signing_pubkey_pq)",
                });
            }
        };
        let pq_floor = match pq_floor.trim().to_ascii_lowercase().as_str() {
            "" => PqFloor::None,
            name => PqFloor::from_name(name).ok_or(Error::Setup {
                what: "pq_floor",
                rule: "must be none or pq1",
            })?,
        };
        let relay_weights_pq_key = match relay_weights_pubkey_pq.trim() {
            "" => None,
            key => match PqWeightsKey::parse(key) {
                Ok(_) => Some(key.to_ascii_lowercase()),
                Err(rule) => {
                    tracing::warn!(
                        field = "relay_weights_pubkey_pq",
                        rule = %rule,
                        "OHTTP relay weights version 2 off: the key is left out"
                    );
                    None
                }
            },
        };
        Ok(Self {
            keys,
            min_signing_generation,
            pq_floor,
            relay_weights_pq_key,
        })
    }
}

/// Why a text is no post-quantum relay weights key (`ml-dsa-87:<generation>:<hex>`). The message
/// names the rule, never the value.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[non_exhaustive]
pub(crate) enum PqWeightsKeyError {
    /// Not three parts separated by `:`.
    Form,
    /// The algorithm is not `ml-dsa-87`.
    Algorithm,
    /// The generation is not a decimal number without leading zeros that fits 64 bits.
    Generation,
    /// The generation is 0 (generations start at 1).
    GenerationZero,
    /// The key is not the hex of an ML-DSA-87 public key.
    Key,
}

impl std::error::Error for PqWeightsKeyError {}

impl std::fmt::Display for PqWeightsKeyError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Self::Form => "must be ml-dsa-87:<generation>:<hex>",
            Self::Algorithm => "must name ml-dsa-87",
            Self::Generation => "must carry a decimal generation",
            Self::GenerationZero => "must carry a generation from 1",
            Self::Key => "must be the ML-DSA-87 public key in hex",
        })
    }
}

/// A post-quantum relay weights key: its generation and the ML-DSA-87 public key in lower-case
/// hex.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct PqWeightsKey {
    pub(crate) generation: u64,
    pub(crate) hex: String,
}

impl PqWeightsKey {
    /// The key `ml-dsa-87:<decimal generation>:<hex of an ML-DSA-87 public key>` (trimmed;
    /// either case), or the rule the text breaks.
    pub(crate) fn parse(key: &str) -> Result<Self, PqWeightsKeyError> {
        let key = key.trim();
        let mut parts = key.splitn(3, ':');
        let (Some(alg), Some(generation), Some(hex_key)) =
            (parts.next(), parts.next(), parts.next())
        else {
            return Err(PqWeightsKeyError::Form);
        };
        if !alg.eq_ignore_ascii_case("ml-dsa-87") {
            return Err(PqWeightsKeyError::Algorithm);
        }
        if generation.is_empty()
            || generation.len() > MAX_GENERATION_DIGITS
            || !generation.bytes().all(|b| b.is_ascii_digit())
            || (generation.len() > 1 && generation.starts_with('0'))
            || generation.parse::<u64>().is_err()
        {
            return Err(PqWeightsKeyError::Generation);
        }
        if hex_key.len() != 2 * ML_DSA_87_PUBLIC_KEY_BYTES
            || !hex_key.bytes().all(|b| b.is_ascii_hexdigit())
        {
            return Err(PqWeightsKeyError::Key);
        }
        let generation = generation
            .parse::<u64>()
            .map_err(|_| PqWeightsKeyError::Generation)?;
        if generation == 0 {
            return Err(PqWeightsKeyError::GenerationZero);
        }
        Ok(Self {
            generation,
            hex: hex_key.to_ascii_lowercase(),
        })
    }
}

/// The signing generation of a configured version 2 key (`<alg>:<generation>:<hex>`), if it
/// carries a readable one (the verifier checks the rest).
fn key_generation(key: &str) -> Option<u64> {
    key.split(':').nth(1)?.parse().ok()
}

/// Each network's post-quantum floor from the app configuration (`pq_floor`).
static FLOORS: RwLock<[PqFloor; 2]> = RwLock::new([PqFloor::None, PqFloor::None]);

/// `network`'s post-quantum floor from the app configuration: every key document is held to it
/// (with `pq1`, a document without a hybrid configuration is a failed source, never classic).
pub(crate) fn pq_floor(network: Network) -> PqFloor {
    FLOORS.read().unwrap_or_else(PoisonError::into_inner)[slot(network)]
}

/// A network that requires the version 2 envelope: its settings and its verifier.
struct EnvelopeV2Slot {
    dir: PathBuf,
    values: EnvelopeV2Values,
    verifier: Arc<EnvelopeV2Verifier>,
    state_failure: Arc<StateFailure>,
}

/// The networks that require the version 2 envelope.
static ENVELOPE_V2: RwLock<[Option<EnvelopeV2Slot>; 2]> = RwLock::new([None, None]);

/// The file of `network`'s anti-rollback state in `dir`.
pub(crate) fn rollback_state_path(dir: &Path, network: Network) -> PathBuf {
    dir.join(format!("ohttp-anti-rollback-{}.bin", network.as_str()))
}

fn verifier_of(
    network: Network,
    dir: &Path,
    values: &EnvelopeV2Values,
) -> Result<EnvelopeV2Verifier, Error> {
    let keys = match &values.keys {
        SigningKeys::Current(current) => EnvelopeV2Keys::new(&[current.as_strs()])?,
        SigningKeys::CurrentAndNext(current, next) => {
            EnvelopeV2Keys::new(&[current.as_strs(), next.as_strs()])?
        }
        SigningKeys::None => {
            return Err(Error::Setup {
                what: "version 2 envelope keys",
                rule: "must be one key pair or two (ed25519, slh-dsa-sha2-256s; current first)",
            });
        }
    };
    let storage = FileRollbackStorage::new(rollback_state_path(dir, network));
    let rollback = AntiRollback::new(
        network,
        CompiledFloors::new(values.pq_floor, values.min_signing_generation),
        Box::new(storage),
    );
    EnvelopeV2Verifier::new(network, keys, Arc::new(rollback))
}

/// Installs the networks' post-quantum settings (`None`: the defaults, version 1 and no floor).
/// A network whose settings carry version 2 keys requires the version 2 envelope, its
/// anti-rollback state in `state_dir` (an absolute path, created through `files` if missing; app-private, kept
/// across restarts and updates). Refused (nothing changes): version 2 keys without `state_dir`, an
/// empty or relative `state_dir`, `pq1` without the version 2 envelope, a `min_signing_generation`
/// above 0 without version 2 keys or above the highest configured generation. With `state_dir`
/// `None` and no keys, version 2 is off. Replaces the settings in
/// force; a network whose version 2 setting changes forgets its key and its prepared contexts, so
/// that its next request fetches the key afresh, and one whose settings are the same keeps its
/// verifier (and its verification budget). Nothing changes on an error.
pub(crate) fn configure_envelope_v2(
    files: &dyn crate::ohttp_state_files::StateFiles,
    state_dir: Option<&Path>,
    mainnet: Option<&EnvelopeV2Values>,
    testnet: Option<&EnvelopeV2Values>,
) -> Result<(), Error> {
    if state_dir.is_some_and(|dir| dir.as_os_str().is_empty() || !dir.is_absolute()) {
        return Err(Error::Setup {
            what: "envelope_v2_state_directory",
            rule: "must be an absolute path",
        });
    }
    for values in [mainnet, testnet].into_iter().flatten() {
        if values.keys.is_configured() && state_dir.is_none() {
            return Err(Error::Setup {
                what: "envelope_v2_state_directory",
                rule: "is required with the version 2 keys (signing_pubkey_v2_ed25519)",
            });
        }
        if values.pq_floor > PqFloor::None && (state_dir.is_none() || !values.keys.is_configured())
        {
            return Err(Error::Setup {
                what: "pq_floor",
                rule: "may be pq1 only on a network with the version 2 envelope on (its key pair \
                       and the state directory)",
            });
        }
        if values.min_signing_generation > 0 {
            let highest = values.keys.highest_generation();
            match highest {
                None => {
                    return Err(Error::Setup {
                        what: "min_signing_generation",
                        rule: "may be above 0 only with the version 2 keys",
                    });
                }
                Some(highest) if values.min_signing_generation > highest => {
                    return Err(Error::Setup {
                        what: "min_signing_generation",
                        rule: "must not be above the highest configured signing generation",
                    });
                }
                Some(_) => {}
            }
        }
    }
    let mut current = ENVELOPE_V2.write().unwrap_or_else(PoisonError::into_inner);
    let mut next: [Option<EnvelopeV2Slot>; 2] = [None, None];
    if let Some(dir) = state_dir {
        for (network, values) in [(Network::Mainnet, mainnet), (Network::Testnet, testnet)] {
            let Some(values) = values.filter(|v| v.keys.is_configured()) else {
                continue;
            };
            let same = current[slot(network)]
                .as_ref()
                .filter(|s| s.dir == dir && s.values == *values);
            next[slot(network)] = Some(match same {
                Some(s) => EnvelopeV2Slot {
                    dir: s.dir.clone(),
                    values: s.values.clone(),
                    verifier: Arc::clone(&s.verifier),
                    state_failure: Arc::clone(&s.state_failure),
                },
                None => {
                    files.prepare_directory(dir).map_err(|_| Error::Setup {
                        what: "anti-rollback state directory",
                        rule: "must be a directory the app can create and write",
                    })?;
                    EnvelopeV2Slot {
                        dir: dir.to_path_buf(),
                        values: values.clone(),
                        verifier: Arc::new(verifier_of(network, dir, values)?),
                        state_failure: Arc::default(),
                    }
                }
            });
        }
    }
    // Committed from here on: a key verified under the settings before is not registered.
    CONFIG_EPOCH.fetch_add(1, Ordering::AcqRel);
    for network in [Network::Mainnet, Network::Testnet] {
        let (was, is) = (&current[slot(network)], &next[slot(network)]);
        let unchanged = match (was, is) {
            (None, None) => true,
            (Some(a), Some(b)) => Arc::ptr_eq(&a.verifier, &b.verifier),
            _ => false,
        };
        if !unchanged {
            forget_key(network);
        }
    }
    // Relay weights version 2 for the networks with the version 2 envelope on and a key.
    let weights = |network: Network| {
        let slot = next[slot(network)].as_ref()?;
        let key = slot.values.relay_weights_pq_key.as_deref()?;
        let key = PqWeightsKey::parse(key).ok()?;
        Some(crate::ohttp_config::RelayWeightsV2 {
            dir: slot.dir.clone(),
            generation: key.generation,
            hex: key.hex,
        })
    };
    let (mainnet_weights, testnet_weights) = (weights(Network::Mainnet), weights(Network::Testnet));
    for (network, values, on) in [
        (Network::Mainnet, mainnet, mainnet_weights.is_some()),
        (Network::Testnet, testnet, testnet_weights.is_some()),
    ] {
        if !on && values.is_some_and(|v| v.relay_weights_pq_key.is_some()) {
            tracing::warn!(
                network = network.as_str(),
                field = "relay_weights_pubkey_pq",
                rule = "needs the version 2 envelope on",
                "OHTTP relay weights version 2 off"
            );
        }
    }
    *current = next;
    *FLOORS.write().unwrap_or_else(PoisonError::into_inner) = [
        mainnet.map_or(PqFloor::None, |v| v.pq_floor),
        testnet.map_or(PqFloor::None, |v| v.pq_floor),
    ];
    drop(current);
    crate::ohttp_config::set_relay_weights_v2(files, mainnet_weights, testnet_weights);
    Ok(())
}

/// Raises the signed floor of `verifier`'s network to `floor`, only while `verifier` is still
/// that network's. Checked and raised under the settings' lock (then the floors', the order
/// `configure_envelope_v2` takes them in), so that no replacement lands between the two.
fn raise_signed_floor_under(verifier: &EnvelopeV2Verifier, floor: PqFloor) {
    let network = verifier.network();
    let current = ENVELOPE_V2.read().unwrap_or_else(PoisonError::into_inner);
    // `slot` is 0 or 1 (one per network), the length of the array.
    if current[slot(network)]
        .as_ref()
        .is_some_and(|s| std::ptr::eq(Arc::as_ptr(&s.verifier), verifier))
    {
        raise_signed_floor(network, floor);
    }
}

/// `network`'s verifier with the record of its state's last failure, when the network requires
/// the version 2 envelope.
pub(crate) fn envelope_v2_with_state(
    network: Network,
) -> Option<(Arc<EnvelopeV2Verifier>, Arc<StateFailure>)> {
    // `slot` is 0 or 1 (one per network), the length of the array.
    ENVELOPE_V2.read().unwrap_or_else(PoisonError::into_inner)[slot(network)]
        .as_ref()
        .map(|s| (Arc::clone(&s.verifier), Arc::clone(&s.state_failure)))
}

/// `network`'s verifier when it requires the version 2 envelope.
pub(crate) fn envelope_v2(network: Network) -> Option<Arc<EnvelopeV2Verifier>> {
    ENVELOPE_V2.read().unwrap_or_else(PoisonError::into_inner)[slot(network)]
        .as_ref()
        .map(|s| Arc::clone(&s.verifier))
}

/// The condition of a network's version 2 anti-rollback state, as the app sees it: the same for
/// the SDK's own transport and the sync engine, which read it through one verifier.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum EnvelopeV2State {
    /// The network reads the version 1 envelope: there is no state.
    Off,
    /// The state reads (nothing stored yet counts: the compiled floors then apply alone).
    Ready,
    /// The stored state is no state this release can read (damaged, truncated, of an unknown
    /// format). No envelope of the network is used until the app removes it
    /// ([`reset_unreadable_envelope_v2_state`]).
    Unreadable,
    /// The file holds the valid state of the other network. Never read as this network's, never
    /// removed here.
    OtherNetwork,
    /// The storage cannot be read (permissions, I/O). Only the storage can be repaired; nothing is
    /// removed.
    StorageFailed,
}

// The codes of `EnvelopeV2State` across the native boundary: the `code` of each
// `OhttpEnvelopeV2State` entry in Kotlin (`lightwallet-client-lib`), which maps an unknown code to
// `STORAGE_FAILED`.
/// [`EnvelopeV2State::Off`].
pub(crate) const STATE_CODE_OFF: i32 = 0;
/// [`EnvelopeV2State::Ready`].
pub(crate) const STATE_CODE_READY: i32 = 1;
/// [`EnvelopeV2State::Unreadable`].
pub(crate) const STATE_CODE_UNREADABLE: i32 = 2;
/// [`EnvelopeV2State::OtherNetwork`].
pub(crate) const STATE_CODE_OTHER_NETWORK: i32 = 3;
/// [`EnvelopeV2State::StorageFailed`].
pub(crate) const STATE_CODE_STORAGE_FAILED: i32 = 4;

impl EnvelopeV2State {
    /// The code that crosses the native boundary (`OhttpEnvelopeV2State.code` in Kotlin).
    pub(crate) fn code(self) -> i32 {
        match self {
            Self::Off => STATE_CODE_OFF,
            Self::Ready => STATE_CODE_READY,
            Self::Unreadable => STATE_CODE_UNREADABLE,
            Self::OtherNetwork => STATE_CODE_OTHER_NETWORK,
            Self::StorageFailed => STATE_CODE_STORAGE_FAILED,
        }
    }

    fn of(result: Result<zodl_ohttp_client::RollbackState, RollbackError>) -> Self {
        match result {
            Ok(_) => Self::Ready,
            Err(RollbackError::UnreadableState) => Self::Unreadable,
            Err(RollbackError::OtherNetwork) => Self::OtherNetwork,
            Err(_) => Self::StorageFailed,
        }
    }
}

/// The condition of `network`'s anti-rollback state now, read from its storage.
pub(crate) fn envelope_v2_state(network: Network) -> EnvelopeV2State {
    match envelope_v2(network) {
        None => EnvelopeV2State::Off,
        Some(verifier) => EnvelopeV2State::of(verifier.rollback().state()),
    }
}

/// What [`reset_unreadable_envelope_v2_state`] did.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum StateRepair {
    /// The unreadable state was removed.
    Removed,
    /// Nothing was removed: the network reads the version 1 envelope, or its state is not
    /// unreadable (readable, of the other network, or a storage that fails).
    Kept,
}

/// Why the anti-rollback state could not be repaired.
#[derive(Debug, thiserror::Error)]
#[non_exhaustive]
pub(crate) enum RepairError {
    /// The unreadable state (or its temporary file) could not be removed; the unreadable state
    /// is still in place, so the repair can be retried.
    #[error("the anti-rollback state could not be removed")]
    Remove(#[source] std::io::Error),
}

/// Why post-quantum settings were refused; nothing changed.
#[derive(Debug, thiserror::Error)]
#[non_exhaustive]
pub(crate) enum ConfigureError {
    /// The settings in force are set for the process (the base configuration is installed, or
    /// the sync engine reads them), and these differ (`IllegalStateException` in Kotlin).
    #[cfg_attr(not(feature = "slipstream"), allow(dead_code))]
    #[error("post-quantum settings: are set once per process once the configuration is installed")]
    SetOnce,
    /// A value breaks its rule (`IllegalArgumentException` in Kotlin); the text names the field
    /// and the rule, never a value.
    #[error(transparent)]
    Refused(#[from] Error),
}

/// Serializes the repairs of the anti-rollback state ([`reset_unreadable_envelope_v2_state`]).
static STATE_REPAIR: Mutex<()> = Mutex::new(());

/// Removes `network`'s anti-rollback state file when, and only when, the state stored there is
/// unreadable ([`EnvelopeV2State::Unreadable`]): [`StateRepair::Removed`], else
/// [`StateRepair::Kept`]. A readable state is never
/// removed (that would let an older envelope back in), nor one of the other network, nor a storage
/// that fails. Removing it also drops what the state recorded (the accepted position, the signed
/// floor, the revocation floor, the time floor): the release's compiled floors apply alone until
/// the next envelope is accepted. The network's key is forgotten and the record of the state's
/// failure cleared, so that its next request fetches the envelope afresh. The verifications the
/// failures used up are not given back: within the verifier's budget window
/// (`ENVELOPE_V2_VERIFICATION_WINDOW`) a fetch may still be refused for the budget. The file (and
/// a temporary file of an interrupted write) is removed through `files`.
///
/// Repairs are serialized, and no writer replaces an unreadable state (only this removal does), so
/// the state cannot become readable between the check and the removal.
pub(crate) fn reset_unreadable_envelope_v2_state(
    files: &dyn crate::ohttp_state_files::StateFiles,
    network: Network,
) -> Result<StateRepair, RepairError> {
    let _repair = STATE_REPAIR.lock().unwrap_or_else(PoisonError::into_inner);
    let Some((dir, verifier, state_failure)) =
        ENVELOPE_V2.read().unwrap_or_else(PoisonError::into_inner)[slot(network)]
            .as_ref()
            .map(|s| {
                (
                    s.dir.clone(),
                    Arc::clone(&s.verifier),
                    Arc::clone(&s.state_failure),
                )
            })
    else {
        return Ok(StateRepair::Kept);
    };
    if EnvelopeV2State::of(verifier.rollback().state()) != EnvelopeV2State::Unreadable {
        return Ok(StateRepair::Kept);
    }
    let path = rollback_state_path(&dir, network);
    let mut tmp = path.clone().into_os_string();
    tmp.push(".tmp");
    // The temporary file first: while the state is unreadable no writer reaches its
    // compare-and-swap, so a `.tmp` can only be stale, and a failure here leaves the unreadable
    // state in place for a retry.
    for file in [PathBuf::from(tmp), path] {
        files.remove_file(&file).map_err(RepairError::Remove)?;
    }
    *state_failure
        .0
        .lock()
        .unwrap_or_else(PoisonError::into_inner) = None;
    // The key only while the settings are still the ones the check was made under.
    let current = envelope_v2(network).is_some_and(|v| Arc::ptr_eq(&v, &verifier));
    if current {
        forget_key(network);
    }
    tracing::warn!(
        network = network.as_str(),
        "OHTTP version 2 anti-rollback state was unreadable and is removed; the compiled floors apply until the next envelope"
    );
    Ok(StateRepair::Removed)
}

/// Whether the post-quantum settings in force are exactly `state_dir`, `mainnet` and `testnet`
/// (the networks with version 2 keys, in that state directory, with the same values).
#[cfg(feature = "slipstream")]
pub(crate) fn envelope_v2_settings_are(
    state_dir: Option<&Path>,
    mainnet: Option<&EnvelopeV2Values>,
    testnet: Option<&EnvelopeV2Values>,
) -> bool {
    let current = ENVELOPE_V2.read().unwrap_or_else(PoisonError::into_inner);
    let floors = FLOORS.read().unwrap_or_else(PoisonError::into_inner);
    [(Network::Mainnet, mainnet), (Network::Testnet, testnet)]
        .into_iter()
        .all(|(network, values)| {
            let wanted = state_dir.zip(values.filter(|v| v.keys.is_configured()));
            let held = current[slot(network)]
                .as_ref()
                .map(|s| (s.dir.as_path(), &s.values));
            let floor = values.map_or(PqFloor::None, |v| v.pq_floor);
            wanted == held && floors[slot(network)] == floor
        })
}

fn envelope_v2_any() -> bool {
    ENVELOPE_V2
        .read()
        .unwrap_or_else(PoisonError::into_inner)
        .iter()
        .any(Option::is_some)
}

/// A key out of a version 2 envelope.
pub(crate) struct EnvelopeV2Key {
    pub(crate) config: SuiteKeyConfig,
    pub(crate) floor: PqFloor,
    pub(crate) not_after: u64,
    /// Whether this envelope gave a version 2 relay weights object that was taken (or is the one
    /// held).
    pub(crate) weights_supplied: WeightsObject,
}

/// The last failure of a network's anti-rollback state and when it happened (Unix seconds),
/// until an envelope is accepted again. Kept with the network's verifier: the verifications
/// such failures use up are not given back, so the refusals that follow for the verification
/// budget, within the budget's window, are the state's failure too. The lock is held across an
/// acceptance, so that what is kept is the outcome of the latest one.
#[derive(Debug, Default)]
pub(crate) struct StateFailure(Mutex<Option<(RollbackError, u64)>>);

/// Why a version 2 envelope gave no key.
#[derive(Debug)]
#[non_exhaustive]
pub(crate) enum AcceptError {
    /// The anti-rollback state failed (it cannot be read, belongs to another network, or its
    /// storage fails or stays contended). This says nothing about the envelope, and no other
    /// source can do better: only the app can repair the state. Its text names the failure,
    /// never a value.
    State(RollbackError),
    /// The envelope, or what it offers, was refused.
    Refused(Error),
}

impl std::fmt::Display for AcceptError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::State(error) => write!(f, "{ENVELOPE_STATE_PREFIX}: {error}"),
            Self::Refused(error) => error.fmt(f),
        }
    }
}

impl std::error::Error for AcceptError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::State(error) => Some(error),
            Self::Refused(error) => Some(error),
        }
    }
}

impl From<Error> for AcceptError {
    fn from(error: Error) -> Self {
        Self::Refused(error)
    }
}

/// How the text of [`AcceptError::State`] begins.
pub(crate) const ENVELOPE_STATE_PREFIX: &str = "version 2 envelope state";

/// Whether `error` of an acceptance is the anti-rollback state's own failure, not a verdict on
/// the envelope.
fn is_state_failure(error: &RollbackError) -> bool {
    matches!(
        error,
        RollbackError::UnreadableState
            | RollbackError::OtherNetwork
            | RollbackError::Storage(_)
            | RollbackError::Contended
    )
}

/// Whether `error` is the verifier's refusal for having no verification left in its window: a
/// refusal that says nothing about the envelope.
fn is_budget_refusal(error: &Error) -> bool {
    matches!(error, Error::KeyConfig(detail) if detail.contains("verification budget"))
}

/// Accepts the version 2 envelope `body` at `now` (Unix seconds) with `verifier` (its state
/// persisted first; a failure of that state is [`AcceptError::State`], kept in `state`) and selects its key under the effective floor (the higher of the configured and the signed
/// one; `none` allows a classic key). With
/// `weights`, the network's configuration when it reads version 2 relay weights, the object the
/// envelope carries is taken (checked on its own; whatever the outcome, the key stands).
pub(crate) fn accept_envelope_v2(
    verifier: &EnvelopeV2Verifier,
    state: &StateFailure,
    body: &[u8],
    now: u64,
    selection: &KeySelection,
    weights: Option<&OhttpConfig>,
) -> Result<EnvelopeV2Key, AcceptError> {
    let accepted = {
        let mut failure = state.0.lock().unwrap_or_else(PoisonError::into_inner);
        match verifier.accept(body, now) {
            Ok(accepted) => {
                *failure = None;
                accepted
            }
            Err(Error::Rollback(e)) if is_state_failure(&e) => {
                *failure = Some((e.clone(), now));
                return Err(AcceptError::State(e));
            }
            // The failed writes used the verifier's budget up: still the state's failure, while
            // the verifications of that failure are in the budget's window.
            Err(e) if is_budget_refusal(&e) => {
                return Err(match failure.as_ref() {
                    Some((error, at))
                        if now.saturating_sub(*at) < ENVELOPE_V2_VERIFICATION_WINDOW.as_secs() =>
                    {
                        AcceptError::State(error.clone())
                    }
                    _ => AcceptError::Refused(e),
                });
            }
            Err(e) => return Err(AcceptError::Refused(e)),
        }
    };
    let floor = accepted.floor();
    // Known from here on (before the relay weights object is taken, which may wait on its
    // file), whether or not this envelope's key is the one used; only while `verifier` is still
    // the network's (its settings may have been replaced during the fetch, and the floor of the
    // earlier ones must not land on the new ones).
    raise_signed_floor_under(verifier, floor);
    // Whether this envelope gave a valid relay weights object goes back with its key: a key
    // fetch that got none looks for the object alone elsewhere while one is due
    // (`ohttp_relay_sources`).
    let mut supplied = WeightsObject::NotSupplied;
    if let Some(config) = weights.filter(|c| c.relay_weights_pq_key().is_some()) {
        match config.take_relay_weights_v2_from_envelope_v2_for(verifier.network(), &accepted, now)
        {
            Ok(_) => supplied = WeightsObject::Supplied,
            Err(RelayWeightsV2Refused::Absent) => {}
            Err(refused) => tracing::debug!(
                reason = %refused,
                "OHTTP relay weights object of the envelope not taken"
            ),
        }
    }
    let config = select_key(accepted.configs(), selection, floor)?;
    Ok(EnvelopeV2Key {
        config,
        floor,
        not_after: accepted.not_after(),
        weights_supplied: supplied,
    })
}

// --- The version 2 envelope in DNS --------------------------------------------------------------

/// The DoH query URL (JSON API) of the TXT record `name` at `resolver`, as the crate builds the
/// version 1 one (the resolver asked not to forward the client's subnet where it supports that).
fn doh_url_for_name(resolver: &str, name: &str) -> String {
    if resolver.contains("dns.google") {
        format!("{resolver}?name={name}&type=TXT&edns_client_subnet=0.0.0.0/0")
    } else {
        format!("{resolver}?name={name}&type=TXT")
    }
}

/// The DoH query URL of the version 2 manifest (`pq.<keys DNS name>`) at `resolver`.
pub(crate) fn dns_v2_manifest_url(keys_dns_name: &str, resolver: &str) -> String {
    doh_url_for_name(resolver, &envelope_v2_manifest_name(keys_dns_name))
}

/// The DoH query URLs at `resolver` of the parts the manifest in the DoH answer `manifest_body`
/// names, in index order.
pub(crate) fn dns_v2_part_urls(
    keys_dns_name: &str,
    resolver: &str,
    manifest_body: &[u8],
) -> Result<Vec<String>, Error> {
    let manifest = EnvelopeV2Manifest::from_doh_json(manifest_body, keys_dns_name)?;
    Ok(manifest
        .part_names()
        .iter()
        .map(|name| doh_url_for_name(resolver, name))
        .collect())
}

/// The version 2 envelope assembled from the DoH answers to the manifest and to its parts (in
/// index order): checked for integrity only; it is accepted through the network's verifier (the
/// same signatures, budget and anti-rollback state as one from the relay).
pub(crate) fn dns_v2_assemble(
    keys_dns_name: &str,
    manifest_body: &[u8],
    part_bodies: &[&[u8]],
) -> Result<Vec<u8>, Error> {
    EnvelopeV2Manifest::from_doh_json(manifest_body, keys_dns_name)?
        .assemble_from_doh_json(part_bodies)
}

// --- The sealing benchmark ---------------------------------------------------------------------

/// A hybrid public key (the known-answer vector `pkRm` of the suite), for the benchmark only.
#[cfg(any(test, debug_assertions, feature = "android-test-fixtures"))]
const BENCH_HYBRID_PUBLIC_KEY: &str = include_str!("fixtures/ohttp_pq_bench_hybrid_pk.hex");
/// A classic X25519 public key (RFC 9180 A.1 `pkRm`), for the benchmark only.
#[cfg(any(test, debug_assertions, feature = "android-test-fixtures"))]
const BENCH_CLASSIC_PUBLIC_KEY: &str =
    "3948cfe0ad1ddb695d780e59077195da6c56506b207329794b4f7bd5f4b7c35e";

/// The benchmark's keys: classic and hybrid.
#[cfg(any(test, debug_assertions, feature = "android-test-fixtures"))]
fn bench_keys() -> Result<(SuiteKeyConfig, SuiteKeyConfig), Error> {
    let bad = || Error::Setup {
        what: "benchmark key",
        rule: "must be a valid public key",
    };
    let mut classic = vec![1u8];
    classic.extend(hex::decode(BENCH_CLASSIC_PUBLIC_KEY.trim()).map_err(|_| bad())?);
    let mut hybrid = 0x0051u16.to_be_bytes().to_vec();
    hybrid.push(2);
    hybrid.extend(hex::decode(BENCH_HYBRID_PUBLIC_KEY.trim()).map_err(|_| bad())?);
    Ok((
        SuiteKeyConfig::from_bytes(&classic).ok_or_else(bad)?,
        SuiteKeyConfig::from_bytes(&hybrid).ok_or_else(bad)?,
    ))
}

/// The time to seal one request, in nanoseconds, median and 95th percentile of each:
/// `[classic inline p50, p95, hybrid inline p50, p95, hybrid pooled (the sealing of a prepared
/// context) p50, p95, hybrid preparation p50, p95]`, over `iterations` sealings of a 2 KiB
/// request (the smallest size class) each. Uses keys of its own and contexts of its own: the
/// pool and the network keys are not touched. For measurements on real devices (debug and test
/// builds).
#[cfg(any(test, debug_assertions, feature = "android-test-fixtures"))]
pub(crate) fn seal_benchmark(iterations: usize) -> Result<[u64; 8], Error> {
    let iterations = iterations.clamp(1, 10_000);
    let (classic, hybrid) = bench_keys()?;
    let request = vec![0x41u8; 2048];
    let time = |f: &mut dyn FnMut() -> Result<(), Error>| -> Result<Vec<u64>, Error> {
        let mut samples = Vec::with_capacity(iterations);
        for _ in 0..iterations {
            let start = Instant::now();
            f()?;
            samples.push(u64::try_from(start.elapsed().as_nanos()).unwrap_or(u64::MAX));
        }
        Ok(samples)
    };
    let classic_inline = time(&mut || {
        encapsulate_chunked_request_checked(&classic, PqFloor::None, &mut SuitePin::new(), &request)
            .map(drop)
    })?;
    let hybrid_inline = time(&mut || {
        encapsulate_chunked_request_checked(&hybrid, PqFloor::Pq1, &mut SuitePin::new(), &request)
            .map(drop)
    })?;
    let mut prepared = Vec::with_capacity(iterations);
    let prepare = time(&mut || {
        prepared.push(prepare_chunked_request_for(&hybrid)?);
        Ok(())
    })?;
    let mut contexts = prepared.into_iter();
    let pooled = time(&mut || {
        let context = contexts
            .next()
            .ok_or(Error::Seal("no prepared context".into()))?;
        context
            .seal_for(&hybrid, PqFloor::Pq1, &mut SuitePin::new(), &request)
            .map(drop)
    })?;
    let (a, b) = percentiles(classic_inline);
    let (c, d) = percentiles(hybrid_inline);
    let (e, f) = percentiles(pooled);
    let (g, h) = percentiles(prepare);
    Ok([a, b, c, d, e, f, g, h])
}

/// Median and 95th percentile (nearest rank).
#[cfg(any(test, debug_assertions, feature = "android-test-fixtures"))]
fn percentiles(mut samples: Vec<u64>) -> (u64, u64) {
    samples.sort_unstable();
    let at = |p: usize| samples[((samples.len() * p).div_ceil(100)).saturating_sub(1)];
    (at(50), at(95))
}

#[cfg(test)]
pub(crate) mod tests {
    use std::sync::Arc;
    use std::time::{Duration, SystemTime, UNIX_EPOCH};

    use zodl_ohttp_client::{
        AntiRollback, CasOutcome, CompiledFloors, Error, FileRollbackStorage, KeyConfig,
        KeySelection, Network, PqFloor, RollbackError, RollbackStorage, Suite, SuiteKeyConfig,
        SuitePin, encapsulate_chunked_request_checked,
    };
    use zodl_ohttp_gateway::hpke::{HYBRID_KEY_TAG, KeyState};
    use zodl_ohttp_gateway::ohttp_chunked::open_chunked_request;
    use zodl_ohttp_gateway::signing_v2::{EnvelopeV2Signer, Settings};

    use super::*;

    const HYBRID: Suite = Suite::MlKem1024P384HkdfSha384Aes256Gcm;
    const CLASSIC: Suite = Suite::X25519HkdfSha256Aes128Gcm;

    /// A gateway's keys: a classic key of id 1 (private key `classic` repeated) and a hybrid key
    /// of id 9 (seed `hybrid` repeated).
    fn key_state(classic: &str, hybrid: &str) -> KeyState {
        KeyState::from_keys(
            &[
                (1, classic.repeat(32)),
                (9, format!("{HYBRID_KEY_TAG}:{}", hybrid.repeat(32))),
            ],
            &[],
        )
        .unwrap()
    }

    fn classic_only(classic: &str) -> KeyState {
        KeyState::from_keys(&[(1, classic.repeat(32))], &[]).unwrap()
    }

    fn hybrid_config(ks: &KeyState) -> SuiteKeyConfig {
        select_key(
            &ks.public_config_all(),
            &KeySelection::LIBRARY,
            PqFloor::None,
        )
        .unwrap()
    }

    fn now() -> u64 {
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_secs()
    }

    pub(crate) fn temp_dir(name: &str) -> PathBuf {
        let dir =
            std::env::temp_dir().join(format!("ohttp-pq-{}-{name}-{}", std::process::id(), now()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn a_pin_crosses_the_boundary_as_a_kem_id() {
        let pin = |kem_id: u16| SuiteCode::from_kem_id(kem_id).pin();
        assert_eq!(SuiteCode::UNPINNED.pin().unwrap().suite(), None);
        assert_eq!(pin(0x0020).unwrap().suite(), Some(CLASSIC));
        assert_eq!(pin(0x0051).unwrap().suite(), Some(HYBRID));
        assert_eq!(SuiteCode::of(HYBRID).kem_id(), 0x0051);
        assert!(matches!(pin(0x0010), Err(Error::Setup { .. })));
    }

    #[test]
    fn a_document_without_a_hybrid_key_is_read_as_before() {
        let doc = classic_only("5a").public_config_all();
        let config = select_key(&doc, &KeySelection::LIBRARY, PqFloor::None).unwrap();
        let before = KeyConfig::select_with(&doc, &KeySelection::LIBRARY).unwrap();
        assert_eq!(config.suite(), CLASSIC);
        // The same 33 bytes the classic path cached before.
        assert_eq!(config.to_bytes(), before.to_bytes().to_vec());
        // Under `pq1` such a document is refused, never read as classic.
        assert!(matches!(
            select_key(&doc, &KeySelection::LIBRARY, PqFloor::Pq1),
            Err(Error::KeyConfig(_))
        ));
    }

    #[test]
    fn a_document_with_a_hybrid_key_selects_it() {
        let config = hybrid_config(&key_state("5a", "b2"));
        assert_eq!(config.suite(), HYBRID);
        assert_eq!(config.key_id(), 9);
        let bytes = config.to_bytes();
        assert_eq!(bytes.len(), zodl_ohttp_client::HYBRID_KEY_BYTES);
        assert_eq!(SuiteKeyConfig::from_bytes(&bytes), Some(config));
    }

    #[test]
    fn the_classic_path_keeps_the_floor_and_the_pin() {
        let mut pin = SuitePin::new();
        admit_classic(PqFloor::None, &mut pin).unwrap();
        assert_eq!(pin.suite(), Some(CLASSIC));
        assert!(admit_classic(PqFloor::Pq1, &mut SuitePin::new()).is_err());
        let mut hybrid_pinned = SuitePin::from_suite(Some(HYBRID));
        assert!(admit_classic(PqFloor::None, &mut hybrid_pinned).is_err());
    }

    #[test]
    fn a_filled_pool_hits_and_an_empty_one_misses() {
        let pool = SenderPool::new(&SystemPoolHost, 4, Duration::from_secs(60));
        let ks = key_state("5a", "b3");
        let config = hybrid_config(&ks);
        assert!(pool.take(&config).is_none());
        assert_eq!(pool.stats().misses, 1);

        assert_eq!(pool.install(Network::Testnet, &config), PoolBucket::Hybrid);
        assert_eq!(pool.fill(), 4);
        assert_eq!(pool.stats().ready, 4);
        // Full: nothing more to prepare.
        assert_eq!(pool.fill(), 0);

        for _ in 0..4 {
            let prepared = pool.take(&config).expect("a hit");
            assert_eq!(prepared.suite(), HYBRID);
        }
        assert!(pool.take(&config).is_none());
        let stats = pool.stats();
        assert_eq!((stats.hits, stats.misses, stats.ready), (4, 2, 0));
        assert_eq!(stats.prepared, 4);
    }

    #[test]
    fn a_key_change_discards_the_contexts() {
        let pool = SenderPool::new(&SystemPoolHost, 3, Duration::from_secs(60));
        let old = hybrid_config(&key_state("5a", "b4"));
        let new = hybrid_config(&key_state("5a", "b5"));
        pool.install(Network::Mainnet, &old);
        pool.fill();
        assert_eq!(pool.install(Network::Mainnet, &new), PoolBucket::Hybrid);
        assert_eq!(pool.stats().discarded, 3);
        assert!(pool.take(&old).is_none());
        pool.fill();
        let prepared = pool.take(&new).unwrap();
        assert!(prepared.is_for(&new) && !prepared.is_for(&old));
        // The same key again keeps the contexts.
        assert_eq!(pool.install(Network::Mainnet, &new), PoolBucket::Hybrid);
        assert_eq!(pool.stats().ready, 2);
        // A classic key has no bucket: the hybrid contexts go.
        let classic = select_key(
            &classic_only("5a").public_config_all(),
            &KeySelection::LIBRARY,
            PqFloor::None,
        )
        .unwrap();
        assert_eq!(pool.install(Network::Mainnet, &classic), PoolBucket::None);
        assert_eq!(pool.stats().ready, 0);
        assert_eq!(pool.fill(), 0);
    }

    #[test]
    fn a_context_of_an_earlier_key_is_never_added() {
        let pool = SenderPool::new(&SystemPoolHost, 2, Duration::from_secs(60));
        let old = hybrid_config(&key_state("5a", "b6"));
        let new = hybrid_config(&key_state("5a", "b7"));
        pool.install(Network::Testnet, &old);
        let (index, epoch, _, _) = pool.wanted().remove(0);
        let stale = prepare_chunked_request_for(&old).unwrap();
        pool.install(Network::Testnet, &new);
        pool.put(index, epoch, 0, stale);
        assert_eq!(pool.stats().ready, 0);
        assert_eq!(pool.stats().discarded, 1);
    }

    #[test]
    fn contexts_expire() {
        let pool = SenderPool::new(&SystemPoolHost, 2, Duration::from_millis(20));
        let config = hybrid_config(&key_state("5a", "b8"));
        pool.install(Network::Testnet, &config);
        pool.fill();
        std::thread::sleep(Duration::from_millis(60));
        assert!(pool.take(&config).is_none());
        let stats = pool.stats();
        assert_eq!((stats.expired, stats.hits, stats.misses), (2, 0, 1));
        // A refill replaces them.
        assert_eq!(pool.fill(), 2);
    }

    #[test]
    fn clear_drops_every_context_and_keeps_the_key() {
        let pool = SenderPool::new(&SystemPoolHost, 2, Duration::from_secs(60));
        let config = hybrid_config(&key_state("5a", "b9"));
        pool.install(Network::Testnet, &config);
        pool.fill();
        pool.clear();
        assert_eq!(pool.stats().ready, 0);
        assert_eq!(pool.fill(), 2);
    }

    #[test]
    fn pooled_and_inline_sealings_open_at_the_gateway() {
        static LOCAL: SenderPool = SenderPool::new(&SystemPoolHost, 2, Duration::from_secs(60));
        let ks = key_state("5a", "ba");
        let config = hybrid_config(&ks);
        let request = b"a binary http request".to_vec();

        // Empty: inline.
        let mut pin = SuitePin::new();
        let (sealed, _) = seal_with(&LOCAL, &config, PqFloor::Pq1, &mut pin, &request).unwrap();
        assert_eq!(pin.suite(), Some(HYBRID));
        assert_eq!(
            open_chunked_request(&sealed, &ks).unwrap().plaintext,
            request
        );

        // Filled: pooled.
        LOCAL.install(Network::Testnet, &config);
        LOCAL.fill();
        let hits = LOCAL.stats().hits;
        let mut pin = SuitePin::new();
        let (sealed, _) = seal_with(&LOCAL, &config, PqFloor::Pq1, &mut pin, &request).unwrap();
        assert_eq!(LOCAL.stats().hits, hits + 1);
        assert_eq!(
            open_chunked_request(&sealed, &ks).unwrap().plaintext,
            request
        );

        // A request pinned to the classic suite is never sealed hybrid, pooled or not.
        let mut classic_pin = SuitePin::from_suite(Some(CLASSIC));
        assert!(seal_with(&LOCAL, &config, PqFloor::None, &mut classic_pin, &request).is_err());
        assert!(
            encapsulate_chunked_request_checked(&config, PqFloor::None, &mut classic_pin, &request)
                .is_err()
        );
    }

    #[test]
    fn every_prepared_context_seals_one_request_the_gateway_opens() {
        let ks = key_state("5a", "bb");
        let config = hybrid_config(&ks);
        let pool = SenderPool::new(&SystemPoolHost, 3, Duration::from_secs(60));
        pool.install(Network::Mainnet, &config);
        pool.fill();
        let mut seen = std::collections::HashSet::new();
        while let Some(prepared) = pool.take(&config) {
            let (sealed, _) = prepared
                .seal_for(&config, PqFloor::Pq1, &mut SuitePin::new(), b"x")
                .unwrap();
            let opened = open_chunked_request(&sealed, &ks).unwrap();
            assert_eq!(opened.plaintext, b"x");
            // Each context has its own encapsulated key.
            assert!(seen.insert(opened.replay_id));
        }
        assert_eq!(seen.len(), 3);
    }

    // --- The version 2 envelope and its anti-rollback storage -----------------------------

    const ED_SEED: [u8; 32] = [0x31; 32];
    const SLH_SEEDS: [[u8; 32]; 3] = [[0x41; 32], [0x42; 32], [0x43; 32]];

    fn signing_keys(generation: u64) -> String {
        format!(
            "ed25519:{generation}:{}\nslh-dsa-sha2-256s:{generation}:{}\n",
            hex::encode(ED_SEED),
            hex::encode(SLH_SEEDS.concat())
        )
    }

    pub(crate) fn public_keys(generation: u64) -> SigningKeyPair {
        let ed = ed25519_dalek::SigningKey::from_bytes(&ED_SEED).verifying_key();
        let slh = slh_dsa::SigningKey::<slh_dsa::Sha2_256s>::slh_keygen_internal(
            &SLH_SEEDS[0],
            &SLH_SEEDS[1],
            &SLH_SEEDS[2],
        );
        SigningKeyPair {
            ed25519: format!("ed25519:{generation}:{}", hex::encode(ed.to_bytes())),
            slh_dsa: format!(
                "slh-dsa-sha2-256s:{generation}:{}",
                hex::encode(slh.as_ref().to_bytes().as_slice())
            ),
        }
    }

    fn signer(generation: u64, keyset: u64, ks: &KeyState) -> EnvelopeV2Signer {
        signer_for(Network::Testnet, generation, keyset, ks)
    }

    fn signer_for(
        network: Network,
        generation: u64,
        keyset: u64,
        ks: &KeyState,
    ) -> EnvelopeV2Signer {
        let public = public_keys(generation);
        let settings = Settings::new(
            &signing_keys(generation),
            &[&public.ed25519, &public.slh_dsa],
            keyset,
            0,
            "pq1",
            None,
        )
        .unwrap();
        EnvelopeV2Signer::new(network.as_str(), &settings, ks.public_config_all(), true).unwrap()
    }

    pub(crate) fn values(generation: u64) -> EnvelopeV2Values {
        EnvelopeV2Values {
            keys: SigningKeys::Current(public_keys(generation)),
            min_signing_generation: 0,
            pq_floor: PqFloor::Pq1,
            relay_weights_pq_key: None,
        }
    }

    #[test]
    fn an_accepted_envelope_raises_the_signed_floor_of_its_own_settings_only() {
        let _installed = crate::ohttp_config::lock_installed();
        let files = &crate::ohttp_state_files::SystemStateFiles;
        let ks = key_state("5a", "bc");
        let body = signer(1, 1, &ks).sign_at(now()).unwrap();
        configure_envelope_v2(files, Some(&temp_dir("floor-own")), None, Some(&values(1))).unwrap();
        let at = slot(Network::Testnet);
        assert_eq!(signed_floor_at(at), PqFloor::None);
        // A verifier that is not the network's (settings replaced during a fetch): no floor.
        let other = verifier_of(Network::Testnet, &temp_dir("floor-other"), &values(1)).unwrap();
        let key = accept_envelope_v2(
            &other,
            &StateFailure::default(),
            &body,
            now(),
            &KeySelection::LIBRARY,
            None,
        )
        .unwrap();
        assert_eq!(key.floor, PqFloor::Pq1);
        assert_eq!(signed_floor_at(at), PqFloor::None);
        // The network's own verifier: the floor of the envelope is kept.
        let own = envelope_v2(Network::Testnet).unwrap();
        accept_envelope_v2(
            &own,
            &StateFailure::default(),
            &body,
            now(),
            &KeySelection::LIBRARY,
            None,
        )
        .unwrap();
        assert_eq!(signed_floor_at(at), PqFloor::Pq1);
        // New settings start without it.
        configure_envelope_v2(files, None, None, None).unwrap();
        assert_eq!(signed_floor_at(at), PqFloor::None);
    }

    #[test]
    fn a_version_2_envelope_gives_the_hybrid_key_under_pq1() {
        let dir = temp_dir("accept");
        let ks = key_state("5a", "bc");
        let body = signer(1, 1, &ks).sign_at(now()).unwrap();
        let verifier = verifier_of(Network::Testnet, &dir, &values(1)).unwrap();
        let key = accept_envelope_v2(
            &verifier,
            &StateFailure::default(),
            &body,
            now(),
            &KeySelection::LIBRARY,
            None,
        )
        .unwrap();
        assert_eq!(key.config, hybrid_config(&ks));
        assert_eq!(key.floor, PqFloor::Pq1);
        assert!(key.not_after > now());
        // Persisted before the key was handed out.
        assert!(rollback_state_path(&dir, Network::Testnet).exists());
        // A version 1 envelope (JSON) is refused.
        assert!(
            accept_envelope_v2(
                &verifier,
                &StateFailure::default(),
                br#"{"v":1}"#,
                now(),
                &KeySelection::LIBRARY,
                None
            )
            .is_err()
        );
        // A key pair of another generation does not verify it.
        let other = verifier_of(Network::Testnet, &temp_dir("other"), &values(2)).unwrap();
        assert!(
            accept_envelope_v2(
                &other,
                &StateFailure::default(),
                &body,
                now(),
                &KeySelection::LIBRARY,
                None
            )
            .is_err()
        );
    }

    #[test]
    fn a_version_2_envelope_of_policy_version_2_is_accepted() {
        // Policy version 2: the envelope carries a version 2 relay weights object, covered by
        // its signatures and not read here; the key configuration is taken as under policy 1.
        let dir = temp_dir("policy2");
        let ks = key_state("5a", "c0");
        let body = signer(1, 1, &ks)
            .sign_at_with(now(), b"relay weights object")
            .unwrap();
        let verifier = verifier_of(Network::Testnet, &dir, &values(1)).unwrap();
        let key = accept_envelope_v2(
            &verifier,
            &StateFailure::default(),
            &body,
            now(),
            &KeySelection::LIBRARY,
            None,
        )
        .unwrap();
        assert_eq!(key.config, hybrid_config(&ks));
        assert_eq!(key.floor, PqFloor::Pq1);
    }

    #[test]
    fn the_state_survives_a_restart_and_refuses_a_rollback() {
        let dir = temp_dir("rollback");
        let ks = key_state("5a", "bd");
        let newer = signer(1, 2, &ks).sign_at(now()).unwrap();
        let older = signer(1, 1, &ks).sign_at(now()).unwrap();
        let first = verifier_of(Network::Testnet, &dir, &values(1)).unwrap();
        accept_envelope_v2(
            &first,
            &StateFailure::default(),
            &newer,
            now(),
            &KeySelection::LIBRARY,
            None,
        )
        .unwrap();
        // A new process: the state is read back from the file.
        let restarted = verifier_of(Network::Testnet, &dir, &values(1)).unwrap();
        let refused = accept_envelope_v2(
            &restarted,
            &StateFailure::default(),
            &older,
            now(),
            &KeySelection::LIBRARY,
            None,
        );
        assert!(matches!(
            refused,
            Err(AcceptError::Refused(Error::Rollback(
                RollbackError::Rollback
            )))
        ));
        assert_eq!(
            restarted.rollback().state().unwrap().position(),
            Some((1, 2))
        );
    }

    #[test]
    fn the_storage_is_a_compare_and_swap() {
        let dir = temp_dir("cas");
        let path = rollback_state_path(&dir, Network::Testnet);
        let ks = key_state("5a", "be");
        let body = signer(1, 1, &ks).sign_at(now()).unwrap();
        let verifier = verifier_of(Network::Testnet, &dir, &values(1)).unwrap();
        accept_envelope_v2(
            &verifier,
            &StateFailure::default(),
            &body,
            now(),
            &KeySelection::LIBRARY,
            None,
        )
        .unwrap();
        let written = std::fs::read(&path).unwrap();
        let version = zodl_ohttp_client::rollback_blob_version(&written);
        assert_eq!(version, 1);

        // Two handles on the same file, as two processes would hold.
        let a = FileRollbackStorage::new(&path);
        let b = FileRollbackStorage::new(&path);
        assert_eq!(a.load().unwrap().as_deref(), Some(written.as_slice()));
        // A writer that loaded nothing (version 0) loses against the stored version 1.
        assert_eq!(b.compare_and_swap(0, b"x").unwrap(), CasOutcome::Conflict);
        assert_eq!(std::fs::read(&path).unwrap(), written);
        assert_eq!(a.confirm(version).unwrap(), CasOutcome::Written);
        assert_eq!(a.confirm(version + 1).unwrap(), CasOutcome::Conflict);
        // The expected version wins and is durable.
        assert_eq!(
            a.compare_and_swap(version, &written).unwrap(),
            CasOutcome::Written
        );
        // A damaged state is refused, never read as no state.
        std::fs::write(&path, b"damaged").unwrap();
        let rollback = AntiRollback::new(
            Network::Testnet,
            CompiledFloors::new(PqFloor::Pq1, 0),
            Box::new(FileRollbackStorage::new(&path)),
        );
        assert!(matches!(
            rollback.state(),
            Err(RollbackError::UnreadableState)
        ));
        let _ = Arc::new(rollback);
    }

    #[test]
    fn the_envelope_settings_are_checked() {
        let _installed = crate::ohttp_config::lock_installed();
        let dir = temp_dir("settings");
        let mut none = values(1);
        none.keys = SigningKeys::None;
        assert!(verifier_of(Network::Testnet, &dir, &none).is_err());
        let mut swapped = values(1);
        let pair = public_keys(1);
        swapped.keys = SigningKeys::Current(SigningKeyPair {
            ed25519: pair.slh_dsa,
            slh_dsa: pair.ed25519,
        });
        assert!(verifier_of(Network::Testnet, &dir, &swapped).is_err());
        let mut two = values(1);
        two.keys = SigningKeys::CurrentAndNext(public_keys(1), public_keys(2));
        // Two pairs of the same seeds repeat keys: refused.
        assert!(verifier_of(Network::Testnet, &dir, &two).is_err());
        // Off (no directory) changes nothing for either network.
        configure_envelope_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            None,
            None,
            None,
        )
        .unwrap();
        assert!(envelope_v2(Network::Mainnet).is_none());
        assert!(envelope_v2(Network::Testnet).is_none());
    }

    #[test]
    fn the_refill_threads_follow_the_cores() {
        for (cores, threads) in [
            (1, 1),
            (2, 1),
            (3, 2),
            (4, 2),
            (5, 4),
            (6, 4),
            (8, 4),
            (16, 4),
        ] {
            assert_eq!(refill_threads_for(cores), threads, "{cores} cores");
        }
    }

    /// Waits until `pool` holds `ready` contexts (the background refill), at most 30 s.
    fn wait_ready(pool: &SenderPool, ready: u64) {
        let start = std::time::Instant::now();
        while pool.stats().ready != ready {
            assert!(
                start.elapsed() < Duration::from_secs(30),
                "the pool never reached {ready}"
            );
            std::thread::sleep(Duration::from_millis(20));
        }
    }

    #[test]
    fn the_pool_fills_once_warm_and_refills_after_a_context_is_used() {
        static WARM: SenderPool = SenderPool::new(&SystemPoolHost, 3, Duration::from_secs(60));
        let config = hybrid_config_for_warm_test();
        WARM.install(Network::Testnet, &config);
        WARM.fill();
        // Not warm: a used context is not replaced.
        seal_with(&WARM, &config, PqFloor::Pq1, &mut SuitePin::new(), b"x").unwrap();
        std::thread::sleep(Duration::from_millis(200));
        assert_eq!(WARM.stats().ready, 2);
        // Warm: filled to the target, and refilled after each use.
        WARM.warm();
        assert!(WARM.is_warm());
        wait_ready(&WARM, 3);
        seal_with(&WARM, &config, PqFloor::Pq1, &mut SuitePin::new(), b"x").unwrap();
        wait_ready(&WARM, 3);
        // An idle pool prepares nothing more: the count stays where it is.
        let prepared = WARM.stats().prepared;
        std::thread::sleep(Duration::from_millis(200));
        assert_eq!(WARM.stats().prepared, prepared);
        // Cleared (the app went to the background): empty and no longer warm.
        WARM.clear();
        assert!(!WARM.is_warm());
        assert_eq!(WARM.stats().ready, 0);
    }

    #[test]
    fn pq1_is_refused_without_the_version_2_envelope() {
        let _installed = crate::ohttp_config::lock_installed();
        let floor_only = EnvelopeV2Values {
            pq_floor: PqFloor::Pq1,
            ..EnvelopeV2Values::default()
        };
        assert!(matches!(
            configure_envelope_v2(
                &crate::ohttp_state_files::SystemStateFiles,
                None,
                None,
                Some(&floor_only)
            ),
            Err(Error::Setup {
                what: "pq_floor",
                ..
            })
        ));
        assert!(matches!(
            configure_envelope_v2(
                &crate::ohttp_state_files::SystemStateFiles,
                Some(&temp_dir("floor")),
                Some(&floor_only),
                None
            ),
            Err(Error::Setup {
                what: "pq_floor",
                ..
            })
        ));
        // Nothing was installed.
        assert_eq!(pq_floor(Network::Mainnet), PqFloor::None);
        assert_eq!(pq_floor(Network::Testnet), PqFloor::None);
    }

    /// A DoH JSON answer carrying the TXT `value` for `record`.
    fn doh_answer(record: &str, value: &str) -> Vec<u8> {
        let data: Vec<String> = value
            .as_bytes()
            .chunks(255)
            .map(|c| format!("\"{}\"", std::str::from_utf8(c).unwrap()))
            .collect();
        format!(
            r#"{{"Status":0,"Answer":[{{"name":"{record}.","type":16,"data":"{}"}}]}}"#,
            data.join(" ").replace('"', "\\\"")
        )
        .into_bytes()
    }

    /// The DoH answers that publish `envelope` in DNS under `keys_name`: the manifest, then the
    /// parts, for the resolver `resolver`; and the part URLs the client asks for.
    fn dns_publication(
        envelope: &[u8],
        keys_name: &str,
        resolver: &str,
    ) -> (Vec<u8>, Vec<String>, Vec<Vec<u8>>) {
        use base64::Engine as _;
        use sha2::Digest as _;
        let text = base64::engine::general_purpose::STANDARD.encode(envelope);
        let chunks: Vec<&str> = text
            .as_bytes()
            .chunks(zodl_ohttp_client::ENVELOPE_V2_DNS_MAX_PART_CHARS)
            .map(|c| std::str::from_utf8(c).unwrap())
            .collect();
        let n = chunks.len();
        let g = hex::encode(sha2::Sha256::digest(text.as_bytes()));
        let manifest = doh_answer(
            &format!("pq.{keys_name}"),
            &format!("v=2;g={g};n={n};l={}", text.len()),
        );
        let urls = dns_v2_part_urls(keys_name, resolver, &manifest).unwrap();
        let parts = (0..n)
            .map(|i| {
                doh_answer(
                    &format!("p{i}.{}.{keys_name}", &g[..32]),
                    &format!("{i}/{n}:{}", chunks[i]),
                )
            })
            .collect();
        (manifest, urls, parts)
    }

    fn hybrid_config_for_warm_test() -> SuiteKeyConfig {
        hybrid_config(&key_state("5a", "bf"))
    }

    #[test]
    fn a_version_2_envelope_from_dns_is_accepted_like_one_from_the_relay() {
        let ks = key_state("5a", "c1");
        let body = signer(1, 1, &ks).sign_at(now()).unwrap();
        let keys_name = "testnet.ohttp-keys.example";
        let resolver = "https://dns.google/resolve";
        assert_eq!(
            dns_v2_manifest_url(keys_name, resolver),
            format!("{resolver}?name=pq.{keys_name}&type=TXT&edns_client_subnet=0.0.0.0/0")
        );
        let (manifest, urls, parts) = dns_publication(&body, keys_name, resolver);
        assert_eq!(urls.len(), parts.len());
        assert!(
            urls.iter()
                .all(|u| u.starts_with(resolver) && u.contains(keys_name))
        );
        let refs: Vec<&[u8]> = parts.iter().map(Vec::as_slice).collect();
        let assembled = dns_v2_assemble(keys_name, &manifest, &refs).unwrap();
        assert_eq!(assembled, body);
        let verifier = verifier_of(Network::Testnet, &temp_dir("dns"), &values(1)).unwrap();
        let key = accept_envelope_v2(
            &verifier,
            &StateFailure::default(),
            &assembled,
            now(),
            &KeySelection::LIBRARY,
            None,
        )
        .unwrap();
        assert_eq!(key.config, hybrid_config(&ks));
        // A part missing or out of order is refused.
        assert!(dns_v2_assemble(keys_name, &manifest, &refs[1..]).is_err());
        if refs.len() > 1 {
            let mut swapped = refs.clone();
            swapped.swap(0, 1);
            assert!(dns_v2_assemble(keys_name, &manifest, &swapped).is_err());
        }
    }

    #[test]
    fn the_app_configuration_names_are_read() {
        let ed = format!("ed25519:1:{}", "ab".repeat(32));
        let pq = format!("slh-dsa-sha2-256s:1:{}", "cd".repeat(64));
        let relay = format!("ml-dsa-87:3:{}", "ef".repeat(2592));
        let v = EnvelopeV2Values::from_config(&ed, &pq, "", "", 2, "pq1", &relay).unwrap();
        let pair = SigningKeyPair {
            ed25519: ed.clone(),
            slh_dsa: pq.clone(),
        };
        assert_eq!(v.keys, SigningKeys::Current(pair.clone()));
        assert_eq!((v.min_signing_generation, v.pq_floor), (2, PqFloor::Pq1));
        assert_eq!(v.relay_weights_pq_key.as_deref(), Some(relay.as_str()));
        let off = EnvelopeV2Values::from_config("", "", "", "", 0, "", "").unwrap();
        assert!(!off.keys.is_configured() && off.pq_floor == PqFloor::None);
        // A half pair, a successor without a current pair, another floor, a bad relay key.
        assert!(EnvelopeV2Values::from_config(&ed, "", "", "", 0, "", "").is_err());
        assert!(EnvelopeV2Values::from_config("", "", &ed, &pq, 0, "", "").is_err());
        assert!(EnvelopeV2Values::from_config("", "", "", "", 0, "pq2", "").is_err());
        // Generations start at 1: a relay weights key of generation 0 is left out too.
        let zero = format!("ml-dsa-87:0:{}", "ef".repeat(2592));
        let zero = EnvelopeV2Values::from_config("", "", "", "", 0, "", &zero).unwrap();
        assert_eq!(zero.relay_weights_pq_key, None);
        // A malformed relay weights key is left out, never a configuration error.
        let malformed =
            EnvelopeV2Values::from_config("", "", "", "", 0, "", "ml-dsa-87:1:00").unwrap();
        assert_eq!(malformed.relay_weights_pq_key, None);
        // The floor and the keys are normalised (trimmed, either case).
        let upper = EnvelopeV2Values::from_config(
            &format!(
                " {} ",
                ed.to_ascii_uppercase().replace("ED25519", "ed25519")
            ),
            &pq,
            "",
            "",
            0,
            " PQ1 ",
            &format!(
                " {} ",
                relay.to_ascii_uppercase().replace("ML-DSA-87", "ml-dsa-87")
            ),
        )
        .unwrap();
        assert_eq!(upper.pq_floor, PqFloor::Pq1);
        assert_eq!(upper.keys, SigningKeys::Current(pair.clone()));
        assert_eq!(upper.relay_weights_pq_key.as_deref(), Some(relay.as_str()));
        let both = EnvelopeV2Values::from_config(&ed, &pq, &ed, &pq, 0, "none", "").unwrap();
        assert_eq!(both.keys, SigningKeys::CurrentAndNext(pair.clone(), pair));
    }

    #[test]
    fn partial_or_inconsistent_settings_are_refused_and_install_nothing() {
        let _installed = crate::ohttp_config::lock_installed();
        configure_envelope_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            None,
            None,
            None,
        )
        .unwrap();
        let refused = |dir: Option<&Path>, v: &EnvelopeV2Values| match configure_envelope_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            dir,
            None,
            Some(v),
        ) {
            Err(Error::Setup { what, .. }) => what,
            other => panic!("expected a refusal, got {other:?}"),
        };
        // Version 2 keys without the state directory (no silent version 1).
        assert_eq!(refused(None, &values(1)), "envelope_v2_state_directory");
        // An empty or relative directory.
        assert_eq!(
            refused(Some(Path::new("")), &values(1)),
            "envelope_v2_state_directory"
        );
        assert_eq!(
            refused(Some(Path::new("relative/dir")), &values(1)),
            "envelope_v2_state_directory"
        );
        // A minimum signing generation without keys, or above the configured ones.
        let generation_only = EnvelopeV2Values {
            min_signing_generation: 1,
            ..EnvelopeV2Values::default()
        };
        assert_eq!(
            refused(Some(&temp_dir("partial")), &generation_only),
            "min_signing_generation"
        );
        let above = EnvelopeV2Values {
            min_signing_generation: 2,
            ..values(1)
        };
        assert_eq!(
            refused(Some(&temp_dir("partial")), &above),
            "min_signing_generation"
        );
        assert!(envelope_v2(Network::Testnet).is_none());
        // The highest configured generation itself is accepted.
        let at = EnvelopeV2Values {
            min_signing_generation: 1,
            ..values(1)
        };
        configure_envelope_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            Some(&temp_dir("partial-ok")),
            None,
            Some(&at),
        )
        .unwrap();
        assert!(envelope_v2(Network::Testnet).is_some());
        configure_envelope_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            None,
            None,
            None,
        )
        .unwrap();
    }

    #[test]
    fn the_same_settings_keep_the_verifier_and_a_change_forgets_the_key() {
        let _installed = crate::ohttp_config::lock_installed();
        let dir = temp_dir("reuse");
        configure_envelope_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            Some(&dir),
            None,
            Some(&values(1)),
        )
        .unwrap();
        let first = envelope_v2(Network::Testnet).unwrap();
        configure_envelope_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            Some(&dir),
            None,
            Some(&values(1)),
        )
        .unwrap();
        assert!(Arc::ptr_eq(&first, &envelope_v2(Network::Testnet).unwrap()));
        // A key verified for the network, then a change of its settings: the key is forgotten,
        // and a key no network verified is held to pq1 while version 2 is on.
        let config = hybrid_config(&key_state("5a", "c2"));
        register_key_at(config_epoch(), Network::Testnet, &config, PqFloor::Pq1);
        let classic = select_key(
            &classic_only("6a").public_config_all(),
            &KeySelection::LIBRARY,
            PqFloor::None,
        )
        .unwrap();
        register_key_at(config_epoch(), Network::Testnet, &classic, PqFloor::None);
        assert_eq!(floor_for(&classic, None), PqFloor::None);
        let changed = EnvelopeV2Values {
            min_signing_generation: 1,
            ..values(1)
        };
        configure_envelope_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            Some(&dir),
            None,
            Some(&changed),
        )
        .unwrap();
        assert!(!Arc::ptr_eq(
            &first,
            &envelope_v2(Network::Testnet).unwrap()
        ));
        assert_eq!(floor_for(&classic, None), PqFloor::Pq1);
        // Named for its network: testnet reads version 2, so its unregistered key stays at pq1;
        // mainnet does not and has no floor, so a key of mainnet is not held to testnet's.
        assert_eq!(floor_for(&classic, Some(Network::Testnet)), PqFloor::Pq1);
        assert_eq!(floor_for(&classic, Some(Network::Mainnet)), PqFloor::None);
        // A mainnet key verified under pq1 (a version 1 document with the hybrid key, the floor
        // configured): a key it replaced is held to that floor.
        register_key_at(config_epoch(), Network::Mainnet, &config, PqFloor::Pq1);
        assert_eq!(floor_for(&classic, Some(Network::Mainnet)), PqFloor::Pq1);
        forget_key(Network::Mainnet);
        // A floor that an envelope of the network signed since (accepted for another key, or
        // for its relay weights object alone) reaches the key in use.
        register_key_at(config_epoch(), Network::Mainnet, &classic, PqFloor::None);
        assert_eq!(floor_for(&classic, Some(Network::Mainnet)), PqFloor::None);
        raise_signed_floor(Network::Mainnet, PqFloor::Pq1);
        assert_eq!(floor_for(&classic, Some(Network::Mainnet)), PqFloor::Pq1);
        raise_signed_floor(Network::Mainnet, PqFloor::None);
        assert_eq!(floor_for(&classic, None), PqFloor::Pq1);
        // The same key registered for both networks: a sealing is held to the signed floor of
        // the network it names, and one that names none to the higher of the two.
        register_key_at(config_epoch(), Network::Testnet, &classic, PqFloor::None);
        assert_eq!(floor_for(&classic, Some(Network::Testnet)), PqFloor::None);
        assert_eq!(floor_for(&classic, Some(Network::Mainnet)), PqFloor::Pq1);
        assert_eq!(floor_for(&classic, None), PqFloor::Pq1);
        forget_key(Network::Testnet);
        // A key verified under settings that were replaced during its fetch is not registered.
        let before = config_epoch();
        configure_envelope_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            Some(&dir),
            None,
            Some(&values(1)),
        )
        .unwrap();
        let late = hybrid_config(&key_state("5a", "c9"));
        assert_eq!(
            register_key_at(before, Network::Mainnet, &late, PqFloor::None),
            Registration::Superseded
        );
        assert_eq!(floor_for(&late, None), PqFloor::Pq1);
        forget_key(Network::Mainnet);
        // Off: an unregistered key has no floor again.
        configure_envelope_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            None,
            None,
            None,
        )
        .unwrap();
        assert_eq!(floor_for(&classic, None), PqFloor::None);
    }

    #[test]
    fn floor_for_and_a_reconfiguration_never_deadlock() {
        let _installed = crate::ohttp_config::lock_installed();
        let dir = temp_dir("deadlock");
        let unregistered = hybrid_config(&key_state("5a", "c3"));
        let stop = AtomicBool::new(false);
        std::thread::scope(|scope| {
            scope.spawn(|| {
                while !stop.load(Ordering::Relaxed) {
                    let _ = floor_for(&unregistered, None);
                }
            });
            for i in 0..50 {
                let v = EnvelopeV2Values {
                    min_signing_generation: i % 2,
                    ..values(1)
                };
                configure_envelope_v2(
                    &crate::ohttp_state_files::SystemStateFiles,
                    Some(&dir),
                    None,
                    Some(&v),
                )
                .unwrap();
            }
            stop.store(true, Ordering::Relaxed);
        });
        configure_envelope_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            None,
            None,
            None,
        )
        .unwrap();
    }

    #[test]
    fn a_relay_weights_key_turns_version_2_relay_weights_on_only_with_the_envelope() {
        let _installed = crate::ohttp_config::lock_installed();
        let key = crate::ohttp_config::weights_v2_fixtures::ml_pub_config(0x71, 1);
        let with_key = EnvelopeV2Values {
            relay_weights_pq_key: Some(key.clone()),
            ..values(1)
        };
        // With the envelope on: accepted (the key goes to the installed configuration).
        configure_envelope_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            Some(&temp_dir("weights-on")),
            None,
            Some(&with_key),
        )
        .unwrap();
        // Without the version 2 keys: no error, version 1 relay weights.
        let key_only = EnvelopeV2Values {
            relay_weights_pq_key: Some(key),
            ..EnvelopeV2Values::default()
        };
        configure_envelope_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            None,
            None,
            Some(&key_only),
        )
        .unwrap();
        configure_envelope_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            None,
            None,
            None,
        )
        .unwrap();
    }

    #[test]
    fn a_policy_version_2_envelope_gives_its_relay_weights_object() {
        use crate::ohttp_config::weights_v2_fixtures as w;
        let tag = "envelope";
        let config = w::config(tag, Some(0x72))
            .with_relay_weights_pq_key(1, &w::ml_pub_hex(0x73))
            .unwrap();
        let object = w::object(&config, now() - 60, &[0, 100, 0], &[1, 0, 0], 0x72, 0x73);
        let ks = key_state("5a", "c4");
        let body = signer(1, 1, &ks).sign_at_with(now(), &object).unwrap();
        let verifier = verifier_of(Network::Testnet, &temp_dir("weights"), &values(1)).unwrap();
        // Without the configuration: the key, the object not read.
        let key = accept_envelope_v2(
            &verifier,
            &StateFailure::default(),
            &body,
            now(),
            &KeySelection::LIBRARY,
            None,
        )
        .unwrap();
        assert_eq!(key.config, hybrid_config(&ks));
        assert_eq!(config.excluded_relays(), vec![false, false, false]);
        // With it: the object is taken, the first relay excluded.
        let key = accept_envelope_v2(
            &verifier,
            &StateFailure::default(),
            &body,
            now(),
            &KeySelection::LIBRARY,
            Some(&config),
        )
        .unwrap();
        assert_eq!(key.config, hybrid_config(&ks));
        assert_eq!(config.excluded_relays(), vec![true, false, false]);
        // An object the configuration refuses (another relay list) leaves the key standing.
        let other = w::config("envelope-other", Some(0x72))
            .with_relay_weights_pq_key(1, &w::ml_pub_hex(0x73))
            .unwrap();
        let foreign = w::object(&other, now() - 30, &[100, 0, 0], &[0, 0, 0], 0x72, 0x73);
        let body = signer(1, 2, &ks).sign_at_with(now(), &foreign).unwrap();
        assert!(
            accept_envelope_v2(
                &verifier,
                &StateFailure::default(),
                &body,
                now(),
                &KeySelection::LIBRARY,
                Some(&config)
            )
            .is_ok()
        );
        assert_eq!(config.excluded_relays(), vec![true, false, false]);
    }

    #[test]
    fn clearing_during_a_refill_leaves_the_pool_empty() {
        static CLEARED: SenderPool = SenderPool::new(&SystemPoolHost, 16, Duration::from_secs(60));
        let config = hybrid_config(&key_state("5a", "c5"));
        CLEARED.install(Network::Testnet, &config);
        CLEARED.warm();
        // Clear while the refill runs, then wait for it to end.
        std::thread::sleep(Duration::from_millis(5));
        CLEARED.clear();
        let start = Instant::now();
        while CLEARED.refilling.load(Ordering::Acquire) {
            assert!(
                start.elapsed() < Duration::from_secs(30),
                "the refill never ended"
            );
            std::thread::sleep(Duration::from_millis(10));
        }
        assert_eq!(CLEARED.stats().ready, 0);
        assert!(!CLEARED.is_warm());
        // Not warm: a request for a refill prepares nothing.
        CLEARED.request_refill();
        std::thread::sleep(Duration::from_millis(100));
        assert_eq!(CLEARED.stats().ready, 0);
    }

    #[test]
    fn a_pool_warmed_right_after_a_clear_fills_again() {
        static REWARMED: SenderPool = SenderPool::new(&SystemPoolHost, 16, Duration::from_secs(60));
        let config = hybrid_config(&key_state("5a", "c8"));
        REWARMED.install(Network::Testnet, &config);
        REWARMED.warm();
        let start = Instant::now();
        while REWARMED.stats().prepared == 0 {
            assert!(
                start.elapsed() < Duration::from_secs(30),
                "the refill never started"
            );
            std::thread::sleep(Duration::from_millis(1));
        }
        // The refill may still run: the clear cuts it short, and the warm that follows finds it
        // running. The pool fills again all the same.
        REWARMED.clear();
        REWARMED.warm();
        let start = Instant::now();
        while REWARMED.stats().ready < 16 {
            assert!(
                start.elapsed() < Duration::from_secs(30),
                "the pool never filled again"
            );
            std::thread::sleep(Duration::from_millis(5));
        }
        assert!(REWARMED.is_warm());
    }

    #[test]
    fn a_key_change_during_a_refill_fills_the_new_key() {
        static ROTATED: SenderPool = SenderPool::new(&SystemPoolHost, 16, Duration::from_secs(60));
        let (old, new) = (
            hybrid_config(&key_state("5a", "c9")),
            hybrid_config(&key_state("5a", "ca")),
        );
        ROTATED.install(Network::Testnet, &old);
        ROTATED.warm();
        let start = Instant::now();
        while ROTATED.stats().prepared == 0 {
            assert!(
                start.elapsed() < Duration::from_secs(30),
                "the refill never started"
            );
            std::thread::sleep(Duration::from_millis(1));
        }
        // As `register_key_at` for a new hybrid key: the refill may still run for the old one, so
        // the request finds it running. Its round is refused and the next one fills the new key.
        assert_eq!(ROTATED.install(Network::Testnet, &new), PoolBucket::Hybrid);
        ROTATED.request_refill();
        let start = Instant::now();
        while ROTATED.stats().ready < 16 {
            assert!(
                start.elapsed() < Duration::from_secs(30),
                "the new key's contexts were never prepared"
            );
            std::thread::sleep(Duration::from_millis(5));
        }
        assert!(ROTATED.take(&old).is_none());
        assert!(ROTATED.take(&new).is_some());
    }

    #[test]
    fn a_refill_requested_before_a_clear_adds_nothing_after_it() {
        let pool = SenderPool::new(&SystemPoolHost, 4, Duration::from_secs(60));
        let config = hybrid_config(&key_state("5a", "c7"));
        pool.install(Network::Testnet, &config);
        // As a refill that was let through (the pool warm) and starts only after the clear: it
        // draws its jobs up from the cleared pool, with the buckets' new epochs.
        let noted = pool.clears.load(Ordering::Acquire);
        pool.clear();
        assert_eq!(pool.fill_since(noted), (0, true));
        assert_eq!(pool.stats().ready, 0);
        assert_eq!(pool.stats().prepared, 0);
        // A refill let through after the clear fills as before.
        assert_eq!(pool.fill(), 4);
        assert_eq!(pool.stats().ready, 4);
    }

    /// The system, with a wall clock that a test moves forward by whole seconds, as the clock of
    /// a device that was suspended.
    struct SuspendedHost(AtomicU64);

    impl PoolHost for SuspendedHost {
        fn now(&self) -> SystemTime {
            SystemTime::now() + Duration::from_secs(self.0.load(Ordering::SeqCst))
        }

        fn cores(&self) -> usize {
            SystemPoolHost.cores()
        }

        fn lower_priority(&self) {
            SystemPoolHost.lower_priority();
        }

        fn spawn(
            &self,
            name: &str,
            work: Box<dyn FnOnce() + Send + 'static>,
        ) -> std::io::Result<()> {
            SystemPoolHost.spawn(name, work)
        }

        fn spawn_scoped<'scope>(
            &self,
            scope: &'scope std::thread::Scope<'scope, '_>,
            work: Box<dyn FnOnce() + Send + 'scope>,
        ) -> std::io::Result<()> {
            SystemPoolHost.spawn_scoped(scope, work)
        }
    }

    /// A device that cannot start a thread.
    struct NoThreadsHost;

    impl PoolHost for NoThreadsHost {
        fn now(&self) -> SystemTime {
            SystemTime::now()
        }

        fn cores(&self) -> usize {
            4
        }

        fn lower_priority(&self) {}

        fn spawn(
            &self,
            _name: &str,
            _work: Box<dyn FnOnce() + Send + 'static>,
        ) -> std::io::Result<()> {
            Err(std::io::Error::other("no thread"))
        }

        fn spawn_scoped<'scope>(
            &self,
            _scope: &'scope std::thread::Scope<'scope, '_>,
            _work: Box<dyn FnOnce() + Send + 'scope>,
        ) -> std::io::Result<()> {
            Err(std::io::Error::other("no thread"))
        }
    }

    #[test]
    fn a_pool_that_cannot_start_a_thread_stays_usable() {
        static STARVED: SenderPool = SenderPool::new(&NoThreadsHost, 2, Duration::from_secs(60));
        let config = hybrid_config(&key_state("5a", "c7"));
        STARVED.install(Network::Testnet, &config);
        // No fill thread starts: nothing is prepared, and each thread is counted.
        assert_eq!(STARVED.fill(), 0);
        assert_eq!(STARVED.stats().prepare_failures, 2);
        // No refill thread starts: the refill flag is given up, so that a later refill can run.
        STARVED.warm();
        assert!(!STARVED.refilling.load(Ordering::SeqCst));
        // A request is sealed inline all the same.
        seal_with(&STARVED, &config, PqFloor::Pq1, &mut SuitePin::new(), b"x").unwrap();
        assert_eq!(STARVED.stats().misses, 1);
        STARVED.clear();
    }

    #[test]
    fn a_miss_on_a_warm_pool_asks_for_a_refill() {
        static HOST: SuspendedHost = SuspendedHost(AtomicU64::new(0));
        static MISSED: SenderPool = SenderPool::new(&HOST, 2, Duration::from_secs(60));
        let config = hybrid_config(&key_state("5a", "c8"));
        MISSED.install(Network::Testnet, &config);
        MISSED.warm();
        wait_ready(&MISSED, 2);
        // Every context expires (the device was suspended): the next request finds none, is
        // sealed inline and asks for a refill.
        HOST.0.store(120, Ordering::SeqCst);
        assert_eq!(MISSED.stats().ready, 0);
        let misses = MISSED.stats().misses;
        seal_with(&MISSED, &config, PqFloor::Pq1, &mut SuitePin::new(), b"x").unwrap();
        assert_eq!(MISSED.stats().misses, misses + 1);
        wait_ready(&MISSED, 2);
        MISSED.clear();
    }

    /// A state that is read but cannot be written, as on a full or read-only disk.
    struct WriteFails;

    impl RollbackStorage for WriteFails {
        fn load(&self) -> Result<Option<Vec<u8>>, zodl_ohttp_client::StorageError> {
            Ok(None)
        }

        fn compare_and_swap(
            &self,
            _: u64,
            _: &[u8],
        ) -> Result<zodl_ohttp_client::CasOutcome, zodl_ohttp_client::StorageError> {
            Err(zodl_ohttp_client::StorageError("read-only".into()))
        }

        fn confirm(
            &self,
            _: u64,
        ) -> Result<zodl_ohttp_client::CasOutcome, zodl_ohttp_client::StorageError> {
            Err(zodl_ohttp_client::StorageError("read-only".into()))
        }
    }

    #[test]
    fn the_refusals_for_the_budget_after_a_failed_write_are_the_states_failure() {
        let ks = key_state("5a", "bc");
        let body = signer(1, 1, &ks).sign_at(now()).unwrap();
        let keys = EnvelopeV2Keys::new(&[public_keys(1).as_strs()]).unwrap();
        let signed_at = now();
        let rollback = AntiRollback::new(
            Network::Testnet,
            CompiledFloors::new(PqFloor::Pq1, 0),
            Box::new(WriteFails),
        );
        let verifier = EnvelopeV2Verifier::new(Network::Testnet, keys, Arc::new(rollback)).unwrap();
        let state = StateFailure::default();
        let accept = |at: u64| {
            accept_envelope_v2(&verifier, &state, &body, at, &KeySelection::LIBRARY, None)
        };
        // Each failed write is charged to the verifier's budget of a window; the attempts after
        // the budget is used up are refused for the budget, which is the state's failure still.
        for attempt in 0..zodl_ohttp_client::ENVELOPE_V2_VERIFICATIONS_PER_WINDOW + 2 {
            match accept(signed_at) {
                Err(AcceptError::State(RollbackError::Storage(_))) => {}
                Err(other) => panic!("attempt {attempt}: not the state's failure: {other}"),
                Ok(_) => panic!("attempt {attempt}: a key without its state stored"),
            }
        }
        // Past the budget's window after the last failure of the state, a refusal is no longer
        // put down to it (the verifier's own window, on the monotonic clock, still runs).
        let later = signed_at + ENVELOPE_V2_VERIFICATION_WINDOW.as_secs() + 1;
        assert!(matches!(accept(later), Err(AcceptError::Refused(_))));
    }

    #[test]
    fn a_failing_state_is_told_apart_from_a_refused_envelope() {
        let ks = key_state("5a", "bc");
        let body = signer(1, 1, &ks).sign_at(now()).unwrap();
        let values = values(1);
        // The state file's place is taken by a directory: the state can be neither read nor
        // written.
        let dir = temp_dir("state-fails");
        std::fs::create_dir_all(rollback_state_path(&dir, Network::Testnet)).unwrap();
        let verifier = verifier_of(Network::Testnet, &dir, &values).unwrap();
        let state = StateFailure::default();
        // Each attempt fails where the state is read, before the verifier's budget is charged.
        for attempt in 0..8 {
            match accept_envelope_v2(
                &verifier,
                &state,
                &body,
                now(),
                &KeySelection::LIBRARY,
                None,
            ) {
                Err(AcceptError::State(_)) => {}
                Err(other) => panic!("attempt {attempt}: not the state's failure: {other}"),
                Ok(_) => panic!("attempt {attempt}: a key without its state stored"),
            }
        }
        assert!(
            AcceptError::State(RollbackError::UnreadableState)
                .to_string()
                .starts_with(ENVELOPE_STATE_PREFIX)
        );
        // An envelope that is refused for what it is stays a refusal.
        assert!(matches!(
            accept_envelope_v2(
                &verifier,
                &state,
                br#"{"v":1}"#,
                now(),
                &KeySelection::LIBRARY,
                None
            ),
            Err(AcceptError::Refused(_))
        ));
    }

    #[test]
    fn a_context_past_the_wall_clock_limit_is_never_used() {
        static HOST: SuspendedHost = SuspendedHost(AtomicU64::new(0));
        let pool = SenderPool::new(&HOST, 2, Duration::from_secs(60));
        let config = hybrid_config(&key_state("5a", "c6"));
        pool.install(Network::Testnet, &config);
        pool.fill();
        assert_eq!(pool.stats().ready, 2);
        // As after a suspend: the monotonic age is small, the wall-clock age is not.
        HOST.0.store(120, Ordering::SeqCst);
        assert_eq!(pool.stats().ready, 0);
        assert_eq!(pool.stats().expired, 2);
        assert!(pool.take(&config).is_none());
    }

    #[test]
    fn the_state_is_reported_and_only_an_unreadable_one_is_removed() {
        let _installed = crate::ohttp_config::lock_installed();
        let files = &crate::ohttp_state_files::SystemStateFiles;
        let reset = |network| reset_unreadable_envelope_v2_state(files, network).unwrap();
        // Off: no state, nothing to remove.
        configure_envelope_v2(files, None, None, None).unwrap();
        assert_eq!(envelope_v2_state(Network::Testnet), EnvelopeV2State::Off);
        assert_eq!(reset(Network::Testnet), StateRepair::Kept);

        let dir = temp_dir("state-report");
        let path = rollback_state_path(&dir, Network::Testnet);
        configure_envelope_v2(files, Some(&dir), None, Some(&values(1))).unwrap();
        // Nothing stored yet is ready.
        assert_eq!(envelope_v2_state(Network::Testnet), EnvelopeV2State::Ready);
        assert_eq!(envelope_v2_state(Network::Mainnet), EnvelopeV2State::Off);
        // A readable state is never removed.
        let ks = key_state("5a", "bc");
        let body = signer(1, 1, &ks).sign_at(now()).unwrap();
        let (verifier, state) = envelope_v2_with_state(Network::Testnet).unwrap();
        accept_envelope_v2(
            &verifier,
            &state,
            &body,
            now(),
            &KeySelection::LIBRARY,
            None,
        )
        .unwrap();
        let stored = std::fs::read(&path).unwrap();
        assert_eq!(reset(Network::Testnet), StateRepair::Kept);
        assert_eq!(std::fs::read(&path).unwrap(), stored);

        // Damaged: reported, and removed on request; the network then starts from the compiled
        // floors and accepts the envelope again.
        std::fs::write(&path, b"damaged").unwrap();
        assert_eq!(
            envelope_v2_state(Network::Testnet),
            EnvelopeV2State::Unreadable
        );
        assert!(matches!(
            accept_envelope_v2(
                &verifier,
                &state,
                &body,
                now(),
                &KeySelection::LIBRARY,
                None
            ),
            Err(AcceptError::State(RollbackError::UnreadableState))
        ));
        assert_eq!(reset(Network::Testnet), StateRepair::Removed);
        assert!(!path.exists());
        assert_eq!(envelope_v2_state(Network::Testnet), EnvelopeV2State::Ready);
        assert!(state.0.lock().unwrap().is_none());
        assert!(
            accept_envelope_v2(
                &verifier,
                &state,
                &body,
                now(),
                &KeySelection::LIBRARY,
                None
            )
            .is_ok()
        );

        // The state of the other network: reported, never removed.
        let mainnet_dir = temp_dir("state-other");
        let mainnet_verifier = verifier_of(Network::Mainnet, &mainnet_dir, &values(1)).unwrap();
        accept_envelope_v2(
            &mainnet_verifier,
            &StateFailure::default(),
            &signer_for(Network::Mainnet, 1, 1, &ks)
                .sign_at(now())
                .unwrap(),
            now(),
            &KeySelection::LIBRARY,
            None,
        )
        .unwrap();
        std::fs::copy(rollback_state_path(&mainnet_dir, Network::Mainnet), &path).unwrap();
        assert_eq!(
            envelope_v2_state(Network::Testnet),
            EnvelopeV2State::OtherNetwork
        );
        assert_eq!(reset(Network::Testnet), StateRepair::Kept);
        assert!(path.exists());

        // A storage that fails: reported, nothing removed.
        std::fs::remove_file(&path).unwrap();
        std::fs::create_dir_all(&path).unwrap();
        assert_eq!(
            envelope_v2_state(Network::Testnet),
            EnvelopeV2State::StorageFailed
        );
        assert_eq!(reset(Network::Testnet), StateRepair::Kept);
        assert!(path.is_dir());
        configure_envelope_v2(files, None, None, None).unwrap();
    }

    #[test]
    fn the_benchmark_runs() {
        let result = seal_benchmark(3).unwrap();
        assert!(result.iter().all(|&ns| ns > 0));
        for pair in result.chunks(2) {
            assert!(pair[0] <= pair[1]);
        }
    }

    /// `cargo test --release -- --ignored seal_benchmark_report --nocapture`: the numbers of this host.
    #[test]
    #[ignore]
    fn seal_benchmark_report() {
        let r = seal_benchmark(500).unwrap();
        println!(
            "seal (ns) classic inline p50 {} p95 {} | hybrid inline p50 {} p95 {} | \
             hybrid pooled p50 {} p95 {} | hybrid prepare p50 {} p95 {}",
            r[0], r[1], r[2], r[3], r[4], r[5], r[6], r[7]
        );
    }
}
