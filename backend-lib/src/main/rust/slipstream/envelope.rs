//! The version 2 key-configuration envelope as the sync engine reads it: through the SDK's own
//! verifier of the network (`ohttp_pq::envelope_v2`), handed to the engine with
//! `envelope_v2::install_verifier`, so that the process has one verifier per network, one
//! SLH-DSA verification budget and one anti-rollback state, whichever of the two fetches an
//! envelope.
//!
//! - **When.** Once the app's configuration is complete: after the base configuration is installed
//!   (`RustOhttpTool.nativeConfigure`, which comes after the post-quantum settings), after new
//!   post-quantum settings while a base configuration is installed, and before every engine
//!   session start, as a safety net. The library loads, runs its init, and installs the app's
//!   configuration before any other use of it, so the verifiers are in place before the first
//!   session, the first OHTTP-over-Tor connection and the first voting request. Before the base
//!   configuration is installed nothing is handed over: the SDK resets its post-quantum settings
//!   when the base configuration is refused, and the engine must never keep settings that the SDK
//!   dropped.
//! - **Once on, it stays on.** The engine cannot turn a network back to the version 1 envelope.
//!   New settings that would turn it off for a network the engine reads it on are refused (nothing
//!   changes); new keys or floors replace the verifier on both sides.
//! - **Running sessions.** An engine session keeps the clients it created, so a session that runs
//!   while the settings change keeps the earlier ones until it is restarted.

use std::path::Path;
use std::sync::{Arc, Mutex, PoisonError};

use zodl_ohttp_client::{EnvelopeV2Verifier, Error, Network};

use crate::ohttp_pq::EnvelopeV2Values;

/// The engine side of the hand-over: the process-wide engine, or a fake in the tests.
pub(crate) trait Engine: Sync {
    /// Makes `verifier` the one the engine reads `network`'s version 2 envelope with.
    fn install(&self, network: Network, verifier: Arc<EnvelopeV2Verifier>) -> Result<(), String>;
}

/// The process-wide engine.
pub(crate) struct Slipstream;

impl Engine for Slipstream {
    fn install(&self, network: Network, verifier: Arc<EnvelopeV2Verifier>) -> Result<(), String> {
        // The floors the verifier's anti-rollback state was built with: the engine refuses any
        // others.
        let floors = verifier.rollback().compiled();
        slipstream_core::ohttp::envelope_v2::install_verifier(network, verifier, floors)
            .map_err(|e| e.to_string())
    }
}

fn slot(network: Network) -> usize {
    match network {
        Network::Mainnet => 0,
        Network::Testnet => 1,
    }
}

/// The verifier each network's engine clients read the version 2 envelope with, as handed over
/// in this process.
pub(crate) struct Handed(Mutex<[Option<Arc<EnvelopeV2Verifier>>; 2]>);

/// The hand-over of this process.
pub(crate) static HANDED: Handed = Handed::new();

impl Handed {
    pub(crate) const fn new() -> Self {
        Self(Mutex::new([None, None]))
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, [Option<Arc<EnvelopeV2Verifier>>; 2]> {
        self.0.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// Applies new post-quantum settings with `configure` (`ohttp_pq::configure_envelope_v2`),
    /// unless they would turn the version 2 envelope off for a network the engine reads it on
    /// (refused, nothing changes). With `base_installed`, the verifiers are then handed to
    /// `engine`. Under the hand-over's lock, so that no hand-over runs between the check and the
    /// settings it checked.
    pub(crate) fn configure(
        &self,
        engine: &dyn Engine,
        base_installed: impl FnOnce() -> bool,
        state_dir: Option<&Path>,
        mainnet: Option<&EnvelopeV2Values>,
        testnet: Option<&EnvelopeV2Values>,
        configure: impl FnOnce() -> Result<(), Error>,
    ) -> Result<(), Error> {
        let mut handed = self.lock();
        for (network, values) in [(Network::Mainnet, mainnet), (Network::Testnet, testnet)] {
            let stays_on = state_dir.is_some() && values.is_some_and(|v| v.keys.is_configured());
            if handed[slot(network)].is_some() && !stays_on {
                return Err(Error::Setup {
                    what: "signing_pubkey_v2_ed25519",
                    rule: "may not be removed while the sync engine reads the version 2 envelope \
                           (it stays on until the process ends)",
                });
            }
        }
        configure()?;
        if base_installed() {
            sync(&mut handed, engine, crate::ohttp_pq::envelope_v2);
        }
        Ok(())
    }

    /// Hands each network's verifier `current` gives to `engine`, unless it is the one handed
    /// already. Returns whether anything was handed.
    pub(crate) fn sync(
        &self,
        engine: &dyn Engine,
        current: impl Fn(Network) -> Option<Arc<EnvelopeV2Verifier>>,
    ) -> bool {
        sync(&mut self.lock(), engine, current)
    }

    /// Whether the engine reads `network`'s version 2 envelope.
    #[cfg(test)]
    pub(crate) fn holds(&self, network: Network) -> Option<Arc<EnvelopeV2Verifier>> {
        self.lock()[slot(network)].clone()
    }
}

fn sync(
    handed: &mut [Option<Arc<EnvelopeV2Verifier>>; 2],
    engine: &dyn Engine,
    current: impl Fn(Network) -> Option<Arc<EnvelopeV2Verifier>>,
) -> bool {
    let mut changed = false;
    for network in [Network::Mainnet, Network::Testnet] {
        // A network without a verifier keeps what the engine has: `configure` refuses turning
        // the envelope off, and nothing was handed for a network that never had one.
        let Some(verifier) = current(network) else {
            continue;
        };
        let at = &mut handed[slot(network)];
        if at.as_ref().is_some_and(|h| Arc::ptr_eq(h, &verifier)) {
            continue;
        }
        let replaced = at.is_some();
        match engine.install(network, Arc::clone(&verifier)) {
            Ok(()) => {
                *at = Some(verifier);
                changed = true;
                if replaced {
                    tracing::info!(
                        network = network.as_str(),
                        "OHTTP version 2 settings of the sync engine replaced; a running session keeps the earlier ones until it restarts"
                    );
                } else {
                    tracing::info!(
                        network = network.as_str(),
                        "OHTTP version 2 envelope on for the sync engine"
                    );
                }
            }
            // Not expected: the verifier is the network's and its floors are its own. The engine
            // then keeps what it had (version 1, or the earlier verifier).
            Err(reason) => tracing::error!(
                network = network.as_str(),
                %reason,
                "OHTTP version 2 settings not taken by the sync engine"
            ),
        }
    }
    changed
}

/// Hands the SDK's verifiers to the process-wide engine once the app's configuration is
/// installed; nothing before that.
pub(crate) fn hand_off() {
    let mut handed = HANDED.lock();
    if crate::ohttp_config::is_installed() {
        sync(&mut handed, &Slipstream, crate::ohttp_pq::envelope_v2);
    }
}

#[cfg(test)]
mod tests {
    use std::sync::Mutex;

    use zodl_ohttp_client::{CompiledFloors, PqFloor};

    use super::*;
    use crate::ohttp_pq::{configure_envelope_v2, envelope_v2, tests::temp_dir, tests::values};
    use crate::ohttp_state_files::SystemStateFiles;

    /// Records what it was handed.
    #[derive(Default)]
    struct Fake(Mutex<Vec<(Network, Arc<EnvelopeV2Verifier>)>>);

    impl Engine for Fake {
        fn install(
            &self,
            network: Network,
            verifier: Arc<EnvelopeV2Verifier>,
        ) -> Result<(), String> {
            self.0.lock().unwrap().push((network, verifier));
            Ok(())
        }
    }

    impl Fake {
        fn count(&self) -> usize {
            self.0.lock().unwrap().len()
        }
    }

    /// `configure` with the SDK's real settings code, as the JNI entry point calls it.
    fn apply(
        handed: &Handed,
        engine: &Fake,
        base_installed: bool,
        dir: Option<&Path>,
        testnet: Option<&EnvelopeV2Values>,
    ) -> Result<(), Error> {
        handed.configure(
            engine,
            || base_installed,
            dir,
            None,
            testnet,
            || configure_envelope_v2(&SystemStateFiles, dir, None, testnet),
        )
    }

    #[test]
    fn the_engine_gets_the_verifier_the_sdk_uses() {
        let _installed = crate::ohttp_config::lock_installed();
        let (handed, engine) = (Handed::new(), Fake::default());
        let dir = temp_dir("handoff-same");
        apply(&handed, &engine, true, Some(&dir), Some(&values(1))).unwrap();
        let ours = envelope_v2(Network::Testnet).unwrap();
        let theirs = handed.holds(Network::Testnet).unwrap();
        assert!(Arc::ptr_eq(&ours, &theirs));
        assert_eq!(engine.count(), 1);
        assert!(handed.holds(Network::Mainnet).is_none());
        // The floors the engine is given are the release's.
        assert_eq!(
            theirs.rollback().compiled(),
            CompiledFloors::new(PqFloor::Pq1, 0)
        );
        // The same settings again, and the safety net: nothing is handed twice.
        apply(&handed, &engine, true, Some(&dir), Some(&values(1))).unwrap();
        assert!(!handed.sync(&engine, envelope_v2));
        assert_eq!(engine.count(), 1);
        configure_envelope_v2(&SystemStateFiles, None, None, None).unwrap();
    }

    #[test]
    fn new_keys_replace_the_engine_verifier() {
        let _installed = crate::ohttp_config::lock_installed();
        let (handed, engine) = (Handed::new(), Fake::default());
        let dir = temp_dir("handoff-replace");
        apply(&handed, &engine, true, Some(&dir), Some(&values(1))).unwrap();
        let first = handed.holds(Network::Testnet).unwrap();
        apply(&handed, &engine, true, Some(&dir), Some(&values(2))).unwrap();
        let second = handed.holds(Network::Testnet).unwrap();
        assert!(!Arc::ptr_eq(&first, &second));
        assert!(Arc::ptr_eq(
            &second,
            &envelope_v2(Network::Testnet).unwrap()
        ));
        assert_eq!(engine.count(), 2);
        configure_envelope_v2(&SystemStateFiles, None, None, None).unwrap();
    }

    #[test]
    fn the_envelope_is_not_turned_off_under_the_engine() {
        let _installed = crate::ohttp_config::lock_installed();
        let (handed, engine) = (Handed::new(), Fake::default());
        let dir = temp_dir("handoff-off");
        apply(&handed, &engine, true, Some(&dir), Some(&values(1))).unwrap();
        let before = envelope_v2(Network::Testnet).unwrap();
        // Neither without keys nor without the state directory; nothing changes.
        for (dir, testnet) in [(Some(dir.as_path()), None), (None, Some(&values(1)))] {
            let refused = apply(&handed, &engine, true, dir, testnet).unwrap_err();
            assert!(refused.to_string().contains("signing_pubkey_v2_ed25519"));
            assert!(Arc::ptr_eq(
                &before,
                &envelope_v2(Network::Testnet).unwrap()
            ));
        }
        assert_eq!(engine.count(), 1);
        // Turning on the other network is no removal.
        handed
            .configure(
                &engine,
                || true,
                Some(&dir),
                Some(&values(1)),
                Some(&values(1)),
                || Ok(()),
            )
            .unwrap();
        configure_envelope_v2(&SystemStateFiles, None, None, None).unwrap();
    }

    #[test]
    fn nothing_is_handed_before_the_base_configuration() {
        let _installed = crate::ohttp_config::lock_installed();
        let (handed, engine) = (Handed::new(), Fake::default());
        let dir = temp_dir("handoff-base");
        // The SDK's order: the post-quantum settings, then the base configuration, which is
        // refused here, then the post-quantum settings reset. The engine never saw them.
        apply(&handed, &engine, false, Some(&dir), Some(&values(1))).unwrap();
        apply(&handed, &engine, false, None, None).unwrap();
        assert_eq!(engine.count(), 0);
        assert!(handed.holds(Network::Testnet).is_none());
        // Installed this time: the hand-over after the base configuration takes them.
        apply(&handed, &engine, false, Some(&dir), Some(&values(1))).unwrap();
        assert!(handed.sync(&engine, envelope_v2));
        assert_eq!(engine.count(), 1);
        configure_envelope_v2(&SystemStateFiles, None, None, None).unwrap();
    }
}
