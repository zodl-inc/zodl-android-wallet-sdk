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
//! - **Set once.** The engine cannot turn a network back to the version 1 envelope, and an engine
//!   session keeps the clients it created. Once the engine reads a network's version 2 envelope,
//!   post-quantum settings that differ from the ones in force are refused (nothing changes), as a
//!   different base configuration is: no downgrade (version 1, a lower floor or minimum
//!   generation, a fresh state directory) and no session left on older settings.
//! - **Fail closed.** An engine entry point that cannot hand the verifiers over fails instead of
//!   reading the version 1 envelope.

use std::path::Path;
use std::sync::{Arc, Mutex, PoisonError};

use slipstream_core::ohttp::envelope_v2::SettingsError;
use zodl_ohttp_client::{EnvelopeV2Verifier, Network};

use crate::ohttp_pq::{ConfigureError, EnvelopeV2Values};

/// The engine side of the hand-over: the process-wide engine, or a fake in the tests.
pub(crate) trait Engine: Sync {
    /// Makes `verifier` the one the engine reads `network`'s version 2 envelope with.
    fn install(
        &self,
        network: Network,
        verifier: Arc<EnvelopeV2Verifier>,
    ) -> Result<(), SettingsError>;
}

/// The process-wide engine.
pub(crate) struct Slipstream;

impl Engine for Slipstream {
    fn install(
        &self,
        network: Network,
        verifier: Arc<EnvelopeV2Verifier>,
    ) -> Result<(), SettingsError> {
        // The floors the verifier's anti-rollback state was built with: the engine refuses any
        // others.
        let floors = verifier.rollback().compiled();
        slipstream_core::ohttp::envelope_v2::install_verifier(network, verifier, floors)
    }
}

/// Why the verifiers could not be handed to the engine.
#[derive(Debug, thiserror::Error)]
#[non_exhaustive]
pub(crate) enum HandOffError {
    /// The engine refused `network`'s verifier (not expected: the verifier is the network's and
    /// its floors are its own). The engine keeps what it had, and the caller must not use it.
    #[error("OHTTP version 2 settings of {} not taken by the sync engine", network.as_str())]
    EngineRefused {
        network: Network,
        #[source]
        source: SettingsError,
    },
}

/// What a hand-over did.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum HandOff {
    /// At least one network's verifier was handed to the engine.
    Handed,
    /// The engine had every verifier already (or there was none to hand over).
    Unchanged,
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
    /// unless the base configuration is installed or the engine reads the version 2 envelope of a
    /// network already, and the settings differ from the ones in force
    /// ([`ConfigureError::SetOnce`], nothing changes: from then on the settings are set for the
    /// rest of the process, as the base configuration is; the app installs them before the base
    /// configuration). With `base_installed`, the verifiers are then handed to `engine`. Under
    /// the hand-over's lock, so that no hand-over runs between the check and the settings it
    /// checked.
    pub(crate) fn configure(
        &self,
        engine: &dyn Engine,
        base_installed: impl FnOnce() -> bool,
        state_dir: Option<&Path>,
        mainnet: Option<&EnvelopeV2Values>,
        testnet: Option<&EnvelopeV2Values>,
        configure: impl FnOnce() -> Result<(), zodl_ohttp_client::Error>,
    ) -> Result<(), ConfigureError> {
        let mut handed = self.lock();
        let base_installed = base_installed();
        if (base_installed || handed.iter().any(Option::is_some))
            && !crate::ohttp_pq::envelope_v2_settings_are(state_dir, mainnet, testnet)
        {
            return Err(ConfigureError::SetOnce);
        }
        configure()?;
        // Every engine entry point hands over again first and fails closed meanwhile.
        if base_installed
            && let Err(error) = sync(&mut handed, engine, crate::ohttp_pq::envelope_v2)
        {
            tracing::error!(%error, source = %error_source(&error), "OHTTP hand-over failed");
        }
        Ok(())
    }

    /// Hands each network's verifier `current` gives to `engine`, unless it is the one handed
    /// already.
    #[cfg(test)]
    pub(crate) fn sync(
        &self,
        engine: &dyn Engine,
        current: impl Fn(Network) -> Option<Arc<EnvelopeV2Verifier>>,
    ) -> Result<HandOff, HandOffError> {
        sync(&mut self.lock(), engine, current)
    }

    /// Installs `network`'s handed verifier in `engine` again, after its anti-rollback state was
    /// repaired: the engine starts a fresh installation of it (its record of the state's failure
    /// cleared, its clients created afterwards fetch the envelope afresh). Nothing for a network
    /// the engine does not read the version 2 envelope of.
    pub(crate) fn reinstall(
        &self,
        engine: &dyn Engine,
        network: Network,
    ) -> Result<HandOff, HandOffError> {
        let handed = self.lock();
        let Some(verifier) = &handed[slot(network)] else {
            return Ok(HandOff::Unchanged);
        };
        engine
            .install(network, Arc::clone(verifier))
            .map_err(|source| HandOffError::EngineRefused { network, source })?;
        Ok(HandOff::Handed)
    }

    /// The verifier the engine reads `network`'s version 2 envelope with, if any.
    #[cfg(test)]
    pub(crate) fn holds(&self, network: Network) -> Option<Arc<EnvelopeV2Verifier>> {
        self.lock()[slot(network)].clone()
    }
}

/// The engine's own reason, for a log line.
fn error_source(error: &HandOffError) -> &SettingsError {
    match error {
        HandOffError::EngineRefused { source, .. } => source,
    }
}

/// Hands every network's verifier over that is not the one handed already
/// ([`HandOffError::EngineRefused`] when the engine refuses one).
fn sync(
    handed: &mut [Option<Arc<EnvelopeV2Verifier>>; 2],
    engine: &dyn Engine,
    current: impl Fn(Network) -> Option<Arc<EnvelopeV2Verifier>>,
) -> Result<HandOff, HandOffError> {
    let mut outcome = HandOff::Unchanged;
    for network in [Network::Mainnet, Network::Testnet] {
        // A network without a verifier keeps what the engine has: `configure` refuses changed
        // settings once one is handed, and nothing was handed for a network that never had one.
        let Some(verifier) = current(network) else {
            continue;
        };
        let at = &mut handed[slot(network)];
        if at.as_ref().is_some_and(|h| Arc::ptr_eq(h, &verifier)) {
            continue;
        }
        engine
            .install(network, Arc::clone(&verifier))
            .map_err(|source| HandOffError::EngineRefused { network, source })?;
        *at = Some(verifier);
        outcome = HandOff::Handed;
        tracing::info!(
            network = network.as_str(),
            "OHTTP version 2 envelope on for the sync engine"
        );
    }
    Ok(outcome)
}

/// Hands the SDK's verifiers to the process-wide engine once the app's configuration is
/// installed (nothing before that). Every engine entry point calls it first (a session start, an
/// OHTTP-over-Tor connection, a voting route, a restore anchor) and fails closed on an error, so
/// that no engine client reads the version 1 envelope of a network the SDK reads the version 2
/// one of.
pub(crate) fn hand_off() -> Result<HandOff, HandOffError> {
    let mut handed = HANDED.lock();
    if !crate::ohttp_config::is_installed() {
        return Ok(HandOff::Unchanged);
    }
    sync(&mut handed, &Slipstream, crate::ohttp_pq::envelope_v2)
}

/// After `network`'s unreadable anti-rollback state was removed: the engine's fresh installation
/// of the same verifier ([`Handed::reinstall`]).
pub(crate) fn after_state_reset(network: Network) {
    if let Err(error) = HANDED.reinstall(&Slipstream, network) {
        tracing::error!(%error, source = %error_source(&error), "OHTTP hand-over after a repair failed");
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
        ) -> Result<(), SettingsError> {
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
    ) -> Result<(), ConfigureError> {
        handed.configure(
            engine,
            || base_installed,
            dir,
            None,
            testnet,
            || configure_envelope_v2(&SystemStateFiles, dir, None, testnet),
        )
    }

    /// The SDK's order: the post-quantum settings, then the base configuration and the hand-over.
    fn install(handed: &Handed, engine: &Fake, dir: &Path) {
        apply(handed, engine, false, Some(dir), Some(&values(1))).unwrap();
        assert_eq!(handed.sync(engine, envelope_v2).unwrap(), HandOff::Handed);
    }

    #[test]
    fn different_settings_are_refused_once_the_base_is_installed() {
        let _installed = crate::ohttp_config::lock_installed();
        let (handed, engine) = (Handed::new(), Fake::default());
        let dir = temp_dir("handoff-base-once");
        // Version 2 off and the base installed: turning it on now is refused too.
        configure_envelope_v2(&SystemStateFiles, None, None, None).unwrap();
        let refused = apply(&handed, &engine, true, Some(&dir), Some(&values(1))).unwrap_err();
        assert!(matches!(refused, ConfigureError::SetOnce));
        assert!(envelope_v2(Network::Testnet).is_none());
        assert_eq!(engine.count(), 0);
        // The same (off) settings are accepted.
        apply(&handed, &engine, true, None, None).unwrap();
    }

    #[test]
    fn the_engine_gets_the_verifier_the_sdk_uses() {
        let _installed = crate::ohttp_config::lock_installed();
        let (handed, engine) = (Handed::new(), Fake::default());
        let dir = temp_dir("handoff-same");
        install(&handed, &engine, &dir);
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
        assert_eq!(
            handed.sync(&engine, envelope_v2).unwrap(),
            HandOff::Unchanged
        );
        assert_eq!(engine.count(), 1);
        configure_envelope_v2(&SystemStateFiles, None, None, None).unwrap();
    }

    #[test]
    fn settings_are_set_once_the_engine_has_them() {
        let _installed = crate::ohttp_config::lock_installed();
        let (handed, engine) = (Handed::new(), Fake::default());
        let dir = temp_dir("handoff-once");
        install(&handed, &engine, &dir);
        let before = envelope_v2(Network::Testnet).unwrap();
        let lower_floor = EnvelopeV2Values {
            pq_floor: PqFloor::None,
            ..values(1)
        };
        let other_dir = temp_dir("handoff-once-other");
        // Version 1 (no keys, no state directory), other keys, a lower floor, a fresh state
        // directory, the other network turned on: all refused, nothing changes.
        let (one, two) = (values(1), values(2));
        let refusals: [(
            Option<&Path>,
            Option<&EnvelopeV2Values>,
            Option<&EnvelopeV2Values>,
        ); 6] = [
            (Some(&dir), None, None),
            (None, None, Some(&one)),
            (Some(&dir), None, Some(&two)),
            (Some(&dir), None, Some(&lower_floor)),
            (Some(&other_dir), None, Some(&one)),
            (Some(&dir), Some(&one), Some(&one)),
        ];
        for (dir, mainnet, testnet) in refusals {
            let refused = handed
                .configure(
                    &engine,
                    || true,
                    dir,
                    mainnet,
                    testnet,
                    || configure_envelope_v2(&SystemStateFiles, dir, mainnet, testnet),
                )
                .unwrap_err();
            assert!(matches!(refused, ConfigureError::SetOnce));
            assert!(Arc::ptr_eq(
                &before,
                &envelope_v2(Network::Testnet).unwrap()
            ));
            assert!(envelope_v2(Network::Mainnet).is_none());
        }
        assert_eq!(engine.count(), 1);
        // The same settings are accepted and change nothing.
        apply(&handed, &engine, true, Some(&dir), Some(&values(1))).unwrap();
        assert!(Arc::ptr_eq(
            &before,
            &envelope_v2(Network::Testnet).unwrap()
        ));
        assert_eq!(engine.count(), 1);
        configure_envelope_v2(&SystemStateFiles, None, None, None).unwrap();
    }

    #[test]
    fn a_refusing_engine_fails_closed() {
        struct Refusing;
        impl Engine for Refusing {
            fn install(&self, _: Network, _: Arc<EnvelopeV2Verifier>) -> Result<(), SettingsError> {
                Err(SettingsError("refused".to_owned()))
            }
        }
        let _installed = crate::ohttp_config::lock_installed();
        let handed = Handed::new();
        let dir = temp_dir("handoff-refusing");
        configure_envelope_v2(&SystemStateFiles, Some(&dir), None, Some(&values(1))).unwrap();
        assert!(matches!(
            handed.sync(&Refusing, envelope_v2),
            Err(HandOffError::EngineRefused {
                network: Network::Testnet,
                ..
            })
        ));
        assert!(handed.holds(Network::Testnet).is_none());
        // A repaired state reinstalls the verifier the engine holds.
        let engine = Fake::default();
        assert_eq!(handed.sync(&engine, envelope_v2).unwrap(), HandOff::Handed);
        assert_eq!(
            handed.reinstall(&engine, Network::Testnet).unwrap(),
            HandOff::Handed
        );
        assert_eq!(
            handed.reinstall(&engine, Network::Mainnet).unwrap(),
            HandOff::Unchanged
        );
        assert_eq!(engine.count(), 2);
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
        assert_eq!(handed.sync(&engine, envelope_v2).unwrap(), HandOff::Handed);
        assert_eq!(engine.count(), 1);
        configure_envelope_v2(&SystemStateFiles, None, None, None).unwrap();
    }
}
