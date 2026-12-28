//! Tests for [`super::lock_residual`] and [`super::unlock_residual`].
//!
//! The wallet holds notes in both pools a balance can remain in, so every test can show that the
//! pool it does not name is left alone.

use std::collections::BTreeSet;
use std::path::PathBuf;
use std::sync::mpsc;
use std::thread;
use std::time::Duration;

use rusqlite::Connection;
use zcash_client_backend::data_api::{
    Account as _,
    testing::{AddressType, TestBuilder},
    wallet::ConfirmationsPolicy,
};
use zcash_client_sqlite::testing::{BlockCache, db::TestDbFactory};
use zcash_primitives::block::BlockHash;

use super::*;
use crate::migration::open_at_for_write;
use crate::migration_engine::{
    ImmediateSweepError, propose_immediate_sapling_send_max, propose_immediate_send_max,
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
    lock_residual(st.wallet_mut(), account, pool, tip).unwrap()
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
fn unlocking_a_wallet_without_a_chain_tip_is_zero() {
    let mut st = unscanned_wallet(ironwood_active_network());
    assert_eq!(st.wallet().chain_height().unwrap(), None);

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

/// A wallet with 500,000 zatoshi in two Sapling notes, in a database file that other connections
/// can open; the wallets the other tests use are in memory.
fn file_backed_sapling_wallet() -> TestWallet {
    let mut st = TestBuilder::new()
        .with_network(ironwood_active_network())
        .with_data_store_factory(TestDbFactory::file_backed())
        .with_block_cache(BlockCache::new())
        .with_account_from_sapling_activation(BlockHash([0; 32]))
        .build();
    let height = receive(&mut st, Received::Sapling(300_000));
    receive(&mut st, Received::Sapling(200_000));
    scan_from(&mut st, height);
    st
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

    let total = lock_residual(&mut wallet, account(&st), ResidualPool::Sapling, tip(&st))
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
            lock_residual(st.wallet_mut(), account, ResidualPool::Sapling, tip).unwrap(),
            Zatoshis::const_from_u64(value)
        );
    }
    let second_lock = st.wallet().get_locked_outputs(second).unwrap();
    assert_eq!(second_lock.len(), 1);

    assert_eq!(unlock(&mut st, ResidualPool::Sapling), 1);

    assert_eq!(locked(&st), Vec::new());
    assert_eq!(st.wallet().get_locked_outputs(second).unwrap(), second_lock);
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
