//! Tor support
//!
//! Lightwalletd endpoints whose host is an OHTTP gateway (`slipstream_core::ohttp::relay_for`)
//! are NOT dialled directly over Tor (the gateway refuses plain gRPC): with the `slipstream`
//! feature this module routes them through the engine's OHTTP-over-Tor connector, so every RPC
//! is HPKE-encapsulated to the gateway and the relay leg is an arti stream (the relay sees a Tor
//! exit, the gateway sees the relay). Kotlin-originated non-Tor OHTTP calls
//! (`OhttpChannelFactory`) are unaffected: still encrypted, but the relay sees the device IP.

use std::convert::TryInto;
use std::future::Future;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use anyhow::anyhow;
use tonic::transport::{Channel, Uri};
use tor_rtcompat::{PreferredRuntime, SleepProvider, SleepProviderExt, ToplevelBlockOn};

#[cfg(feature = "slipstream")]
use slipstream_core::{
    Endpoint as EngineEndpoint, SlipstreamError,
    connector::{ConnPurpose, TorConn},
    grpc::LwdClient,
};
#[cfg(feature = "slipstream")]
use std::collections::{HashSet, VecDeque};
#[cfg(feature = "slipstream")]
use std::time::{Instant, SystemTime};
#[cfg(feature = "slipstream")]
use tor_rtcompat::SpawnExt;
#[cfg(feature = "slipstream")]
use zodl_ohttp_client::OhttpNetworks;

use transparent::{
    address::{Script, TransparentAddress},
    bundle::{OutPoint, TxOut},
};
use zcash_client_backend::{
    encoding::AddressCodec,
    proto::service::{self, compact_tx_streamer_client::CompactTxStreamerClient},
    tor::{Client, DormantMode, Timeouts},
    wallet::WalletTransparentOutput,
};
use zcash_protocol::{
    TxId,
    consensus::{self, BlockHeight},
    value::Zatoshis,
};
use zcash_script::script;

/// Connect deadline of the FFI Tor client, per attempt: the Tor stream plus, for TLS endpoints, the
/// handshake. zcash_client_backend's default is 30 s. A healthy circuit connects in a few seconds,
/// so a stuck one is cut sooner and the call retries on a fresh circuit ([`CONNECT_ATTEMPTS`]).
pub(crate) const TOR_CONNECT_TIMEOUT: Duration = Duration::from_secs(15);

/// Whole-body deadline of one HTTP response over Tor. zcash_client_backend's default (60 s) needs
/// about 0.85 MB/s to fetch the 50 MB Sapling spend parameters, which a slow circuit does not
/// reach, so the download could never finish there. Callers that want less pass `timeoutMs`
/// (`TorClient.httpGet`), which bounds the whole call.
pub(crate) const TOR_RESPONSE_BODY_TIMEOUT: Duration = Duration::from_secs(300);

/// Deadline of one OHTTP-over-Tor connect to a gateway (two circuits, a key fetch and a relay TLS
/// handshake). The engine's own connect retries inside it; this bounds the whole attempt.
#[cfg(feature = "slipstream")]
pub(crate) const GATEWAY_CONNECT_TIMEOUT: Duration = Duration::from_secs(20);

/// Attempts of one lightwalletd connect, each on a fresh isolated circuit. With the deadlines
/// above a connect gives up after at most 2 x 15 s (plain host) or 2 x 20 s (gateway), where it
/// could take 90 s before.
pub(crate) const CONNECT_ATTEMPTS: u32 = 2;

/// The timeouts of the FFI Tor client: zcash_client_backend's defaults, but for
/// [`TOR_CONNECT_TIMEOUT`] and [`TOR_RESPONSE_BODY_TIMEOUT`].
pub(crate) fn client_timeouts() -> Timeouts {
    Timeouts::default()
        .with_connect(TOR_CONNECT_TIMEOUT)
        .with_response_body(TOR_RESPONSE_BODY_TIMEOUT)
}

/// Bootstrap deadline of the FFI Tor client ([`TorRuntime::create`]), as the engine has for its
/// own. Arti retries a directory bootstrap for a long time when the network blocks Tor, and the
/// callers waiting on it (a synchronizer's start and its `close()`) must not wait that long.
pub(crate) const TOR_BOOTSTRAP_TIMEOUT: Duration = Duration::from_secs(60);

/// Why the FFI Tor client could not start ([`TorRuntime::create`]).
#[derive(Debug)]
#[non_exhaustive]
pub(crate) enum TorStartError {
    /// The async runtime could not be created.
    Runtime(std::io::Error),
    /// The bootstrap did not finish within [`TOR_BOOTSTRAP_TIMEOUT`].
    BootstrapTimedOut(Duration),
    /// The Tor client failed to start.
    Client(zcash_client_backend::tor::Error),
}

impl std::fmt::Display for TorStartError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Runtime(e) => write!(f, "Tor runtime: {e}"),
            Self::BootstrapTimedOut(after) => {
                write!(
                    f,
                    "Tor bootstrap did not finish within {} s",
                    after.as_secs()
                )
            }
            Self::Client(e) => write!(f, "Tor client: {e}"),
        }
    }
}

impl std::error::Error for TorStartError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Runtime(e) => Some(e),
            Self::BootstrapTimedOut(_) => None,
            Self::Client(e) => Some(e),
        }
    }
}

/// Why a lightwalletd connect over Tor failed.
#[derive(Debug)]
#[non_exhaustive]
pub(crate) enum TorConnectError {
    /// The endpoint is not a usable lightwalletd URI.
    InvalidEndpoint(String),
    /// The handle has no Tor runtime behind it.
    MissingRuntime,
    /// An attempt did not finish within its deadline.
    TimedOut { what: &'static str, after: Duration },
    /// The engine asks the caller to back off (it returns this at once, without retrying): the
    /// connect is not tried again at once either.
    #[cfg(feature = "slipstream")]
    RateLimited(SlipstreamError),
    /// The engine's connect failed.
    #[cfg(feature = "slipstream")]
    Engine(SlipstreamError),
    /// The Tor client could not connect.
    Client(zcash_client_backend::tor::Error),
    /// The engine's clients could not get the SDK's envelope verifiers
    /// (`slipstream/envelope.rs`), without which they must not run.
    #[cfg(feature = "slipstream")]
    Envelope(crate::slipstream::envelope::HandOffError),
    /// The lock of the gateway path's Tor client was poisoned by a panic.
    #[cfg(feature = "slipstream")]
    LockPoisoned,
}

impl TorConnectError {
    /// The error of an engine connect, keeping a rate limit apart.
    #[cfg(feature = "slipstream")]
    fn from_engine(e: SlipstreamError) -> Self {
        match e {
            e @ SlipstreamError::RateLimited(_) => Self::RateLimited(e),
            e => Self::Engine(e),
        }
    }

    /// Whether another attempt on a fresh circuit can help.
    fn is_retryable(&self) -> bool {
        match self {
            Self::InvalidEndpoint(_) | Self::MissingRuntime => false,
            #[cfg(feature = "slipstream")]
            Self::Envelope(_) | Self::LockPoisoned => false,
            #[cfg(feature = "slipstream")]
            Self::RateLimited(_) => false,
            _ => true,
        }
    }
}

impl std::fmt::Display for TorConnectError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::InvalidEndpoint(e) => write!(f, "invalid lightwalletd endpoint: {e}"),
            Self::MissingRuntime => write!(f, "a Tor runtime is required"),
            Self::TimedOut { what, after } => {
                write!(f, "{what}: attempt timed out after {} s", after.as_secs())
            }
            #[cfg(feature = "slipstream")]
            Self::RateLimited(e) => write!(f, "OHTTP-over-Tor connect: {e}"),
            #[cfg(feature = "slipstream")]
            Self::Engine(e) => write!(f, "OHTTP-over-Tor connect: {e}"),
            Self::Client(e) => write!(f, "lightwalletd connect over Tor: {e}"),
            #[cfg(feature = "slipstream")]
            Self::Envelope(e) => write!(f, "OHTTP envelope verifiers: {e}"),
            #[cfg(feature = "slipstream")]
            Self::LockPoisoned => write!(f, "OHTTP Tor client lock poisoned"),
        }
    }
}

impl std::error::Error for TorConnectError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            #[cfg(feature = "slipstream")]
            Self::RateLimited(e) | Self::Engine(e) => Some(e),
            Self::Client(e) => Some(e),
            #[cfg(feature = "slipstream")]
            Self::Envelope(e) => Some(e),
            _ => None,
        }
    }
}

/// Runs `attempt` up to `attempts` times, each bounded by `per_attempt`, until one succeeds or
/// fails in a way another attempt cannot help ([`TorConnectError::is_retryable`]). The closure gets
/// the attempt number (from 1) and must open a fresh circuit each time. Returns the last error.
/// The total is bounded by `attempts * per_attempt`.
pub(crate) async fn with_bounded_retry<R, T, F, Fut>(
    runtime: &R,
    attempts: u32,
    per_attempt: Duration,
    what: &'static str,
    mut attempt: F,
) -> Result<T, TorConnectError>
where
    R: SleepProvider,
    F: FnMut(u32) -> Fut,
    Fut: Future<Output = Result<T, TorConnectError>>,
{
    let attempts = attempts.max(1);
    let mut n = 1;
    loop {
        let last = match runtime.timeout(per_attempt, attempt(n)).await {
            Ok(Ok(v)) => return Ok(v),
            Ok(Err(e)) => e,
            Err(_) => TorConnectError::TimedOut {
                what,
                after: per_attempt,
            },
        };
        if n >= attempts || !last.is_retryable() {
            return Err(last);
        }
        tracing::info!(attempt = n, error = %last, "{what}: retrying on a fresh circuit");
        n += 1;
    }
}

/// A lightwalletd endpoint URI from the host's string.
pub(crate) fn parse_endpoint(endpoint: String) -> Result<Uri, TorConnectError> {
    Uri::try_from(endpoint).map_err(|e| TorConnectError::InvalidEndpoint(e.to_string()))
}

/// Milliseconds of `d` for a log field, saturated: no elapsed time this process measures comes
/// near `u64::MAX` ms, but the conversion must not truncate if one did.
#[cfg(feature = "slipstream")]
fn millis(d: Duration) -> u64 {
    u64::try_from(d.as_millis()).unwrap_or(u64::MAX)
}

/// Isolated gateway connections built ahead of use, handed out ONE per wallet identity.
///
/// A wallet-identifying call (a submission, a transaction fetch, an address or UTXO lookup) must
/// never share a circuit with another identity, so each takes a connection of its own; building
/// one (an isolated circuit, the relay TLS handshake and the gateway key fetch) is what makes it
/// slow over Tor. The pool builds them in the background for the endpoints [`TorRuntime::prewarm`]
/// was asked for, and hands each out once: a connection is never put back, so two identities never
/// share one. A connection built under another OHTTP configuration, or older than
/// [`IdentityPool::MAX_AGE`] by either clock of its [`Stamp`], is dropped instead of handed out.
#[cfg(feature = "slipstream")]
pub(crate) struct IdentityPool<C, N> {
    ready: VecDeque<Pooled<C, N>>,
    /// Connections being built, per endpoint.
    building: std::collections::HashMap<String, usize>,
    /// The endpoints the pool keeps connections for.
    endpoints: HashSet<String>,
}

#[cfg(feature = "slipstream")]
struct Pooled<C, N> {
    key: String,
    conn: C,
    config: Arc<N>,
    built: Stamp,
}

/// A point in time on both clocks. `Instant` does not advance while an Android device sleeps,
/// so a connection opened hours ago could still look fresh by it alone; the wall clock does (the
/// engine's sender pool checks both for the same reason).
#[cfg(feature = "slipstream")]
#[derive(Clone, Copy, Debug)]
pub(crate) struct Stamp {
    mono: Instant,
    wall: SystemTime,
}

#[cfg(feature = "slipstream")]
impl Stamp {
    pub(crate) fn now() -> Self {
        Self {
            mono: Instant::now(),
            wall: SystemTime::now(),
        }
    }

    /// Whether at least `age` passed from `self` to `now` on either clock. A wall clock that went
    /// back counts as expired: the age is then unknown.
    fn older_than(&self, now: &Stamp, age: Duration) -> bool {
        now.mono.saturating_duration_since(self.mono) >= age
            || !matches!(now.wall.duration_since(self.wall), Ok(d) if d < age)
    }
}

#[cfg(feature = "slipstream")]
impl<C, N> IdentityPool<C, N> {
    /// Connections kept ready per endpoint.
    pub(crate) const TARGET: usize = 2;
    /// Below arti's 10 minute limit on a used circuit taking new streams.
    pub(crate) const MAX_AGE: Duration = Duration::from_secs(9 * 60);

    pub(crate) fn new() -> Self {
        Self {
            ready: VecDeque::new(),
            building: Default::default(),
            endpoints: HashSet::new(),
        }
    }

    /// Keep connections ready for `key` from now on.
    pub(crate) fn register(&mut self, key: &str) {
        self.endpoints.insert(key.to_string());
    }

    /// A ready connection to `key` built under `config`, removed from the pool. Drops every
    /// connection that is too old or was built under another configuration.
    pub(crate) fn take(&mut self, key: &str, config: &Arc<N>, now: Stamp) -> Option<C> {
        self.ready
            .retain(|p| !p.built.older_than(&now, Self::MAX_AGE) && Arc::ptr_eq(&p.config, config));
        let i = self.ready.iter().position(|p| p.key == key)?;
        self.ready.remove(i).map(|p| p.conn)
    }

    /// How many connections to `key` to start building now, counted as being built until
    /// [`Self::built`] or [`Self::failed`]. Zero for an endpoint the pool does not keep.
    pub(crate) fn reserve(&mut self, key: &str) -> usize {
        if !self.endpoints.contains(key) {
            return 0;
        }
        let ready = self.ready.iter().filter(|p| p.key == key).count();
        let building = self.building.entry(key.to_string()).or_default();
        let missing = Self::TARGET.saturating_sub(ready + *building);
        *building += missing;
        missing
    }

    /// One reserved connection is ready.
    pub(crate) fn built(&mut self, key: &str, conn: C, config: Arc<N>, now: Stamp) {
        self.unreserve(key);
        self.ready.push_back(Pooled {
            key: key.to_string(),
            conn,
            config,
            built: now,
        });
    }

    /// One reserved connection could not be built.
    pub(crate) fn failed(&mut self, key: &str) {
        self.unreserve(key);
    }

    fn unreserve(&mut self, key: &str) {
        if let Some(n) = self.building.get_mut(key) {
            *n = n.saturating_sub(1);
        }
    }

    #[cfg(test)]
    fn ready_for(&self, key: &str) -> usize {
        self.ready.iter().filter(|p| p.key == key).count()
    }
}

#[cfg(feature = "slipstream")]
type GatewayPool = Arc<Mutex<IdentityPool<LwdClient, OhttpNetworks>>>;

/// Second arti client used ONLY for OHTTP-gateway endpoints, bootstrapped lazily on first use
/// from the same `tor_dir` (it runs read-only on arti's state lock, which the primary
/// `zcash_client_backend` client holds — acceptable: it still caches its own directory).
/// Shared (Arc) across `isolated_client()` handles so it is bootstrapped at most once.
#[cfg(feature = "slipstream")]
type SharedOhttpTor = Arc<Mutex<Option<TorConn>>>;

pub struct TorRuntime {
    runtime: PreferredRuntime,
    client: Client,
    tor_dir: PathBuf,
    #[cfg(feature = "slipstream")]
    ohttp_tor: SharedOhttpTor,
    /// Shared by every handle of this client, as `ohttp_tor` is.
    #[cfg(feature = "slipstream")]
    gateway_pool: GatewayPool,
    #[cfg(feature = "slipstream")]
    client_trace_prefix: Option<String>,
}

impl TorRuntime {
    #[tracing::instrument]
    pub(crate) fn create(
        tor_dir: &Path,
        client_trace_prefix: Option<String>,
    ) -> Result<Self, TorStartError> {
        let runtime = PreferredRuntime::create().map_err(TorStartError::Runtime)?;
        let client = runtime
            .block_on(async {
                runtime
                    .timeout(
                        TOR_BOOTSTRAP_TIMEOUT,
                        Client::create_with_timeouts(
                            tor_dir,
                            // Android apps are run in sandboxes, so we ca rely on them for enforcing
                            // that only the app can access its Tor data.
                            |permissions: &mut fs_mistrust::MistrustBuilder| {
                                permissions.dangerously_trust_everyone();
                            },
                            client_timeouts(),
                        ),
                    )
                    .await
            })
            .map_err(|_| TorStartError::BootstrapTimedOut(TOR_BOOTSTRAP_TIMEOUT))?
            .map_err(TorStartError::Client)?;
        Ok(Self {
            runtime,
            client,
            tor_dir: tor_dir.to_path_buf(),
            #[cfg(feature = "slipstream")]
            ohttp_tor: Arc::new(Mutex::new(None)),
            #[cfg(feature = "slipstream")]
            gateway_pool: Arc::new(Mutex::new(IdentityPool::new())),
            #[cfg(feature = "slipstream")]
            client_trace_prefix,
        })
    }

    /// True when `endpoint` is an OHTTP gateway that must never be dialled directly.
    #[cfg(feature = "slipstream")]
    fn is_ohttp_gateway(endpoint: &Uri) -> bool {
        endpoint.host().is_some_and(|h| {
            slipstream_core::ohttp::relay_for(&crate::ohttp_config::installed_networks(), h)
                .is_some()
        })
    }

    /// The engine `TorConn` for OHTTP-over-Tor, bootstrapping it on this runtime on first use.
    #[cfg(feature = "slipstream")]
    fn ohttp_tor_conn(&self) -> Result<TorConn, TorConnectError> {
        let mut slot = self
            .ohttp_tor
            .lock()
            .map_err(|_| TorConnectError::LockPoisoned)?;
        if let Some(t) = slot.as_ref() {
            return Ok(t.clone());
        }
        tracing::info!("bootstrapping arti client for OHTTP-over-Tor (FFI Tor runtime)");
        let tor_dir = self.tor_dir.clone();
        let client_trace_prefix = self.client_trace_prefix.clone();
        let conn = self
            .runtime
            .block_on(async { TorConn::bootstrap(&tor_dir, true, client_trace_prefix).await })
            .map_err(TorConnectError::from_engine)?;
        *slot = Some(conn.clone());
        Ok(conn)
    }

    /// The engine endpoint of a gateway URI.
    #[cfg(feature = "slipstream")]
    fn engine_endpoint(endpoint: &Uri) -> Result<EngineEndpoint, TorConnectError> {
        let host = endpoint
            .host()
            .ok_or_else(|| TorConnectError::InvalidEndpoint("no host".into()))?
            .to_string();
        let tls = endpoint.scheme_str() != Some("http");
        Ok(EngineEndpoint {
            host,
            port: endpoint.port_u16().unwrap_or(if tls { 443 } else { 80 }),
            tls,
        })
    }

    #[cfg(feature = "slipstream")]
    fn pool_key(ep: &EngineEndpoint) -> String {
        format!("{}:{}", ep.host, ep.port)
    }

    /// One isolated OHTTP-over-Tor connection to `ep`, bounded: at most [`CONNECT_ATTEMPTS`]
    /// attempts of [`GATEWAY_CONNECT_TIMEOUT`], each on a fresh isolated circuit
    /// (`connect_isolated` draws one on every call).
    #[cfg(feature = "slipstream")]
    async fn connect_isolated_bounded(
        runtime: &PreferredRuntime,
        tor: &TorConn,
        networks: &OhttpNetworks,
        ep: &EngineEndpoint,
    ) -> Result<LwdClient, TorConnectError> {
        with_bounded_retry(
            runtime,
            CONNECT_ATTEMPTS,
            GATEWAY_CONNECT_TIMEOUT,
            "OHTTP-over-Tor connect",
            |_| async {
                tor.connect_isolated(networks, ep)
                    .await
                    .map_err(TorConnectError::from_engine)
            },
        )
        .await
    }

    /// Builds, in the background, the connections the pool is missing for `ep`.
    #[cfg(feature = "slipstream")]
    fn refill_pool(&self, tor: &TorConn, networks: &Arc<OhttpNetworks>, ep: &EngineEndpoint) {
        let key = Self::pool_key(ep);
        let missing = self
            .gateway_pool
            .lock()
            .map(|mut p| p.reserve(&key))
            .unwrap_or(0);
        for _ in 0..missing {
            let (runtime, tor, networks, ep, pool, task_key) = (
                self.runtime.clone(),
                tor.clone(),
                Arc::clone(networks),
                ep.clone(),
                Arc::clone(&self.gateway_pool),
                key.clone(),
            );
            let task = async move {
                let started = Instant::now();
                let res = Self::connect_isolated_bounded(&runtime, &tor, &networks, &ep).await;
                let Ok(mut pool) = pool.lock() else { return };
                match res {
                    Ok(conn) => {
                        tracing::info!(
                            ms = millis(started.elapsed()),
                            "tor identity pool: connection ready"
                        );
                        pool.built(&task_key, conn, networks, Stamp::now());
                    }
                    Err(error) => {
                        tracing::info!(%error, "tor identity pool: connection failed");
                        pool.failed(&task_key);
                    }
                }
            };
            if self.runtime.spawn(task).is_err()
                && let Ok(mut p) = self.gateway_pool.lock()
            {
                p.failed(&key);
            }
        }
    }

    /// Prepares Tor for `endpoint` ahead of the first call: bootstraps the client the gateway
    /// path uses, and starts building the identity pool's connections and the shared connection
    /// of non-identifying calls in the background. Blocks for the bootstrap only. Does nothing for
    /// a host that is not an OHTTP gateway (the plain-host client was bootstrapped with this one).
    #[cfg(feature = "slipstream")]
    pub(crate) fn prewarm(&self, endpoint: &Uri) -> Result<(), TorConnectError> {
        if !Self::is_ohttp_gateway(endpoint) {
            return Ok(());
        }
        let ep = Self::engine_endpoint(endpoint)?;
        crate::slipstream::envelope::hand_off().map_err(TorConnectError::Envelope)?;
        let started = Instant::now();
        let tor = self.ohttp_tor_conn()?;
        let networks = crate::ohttp_config::installed_networks();
        if let Ok(mut p) = self.gateway_pool.lock() {
            p.register(&Self::pool_key(&ep));
        }
        self.refill_pool(&tor, &networks, &ep);
        let (tor2, networks2, ep2) = (tor.clone(), Arc::clone(&networks), ep.clone());
        let shared = async move {
            if let Err(error) = slipstream_core::connector::connect_via(
                &networks2,
                &ep2,
                Some(&tor2),
                ConnPurpose::SyncShared,
            )
            .await
            {
                tracing::info!(%error, "tor prewarm: shared connection failed");
            }
        };
        let _ = self.runtime.spawn(shared);
        tracing::info!(
            bootstrap_ms = millis(started.elapsed()),
            "tor prewarm: gateway client ready, connections building"
        );
        Ok(())
    }

    /// OHTTP gateway endpoint: HPKE-encapsulated RPCs whose relay leg is an isolated Tor stream,
    /// from the identity pool when it has one ready.
    #[cfg(feature = "slipstream")]
    fn connect_ohttp_over_tor(&self, endpoint: &Uri) -> Result<LwdConn, TorConnectError> {
        let ep = Self::engine_endpoint(endpoint)?;
        // The engine's clients read the version 2 envelope through the SDK's verifiers; never
        // without them (`slipstream/envelope.rs`).
        crate::slipstream::envelope::hand_off().map_err(TorConnectError::Envelope)?;
        let tor = self.ohttp_tor_conn()?;
        let networks = crate::ohttp_config::installed_networks();
        let pooled = self
            .gateway_pool
            .lock()
            .ok()
            .and_then(|mut p| p.take(&Self::pool_key(&ep), &networks, Stamp::now()));
        let hit = pooled.is_some();
        let conn = match pooled {
            Some(conn) => conn,
            None => self.runtime.block_on(Self::connect_isolated_bounded(
                &self.runtime,
                &tor,
                &networks,
                &ep,
            ))?,
        };
        tracing::info!(gateway = %ep.host, pool_hit = hit, "FFI Tor client: connecting via OHTTP over Tor");
        self.refill_pool(&tor, &networks, &ep);
        Ok(LwdConn {
            runtime: self.runtime.clone(),
            _client: TorHandle::Engine(tor),
            conn: LwdClientKind::Engine(conn),
        })
    }

    /// A connection for NON-identifying calls (server info and probes, tips read for no wallet):
    /// for an OHTTP gateway, the one shared connection to it on the default circuit (the engine's
    /// `SyncShared`, renewed after 10 minutes), which every handle of this client reuses. Never
    /// use it for a call that names a transaction, an address or anything else of the wallet.
    /// Falls back to an isolated connection if the shared one cannot be opened. Other hosts get
    /// [`Self::connect_to_lightwalletd`].
    pub(crate) fn connect_to_lightwalletd_shared(
        &self,
        endpoint: Uri,
    ) -> Result<LwdConn, TorConnectError> {
        #[cfg(feature = "slipstream")]
        if Self::is_ohttp_gateway(&endpoint) {
            let ep = Self::engine_endpoint(&endpoint)?;
            crate::slipstream::envelope::hand_off().map_err(TorConnectError::Envelope)?;
            let tor = self.ohttp_tor_conn()?;
            let networks = crate::ohttp_config::installed_networks();
            let shared = self.runtime.block_on(async {
                self.runtime
                    .timeout(
                        GATEWAY_CONNECT_TIMEOUT,
                        slipstream_core::connector::connect_via(
                            &networks,
                            &ep,
                            Some(&tor),
                            ConnPurpose::SyncShared,
                        ),
                    )
                    .await
            });
            return match shared {
                Ok(Ok(conn)) => Ok(LwdConn {
                    runtime: self.runtime.clone(),
                    _client: TorHandle::Engine(tor),
                    conn: LwdClientKind::Engine(conn),
                }),
                other => {
                    tracing::info!(
                        ok = other.is_ok(),
                        "shared Tor connection unavailable, using an isolated one"
                    );
                    tor.forget_shared(&ep);
                    self.connect_ohttp_over_tor(&endpoint)
                }
            };
        }
        self.connect_to_lightwalletd(endpoint)
    }

    /// Drops the shared connection of [`Self::connect_to_lightwalletd_shared`] to `endpoint` after
    /// a call on it failed, so the next one opens a fresh connection instead of getting the broken
    /// one back. Nothing to do for a host that is not an OHTTP gateway (no shared connection), or
    /// before the gateway path's client exists.
    pub(crate) fn forget_shared(&self, endpoint: &Uri) -> Result<(), TorConnectError> {
        #[cfg(feature = "slipstream")]
        if Self::is_ohttp_gateway(endpoint) {
            let ep = Self::engine_endpoint(endpoint)?;
            if let Ok(slot) = self.ohttp_tor.lock()
                && let Some(tor) = slot.as_ref()
            {
                tor.forget_shared(&ep);
            }
        }
        #[cfg(not(feature = "slipstream"))]
        let _ = endpoint;
        Ok(())
    }

    pub(crate) fn runtime(&self) -> &PreferredRuntime {
        &self.runtime
    }

    pub(crate) fn client(&self) -> &Client {
        &self.client
    }

    /// Returns a new isolated `TorClient` handle.
    ///
    /// The two `TorClient`s will share internal state and configuration, but their
    /// streams will never share circuits with one another.
    ///
    /// Use this method when you want separate parts of your program to each have a
    /// `TorClient` handle, but where you don't want their activities to be linkable to
    /// one another over the Tor network.
    ///
    /// Calling this method is usually preferable to creating a completely separate
    /// `TorClient` instance, since it can share its internals with the existing
    /// `TorClient`.
    pub(crate) fn isolated_client(&self) -> Self {
        Self {
            runtime: self.runtime.clone(),
            client: self.client.isolated_client(),
            tor_dir: self.tor_dir.clone(),
            #[cfg(feature = "slipstream")]
            ohttp_tor: Arc::clone(&self.ohttp_tor),
            #[cfg(feature = "slipstream")]
            gateway_pool: Arc::clone(&self.gateway_pool),
            #[cfg(feature = "slipstream")]
            client_trace_prefix: self.client_trace_prefix.clone(),
        }
    }

    /// Changes the client's current dormant mode, putting background tasks to sleep or
    /// waking them up as appropriate.
    ///
    /// This can be used to conserve CPU usage if you aren’t planning on using the client
    /// for a while, especially on mobile platforms.
    ///
    /// See the [`ffi::TorDormantMode`] documentation for more details.
    pub(crate) fn set_dormant(&self, mode: DormantMode) {
        self.client.set_dormant(mode);
        // The gateway path's client too, once bootstrapped: it used to keep its background tasks
        // running while the app slept.
        // `try_lock`: while that client bootstraps (`ohttp_tor_conn` holds the lock for up to the
        // engine's bootstrap limit) it is skipped, as one that does not exist yet, so a dormant
        // switch never waits for a bootstrap.
        #[cfg(feature = "slipstream")]
        if let Ok(slot) = self.ohttp_tor.try_lock()
            && let Some(tor) = slot.as_ref()
        {
            tor.client().set_dormant(mode);
        }
    }

    /// Connects to the lightwalletd server at the given endpoint.
    ///
    /// Each connection returned by this method is isolated from any other Tor usage.
    pub(crate) fn connect_to_lightwalletd(
        &self,
        endpoint: Uri,
    ) -> Result<LwdConn, TorConnectError> {
        // OHTTP gateways refuse plain gRPC (426) and must not learn the client IP anyway: route
        // them through the engine's OHTTP-over-Tor connector instead of a direct Tor stream.
        #[cfg(feature = "slipstream")]
        if Self::is_ohttp_gateway(&endpoint) {
            return self.connect_ohttp_over_tor(&endpoint);
        }

        // `allow_onion_services` used to be inferred internally by `zcash_client_backend` from
        // the endpoint host; it's now an explicit caller decision (upstream commit 6721534b76),
        // so re-derive the same `.onion` check here to keep supporting custom onion lightwalletd
        // servers without changing this method's signature.
        let allow_onion_services = endpoint
            .host()
            .map(|h| h.ends_with(".onion"))
            .unwrap_or(false);

        // Each attempt on an isolated client of its own, so a retry escapes a stuck circuit. The
        // client's connect deadline (`TOR_CONNECT_TIMEOUT`) bounds each one.
        let runtime = self.runtime.clone();
        let (client, conn) = runtime.block_on(with_bounded_retry(
            &runtime,
            CONNECT_ATTEMPTS,
            TOR_CONNECT_TIMEOUT + Duration::from_secs(5),
            "lightwalletd connect over Tor",
            |_| {
                let client = self.client.isolated_client();
                let endpoint = endpoint.clone();
                async move {
                    let conn = client
                        .connect_to_lightwalletd(endpoint, allow_onion_services)
                        .await
                        .map_err(TorConnectError::Client)?;
                    Ok((client, conn))
                }
            },
        ))?;

        Ok(LwdConn {
            runtime,
            _client: TorHandle::Zcash(client),
            conn: LwdClientKind::Channel(conn),
        })
    }
}

/// Keeps the Tor client behind a connection alive for as long as the connection is.
#[allow(dead_code)]
enum TorHandle {
    Zcash(Client),
    #[cfg(feature = "slipstream")]
    Engine(TorConn),
}

/// The lightwalletd client behind an [`LwdConn`]: a plain Tor channel, or the engine's OHTTP
/// client, whose transport (`LwdTransport`) carries the engine's own connection provenance and
/// cannot be built from a bare `Channel` outside the engine.
enum LwdClientKind {
    Channel(CompactTxStreamerClient<Channel>),
    #[cfg(feature = "slipstream")]
    Engine(LwdClient),
}

/// Calls `$method` on whichever client `$conn` holds.
macro_rules! lwd_call {
    ($conn:expr, $method:ident($request:expr)) => {
        match &mut $conn {
            LwdClientKind::Channel(client) => client.$method($request).await,
            #[cfg(feature = "slipstream")]
            LwdClientKind::Engine(client) => client.$method($request).await,
        }
    };
}

pub struct LwdConn {
    conn: LwdClientKind,
    _client: TorHandle,
    runtime: PreferredRuntime,
}

impl LwdConn {
    /// Returns information about this lightwalletd instance and the blockchain.
    pub(crate) fn get_lightd_info(&mut self) -> anyhow::Result<service::LightdInfo> {
        Ok(self
            .runtime
            .clone()
            .block_on(async { lwd_call!(self.conn, get_lightd_info(service::Empty {})) })?
            .into_inner())
    }

    /// Fetches the height and hash of the block at the tip of the best chain.
    pub(crate) fn get_latest_block(&mut self) -> anyhow::Result<service::BlockId> {
        Ok(self
            .runtime
            .clone()
            .block_on(async { lwd_call!(self.conn, get_latest_block(service::ChainSpec {})) })?
            .into_inner())
    }

    /// Fetches the transaction with the given ID.
    pub(crate) fn get_transaction(&mut self, txid: TxId) -> anyhow::Result<(Vec<u8>, u64)> {
        let request = service::TxFilter {
            hash: txid.as_ref().to_vec(),
            ..Default::default()
        };

        let response = self
            .runtime
            .clone()
            .block_on(async { lwd_call!(self.conn, get_transaction(request)) })?
            .into_inner();

        Ok((response.data, response.height))
    }

    /// Submits a transaction to the Zcash network.
    pub(crate) fn send_transaction(&mut self, tx_bytes: Vec<u8>) -> anyhow::Result<()> {
        let request = service::RawTransaction {
            data: tx_bytes,
            ..Default::default()
        };

        let response = self
            .runtime
            .clone()
            .block_on(async { lwd_call!(self.conn, send_transaction(request)) })?
            .into_inner();

        if response.error_code == 0 {
            Ok(())
        } else {
            Err(anyhow!(
                "Failed to submit transaction ({}): {}",
                response.error_code,
                response.error_message
            ))
        }
    }

    /// Calls the given closure with UTXOS corresponding to the given t-address within the given
    /// block range.
    pub(crate) fn with_taddress_utxos<AccountId>(
        &mut self,
        params: &impl consensus::Parameters,
        address: TransparentAddress,
        start: Option<BlockHeight>,
        limit: Option<u32>,
        mut f: impl FnMut(WalletTransparentOutput<AccountId>) -> anyhow::Result<()>,
    ) -> anyhow::Result<()> {
        let request = service::GetAddressUtxosArg {
            addresses: vec![address.encode(params)],
            start_height: start.map_or(0, u64::from),
            max_entries: limit.unwrap_or(0),
        };

        self.runtime.clone().block_on(async {
            let mut utxos = lwd_call!(self.conn, get_address_utxos_stream(request))?.into_inner();

            while let Some(result) = utxos.message().await? {
                f(WalletTransparentOutput::from_parts(
                    OutPoint::new(result.txid[..].try_into()?, result.index.try_into()?),
                    TxOut::new(
                        Zatoshis::from_nonnegative_i64(result.value_zat)?,
                        Script(script::Code(result.script)),
                    ),
                    Some(BlockHeight::from(u32::try_from(result.height)?)),
                    // Account attribution isn't known at this raw address-level lightwalletd
                    // lookup — the caller resolves/attaches it when persisting the output.
                    None,
                    None,
                    None,
                )
                .ok_or(anyhow!(
                    "Received UTXO that doesn't correspond to a valid P2PKH or P2SH address"
                ))?)?;
            }

            Ok(())
        })
    }

    /// Calls the given closure with the transactions corresponding to the given t-address
    /// within the given block range, and the height of the main-chain block they are
    /// mined in (if any).
    pub(crate) fn with_taddress_transactions(
        &mut self,
        params: &impl consensus::Parameters,
        address: TransparentAddress,
        start: BlockHeight,
        end: Option<BlockHeight>,
        mut f: impl FnMut(Vec<u8>, Option<BlockHeight>) -> anyhow::Result<()>,
    ) -> anyhow::Result<()> {
        let request = service::TransparentAddressBlockFilter {
            address: address.encode(params),
            range: Some(service::BlockRange {
                start: Some(service::BlockId {
                    height: u32::from(start).into(),
                    ..Default::default()
                }),
                end: end.map(|height| service::BlockId {
                    height: u32::from(height).into(),
                    ..Default::default()
                }),
                pool_types: vec![],
            }),
        };

        self.runtime.clone().block_on(async {
            let mut txs = lwd_call!(self.conn, get_taddress_txids(request))?.into_inner();

            while let Some(tx) = txs.message().await? {
                let mined_height = match tx.height {
                    0 => None,
                    // TODO: Represent "not in main chain".
                    0xffff_ffff_ffff_ffff => None,
                    h => Some(BlockHeight::from_u32(h.try_into()?)),
                };

                f(tx.data, mined_height)?;
            }

            Ok(())
        })
    }

    /// Fetches the note commitment tree state corresponding to the given block.
    pub(crate) fn get_tree_state(
        &mut self,
        height: BlockHeight,
    ) -> anyhow::Result<service::TreeState> {
        let request = service::BlockId {
            height: u32::from(height).into(),
            ..Default::default()
        };

        Ok(self
            .runtime
            .clone()
            .block_on(async { lwd_call!(self.conn, get_tree_state(request)) })?
            .into_inner())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU32, Ordering};

    fn runtime() -> PreferredRuntime {
        // As in `tor_http.rs`: the runtime's TLS needs a process-wide rustls default.
        #[cfg(feature = "slipstream")]
        slipstream_core::tls::install_default_crypto_provider();
        PreferredRuntime::create().expect("runtime")
    }

    #[test]
    fn a_failed_attempt_is_retried_once() {
        let rt = runtime();
        let calls = AtomicU32::new(0);
        let res = rt.block_on(with_bounded_retry(
            &rt,
            CONNECT_ATTEMPTS,
            Duration::from_secs(5),
            "t",
            |n| {
                calls.fetch_add(1, Ordering::SeqCst);
                async move {
                    if n == 1 {
                        Err(TorConnectError::TimedOut {
                            what: "t",
                            after: Duration::ZERO,
                        })
                    } else {
                        Ok(n)
                    }
                }
            },
        ));
        assert_eq!(res.unwrap(), 2);
        assert_eq!(calls.load(Ordering::SeqCst), 2);
    }

    #[test]
    fn a_stuck_attempt_is_cut_and_the_total_is_bounded() {
        let rt = runtime();
        let calls = AtomicU32::new(0);
        let started = std::time::Instant::now();
        let res: Result<(), TorConnectError> = rt.block_on(with_bounded_retry(
            &rt,
            CONNECT_ATTEMPTS,
            Duration::from_millis(200),
            "t",
            |_| {
                calls.fetch_add(1, Ordering::SeqCst);
                std::future::pending()
            },
        ));
        let took = started.elapsed();
        assert!(matches!(
            res.unwrap_err(),
            TorConnectError::TimedOut { what: "t", .. }
        ));
        assert_eq!(calls.load(Ordering::SeqCst), CONNECT_ATTEMPTS);
        assert!(took >= Duration::from_millis(400), "{took:?}");
        assert!(took < Duration::from_secs(3), "{took:?}");
    }

    #[test]
    fn a_success_stops_at_once() {
        let rt = runtime();
        let calls = AtomicU32::new(0);
        let res = rt.block_on(with_bounded_retry(
            &rt,
            3,
            Duration::from_secs(5),
            "t",
            |n| {
                calls.fetch_add(1, Ordering::SeqCst);
                async move { Ok(n) }
            },
        ));
        assert_eq!(res.unwrap(), 1);
        assert_eq!(calls.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn an_error_another_attempt_cannot_help_is_not_retried() {
        let rt = runtime();
        let calls = AtomicU32::new(0);
        let res: Result<(), TorConnectError> = rt.block_on(with_bounded_retry(
            &rt,
            CONNECT_ATTEMPTS,
            Duration::from_secs(5),
            "t",
            |_| {
                calls.fetch_add(1, Ordering::SeqCst);
                async { Err(TorConnectError::InvalidEndpoint("no host".into())) }
            },
        ));
        assert!(matches!(res, Err(TorConnectError::InvalidEndpoint(_))));
        assert_eq!(calls.load(Ordering::SeqCst), 1);
    }

    #[cfg(feature = "slipstream")]
    #[test]
    fn a_rate_limit_is_kept_apart_and_not_retried_at_once() {
        let rt = runtime();
        let calls = AtomicU32::new(0);
        let res: Result<(), TorConnectError> = rt.block_on(with_bounded_retry(
            &rt,
            CONNECT_ATTEMPTS,
            Duration::from_secs(5),
            "t",
            |_| {
                calls.fetch_add(1, Ordering::SeqCst);
                async {
                    Err(TorConnectError::from_engine(SlipstreamError::RateLimited(
                        "back off".into(),
                    )))
                }
            },
        ));
        assert!(matches!(res, Err(TorConnectError::RateLimited(_))));
        assert_eq!(calls.load(Ordering::SeqCst), 1);
        assert!(matches!(
            TorConnectError::from_engine(SlipstreamError::Transport("x".into())),
            TorConnectError::Engine(_)
        ));
    }

    #[cfg(feature = "slipstream")]
    mod pool {
        use super::super::{IdentityPool, Stamp};
        use std::sync::Arc;
        use std::time::Duration;

        type Pool = IdentityPool<u32, String>;

        fn filled(key: &str, cfg: &Arc<String>, now: Stamp) -> Pool {
            let mut p = Pool::new();
            p.register(key);
            let n = p.reserve(key);
            for i in 0..n {
                p.built(key, i as u32, Arc::clone(cfg), now);
            }
            p
        }

        #[test]
        fn each_connection_is_handed_out_once() {
            let cfg = Arc::new("c".to_string());
            let now = Stamp::now();
            let mut p = filled("gw:443", &cfg, now);
            assert_eq!(p.ready_for("gw:443"), Pool::TARGET);
            let a = p.take("gw:443", &cfg, now).unwrap();
            let b = p.take("gw:443", &cfg, now).unwrap();
            assert_ne!(a, b, "two identities never get the same connection");
            assert!(p.take("gw:443", &cfg, now).is_none());
        }

        #[test]
        fn only_registered_endpoints_are_built_and_never_beyond_the_target() {
            let mut p = Pool::new();
            assert_eq!(p.reserve("other:443"), 0);
            p.register("gw:443");
            assert_eq!(p.reserve("gw:443"), Pool::TARGET);
            // Already being built: nothing more.
            assert_eq!(p.reserve("gw:443"), 0);
            p.failed("gw:443");
            assert_eq!(p.reserve("gw:443"), 1);
        }

        #[test]
        fn old_connections_are_dropped() {
            let cfg = Arc::new("c".to_string());
            let then = Stamp::now();
            let mut p = filled("gw:443", &cfg, then);
            let later = Stamp {
                mono: then.mono + Pool::MAX_AGE + Duration::from_secs(1),
                wall: then.wall + Pool::MAX_AGE + Duration::from_secs(1),
            };
            assert!(p.take("gw:443", &cfg, later).is_none());
            assert_eq!(p.ready_for("gw:443"), 0);
            assert_eq!(p.reserve("gw:443"), Pool::TARGET);
        }

        #[test]
        fn a_connection_is_old_once_the_wall_clock_says_so() {
            // The device slept: the monotonic clock barely moved, the wall clock did.
            let cfg = Arc::new("c".to_string());
            let then = Stamp::now();
            let mut p = filled("gw:443", &cfg, then);
            let after_sleep = Stamp {
                mono: then.mono + Duration::from_secs(1),
                wall: then.wall + Pool::MAX_AGE,
            };
            assert!(p.take("gw:443", &cfg, after_sleep).is_none());
            assert_eq!(p.ready_for("gw:443"), 0);
        }

        #[test]
        fn a_wall_clock_set_back_drops_the_connections() {
            let cfg = Arc::new("c".to_string());
            let then = Stamp::now();
            let mut p = filled("gw:443", &cfg, then);
            let set_back = Stamp {
                mono: then.mono,
                wall: then.wall - Duration::from_secs(60),
            };
            assert!(p.take("gw:443", &cfg, set_back).is_none());
        }

        #[test]
        fn a_new_configuration_drops_the_old_connections() {
            let old = Arc::new("old".to_string());
            let new = Arc::new("old".to_string());
            let now = Stamp::now();
            let mut p = filled("gw:443", &old, now);
            // Equal contents, another configuration object: not reused.
            assert!(p.take("gw:443", &new, now).is_none());
            assert_eq!(p.ready_for("gw:443"), 0);
        }

        #[test]
        fn endpoints_do_not_mix() {
            let cfg = Arc::new("c".to_string());
            let now = Stamp::now();
            let mut p = filled("a:443", &cfg, now);
            assert!(p.take("b:443", &cfg, now).is_none());
            assert_eq!(p.ready_for("a:443"), Pool::TARGET);
        }
    }

    #[test]
    fn the_client_timeouts_bound_the_connect_and_allow_a_slow_body() {
        // Timeouts has no getters; its Debug output is the only view of the values.
        let t = format!("{:?}", client_timeouts());
        assert!(t.contains("connect: 15s"), "{t}");
        assert!(t.contains("response_body: 300s"), "{t}");
        assert!(t.contains("request: 60s"), "{t}");
    }
}
