//! The OHTTP configuration the app installs once at startup.
//!
//! The library carries no OHTTP endpoint or key, neither in its sources nor from its build. The
//! app passes the configuration of mainnet and testnet in through
//! `cash.z.ecc.android.sdk.Ohttp.configure`, which reaches [`install`] through
//! `RustOhttpTool.nativeConfigure`. Every OHTTP path of the library reads it through
//! [`installed_networks`]: the key-configuration check and the relay and DNS lookups of the Kotlin
//! transport (`ohttp.rs`), the gateway classification of the Tor paths (`tor.rs`), each start of
//! the Slipstream engine and its restore anchor (`slipstream/`), the relay health exports
//! (`slipstream/health.rs`) and each voting session as it opens (`voting/`).
//!
//! The gateway host lists ([`installed_third_party_hosts`]) are kept with the configuration and are
//! built when it is installed, from the compiled bootstrap list (`ohttp_hosts.rs`).
//!
//! The configuration is set once per process: the first successful install wins, an identical
//! one later is accepted and changes nothing, a different one is refused. Until it is installed,
//! and for a network passed as null, OHTTP is off: no host is that network's gateway, so its
//! servers are plain servers.
//!
//! **Relay weights version 2.** A network with the version 2 envelope on and a well-formed
//! `relay_weights_pubkey_pq` (`ohttp_pq::configure_envelope_v2` passes it here,
//! [`set_relay_weights_v2`]) gets the key on its installed `OhttpConfig`
//! (`with_relay_weights_pq_key`, which also needs the network's Ed25519 relay weights key): its
//! relays' shares and exclusions then come from version 2 objects only, taken from the version 2
//! envelopes it accepts (`ohttp_pq::accept_envelope_v2`), never from a version 1 block. Its state
//! (the newest object and the rollback floor) is kept in
//! `<state directory>/ohttp-relay-weights-v2-<network>.bin` (`FileRelayWeightsStorage`: one writer
//! per process, mode 0600), loaded once per process. Nothing here fails a request: a key the crate
//! refuses leaves the network on version 1 relay weights (logged by name); a state file that cannot
//! be opened, read or written is logged and the state is kept in memory (the app's own shares
//! until an object is taken, the floor in memory still refusing older objects). The installed
//! networks, with the key, are what every reader (the Kotlin transport and the engine) gets, so
//! there is one relay weights state per network and process.

use std::path::PathBuf;
use std::sync::{Arc, LazyLock, Mutex, PoisonError, RwLock};

use anyhow::anyhow;
use jni::{
    JNIEnv,
    objects::{JClass, JString},
    sys::{JNI_FALSE, jboolean, jstring},
};
use zodl_ohttp_client::{
    Network, OhttpConfig, OhttpConfigParams, OhttpNetworks, RelayWeightsStatus,
    RelayWeightsV2Event, RelayWeightsV2Loaded, set_relay_weights_v2_observer,
};

use crate::ohttp_hosts::HostLists;
use crate::utils::{catch_unwind, exception::unwrap_exc_or, java_nullable_string_to_rust};

/// The installed configuration together with the gateway host lists that belong to it.
#[derive(Clone)]
struct Installed {
    /// The configuration as the app installed it (what a later install is compared with).
    base: Arc<OhttpNetworks>,
    /// `base` with the version 2 relay weights keys of [`set_relay_weights_v2`]: what is read.
    networks: Arc<OhttpNetworks>,
    hosts: Arc<HostLists>,
}

impl Installed {
    /// The pair for `networks`, whose host lists start from the compiled bootstrap list.
    fn new(networks: OhttpNetworks) -> Self {
        let base = Arc::new(networks);
        Self::with(Arc::clone(&base), base)
    }

    /// The configuration installed as `base`, read as `networks`.
    fn with(base: Arc<OhttpNetworks>, networks: Arc<OhttpNetworks>) -> Self {
        let hosts = Arc::new(HostLists::bootstrapped(Arc::clone(&networks)));
        Self {
            base,
            networks,
            hosts,
        }
    }
}

/// The installed configuration and its host lists, `None` until [`install`] succeeds. Never edited
/// in place, so a reader that keeps an `Arc` keeps one complete configuration.
static INSTALLED: RwLock<Option<Installed>> = RwLock::new(None);

/// What the readers return while nothing is installed: both networks off.
static OFF: LazyLock<Installed> = LazyLock::new(|| Installed::new(OhttpNetworks::default()));

/// The configuration installed now; both networks are off until one is installed. A caller that
/// looks up more than one thing reads it once and keeps the `Arc`, so that its lookups agree.
pub(crate) fn installed_networks() -> Arc<OhttpNetworks> {
    read_installed().networks
}

/// The gateway host lists installed now, which belong to the configuration of
/// [`installed_networks`] (`networks()` of the lists is that very `Arc`). Both networks are off
/// until a configuration is installed. They are built when it is, so they start from the bootstrap
/// list.
pub(crate) fn installed_third_party_hosts() -> Arc<HostLists> {
    read_installed().hosts
}

/// Whether the app's configuration is installed (by [`install`]; OHTTP may still be off for both
/// networks).
#[cfg(feature = "slipstream")]
pub(crate) fn is_installed() -> bool {
    INSTALLED
        .read()
        .unwrap_or_else(PoisonError::into_inner)
        .is_some()
}

fn read_installed() -> Installed {
    INSTALLED
        .read()
        .unwrap_or_else(PoisonError::into_inner)
        .as_ref()
        .map_or_else(|| OFF.clone(), Installed::clone)
}

/// Why [`install`] refused a configuration. Neither message carries a configured value.
#[derive(Debug)]
pub(crate) enum InstallError {
    /// A value breaks its rule, or the two networks share one: names the network, the field
    /// and the rule.
    Invalid(String),
    /// Another configuration is already installed; it stays.
    AlreadyInstalled,
}

impl std::fmt::Display for InstallError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            InstallError::Invalid(message) => f.write_str(message),
            InstallError::AlreadyInstalled => f.write_str(
                "OHTTP configuration: a different configuration is already installed; it is set once per process",
            ),
        }
    }
}

/// The configuration of one network as the app passed it: gateway host, relay URL, key DNS name,
/// signing key and relay weights key, or none (`None`, OHTTP off for that network). The first four
/// are required; the relay weights key may be empty (no key: no relay weights block is read).
pub(crate) type NetworkValues = Option<[String; 5]>;

/// Checks the values of both networks and installs them, once per process.
///
/// Each network has all four required values (and an optional relay weights key) or none,
/// every value is checked by `zodl-ohttp-client`'s rule for it, and the two networks share no value (ignoring ASCII case). Values are taken as
/// given (the relay URL is kept in its canonical form, which `OhttpConfig::relay_url` returns);
/// the Kotlin API trims them and lower-cases the host names before they get here.
/// Installing a configuration equal to the installed one succeeds and changes nothing. The
/// relay weights state of the networks that read version 2 objects is opened through `files`.
pub(crate) fn install(
    files: &dyn crate::ohttp_state_files::StateFiles,
    mainnet: NetworkValues,
    testnet: NetworkValues,
) -> Result<(), InstallError> {
    let networks = networks_from(mainnet, testnet).map_err(InstallError::Invalid)?;
    let mut installed = INSTALLED.write().unwrap_or_else(PoisonError::into_inner);
    match installed.as_ref() {
        None => {
            // Published with the version 2 relay weights keys and with their state loaded, so
            // that no reader gets the configuration before the stored exclusions apply.
            *installed = Some(effective_installed(files, Arc::new(networks)));
        }
        Some(current) if *current.base == networks => return Ok(()),
        Some(_) => return Err(InstallError::AlreadyInstalled),
    }
    Ok(())
}

// --- Relay weights version 2 --------------------------------------------------------------------

/// A network's version 2 relay weights settings: the key (`relay_weights_pubkey_pq`, its
/// generation and hex) and the directory its state file is kept in.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct RelayWeightsV2 {
    pub(crate) dir: PathBuf,
    pub(crate) generation: u64,
    pub(crate) hex: String,
}

/// The settings of [`set_relay_weights_v2`], per network (mainnet, testnet).
static RELAY_WEIGHTS_V2: RwLock<[Option<RelayWeightsV2>; 2]> = RwLock::new([None, None]);

/// The state files loaded in this process: network, file, key and relay list. A file is opened
/// once (its writer lock is held for the life of the process).
static LOADED: Mutex<Vec<LoadedState>> = Mutex::new(Vec::new());

/// One loaded state: what it was loaded for.
#[derive(PartialEq, Eq)]
struct LoadedState {
    network: Network,
    /// The state file.
    path: PathBuf,
    /// The relay weights key, `<generation>:<hex>`.
    key: String,
    /// The URLs of the network's relays, in the order of the configuration.
    relays: Vec<String>,
}

fn weights_slot(network: Network) -> usize {
    match network {
        Network::Mainnet => 0,
        Network::Testnet => 1,
    }
}

/// The file of `network`'s version 2 relay weights state in `dir`.
pub(crate) fn relay_weights_state_path(dir: &std::path::Path, network: Network) -> PathBuf {
    dir.join(format!("ohttp-relay-weights-v2-{}.bin", network.as_str()))
}

/// Sets the networks' version 2 relay weights settings (`None`: version 1 relay weights) and
/// applies them to the installed configuration (now, or when it is installed). Their state
/// files are opened through `files`.
pub(crate) fn set_relay_weights_v2(
    files: &dyn crate::ohttp_state_files::StateFiles,
    mainnet: Option<RelayWeightsV2>,
    testnet: Option<RelayWeightsV2>,
) {
    *RELAY_WEIGHTS_V2
        .write()
        .unwrap_or_else(PoisonError::into_inner) = [mainnet, testnet];
    refresh_relay_weights_v2(files);
}

/// `base` with the version 2 relay weights key of each network that has settings. A key the
/// crate refuses (no Ed25519 relay weights key on the network, say) leaves the network as it is,
/// logged by name.
fn with_relay_weights_v2(
    base: &OhttpNetworks,
    weights: &[Option<RelayWeightsV2>; 2],
) -> OhttpNetworks {
    let config = |network: Network| {
        let config = base.get(network)?.clone();
        let Some(w) = &weights[weights_slot(network)] else {
            return Some(config);
        };
        match config
            .clone()
            .with_relay_weights_pq_key(w.generation, &w.hex)
        {
            Ok(with_key) => Some(with_key),
            Err(error) => {
                tracing::warn!(
                    network = network.as_str(),
                    field = "relay_weights_pubkey_pq",
                    reason = %error,
                    "OHTTP relay weights version 2 off"
                );
                Some(config)
            }
        }
    };
    OhttpNetworks::new(config(Network::Mainnet), config(Network::Testnet)).unwrap_or_else(|error| {
        // For one: both networks carry the same post-quantum relay weights key.
        tracing::warn!(
            field = "relay_weights_pubkey_pq",
            reason = %error,
            "OHTTP relay weights version 2 off for both networks"
        );
        base.clone()
    })
}

/// Logs a relay weights state event by name (never a value).
fn log_relay_weights_v2_event(event: RelayWeightsV2Event) {
    tracing::warn!(event = ?event, "OHTTP relay weights version 2 state");
}

/// `base` as it is installed: read with the version 2 relay weights keys of
/// [`set_relay_weights_v2`], the state of each network that reads version 2 relay weights
/// loaded (once per process) before this returns. The caller holds the lock of the installed
/// configuration and publishes the result, so the state is in place before any reader has the
/// configuration (the crate keeps it by the keys and the relay list, not by the instance).
fn effective_installed(
    files: &dyn crate::ohttp_state_files::StateFiles,
    base: Arc<OhttpNetworks>,
) -> Installed {
    static OBSERVER: std::sync::Once = std::sync::Once::new();
    OBSERVER.call_once(|| {
        set_relay_weights_v2_observer(log_relay_weights_v2_event);
    });
    let weights = RELAY_WEIGHTS_V2
        .read()
        .unwrap_or_else(PoisonError::into_inner)
        .clone();
    let networks = with_relay_weights_v2(&base, &weights);
    for network in [Network::Mainnet, Network::Testnet] {
        let (Some(w), Some(config)) = (
            &weights[weights_slot(network)],
            networks
                .get(network)
                .filter(|c| c.relay_weights_pq_key().is_some()),
        ) else {
            continue;
        };
        load_relay_weights_v2(files, network, config, w);
    }
    if networks == *base {
        Installed::with(Arc::clone(&base), base)
    } else {
        Installed::with(base, Arc::new(networks))
    }
}

/// Applies the settings of [`set_relay_weights_v2`] to the installed configuration (after they
/// changed), its relay weights states loaded first. The installed configuration and its host
/// lists stay as they are when the result is the same.
fn refresh_relay_weights_v2(files: &dyn crate::ohttp_state_files::StateFiles) {
    let mut installed = INSTALLED.write().unwrap_or_else(PoisonError::into_inner);
    let Some(current) = installed.as_ref() else {
        return;
    };
    let next = effective_installed(files, Arc::clone(&current.base));
    if *next.networks != *current.networks {
        *installed = Some(next);
    }
}

/// Loads `network`'s state from its file in `w.dir` into the crate's relay weights state of
/// `config`, unless this process loaded it already. A file that cannot be opened (another writer
/// holds it, the directory is gone) is logged: the state is then kept in memory only. The file
/// is opened through `files`.
fn load_relay_weights_v2(
    files: &dyn crate::ohttp_state_files::StateFiles,
    network: Network,
    config: &OhttpConfig,
    w: &RelayWeightsV2,
) {
    let path = relay_weights_state_path(&w.dir, network);
    let id = LoadedState {
        network,
        path: path.clone(),
        key: format!("{}:{}", w.generation, w.hex),
        relays: config.relays().iter().map(|r| r.url().to_owned()).collect(),
    };
    let mut loaded = LOADED.lock().unwrap_or_else(PoisonError::into_inner);
    if loaded.contains(&id) {
        return;
    }
    let storage = match files.open_relay_weights(&path) {
        Ok(storage) => storage,
        Err(error) => {
            tracing::warn!(
                network = network.as_str(),
                reason = %error,
                "OHTTP relay weights version 2 state file unavailable; the state is kept in memory"
            );
            return;
        }
    };
    match config.load_relay_weights_v2(network, Arc::new(storage)) {
        Ok(found) => {
            let found = match found {
                RelayWeightsV2Loaded::Empty => "nothing stored",
                RelayWeightsV2Loaded::Held(_) => "a valid object",
                RelayWeightsV2Loaded::Expired => "an expired object (the floor only)",
                RelayWeightsV2Loaded::OtherRelease => "a record of another release (ignored)",
                RelayWeightsV2Loaded::Unusable => "an unusable record (ignored)",
                RelayWeightsV2Loaded::ReadFailed => "a read failure (nothing held)",
                _ => "another outcome",
            };
            tracing::info!(
                network = network.as_str(),
                found,
                "OHTTP relay weights version 2 state loaded"
            );
            loaded.push(id);
        }
        Err(refused) => tracing::warn!(
            network = network.as_str(),
            reason = %refused,
            "OHTTP relay weights version 2 state not loaded"
        ),
    }
}

/// The validated configuration of both networks, or the message of the first value refused.
fn networks_from(mainnet: NetworkValues, testnet: NetworkValues) -> Result<OhttpNetworks, String> {
    let mainnet = network_config(Network::Mainnet, mainnet)?;
    let testnet = network_config(Network::Testnet, testnet)?;
    OhttpNetworks::new(mainnet, testnet).map_err(|error| error.to_string())
}

fn network_config(network: Network, values: NetworkValues) -> Result<Option<OhttpConfig>, String> {
    let Some(
        [
            gateway_host,
            relay_url,
            keys_dns_name,
            signing_pubkey,
            relay_weights_pubkey,
        ],
    ) = values
    else {
        return Ok(None);
    };
    let named = |error: &dyn std::fmt::Display| format!("{}: {error}", network.as_str());
    let config = OhttpConfig::new(OhttpConfigParams {
        gateway_host: &gateway_host,
        relay_url: &relay_url,
        keys_dns_name: &keys_dns_name,
        signing_pubkey: &signing_pubkey,
    })
    .map_err(|error| named(&error))?;
    // An empty key is none: the configuration is exactly as without one.
    config
        .with_relay_weights_key(&relay_weights_pubkey)
        .map(Some)
        .map_err(|error| named(&error))
}

/// The five values of one network from the JVM, `None` when the gateway host is null (OHTTP off
/// for the network). A null among the other three required ones, with a gateway host set, is an
/// empty value, which [`OhttpConfig::new`] refuses by name; a null relay weights key is none.
fn jni_network_values(env: &mut JNIEnv, values: [&JString; 5]) -> anyhow::Result<NetworkValues> {
    let [
        gateway_host,
        relay_url,
        keys_dns_name,
        signing_pubkey,
        relay_weights_pubkey,
    ] = values;
    let Some(gateway_host) = java_nullable_string_to_rust(env, gateway_host)? else {
        return Ok(None);
    };
    let relay_url = java_nullable_string_to_rust(env, relay_url)?.unwrap_or_default();
    let keys_dns_name = java_nullable_string_to_rust(env, keys_dns_name)?.unwrap_or_default();
    let signing_pubkey = java_nullable_string_to_rust(env, signing_pubkey)?.unwrap_or_default();
    let relay_weights_pubkey =
        java_nullable_string_to_rust(env, relay_weights_pubkey)?.unwrap_or_default();
    Ok(Some([
        gateway_host,
        relay_url,
        keys_dns_name,
        signing_pubkey,
        relay_weights_pubkey,
    ]))
}

/// Installs the OHTTP configuration of mainnet and testnet for the process (see [`install`]). A
/// null gateway host turns OHTTP off for that network. Throws `IllegalArgumentException` when a
/// value breaks its rule (the message names the network, the field and the rule, never the
/// value) and `IllegalStateException` when a different configuration is already installed; in
/// both cases nothing changes.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeConfigure<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    mainnet_gateway_host: JString<'local>,
    mainnet_relay_url: JString<'local>,
    mainnet_keys_dns_name: JString<'local>,
    mainnet_signing_pubkey: JString<'local>,
    mainnet_relay_weights_pubkey: JString<'local>,
    testnet_gateway_host: JString<'local>,
    testnet_relay_url: JString<'local>,
    testnet_keys_dns_name: JString<'local>,
    testnet_signing_pubkey: JString<'local>,
    testnet_relay_weights_pubkey: JString<'local>,
) {
    let res = catch_unwind(&mut env, |env| {
        let mainnet = jni_network_values(
            env,
            [
                &mainnet_gateway_host,
                &mainnet_relay_url,
                &mainnet_keys_dns_name,
                &mainnet_signing_pubkey,
                &mainnet_relay_weights_pubkey,
            ],
        )?;
        let testnet = jni_network_values(
            env,
            [
                &testnet_gateway_host,
                &testnet_relay_url,
                &testnet_keys_dns_name,
                &testnet_signing_pubkey,
                &testnet_relay_weights_pubkey,
            ],
        )?;
        install(
            &crate::ohttp_state_files::SystemStateFiles,
            mainnet,
            testnet,
        )
        .map_err(|error| {
            let class = match error {
                InstallError::Invalid(_) => "java/lang/IllegalArgumentException",
                InstallError::AlreadyInstalled => "java/lang/IllegalStateException",
            };
            let message = error.to_string();
            // A pending exception wins over the generic one `unwrap_exc_or` would throw.
            let _ = env.throw_new(class, &message);
            anyhow!(message)
        })?;
        // The configuration is complete now (the post-quantum settings come first): the sync
        // engine gets the version 2 verifiers before anything can start it. Should it refuse
        // them, every engine entry point tries again and fails closed (`slipstream/envelope.rs`).
        #[cfg(feature = "slipstream")]
        if let Err(reason) = crate::slipstream::envelope::hand_off() {
            tracing::error!(%reason, "OHTTP version 2 settings not taken by the sync engine");
        }
        Ok(())
    });
    unwrap_exc_or(&mut env, res, ())
}

/// The id of the relay weights block in force for testnet (`is_testnet`) or mainnet, for a
/// diagnostics screen; empty when the relays have the app's own (equal) shares: no key, no valid
/// block held, or OHTTP off for the network.
pub(crate) fn relay_weights_block_id(is_testnet: bool) -> String {
    let network = if is_testnet {
        Network::Testnet
    } else {
        Network::Mainnet
    };
    match installed_networks()
        .get(network)
        .map(OhttpConfig::relay_weights)
    {
        Some(RelayWeightsStatus::Block(block)) => block.id(),
        _ => String::new(),
    }
}

/// [`relay_weights_block_id`] for the JVM: never null.
#[unsafe(no_mangle)]
pub extern "C" fn Java_cash_z_ecc_android_sdk_internal_jni_RustOhttpTool_nativeRelayWeightsBlockId<
    'local,
>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    is_testnet: jboolean,
) -> jstring {
    let res = catch_unwind(&mut env, |env| {
        Ok(env
            .new_string(relay_weights_block_id(is_testnet != JNI_FALSE))?
            .into_raw())
    });
    unwrap_exc_or(&mut env, res, std::ptr::null_mut())
}

/// Serializes the tests that install a configuration or read the installed one: it is
/// process-wide, and the test harness runs tests on parallel threads of one process. Every test
/// that touches it holds [`InstalledGuard`] for its whole body.
#[cfg(test)]
static TEST_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

/// Exclusive use of the installed configuration for one test; the one installed before is put
/// back when the guard drops, also after a failed test.
#[cfg(test)]
pub(crate) struct InstalledGuard {
    _lock: std::sync::MutexGuard<'static, ()>,
    previous: Option<Installed>,
}

#[cfg(test)]
impl Drop for InstalledGuard {
    fn drop(&mut self) {
        *INSTALLED.write().unwrap_or_else(PoisonError::into_inner) = self.previous.take();
    }
}

#[cfg(test)]
impl InstalledGuard {
    /// Replaces the installed configuration for this test, bypassing set-once.
    pub(crate) fn set(&self, networks: Option<OhttpNetworks>) {
        *INSTALLED.write().unwrap_or_else(PoisonError::into_inner) = networks.map(Installed::new);
    }
}

/// Takes the installed configuration for the calling test, starting with none installed.
#[cfg(test)]
pub(crate) fn lock_installed() -> InstalledGuard {
    let lock = TEST_LOCK.lock().unwrap_or_else(PoisonError::into_inner);
    let previous = INSTALLED
        .write()
        .unwrap_or_else(PoisonError::into_inner)
        .take();
    InstalledGuard {
        _lock: lock,
        previous,
    }
}

/// The example configuration of the tests: RFC 2606 names, and the public keys of RFC 8032 §7.1
/// TEST 1 (mainnet) and TEST 2 (testnet) as signing keys.
#[cfg(test)]
pub(crate) mod example {
    use zodl_ohttp_client::{OhttpConfig, OhttpConfigParams, OhttpNetworks};

    pub(crate) const MAINNET: OhttpConfigParams<'static> = OhttpConfigParams {
        gateway_host: "ohttp-gateway.example",
        relay_url: "https://relay-mainnet.example/relay",
        keys_dns_name: "mainnet.ohttp-keys.example",
        signing_pubkey: "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
    };

    pub(crate) const TESTNET: OhttpConfigParams<'static> = OhttpConfigParams {
        gateway_host: "ohttp-gateway-testnet.example",
        relay_url: "https://relay-testnet.example/relay",
        keys_dns_name: "testnet.ohttp-keys.example",
        signing_pubkey: "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c",
    };

    pub(crate) fn config(params: OhttpConfigParams<'_>) -> OhttpConfig {
        OhttpConfig::new(params).expect("valid example values")
    }

    /// Both networks on, with the example values.
    pub(crate) fn networks() -> OhttpNetworks {
        OhttpNetworks::new(Some(config(MAINNET)), Some(config(TESTNET))).expect("example networks")
    }

    /// Example relay weights keys: the public keys of RFC 8032 §7.1 TEST 3 (mainnet) and
    /// TEST 1024 (testnet), distinct from the signing keys above.
    pub(crate) const MAINNET_WEIGHTS_KEY: &str =
        "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025";
    pub(crate) const TESTNET_WEIGHTS_KEY: &str =
        "278117fc144c72340f67d0f2316e8386ceffbf2b2428c9c51fef7c597f1d426e";

    /// The values of `params` without a relay weights key, as [`super::install`] takes them.
    pub(crate) fn values(params: OhttpConfigParams<'_>) -> super::NetworkValues {
        values_with_weights_key(params, "")
    }

    /// The values of `params` with the relay weights key `key`.
    pub(crate) fn values_with_weights_key(
        params: OhttpConfigParams<'_>,
        key: &str,
    ) -> super::NetworkValues {
        Some([
            params.gateway_host.to_string(),
            params.relay_url.to_string(),
            params.keys_dns_name.to_string(),
            params.signing_pubkey.to_string(),
            key.to_string(),
        ])
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use example::{
        MAINNET, MAINNET_WEIGHTS_KEY, TESTNET, TESTNET_WEIGHTS_KEY, values, values_with_weights_key,
    };

    #[test]
    fn nothing_installed_means_ohttp_off() {
        let _guard = lock_installed();
        let networks = installed_networks();
        assert!(networks.get(Network::Mainnet).is_none());
        assert!(networks.get(Network::Testnet).is_none());
        assert_eq!(networks.relay_for(MAINNET.gateway_host), None);
    }

    #[test]
    fn a_valid_configuration_is_installed_and_read_back() {
        let _guard = lock_installed();
        install(
            &crate::ohttp_state_files::SystemStateFiles,
            values(MAINNET),
            None,
        )
        .unwrap();
        let networks = installed_networks();
        assert_eq!(
            networks.relay_for(MAINNET.gateway_host),
            Some(MAINNET.relay_url)
        );
        assert!(networks.get(Network::Testnet).is_none());
    }

    #[test]
    fn the_configuration_is_set_once() {
        let _guard = lock_installed();
        install(
            &crate::ohttp_state_files::SystemStateFiles,
            values(MAINNET),
            values(TESTNET),
        )
        .unwrap();
        // The same configuration again: accepted, nothing changes.
        install(
            &crate::ohttp_state_files::SystemStateFiles,
            values(MAINNET),
            values(TESTNET),
        )
        .unwrap();
        // A different one: refused, the first stays.
        assert!(matches!(
            install(
                &crate::ohttp_state_files::SystemStateFiles,
                values(MAINNET),
                None
            ),
            Err(InstallError::AlreadyInstalled)
        ));
        assert_eq!(
            installed_networks().relay_for(TESTNET.gateway_host),
            Some(TESTNET.relay_url)
        );
    }

    #[test]
    fn both_networks_off_is_a_configuration_too() {
        let _guard = lock_installed();
        install(&crate::ohttp_state_files::SystemStateFiles, None, None).unwrap();
        assert!(matches!(
            install(
                &crate::ohttp_state_files::SystemStateFiles,
                values(MAINNET),
                None
            ),
            Err(InstallError::AlreadyInstalled)
        ));
        assert_eq!(installed_networks().relay_for(MAINNET.gateway_host), None);
    }

    #[test]
    fn an_invalid_value_is_refused_by_name_without_the_value_and_installs_nothing() {
        let _guard = lock_installed();
        let upper = Some([
            "OHTTP-GATEWAY.example".to_string(),
            MAINNET.relay_url.to_string(),
            MAINNET.keys_dns_name.to_string(),
            MAINNET.signing_pubkey.to_string(),
            String::new(),
        ]);
        let Err(InstallError::Invalid(message)) =
            install(&crate::ohttp_state_files::SystemStateFiles, upper, None)
        else {
            panic!("an upper-case gateway host must be refused");
        };
        assert!(message.starts_with("mainnet: "), "{message}");
        assert!(!message.contains("OHTTP-GATEWAY"), "{message}");
        let padded = Some([
            MAINNET.gateway_host.to_string(),
            MAINNET.relay_url.to_string(),
            MAINNET.keys_dns_name.to_string(),
            format!("{}\n", MAINNET.signing_pubkey),
            String::new(),
        ]);
        assert!(matches!(
            install(&crate::ohttp_state_files::SystemStateFiles, padded, None),
            Err(InstallError::Invalid(_))
        ));
        let missing = Some([
            MAINNET.gateway_host.to_string(),
            String::new(),
            MAINNET.keys_dns_name.to_string(),
            MAINNET.signing_pubkey.to_string(),
            String::new(),
        ]);
        assert!(matches!(
            install(&crate::ohttp_state_files::SystemStateFiles, missing, None),
            Err(InstallError::Invalid(_))
        ));
        // Nothing was installed: a valid configuration still is.
        install(
            &crate::ohttp_state_files::SystemStateFiles,
            values(MAINNET),
            None,
        )
        .unwrap();
    }

    #[test]
    fn the_two_networks_must_not_share_a_value() {
        let _guard = lock_installed();
        let shared = Some([
            TESTNET.gateway_host.to_string(),
            TESTNET.relay_url.to_string(),
            TESTNET.keys_dns_name.to_string(),
            MAINNET.signing_pubkey.to_string(),
            String::new(),
        ]);
        assert!(matches!(
            install(
                &crate::ohttp_state_files::SystemStateFiles,
                values(MAINNET),
                shared
            ),
            Err(InstallError::Invalid(_))
        ));
        assert!(installed_networks().get(Network::Mainnet).is_none());
    }

    #[test]
    fn no_relay_weights_key_is_off() {
        let _guard = lock_installed();
        install(
            &crate::ohttp_state_files::SystemStateFiles,
            values(MAINNET),
            values(TESTNET),
        )
        .unwrap();
        let networks = installed_networks();
        let mainnet = networks.get(Network::Mainnet).unwrap();
        assert!(mainnet.relay_weights_key().is_none());
        assert!(matches!(
            mainnet.relay_weights(),
            RelayWeightsStatus::AppDefaults
        ));
        assert_eq!(*mainnet, example::config(MAINNET));
        assert_eq!(relay_weights_block_id(false), "");
        assert_eq!(relay_weights_block_id(true), "");
    }

    #[test]
    fn a_valid_relay_weights_key_is_set() {
        let _guard = lock_installed();
        install(
            &crate::ohttp_state_files::SystemStateFiles,
            values_with_weights_key(MAINNET, MAINNET_WEIGHTS_KEY),
            values_with_weights_key(TESTNET, TESTNET_WEIGHTS_KEY),
        )
        .unwrap();
        let networks = installed_networks();
        for network in [Network::Mainnet, Network::Testnet] {
            let config = networks.get(network).unwrap();
            assert!(config.relay_weights_key().is_some());
            // No block held yet: the app's shares.
            assert!(matches!(
                config.relay_weights(),
                RelayWeightsStatus::AppDefaults
            ));
        }
        assert_eq!(relay_weights_block_id(false), "");
        // The relays are those of the configuration without a key.
        assert_eq!(
            networks.relay_for(MAINNET.gateway_host),
            Some(MAINNET.relay_url)
        );
    }

    #[test]
    fn an_invalid_relay_weights_key_is_refused_by_name_without_the_value() {
        let _guard = lock_installed();
        let bad = "zz".repeat(32);
        let Err(InstallError::Invalid(message)) = install(
            &crate::ohttp_state_files::SystemStateFiles,
            None,
            values_with_weights_key(TESTNET, &bad),
        ) else {
            panic!("a malformed relay weights key must be refused");
        };
        assert!(message.starts_with("testnet: "), "{message}");
        assert!(message.contains("relay_weights_pubkey"), "{message}");
        assert!(!message.contains(&bad), "{message}");
        assert!(installed_networks().get(Network::Testnet).is_none());
    }

    #[test]
    fn a_relay_weights_key_equal_to_a_signing_key_is_refused() {
        let _guard = lock_installed();
        // The network's own signing key.
        let Err(InstallError::Invalid(message)) = install(
            &crate::ohttp_state_files::SystemStateFiles,
            values_with_weights_key(MAINNET, MAINNET.signing_pubkey),
            None,
        ) else {
            panic!("the signing key must not be the relay weights key");
        };
        assert!(message.starts_with("mainnet: "), "{message}");
        assert!(message.contains("relay_weights_pubkey"), "{message}");
        assert!(!message.contains(MAINNET.signing_pubkey), "{message}");
        // The other network's signing key: refused for the network whose relay weights key it
        // is, naming that key's field.
        let Err(InstallError::Invalid(message)) = install(
            &crate::ohttp_state_files::SystemStateFiles,
            values_with_weights_key(MAINNET, TESTNET.signing_pubkey),
            values(TESTNET),
        ) else {
            panic!("the other network's signing key must not be the relay weights key");
        };
        assert!(message.contains("mainnet"), "{message}");
        assert!(message.contains("relay_weights_pubkey"), "{message}");
        assert!(!message.contains(TESTNET.signing_pubkey), "{message}");
        assert!(installed_networks().get(Network::Mainnet).is_none());
    }
}

/// Signed version 2 relay weights objects and configurations that read them, for the tests.
#[cfg(test)]
pub(crate) mod weights_v2_fixtures {
    use ed25519_dalek::{Signer as _, SigningKey};
    use ml_dsa::{ExpandedSigningKey, MlDsa87, Seed};
    use sha2::{Digest as _, Sha256};
    use zodl_ohttp_client::{
        Network, OhttpConfig, OhttpConfigParams, RELAY_WEIGHTS_V2_ALG_ED25519,
        RELAY_WEIGHTS_V2_ALG_ML_DSA_87, RELAY_WEIGHTS_V2_CONTEXT, RELAY_WEIGHTS_V2_MAGIC,
        relay_set_v2,
    };

    /// The Ed25519 seed of the gateway's signing key in these configurations.
    const SIGNING_SEED: u8 = 0x51;

    pub(crate) fn now() -> u64 {
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_secs()
    }

    fn ed_hex(seed: u8) -> String {
        hex::encode(
            SigningKey::from_bytes(&[seed; 32])
                .verifying_key()
                .to_bytes(),
        )
    }

    fn ml_key(seed: u8) -> ExpandedSigningKey<MlDsa87> {
        ExpandedSigningKey::<MlDsa87>::from_seed(&Seed::from([seed; 32]))
    }

    /// The raw ML-DSA-87 public key of the seed `[seed; 32]`, as hex.
    pub(crate) fn ml_pub_hex(seed: u8) -> String {
        hex::encode(ml_key(seed).verifying_key().encode())
    }

    /// The app configuration form of [`ml_pub_hex`], generation `generation`.
    pub(crate) fn ml_pub_config(seed: u8, generation: u64) -> String {
        format!("ml-dsa-87:{generation}:{}", ml_pub_hex(seed))
    }

    /// The gateway host of the configurations of `tag`.
    pub(crate) fn gateway(tag: &str) -> String {
        format!("ohttp-gateway-{tag}.example")
    }

    /// The three relays of the configurations of `tag` (each test its own list: the crate keeps
    /// one state per key pair and relay list in the process).
    pub(crate) fn relays(tag: &str) -> [String; 3] {
        ["a", "b", "c"].map(|r| format!("https://relay-{r}-{tag}.example/relay"))
    }

    /// A testnet configuration of `tag` with the Ed25519 relay weights key of seed `ed` (none
    /// for `None`), without the post-quantum key.
    pub(crate) fn config(tag: &str, ed: Option<u8>) -> OhttpConfig {
        let config = OhttpConfig::new(OhttpConfigParams {
            gateway_host: &gateway(tag),
            relay_url: &relays(tag).join(","),
            keys_dns_name: &format!("testnet-{tag}.ohttp-keys.example"),
            signing_pubkey: &ed_hex(SIGNING_SEED),
        })
        .unwrap();
        match ed {
            Some(ed) => config.with_relay_weights_key(&ed_hex(ed)).unwrap(),
            None => config,
        }
    }

    /// A version 2 object for `config` (testnet, key generation 1) with `weights` and `exclude`,
    /// signed at `seq` with the seeds `ed` and `ml`, valid a week from `seq - 300`.
    pub(crate) fn object(
        config: &OhttpConfig,
        seq: u64,
        weights: &[u8],
        exclude: &[u8],
        ed: u8,
        ml: u8,
    ) -> Vec<u8> {
        let urls: Vec<&str> = config.relays().iter().map(|r| r.url()).collect();
        let network = Network::Testnet.as_str().as_bytes();
        let mut t = RELAY_WEIGHTS_V2_MAGIC.to_vec();
        t.push(2);
        t.push(u8::try_from(network.len()).unwrap());
        t.extend_from_slice(network);
        for x in [1, seq, seq - 300, seq - 300 + 7 * 86_400] {
            t.extend_from_slice(&u64::to_be_bytes(x));
        }
        t.extend_from_slice(&relay_set_v2(urls).unwrap());
        t.push(u8::try_from(weights.len()).unwrap());
        t.extend_from_slice(weights);
        t.extend_from_slice(exclude);
        let mut message = RELAY_WEIGHTS_V2_CONTEXT.to_vec();
        message.push(0);
        message.extend_from_slice(&t);
        let ed_key = SigningKey::from_bytes(&[ed; 32]);
        let ed_sig = ed_key.sign(&message).to_bytes();
        let ml = ml_key(ml);
        let ml_sig = ml
            .sign_deterministic(&t, RELAY_WEIGHTS_V2_CONTEXT)
            .unwrap()
            .encode();
        let mut out = t;
        out.push(RELAY_WEIGHTS_V2_ALG_ED25519);
        out.extend_from_slice(&Sha256::digest(ed_key.verifying_key().as_bytes()));
        out.extend_from_slice(&ed_sig);
        out.push(RELAY_WEIGHTS_V2_ALG_ML_DSA_87);
        out.extend_from_slice(&Sha256::digest(ml.verifying_key().encode()));
        out.extend_from_slice(&ml_sig);
        out
    }

    /// A fresh directory for one test.
    pub(crate) fn temp_dir(name: &str) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "ohttp-weights-v2-{}-{name}-{}",
            std::process::id(),
            now()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }
}

#[cfg(test)]
mod relay_weights_v2_tests {
    use std::collections::HashSet;
    use std::sync::Arc;

    use zodl_ohttp_client::{
        FileRelayWeightsStorage, Network, OhttpNetworks, RelayWeightsV2Refused,
    };

    use super::weights_v2_fixtures::*;
    use super::*;

    const ED: u8 = 0x61;
    const ML: u8 = 0x62;

    /// When the relay weights object alone is looked for (`ohttp_relay_sources::weights_only_sources`):
    /// by the newest object held. One in force, or coming into force within 15 minutes, is the
    /// newest: nothing is asked until its last quarter. With none (or one further ahead than that,
    /// which the client would not hold) every permitted relay above weight 0 may be asked.
    #[test]
    fn the_object_alone_is_due_by_the_newest_object_held() {
        use crate::ohttp_relay_sources::weights_only_sources;
        const WEEK: u64 = 7 * 86_400;
        let config = config("due", Some(ED))
            .with_relay_weights_pq_key(1, &ml_pub_hex(ML))
            .unwrap();
        let relays: Vec<String> = config.relays().iter().map(|r| r.url().to_owned()).collect();
        // No object held: every relay.
        let seq = now();
        assert_eq!(weights_only_sources(&config, seq), relays);

        // An object valid from `seq - 300` for a week; the first relay has all the weight.
        config
            .take_relay_weights_v2_for(
                Network::Testnet,
                &object(&config, seq, &[100, 0, 0], &[0, 0, 0], ED, ML),
                seq,
            )
            .unwrap();
        let (not_before, not_after) = (seq - 300, seq - 300 + WEEK);
        // In force and young: not due.
        assert!(weights_only_sources(&config, seq).is_empty());
        assert!(weights_only_sources(&config, not_after - WEEK / 4 - 1).is_empty());
        // Its last quarter: due, and only the relay above weight 0 is asked.
        assert_eq!(
            weights_only_sources(&config, not_after - WEEK / 4),
            relays[..1]
        );
        assert_eq!(weights_only_sources(&config, not_after - 100), relays[..1]);
        // Not in force yet (the clock allowance is 300 s) but within 15 minutes: it counts.
        assert!(weights_only_sources(&config, not_before - 300 - 600).is_empty());
        assert!(weights_only_sources(&config, not_before - 300 - 900).is_empty());
        // Further ahead than that: as with no object, every relay (no shares are in force).
        assert_eq!(
            weights_only_sources(&config, not_before - 300 - 901),
            relays
        );
        // Past its end: due again, every relay.
        assert_eq!(weights_only_sources(&config, not_after + 301), relays);
    }

    fn settings(dir: &std::path::Path, ml: u8) -> RelayWeightsV2 {
        RelayWeightsV2 {
            dir: dir.to_path_buf(),
            generation: 1,
            hex: ml_pub_hex(ml),
        }
    }

    /// `base`'s testnet configuration with the key of `w` applied, as the installed networks get it.
    fn with_key(base: &OhttpConfig, w: &RelayWeightsV2) -> OhttpNetworks {
        let base = OhttpNetworks::new(None, Some(base.clone())).unwrap();
        with_relay_weights_v2(&base, &[None, Some(w.clone())])
    }

    /// The relays chosen in `n` choices for `tag`'s gateway.
    fn chosen(networks: &OhttpNetworks, tag: &str, n: usize) -> HashSet<String> {
        (0..n)
            .map(|_| {
                networks
                    .choose_relay_for(&gateway(tag))
                    .expect("a relay")
                    .to_owned()
            })
            .collect()
    }

    #[test]
    fn a_version_2_object_sets_the_shares_and_excludes_a_relay() {
        let tag = "shares";
        let dir = temp_dir(tag);
        let w = settings(&dir, ML);
        let networks = with_key(&config(tag, Some(ED)), &w);
        let config = networks.get(Network::Testnet).unwrap();
        assert!(config.relay_weights_pq_key().is_some());
        load_relay_weights_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            Network::Testnet,
            config,
            &w,
        );
        let [a, b, c] = relays(tag);

        // Every relay drawn by the app's own shares until an object is taken.
        assert_eq!(config.excluded_relays(), vec![false, false, false]);
        let seq = now() - 60;
        let first = object(config, seq, &[100, 0, 0], &[0, 0, 0], ED, ML);
        config
            .take_relay_weights_v2(Network::Testnet, &first)
            .unwrap();
        assert_eq!(chosen(&networks, tag, 40), HashSet::from([a.clone()]));

        // A newer object excludes the first relay: it is never chosen, nor permitted.
        let second = object(config, seq + 10, &[0, 100, 0], &[1, 0, 0], ED, ML);
        config
            .take_relay_weights_v2(Network::Testnet, &second)
            .unwrap();
        assert_eq!(config.excluded_relays(), vec![true, false, false]);
        assert_eq!(chosen(&networks, tag, 40), HashSet::from([b.clone()]));
        assert!(!config.relay_permitted(&a));
        assert!(config.relay_permitted(&b) && config.relay_permitted(&c));
        // The older object is refused now (the floor), and the state was written.
        assert_eq!(
            config.take_relay_weights_v2(Network::Testnet, &first),
            Err(RelayWeightsV2Refused::Rollback)
        );
        assert!(relay_weights_state_path(&dir, Network::Testnet).exists());
        // An object signed by another ML-DSA key is refused and changes nothing.
        let forged = object(config, seq + 20, &[100, 0, 0], &[0, 0, 0], ED, ML + 1);
        assert!(
            config
                .take_relay_weights_v2(Network::Testnet, &forged)
                .is_err()
        );
        assert_eq!(config.excluded_relays(), vec![true, false, false]);
        // Loading again in this process opens nothing more (the file has one writer).
        load_relay_weights_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            Network::Testnet,
            config,
            &w,
        );
    }

    #[test]
    fn without_the_post_quantum_key_the_configuration_is_as_before() {
        let tag = "nokey";
        let base = OhttpNetworks::new(None, Some(config(tag, Some(ED)))).unwrap();
        let same = with_relay_weights_v2(&base, &[None, None]);
        assert_eq!(same, base);
        let config = same.get(Network::Testnet).unwrap();
        assert!(config.relay_weights_pq_key().is_none());
        // A version 2 object is not read: version 1 relay weights as before.
        let object = object(config, now() - 60, &[100, 0, 0], &[0, 0, 1], ED, ML);
        assert_eq!(
            config.take_relay_weights_v2(Network::Testnet, &object),
            Err(RelayWeightsV2Refused::NoKey)
        );
        assert_eq!(config.excluded_relays(), vec![false, false, false]);
    }

    #[test]
    fn a_key_the_crate_refuses_leaves_the_network_on_version_1() {
        let tag = "refused";
        // No Ed25519 relay weights key on the network: the post-quantum key cannot be set.
        let base = OhttpNetworks::new(None, Some(config(tag, None))).unwrap();
        let w = settings(&temp_dir(tag), ML);
        let same = with_relay_weights_v2(&base, &[None, Some(w.clone())]);
        assert_eq!(same, base);
        // A key of the wrong length: the same.
        let short = RelayWeightsV2 {
            hex: "ab".repeat(10),
            ..w
        };
        let base = OhttpNetworks::new(None, Some(config(tag, Some(ED)))).unwrap();
        assert_eq!(with_relay_weights_v2(&base, &[None, Some(short)]), base);
    }

    #[test]
    fn a_state_file_held_by_another_writer_is_no_lockout() {
        let tag = "held";
        let dir = temp_dir(tag);
        let w = settings(&dir, ML);
        // Another writer holds the file: the load is skipped (logged).
        let _other =
            FileRelayWeightsStorage::open(relay_weights_state_path(&dir, Network::Testnet))
                .unwrap();
        let networks = with_key(&config(tag, Some(ED)), &w);
        let config = networks.get(Network::Testnet).unwrap();
        load_relay_weights_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            Network::Testnet,
            config,
            &w,
        );
        // Relays are still chosen, and an object applies from memory.
        assert!(!chosen(&networks, tag, 10).is_empty());
        let object = object(config, now() - 60, &[0, 100, 0], &[1, 0, 0], ED, ML);
        config
            .take_relay_weights_v2(Network::Testnet, &object)
            .unwrap();
        assert_eq!(config.excluded_relays(), vec![true, false, false]);
        let [_, b, _] = relays(tag);
        assert_eq!(chosen(&networks, tag, 20), HashSet::from([b]));
    }

    #[test]
    fn a_missing_state_directory_is_no_lockout() {
        let tag = "nodir";
        let dir = temp_dir(tag).join("gone");
        let w = settings(&dir, ML);
        let networks = with_key(&config(tag, Some(ED)), &w);
        let config = networks.get(Network::Testnet).unwrap();
        load_relay_weights_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            Network::Testnet,
            config,
            &w,
        );
        let object = object(config, now() - 60, &[0, 0, 100], &[0, 1, 0], ED, ML);
        config
            .take_relay_weights_v2(Network::Testnet, &object)
            .unwrap();
        assert_eq!(config.excluded_relays(), vec![false, true, false]);
        let [_, _, c] = relays(tag);
        assert_eq!(chosen(&networks, tag, 20), HashSet::from([c]));
    }

    /// The directory and the time of [`an_older_object_is_refused_after_a_restart`]'s children.
    const RESTART_DIR: &str = "OHTTP_WEIGHTS_V2_RESTART_DIR";
    const RESTART_SEQ: &str = "OHTTP_WEIGHTS_V2_RESTART_SEQ";
    const RESTART_STEP: &str = "OHTTP_WEIGHTS_V2_RESTART_STEP";

    /// Runs [`restart_child`] in a new process of this test binary: a restart of the app.
    fn run_child(dir: &std::path::Path, seq: u64, step: &str) {
        let status = std::process::Command::new(std::env::current_exe().unwrap())
            .args([
                "--ignored",
                "--exact",
                "ohttp_config::relay_weights_v2_tests::restart_child",
                "--test-threads=1",
            ])
            .env(RESTART_DIR, dir)
            .env(RESTART_SEQ, seq.to_string())
            .env(RESTART_STEP, step)
            .status()
            .unwrap();
        assert!(status.success(), "the {step} step failed");
    }

    #[test]
    fn an_older_object_is_refused_after_a_restart() {
        let dir = temp_dir("restart");
        let seq = now() - 120;
        // One process takes the newer object and keeps it; the next one, started afresh, loads
        // the file and refuses the older object.
        run_child(&dir, seq, "take");
        assert!(relay_weights_state_path(&dir, Network::Testnet).exists());
        run_child(&dir, seq, "check");
    }

    /// One process of [`an_older_object_is_refused_after_a_restart`] (does nothing when run
    /// alone).
    #[test]
    #[ignore]
    fn restart_child() {
        let (Ok(dir), Ok(seq), Ok(step)) = (
            std::env::var(RESTART_DIR),
            std::env::var(RESTART_SEQ),
            std::env::var(RESTART_STEP),
        ) else {
            return;
        };
        let seq: u64 = seq.parse().unwrap();
        let dir = std::path::PathBuf::from(dir);
        let tag = "restart";
        let w = settings(&dir, ML);
        let networks = with_key(&config(tag, Some(ED)), &w);
        let config = networks.get(Network::Testnet).unwrap();
        load_relay_weights_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            Network::Testnet,
            config,
            &w,
        );
        let older = object(config, seq, &[100, 0, 0], &[0, 0, 0], ED, ML);
        let newer = object(config, seq + 10, &[0, 100, 0], &[1, 0, 0], ED, ML);
        match step.as_str() {
            "take" => {
                config
                    .take_relay_weights_v2(Network::Testnet, &newer)
                    .unwrap();
            }
            _ => {
                // The stored object applies after the restart, and the older one is refused.
                assert_eq!(config.excluded_relays(), vec![true, false, false]);
                assert_eq!(
                    config.take_relay_weights_v2(Network::Testnet, &older),
                    Err(RelayWeightsV2Refused::Rollback)
                );
            }
        }
    }

    #[test]
    fn the_installed_networks_get_the_key_and_keep_the_base() {
        let _guard = lock_installed();
        let tag = "installed";
        let dir = temp_dir(tag);
        let base = config(tag, Some(ED));
        let base_networks = OhttpNetworks::new(None, Some(base.clone())).unwrap();
        *INSTALLED.write().unwrap_or_else(PoisonError::into_inner) =
            Some(Installed::new(base_networks.clone()));
        set_relay_weights_v2(
            &crate::ohttp_state_files::SystemStateFiles,
            None,
            Some(settings(&dir, ML)),
        );
        let installed = installed_networks();
        let config = installed.get(Network::Testnet).unwrap();
        assert!(config.relay_weights_pq_key().is_some());
        // The host lists belong to the networks read.
        assert!(Arc::ptr_eq(
            installed_third_party_hosts().networks(),
            &installed
        ));
        // The base stays what the app installed (what a later install is compared with).
        let current = INSTALLED
            .read()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
            .unwrap();
        assert_eq!(*current.base, base_networks);
        // Off again: the base is read.
        set_relay_weights_v2(&crate::ohttp_state_files::SystemStateFiles, None, None);
        assert!(
            installed_networks()
                .get(Network::Testnet)
                .unwrap()
                .relay_weights_pq_key()
                .is_none()
        );
    }
}
