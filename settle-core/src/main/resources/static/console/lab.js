import { $, api, el, guest, money, notice, securityHeaders } from './common.js';

let bank = 'SIMA';
const ACCOUNT = 'B-200';
const AMOUNT = '250.00';
const AMOUNT_CENTS = 25000;
const POLL_MS = 400;
const GIVE_UP_MS = 150_000;

const FAULTS = [
  { scenario: 'LOSE_ANSWER', name: 'Lose the answer', text: 'SIMA pays, but Settle never hears', title: 'SIMA pays, but its answer gets lost', wait: 'about 3 seconds',
    paid: 'Settle did not guess. It asked what happened, and got proof.',
    naive: 'It refunds after 2 seconds. SIMA has already paid, so the money is paid twice.' },
  { scenario: 'STALL_ANSWER', name: 'Stop halfway', text: 'SIMA pays, starts to answer, then stops', title: 'SIMA stops in the middle of its answer', wait: 'about 3 seconds',
    paid: 'Half an answer is no answer. Settle hung up, asked what happened, and got proof.',
    naive: 'It limits only the wait for the first byte. The call never ends, and other work waits behind it.' },
  { scenario: 'LOSE_INSTRUCTION', name: 'Lose the instruction', text: 'SIMA never receives the payment', title: 'The instruction never reaches SIMA', wait: 'about 25 seconds, because Settle really waits',
    refunded: 'Thandi got the money back, but only after the instruction could no longer arrive.',
    naive: 'It refunds at once. If the instruction was only slow, SIMA still pays it later.' },
  { scenario: 'DELIVER_LATE', name: 'Deliver it late', text: 'It turns up after it expired', title: 'The instruction arrives after it expired', wait: 'about 25 seconds',
    refunded: 'SIMA refused the late instruction, so refunding Thandi was safe.',
    naive: 'It refunds early and sets no expiry, so SIMA pays when the instruction turns up.' },
  { scenario: 'CRASH_BANK', name: 'Crash the bank', text: 'SIMA stops right after paying', title: 'SIMA crashes right after paying', wait: 'up to a minute, while SIMA restarts',
    paid: 'SIMA wrote the payment down before it stopped, and could answer once it was back.',
    naive: 'It reads the dropped connection as a failure and refunds money SIMA has paid.' },
  { scenario: 'ANSWER_TWICE', name: 'Answer twice', text: 'The same report arrives two times', title: 'SIMA sends the same report twice', wait: 'a few seconds', settleMs: 1500,
    paid: 'Both copies have one id. Settle recorded the first and ignored the second.',
    naive: 'It applies both reports and books the payment twice.' },
  { scenario: 'CONTRADICT', name: 'Contradict itself', text: 'SIMA says yes, then says no', title: 'SIMA says paid, then says rejected', wait: 'a few seconds', conflict: true,
    paid: 'The payment stays cleared. Settle kept both statements and moved no more money.',
    naive: 'It believes the last message and refunds money SIMA may have paid.' },
];

const CHECKS = [['L1', 'Every entry balances'], ['L5', 'No money created or lost'], ['L4', 'Balances add up from entries'],
  ['P1', 'No payment applied twice'], ['P5', 'No refund without evidence']];

const looksOnly = await guest;
let running = null;
const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
const setScenario = scenario => api(`/sim/banks/${bank}/scenario`, 'PUT', { scenario });

/** The texts are written for SIMA and shown with the bank that was chosen. */
const named = text => text.replaceAll('SIMA', bank);

function message(kind, text) { return el('div', 'message ' + kind, text); }
function note(text, tone = '') { return el('div', 'note ' + tone, text); }

/** Turns Settle's record of the payment into arrows and notes. */
function chartRows(events) {
  const start = Date.parse(events[0].at);
  const rows = [];
  let sends = 0;
  const add = (at, node) => rows.push({ at, node });
  for (const e of events) {
    const at = Date.parse(e.at);
    const answered = at + (e.durationMs ?? 0);
    if (e.kind === 'DELIVERY') {
      const text = `Pay ${money(AMOUNT, 'ZAR')}${sends++ ? ', same id' : ''}`;
      add(at, message(e.what === 'DELIVERED' ? 'to' : 'to lost', text));
      if (e.what === 'DELIVERED') add(answered, message('from', 'Got it'));
    } else if (e.kind === 'ENQUIRY') {
      const heard = ['ANSWERED', 'NOT_RECEIVED'].includes(e.what);
      add(at, message(heard ? 'to' : 'to lost', 'What happened to it?'));
      if (e.what === 'NOT_RECEIVED') add(answered, message('from', 'Never received'));
    } else if (e.kind === 'REPORT') {
      add(at, message('from', { ACSC: 'It is paid', RJCT: 'It is rejected', PDNG: 'Still deciding' }[e.what]));
      if (e.outcome === 'CONFLICT') add(at, note('Conflict. Nothing changes.', 'bad'));
    } else if (e.kind === 'STATE') {
      const [text, tone] = {
        ACCEPTED: ['Accepted. The money is in transit.'], ROUTED: [`${bank} has it.`],
        UNKNOWN: ['Unknown. No refund yet.', 'warn'], CLEARED: ['Cleared', 'end'], SETTLED: [`Settled with ${bank}`], REVERSED: ['Reversed. Thandi is refunded.', 'end'],
      }[e.what] ?? [];
      if (text) add(at, note(text, tone));
    }
  }
  return rows.sort((a, b) => a.at - b.at).map(({ at, node }) => {
    const row = el('div', 'step');
    row.append(el('time', '', `${((at - start) / 1000).toFixed(1)} s`), node);
    return row;
  });
}

function listItem(label, value) {
  const li = el('li');
  li.append(el('span', '', label), el('span', '', value));
  return li;
}

function showWaiting(fault) {
  $('result').classList.remove('wrong');
  $('verdict').textContent = 'Running';
  $('why').textContent = `This takes ${named(fault.wait)}.`;
  $('evidence').hidden = true;
  $('naive-box').hidden = true;
}

function renderFaults() {
  $('faults').replaceChildren(...FAULTS.map(fault => {
    const button = el('button', 'fault');
    button.type = 'button';
    button.disabled = !!running || looksOnly;
    button.setAttribute('aria-pressed', fault === current);
    button.append(el('strong', '', fault.name), el('span', '', named(fault.text)));
    button.onclick = () => run(fault);
    return button;
  }));
}
let current = null;

/** The verdict comes from the two sides' books, not from what the scenario should do. */
function showResult(fault, books, violations) {
  const once = books.paid === 1 && books.payer === '0.00';
  const refunded = books.paid === 0 && books.payer === AMOUNT;
  const broken = violations.length > 0;
  $('result').classList.toggle('wrong', broken || !(once || refunded));
  $('verdict').textContent = broken || !(once || refunded) ? 'Something is wrong' : once ? 'Paid once' : 'Refunded once';
  $('why').textContent = broken ? 'An invariant is broken. See below.'
    : once ? named(fault.paid ?? 'The instruction got through in the end, and SIMA paid it once.')
      : refunded ? named(fault.refunded ?? 'SIMA never paid it, so Thandi got the money back.')
        : 'The two sides disagree about this payment. Another payment to the same account during the run can also cause this.';
  $('books').replaceChildren(
    listItem(`${bank} paid ${ACCOUNT}`, books.paid === 1 ? 'once' : books.paid === 0 ? 'never' : `${books.paid} times`),
    listItem('Thandi started with', money(AMOUNT, 'ZAR')),
    listItem('Thandi has now', money(books.payer, 'ZAR')));
  const failed = new Set(violations.map(v => v.invariantId));
  const extra = [...failed].filter(id => !CHECKS.some(([known]) => known === id)).map(id => [id, `Invariant ${id}`]);
  $('checks').replaceChildren(...[...CHECKS, ...extra].map(([id, text]) => listItem(text, failed.has(id) ? `${id} broken` : `${id} \u2713`)));
  $('to-desk').hidden = !fault.conflict;
  $('evidence').hidden = false;
  $('naive').textContent = named(fault.naive);
  $('naive-box').hidden = false;
}

const bankBalance = async () => (await api(`/sim/banks/${bank}/accounts/${ACCOUNT}`)).balanceMinorUnits;

async function follow(paymentId, fault) {
  const deadline = Date.now() + GIVE_UP_MS;
  while (Date.now() < deadline) {
    const { payment, events } = await api(`/ops/payments/${paymentId}/history`);
    const rows = chartRows(events);
    if (rows.length !== $('chart').childElementCount) $('chart').replaceChildren(...rows);
    const ended = ['CLEARED', 'SETTLED', 'REVERSED', 'REJECTED'].includes(payment.state);
    if (ended && (!fault.conflict || events.some(e => e.outcome === 'CONFLICT'))) return;
    await pause(POLL_MS);
  }
  throw new Error('The payment has no outcome yet. Settle keeps asking; follow it on the operator desk');
}

async function run(fault) {
  if (running) return;
  running = current = fault;
  $('bank').disabled = true;
  renderFaults();
  notice();
  $('title').textContent = named(fault.title);
  $('subtitle').textContent = `Thandi pays ${money(AMOUNT, 'ZAR')} to account ${ACCOUNT} at ${bank}.`;
  $('chart').replaceChildren();
  showWaiting(fault);
  try {
    const before = await bankBalance();
    const payer = await api('/sim/accounts', 'POST', { name: 'Thandi', currency: 'ZAR' });
    await api(`/sim/accounts/${payer.id}/deposits`, 'POST', { amount: AMOUNT });
    await setScenario(fault.scenario);
    const payment = await api('/payments', 'POST',
      { payerAccountId: payer.id, beneficiary: { bankCode: bank, accountNumber: ACCOUNT, name: 'Lab' }, amount: AMOUNT, currency: 'ZAR', reference: 'Failure lab' },
      { 'Idempotency-Key': crypto.randomUUID?.() ?? `lab-${Date.now()}-${Math.random()}` });
    await follow(payment.id, fault);
    await pause(fault.settleMs ?? 0);
    const [after, account, checked] = await Promise.all([bankBalance(), api(`/accounts/${payer.id}`), api('/ops/invariants')]);
    showResult(fault, { paid: (after - before) / AMOUNT_CENTS, payer: account.balance }, checked.violations);
  } catch (e) {
    notice(e.message + '.');
    $('verdict').textContent = 'Not finished';
    $('why').textContent = 'The run stopped before both sides could be compared.';
  } finally {
    // A bank that is still restarting has already forgotten the failure.
    await setScenario('NORMAL').catch(() => {});
    running = null;
    $('bank').disabled = false;
    renderFaults();
  }
}

if (looksOnly) {
  $('title').textContent = 'Only an operator can run a failure';
  $('subtitle').textContent = 'A run makes a payment and changes how the simulated bank behaves, and a guest only looks. The operator desk shows what became of earlier payments.';
  $('why').textContent = 'A run ends with a comparison of both sides\' books here.';
}

addEventListener('pagehide', () => {
  if (running) {
    fetch(`/sim/banks/${bank}/scenario`, { method: 'PUT', keepalive: true,
      headers: { ...securityHeaders('PUT'), 'Content-Type': 'application/json' },
      body: JSON.stringify({ scenario: 'NORMAL' }) });
  }
});

function showBank() {
  document.querySelectorAll('.bank-name').forEach(place => { place.textContent = bank; });
  renderFaults();
}

showBank();
// A guest cannot run anything, so there is nothing to choose.
if (!looksOnly) {
  api('/sim/banks').then(banks => {
    if (banks.length && !banks.some(({ code }) => code === bank)) bank = banks[0].code;
    $('bank').replaceChildren(...banks.map(({ code, name }) => {
      const option = el('option', '', `${name} (${code})`);
      option.value = code;
      option.selected = code === bank;
      return option;
    }));
    $('bank').onchange = () => {
      bank = $('bank').value;
      showBank();
    };
    $('choose-bank').hidden = banks.length < 2;
    showBank();
  }).catch(e => notice(e.message + '.'));
}
