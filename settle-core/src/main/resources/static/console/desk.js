import { $, api, clock, duration, el, failed, fill, guest, loaded, money, notice, pill, showDetail } from './common.js';
import { capital, historySteps, paymentRow, renderEntries, step } from './payment.js';

const REFRESH_MS = 2000;

const looksOnly = await guest;

let desk;
let selected;      // { key, paymentId }; a payment can be open more than once, e.g. two conflicts
let history;
let formKey;       // the form is rebuilt only when this changes, so typing survives a refresh
let outcome;
let busy = false;
let loadedAt;

const keyOf = item => item.conflict ? 'conflict:' + item.conflict.reportId : item.payment.id;
const stateOf = item => item.conflict ? 'CONFLICT' : item.payment.state;
const needsAttention = item => item.conflict || item.retryableEvent != null || item.payment.state === 'UNKNOWN';
const selectedItem = () => desk.open.find(item => keyOf(item) === selected?.key);
const sinceNow = iso => Date.parse(iso) - Date.parse(desk.now);

function nextStep(item) {
  if (looksOnly && needsAttention(item) && !item.nextCheckAt) return 'Waits for an operator';
  if (item.conflict) return 'Needs review';
  if (item.retryableEvent != null) return 'You can retry';
  if (item.canResolve) return 'You can decide';
  return sinceNow(item.nextCheckAt) > 0 ? 'Next check ' + duration(sinceNow(item.nextCheckAt)) : 'Checking now';
}

function why(item) {
  const conflict = item.conflict;
  if (!conflict) return capital(item.explanation) + '.';
  if (conflict.kind === 'REUSED_ID') return `${conflict.bankCode} used the id of an earlier report for a different one.`;
  if (conflict.kind === 'TWO_PAYMENTS') return `${conflict.bankCode} sent a report that names two payments.`;
  return `${conflict.bankCode} said it was ${conflict.reportedStatus === 'RJCT' ? 'paid, then said it was rejected' : 'not paid, then said it was paid'}.`;
}

function row(item) {
  const button = el('button', 'item');
  button.type = 'button';
  button.dataset.key = keyOf(item);
  button.setAttribute('aria-pressed', keyOf(item) === selected?.key);
  const state = el('span', 'state');
  state.append(pill(el('span'), stateOf(item)));
  const since = item.conflict ? item.conflict.receivedAt : item.payment.createdAt;
  button.append(state,
    el('span', 'who', `${item.payment.payer} to ${item.payment.payee}`),
    el('span', 'amount', money(item.payment.amount, item.payment.currency)),
    el('span', 'age small muted', duration(-sinceNow(since))),
    el('span', 'muted', why(item)),
    el('span', 'when small muted', nextStep(item)));
  button.onclick = () => select(keyOf(item), item.payment.id);
  return button;
}

/** There is nothing to press: the bank has to send a good statement, and Settle keeps asking for it. */
function statementRow(statement) {
  const row = el('div', 'item');
  row.append(pill(el('span', 'state'), 'REFUSED'),
    el('span', 'who', `${statement.bankCode}, ${statement.currency}, ${statement.businessDate}`),
    el('span', 'amount', statement.times === 1 ? 'Once' : `${statement.times} times`),
    el('span', 'age small muted', duration(-sinceNow(statement.firstRefusedAt))),
    el('span', 'muted', statement.reason ? capital(statement.reason) + '.' : 'Settle keeps asking for a good one.'),
    el('span', 'when small muted', statement.laterWaiting === 0 ? 'No later one waits'
      : statement.laterWaiting === 1 ? '1 later one waits' : `${statement.laterWaiting} later ones wait`));
  return row;
}

function renderLists() {
  const attention = desk.open.filter(needsAttention);
  const moving = desk.open.filter(item => !needsAttention(item));
  const statements = desk.refusedStatements;
  $('count').textContent = attention.length + statements.length || '';
  $('heading').textContent = attention.length === 0 ? (statements.length === 0 ? 'Nothing needs attention' : 'No payment needs attention')
    : attention.length === 1 ? '1 payment needs attention' : `${attention.length} payments need attention`;
  $('transit').textContent = desk.inTransit.length === 0 ? 'No money is in transit.'
    : desk.inTransit.map(t => money(t.amount, t.currency)).join(' and ') + ' is in transit, waiting on other banks.';
  fill($('attention'), attention.map(row));
  if (attention.length === 0) {
    const empty = el('p', 'empty', 'Every payment is finished or on its way. To see a problem here, run one in the ');
    const link = el('a', '', 'failure lab');
    link.href = 'lab.html';
    empty.append(link, '.');
    $('attention').append(empty);
  }
  $('statements-section').hidden = statements.length === 0;
  $('statements').replaceChildren(...statements.map(statementRow));
  $('moving-section').hidden = moving.length === 0;
  fill($('moving'), moving.map(row));
  fill($('finished'), desk.finished.map(payment => paymentRow(payment, selected?.key === payment.id, () => select(payment.id, payment.id), payment.changedAt)));
  $('nothing-finished').hidden = desk.finished.length > 0;
  $('finished').parentElement.hidden = desk.finished.length === 0;
}

function renderDetail() {
  $('nothing-selected').hidden = !!history;
  $('selected').hidden = !history;
  if (!history) return;
  const { payment } = history;
  const item = selectedItem();
  pill($('state'), item ? stateOf(item) : payment.state);
  $('amount').textContent = money(payment.amount, payment.currency);
  $('parties').textContent = `${payment.payer} to ${payment.payee}`;

  const steps = historySteps(history);
  if (item?.nextCheckAt) steps.push(step('next', 'Next check', 'Settle looks at it again by itself.', clock(item.nextCheckAt)));
  $('steps').replaceChildren(...steps);
  renderAction(item, payment);
  renderEntries(history);
}

function actionFor(item, payment) {
  if (item?.conflict) {
    return { kind: 'review', title: `Contact ${item.conflict.bankCode}, then record what you found`,
      text: `A review moves no money. ${item.conflict.kind === 'OUTCOME'
        ? `The payment stays ${payment.state.toLowerCase()}, and fixing it would take a new payment.`
        : 'The bank has to send the right report under a new id. Until then Settle goes by what it knew before.'}` };
  }
  if (item?.retryableEvent != null) {
    if (item.neverSent) return { kind: 'unsent', title: 'It was never sent', text: 'Settle could not write the instruction, so no bank has heard of this payment. Send it once the cause is fixed, or give the money back.',
      choices: [['RETRY', 'Send it now'], ['REVERSED', 'Refund it']] };
    return { kind: 'retry', title: 'Send it again?', text: 'Settle stopped trying to deliver it. The bank has not refused it, so it is safe to send again under the same id.' };
  }
  if (item?.canResolve) {
    return { kind: 'resolve', title: 'What did the bank tell you?', text: 'Decide only once you know. If the bank did pay and you refund, the money is paid twice.',
      choices: [['CLEARED', 'The bank paid it'], ['REVERSED', 'Refund it']] };
  }
  return null;
}

function infoFor(item) {
  if (item?.resolvableFrom) return [`You can decide from ${clock(item.resolvableFrom)}`, 'The instruction could still arrive until then. Refunding now could pay the money twice.'];
  if (item) return ['Nothing to do', 'This payment is on its way. If the bank stays silent, Settle asks it what happened.'];
  return null;
}

function renderAction(item, payment) {
  const wanted = actionFor(item, payment);
  const action = looksOnly ? null : wanted;
  const info = action ? null : wanted ? ['Waits for an operator', wanted.text] : infoFor(item);
  $('info').hidden = !info;
  if (info) [$('info-title').textContent, $('info-text').textContent] = info;
  $('action').hidden = !action;
  const key = action && `${selected.key}/${action.kind}`;
  if (key !== formKey) {
    formKey = key;
    outcome = null;
    $('reason').value = '';
    $('error').hidden = true;
    $('choice').replaceChildren(...(action?.choices ?? []).map(([value, text]) => {
      const button = el('button', '', text);
      button.type = 'button';
      button.value = value;
      return button;
    }));
  }
  if (!action) return;
  $('action-title').textContent = action.title;
  $('action-text').textContent = action.text;
  $('choice').hidden = !action.choices;
  updateSubmit();
}

function updateSubmit() {
  if (!history) return; // the chosen payment is still loading
  const kind = formKey?.split('/').pop();
  $('choice').querySelectorAll('button').forEach(b => b.setAttribute('aria-pressed', b.value === outcome));
  const amount = money(history.payment.amount, history.payment.currency);
  $('submit').textContent = kind === 'review' ? 'Mark as reviewed' : kind === 'retry' || outcome === 'RETRY' ? 'Send it again'
    : outcome === 'CLEARED' ? 'Mark as paid' : outcome === 'REVERSED' ? `Refund ${amount}` : kind === 'unsent' ? 'Choose what to do' : 'Choose what happened';
  $('submit').disabled = busy || !$('operator').value.trim() || !$('reason').value.trim() || (!$('choice').hidden && !outcome);
}

async function submit(event) {
  event.preventDefault();
  const item = history && selectedItem();
  const action = item && actionFor(item, history.payment);
  if (!action || $('submit').disabled) return;
  const by = { operator: $('operator').value.trim(), reason: $('reason').value.trim() };
  busy = true;
  updateSubmit();
  try {
    if (action.kind === 'review') await api(`/ops/conflicting-reports/${encodeURIComponent(item.conflict.messageId)}/review?reportId=${item.conflict.reportId}`, 'POST', by);
    if (action.kind === 'retry' || outcome === 'RETRY') await api(`/ops/dead-letters/${item.retryableEvent}/retry`, 'POST', by);
    else if (action.choices) await api(`/ops/payments/${item.payment.id}/resolution`, 'POST', { ...by, outcome });
    $('error').hidden = true;
    await refresh();
  } catch (e) {
    $('error').textContent = `Not done: ${e.message}.`;
    $('error').hidden = false;
  } finally {
    busy = false;
    updateSubmit();
  }
}

function select(key, paymentId) {
  choose(key, paymentId);
  showDetail();
  return refresh();
}

function choose(key, paymentId) {
  selected = { key, paymentId };
  history = null;
  window.history.replaceState(window.history.state, '', '#payment-' + paymentId); // so that the address can be passed on
}

const PAYMENT_ID = /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;

function searchError(text) {
  $('search-error').textContent = text ?? '';
  $('search-error').hidden = !text;
}

/** Opens a payment by its id, from the search field or from the page's address. */
async function open(id) {
  const wanted = id.trim().toLowerCase();
  if (!PAYMENT_ID.test(wanted)) {
    searchError('That is not a payment id. It has 36 characters, such as 7f3c0c1e-52ab-4c1e-9a77-0d6a4be1c2f9.');
    return;
  }
  try {
    await api(`/ops/payments/${wanted}/history`);
    searchError();
    select(wanted, wanted);
  } catch (e) {
    searchError(e.message + '.');
  }
}

const openFromAddress = () => {
  const id = location.hash.match(/^#payment-(.+)$/)?.[1];
  if (id && id !== selected?.paymentId) return open(id);
};

async function refresh() {
  try {
    const wanted = selected;
    const [newDesk, newHistory] = await Promise.all([api('/ops/desk'),
      wanted && api(`/ops/payments/${wanted.paymentId}/history`)]);
    if (wanted !== selected) return; // another payment was chosen meanwhile
    desk = newDesk;
    history = newHistory;
    loadedAt = new Date();
    notice();
    // A payment opened by its id shows what is open about it, such as a conflict.
    const open = selected && !selectedItem() && selected.key === selected.paymentId
      && desk.open.find(item => item.payment.id === selected.paymentId);
    if (open) selected.key = keyOf(open);
    if (!selected) {
      const first = desk.open.find(needsAttention) ?? desk.open[0];
      if (first) { choose(keyOf(first), first.payment.id); return refresh(); }
    }
    renderLists();
    renderDetail();
    loaded();
  } catch (e) {
    failed(e, 'The desk cannot be shown', loadedAt, refresh);
  }
}

$('choice').addEventListener('click', e => { if (e.target.value) { outcome = e.target.value; updateSubmit(); } });
$('action').addEventListener('input', updateSubmit);
$('action').addEventListener('submit', submit);

$('search').addEventListener('submit', e => { e.preventDefault(); open($('payment-id').value); });
addEventListener('hashchange', openFromAddress);

async function loop() {
  if (!document.hidden && !busy) await refresh();
  setTimeout(loop, REFRESH_MS);
}
Promise.resolve(openFromAddress()).then(loop);
