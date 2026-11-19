//! The third-party hosts an OHTTP gateway carries, and the lists that follow them.
//!
//! The gateway publishes the hosts it forwards to (vote servers, PIR endpoints) and refuses any
//! other with `403 unknown authority`. This module holds, for each configured network, a
//! [`ThirdPartyHosts`] of `zodl-ohttp-client`: the compiled [`BOOTSTRAP_THIRD_PARTY_HOSTS`] until the
//! gateway's own list was fetched, and that list after. It is the only place that compiles a host
//! list in; the Kotlin transport and the voting route both ask it.
//!
//! The lists belong to the installed configuration (`ohttp_config.rs`): they are built when it is
//! installed, so a list is only ever refreshed from the gateway of its own configuration.
//!
//! Nothing here sends anything. A refresh is sans-IO: the caller begins one, sends the request it
//! hands out over its own OHTTP transport, and ends it with the answer (or as failed). Nothing
//! refreshes by itself. A host that is not carried has no route: callers refuse it and never send
//! it another way. No function logs or returns a host list.

use std::sync::Arc;

use zodl_ohttp_client::{Network, OhttpNetworks, ThirdPartyHosts};

/// The third-party hosts a gateway is taken to carry until its own list was fetched: the vote
/// servers and PIR endpoints of the production voting configuration. Exact match only.
pub(crate) const BOOTSTRAP_THIRD_PARTY_HOSTS: &[&str] = &[
    // Vote servers
    "vote.zodl.com",
    "prod.vote-chain-primary.valargroup.org",
    "voting.valargroup.dev",
    "ru.zcash.space",
    // Two validators of the production vote chain that are reached by their sslip.io names: the
    // published dynamic voting config (`vote_servers`) lists them, the round driver sends to them.
    "147-182-192-212.sslip.io",
    "134-209-215-69.sslip.io",
    "mnval01.zcash.legends.sh",
    "zvote-1.stardust.rest",
    "zvote.zodl.com",
    "zvote.keplr.app",
    "zvote.zfnd.org",
    "v.ombie.cash",
    "svote.zcashlabs.com",
    "207-180-214-226.sslip.io",
    "vote.atlasstaking.com",
    "zvote.polkachu.com",
    "zvote.cros-nest.net",
    "vote.infra.cypherpunk.com",
    // PIR endpoints (delegation)
    "lb-pir-primary.valargroup.org",
    "lb-pir-backup.valargroup.org",
    "zpir-1.stardust.rest",
];

/// The host lists of the configured networks: one [`ThirdPartyHosts`] for each network that has an
/// OHTTP configuration, each built from the same bootstrap list and kept apart from the other.
///
/// The type holds no host name in its `Debug` output.
pub(crate) struct HostLists {
    networks: Arc<OhttpNetworks>,
    mainnet: Option<ThirdPartyHosts>,
    testnet: Option<ThirdPartyHosts>,
}

impl HostLists {
    /// A list from `bootstrap` for each network that `networks` configures.
    pub(crate) fn new(networks: Arc<OhttpNetworks>, bootstrap: &[&str]) -> Self {
        let build = |network: Network| {
            networks
                .get(network)
                .map(|_| ThirdPartyHosts::new(bootstrap.iter().copied()))
        };
        let mainnet = build(Network::Mainnet);
        let testnet = build(Network::Testnet);
        Self {
            networks,
            mainnet,
            testnet,
        }
    }

    /// The lists of the compiled bootstrap, for `networks`.
    pub(crate) fn bootstrapped(networks: Arc<OhttpNetworks>) -> Self {
        Self::new(networks, BOOTSTRAP_THIRD_PARTY_HOSTS)
    }

    /// The configuration these lists were built for.
    pub(crate) fn networks(&self) -> &Arc<OhttpNetworks> {
        &self.networks
    }

    /// The list of `network`, or `None` when the network has no OHTTP configuration (OHTTP is
    /// off for it, so no host is carried).
    pub(crate) fn hosts(&self, network: Network) -> Option<&ThirdPartyHosts> {
        match network {
            Network::Mainnet => self.mainnet.as_ref(),
            Network::Testnet => self.testnet.as_ref(),
        }
    }

    /// The gateway host of `network`, or `None` when the network has no OHTTP configuration. The
    /// gateway is reached through its OHTTP configuration; it is not part of the list.
    pub(crate) fn gateway_host(&self, network: Network) -> Option<&str> {
        self.networks
            .get(network)
            .map(|config| config.gateway_host())
    }

    /// The `:authority` to send a request for `host` with, in lower case, when the gateway of
    /// `network` carries `host`. `None` when it does not, and while OHTTP is off for the network.
    pub(crate) fn carried_authority(&self, network: Network, host: &str) -> Option<String> {
        self.hosts(network)?.carried_authority(host)
    }
}

impl std::fmt::Debug for HostLists {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("HostLists")
            .field("mainnet", &self.mainnet.is_some())
            .field("testnet", &self.testnet.is_some())
            .finish()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ohttp_config::{example, installed_third_party_hosts, lock_installed};

    fn example_lists() -> HostLists {
        HostLists::bootstrapped(Arc::new(example::networks()))
    }

    #[test]
    fn the_bootstrap_is_the_21_production_hosts_without_duplicates() {
        let mut sorted = BOOTSTRAP_THIRD_PARTY_HOSTS.to_vec();
        sorted.sort_unstable();
        sorted.dedup();
        assert_eq!(BOOTSTRAP_THIRD_PARTY_HOSTS.len(), 21);
        assert_eq!(sorted.len(), 21, "a host is listed twice");
        for host in BOOTSTRAP_THIRD_PARTY_HOSTS {
            assert_eq!(*host, host.to_ascii_lowercase(), "{host} is not lower case");
        }
    }

    #[test]
    fn a_bootstrap_host_is_carried_exactly_and_case_insensitively_on_a_configured_network() {
        let lists = example_lists();
        for network in [Network::Mainnet, Network::Testnet] {
            assert_eq!(
                lists
                    .carried_authority(network, "Vote.Zodl.com")
                    .as_deref(),
                Some("vote.zodl.com")
            );
            // Exact match only: no suffix, no sibling, no port the list does not carry.
            assert!(lists.carried_authority(network, "unknown.zodl.com").is_none());
            assert!(lists.carried_authority(network, "evil-vote.zodl.com").is_none());
            assert!(lists.carried_authority(network, "pir.valargroup.org").is_none());
        }
    }

    #[test]
    fn a_network_without_a_configuration_carries_nothing() {
        let lists = HostLists::bootstrapped(Arc::new(OhttpNetworks::default()));
        for network in [Network::Mainnet, Network::Testnet] {
            assert!(lists.hosts(network).is_none());
            assert!(lists.gateway_host(network).is_none());
            assert!(lists.carried_authority(network, "vote.zodl.com").is_none());
        }
    }

    #[test]
    fn the_two_networks_keep_their_own_lists() {
        let lists = example_lists();
        assert_eq!(
            lists.gateway_host(Network::Mainnet),
            Some(example::MAINNET.gateway_host)
        );
        assert_eq!(
            lists.gateway_host(Network::Testnet),
            Some(example::TESTNET.gateway_host)
        );
        let main = lists.hosts(Network::Mainnet).expect("configured");
        let test = lists.hosts(Network::Testnet).expect("configured");
        assert!(!std::ptr::eq(main, test));
        assert_eq!(main.bootstrap_len(), BOOTSTRAP_THIRD_PARTY_HOSTS.len());
    }

    #[test]
    fn debug_output_shows_no_host() {
        let text = format!("{:?}", example_lists());
        assert!(!text.contains("zodl.com"), "{text}");
        assert!(!text.contains("valargroup"), "{text}");
    }

    #[test]
    fn the_installed_lists_follow_the_installed_configuration() {
        let guard = lock_installed();
        let off = installed_third_party_hosts();
        assert!(off.hosts(Network::Mainnet).is_none());
        assert!(off.hosts(Network::Testnet).is_none());

        guard.set(Some(example::networks()));
        let lists = installed_third_party_hosts();
        assert!(Arc::ptr_eq(
            lists.networks(),
            &crate::ohttp_config::installed_networks()
        ));
        for network in [Network::Mainnet, Network::Testnet] {
            assert!(lists.hosts(network).is_some());
        }

        // Another configuration starts from the bootstrap list again, in new lists.
        guard.set(Some(example::networks()));
        assert!(!Arc::ptr_eq(&lists, &installed_third_party_hosts()));
    }
}
