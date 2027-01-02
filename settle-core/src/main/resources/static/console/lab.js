import { $, api, el, entryRows, guest, loaded, money, notice } from './common.js';

let bank = 'SIMA';
const AMOUNT = '250.00';
const POLL_MS = 400;
let plan = null; // what this bank can be made to do and how long it takes, as Settle's settings say

const FAULTS = [
  { scenario: 'LOSE_ANSWER', name: 'Lose the answer', text: 'SIMA pays, but Settle never hears', title: 'SIMA pays, but its answer gets lost',
    paid: 'Settle did not guess. It asked what happened, and got proof.',
    naive: 'It refunds after 2 seconds. SIMA has already paid, so the money is paid twice.' },
  { scenario: 'STALL_ANSWER', name: 'Stop halfway', text: 'SIMA pays, starts to answer, then stops', title: 'SIMA stops in the middle of its answer',
    paid: 'Half an answer is no answer. Settle hung up, asked what happened, and got proof.',
    naive: 'It limits only the wait for the first byte. The call never ends, and other work waits behind it.' },
  { scenario: 'LOSE_INSTRUCTION', name: 'Lose the instruction', text: 'SIMA never receives the payment', title: 'The instruction never reaches SIMA', waits: 'Settle waits until the instruction can no longer arrive.',
    expected: 'refunded', refunded: 'Thandi got the money back, but only after the instruction could no longer arrive.',
    naive: 'It refunds at once. If the instruction was only slow, SIMA still pays it later.' },
  { scenario: 'DELIVER_LATE', name: 'Deliver it late', text: 'It turns up after it expired', title: 'The instruction arrives after it expired', waits: 'Settle waits until the instruction can no longer arrive.',
    expected: 'refunded', refunded: 'SIMA refused the late instruction, so refunding Thandi was safe.',
    naive: 'It refunds early and sets no expiry, so SIMA pays when the instruction turns up.' },
  { scenario: 'BANK_DOWN', name: 'Put it out of order', text: 'SIMA cannot take payments for a few seconds', title: 'SIMA cannot take payments for a few seconds', waits: 'SIMA has to take payments again first.',
    paid: 'Settle kept the money in transit, tried again with the same id, and SIMA paid it once.',
    naive: 'It gives up after the first error and refunds, or sends a new payment and risks paying twice.' },
  { scenario: 'CRASH_BANK', name: 'Crash the bank', text: 'SIMA stops right after paying', title: 'SIMA crashes right after paying', waits: 'SIMA has to start again first.',
    paid: 'SIMA wrote the payment down before it stopped, and could answer once it was back.',
    naive: 'It reads the dropped connection as a failure and refunds money SIMA has paid.' },
  { scenario: 'ANSWER_TWICE', name: 'Answer twice', text: 'The same report arrives two times', title: 'SIMA sends the same report twice', settleMs: 1500,
    paid: 'Both copies have one id. Settle recorded the first and ignored the second.',
    naive: 'It applies both reports and books the payment twice.' },
  { scenario: 'CONTRADICT', name: 'Contradict itself', text: 'SIMA says yes, then says no', title: 'SIMA says paid, then says rejected', conflict: true,
    paid: 'The payment stays cleared. Settle kept both statements and moved no more money.',
    naive: 'It believes the last message and refunds money SIMA may have paid.' },
];

const EXPECTED = { paid: 'the payment ends cleared, and the bank has paid it once.', refunded: 'the bank never pays it, and the payer is refunded once.' };

/** What Settle checks about this payment and its customers after a run. */
const CHECKS = [['L1', 'Every entry adds up to zero'], ['L4', 'Balances add up from entries'], ['L6', 'Nobody is below their limit'],
  ['P1', 'No payment applied twice'], ['P5', 'No refund without evidence']];

const isGuest = await guest;
let running = null;
const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
const option = fault => plan?.scenarios.find(({ scenario }) => scenario === fault.scenario);

/** The texts are written for SIMA and shown with the bank that was chosen. */
const named = text => text.replaceAll('SIMA', bank);

function message(kind, text) { return el('div', 'message ' + kind, text); }
function note(text, tone = '') { return el('div', 'note ' + tone, text); }

function span(seconds) {
  if (seconds <= 5) return 'a few seconds';
  return seconds < 55 ? `about ${seconds} seconds` : seconds < 90 ? 'about a minute' : `about ${Math.round(seconds / 60)} minutes`;
}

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
  $('why').textContent = `This usually takes ${span(option(fault)?.expectedSeconds ?? 5)}.${fault.waits ? ' ' + named(fault.waits) : ''}`;
  $('as-expected').textContent = '';
  $('evidence').hidden = true;
  $('naive-box').hidden = true;
}

function renderFaults() {
  $('faults').replaceChildren(...FAULTS.map(fault => {
    const button = el('button', 'fault');
    button.type = 'button';
    const unavailable = option(fault)?.unavailableBecause;
    button.disabled = !!running || !plan || !!unavailable;
    button.setAttribute('aria-pressed', fault === current);
    button.append(el('strong', '', fault.name), el('span', '', unavailable ?? named(fault.text)));
    button.onclick = () => run(fault);
    return button;
  }));
}
let current = null;

/** The verdict comes from the two sides' books, not from what the scenario should do. */
function showResult(fault, books) {
  const once = books.timesPaid === 1 && books.payerHas === '0.00';
  const refunded = books.timesPaid === 0 && books.payerHas === books.payerStarted;
  const violations = books.violations;
  const broken = violations.length > 0;
  $('result').classList.toggle('wrong', broken || !(once || refunded));
  $('verdict').textContent = broken || !(once || refunded) ? 'Something is wrong' : once ? 'Paid once' : 'Refunded once';
  const asExpected = (fault.expected ?? 'paid') === 'paid' ? once : refunded;
  $('as-expected').textContent = broken || !(once || refunded) ? '' : asExpected ? 'As expected.' : 'Not the usual end, and just as safe: the money went one way only.';
  $('why').textContent = broken ? 'An invariant is broken. See below.'
    : once ? named(fault.paid ?? 'The instruction got through in the end, and SIMA paid it once.')
      : refunded ? named(fault.refunded ?? 'SIMA never paid it, so Thandi got the money back.')
        : 'The two sides disagree about this payment.';
  $('books').replaceChildren(
    listItem(`${bank} paid ${plan.account}`, books.timesPaid === 1 ? 'once' : books.timesPaid === 0 ? 'never' : `${books.timesPaid} times`),
    listItem('Thandi started with', money(books.payerStarted, 'ZAR')),
    listItem('Thandi has now', money(books.payerHas, 'ZAR')));
  const failed = new Set(violations.map(v => v.invariantId));
  const extra = [...failed].filter(id => !CHECKS.some(([known]) => known === id)).map(id => [id, `Invariant ${id}`]);
  $('checks').replaceChildren(...[...CHECKS, ...extra].map(([id, text]) => listItem(text, failed.has(id) ? `${id} broken` : `${id} \u2713`)));
  $('to-desk').hidden = !fault.conflict;
  $('books-title').hidden = $('checks-title').hidden = false;
  $('evidence').hidden = false;
  $('naive').textContent = named(fault.naive);
  $('naive-box').hidden = false;
}

/** Waits for the outcome. A question that fails is asked again, because the run goes on without this page. */
async function follow(run, fault) {
  const deadline = Date.now() + run.givesUpAfterSeconds * 1000;
  let failures = 0;
  let state = 'ACCEPTED';
  while (Date.now() < deadline) {
    try {
      const { payment, events, entries } = await api(`/ops/payments/${run.paymentId}/history`);
      failures = 0;
      state = payment.state;
      const rows = chartRows(events);
      if (rows.length !== $('chart').childElementCount) $('chart').replaceChildren(...rows);
      if (entries.length) {
        $('ledger').hidden = false;
        $('entries').replaceChildren(...entryRows(entries));
      }
      const ended = ['CLEARED', 'SETTLED', 'REVERSED', 'REJECTED'].includes(state);
      if (ended && (!fault.conflict || events.some(e => e.outcome === 'CONFLICT'))) return true;
    } catch (e) {
      if (++failures === 5) throw e;
    }
    await pause(failures ? 2_000 : POLL_MS);
  }
  showUnfinished(fault, state, run);
  return false;
}

/** Nothing is wrong then: Settle would rather wait than guess. */
function showUnfinished(fault, state, run) {
  $('verdict').textContent = 'Not decided yet';
  $('why').textContent = ['CLEARED', 'SETTLED', 'REVERSED'].includes(state)
    ? `The payment has ended, but ${bank} has not sent its second report. It may have restarted.`
    : `${bank} has given no proof either way within ${span(run.givesUpAfterSeconds)}, so Settle keeps the money in transit and goes on asking. `
      + 'This happens when the bank is down for longer than a run allows.';
  $('to-desk').hidden = false;
  $('books').replaceChildren();
  $('checks').replaceChildren();
  $('books-title').hidden = $('checks-title').hidden = true;
  $('evidence').hidden = false;
}

/** Where the screen is too narrow to see what was started, the page moves to it. */
function follower(place) {
  const { top, bottom } = place.getBoundingClientRect();
  if (top < 0 || bottom > innerHeight) place.scrollIntoView({ block: 'start' });
}

async function run(fault) {
  if (running) return;
  running = current = fault;
  $('bank').disabled = true;
  renderFaults();
  notice();
  $('title').textContent = named(fault.title);
  $('subtitle').textContent = `Thandi pays ${money(AMOUNT, 'ZAR')} to account ${plan.account} at ${bank}.`;
  $('expected').textContent = `Expected: ${EXPECTED[fault.expected ?? 'paid']}`;
  $('ledger').hidden = true;
  $('chart').replaceChildren();
  showWaiting(fault);
  follower($('title'));
  try {
    const started = await api('/sim/lab/runs', 'POST', { bank, scenario: fault.scenario });
    $('to-desk').href = `desk.html#payment-${started.paymentId}`;
    if (await follow(started, fault)) {
      await pause(fault.settleMs ?? 0);
      showResult(fault, await api(`/sim/lab/runs/${started.paymentId}/books`));
    }
  } catch (e) {
    notice(e.message + '.');
    $('verdict').textContent = 'Not finished';
    $('why').textContent = 'The run could not be followed to its end, so there is nothing to compare. Try it again.';
  } finally {
    running = null;
    $('bank').disabled = false;
    renderFaults();
  }
}

/** Asks Settle what this bank can be made to do. */
async function loadPlan() {
  const wanted = bank;
  plan = null;
  renderFaults();
  try {
    const answer = await api(`/sim/lab?bank=${encodeURIComponent(wanted)}`);
    if (wanted !== bank) return; // another bank was chosen meanwhile
    plan = answer;
    notice(plan.keepsBooks === null ? `${bank} does not answer. It may be starting, which can take a minute. You can try a run all the same.` : '');
  } catch (e) {
    if (wanted === bank) notice(e.message + '. Choose the bank again or reload the page.');
  }
  renderFaults();
}

if (isGuest) $('guest-hint').hidden = false;

function showBank() {
  document.querySelectorAll('.bank-name').forEach(place => { place.textContent = bank; });
  renderFaults();
}

try {
  const banks = await api('/sim/banks');
  if (banks.length && !banks.some(({ code }) => code === bank)) bank = banks[0].code;
  $('bank').replaceChildren(...banks.map(({ code, name }) => {
    const choice = el('option', '', `${name} (${code})`);
    choice.value = code;
    choice.selected = code === bank;
    return choice;
  }));
  $('bank').onchange = () => {
    bank = $('bank').value;
    showBank();
    loadPlan();
  };
  $('choose-bank').hidden = banks.length < 2;
} catch { /* the choice stays away, and the plan says what is wrong */ }
showBank();
// The plan changes what the buttons say, so it is waited for, but not if the bank takes long to answer.
await Promise.race([loadPlan(), pause(1500)]);
loaded();
