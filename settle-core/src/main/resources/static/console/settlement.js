import { $, api, clock, el, entryRows, failed, fill, guest, loaded, money, notice, pill, showDetail, total } from './common.js';

const REFRESH_MS = 4000;
const MOST_DIFFERENCES = 100; // what the API returns at most

const looksOnly = await guest;

let cycles;            // newest first
let refused;           // statements Settle cannot use, of any cycle
let open;              // differences nobody has explained, of any cycle
let loadedAt;
let selected;          // a cycle's id
let detail;            // { cycle, differences, entry } of the selected cycle
let chosen;            // the difference the form is about
let busy = false;

const day = date => new Date(date + 'T12:00:00Z').toLocaleDateString('en-GB', { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' });
const count = (n, one, many = one + 's') => `${n} ${n === 1 ? one : many}`;

/** Demonstrations close cycles every few seconds, and a date alone would not tell those apart. */
const period = cycle => day(cycle.businessDate)
  + (Date.parse(cycle.closesAt) - Date.parse(cycle.opensAt) < 72_000_000 ? ' at ' + clock(cycle.closesAt) : '');

/** The home institution has a position too, with the opposite sign. */
const banksIn = cycle => cycle.positions.filter(p => !p.own);
/** What all banks receive together; negative if they pay. */
const net = cycle => banksIn(cycle).length ? total(banksIn(cycle).map(p => p.net)) : '0.00';
const moved = cycle => net(cycle).replace('-', '');
const paymentsIn = cycle => banksIn(cycle).reduce((sum, p) => sum + p.payments + p.incomingPayments, 0);
const refusedOf = cycle => refused.filter(r => r.cycleId === cycle.id);
const waitingFor = cycle => banksIn(cycle).map(p => p.bankCode)
  .filter(code => ![...cycle.statements, ...refusedOf(cycle)].some(s => s.bankCode === code));

function stateOf(cycle) {
  if (cycle.status === 'OPEN') return !cycle.centralBank ? 'OPEN' : cycle.centralBank.state === 'REFUSED' ? 'REFUSED' : 'WAITING';
  if (cycle.statements.some(s => s.openExceptions > 0)) return 'DIFFERENCE';
  if (refusedOf(cycle).some(r => r.kind !== 'LOST')) return 'REFUSED';
  if (refusedOf(cycle).length) return 'UNCHECKED';
  if (waitingFor(cycle).length || cycle.statements.length === 0) return 'WAITING';
  return cycle.statements.some(s => s.exceptions > 0) ? 'EXPLAINED' : 'MATCHED';
}

/** What one bank's statement came to, in words. */
function verdict(statement, cycle) {
  if (statement.lines === 0 && statement.exceptions === 0) {
    // A payment just before the cut-off can be on the statement for the cycle before.
    return banksIn(cycle).some(p => p.bankCode === statement.bankCode) ? 'nothing new, its statement before had everything'
      : 'booked nothing, and nothing cleared';
  }
  if (statement.exceptions === 0) return statement.matched === 1 ? 'the only payment matches' : `all ${statement.matched} payments match`;
  const explained = statement.exceptions - statement.openExceptions;
  return [`${count(statement.matched, 'payment matches', 'payments match')}`,
    statement.openExceptions && `${statement.openExceptions} to explain`, explained && `${explained} explained`].filter(Boolean).join(', ');
}

/** What the central bank made of Settle's request. Until it confirms, nothing of the cycle is settled. */
function confirmation({ centralBank: { state, attempts, problem, confirmedAt, nextAttemptAt }, status }) {
  const asked = `Settle asked ${attempts === 1 ? 'once' : attempts + ' times'} without a confirmation`;
  if (state === 'CONFIRMED') {
    return `It moved the money and confirmed at ${clock(confirmedAt)}.${attempts ? ` Before that, ${asked}. The money moved once.` : ''}`
      + (status === 'OPEN' ? ' Settle is posting its entry.' : '');
  }
  if (!attempts) return 'Settle is asking it to move the money.';
  const why = problem.startsWith('it ') ? problem[0].toUpperCase() + problem.slice(1) : `It refused: ${problem}`;
  return `${why}. ${asked} and asks again at ${clock(nextAttemptAt)}. Until then the cycle is not settled.`;
}

function summary(cycle) {
  if (cycle.status === 'OPEN' && cycle.centralBank) {
    return `${count(paymentsIn(cycle), 'payment')}. ${cycle.centralBank.state === 'REFUSED' ? 'The central bank refused to settle it' : 'The central bank has not confirmed it yet'}.`;
  }
  if (cycle.status === 'OPEN') {
    const closes = Date.parse(cycle.closesAt) > Date.now() ? `Closes at ${clock(cycle.closesAt).slice(0, 5)}` : 'Closing now';
    return `${count(paymentsIn(cycle), 'payment')} so far. ${closes}.`;
  }
  return [...cycle.statements.map(s => `${s.bankCode}: ${verdict(s, cycle)}`),
    ...refusedOf(cycle).map(r => r.kind === 'LOST' ? `${r.bankCode} lost its books for this cycle` : `${r.bankCode} sent a statement Settle cannot use`),
    ...waitingFor(cycle).map(code => `${code} has sent no statement yet`)].join('. ') || 'Nothing cleared. No bank has sent a statement yet';
}

const NEXT = { OPEN: 'Still open', REFUSED: 'Asking again', UNCHECKED: 'Cannot be checked', WAITING: 'Asking again', EXPLAINED: 'Finished', MATCHED: 'Finished' };

function row(cycle) {
  const button = el('button', 'item');
  button.type = 'button';
  button.dataset.key = cycle.id;
  button.setAttribute('aria-pressed', cycle.id === selected);
  const state = el('span', 'state');
  state.append(pill(el('span'), stateOf(cycle)));
  const toExplain = cycle.statements.reduce((sum, s) => sum + s.openExceptions, 0);
  button.append(state, el('span', 'who', `${period(cycle)}, ${cycle.currency}`),
    el('span', 'amount', money(moved(cycle), cycle.currency)), el('span', 'age'), el('span', 'muted', summary(cycle)),
    el('span', 'when small muted', toExplain ? `${toExplain} to explain` : cycle.status === 'OPEN' && cycle.centralBank ? 'Asking again' : NEXT[stateOf(cycle)]));
  button.onclick = () => { select(cycle.id); showDetail(); };
  return button;
}

function renderList() {
  const more = open.length === MOST_DIFFERENCES ? ' or more' : '';
  $('count').textContent = open.length || '';
  $('heading').textContent = open.length ? `${open.length}${more} ${open.length === 1 ? 'difference needs' : 'differences need'} a person`
    : refused.length ? `${count(refused.length, 'statement')} cannot be used` : 'No difference to explain';
  fill($('cycles'), cycles.length ? cycles.map(row)
    : [el('p', 'empty', 'No settlement cycle yet. The first one opens when a payment to another bank clears.')]);
}

/** What each kind of difference means, and what a person can do about it. */
const KINDS = {
  AMOUNT_MISMATCH: [b => `${b} booked a different amount`, 'The line names this payment, but the amounts must be equal to the cent. Ask the bank which one it credited.'],
  WRONG_ACCOUNT: [b => `${b} credited a different account`, 'The amount is right and the account is not. Ask the bank to move the money.'],
  MISSING_FROM_STATEMENT: [b => `${b} does not list this payment`, 'Settle cleared it and paid the bank for it. If it is on the next statement, this closes by itself.'],
  UNKNOWN_PAYMENT: [b => `${b} booked a payment Settle does not know`, 'No payment has this reference, so it is not part of the settlement.'],
  DUPLICATE_LINE: [b => `${b} booked a payment twice`, 'Another line already accounts for this payment. Settle paid for it once.'],
  REFUNDED_HERE: [b => `${b} paid it, but the payer was refunded`, 'Both sides gave the money away. Settle owes nothing for it in this cycle, so agree with the bank who corrects it.'],
  REJECTED_HERE: [b => `${b} took the money, but Settle turned it away`, 'The bank debited its customer for a payment that Settle rejected. Nobody here was credited. Ask the bank to give the money back.'],
  NOT_CLEARED_HERE: [b => `${b} paid it before Settle knew`, 'The outcome was still unknown here. Once the payment clears and its cycle is compared, this closes by itself.'],
};

/** The same differences for a payment that the bank sent. */
const INCOMING_KINDS = {
  WRONG_ACCOUNT: [b => `${b} booked it for a different account`, 'The amount is right and the account is not. Ask the bank which account its customer named.'],
  MISSING_FROM_STATEMENT: [b => `${b} does not list this payment`, 'Settle credited it and the bank paid for it. If it is on the next statement, this closes by itself.'],
  AMOUNT_MISMATCH: [b => `${b} booked a different amount`, 'The line names this payment, but the amounts must be equal to the cent. Ask the bank what its customer paid.'],
  DUPLICATE_LINE: [b => `${b} debited its customer twice`, 'Another line already accounts for this payment. Settle credited it once.'],
};

function side(title, amount, currency, note) {
  const box = el('div');
  box.append(el('span', 'small', title), el('b', '', amount == null ? 'Nothing' : money(amount, currency)), el('span', 'small', note));
  return box;
}

function card(difference) {
  const [title, meaning] = (difference.incomingPaymentId && INCOMING_KINDS[difference.kind]) || KINDS[difference.kind] || [b => `${b} differs`, difference.reason + '.'];
  const node = el('div', 'difference-card');
  node.classList.toggle('chosen', difference.id === chosen);
  node.append(el('strong', '', title(difference.bankCode)), el('p', 'muted', meaning));
  if (difference.kind === 'WRONG_ACCOUNT' && difference.reason) node.append(el('p', 'small', difference.reason[0].toUpperCase() + difference.reason.slice(1) + '.'));
  const both = el('div', 'both');
  both.append(
    side('Settle has', difference.paymentAmount, difference.currency, difference.paymentState ? `payment ${difference.paymentState.toLowerCase()}` : 'no such payment'),
    side(`${difference.bankCode}'s statement says`, difference.bookedAmount, difference.currency,
      difference.bookedAt ? `${difference.entryReference ? difference.entryReference + ', ' : ''}booked ${clock(difference.bookedAt)}` : 'not listed'));
  node.append(both);
  if (difference.resolvedAt) node.append(el('p', '', `Closed by ${difference.resolvedBy}${difference.resolution ? ': ' + difference.resolution : ''}`));
  if (difference.paymentId) {
    const link = el('a', '', 'See the payment and its entries');
    link.href = 'desk.html#payment-' + difference.paymentId;
    node.append(link);
  }
  if (difference.incomingPaymentId) {
    const link = el('a', '', 'See the payment and its entry');
    link.href = 'incoming.html#payment-' + difference.incomingPaymentId;
    node.append(link);
  }
  if (!looksOnly && !difference.resolvedAt && difference.id !== chosen) {
    const explain = el('button', 'link', 'Explain this one');
    explain.type = 'button';
    explain.dataset.key = difference.id;
    explain.onclick = () => { chosen = difference.id; clearForm(); renderDetail(); $('operator').focus(); };
    node.append(explain);
  }
  return node;
}

function bankRow(name, text) {
  const li = el('li');
  li.append(el('strong', '', name + ' '), el('span', 'muted', text));
  return li;
}

function bankRows(cycle) {
  if (cycle.status === 'OPEN') return [el('li', 'muted', 'Settle asks for statements once the cycle has closed.')];
  const rows = [
    ...cycle.statements.map(s => bankRow(s.bankCode, `booked ${money(s.total, cycle.currency)} in ${count(s.lines, 'line')}: ${verdict(s, cycle)}.`)),
    ...refusedOf(cycle).map(r => r.kind === 'LOST'
      ? bankRow(r.bankCode, 'restarted during this cycle and keeps its books in memory only, so it cannot say what it booked. The payments stay settled, but nobody can compare them.')
      : bankRow(r.bankCode, `sent a statement Settle cannot use, ${r.times === 1 ? 'once' : r.times + ' times'}${r.reason ? ': ' + r.reason : ''}. Settle keeps asking.`)),
    ...waitingFor(cycle).map(code => bankRow(code, 'has sent no statement yet. Settle keeps asking.'))];
  return rows.length ? rows : [el('li', 'muted', 'No bank has sent a statement yet. Settle keeps asking.')];
}

function positionRows(banks, currency) {
  const line = (tag, cells) => {
    const row = el('tr');
    row.append(...cells.map(text => { const cell = el(tag, '', text); if (tag === 'th') cell.scope = 'col'; return cell; }));
    return row;
  };
  const amount = text => text.startsWith('-') ? '\u2212' + money(text.slice(1), currency) : money(text, currency);
  return [line('th', ['Bank', 'To it', 'From it', 'It receives']),
    ...banks.map(p => line('td', [p.bankCode, amount(p.outgoing), amount(p.incoming), amount(p.net)]))];
}

function renderDetail() {
  $('nothing-selected').hidden = !!detail;
  $('selected').hidden = !detail;
  if (!detail) return;
  const { cycle, differences, entry } = detail;
  const isOpen = cycle.status === 'OPEN';
  const banks = banksIn(cycle);
  const fromBanks = net(cycle).startsWith('-');
  pill($('state'), stateOf(cycle));
  $('amount').textContent = money(moved(cycle), cycle.currency);
  $('parties').textContent = banks.length === 0 ? `nothing ${isOpen ? 'has cleared yet' : 'to pay'}, ${period(cycle)}`
    : `${banks.length === 1 ? `${isOpen ? 'owed' : fromBanks ? 'received' : 'paid'} ${fromBanks ? isOpen ? 'by' : 'from' : 'to'} ${banks[0].bankCode}`
      : `${isOpen ? 'owed' : fromBanks ? 'received' : 'paid'} in the end, with ${count(banks.length, 'bank')},`} for ${count(paymentsIn(cycle), 'payment')}, ${period(cycle)}`;
  $('positions-section').hidden = banks.length === 0;
  $('positions').replaceChildren(...positionRows(banks, cycle.currency));
  $('central-bank-section').hidden = !cycle.centralBank;
  $('confirmation').textContent = cycle.centralBank ? confirmation(cycle) : '';
  $('banks').replaceChildren(...bankRows(cycle));

  const unexplained = differences.filter(d => !d.resolvedAt);
  if (!unexplained.some(d => d.id === chosen)) {
    if (chosen) clearForm(); // someone else closed it, or another cycle was chosen
    chosen = unexplained[0]?.id;
  }
  $('differences-section').hidden = differences.length === 0;
  fill($('differences'), [...unexplained, ...differences.filter(d => d.resolvedAt)].map(card));
  $('action').hidden = looksOnly || !chosen;
  $('action-text').textContent = unexplained.length > 1 ? 'This is about the outlined difference. Closing it moves no money. A correction would be a new payment.'
    : 'Closing this moves no money. A correction would be a new payment.';
  updateSubmit();

  $('entry').replaceChildren(...(entry ? entryRows([entry]) : []));
  $('no-entry').hidden = !!entry;
  $('no-entry').textContent = isOpen ? cycle.centralBank ? 'It is posted when the central bank confirms.' : 'It is posted after the cut-off, once for all banks.' : 'Nothing cleared in this cycle, so there was nothing to pay.';
}

function clearForm() {
  $('reason').value = '';
  $('error').hidden = true;
}

function updateSubmit() {
  $('submit').disabled = busy || !$('operator').value.trim() || !$('reason').value.trim();
}

async function submit(event) {
  event.preventDefault();
  if (!chosen || $('submit').disabled) return;
  busy = true;
  updateSubmit();
  try {
    await api(`/ops/reconciliation-exceptions/${chosen}/resolution`, 'POST',
      { operator: $('operator').value.trim(), reason: $('reason').value.trim() });
    clearForm();
    await refresh();
  } catch (e) {
    $('error').textContent = `Not done: ${e.message}.`;
    $('error').hidden = false;
  } finally {
    busy = false;
    updateSubmit();
  }
}

const SCENARIO_NOW = { NORMAL: 'The central bank works as usual.', REFUSE: 'The next request will be refused.',
  LOSE_ANSWER: 'The answer to the next request will be lost.', STAY_SILENT: 'The next request will get no answer.' };

/** An operator's own experiment; guests see only what comes of it. */
async function showScenario(change) {
  if (looksOnly) return;
  $('central-bank').hidden = false;
  try {
    const { scenario } = change ? await api('/sim/central-bank/behaviour', 'PUT', change) : await api('/sim/central-bank');
    $('scenario-now').textContent = SCENARIO_NOW[scenario];
  } catch (e) {
    $('scenario-now').textContent = `${change ? 'Not changed' : 'Not known what it does next'}: ${e.message}.`;
  }
}

function select(id) {
  selected = id;
  detail = null;
  window.history.replaceState(window.history.state, '', '#cycle-' + id); // so that the address can be passed on
  refresh();
}

async function detailOf(id) {
  const cycle = await api(`/ops/settlement-cycles/${id}`);
  const [differences, entry] = await Promise.all([
    api(`/ops/reconciliation-exceptions?includeResolved=true&cycleId=${id}`),
    cycle.journalEntryId && api(`/ops/ledger-entries/${cycle.journalEntryId}`)]);
  return { cycle, differences, entry };
}

async function refresh() {
  try {
    const wanted = selected;
    showScenario();
    const [latest, newRefused, newOpen, newDetail] = await Promise.all([api('/ops/settlement-cycles'),
      api('/ops/refused-statements'), api('/ops/reconciliation-exceptions'), 
      // One cycle that cannot be read, such as a wrong number in the address, must not hide the others.
      wanted && detailOf(wanted).catch(e => ({ failed: e.message }))]);
    // Old cycles leave the list, but not while something in them still needs a person.
    const older = [...new Set([...newOpen, ...newRefused].map(x => x.cycleId))].filter(id => !latest.some(c => c.id === id));
    const olderCycles = await Promise.all(older.map(id => api(`/ops/settlement-cycles/${id}`)));
    if (wanted !== selected) return; // another cycle was chosen meanwhile
    cycles = [...latest, ...olderCycles.sort((a, b) => b.id - a.id)];
    refused = newRefused;
    open = newOpen;
    if (!newDetail?.failed) detail = newDetail;
    loadedAt = new Date();
    notice(newDetail?.failed && newDetail.failed[0].toUpperCase() + newDetail.failed.slice(1) + '.');
    if (!selected && cycles.length) {
      const first = cycles.find(c => stateOf(c) === 'DIFFERENCE') ?? cycles.find(c => stateOf(c) === 'REFUSED') ?? cycles[0];
      select(first.id);
      return;
    }
    renderList();
    renderDetail();
    loaded();
  } catch (e) {
    failed(e, 'Settlement cannot be shown', loadedAt, refresh);
  }
}

const cycleInAddress = () => Number(location.hash.match(/^#cycle-(\d+)$/)?.[1]) || undefined;
$('action').addEventListener('input', updateSubmit);
$('action').addEventListener('submit', submit);
$('central-bank').addEventListener('submit', event => {
  event.preventDefault();
  showScenario({ scenario: $('scenario').value });
});
addEventListener('hashchange', () => { const id = cycleInAddress(); if (id && id !== selected) { select(id); showDetail(); } });

async function loop() {
  if (!document.hidden && !busy) await refresh();
  setTimeout(loop, REFRESH_MS);
}
selected = cycleInAddress();
if (selected) showDetail();
loop();
