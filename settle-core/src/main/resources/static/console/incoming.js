import { $, api, clock, el, entryRows, failed, fill, guest, loaded, money, newKey, notice, pill, showDetail, when } from './common.js';
import { REASONS as PAYMENT_REASONS, step as line } from './payment.js';

const REFRESH_MS = 3000;
const AMOUNT = '250.00';
const AMOUNT_CENTS = 25000;
const POLL_MS = 300;
const GIVE_UP_MS = 60_000;

/** What a bank can be made to do. `credits` is how often the customer may be credited. */
const TRIES = [
  { name: 'Send it once', text: 'Nothing goes wrong', sends: [{}], credits: 1,
    why: 'The bank asked once, Settle credited the customer and said so.' },
  { name: 'Lose the answers', text: 'The bank sends it again', sends: [{ answersLost: 3 }], credits: 1,
    why: 'Three answers never arrived, so the bank sent the same message again. Settle recognised it and repeated its first answer.' },
  { name: 'Send five copies', text: 'All at the same time', sends: [{ copies: 5 }], credits: 1,
    why: 'Five copies arrived together. One was credited, and all five got the same answer.' },
  { name: 'Use a new message', text: 'For a payment already made', sends: [{ sameReference: true }, { sameReference: true }], credits: 1,
    why: 'The second message had a new id and the reference of the first payment, so Settle turned it away as a duplicate.' },
  { name: 'Name no such account', text: 'Nobody can be credited', sends: [{ account: 'CUST-NOBODY' }], credits: 0,
    why: 'There is no such account. Settle said so, and the bank left the money with its customer.' },
  { name: 'Arrive too late', text: 'After it expired', sends: [{ lifetimeMillis: 0 }], credits: 0,
    why: 'It arrived after its expiry. The bank may already have given up on it, so Settle credits nobody.' },
];

const REASONS = { AC01: 'no such account', AM02: 'the amount is too large', AM03: 'the account has another currency',
  AM05: 'already paid under this reference', TM01: 'it arrived after it expired' };

const looksOnly = await guest;
let payments = [];
let loadedAt;
let selected;
let detail;
let running = null;
let last = null;
let returning = false;
let returnKey = null;

const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
const payer = p => p.debtorName ? p.debtorName + (p.debtorName.endsWith(p.bankCode) ? '' : ` at ${p.bankCode}`) : `a customer of ${p.bankCode}`;
const payee = p => p.creditor ?? (p.creditorAccount ? `account ${p.creditorAccount}` : 'an account that does not exist');

function row(p) {
  const button = el('button', 'item');
  button.type = 'button';
  button.dataset.key = p.id;
  button.setAttribute('aria-pressed', p.id === selected);
  const state = el('span', 'state');
  state.append(pill(el('span'), p.state));
  const text = { CREDITED: `${p.bankCode} pays for it after the cut-off`, SETTLED: `${p.bankCode} has paid for it`,
    REJECTED: `Turned away: ${REASONS[p.reasonCode] ?? p.reasonCode}` }[p.state];
  button.append(state, el('span', 'who', `${payer(p)} pays ${payee(p)}`), el('span', 'amount', money(p.amount, p.currency)),
    el('span'), el('span', 'muted', text), el('span', 'when small muted', when(p.decidedAt)));
  button.onclick = () => { select(p.id); showDetail(); };
  return button;
}

function renderList() {
  const n = payments.length;
  $('heading').textContent = n === 0 ? 'No incoming payment yet' : 'Incoming payments';
  fill($('payments'), n ? payments.map(row)
    : [el('p', 'empty', looksOnly ? 'No bank has sent a payment yet.' : 'No bank has sent a payment yet. Let one send a payment above.')]);
}

function step(event) {
  const [title, tone] = {
    CREDITED: ['Credited to the customer', ''], REJECTED: ['Turned away', 'warn'], SETTLED: ['Settled with the bank', ''],
    REUSED_ID: ['The same id came with other content', 'bad'] }[event.what] ?? [event.what, ''];
  const li = el('li');
  const text = el('div');
  text.append(el('strong', '', title));
  if (event.detail) text.append(el('span', 'muted', event.detail));
  li.append(el('span', 'dot ' + tone), text, el('span', 'small muted', clock(event.at)));
  return li;
}

function fact(name, value) {
  const li = el('li');
  li.append(el('strong', '', name + ' '), el('span', 'muted', value));
  return li;
}

function renderDetail() {
  $('nothing-selected').hidden = !!detail;
  $('selected').hidden = !detail;
  if (!detail) return;
  const { payment: p, events, entries } = detail;
  pill($('state'), p.state);
  $('amount').textContent = money(p.amount, p.currency);
  $('parties').textContent = `from ${payer(p)} to ${payee(p)}`;
  $('steps').replaceChildren(...events.map(step));
  renderReturns();
  const facts = [['Reference', p.endToEndId], ['Message', p.messageId], ['For', p.reference],
    ['Expires', p.expiresAt && clock(p.expiresAt)]].filter(([, value]) => value);
  $('facts-section').hidden = looksOnly || facts.length === 0;
  $('facts').replaceChildren(...facts.map(([name, value]) => fact(name, value)));
  $('entries-section').hidden = entries.length === 0;
  $('entries').replaceChildren(...(entries.length ? entryRows(entries) : []));
  $('to-cycle').hidden = p.settlementCycleId == null;
  if (p.settlementCycleId != null) $('to-cycle').href = 'settlement.html#cycle-' + p.settlementCycleId;
}

const RETURNS = {
  PENDING: ['next', 'On its way back', 'The money has left the customer. The bank has not confirmed it yet.'],
  RETURNED: ['', 'Returned', 'The bank has given it back to the payer.'],
  FAILED: ['warn', 'Not returned', 'The customer has the money.'],
};

/** What became of sending it back, and the form for it while that is possible. */
function renderReturns() {
  const { payment: p, returns, returnable } = detail;
  $('returns-section').hidden = returns.length === 0;
  $('returns').replaceChildren(...returns.map(made => {
    const [tone, title, text] = RETURNS[made.state];
    const why = made.failure ? ` ${PAYMENT_REASONS[made.failure] ?? made.failure}.` : '';
    const item = line(tone, title, `${text}${why}${made.requestedBy ? ` Asked for by ${made.requestedBy}: ${made.reason}` : ''}`, when(made.requestedAt));
    const link = el('a', 'small', 'See the payment');
    link.href = 'payments.html#payment-' + made.paymentId;
    item.children[1].append(link);
    return item;
  }));
  $('action').hidden = looksOnly || !returnable;
  $('action-text').textContent = `Settle pays ${money(p.amount, p.currency)} from ${payee(p)} to the account it came from. The customer needs to have that much. This cannot be undone.`;
  updateSubmit();
}

function updateSubmit() {
  $('submit').disabled = returning || !$('operator').value.trim() || !$('reason').value.trim();
}

async function sendBack(event) {
  event.preventDefault();
  if ($('submit').disabled) return;
  const id = selected;
  const by = { operator: $('operator').value.trim(), reason: $('reason').value.trim() };
  // The same key for the same request, so that pressing again after a lost answer returns nothing twice.
  const request = JSON.stringify([id, by]);
  if (returnKey?.request !== request) returnKey = { request, key: newKey() };
  returning = true;
  updateSubmit();
  try {
    await api(`/ops/incoming-payments/${id}/return`, 'POST', by, { 'Idempotency-Key': returnKey.key });
    returnKey = null;
    $('reason').value = '';
    $('error').hidden = true;
    await refresh();
  } catch (e) {
    $('error').textContent = e.noAnswer ? 'Settle did not answer, so it is not known whether this was done. Press again: it is done once at most.' : `Not done: ${e.message}.`;
    $('error').hidden = false;
  } finally {
    returning = false;
    updateSubmit();
  }
}

$('action').addEventListener('input', updateSubmit);
$('action').addEventListener('submit', sendBack);

function select(id) {
  if (id !== selected) { $('reason').value = ''; $('error').hidden = true; }
  selected = id;
  detail = null;
  window.history.replaceState(window.history.state, '', '#payment-' + id);
  return refresh();
}

async function refresh() {
  try {
    const wanted = selected;
    const [latest, chosen] = await Promise.all([api('/ops/incoming-payments'),
      wanted && api(`/ops/incoming-payments/${wanted}`).catch(e => ({ failed: e.message }))]);
    if (wanted !== selected) return; // another payment was chosen meanwhile
    payments = latest;
    if (!chosen?.failed) detail = chosen;
    loadedAt = new Date();
    notice(chosen?.failed && chosen.failed + '.');
    renderList();
    renderDetail();
    loaded();
  } catch (e) {
    failed(e, 'Incoming payments cannot be shown', loadedAt, refresh);
  }
}

function renderTries() {
  $('tries').replaceChildren(...TRIES.map(attempt => {
    const button = el('button', 'fault');
    button.type = 'button';
    button.disabled = !!running;
    button.setAttribute('aria-pressed', attempt === last);
    button.append(el('strong', '', attempt.name), el('span', '', attempt.text));
    button.onclick = () => run(attempt);
    return button;
  }));
}

function outcome(title, text, wrong) {
  $('outcome').hidden = false;
  $('outcome').classList.toggle('wrong', !!wrong);
  $('outcome-title').textContent = title;
  $('outcome-text').textContent = text;
}

/** Waits until the bank knows what became of a payment it sent. */
async function answered(bank, messageId) {
  const deadline = Date.now() + GIVE_UP_MS;
  while (Date.now() < deadline) {
    const sent = await api(`/sim/banks/${bank}/payments/${encodeURIComponent(messageId)}`);
    if (sent.state !== 'SENT') return sent;
    await pause(POLL_MS);
  }
  throw new Error(`${bank} has no answer yet and keeps asking`);
}

/** The verdict comes from the customer's balance and the bank's own record, not from what should have happened. */
async function run(attempt) {
  if (running) return;
  running = last = attempt;
  const bank = $('bank').value;
  $('bank').disabled = true;
  renderTries();
  outcome('On its way', `${bank} sends ${money(AMOUNT, 'ZAR')} to Sipho.`);
  try {
    const customer = await api('/sim/accounts', 'POST', { name: 'Sipho', currency: 'ZAR' });
    const reference = `E2E-${Date.now()}-${Math.floor(Math.random() * 1e6)}`;
    const results = [];
    for (const { account, sameReference, ...how } of attempt.sends) {
      const sent = await api(`/sim/banks/${bank}/payments`, 'POST', { creditorAccount: account ?? customer.code, amount: AMOUNT,
        debtorName: 'Lerato', reference: 'Try-out', ...(sameReference ? { endToEndId: reference } : {}), ...how });
      results.push(await answered(bank, sent.messageId));
    }
    const { balance } = await api(`/accounts/${customer.id}`);
    const times = Number(balance.replace('.', '')) / AMOUNT_CENTS;
    const booked = results.filter(r => r.state === 'CREDITED').length;
    const said = n => n === 0 ? 'nothing' : n === 1 ? 'one payment' : `${n} payments`;
    const right = times === attempt.credits && booked === attempt.credits;
    outcome(right ? times === 1 ? 'Credited once' : 'Nobody was credited' : 'Something is wrong',
      `${right ? attempt.why : 'The two sides disagree.'} Sipho has ${money(balance, 'ZAR')}, and ${bank} took ${said(booked)} from its customer.`, !right);
    const [found] = await api(`/ops/incoming-payments?reference=${encodeURIComponent(results.at(-1).messageId)}`);
    if (found) await select(found.id);
  } catch (e) {
    outcome('Not finished', e.message + '.', true);
  } finally {
    running = null;
    $('bank').disabled = false;
    renderTries();
  }
}

$('search').addEventListener('submit', async event => {
  event.preventDefault();
  const reference = $('reference').value.trim();
  if (!reference) return;
  $('search-error').hidden = true;
  try {
    const [found] = await api(`/ops/incoming-payments?reference=${encodeURIComponent(reference)}`);
    if (found) { showDetail(); return void await select(found.id); }
    $('search-error').textContent = 'No bank has sent a payment with this message id or reference.';
  } catch (e) {
    $('search-error').textContent = e.message + '.';
  }
  $('search-error').hidden = false;
});
$('search').hidden = looksOnly; // the ids are the bank's words, which a guest does not see

let banksKnown;
if (!looksOnly) {
  // Only a simulation can make a bank do something. Without one there is nothing to try.
  banksKnown = api('/sim/banks').then(banks => {
    $('bank').replaceChildren(...banks.map(({ code, name }) => {
      const option = el('option', '', `${name} (${code})`);
      option.value = code;
      return option;
    }));
    if (banks.some(({ code }) => code === 'SIMA')) $('bank').value = 'SIMA';
    $('choose-bank').hidden = banks.length < 2;
    $('try').hidden = banks.length === 0;
    renderTries();
  }).catch(() => {});
}

const paymentInAddress = () => location.hash.match(/^#payment-([0-9a-f-]{36})$/)?.[1];
addEventListener('hashchange', () => { const id = paymentInAddress(); if (id && id !== selected) { select(id); showDetail(); } });

async function loop() {
  if (!document.hidden) await refresh();
  setTimeout(loop, REFRESH_MS);
}
selected = paymentInAddress();
if (selected) showDetail();
await banksKnown;
loop();
