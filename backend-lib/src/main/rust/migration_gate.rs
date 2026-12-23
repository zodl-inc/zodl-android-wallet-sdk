//! The consensus-branch check for a running pool migration, from NU7 on.
//!
//! A migration transaction is built and signed for the consensus branch of the height it was
//! planned at. Every network upgrade (NU7, NU8, ...) changes the branch ID, and from its
//! activation on no block accepts a transaction built for the branch before it. A scheduled run
//! that spans an activation can therefore be left with transactions that can never be mined.
//!
//! [`check_submittable`] is the check every send runs before it submits a transaction: whether
//! the next block would accept it at all.

use std::fmt;
use std::io;

use pczt::Pczt;
use zcash_pool_migration::engine::MigrationTxState;
use zcash_primitives::transaction::Transaction;
use zcash_protocol::consensus::{BlockHeight, BranchId, NetworkUpgrade, Parameters};

/// The consensus branch ID recorded in a serialized PCZT, or `None` when it cannot be parsed.
pub(crate) fn pczt_consensus_branch_id(pczt: &[u8]) -> Option<u32> {
    Pczt::parse(pczt)
        .ok()
        .map(|parsed| *parsed.global().consensus_branch_id())
}

/// Whether a serialized transaction can still be mined in a given block, as the Kotlin side
/// decodes it: [`SUBMITTABLE_CODE`], [`WRONG_BRANCH_CODE`] or [`EXPIRED_CODE`].
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Submittability {
    /// The transaction was built for the block's consensus branch and has not expired by then.
    Submittable,
    /// The transaction was built for another consensus branch than the block's, so no such block
    /// accepts it.
    WrongBranch,
    /// The transaction's expiry height is below the block's height.
    Expired,
}

/// The code of [`Submittability::Submittable`]. No `SubmissionRefusal` in sdk-lib
/// (`cash.z.ecc.android.sdk.internal.SubmissionRefusal`) has it, so `SubmissionRefusal.fromCode`
/// decodes it to no refusal.
pub(crate) const SUBMITTABLE_CODE: i32 = 0;

/// The code of [`Submittability::WrongBranch`]. Must match `SubmissionRefusal.WRONG_BRANCH` in
/// sdk-lib (`cash.z.ecc.android.sdk.internal.SubmissionRefusal`).
pub(crate) const WRONG_BRANCH_CODE: i32 = 1;

/// The code of [`Submittability::Expired`]. Must match `SubmissionRefusal.EXPIRED` in sdk-lib
/// (`cash.z.ecc.android.sdk.internal.SubmissionRefusal`).
pub(crate) const EXPIRED_CODE: i32 = 2;

/// The expiry height a transaction carries when it never expires (ZIP 203).
pub(crate) const NO_EXPIRY: BlockHeight = BlockHeight::from_u32(0);

impl Submittability {
    pub(crate) fn code(self) -> i32 {
        match self {
            Submittability::Submittable => SUBMITTABLE_CODE,
            Submittability::WrongBranch => WRONG_BRANCH_CODE,
            Submittability::Expired => EXPIRED_CODE,
        }
    }
}

/// The bytes handed to [`check_submittable`] are not a transaction `zcash_primitives` can read.
#[derive(Debug)]
pub(crate) struct UnreadableTransaction(io::Error);

impl fmt::Display for UnreadableTransaction {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "the raw transaction cannot be read: {}", self.0)
    }
}

impl std::error::Error for UnreadableTransaction {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        Some(&self.0)
    }
}

/// Judges whether `raw_tx` can still be mined in the block at `next_height`: it must have been
/// built for the consensus branch `params` give that height, and its expiry height, unless zero
/// (no expiry), must not be below it.
///
/// The transaction is read with [`Transaction::read`], so its branch ID and expiry height come
/// from the version's own header layout. Version 5 and 6 headers carry the lock time between the
/// branch ID and the expiry height; version 7 (ZIP 248) has no lock time there, so its expiry
/// height directly follows the branch ID. From version 5 on the branch ID is read from the
/// encoding itself. A version 4 or older transaction carries none, so it is read as built for the
/// branch of `next_height`, and only its expiry height is judged.
pub(crate) fn check_submittable<P: Parameters>(
    params: &P,
    raw_tx: &[u8],
    next_height: BlockHeight,
) -> Result<Submittability, UnreadableTransaction> {
    let next_branch = BranchId::for_height(params, next_height);
    let tx = Transaction::read(raw_tx, next_branch).map_err(UnreadableTransaction)?;
    let expiry_height = tx.expiry_height();
    Ok(if tx.consensus_branch_id() != next_branch {
        Submittability::WrongBranch
    } else if expiry_height != NO_EXPIRY && expiry_height < next_height {
        Submittability::Expired
    } else {
        Submittability::Submittable
    })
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

/// Whether `branch` belongs to an upgrade that activates after `next_height`.
///
/// The engine builds each transfer for the later of its scheduled height and the commit target,
/// so a run committed before an upgrade can already hold transfers built for the upgrade's branch
/// when they are scheduled past its activation. Those wait for their own era and are not stranded.
/// A branch ID this build does not know, or one whose upgrade has no activation height on
/// `params`, is not known to be in the future and stays subject to the check.
fn activates_after<P: Parameters>(params: &P, branch: u32, next_height: BlockHeight) -> bool {
    BranchId::try_from(branch)
        .ok()
        .and_then(|branch| branch.height_bounds(params))
        .is_some_and(|(lower, _)| lower > next_height)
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
    let next_branch = u32::from(era);
    let mut awaiting_scan = false;
    for (state, pczt) in rows {
        // A transaction that was never proved or broadcast cannot have reached the network. A
        // planned one is not built yet, so it carries no branch to be stranded on.
        let may_have_been_sent = match state {
            MigrationTxState::Planned => continue,
            MigrationTxState::AwaitingSignature | MigrationTxState::Signed => false,
            MigrationTxState::Proved | MigrationTxState::Broadcast { .. } => true,
            MigrationTxState::Mined { .. } => continue,
        };
        let Some(branch) = pczt_consensus_branch_id(pczt) else {
            continue;
        };
        if branch == next_branch || activates_after(params, branch, next_height) {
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
    use zcash_protocol::local_consensus::LocalNetwork;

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

    /// The verdict on a local network on which every upgrade through NU7 activates at the mainnet
    /// NU7 height and NU8 never activates, as mainnet was before its NU8 height was set.
    fn without_nu8_verdict(
        rows: &[(MigrationTxState, &[u8])],
        next: u32,
        scanned: Option<u32>,
    ) -> UpgradeVerdict {
        let params = LocalNetwork::new(&[(NetworkUpgrade::Nu7, h(MAINNET_NU7))])
            .expect("a single step is in activation order");
        upgrade_verdict(&params, rows.iter().copied(), h(next), scanned.map(h))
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
    fn an_nu8_transaction_without_an_nu8_height_is_still_judged() {
        let nu8 = pczt_for(BranchId::Nu8);
        assert_eq!(
            without_nu8_verdict(&[(MigrationTxState::Signed, &nu8)], MAINNET_NU7, None),
            interrupted(MAINNET_NU7)
        );
    }

    #[test]
    fn an_unsent_mainnet_nu7_transaction_is_interrupted_at_nu8() {
        let nu7 = pczt_for(BranchId::Nu7);
        assert_eq!(
            verdict(&[(MigrationTxState::Signed, &nu7)], MAINNET_NU8, None),
            interrupted(MAINNET_NU8)
        );
        assert_eq!(
            verdict(&[(MigrationTxState::Signed, &nu7)], MAINNET_NU8 - 1, None),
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
    fn a_network_without_nu8_stays_in_the_nu7_era() {
        let old = pczt_for(BranchId::Nu6_3);
        let rows = [(broadcast(), old.as_slice())];
        assert_eq!(
            without_nu8_verdict(&rows, TESTNET_NU8, Some(MAINNET_NU7 - 1)),
            interrupted(MAINNET_NU7)
        );
        assert_eq!(
            interrupted(MAINNET_NU7).activation_height(),
            i64::from(MAINNET_NU7)
        );
    }
}

/// Real transactions of every version the submission check reads, built with `zcash_primitives`.
#[cfg(test)]
pub(crate) mod test_transactions {
    use transparent::address::Script;
    use transparent::bundle::{Authorized as TransparentAuthorized, Bundle, OutPoint, TxIn, TxOut};
    use zcash_primitives::transaction::{Authorized, Transaction, TransactionData, TxVersion};
    use zcash_protocol::consensus::{BlockHeight, BranchId};
    use zcash_protocol::value::{ZatBalance, Zatoshis};
    use zcash_script::script;

    fn serialize(tx: &Transaction) -> Vec<u8> {
        let mut bytes = Vec::new();
        tx.write(&mut bytes)
            .expect("a built transaction serializes");
        bytes
    }

    /// An empty version 5 transaction built for `branch`, expiring after `expiry`.
    pub(crate) fn v5(branch: BranchId, expiry: u32) -> Vec<u8> {
        let tx = TransactionData::<Authorized>::from_parts(
            TxVersion::V5,
            branch,
            0,
            BlockHeight::from_u32(expiry),
            None,
            None,
            None,
            None,
        )
        .expect("a version 5 transaction needs no value accounting")
        .freeze()
        .expect("an empty version 5 transaction freezes");
        serialize(&tx)
    }

    /// An empty version 6 transaction built for `branch`, expiring after `expiry`.
    pub(crate) fn v6(branch: BranchId, expiry: u32) -> Vec<u8> {
        let tx = TransactionData::<Authorized>::from_parts_v6(
            branch,
            0,
            BlockHeight::from_u32(expiry),
            None,
            None,
            None,
            None,
        )
        .freeze()
        .expect("an empty version 6 transaction freezes");
        serialize(&tx)
    }

    /// A version 7 (ZIP 248) transaction built for `branch`, expiring after `expiry`, that moves
    /// one transparent coin of 10 000 zatoshis to one transparent output. Its body starts at byte
    /// 16, right after the expiry height, with an empty value pool delta map and a one-entry
    /// effect bundle map, so bytes 16 to 19 read as the little-endian number 256.
    pub(crate) fn v7(branch: BranchId, expiry: u32) -> Vec<u8> {
        let value = Zatoshis::const_from_u64(10_000);
        let bundle = Bundle::from_legacy_parts(
            vec![TxIn::<TransparentAuthorized>::from_parts(
                OutPoint::new([1; 32], 0),
                Script(script::Code(Vec::new())),
                u32::MAX,
            )],
            vec![TxOut::new(value, Script(script::Code(Vec::new())))],
            TransparentAuthorized,
        );
        let tx = TransactionData::<Authorized>::from_parts_v7(
            branch,
            0,
            BlockHeight::from_u32(expiry),
            ZatBalance::zero(),
            |_| Some(value),
            Zatoshis::ZERO,
            Zatoshis::ZERO,
            Some(bundle),
            None,
            None,
            None,
        )
        .expect("the transparent coin pays the output exactly")
        .freeze()
        .expect("a balanced version 7 transaction freezes");
        serialize(&tx)
    }
}

#[cfg(test)]
mod submittability_tests {
    use super::test_transactions::{v5, v6, v7};
    use super::*;
    use zcash_primitives::transaction::{Transaction, TxVersion};
    use zcash_protocol::consensus::TEST_NETWORK;

    const TESTNET_NU7: u32 = 4_465_026;
    const TESTNET_NU8: u32 = 4_726_000;

    fn h(height: u32) -> BlockHeight {
        BlockHeight::from_u32(height)
    }

    fn check(raw_tx: &[u8], next: u32) -> Submittability {
        check_submittable(&TEST_NETWORK, raw_tx, h(next)).expect("a built transaction is readable")
    }

    fn read(raw_tx: &[u8]) -> Transaction {
        Transaction::read(raw_tx, BranchId::Nu8).expect("a built transaction is readable")
    }

    /// The little-endian number at bytes 16 to 19, where a version 5 or 6 header keeps the
    /// expiry height.
    fn bytes_16_to_19(raw_tx: &[u8]) -> u32 {
        let bytes: [u8; 4] = raw_tx
            .get(16..20)
            .and_then(|slice| slice.try_into().ok())
            .expect("the transaction is at least 20 bytes long");
        u32::from_le_bytes(bytes)
    }

    #[test]
    fn the_expiry_read_back_is_the_one_built_in() {
        let expiry = TESTNET_NU8 + 40;
        let v5 = v5(BranchId::Nu8, expiry);
        let v6 = v6(BranchId::Nu8, expiry);
        let v7 = v7(BranchId::Nu8, expiry);
        assert_eq!(read(&v5).version(), TxVersion::V5);
        assert_eq!(read(&v6).version(), TxVersion::V6);
        assert_eq!(read(&v7).version(), TxVersion::V7);
        for raw_tx in [&v5, &v6, &v7] {
            assert_eq!(read(raw_tx).expiry_height(), h(expiry));
            assert_eq!(read(raw_tx).consensus_branch_id(), BranchId::Nu8);
            assert_eq!(check(raw_tx, expiry), Submittability::Submittable);
            assert_eq!(check(raw_tx, expiry + 1), Submittability::Expired);
        }
        assert_eq!(
            bytes_16_to_19(&v5),
            expiry,
            "v5 keeps the expiry at byte 16"
        );
        assert_eq!(
            bytes_16_to_19(&v6),
            expiry,
            "v6 keeps the expiry at byte 16"
        );
    }

    #[test]
    fn a_v7_transaction_is_not_judged_by_its_body_bytes() {
        let next = TESTNET_NU8 + 495;
        let raw_tx = v7(BranchId::Nu8, next + 40);
        let misread = bytes_16_to_19(&raw_tx);
        assert!(
            misread != 0 && misread < next,
            "precondition: read at the v5 offset, the body looks like an expiry of {misread}, \
             long past"
        );
        assert_eq!(check(&raw_tx, next), Submittability::Submittable);
    }

    #[test]
    fn an_expired_v7_transaction_is_expired() {
        let next = TESTNET_NU8 + 495;
        assert_eq!(
            check(&v7(BranchId::Nu8, next - 1), next),
            Submittability::Expired
        );
    }

    #[test]
    fn a_v7_transaction_for_another_branch_is_the_wrong_branch() {
        let raw_tx = v7(BranchId::Nu8, TESTNET_NU8 + 40);
        assert_eq!(check(&raw_tx, TESTNET_NU8 - 1), Submittability::WrongBranch);
        assert_eq!(check(&raw_tx, TESTNET_NU7), Submittability::WrongBranch);
    }

    #[test]
    fn the_wrong_branch_wins_over_an_expiry() {
        let raw_tx = v7(BranchId::Nu8, TESTNET_NU8 - 10);
        assert_eq!(check(&raw_tx, TESTNET_NU8 - 1), Submittability::WrongBranch);
    }

    #[test]
    fn a_v5_transaction_is_still_judged() {
        let next = TESTNET_NU8 - 100;
        assert_eq!(
            check(&v5(BranchId::Nu7, next + 40), next),
            Submittability::Submittable
        );
        assert_eq!(
            check(&v5(BranchId::Nu7, next - 1), next),
            Submittability::Expired
        );
        assert_eq!(
            check(&v5(BranchId::Nu7, next + 40), TESTNET_NU8),
            Submittability::WrongBranch
        );
        assert_eq!(
            check(&v5(BranchId::Nu8, TESTNET_NU8 + 40), TESTNET_NU8),
            Submittability::Submittable
        );
    }

    #[test]
    fn a_zero_expiry_never_expires() {
        assert_eq!(
            check(&v5(BranchId::Nu8, 0), TESTNET_NU8 + 1_000),
            Submittability::Submittable
        );
        assert_eq!(
            check(&v7(BranchId::Nu8, 0), TESTNET_NU8 + 1_000),
            Submittability::Submittable
        );
    }

    #[test]
    fn garbage_bytes_are_unreadable_and_never_refused() {
        for garbage in [&[][..], &[0u8, 1, 2][..], &[0xFF; 64][..]] {
            assert!(check_submittable(&TEST_NETWORK, garbage, h(TESTNET_NU8)).is_err());
        }
        let truncated = v7(BranchId::Nu8, TESTNET_NU8 + 40);
        let truncated = truncated.get(..truncated.len() - 1).unwrap_or_default();
        assert!(check_submittable(&TEST_NETWORK, truncated, h(TESTNET_NU8)).is_err());
    }

    #[test]
    fn the_codes_are_the_ones_kotlin_decodes() {
        assert_eq!(SUBMITTABLE_CODE, 0);
        assert_eq!(WRONG_BRANCH_CODE, 1);
        assert_eq!(EXPIRED_CODE, 2);
        assert_eq!(Submittability::Submittable.code(), SUBMITTABLE_CODE);
        assert_eq!(Submittability::WrongBranch.code(), WRONG_BRANCH_CODE);
        assert_eq!(Submittability::Expired.code(), EXPIRED_CODE);
    }
}
