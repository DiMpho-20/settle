import { $, api, clock, el, failed, fill, guest, loaded, money, notice, pill, when } from './common.js';
import { paymentRow } from './payment.js';

const REFRESH_MS = 5000;
const ENDED_WELL = ['COMPLETED', 'CLEARED', 'SETTLED'];

const isGuest = await guest;
let loadedAt;
let firstTime = true;

const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
const count = (n, one, many = one + 's') => `${n} ${n === 1 ? one : many}`;
const sum = (counts, states = Object.keys(counts)) => states.reduce((all, state) => all + (counts[state] ?? 0), 0);

/** One number with what it means. The text under it says the rest. */
function tile(label, value, text) {
  const li = el('li');
  li.append(el('span', 'small', label), el('strong', '', value), el('span', 'small muted', text));
  return li;
}

function row(name, text, href, mark) {
  const li = el('li');
  const first = el(href ? 'a' : 'strong', '', name);
  if (href) first.href = href;
  li.append(first);
  if (mark) li.append(' ', mark);
  li.append(el('span', 'muted line', text));
  return li;
}

/** What has no ending by itself, with the page where somebody gives it one. */
function needsAPerson({ deadLetters, unreviewedConflicts, openExceptions, refusedStatements }) {
  return [
    [deadLetters, n => [`${count(n, 'instruction')} given up on`, 'The bank did not take it in time.', 'desk.html']],
    [unreviewedConflicts, n => [`${count(n, 'contradiction')}`, 'A bank said one thing and then another.', 'desk.html']],
    [openExceptions, n => [`${count(n, 'difference')} with a statement`, 'A bank’s statement and Settle’s payments do not agree.', 'settlement.html']],
    [refusedStatements, n => [`${count(n, 'statement')} Settle cannot use`, 'It asks for a better one by itself.', 'desk.html']],
  ].filter(([n]) => n > 0).map(([n, say]) => row(...say(n)));
}

function render({ now, payments, incoming, returned, inTransit, waiting, cycles, settled }, latest, arrived, accounts) {
  const all = sum(payments), moving = sum(waiting.inFlight);
  const people = waiting.deadLetters + waiting.unreviewedConflicts + waiting.openExceptions + waiting.refusedStatements;
  $('heading').textContent = people ? `${count(people, 'thing needs', 'things need')} a person` : 'Everything runs by itself';
  $('subheading').textContent = moving ? `${count(moving, 'payment is', 'payments are')} on the way to another bank.` : 'No payment is waiting for a bank.';

  const next = cycles[0];
  $('tiles').replaceChildren(
    tile('On the way', inTransit.length ? inTransit.map(({ amount, currency }) => money(amount, currency)).join(', ') : money('0.00', 'ZAR'),
      moving ? `${count(moving, 'payment')}, ${waiting.inFlight.UNKNOWN ?? 0} without an answer` : 'taken from payers and not paid yet'),
    tile('Payments in 24 hours', String(all), all ? [`${sum(payments, ENDED_WELL)} paid`, `${payments.REVERSED ?? 0} refunded`, `${payments.REJECTED ?? 0} turned away`].join(', ') : 'none yet'),
    tile('From other banks in 24 hours', String(sum(incoming)), sum(incoming) ? `${sum(incoming, ['CREDITED', 'SETTLED'])} credited, ${incoming.REJECTED ?? 0} turned away, ${returned} sent back` : 'none yet'),
    tile('Next settlement', next ? clock(next.closesAt).slice(0, 5) : 'Not yet', next ? `${count(next.payments, 'payment')} so far`
      : settled ? `The last one was at ${when(settled.at)}` : 'after the first payment to another bank'));

  const attention = needsAPerson(waiting);
  if (waiting.unconfirmedCycles) attention.push(row('The central bank has not confirmed', 'Settle asks again by itself.', 'settlement.html'));
  $('attention').replaceChildren(...(attention.length ? attention : [el('li', 'muted', 'Nothing. Whatever is open, Settle is following up by itself.')]));

  fill($('payments'), latest.items.map(payment => paymentRow(payment, false, () => { location.href = `payments.html#payment-${payment.id}`; })));
  $('payments').parentElement.hidden = !latest.items.length;
  $('no-payments').hidden = latest.items.length > 0;
  $('incoming').replaceChildren(...(arrived.length ? arrived.slice(0, 5).map(p => row(`${money(p.amount, p.currency)} from ${p.bankCode}`, when(p.decidedAt), 'incoming.html', pill(el('span'), p.state)))
    : [el('li', 'muted', 'No bank has sent a payment yet.')]));
  $('accounts').replaceChildren(...(accounts.items.length ? accounts.items.map(a => row(a.name, `${money(a.balance, a.currency)}, ${a.code}`, `accounts.html#account-${a.id}`))
    : [el('li', 'muted', isGuest ? 'You have not opened an account in this visit. “Make a payment” offers two.' : 'No account yet.')]));
  loadedAt = now;
}

/** A bank can take seconds to say nothing, so the rest of the page does not wait for it for long. */
async function renderBanks() {
  const banks = await api('/ops/banks');
  $('banks').replaceChildren(...banks.map(({ code, name, health: { reachable, answerMs, about } }) =>
    row(`${name} (${code})`, !reachable ? 'Does not answer. Payments to it wait.' : about.asUsual === false ? 'Answers, and was told to fail' : `Answers in ${answerMs} ms`, `banks.html#${code}`)));
}

async function refresh() {
  try {
    const banksKnown = renderBanks();
    banksKnown.catch(() => {}); // it is waited for below
    render(...await Promise.all([api('/ops/overview'), api('/payments?limit=6'), api('/ops/incoming-payments'), api('/accounts?limit=5')]));
    if (firstTime) await Promise.race([banksKnown, pause(1500)]); // so that the page does not move when they are known
    firstTime = false;
    notice();
    loaded();
    await banksKnown;
  } catch (e) {
    failed(e, 'The overview cannot be shown', loadedAt, refresh);
  }
}

if (isGuest) $('accounts-title').textContent = 'Your demo accounts';

async function loop() {
  if (!document.hidden) await refresh();
  setTimeout(loop, REFRESH_MS);
}
loop();
