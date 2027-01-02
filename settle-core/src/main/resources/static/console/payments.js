import { $, api, el, failed, fill, guest, loaded, money, newKey, notice, pill, showDetail } from './common.js';
import { REASONS, historySteps, paymentRow, renderEntries } from './payment.js';

const REFRESH_MS = 4000;
const PAGE = 25;
const CHOICES = 50; // accounts offered at once; others are found by name
const FINAL = ['COMPLETED', 'SETTLED', 'REVERSED', 'REJECTED'];
const PAYMENT_ID = /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;

const isGuest = await guest;

let payments = [];     // what the list shows, over all pages read so far
let next = null;       // where the following page begins
let pages = 1;
let loadedAt;
let selected = null;   // a payment's id
let history = null;
let made = null;       // the id of the payment made here last
let busy = false;

// ---- The list

const inputs = { state: $('state-filter'), bank: $('bank-filter'), text: $('text-filter'), from: $('from-filter'), to: $('to-filter'), order: $('order-filter') };
let account = null;    // { id, name } when only one account's payments are shown

/** The chosen days are days where the reader is. The last one counts in full. */
function midnight(day, add = 0) {
  const [year, month, date] = day.split('-').map(Number);
  return new Date(year, month - 1, date + add).toISOString();
}

function query() {
  const params = new URLSearchParams({ limit: PAGE });
  inputs.state.value.split(',').filter(Boolean).forEach(state => params.append('state', state));
  if (inputs.bank.value.trim()) params.set('bank', inputs.bank.value.trim().toUpperCase());
  if (inputs.text.value.trim()) params.set('reference', inputs.text.value.trim());
  if (inputs.from.value) params.set('from', midnight(inputs.from.value));
  if (inputs.to.value) params.set('to', midnight(inputs.to.value, 1));
  if (inputs.order.value === 'oldest') params.set('order', 'oldest');
  if (account) params.set('accountId', account.id);
  return params;
}

const filtered = () => !!account || Object.entries(inputs).some(([name, input]) => name !== 'order' && input.value.trim());

/** What is chosen stays in the address, so that it survives a reload and can be passed on. */
function remember() {
  const params = new URLSearchParams();
  Object.entries(inputs).forEach(([name, input]) => { if (input.value && !(name === 'order' && input.value === 'newest')) params.set(name, input.value); });
  if (account) params.set('account', account.id);
  const text = params.toString();
  window.history.replaceState(window.history.state, '', location.pathname + (text ? '?' + text : '') + (selected ? '#payment-' + selected : ''));
}

function renderList() {
  fill($('list'), payments.map(payment => paymentRow(payment, payment.id === selected, () => choose(payment.id))));
  $('list').parentElement.hidden = payments.length === 0;
  $('found').textContent = payments.length === 0 ? (filtered() ? 'No payment is like that.' : 'No payment has been made yet.')
    : `${payments.length}${next ? ' shown, and there are more' : payments.length === 1 ? ' payment' : ' payments'}`;
  $('more').hidden = !next;
}

/** Rows that are on the page already are read again only while the first page is all there is. */
async function readList() {
  const wanted = query().toString();
  const page = await api('/payments?' + wanted);
  if (wanted !== query().toString() || pages > 1) return; // something else is asked for by now
  payments = page.items;
  next = page.next;
}

async function more() {
  $('more').disabled = true;
  const params = query();
  const wanted = params.toString();
  params.set('cursor', next);
  try {
    const page = await api('/payments?' + params);
    if (wanted !== query().toString()) return;
    pages++;
    payments = [...payments, ...page.items];
    next = page.next;
    listError();
    renderList();
  } catch (e) {
    listError(e.message + '.');
  } finally {
    $('more').disabled = false;
  }
}

function listError(text) {
  $('list-error').textContent = text ?? '';
  $('list-error').hidden = !text;
}

let typing;
async function filter() {
  clearTimeout(typing);
  const id = inputs.text.value.trim().toLowerCase();
  if (PAYMENT_ID.test(id)) { // an id names one payment, whatever else is chosen
    try {
      await api(`/payments/${id}`);
      inputs.text.value = '';
      listError();
      choose(id);
    } catch (e) {
      listError(e.message + '.');
    }
    return;
  }
  if (inputs.from.value && inputs.to.value && inputs.from.value > inputs.to.value) {
    listError('The first day is after the last one.');
    return;
  }
  listError();
  pages = 1;
  remember();
  await refresh();
}

$('filters').addEventListener('submit', event => { event.preventDefault(); filter(); });
$('filters').addEventListener('input', event => {
  clearTimeout(typing);
  typing = setTimeout(filter, ['search', 'text'].includes(event.target.type) ? 350 : 0);
});
$('more').addEventListener('click', more);
$('account-clear').addEventListener('click', () => { account = null; showAccount(); filter(); });

function showAccount() {
  $('account-filter').hidden = !account;
  if (account) $('account-filter').firstElementChild.textContent = `Only payments of ${account.name}.`;
}

// ---- The chosen payment

function choose(id) {
  if (id !== selected) history = null;
  selected = id;
  remember();
  showDetail();
  return refresh();
}

const ABOUT = {
  UNKNOWN: ['Nobody knows yet whether it was paid', 'The bank did not answer, which does not mean that it did not pay. Settle keeps the money in transit, asks again by itself, and refunds it only once it is sure.'],
  ACCEPTED: ['On its way', 'The money has left the payer and is held in transit until the bank says what became of it.'],
  ROUTED: ['On its way', 'The bank has the payment. The money is held in transit until it says what became of it.'],
};

function renderDetail() {
  $('nothing-selected').hidden = !!history;
  $('nothing-selected').textContent = selected ? 'Loading this payment.' : 'Choose a payment to see what happened to it.';
  $('selected').hidden = !history;
  if (!history) return;
  const { payment } = history;
  pill($('state'), payment.state);
  $('amount').textContent = money(payment.amount, payment.currency);
  $('parties').textContent = `${payment.payer} to ${payment.payee}${payment.reference ? `, for ${payment.reference}` : ''}`;
  const about = ABOUT[payment.state] ?? (payment.state === 'REJECTED' ? ['Not paid', `${REASONS[payment.rejectionReason] ?? payment.rejectionReason}. No money moved.`] : null);
  $('info').hidden = !about;
  if (about) [$('info-title').textContent, $('info-text').textContent] = about;
  $('to-desk').hidden = payment.state !== 'UNKNOWN';
  $('to-desk').href = 'desk.html#payment-' + payment.id;
  $('steps').replaceChildren(...historySteps(history));
  renderEntries(history);
  $('payment-id').textContent = payment.id;
}

/** What became of the payment that was made here, from its record and not from what should happen. */
function renderOutcome() {
  if (!made || !$('make').hidden || history?.payment.id !== made) return;
  const { payment } = history;
  const amount = money(payment.amount, payment.currency);
  const [title, text] = {
    COMPLETED: ['Paid', `${amount} moved to ${payment.payee}.`],
    REJECTED: ['Not paid', `${REASONS[payment.rejectionReason] ?? payment.rejectionReason}. No money moved.`],
    CLEARED: ['Paid', `${payment.payeeBank} says that it has paid ${amount}.`],
    SETTLED: ['Paid', `${payment.payeeBank} has paid ${amount}, and Settle has paid the bank.`],
    REVERSED: ['Not paid', `${REASONS[payment.rejectionReason] ?? 'The bank turned it away'}. ${payment.payer} has the ${amount} again.`],
    UNKNOWN: ['Not known yet', 'The bank did not answer. Settle asks it again and does not guess. Do not pay a second time.'],
  }[payment.state] ?? ['On its way', `${amount} has left the account. ${payment.payeeBank} has not confirmed it yet.`];
  outcome(title, text, payment.state === 'REJECTED' || payment.state === 'REVERSED');
}

function outcome(title, text, wrong) {
  $('outcome').hidden = false;
  $('outcome').classList.toggle('wrong', !!wrong);
  if ($('outcome-title').textContent !== title) $('outcome-title').textContent = title;
  if ($('outcome-text').textContent !== text) $('outcome-text').textContent = text;
}

/** A guest's own payments have names in the list and not in their record. */
function named(record) {
  const listed = record && payments.find(payment => payment.id === record.payment.id);
  return listed ? { ...record, payment: { ...record.payment, payer: listed.payer, payee: listed.payee, reference: listed.reference } } : record;
}

async function refresh() {
  try {
    const wanted = selected;
    const [, chosen] = await Promise.all([pages === 1 && readList(),
      wanted && !(history && FINAL.includes(history.payment.state)) ? api(`/ops/payments/${wanted}/history`).catch(e => ({ failed: e.message })) : history]);
    if (wanted !== selected) return; // another payment was chosen meanwhile
    if (!chosen?.failed) history = named(chosen);
    loadedAt = new Date();
    notice(chosen?.failed && chosen.failed + '.');
    renderList();
    renderDetail();
    renderOutcome();
    loaded();
  } catch (e) {
    failed(e, 'Payments cannot be shown', loadedAt, refresh);
  }
}

// ---- A new payment

let toBank = false;
let request = null;    // what the person is asked to confirm, with the key it is sent under
const accounts = new Map();

function showForm(open) {
  $('make').hidden = !open;
  $('new').setAttribute('aria-expanded', open);
  $('new').textContent = open ? 'Close the form' : 'Make a payment';
}

/** Fills a list of accounts with those whose name or code begins with what was typed. */
async function offer(select, search, keep) {
  const found = await api(`/accounts?limit=${CHOICES}${search ? '&search=' + encodeURIComponent(search) : ''}`);
  found.items.forEach(item => accounts.set(item.id, item));
  const wanted = keep ?? Number(select.value);
  if (keep && !found.items.some(item => item.id === keep)) {
    const one = await api(`/accounts/${keep}`);
    accounts.set(one.id, one);
    found.items.unshift(one);
  }
  select.replaceChildren(...found.items.map(item => {
    const option = el('option', '', `${item.name}, has ${money(item.balance, item.currency)}`);
    option.value = item.id;
    option.selected = item.id === wanted;
    return option;
  }));
  return found;
}

async function loadAccounts(from, to) {
  const found = await offer($('payer'), $('payer-find').value.trim(), from);
  await offer($('payee'), $('payee-find').value.trim(), to);
  if ($('payer').value === $('payee').value && $('payee').options.length > 1) $('payee').selectedIndex = $('payer').selectedIndex === 0 ? 1 : 0;
  const none = found.items.length === 0 && !$('payer-find').value.trim();
  $('no-accounts').hidden = !none;
  $('inputs').hidden = none;
  $('payer-search').hidden = $('payee-search').hidden = !found.next && !$('payer-find').value && !$('payee-find').value;
}

for (const [find, select] of [['payer-find', 'payer'], ['payee-find', 'payee']]) {
  let waiting;
  $(find).addEventListener('input', event => {
    event.stopPropagation();
    clearTimeout(waiting);
    waiting = setTimeout(() => offer($(select), $(find).value.trim()).then(found =>
      makeError(found.items.length ? null : 'No account begins like that.'), e => makeError(e.message + '.')), 300);
  });
}

function makeError(text, field) {
  $('make-error').textContent = text ?? '';
  $('make-error').hidden = !text;
  document.querySelectorAll('#inputs [aria-invalid]').forEach(input => input.removeAttribute('aria-invalid'));
  if (!field) return;
  field.setAttribute('aria-invalid', 'true');
  field.focus();
}

function showWhere(bank) {
  toBank = bank;
  $('where').querySelectorAll('button').forEach(button => button.setAttribute('aria-pressed', (button.value === 'bank') === bank));
  $('to-own').hidden = bank;
  $('to-bank').hidden = !bank;
}

/** Zero or more decimals, as the currency has them. Settle checks it again. */
function decimals(currency) {
  return new Intl.NumberFormat('en', { style: 'currency', currency }).resolvedOptions().maximumFractionDigits;
}

/** Reads the form. Returns null after saying what is missing. */
function read() {
  const payer = accounts.get(Number($('payer').value));
  if (!payer) return makeError('Choose the account that pays.', $('payer')), null;
  const amount = $('pay-amount').value.trim().replace(/^R\s*/i, '').replace(/[\s\u00a0]/g, '').replace(',', '.');
  const most = decimals(payer.currency);
  if (!/^\d+(\.\d+)?$/.test(amount)) return makeError('Give the amount in digits, such as 125.50.', $('pay-amount')), null;
  if ((amount.split('.')[1] ?? '').length > most) {
    return makeError(most ? `${payer.currency} has ${most} decimals at most.` : `${payer.currency} has no decimals.`, $('pay-amount')), null;
  }
  if (/^[0.]+$/.test(amount)) return makeError('The amount has to be more than zero.', $('pay-amount')), null;
  const [whole, cents = ''] = amount.split('.');
  const exact = whole + (most ? '.' + cents.padEnd(most, '0') : '');
  const reference = $('pay-reference').value.trim() || null;
  const body = { payerAccountId: payer.id, amount: exact, currency: payer.currency, reference };
  if (!toBank) {
    const payee = accounts.get(Number($('payee').value));
    if (!payee) return makeError('Choose the account that is paid.', $('payee')), null;
    if (payee.id === payer.id) return makeError('The two accounts have to be different.', $('payee')), null;
    if (payee.currency !== payer.currency) return makeError(`${payee.name} has an account in ${payee.currency}, and ${payer.name} pays in ${payer.currency}.`, $('payee')), null;
    return { payer, to: payee.name, body: { ...body, payeeAccountId: payee.id } };
  }
  const bankCode = $('to-code').value.trim().toUpperCase();
  const accountNumber = $('to-account').value.trim();
  const name = $('to-name').value.trim() || null;
  if (!bankCode) return makeError('Give the code of the bank, such as SIMA.', $('to-code')), null;
  if (!accountNumber) return makeError('Give the account number at the bank.', $('to-account')), null;
  return { payer, to: `${name ? name + ', ' : ''}account ${accountNumber} at ${bankCode}`, body: { ...body, beneficiary: { bankCode, accountNumber, name } } };
}

function fact(name, value) {
  const li = el('li');
  li.append(el('strong', '', name + ' '), el('span', 'muted', value));
  return li;
}

function review() {
  const wanted = read();
  if (!wanted) return;
  makeError();
  // One key for what is confirmed here. Pressing twice, or again after a lost answer, pays once.
  request = { ...wanted, key: newKey() };
  const amount = money(wanted.body.amount, wanted.body.currency);
  $('confirm-title').textContent = `Pay ${amount}?`;
  $('confirm-facts').replaceChildren(fact('From', `${wanted.payer.name}, who has ${money(wanted.payer.balance, wanted.payer.currency)}`), fact('To', wanted.to),
    ...(wanted.body.reference ? [fact('Reference', wanted.body.reference)] : []));
  $('confirm-note').textContent = toBank ? 'The money leaves the account at once. The bank may take a while to confirm it, and a payment cannot be taken back.'
    : 'The money moves at once, and a payment cannot be taken back.';
  $('pay').textContent = `Pay ${amount}`;
  $('confirm-error').hidden = true;
  $('fields').hidden = true;
  $('confirm').hidden = false;
  $('confirm-title').focus();
}

function backToFields() {
  request = null;
  $('confirm').hidden = true;
  $('fields').hidden = false;
}

async function pay() {
  if (busy || !request) return;
  busy = true;
  $('pay').disabled = $('change').disabled = true;
  try {
    const payment = await api('/payments', 'POST', request.body, { 'Idempotency-Key': request.key });
    made = payment.id;
    backToFields();
    $('pay-amount').value = $('pay-reference').value = '';
    showForm(false);
    outcome('On its way', 'Settle has the payment.');
    pages = 1;
    // The list stays in view: what became of the payment is said above it.
    selected = payment.id;
    history = null;
    remember();
    await refresh();
    $('outcome').scrollIntoView({ block: 'nearest' });
    loadAccounts().catch(() => {});
  } catch (e) {
    $('confirm-error').textContent = e.noAnswer || e.status >= 500
      ? 'Settle did not answer, so it is not known whether the payment was made. Press the button again: the same payment is never made twice.'
      : `Not paid: ${e.message}.`;
    $('confirm-error').hidden = false;
  } finally {
    busy = false;
    $('pay').disabled = $('change').disabled = false;
  }
}

/** Two accounts to try a payment with. The money in them is made up. */
async function openDemo() {
  $('demo').disabled = true;
  try {
    const open = name => api('/sim/accounts', 'POST', { name, currency: 'ZAR' });
    const payer = await open('Thandi');
    const payee = await open('Sipho');
    await api(`/sim/accounts/${payer.id}/deposits`, 'POST', { amount: '1000.00' }, { 'Idempotency-Key': newKey() });
    await loadAccounts(payer.id, payee.id);
    $('pay-amount').focus();
  } catch (e) {
    makeError(e.message + '.');
    notice(`The accounts could not be opened: ${e.message}.`);
  } finally {
    $('demo').disabled = false;
  }
}

async function openForm(from) {
  showForm(true);
  $('outcome').hidden = true; // it is about the payment before
  try {
    await loadAccounts(from);
  } catch (e) {
    makeError(e.message + '.');
  }
}

$('new').addEventListener('click', () => $('make').hidden ? openForm() : showForm(false));
$('where').addEventListener('click', event => { if (event.target.value) showWhere(event.target.value === 'bank'); });
$('make').addEventListener('submit', event => { event.preventDefault(); $('confirm').hidden ? review() : pay(); });
$('change').addEventListener('click', () => { backToFields(); $('pay-amount').focus(); });
$('demo').addEventListener('click', openDemo);

// ---- Starting

const address = new URLSearchParams(location.search);
Object.entries(inputs).forEach(([name, input]) => { if (address.has(name)) input.value = address.get(name); });

// Only a simulation names its banks and gives money away.
api('/sim/banks').then(banks => {
  $('banks').replaceChildren(...banks.map(({ code, name }) => { const option = el('option', '', name); option.value = code; return option; }));
  $('bank-hint').hidden = banks.length === 0;
  if (banks.length && !$('to-code').value) $('to-code').value = (banks.find(({ code }) => code === 'SIMA') ?? banks[0]).code;
}).catch(() => {});

const only = Number(address.get('account'));
if (only) {
  account = { id: only, name: 'account ' + only };
  await api(`/accounts/${only}`).then(one => { account.name = one.name; }, () => {});
  showAccount();
}
const paymentInAddress = () => location.hash.match(/^#payment-([0-9a-f-]{36})$/)?.[1];
addEventListener('hashchange', () => { const id = paymentInAddress(); if (id && id !== selected) choose(id); });

async function loop() {
  if (!document.hidden && !busy) await refresh();
  setTimeout(loop, REFRESH_MS);
}
selected = paymentInAddress() ?? null;
if (selected) showDetail();
if (Number(address.get('from-account'))) openForm(Number(address.get('from-account')));
if (isGuest) $('text-filter').placeholder = 'In your own payments';
if (location.hash === '#new') openForm(); // from the overview
loop();
