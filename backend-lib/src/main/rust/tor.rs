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
use slipstream_core::{Endpoint as EngineEndpoint, connector::TorConn, grpc::LwdClient};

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

/// Runs `attempt` up to `attempts` times, each bounded by `per_attempt`, until one succeeds. The
/// closure gets the attempt number (from 1) and must open a fresh circuit each time. Returns the
/// last error. The total is bounded by `attempts * per_attempt`.
pub(crate) async fn with_bounded_retry<R, T, F, Fut>(
    runtime: &R,
    attempts: u32,
    per_attempt: Duration,
    what: &str,
    mut attempt: F,
) -> anyhow::Result<T>
where
    R: SleepProvider,
    F: FnMut(u32) -> Fut,
    Fut: Future<Output = anyhow::Result<T>>,
{
    let mut last = anyhow!("{what}: no attempt made");
    for n in 1..=attempts.max(1) {
        match runtime.timeout(per_attempt, attempt(n)).await {
            Ok(Ok(v)) => return Ok(v),
            Ok(Err(e)) => last = e,
            Err(_) => {
                last = anyhow!(
                    "{what}: attempt timed out after {} s",
                    per_attempt.as_secs()
                )
            }
        }
        if n < attempts {
            tracing::info!(attempt = n, error = %last, "{what}: retrying on a fresh circuit");
        }
    }
    Err(last)
}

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
    #[cfg(feature = "slipstream")]
    client_trace_prefix: Option<String>,
}

impl TorRuntime {
    #[tracing::instrument]
    pub(crate) fn create(
        tor_dir: &Path,
        client_trace_prefix: Option<String>,
    ) -> anyhow::Result<Self> {
        let runtime = PreferredRuntime::create()?;
        let client = runtime.block_on(async {
            Client::create_with_timeouts(
                tor_dir,
                // Android apps are run in sandboxes, so we ca rely on them for enforcing
                // that only the app can access its Tor data.
                |permissions: &mut fs_mistrust::MistrustBuilder| {
                    permissions.dangerously_trust_everyone();
                },
                client_timeouts(),
            )
            .await
        })?;
        Ok(Self {
            runtime,
            client,
            tor_dir: tor_dir.to_path_buf(),
            #[cfg(feature = "slipstream")]
            ohttp_tor: Arc::new(Mutex::new(None)),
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
    fn ohttp_tor_conn(&self) -> anyhow::Result<TorConn> {
        let mut slot = self
            .ohttp_tor
            .lock()
            .map_err(|_| anyhow!("OHTTP Tor client lock poisoned"))?;
        if let Some(t) = slot.as_ref() {
            return Ok(t.clone());
        }
        tracing::info!("bootstrapping arti client for OHTTP-over-Tor (FFI Tor runtime)");
        let tor_dir = self.tor_dir.clone();
        let client_trace_prefix = self.client_trace_prefix.clone();
        let conn = self
            .runtime
            .block_on(async { TorConn::bootstrap(&tor_dir, true, client_trace_prefix).await })
            .map_err(|e| anyhow!("OHTTP-over-Tor bootstrap: {e}"))?;
        *slot = Some(conn.clone());
        Ok(conn)
    }

    /// OHTTP gateway endpoint: HPKE-encapsulated RPCs whose relay leg is an isolated Tor stream.
    #[cfg(feature = "slipstream")]
    fn connect_ohttp_over_tor(&self, endpoint: &Uri) -> anyhow::Result<LwdConn> {
        let host = endpoint
            .host()
            .ok_or_else(|| anyhow!("lightwalletd endpoint without host"))?
            .to_string();
        let tls = endpoint.scheme_str() != Some("http");
        let ep = EngineEndpoint {
            host,
            port: endpoint.port_u16().unwrap_or(if tls { 443 } else { 80 }),
            tls,
        };
        // The engine's clients read the version 2 envelope through the SDK's verifiers; never
        // without them (`slipstream/envelope.rs`).
        crate::slipstream::envelope::hand_off()?;
        let tor = self.ohttp_tor_conn()?;
        tracing::info!(gateway = %ep.host, "FFI Tor client: connecting via OHTTP over Tor");
        let networks = crate::ohttp_config::installed_networks();
        // `connect_isolated` draws a fresh isolated circuit on every call.
        let conn = self.runtime.block_on(with_bounded_retry(
            &self.runtime,
            CONNECT_ATTEMPTS,
            GATEWAY_CONNECT_TIMEOUT,
            "OHTTP-over-Tor connect",
            |_| async {
                tor.connect_isolated(&networks, &ep)
                    .await
                    .map_err(|e| anyhow!("OHTTP-over-Tor connect: {e}"))
            },
        ))?;
        Ok(LwdConn {
            runtime: self.runtime.clone(),
            _client: TorHandle::Engine(tor),
            conn: LwdClientKind::Engine(conn),
        })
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
    }

    /// Connects to the lightwalletd server at the given endpoint.
    ///
    /// Each connection returned by this method is isolated from any other Tor usage.
    pub(crate) fn connect_to_lightwalletd(&self, endpoint: Uri) -> anyhow::Result<LwdConn> {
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
                        .await?;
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
                        Err(anyhow!("bad circuit"))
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
        let res: anyhow::Result<()> = rt.block_on(with_bounded_retry(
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
        assert!(res.unwrap_err().to_string().contains("timed out"));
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
    fn the_client_timeouts_bound_the_connect_and_allow_a_slow_body() {
        // Timeouts has no getters; its Debug output is the only view of the values.
        let t = format!("{:?}", client_timeouts());
        assert!(t.contains("connect: 15s"), "{t}");
        assert!(t.contains("response_body: 300s"), "{t}");
        assert!(t.contains("request: 60s"), "{t}");
    }
}
