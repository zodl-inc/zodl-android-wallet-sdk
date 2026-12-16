//! Tests for [`super::spending_keys`] and [`super::spend_policy`].
//!
//! The wallets are `zcash_client_backend`'s synthetic test wallets on a network where NU8 is
//! active, with one account derived from the test seed. A post-quantum coin reaches an account
//! as the SDK's move delivers it: a payment of the account's Orchard funds to its own
//! post-quantum address, mined and scanned.

use std::convert::Infallible;

use nonempty::NonEmpty;
use secrecy::{ExposeSecret, SecretVec};
use zcash_address::ZcashAddress;
use zcash_client_backend::{
    data_api::{
        AccountBirthday, AccountPurpose, WalletWrite, Zip32Derivation,
        wallet::{ConfirmationsPolicy, create_proposed_transactions},
    },
    wallet::OvkPolicy,
};
use zcash_keys::{
    address::{Address, UnifiedAddress},
    keys::{
        UnifiedAddressRequest,
        transparent::pq::{PqKeyIndex, pq_receiver},
    },
};
use zcash_protocol::{TxId, value::Zatoshis};

use super::*;
use crate::{
    proving::NoSaplingProver,
    quantum_safe::receivers::{pq_address, provision_pq_receivers},
    send_max::tests::{
        CONFIRMATIONS, NOTE_VALUE, Received, TestProposal, TestWallet, external_recipient,
        mine_empty_blocks, nu8_network, propose_max_to, scan_from, wallet_with,
    },
    size_bound::TransactionSizeBound,
    system_rng,
};

/// The value of the payment that only a post-quantum coin can fund in these tests.
const PAYMENT: Zatoshis = Zatoshis::const_from_u64(10_000);

fn seed_account(st: &TestWallet) -> AccountUuid {
    st.test_account().unwrap().id()
}

fn test_seed(st: &TestWallet) -> SecretVec<u8> {
    SecretVec::new(st.test_seed().unwrap().expose_secret().clone())
}

/// Builds `proposal` with `keys`, as the JNI `createProposedTransactions` builds it. A failure is
/// returned, boxed, as the [`PqSpendError::of_create_error`] it maps to, with its description.
fn build(
    st: &mut TestWallet,
    keys: &SpendingKeys,
    proposal: &TestProposal,
) -> Result<NonEmpty<TxId>, Box<(Option<PqSpendError>, String)>> {
    let network = *st.network();
    let clock = st.clock().clone();
    create_proposed_transactions::<_, _, Infallible, _, Infallible, _>(
        st.wallet_mut(),
        &network,
        &clock,
        &mut system_rng(),
        &NoSaplingProver,
        &NoSaplingProver,
        keys,
        OvkPolicy::Sender,
        proposal,
        None,
    )
    .map_err(|e| Box::new((PqSpendError::of_create_error(&e), e.to_string())))
}

/// Mines the transaction `txid` and enough empty blocks after it for its outputs to be
/// spendable under the default confirmations policy, and scans them.
fn mine(st: &mut TestWallet, txid: TxId) {
    let (height, _) = st.generate_next_block_including(txid);
    mine_empty_blocks(st, CONFIRMATIONS);
    scan_from(st, height);
}

/// Pays the whole spendable balance of the test account to `recipient` with the account's
/// spending key, and mines the payment.
fn pay_everything_to(st: &mut TestWallet, recipient: ZcashAddress) {
    let proposal = propose_max_to(st, recipient);
    let usk = st.test_account().unwrap().usk().clone();
    let txids = build(st, &SpendingKeys::from_unified_spending_key(usk), &proposal)
        .unwrap_or_else(|f| panic!("the payment builds with the spending key: {}", f.1));
    mine(st, *txids.first());
}

/// A wallet whose seed account holds only a post-quantum coin, paid to its own post-quantum
/// address after [`provision_pq_receivers`] stored the account's receivers and registered the
/// key of index zero.
fn wallet_with_own_pq_coin() -> TestWallet {
    let mut st = wallet_with(nu8_network(), &[Received::Orchard(NOTE_VALUE)]);
    let account = seed_account(&st);
    let seed = test_seed(&st);
    provision_pq_receivers(st.wallet_mut().db_mut(), &nu8_network(), account, seed).unwrap();
    let address = pq_address(st.wallet_mut().db_mut(), &nu8_network(), account)
        .unwrap()
        .expect("a provisioned account has a post-quantum address");
    let recipient = Address::from(address).to_zcash_address(st.network());
    pay_everything_to(&mut st, recipient);
    st
}

/// A wallet whose seed account holds only a post-quantum coin at index zero, with the receivers
/// stored as a wallet provisioned before the SDK registered the key of index zero stored them:
/// without that key.
fn wallet_with_unregistered_pq_coin() -> TestWallet {
    let mut st = wallet_with(nu8_network(), &[Received::Orchard(NOTE_VALUE)]);
    let account = seed_account(&st);
    let signer = SeedPqSigner::new(test_seed(&st)).unwrap();
    let request = st
        .wallet()
        .pq_p2sh_receiver_request(account)
        .unwrap()
        .expect("a fresh account lacks its receivers");
    let start = *request.indices().start();
    let receivers = (start.to_u32()..=request.indices().end().to_u32())
        .map(|i| {
            let origin = PqKeyOrigin::zip333(
                st.network().network_type(),
                zip32::AccountId::ZERO,
                Scope::External,
                PqKeyIndex::from_u32(i).unwrap(),
                Scheme::BONSAI,
                KeyMode::default(),
            );
            pq_receiver(&signer.public_key(&origin).unwrap())
        })
        .collect::<Vec<_>>();
    st.wallet_mut()
        .store_pq_p2sh_receivers(account, start, &receivers)
        .unwrap();
    let address = pq_address(st.wallet_mut().db_mut(), &nu8_network(), account)
        .unwrap()
        .expect("the account has a stored receiver to issue");
    let recipient = Address::from(address).to_zcash_address(st.network());
    pay_everything_to(&mut st, recipient);
    st
}

/// Runs [`register_missing_pq_spending_key`] for `account` with `seed`.
fn register_missing(
    st: &mut TestWallet,
    account: AccountUuid,
    seed: &SecretVec<u8>,
) -> Result<bool, PqSpendError> {
    register_missing_pq_spending_key(st.wallet_mut().db_mut(), &nu8_network(), account, seed)
}

/// The post-quantum balance of `account` that the wallet reports as spendable.
fn pq_spendable(st: &TestWallet, account: AccountUuid) -> Zatoshis {
    let summary = st
        .get_wallet_summary(ConfirmationsPolicy::default())
        .expect("a scanned wallet has a summary");
    crate::pq_balance::PqTransparentBalance::of(&summary.account_balances()[&account])
        .unwrap()
        .spendable()
}

/// Proposes a payment of [`PAYMENT`] from `account` to an Orchard address outside the wallet, as
/// the JNI `proposeTransfer` proposes it, and decodes it as the JNI
/// `createProposedTransactions` does.
fn propose_payment(st: &mut TestWallet, account: AccountUuid) -> anyhow::Result<TestProposal> {
    let network = *st.network();
    let to = external_recipient(st);
    let proposal = crate::propose_transfer_inner(
        st.wallet_mut(),
        &network,
        account,
        to,
        PAYMENT,
        None,
        &TransactionSizeBound::CONSENSUS,
    )?;
    Ok(proposal.try_into_standard_proposal(&network, st.wallet().db())?)
}

/// The post-quantum coins `proposal` spends.
fn pq_inputs(proposal: &TestProposal) -> usize {
    proposal
        .steps()
        .iter()
        .flat_map(|step| step.transparent_inputs())
        .filter(|input| matches!(input.recipient(), TransparentReceiver::PqP2sh(_)))
        .count()
}

#[test]
fn a_software_account_spends_its_post_quantum_coin_with_the_seed() {
    let mut st = wallet_with_own_pq_coin();
    let account = seed_account(&st);
    assert!(pq_spendable(&st, account) > PAYMENT, "precondition");

    let proposal = propose_payment(&mut st, account).expect("the post-quantum coin funds it");
    assert_eq!(
        pq_inputs(&proposal),
        1,
        "the proposal spends the post-quantum coin"
    );

    let network = *st.network();
    let keys = spending_keys(
        st.wallet().db(),
        &network,
        account,
        test_seed(&st),
        &proposal,
    )
    .expect("the seed derives the account's keys");
    let txids = build(&mut st, &keys, &proposal)
        .unwrap_or_else(|f| panic!("the seed signs the post-quantum input: {}", f.1));

    let tx = st
        .wallet()
        .get_transaction(*txids.first())
        .unwrap()
        .expect("the wallet stored the transaction it built");
    assert_eq!(tx.transparent_bundle().unwrap().pq_inputs().len(), 1);
}

#[test]
fn another_seed_is_refused_with_the_typed_error() {
    let mut st = wallet_with_own_pq_coin();
    let account = seed_account(&st);
    let proposal = propose_payment(&mut st, account).unwrap();
    let network = *st.network();

    let error = spending_keys(
        st.wallet().db(),
        &network,
        account,
        SecretVec::new(vec![7u8; 32]),
        &proposal,
    )
    .err()
    .expect("another seed derives no key of the account");

    assert!(matches!(error, PqSpendError::SeedMismatch), "{error:?}");
    assert_eq!(error.reason(), Some("seed_mismatch"));
}

#[test]
fn a_seed_too_short_for_zip_32_is_refused_as_another_seed() {
    let mut st = wallet_with_own_pq_coin();
    let account = seed_account(&st);
    let proposal = propose_payment(&mut st, account).unwrap();
    let network = *st.network();

    let error = spending_keys(
        st.wallet().db(),
        &network,
        account,
        SecretVec::new(vec![7u8; 16]),
        &proposal,
    )
    .err()
    .expect("a short seed derives nothing");

    assert!(matches!(error, PqSpendError::SeedMismatch), "{error:?}");
}

#[test]
fn building_a_post_quantum_spend_without_the_signer_fails_with_the_typed_error() {
    let mut st = wallet_with_own_pq_coin();
    let account = seed_account(&st);
    let proposal = propose_payment(&mut st, account).unwrap();
    let usk = st.test_account().unwrap().usk().clone();

    let (failure, description) = *build(
        &mut st,
        &SpendingKeys::from_unified_spending_key(usk),
        &proposal,
    )
    .expect_err("a spending key alone cannot sign a post-quantum input");

    let failure = failure.unwrap_or_else(|| panic!("not a post-quantum failure: {description}"));
    assert!(
        matches!(failure, PqSpendError::PqKeyUnavailable),
        "{failure:?}"
    );
    assert_eq!(failure.reason(), Some("pq_key_unavailable"));
}

#[test]
fn an_unknown_account_is_an_error() {
    let mut st = wallet_with_own_pq_coin();
    let account = seed_account(&st);
    let proposal = propose_payment(&mut st, account).unwrap();
    let network = *st.network();
    let unknown = AccountUuid::from_uuid(uuid::Uuid::from_bytes([9; 16]));

    let error = spending_keys(
        st.wallet().db(),
        &network,
        unknown,
        test_seed(&st),
        &proposal,
    )
    .err()
    .unwrap();

    assert!(matches!(error, PqSpendError::UnknownAccount), "{error:?}");
    assert_eq!(error.reason(), None);
}

#[test]
fn a_view_only_account_has_no_seed_derivation() {
    let mut st = wallet_with_own_pq_coin();
    let account = seed_account(&st);
    let proposal = propose_payment(&mut st, account).unwrap();
    let network = *st.network();
    let ufvk = UnifiedSpendingKey::from_seed(&network, &[7u8; 32], zip32::AccountId::ZERO)
        .unwrap()
        .to_unified_full_viewing_key();
    let birthday: AccountBirthday = st.test_account().unwrap().birthday().clone();
    let view_only = st
        .wallet_mut()
        .import_account_ufvk(
            "view-only",
            &ufvk,
            &birthday,
            AccountPurpose::ViewOnly,
            None,
        )
        .unwrap()
        .id();

    let error = spending_keys(
        st.wallet().db(),
        &network,
        view_only,
        test_seed(&st),
        &proposal,
    )
    .err()
    .unwrap();

    assert!(matches!(error, PqSpendError::NoSeedDerivation), "{error:?}");
    assert_eq!(error.reason(), Some("no_seed_derivation"));
}

#[test]
fn only_an_account_derived_from_the_seed_may_select_post_quantum_coins() {
    let st = wallet_with(nu8_network(), &[]);
    let derived = st.wallet().get_account(seed_account(&st)).unwrap().unwrap();
    assert!(
        spend_policy(derived.source()).transparent().is_some(),
        "a software account spends its post-quantum coins after its shielded funds"
    );

    let imported = AccountSource::Imported {
        purpose: AccountPurpose::Spending { derivation: None },
        key_source: Some("keystone".to_string()),
    };
    let policy = spend_policy(&imported);
    assert!(policy.transparent().is_none());
    assert_eq!(
        policy.shielded(),
        SpendPolicy::default().shielded(),
        "an imported account keeps the shielded-only default"
    );
}

/// Imports the test seed's account 1 as a hardware wallet records it (a UFVK with the seed's
/// fingerprint and the account index, tagged with its key source), rescans from its birthday,
/// stores its post-quantum receivers, registers the key of index zero and returns it with its
/// post-quantum address.
fn import_hardware_account(st: &mut TestWallet) -> (AccountUuid, ZcashAddress) {
    let network = *st.network();
    let seed = test_seed(st);
    let account_index = zip32::AccountId::try_from(1).unwrap();
    let ufvk = UnifiedSpendingKey::from_seed(&network, seed.expose_secret(), account_index)
        .unwrap()
        .to_unified_full_viewing_key();
    let fingerprint = SeedFingerprint::from_seed(seed.expose_secret()).unwrap();
    let birthday: AccountBirthday = st.test_account().unwrap().birthday().clone();
    let account = st
        .wallet_mut()
        .import_account_ufvk(
            "keystone",
            &ufvk,
            &birthday,
            AccountPurpose::Spending {
                derivation: Some(Zip32Derivation::new(fingerprint, account_index)),
            },
            Some("keystone"),
        )
        .unwrap()
        .id();
    scan_from(st, birthday.height());

    let signer = SeedPqSigner::new(seed).unwrap();
    let origin = |index| {
        PqKeyOrigin::zip333(
            network.network_type(),
            account_index,
            Scope::External,
            index,
            Scheme::BONSAI,
            KeyMode::default(),
        )
    };
    let request = st
        .wallet()
        .pq_p2sh_receiver_request(account)
        .unwrap()
        .expect("a fresh account lacks its receivers");
    let start = *request.indices().start();
    let receivers = (start.to_u32()..=request.indices().end().to_u32())
        .map(|i| {
            pq_receiver(
                &signer
                    .public_key(&origin(PqKeyIndex::from_u32(i).unwrap()))
                    .unwrap(),
            )
        })
        .collect::<Vec<_>>();
    st.wallet_mut()
        .store_pq_p2sh_receivers(account, start, &receivers)
        .unwrap();
    let key = signer.public_key(&origin(PqKeyIndex::ZERO)).unwrap();
    st.wallet_mut()
        .register_pq_spending_key(account, PqKeyIndex::ZERO, key, KeyMode::default())
        .unwrap();

    let (address, _) = st
        .wallet_mut()
        .get_next_available_address(account, UnifiedAddressRequest::PQ_P2SH_ONLY)
        .unwrap()
        .expect("the account has a stored receiver to issue");
    let address: UnifiedAddress = address;
    (account, Address::from(address).to_zcash_address(&network))
}

#[test]
fn a_hardware_account_never_selects_its_post_quantum_coin() {
    let mut st = wallet_with(nu8_network(), &[Received::Orchard(NOTE_VALUE)]);
    let (hardware, recipient) = import_hardware_account(&mut st);
    pay_everything_to(&mut st, recipient);
    assert!(
        pq_spendable(&st, hardware) > PAYMENT,
        "precondition: the hardware account holds a spendable post-quantum coin with its key \
         registered"
    );

    let error = propose_payment(&mut st, hardware)
        .expect_err("the hardware account's proposal does not select the post-quantum coin");

    assert!(
        format!("{error:#}").contains("Insufficient balance"),
        "unexpected error: {error:#}"
    );

    let software_policy = spend_policy(
        st.wallet()
            .get_account(seed_account(&st))
            .unwrap()
            .unwrap()
            .source(),
    );
    let (change_strategy, input_selector) =
        crate::zip317_helper(None, crate::change_split_policy(None));
    let request = zcash_client_backend::zip321::TransactionRequest::new(vec![
        zcash_client_backend::zip321::Payment::without_memo(external_recipient(&st), PAYMENT),
    ])
    .unwrap();
    let network = *st.network();
    let proposal =
        zcash_client_backend::data_api::wallet::propose_transfer::<_, _, _, _, Infallible>(
            st.wallet_mut(),
            &network,
            hardware,
            &input_selector,
            &change_strategy,
            request,
            ConfirmationsPolicy::default(),
            &software_policy,
            None,
            None,
        )
        .expect("under a software account's policy the same coin funds the payment");
    assert_eq!(
        pq_inputs(&proposal),
        1,
        "so only the policy keeps the hardware account's proposal off the coin"
    );
}

#[test]
fn a_change_receiver_failure_is_not_a_missing_key() {
    let error = DataApiError::<
        Infallible,
        Infallible,
        Infallible,
        Infallible,
        Infallible,
        Infallible,
    >::PqChangeReceiverUnavailable;

    assert!(PqSpendError::of_create_error(&error).is_none());
}

#[test]
fn a_key_missing_from_an_earlier_provisioning_is_registered_for_later_proposals() {
    let mut st = wallet_with_unregistered_pq_coin();
    let account = seed_account(&st);
    assert!(
        propose_payment(&mut st, account).is_err(),
        "precondition: without its key the post-quantum coin is not selected"
    );

    let seed = test_seed(&st);
    assert!(register_missing(&mut st, account, &seed).unwrap());

    let proposal = propose_payment(&mut st, account).expect("the post-quantum coin now funds it");
    assert_eq!(pq_inputs(&proposal), 1);
    assert!(
        !register_missing(&mut st, account, &seed).unwrap(),
        "a registered key is not registered again"
    );
}

#[test]
fn nothing_is_registered_for_another_seed_or_an_account_without_receivers() {
    let mut st = wallet_with_unregistered_pq_coin();
    let account = seed_account(&st);

    assert!(!register_missing(&mut st, account, &SecretVec::new(vec![7u8; 32])).unwrap());
    assert!(
        propose_payment(&mut st, account).is_err(),
        "another seed registers no key"
    );

    let mut fresh = wallet_with(nu8_network(), &[]);
    let fresh_account = seed_account(&fresh);
    let fresh_seed = test_seed(&fresh);
    assert!(!register_missing(&mut fresh, fresh_account, &fresh_seed).unwrap());
}

#[test]
fn a_provisioned_account_has_nothing_to_register() {
    let mut st = wallet_with_own_pq_coin();
    let account = seed_account(&st);
    let seed = test_seed(&st);

    assert!(!register_missing(&mut st, account, &seed).unwrap());
}
