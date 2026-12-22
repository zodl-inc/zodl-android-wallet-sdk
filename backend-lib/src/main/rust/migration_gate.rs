//! The consensus-branch check for a running pool migration, from NU7 on.
//!
//! A migration transaction is built and signed for the consensus branch of the height it was
//! planned at. Every network upgrade (NU7, NU8, ...) changes the branch ID, and from its
//! activation on no block accepts a transaction built for the branch before it. A scheduled run
//! that spans an activation can therefore be left with transactions that can never be mined.

use pczt::Pczt;
use zcash_pool_migration::engine::MigrationTxState;
use zcash_protocol::consensus::{BlockHeight, BranchId, NetworkUpgrade, Parameters};

/// The consensus branch ID recorded in a serialized PCZT, or `None` when it cannot be parsed.
pub(crate) fn pczt_consensus_branch_id(pczt: &[u8]) -> Option<u32> {
    Pczt::parse(pczt)
        .ok()
        .map(|parsed| *parsed.global().consensus_branch_id())
}

/// What a run's stored transactions say about the upgrade, as the Kotlin side decodes it:
/// `0` clear, `1` interrupted, `2` await scan.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum UpgradeVerdict {
    /// No stored transaction is stranded by the upgrade.
    Clear,
    /// A transaction built for an older branch is unmined and can no longer be mined. `activation`
    /// is the activation height of the upgrade whose era the wallet's next height is in.
    Interrupted { activation: BlockHeight },
    /// A transaction built for an older branch may already have been sent. Wait until the wallet
    /// has scanned the block before the activation of the current era, so one mined just before
    /// the upgrade is not mistaken for a stranded one.
    AwaitScan,
}

impl UpgradeVerdict {
    pub(crate) fn code(self) -> i32 {
        match self {
            UpgradeVerdict::Clear => 0,
            UpgradeVerdict::Interrupted { .. } => 1,
            UpgradeVerdict::AwaitScan => 2,
        }
    }

    /// The activation height an interrupted run reports, or `0` for the other verdicts.
    pub(crate) fn activation_height(self) -> i64 {
        match self {
            UpgradeVerdict::Interrupted { activation } => i64::from(u32::from(activation)),
            UpgradeVerdict::Clear | UpgradeVerdict::AwaitScan => 0,
        }
    }
}

/// How the consensus branch a transfer was built for relates to the era of the wallet's next height.
enum BranchEra {
    /// The branch of the era `next_height` is in.
    Current,
    /// The branch of an upgrade that activates after `next_height`.
    Later,
    /// An older branch than the era's, or one this build does not know.
    Earlier,
}

/// Places `branch` relative to `era`, the branch of the era `next_height` is in.
///
/// The engine builds each transfer for the later of its scheduled height and the commit target,
/// so a run committed before an upgrade can already hold transfers built for the upgrade's branch
/// when they are scheduled past its activation. Those wait for their own era and are not stranded.
/// A branch whose upgrade has no activation height on `params` is not known to be in the future
/// and counts as [`BranchEra::Earlier`], so it stays subject to the check.
fn branch_era<P: Parameters>(
    params: &P,
    branch: BranchId,
    era: BranchId,
    next_height: BlockHeight,
) -> BranchEra {
    if branch == era {
        BranchEra::Current
    } else if branch
        .height_bounds(params)
        .is_some_and(|(lower, _)| lower > next_height)
    {
        BranchEra::Later
    } else {
        BranchEra::Earlier
    }
}

/// Judges a run's `(state, pczt)` rows once the wallet's next height has reached the NU7
/// activation. Before it, or on a network with no NU7 height, nothing is stranded. From NU7 on,
/// the rows are judged against the era `next_height` is in: its branch, and the activation height
/// of the most recent upgrade active there (NU7, or NU8 once that activates, and so on). Only a
/// row built for an older branch than that era's is stranded; one built for a later upgrade's
/// branch is waiting for that upgrade and is left alone.
pub(crate) fn upgrade_verdict<'a, P: Parameters>(
    params: &P,
    rows: impl IntoIterator<Item = (MigrationTxState, &'a [u8])>,
    next_height: BlockHeight,
    fully_scanned: Option<BlockHeight>,
) -> UpgradeVerdict {
    let Some(nu7) = params.activation_height(NetworkUpgrade::Nu7) else {
        return UpgradeVerdict::Clear;
    };
    if next_height < nu7 {
        return UpgradeVerdict::Clear;
    }
    let era = BranchId::for_height(params, next_height);
    // From NU7 on the era always has an activation height; fall back to NU7 defensively.
    let activation = era
        .height_bounds(params)
        .map_or(nu7, |(lower, _)| lower.max(nu7));
    let mut awaiting_scan = false;
    for (state, pczt) in rows {
        // A transaction that was never proved or broadcast cannot have reached the network.
        let may_have_been_sent = match state {
            MigrationTxState::AwaitingSignature | MigrationTxState::Signed => false,
            MigrationTxState::Proved | MigrationTxState::Broadcast { .. } => true,
            MigrationTxState::Mined { .. } => continue,
        };
        let Some(branch) = pczt_consensus_branch_id(pczt) else {
            continue;
        };
        // A branch ID this build does not know stays subject to the check.
        let placed = BranchId::try_from(branch).map_or(BranchEra::Earlier, |branch| {
            branch_era(params, branch, era, next_height)
        });
        if matches!(placed, BranchEra::Current | BranchEra::Later) {
            continue;
        }
        if !may_have_been_sent {
            return UpgradeVerdict::Interrupted { activation };
        }
        awaiting_scan = true;
    }
    if !awaiting_scan {
        UpgradeVerdict::Clear
    } else if fully_scanned.is_some_and(|scanned| scanned >= activation - 1) {
        UpgradeVerdict::Interrupted { activation }
    } else {
        UpgradeVerdict::AwaitScan
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use pczt::roles::creator::Creator;
    use zcash_protocol::TxId;
    use zcash_protocol::consensus::{MAIN_NETWORK, TEST_NETWORK};

    const MAINNET_NU7: u32 = 3_543_405;
    const MAINNET_NU8: u32 = 3_685_000;
    const TESTNET_NU7: u32 = 4_465_026;
    const TESTNET_NU8: u32 = 4_726_000;

    fn h(height: u32) -> BlockHeight {
        BlockHeight::from_u32(height)
    }

    fn pczt_for(branch: BranchId) -> Vec<u8> {
        Creator::new(u32::from(branch), 3_600_000, 133, None, None)
            .expect("a PCZT can be created for every branch from NU5 on")
            .build()
            .expect("an empty PCZT builds")
            .serialize()
            .expect("an empty PCZT serializes")
    }

    fn broadcast() -> MigrationTxState {
        MigrationTxState::Broadcast {
            txid: TxId::from_bytes([1u8; 32]),
        }
    }

    fn mined() -> MigrationTxState {
        MigrationTxState::Mined {
            txid: TxId::from_bytes([2u8; 32]),
            height: h(3_543_000),
        }
    }

    fn verdict(
        rows: &[(MigrationTxState, &[u8])],
        next: u32,
        scanned: Option<u32>,
    ) -> UpgradeVerdict {
        upgrade_verdict(&MAIN_NETWORK, rows.iter().copied(), h(next), scanned.map(h))
    }

    fn testnet_verdict(
        rows: &[(MigrationTxState, &[u8])],
        next: u32,
        scanned: Option<u32>,
    ) -> UpgradeVerdict {
        upgrade_verdict(&TEST_NETWORK, rows.iter().copied(), h(next), scanned.map(h))
    }

    fn interrupted(activation: u32) -> UpgradeVerdict {
        UpgradeVerdict::Interrupted {
            activation: h(activation),
        }
    }

    #[test]
    fn clear_before_the_activation() {
        let old = pczt_for(BranchId::Nu6_3);
        assert_eq!(
            verdict(&[(MigrationTxState::Signed, &old)], MAINNET_NU7 - 1, None),
            UpgradeVerdict::Clear
        );
    }

    #[test]
    fn unsent_old_branch_transaction_is_interrupted_at_the_activation() {
        let old = pczt_for(BranchId::Nu6_3);
        assert_eq!(
            verdict(&[(MigrationTxState::Signed, &old)], MAINNET_NU7, None),
            interrupted(MAINNET_NU7)
        );
    }

    #[test]
    fn current_branch_and_mined_transactions_are_clear() {
        let old = pczt_for(BranchId::Nu6_3);
        let new = pczt_for(BranchId::Nu7);
        assert_eq!(
            verdict(
                &[(MigrationTxState::Signed, &new), (mined(), &old)],
                MAINNET_NU7,
                None
            ),
            UpgradeVerdict::Clear
        );
    }

    #[test]
    fn a_possibly_sent_old_branch_transaction_waits_for_the_scan() {
        let old = pczt_for(BranchId::Nu6_3);
        let rows = [(broadcast(), old.as_slice())];
        assert_eq!(
            verdict(&rows, MAINNET_NU7, Some(MAINNET_NU7 - 2)),
            UpgradeVerdict::AwaitScan
        );
        assert_eq!(verdict(&rows, MAINNET_NU7, None), UpgradeVerdict::AwaitScan);
        assert_eq!(
            verdict(&rows, MAINNET_NU7, Some(MAINNET_NU7 - 1)),
            interrupted(MAINNET_NU7)
        );
    }

    #[test]
    fn unreadable_pczt_is_ignored() {
        assert_eq!(
            verdict(
                &[(MigrationTxState::Signed, &[0u8, 1, 2])],
                MAINNET_NU7,
                None
            ),
            UpgradeVerdict::Clear
        );
    }

    #[test]
    fn a_possibly_sent_nu7_transaction_waits_for_the_scan_to_reach_nu8() {
        let nu7 = pczt_for(BranchId::Nu7);
        let rows = [(broadcast(), nu7.as_slice())];
        assert_eq!(
            testnet_verdict(&rows, TESTNET_NU8, Some(TESTNET_NU7)),
            UpgradeVerdict::AwaitScan
        );
        assert_eq!(
            testnet_verdict(&rows, TESTNET_NU8, Some(TESTNET_NU8 - 2)),
            UpgradeVerdict::AwaitScan
        );
        assert_eq!(
            testnet_verdict(&rows, TESTNET_NU8, Some(TESTNET_NU8 - 1)),
            interrupted(TESTNET_NU8)
        );
    }

    #[test]
    fn an_unsent_nu7_transaction_is_interrupted_at_nu8() {
        let nu7 = pczt_for(BranchId::Nu7);
        assert_eq!(
            testnet_verdict(&[(MigrationTxState::Signed, &nu7)], TESTNET_NU8, None),
            interrupted(TESTNET_NU8)
        );
        assert_eq!(
            testnet_verdict(&[(MigrationTxState::Signed, &nu7)], TESTNET_NU8 - 1, None),
            UpgradeVerdict::Clear
        );
    }

    #[test]
    fn an_nu8_transaction_is_clear_after_nu8() {
        let nu8 = pczt_for(BranchId::Nu8);
        assert_eq!(
            testnet_verdict(&[(broadcast(), &nu8)], TESTNET_NU8 + 10, None),
            UpgradeVerdict::Clear
        );
    }

    #[test]
    fn an_nu8_transaction_is_clear_before_nu8() {
        let nu8 = pczt_for(BranchId::Nu8);
        assert_eq!(
            testnet_verdict(&[(MigrationTxState::Signed, &nu8)], TESTNET_NU8 - 1, None),
            UpgradeVerdict::Clear
        );
        assert_eq!(
            testnet_verdict(&[(broadcast(), &nu8)], TESTNET_NU8 - 1, None),
            UpgradeVerdict::Clear
        );
        assert_eq!(
            testnet_verdict(&[(MigrationTxState::Signed, &nu8)], TESTNET_NU7, None),
            UpgradeVerdict::Clear
        );
    }

    #[test]
    fn an_nu8_transaction_in_the_mainnet_nu7_era_is_left_alone() {
        // Mainnet has an NU8 height with the backport, so a transaction built for NU8's branch is built for a
        // later upgrade than the NU7 era the next block is in. The gate does not judge it.
        let nu8 = pczt_for(BranchId::Nu8);
        assert_eq!(
            verdict(&[(MigrationTxState::Signed, &nu8)], MAINNET_NU7, None),
            UpgradeVerdict::Clear
        );
    }

    #[test]
    fn testnet_nu7_era_still_judges_against_nu7() {
        let old = pczt_for(BranchId::Nu6_3);
        let rows = [(broadcast(), old.as_slice())];
        assert_eq!(
            testnet_verdict(&rows, TESTNET_NU7, Some(TESTNET_NU7 - 2)),
            UpgradeVerdict::AwaitScan
        );
        assert_eq!(
            testnet_verdict(&rows, TESTNET_NU7, Some(TESTNET_NU7 - 1)),
            interrupted(TESTNET_NU7)
        );
    }

    #[test]
    fn mainnet_below_nu8_stays_in_the_nu7_era() {
        let old = pczt_for(BranchId::Nu6_3);
        let rows = [(broadcast(), old.as_slice())];
        assert_eq!(
            verdict(&rows, MAINNET_NU8 - 1, Some(MAINNET_NU7 - 1)),
            interrupted(MAINNET_NU7)
        );
        assert_eq!(
            interrupted(MAINNET_NU7).activation_height(),
            i64::from(MAINNET_NU7)
        );
    }

    #[test]
    fn mainnet_nu8_judges_a_possibly_sent_nu7_transaction_at_the_nu8_boundary() {
        let nu7 = pczt_for(BranchId::Nu7);
        let rows = [(broadcast(), nu7.as_slice())];
        assert_eq!(
            verdict(&rows, MAINNET_NU8, Some(MAINNET_NU8 - 2)),
            UpgradeVerdict::AwaitScan
        );
        assert_eq!(
            verdict(&rows, MAINNET_NU8, Some(MAINNET_NU8 - 1)),
            interrupted(MAINNET_NU8)
        );
        assert_eq!(verdict(&rows, MAINNET_NU8 - 1, None), UpgradeVerdict::Clear);
    }
}
