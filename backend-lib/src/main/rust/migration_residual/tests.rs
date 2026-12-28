//! Tests for [`super::lock_residual`] and [`super::unlock_residual`].
//!
//! The wallet holds notes in both pools a balance can remain in, so every test can show that the
//! pool it does not name is left alone.

use std::collections::BTreeSet;
use std::path::PathBuf;
use std::sync::mpsc;
use std::thread;
use std::time::Duration;

use rand::{SeedableRng, rngs::StdRng};
use rusqlite::Connection;
use zcash_client_backend::data_api::{
    Account as _,
    testing::{AddressType, TestBuilder},
    wallet::ConfirmationsPolicy,
};
use zcash_client_sqlite::testing::{
    BlockCache,
    db::{TestDb, TestDbFactory},
};
use zcash_pool_migration::{
    engine::{
        MigrationStatus, MigrationTxKind, PoolMigrationRead as _, PoolMigrationWrite as _,
        commit_preparation, plan_migration,
    },
    satisfiability::ReplanThreshold,
};
use zcash_primitives::block::BlockHash;
use zcash_protocol::{TxId, consensus::Network};

use super::*;
use crate::migration::open_at_for_write;
use crate::migration_engine::{
    Backend, ImmediateSweepError, propose_immediate_sapling_send_max, propose_immediate_send_max,
};
use crate::send_max::tests::{
    Received, TestProposal, TestWallet, ironwood_active_network, receive, scan_from, spent_notes,
    spent_pools, unscanned_wallet, wallet_with,
};
use crate::system_rng;

/// The owner of a lock some other flow holds, such as a scheduled migration run.
const OTHER_OWNER: LockOwner = LockOwner::new([1; 32]);

/// A wallet with 500,000 zatoshi in two Sapling notes and 400,000 in one Orchard note.
fn two_pool_wallet() -> TestWallet {
    wallet_with(
        ironwood_active_network(),
        &[
            Received::Sapling(300_000),
            Received::Orchard(400_000),
            Received::Sapling(200_000),
        ],
    )
}

fn account(st: &TestWallet) -> AccountUuid {
    st.test_account().unwrap().id()
}

fn tip(st: &TestWallet) -> BlockHeight {
    st.wallet().chain_height().unwrap().unwrap()
}

fn lock(st: &mut TestWallet, pool: ResidualPool) -> Zatoshis {
    let account = account(st);
    let tip = tip(st);
    lock_residual(st.wallet_mut(), account, pool, None, Some(tip)).unwrap()
}

fn unlock(st: &mut TestWallet, pool: ResidualPool) -> usize {
    let account = account(st);
    unlock_residual(st.wallet_mut().db_mut(), account, pool).unwrap()
}

fn locked(st: &TestWallet) -> Vec<OutputRef> {
    st.wallet().get_locked_outputs(account(st)).unwrap()
}

fn locked_pools(st: &TestWallet) -> Vec<PoolType> {
    locked(st).iter().map(OutputRef::pool).collect()
}

/// Locks one Sapling note as [`OTHER_OWNER`], returning it and its value.
fn lock_a_sapling_note_as_another_owner(st: &mut TestWallet) -> (OutputRef, u64) {
    let target = TargetHeight::from(tip(st) + 1);
    let notes = st
        .wallet()
        .select_unspent_notes(
            account(st),
            &[ShieldedPool::Sapling],
            target,
            &[],
            LockFilter::Policy(&LockedInputPolicy::Exclude),
        )
        .unwrap();
    let note = &notes.sapling()[0];
    let output = OutputRef::new(
        *note.txid(),
        PoolType::SAPLING,
        u32::from(note.output_index()),
    );
    let value = note.note().value().inner();
    st.wallet_mut()
        .lock_outputs(&[output], OTHER_OWNER, RESIDUAL_LOCK_EXPIRY)
        .unwrap();
    (output, value)
}

fn sweep_sapling(st: &mut TestWallet) -> Result<TestProposal, ImmediateSweepError> {
    let account = account(st);
    let network = *st.network();
    propose_immediate_sapling_send_max(&network, st.wallet_mut(), account)
}

#[test]
fn locking_sapling_locks_every_sapling_note_and_no_orchard_note() {
    let mut st = two_pool_wallet();

    assert_eq!(
        lock(&mut st, ResidualPool::Sapling),
        Zatoshis::const_from_u64(500_000)
    );
    assert_eq!(locked_pools(&st), vec![PoolType::SAPLING; 2]);
}

#[test]
fn locking_orchard_locks_every_orchard_note_and_no_sapling_note() {
    let mut st = two_pool_wallet();

    assert_eq!(
        lock(&mut st, ResidualPool::Orchard),
        Zatoshis::const_from_u64(400_000)
    );
    assert_eq!(locked_pools(&st), vec![PoolType::ORCHARD]);
}

#[test]
fn unlocking_one_pool_keeps_the_other_pools_lock() {
    let mut st = two_pool_wallet();
    lock(&mut st, ResidualPool::Sapling);
    lock(&mut st, ResidualPool::Orchard);

    assert_eq!(unlock(&mut st, ResidualPool::Sapling), 2);
    assert_eq!(locked_pools(&st), vec![PoolType::ORCHARD]);

    lock(&mut st, ResidualPool::Sapling);
    assert_eq!(unlock(&mut st, ResidualPool::Orchard), 1);
    assert_eq!(locked_pools(&st), vec![PoolType::SAPLING; 2]);
}

/// A note another owner holds neither fails the lock nor changes hands, in either direction.
#[test]
fn a_note_another_owner_locked_stays_theirs() {
    let mut st = two_pool_wallet();
    let (other, other_value) = lock_a_sapling_note_as_another_owner(&mut st);

    assert_eq!(
        lock(&mut st, ResidualPool::Sapling),
        Zatoshis::const_from_u64(500_000 - other_value)
    );
    assert_eq!(unlock(&mut st, ResidualPool::Sapling), 1);
    assert_eq!(locked(&st), vec![other]);
    assert!(
        st.wallet_mut().unlock_output(&other, OTHER_OWNER).unwrap(),
        "the note is still locked under its own owner"
    );
}

#[test]
fn repeating_the_lock_locks_nothing_more() {
    let mut st = two_pool_wallet();
    lock(&mut st, ResidualPool::Sapling);

    assert_eq!(lock(&mut st, ResidualPool::Sapling), Zatoshis::ZERO);
    assert_eq!(unlock(&mut st, ResidualPool::Sapling), 2);
}

#[test]
fn a_note_still_confirming_is_locked() {
    let mut st = two_pool_wallet();
    let height = receive(&mut st, Received::Sapling(100_000));
    scan_from(&mut st, height);
    let summary = st
        .get_wallet_summary(ConfirmationsPolicy::default())
        .unwrap();
    assert_eq!(
        summary.account_balances()[&account(&st)]
            .sapling_balance()
            .spendable_value(),
        Zatoshis::const_from_u64(500_000),
        "the new note is not spendable yet"
    );

    assert_eq!(
        lock(&mut st, ResidualPool::Sapling),
        Zatoshis::const_from_u64(600_000)
    );
    assert_eq!(locked_pools(&st), vec![PoolType::SAPLING; 3]);
}

#[test]
fn nothing_to_lock_or_unlock_is_zero() {
    let mut st = wallet_with(ironwood_active_network(), &[Received::Orchard(400_000)]);

    assert_eq!(lock(&mut st, ResidualPool::Sapling), Zatoshis::ZERO);
    assert_eq!(unlock(&mut st, ResidualPool::Sapling), 0);
    assert_eq!(unlock(&mut st, ResidualPool::Orchard), 0);
}

#[test]
fn locking_or_unlocking_a_wallet_without_a_chain_tip_is_zero() {
    let mut st = unscanned_wallet(ironwood_active_network());
    let account = account(&st);
    let no_tip = st.wallet().chain_height().unwrap();
    assert_eq!(no_tip, None);

    for pool in [ResidualPool::Sapling, ResidualPool::Orchard] {
        assert_eq!(
            lock_residual(st.wallet_mut(), account, pool, None, no_tip).unwrap(),
            Zatoshis::ZERO
        );
    }
    assert_eq!(unlock(&mut st, ResidualPool::Sapling), 0);
    assert_eq!(unlock(&mut st, ResidualPool::Orchard), 0);
}

/// Users hold locks placed under these owner bytes, so a change to them would strand the locks.
#[test]
fn a_lock_under_the_shipped_owner_bytes_is_released() {
    let mut st = two_pool_wallet();
    lock(&mut st, ResidualPool::Orchard);
    let output = locked(&st)[0];
    let shipped = LockOwner::new([
        0x7a, 0x61, 0x73, 0x68, 0x69, 0x2d, 0x6d, 0x69, 0x67, 0x72, 0x61, 0x74, 0x69, 0x6f, 0x6e,
        0x2d, 0x64, 0x75, 0x73, 0x74, 0x2d, 0x6c, 0x6f, 0x63, 0x6b, 0x2d, 0x6f, 0x77, 0x6e, 0x65,
        0x72, 0x21,
    ]);
    assert!(
        st.wallet_mut().unlock_output(&output, shipped).unwrap(),
        "the lock is placed under the shipped owner"
    );

    st.wallet_mut()
        .lock_outputs(&[output], shipped, RESIDUAL_LOCK_EXPIRY)
        .unwrap();
    assert_eq!(unlock(&mut st, ResidualPool::Orchard), 1);
    assert_eq!(locked(&st), Vec::new());
}

#[test]
fn a_locked_sapling_balance_is_not_swept_until_it_is_unlocked() {
    let mut st = two_pool_wallet();
    lock(&mut st, ResidualPool::Sapling);

    assert!(
        matches!(
            sweep_sapling(&mut st),
            Err(ImmediateSweepError::Proposal(text)) if text.contains("InsufficientFunds")
        ),
        "nothing in Sapling is left to spend"
    );
    let account = account(&st);
    let network = *st.network();
    let orchard = propose_immediate_send_max(&network, st.wallet_mut(), account)
        .expect("the Orchard sweep still proposes");
    assert_eq!(
        spent_pools(&orchard),
        BTreeSet::from([ShieldedPool::Orchard])
    );

    unlock(&mut st, ResidualPool::Sapling);
    let sapling = sweep_sapling(&mut st).expect("the unlocked notes are swept");
    assert_eq!(spent_notes(&sapling).len(), 2);
}

#[test]
fn an_immediate_sapling_sweep_leaves_the_orchard_lock() {
    let mut st = two_pool_wallet();
    lock(&mut st, ResidualPool::Orchard);

    let proposal = sweep_sapling(&mut st).expect("the Sapling sweep proposes");

    assert_eq!(
        spent_pools(&proposal),
        BTreeSet::from([ShieldedPool::Sapling])
    );
    assert_eq!(locked_pools(&st), vec![PoolType::ORCHARD]);
}

/// A wallet holding `notes`, in a database file that other connections can open; the wallets the
/// other tests use are in memory.
fn file_backed_wallet(notes: &[Received]) -> TestWallet {
    let mut st = TestBuilder::new()
        .with_network(ironwood_active_network())
        .with_data_store_factory(TestDbFactory::file_backed())
        .with_block_cache(BlockCache::new())
        .with_account_from_sapling_activation(BlockHash([0; 32]))
        .build();
    let heights: Vec<_> = notes.iter().map(|note| receive(&mut st, *note)).collect();
    scan_from(&mut st, heights[0]);
    st
}

/// A wallet with 500,000 zatoshi in two Sapling notes, in a database file.
fn file_backed_sapling_wallet() -> TestWallet {
    file_backed_wallet(&[Received::Sapling(300_000), Received::Sapling(200_000)])
}

/// The path of the wallet's database file.
fn db_path(st: &TestWallet) -> PathBuf {
    let path = st.wallet().conn().path().unwrap_or_default();
    assert!(!path.is_empty(), "the test wallet is backed by a file");
    PathBuf::from(path)
}

/// Takes the write lock on the database at `path` from another connection, as the sync does, and
/// releases it a second later. Returns once the lock is taken.
fn hold_the_write_lock(path: PathBuf) -> thread::JoinHandle<()> {
    let (writing, writer_started) = mpsc::channel();
    let writer = thread::spawn(move || {
        let conn = Connection::open(path).expect("the second connection opens");
        conn.execute_batch("BEGIN IMMEDIATE")
            .expect("the write lock is free");
        writing.send(()).expect("the test is waiting");
        thread::sleep(Duration::from_secs(1));
        conn.execute_batch("COMMIT").expect("the writer commits");
    });
    writer_started.recv().expect("the writer takes the lock");
    writer
}

/// Another connection writing to the wallet database (the sync, say) delays a lock instead of
/// failing it. The wallet is opened the way the JNI entry point opens it.
#[test]
fn locking_waits_for_a_concurrent_writer() {
    let st = file_backed_sapling_wallet();
    let path = db_path(&st);
    let (mut wallet, _store_conn) =
        open_at_for_write(system_rng(), &path, *st.network()).expect("the wallet opens");
    let writer = hold_the_write_lock(path);

    let total = lock_residual(
        &mut wallet,
        account(&st),
        ResidualPool::Sapling,
        None,
        Some(tip(&st)),
    )
    .expect("the lock waits for the writer");

    assert_eq!(total, Zatoshis::const_from_u64(500_000));
    assert_eq!(locked_pools(&st), vec![PoolType::SAPLING; 2]);
    writer.join().expect("the writer thread finishes");
}

/// Another connection writing to the wallet database (the sync, say) delays an unlock instead of
/// failing it.
#[test]
fn unlocking_waits_for_a_concurrent_writer() {
    let mut st = file_backed_sapling_wallet();
    lock(&mut st, ResidualPool::Sapling);
    st.wallet()
        .conn()
        .busy_timeout(Duration::from_secs(15))
        .unwrap();
    let writer = hold_the_write_lock(db_path(&st));

    assert_eq!(unlock(&mut st, ResidualPool::Sapling), 2);
    writer.join().expect("the writer thread finishes");
}

#[test]
fn unlocking_one_account_keeps_the_other_accounts_lock() {
    let mut st = unscanned_wallet(ironwood_active_network());
    let first = account(&st);
    let (second, second_usk) = st.create_account_from_test_seed("second");
    let height = receive(&mut st, Received::Sapling(300_000));
    let second_fvk = second_usk
        .sapling()
        .unwrap()
        .to_diversifiable_full_viewing_key();
    st.generate_next_block(
        &second_fvk,
        AddressType::DefaultExternal,
        Zatoshis::const_from_u64(200_000),
    );
    scan_from(&mut st, height);
    let tip = tip(&st);
    for (account, value) in [(first, 300_000), (second, 200_000)] {
        assert_eq!(
            lock_residual(
                st.wallet_mut(),
                account,
                ResidualPool::Sapling,
                None,
                Some(tip)
            )
            .unwrap(),
            Zatoshis::const_from_u64(value)
        );
    }
    let second_lock = st.wallet().get_locked_outputs(second).unwrap();
    assert_eq!(second_lock.len(), 1);

    assert_eq!(unlock(&mut st, ResidualPool::Sapling), 1);

    assert_eq!(locked(&st), Vec::new());
    assert_eq!(st.wallet().get_locked_outputs(second).unwrap(), second_lock);
}

/// Two Orchard notes that are each worth a ZIP 318 denomination plus the fee of the transfer that
/// moves it, so that a migration spends each directly in a transfer of its own.
const FUNDING_NOTES: [u64; 2] = [1_015_000, 2_015_000];

/// An Orchard note too small to migrate, which is what a migration leaves behind. It is worth more
/// than the fee of a preparation transaction, which the plan sets aside before it adds the second
/// transfer.
const LEFTOVER_NOTE: u64 = 100_000;

/// A Sapling note, which no migration run in the store spends.
const SAPLING_NOTE: u64 = 300_000;

/// A wallet that has committed a migration run of two transfers, one for each of
/// [`FUNDING_NOTES`], through the engine and the migration store. Both transfers are signed and
/// not proved, so nothing is locked yet.
fn wallet_with_a_signed_run() -> TestWallet {
    let st = file_backed_wallet(&[
        Received::Orchard(FUNDING_NOTES[0]),
        Received::Orchard(FUNDING_NOTES[1]),
        Received::Orchard(LEFTOVER_NOTE),
        Received::Sapling(SAPLING_NOTE),
    ]);
    let run = commit_run(&st);
    assert_eq!(run.transactions().len(), FUNDING_NOTES.len());
    for tx in run.transactions() {
        assert!(matches!(tx.kind(), MigrationTxKind::Transfer { .. }));
        assert_eq!(tx.state(), MigrationTxState::Signed);
    }
    assert_eq!(locked(&st), Vec::new());
    st
}

/// Plans a migration of the wallet's Orchard balance, signs it and commits it to the store.
fn commit_run(st: &TestWallet) -> MigrationState {
    let network = *st.network();
    let usk = st.test_account().unwrap().usk().clone();
    let target = tip(st) + 1;
    let mut rng = StdRng::seed_from_u64(0);
    with_store(st, |backend| {
        let plan = plan_migration(&network, backend, &mut rng).expect("the balance is migratable");
        commit_preparation(
            &network,
            target,
            backend,
            usk.orchard().unwrap(),
            &plan,
            &mut rng,
            ReplanThreshold::DEFAULT,
        )
        .expect("the run commits")
    })
}

/// Runs `f` on the account's migration store, opened over a second connection to the wallet's
/// file as the JNI entry points open it.
fn with_store<T>(st: &TestWallet, f: impl FnOnce(&mut Backend<'_, TestDb>) -> T) -> T {
    let mut conn = Connection::open(db_path(st)).expect("the store connection opens");
    // The store uses the network only to finalize a proved transaction, which no test here does.
    let mut backend = Backend::new(st.wallet(), account(st), &mut conn, Network::TestNetwork)
        .expect("the store opens");
    f(&mut backend)
}

/// The run the store reports as pending.
fn pending_run(st: &TestWallet) -> Option<MigrationState> {
    with_store(st, |backend| backend.get_migration()).expect("the run reads")
}

/// Locks `pool` beside whatever run the store reports, as the JNI entry point does.
fn lock_beside_the_run(
    st: &mut TestWallet,
    pool: ResidualPool,
) -> Result<Zatoshis, LockResidualError<SqliteClientError>> {
    let run = pending_run(st);
    let account = account(st);
    let tip = tip(st);
    lock_residual(st.wallet_mut(), account, pool, run.as_ref(), Some(tip))
}

/// The unlocked Orchard note worth `value`.
fn orchard_note(st: &TestWallet, value: u64) -> OutputRef {
    let notes = st
        .wallet()
        .select_unspent_notes(
            account(st),
            &[ShieldedPool::Orchard],
            TargetHeight::from(tip(st) + 1),
            &[],
            LockFilter::Policy(&LockedInputPolicy::Exclude),
        )
        .unwrap();
    let note = notes
        .orchard()
        .iter()
        .find(|note| note.note().value().inner() == value)
        .expect("the wallet holds the note");
    OutputRef::new(
        *note.txid(),
        PoolType::ORCHARD,
        u32::from(note.output_index()),
    )
}

/// Leaves transfer `crossing` as proving does: `Proved` in the store, with the note it spends
/// locked under an owner of its own. The proof itself is not made.
fn mark_proved(st: &mut TestWallet, crossing: usize) -> OutputRef {
    let run = pending_run(st).expect("the run is pending");
    let funding = run.funding_notes()[crossing].into_u64();
    let transfer = run
        .transactions()
        .iter()
        .find(|tx| tx.kind() == MigrationTxKind::Transfer { crossing })
        .expect("the run has the transfer")
        .id();
    let note = orchard_note(st, funding);
    st.wallet_mut()
        .lock_outputs(&[note], OTHER_OWNER, RESIDUAL_LOCK_EXPIRY)
        .unwrap();
    with_store(st, |backend| {
        backend.update_transaction(transfer, MigrationTxState::Proved)
    })
    .expect("the store records the proof");
    note
}

fn assert_orchard_lock_is_refused(st: &mut TestWallet) {
    let error = lock_beside_the_run(st, ResidualPool::Orchard)
        .expect_err("the run still needs its funding notes");
    assert!(matches!(error, LockResidualError::MigrationUnfinished));
    // `looksLikeSyncRace` in Kotlin retries a failure whose text contains either of these.
    let text = error.to_string();
    assert!(!text.contains("InsufficientFunds") && !text.contains("database is locked"));
}

#[test]
fn a_run_with_unproved_transfers_refuses_the_orchard_lock() {
    let mut st = wallet_with_a_signed_run();

    assert_orchard_lock_is_refused(&mut st);

    assert_eq!(locked(&st), Vec::new());
}

#[test]
fn a_partly_proved_run_refuses_the_orchard_lock_and_keeps_its_own() {
    let mut st = wallet_with_a_signed_run();
    let proved = mark_proved(&mut st, 0);

    assert_orchard_lock_is_refused(&mut st);

    assert_eq!(locked(&st), vec![proved]);
    assert!(
        st.wallet_mut().unlock_output(&proved, OTHER_OWNER).unwrap(),
        "the note is still locked for its transfer"
    );
}

#[test]
fn a_run_with_unproved_transfers_does_not_block_the_sapling_lock() {
    let mut st = wallet_with_a_signed_run();

    assert_eq!(
        lock_beside_the_run(&mut st, ResidualPool::Sapling).unwrap(),
        Zatoshis::const_from_u64(SAPLING_NOTE)
    );
    assert_eq!(locked_pools(&st), vec![PoolType::SAPLING]);
}

#[test]
fn an_all_proved_run_leaves_only_the_leftover_to_lock() {
    let mut st = wallet_with_a_signed_run();
    let proved = [mark_proved(&mut st, 0), mark_proved(&mut st, 1)];

    assert_eq!(
        lock_beside_the_run(&mut st, ResidualPool::Orchard).unwrap(),
        Zatoshis::const_from_u64(LEFTOVER_NOTE)
    );
    for note in &proved {
        assert!(
            st.wallet_mut().unlock_output(note, OTHER_OWNER).unwrap(),
            "the note is still locked for its transfer"
        );
    }
}

#[test]
fn a_cancelled_run_does_not_block_the_orchard_lock() {
    let mut st = wallet_with_a_signed_run();
    with_store(&st, |backend| backend.cancel_migration()).expect("the run cancels");
    assert!(pending_run(&st).is_none());

    assert_eq!(
        lock_beside_the_run(&mut st, ResidualPool::Orchard).unwrap(),
        Zatoshis::const_from_u64(FUNDING_NOTES[0] + FUNDING_NOTES[1] + LEFTOVER_NOTE)
    );
}

#[test]
fn a_finished_run_does_not_block_the_orchard_lock() {
    let mut st = wallet_with_a_signed_run();
    let mut run = pending_run(&st).expect("the run is pending");
    let mined = tip(&st);
    let ids: Vec<_> = run.transactions().iter().map(|tx| tx.id()).collect();
    for id in ids {
        run.mark_broadcast(id);
        run.mark_mined(id, mined);
    }
    assert_eq!(run.status(), MigrationStatus::Complete);
    with_store(&st, |backend| backend.replace_migration(&run)).expect("the run is stored");
    assert!(pending_run(&st).is_none());

    // The transfers are not on the test chain, so the wallet still counts their notes as unspent.
    assert_eq!(
        lock_beside_the_run(&mut st, ResidualPool::Orchard).unwrap(),
        Zatoshis::const_from_u64(FUNDING_NOTES[0] + FUNDING_NOTES[1] + LEFTOVER_NOTE)
    );
}

/// The store never reports a terminal run, but one that is passed in needs no notes either.
#[test]
fn a_terminal_run_claims_nothing_more_whatever_state_it_stopped_in() {
    let st = wallet_with_a_signed_run();
    let mut run = pending_run(&st).expect("the run is pending");
    assert_eq!(MigrationNotes::from(&run), MigrationNotes::Unclaimed);

    run.mark_cancelled();

    assert_eq!(MigrationNotes::from(&run), MigrationNotes::Claimed);
}

/// A preparation transaction that is not proved counts as much as a transfer.
#[test]
fn an_unproved_preparation_refuses_the_orchard_lock() {
    let mut st = file_backed_wallet(&[Received::Orchard(5_000_000)]);
    commit_run(&st);
    let run = pending_run(&st).expect("the run is pending");
    let transfers: Vec<_> = run
        .transactions()
        .iter()
        .filter(|tx| matches!(tx.kind(), MigrationTxKind::Transfer { .. }))
        .map(|tx| tx.id())
        .collect();
    assert!(
        transfers.len() < run.transactions().len(),
        "the run splits its note first"
    );
    for id in transfers {
        with_store(&st, |backend| {
            backend.update_transaction(id, MigrationTxState::Proved)
        })
        .expect("the store records the proof");
    }

    assert_orchard_lock_is_refused(&mut st);

    assert_eq!(locked(&st), Vec::new());
}

#[test]
fn a_transaction_claims_its_notes_from_its_proof_on() {
    let txid = TxId::from_bytes([1; 32]);
    let height = BlockHeight::from_u32(1);
    for state in [
        MigrationTxState::Planned,
        MigrationTxState::AwaitingSignature,
        MigrationTxState::Signed,
    ] {
        assert_eq!(MigrationNotes::from(state), MigrationNotes::Unclaimed);
    }
    for state in [
        MigrationTxState::Proved,
        MigrationTxState::Broadcast { txid },
        MigrationTxState::Mined { txid, height },
    ] {
        assert_eq!(MigrationNotes::from(state), MigrationNotes::Claimed);
    }
}

#[test]
fn a_pool_code_names_its_pool() {
    assert_eq!(
        ResidualPool::try_from(ORCHARD_POOL_CODE),
        Ok(ResidualPool::Orchard)
    );
    assert_eq!(
        ResidualPool::try_from(SAPLING_POOL_CODE),
        Ok(ResidualPool::Sapling)
    );
}

#[test]
fn an_unknown_pool_code_is_a_typed_error() {
    for code in [-1, 2, jint::MAX] {
        assert_eq!(
            ResidualPool::try_from(code),
            Err(ResidualPoolError::UnknownCode)
        );
    }
}
