import { $, api, el, failed, guest, loaded, money, notice, pill, showDetail, when } from './common.js';
import { step } from './payment.js';

const REFRESH_MS = 4000;

const SCENARIOS = { NORMAL: 'As it usually does', BANK_DOWN: 'It is out of order', LOSE_ANSWER: 'It pays, and its answers get lost', STALL_ANSWER: 'It stops in the middle of its answers',
  LOSE_INSTRUCTION: 'It never receives a payment', DELIVER_LATE: 'It receives payments after they expired', ANSWER_TWICE: 'It reports everything twice', CONTRADICT: 'It says paid, and then rejected' };
const PROFILES = { RELIABLE: 'Decides at once', SLOW: 'Takes five seconds to decide', REJECTING: 'Turns every payment away', UNAVAILABLE: 'Is out of order' };
const ANSWERS = { DELIVERED: 'The bank has it', ANSWERED: 'It answered', NOT_RECEIVED: 'It has not received it', TIMEOUT: 'No answer', HTTP_ERROR: 'It answered with an error',
  CONNECTION_ERROR: 'It could not be reached', INVALID_ANSWER: 'Its answer made no sense', TOO_LARGE: 'Its answer was too large to read' };
const REPORTS = { ACSC: 'It says: paid', RJCT: 'It says: rejected', PDNG: 'It says: still deciding' };
const BAD = ['TIMEOUT', 'HTTP_ERROR', 'CONNECTION_ERROR', 'INVALID_ANSWER', 'TOO_LARGE'];

const isGuest = await guest;
let banks = [];
let loadedAt;
let selected = location.hash.slice(1) || null;

const count = (n, one, many = one + 's') => `${n} ${n === 1 ? one : many}`;
const some = (counts, ...states) => states.reduce((all, state) => all + (counts[state] ?? 0), 0);

/** A word and a tone. A bank that was told to fail still answers this question. */
function condition({ health: { reachable, about } }) {
  return !reachable ? ['Does not answer', 'conflict'] : about.asUsual === false ? ['Told to fail', 'unknown'] : ['Answers', 'cleared'];
}

function mark(node, bank) {
  const [text, tone] = condition(bank);
  pill(node, tone).textContent = text;
  return node;
}

const listItem = (label, value) => {
  const li = el('li', 'fact');
  li.append(el('span', 'muted', label), el('strong', '', value));
  return li;
};

function card(bank) {
  const button = el('button', 'item account');
  button.type = 'button';
  button.dataset.key = bank.code;
  button.setAttribute('aria-pressed', bank.code === selected);
  const { outgoing, incoming } = bank.activity;
  button.append(el('span', 'who', `${bank.name} (${bank.code})`), mark(el('span'), bank),
    el('span', 'small muted', `${count(some(outgoing, ...Object.keys(outgoing)), 'payment')} to it, ${some(incoming, ...Object.keys(incoming))} from it`));
  button.onclick = () => choose(bank.code);
  return button;
}

/** What Settle and the bank will pay each other, and who pays. */
function owed(amounts) {
  const open = amounts.filter(({ amount }) => /[1-9]/.test(amount));
  return open.length ? open.map(({ amount, currency }) => amount.startsWith('-') ? `It pays ${money(amount.slice(1), currency)}` : `Settle pays ${money(amount, currency)}`).join(', ') : 'Nothing';
}

function renderSelected(messages) {
  const bank = banks.find(({ code }) => code === selected);
  $('selected').hidden = !bank;
  if (!bank) return;
  const { health: { reachable, answerMs, about }, activity: { outgoing, incoming, owed: open } } = bank;
  mark($('state'), bank);
  $('name').textContent = bank.name;
  $('says').textContent = reachable ? `${PROFILES[about.profile] ?? 'Answers'}. It answered in ${answerMs} ms.`
    : 'Settle keeps payments to it in transit and tries again. Nobody is refunded on a guess.';
  const moving = some(outgoing, 'RECEIVED', 'ACCEPTED', 'ROUTED', 'UNKNOWN');
  $('facts').replaceChildren(
    listItem('Accepted by Settle, not at the bank yet', String(some(outgoing, 'RECEIVED', 'ACCEPTED'))),
    listItem('Routed: the bank has it', String(some(outgoing, 'ROUTED'))),
    listItem('Unknown: no answer so far', String(some(outgoing, 'UNKNOWN'))),
    listItem('Cleared: the bank paid it out', String(some(outgoing, 'CLEARED'))),
    listItem('Settled: the banks have paid each other', String(some(outgoing, 'SETTLED'))),
    listItem('Reversed: refunded to the payer', String(some(outgoing, 'REVERSED'))),
    listItem('From this bank, credited here', String(some(incoming, 'CREDITED', 'SETTLED'))),
    listItem('From this bank, turned away', String(some(incoming, 'REJECTED'))),
    listItem('At the next settlement', owed(open)),
    listItem('Its books', !reachable ? 'Not known while it is away' : about.keepsBooks ? 'In a journal, and survive a crash' : `In memory, since ${when(about.booksSince)}`));
  $('control').hidden = isGuest;
  $('set').disabled = !reachable;
  const payment = ({ kind, paymentId }) => paymentId && (kind === 'PAYMENT' ? `incoming.html#payment-${paymentId}` : `payments.html#payment-${paymentId}`);
  $('messages').replaceChildren(...messages.map(message => {
    const { at, kind, what, durationMs } = message;
    const text = kind === 'REPORT' ? REPORTS[what] ?? what : kind === 'PAYMENT' ? { REJECTED: 'Turned away' }[what] ?? 'Credited' : ANSWERS[what] ?? what;
    const line = step(BAD.includes(what) ? 'warn' : '', { INSTRUCTION: 'Settle sent a payment', ENQUIRY: 'Settle asked about a payment', REPORT: 'The bank reported', PAYMENT: 'The bank sent a payment' }[kind],
      durationMs == null ? `${text}.` : `${text}, after ${durationMs} ms.`, when(at));
    const href = payment(message);
    if (href) {
      const link = el('a', 'small', 'See the payment');
      link.href = href;
      line.children[1].append(link);
    }
    return line;
  }));
  $('no-messages').hidden = messages.length > 0;
  $('selected').dataset.moving = moving;
}

async function renderCentralBank() {
  const { scenario, requests, holdings } = await api('/sim/central-bank');
  const moved = holdings.map(({ bankCode, moved: amount, currency, settlements }) => `${bankCode} ${money(amount, currency)} in ${count(settlements, 'settlement')}`);
  $('central-state').textContent = `${scenario === 'NORMAL' ? 'It behaves as usual.' : `It will fail for ${count(requests, 'more request')}.`} ${moved.length ? `So far it has moved: ${moved.join(', ')}.` : 'It has not moved anything yet.'}`;
  $('central').hidden = false;
}

async function choose(code) {
  selected = code;
  window.history.replaceState(window.history.state, '', `#${code}`);
  $('error').hidden = true;
  await refresh();
  showDetail();
}

async function refresh() {
  try {
    const found = await api('/ops/banks');
    banks = found;
    if (!banks.some(({ code }) => code === selected)) selected = banks[0]?.code ?? null;
    const code = selected;
    const messages = code ? await api(`/ops/banks/${encodeURIComponent(code)}/messages`) : [];
    if (code !== selected) return; // another one was chosen meanwhile
    const focused = document.activeElement?.dataset.key;
    $('banks').replaceChildren(...banks.map(card));
    if (focused) $('banks').querySelector(`[data-key="${CSS.escape(focused)}"]`)?.focus();
    renderSelected(messages);
    if (!isGuest) await renderCentralBank().catch(() => {}); // a copy without the simulation has none
    loadedAt = new Date().toISOString();
    notice();
    loaded();
  } catch (e) {
    failed(e, 'The banks cannot be shown', loadedAt, refresh);
  }
}

async function submit(button, error, request) {
  button.disabled = true;
  error.hidden = true;
  try {
    await request();
    await new Promise(resolve => setTimeout(resolve, 1000)); // Settle asks a bank once a second at most
    await refresh();
  } catch (e) {
    error.textContent = `${e.message}.`;
    error.hidden = false;
  } finally {
    button.disabled = false;
  }
}

$('scenario').replaceChildren(...Object.entries(SCENARIOS).map(([value, text]) => new Option(text, value)));
$('control').addEventListener('submit', event => {
  event.preventDefault();
  submit($('set'), $('error'), () => api(`/sim/banks/${encodeURIComponent(selected)}/scenario`, 'PUT', { scenario: $('scenario').value }));
});
$('central-form').addEventListener('submit', event => {
  event.preventDefault();
  submit($('central-submit'), $('central-error'), () => api('/sim/central-bank/behaviour', 'PUT', { scenario: $('central-scenario').value }));
});

async function loop() {
  if (!document.hidden) await refresh();
  setTimeout(loop, REFRESH_MS);
}
if (selected) showDetail();
loop();
