// A customer's own page: what they have, what they send, and what became of it.
import { call } from '/home/call.js';

const $ = id => document.getElementById(id);
const HERE = 'SETTLE';
const ON_ITS_WAY = ['RECEIVED', 'ACCEPTED', 'ROUTED', 'UNKNOWN'];

let banks = [];
let payment, key; // what is being sent, and its name, so that sending it again cannot pay twice
let timer, quick = 0;
let shown = [], next = null; // the payments in the list, and where the older ones begin
const PAGE = 25;

/** "1000.5" as "R1,000.50", without turning money into a floating-point number. */
function rand(amount) {
  const [whole, cents = ''] = amount.split('.');
  return `R${whole.replace(/\B(?=(\d{3})+$)/g, ',')}.${cents.padEnd(2, '0')}`;
}

/** What somebody typed as an amount, such as "R1 000,50" or "1,000.50". Null if it is not one. */
function typed(text) {
  const plain = text.replace(/[\sR]/gi, '').replace(/,(?=\d{3}(\D|$))/g, '').replace(',', '.');
  return /^\d{1,12}(\.\d{1,2})?$/.test(plain) && /[1-9]/.test(plain) ? plain : null;
}

function el(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  node.textContent = text;
  return node;
}

function say(id, text, good = false) {
  $(id).textContent = text;
  $(id).classList.toggle('good', good);
  $(id).hidden = !text;
}

const waiting = line => line.direction === 'OUT' && ON_ITS_WAY.includes(line.state);

const loggedOut = answer => {
  if (answer.status === 401) location.href = '/console/login.html';
  return answer.status === 401;
};

/** The latest state of the money and of the payments on the page. */
async function refresh() {
  clearTimeout(timer);
  const asked = asking();
  const [me, payments] = await Promise.all([call('/me'), call(`/me/payments?${asked}&limit=${Math.min(100, Math.max(PAGE, shown.length))}`)]);
  if (loggedOut(me) || loggedOut(payments)) return;
  const known = me.ok && payments.ok;
  say('offline', known ? '' : payments.status === 429 ? 'Settle asks for a little patience. This page tries again by itself.'
    : 'No answer from Settle. What you see may be old. This page tries again by itself.');
  if (known) {
    show(me.body);
    if (asked === asking()) { // the filter has not changed meanwhile
      shown = payments.body.items;
      next = payments.body.next;
      list();
    }
  }
  // Often while a payment is on its way, then less so. Not at all while nobody looks.
  const waits = known && payments.body.items.some(waiting);
  clearTimeout(timer);
  if (!document.hidden) timer = setTimeout(refresh, waits && quick++ < 30 ? 2000 : 15000);
}

const asking = () => new URLSearchParams({ show: $('show').value, search: $('search').value.trim() }).toString();

function show(me) {
  $('name').textContent = `, ${me.firstName}`;
  $('balance').textContent = rand(me.balance);
  $('on-its-way').textContent = /[1-9]/.test(me.onItsWay) ? `${rand(me.onItsWay)} more is on its way to somebody.` : 'Nothing is on its way.';
  $('number').textContent = me.accountNumber;
  facts('me', [['First name', me.firstName], ['Email', me.email], ['Account number', me.accountNumber],
    ['With Settle since', new Date(me.since).toLocaleDateString('en-ZA', { day: 'numeric', month: 'long', year: 'numeric' })]]);
  if (banks.length) return;
  banks = me.banks;
  $('bank').replaceChildren(...[...banks, { code: HERE, name: 'Settle, where you are' }].map(bank => new Option(bank.name, bank.code)));
  hint();
}

function facts(id, rows) {
  const text = JSON.stringify(rows);
  if ($(id).dataset.shown === text) return;
  $(id).dataset.shown = text;
  $(id).replaceChildren(...rows.filter(([, value]) => value).flatMap(([name, value]) => [el('dt', '', name), el('dd', '', value)]));
}

function hint() {
  $('to-help').textContent = $('bank').value === HERE ? 'It begins with CUST- and is on the other person’s card.'
    : 'Try B-100, B-200 or B-300. The bank is simulated, and these are its accounts.';
}

function list() {
  const filtered = $('show').value !== 'ALL' || $('search').value.trim();
  $('more').hidden = !next;
  $('nothing').hidden = shown.length > 0;
  $('nothing').textContent = filtered ? 'No payment fits. Show everything, or look for something else.' : 'Nothing yet.';
  const text = JSON.stringify(shown);
  if (text === list.shown) return; // so that a screen reader and a selection are left alone
  list.shown = text;
  const focused = document.activeElement?.dataset.id;
  $('payments').replaceChildren(...shown.map(line => {
    const row = el('li', '', ''), [words, tone] = outcome(line), out = line.direction === 'OUT';
    const sum = el('span', `sum ${tone === 'failed' ? 'not' : out ? '' : 'in'}`, `${out ? '−' : '+'}${rand(line.amount)}`);
    const name = line.direction === 'OPENING' ? el('strong', '', title(line)) : el('button', 'open', title(line));
    if (name.tagName === 'BUTTON') {
      name.type = 'button';
      name.dataset.id = line.id;
      name.addEventListener('click', () => open(line.id));
    }
    row.append(name, sum, el('small', tone, words), el('small', '', when(line.at)));
    if (line.note) row.append(el('small', 'note', line.note));
    return row;
  }));
  if (focused) $('payments').querySelector(`[data-id="${focused}"]`)?.focus();
}

$('more').addEventListener('click', async () => {
  $('more').disabled = true;
  const asked = asking();
  const answer = await call(`/me/payments?${asked}&limit=${PAGE}&cursor=${next}`);
  $('more').disabled = false;
  if (loggedOut(answer) || asked !== asking()) return;
  if (!answer.ok) return say('offline', 'The older ones could not be read. Try again.');
  shown = [...shown, ...answer.body.items];
  next = answer.body.next;
  list();
});

$('find').addEventListener('submit', event => event.preventDefault());
let typing;
$('find').addEventListener('input', event => {
  clearTimeout(typing);
  shown = [];
  typing = setTimeout(refresh, event.target === $('search') ? 300 : 0);
});

const bankName = code => banks.find(bank => bank.code === code)?.name ?? code;

function title(line) {
  if (line.direction === 'OPENING') return 'A present from Settle';
  const other = [line.account, line.bank && bankName(line.bank)].filter(Boolean).join(' at ');
  return `${line.sentBack ? 'Sent back to' : line.direction === 'OUT' ? 'To' : 'From'} ${other}`;
}

/** What a state means to the person whose money it is. */
function outcome({ direction, state, rejectionReason }) {
  if (state === 'REJECTED') {
    return [{ INSUFFICIENT_FUNDS: 'Not sent: you do not have enough', ACCOUNT_CLOSED: 'Not sent: that account is closed' }[rejectionReason] ?? 'Not sent', 'failed'];
  }
  if (state === 'REVERSED') return ['Came back: the other bank did not take it', 'failed'];
  if (state === 'UNKNOWN') return ['Waiting: the other bank has not answered. You are not charged twice', 'waits'];
  if (ON_ITS_WAY.includes(state)) return ['On its way', 'waits'];
  return [direction === 'OPENING' ? 'To practise with' : direction === 'IN' ? 'Received' : 'Arrived', ''];
}

const when = (iso, exact) => new Date(iso).toLocaleString('en-ZA', { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit', ...(exact ? { second: '2-digit' } : {}), hour12: false });

const newKey = () => [...crypto.getRandomValues(new Uint8Array(16))].map(byte => byte.toString(16).padStart(2, '0')).join('');

$('send').addEventListener('input', event => {
  event.target.removeAttribute('aria-invalid');
  say('notice', '');
  if (event.target === $('bank')) hint();
});

function wrong(field, text) {
  say('notice', text);
  $(field).setAttribute('aria-invalid', 'true');
  $(field).focus();
}

/** First the details in full, so that a typing error is seen before the money is gone. */
$('send').addEventListener('submit', event => {
  event.preventDefault();
  const amount = typed($('amount').value), accountNumber = $('to').value.trim().toUpperCase();
  if (!accountNumber) return wrong('to', 'Enter the account number to pay to.');
  if (!amount) return wrong('amount', 'Enter an amount, such as 50 or 49.90.');
  payment = { bank: $('bank').value, accountNumber, amount, note: $('note').value.trim() || null };
  key = newKey();
  facts('check-list', [['To', accountNumber], ['At', $('bank').selectedOptions[0].text], ['Amount', rand(amount)],
    ['Your note', payment.note], ['From', `${$('number').textContent}, where you have ${$('balance').textContent}`]]);
  say('notice', '');
  say('check-notice', '');
  $('pay').textContent = `Send ${rand(amount)}`;
  checking(true);
  $('check-title').focus();
});

function checking(now) {
  $('send').hidden = now;
  $('check').hidden = !now;
}

$('change').addEventListener('click', () => {
  checking(false);
  $('to').focus();
});

$('pay').addEventListener('click', async () => {
  if ($('pay').disabled) return;
  $('pay').disabled = $('change').disabled = true;
  const answer = await call('/me/payments', 'POST', payment, { 'Idempotency-Key': key });
  $('pay').disabled = $('change').disabled = false;
  if (loggedOut(answer)) return;
  if (answer.status === 0 || answer.status >= 500 || answer.status === 409) {
    // The key stays, so this payment is made once however often it is sent. Changing it would make another one.
    $('change').hidden = true;
    return say('check-notice', 'No answer, so it may or may not have gone. Press Send again: it will be paid once, never twice.');
  }
  $('change').hidden = false;
  checking(false);
  if (!answer.ok) {
    return wrong(answer.status === 422 ? 'to' : 'amount', answer.status === 403 ? 'The page expired. Reload it and try again.' : sentence(answer.body?.detail ?? 'Settle could not send it.'));
  }
  if (answer.body.state === 'REJECTED') {
    say('notice', `${outcome({ state: 'REJECTED', rejectionReason: answer.body.rejectionReason })[0]}.`);
  } else {
    say('notice', answer.body.state === 'COMPLETED' ? `${rand(answer.body.amount)} has arrived.` : `${rand(answer.body.amount)} has left your account. Follow it below.`, true);
    $('amount').value = $('note').value = '';
  }
  $('review').focus({ preventScroll: true });
  quick = 0;
  refresh();
});

const sentence = text => text[0].toUpperCase() + text.slice(1) + (/[.!?]$/.test(text) ? '' : '.');

/** What a recorded fact means to the customer. Null for what only concerns the bank's staff. */
function step(event, line) {
  const other = line.bank ? bankName(line.bank) : 'the other account';
  if (event.kind === 'ENQUIRY') return `Settle asked ${other} what became of it.`;
  if (event.kind === 'OPERATOR') return { CLEAR: 'Somebody at Settle confirmed with evidence that it was paid.', REVERSE: 'Somebody at Settle confirmed with evidence that it was not paid.' }[event.what] ?? null;
  if (event.kind !== 'STATE') return null;
  return {
    ACCEPTED: 'Settle took the money from your account and holds it until the other bank has answered.',
    ROUTED: `${other} has received it.`,
    UNKNOWN: `${other} has not answered in time. It may have paid, so Settle keeps asking and refunds only with proof.`,
    CLEARED: `${other} has paid it out.`,
    SETTLED: 'Settle and the other bank have settled it with each other.',
    REVERSED: 'It was not paid, and the money came back to you.',
    COMPLETED: 'The money moved at once.',
    REJECTED: 'Settle did not send it. No money moved.',
    CREDITED: 'The money arrived on your account.',
    RETURNED: 'It was sent back.',
  }[event.what] ?? null;
}

const LEDGER = { PAYMENT_ACCEPTED: 'Payment taken', PAYMENT_CLEARED: 'Paid by the other bank', PAYMENT_REVERSED: 'Payment came back', ON_US_TRANSFER: 'Payment within Settle',
  INCOMING_CREDITED: 'Payment received', SETTLEMENT: 'Settled', SIGN_UP_CREDIT: 'Pretend money from Settle', SIMULATED_DEPOSIT: 'Deposit of pretend money', ACCOUNT_CLOSED: 'Account closed' };

async function open(id) {
  const answer = await call(`/me/payments/${id}`);
  if (loggedOut(answer)) return;
  if (!answer.ok) return say('offline', 'This payment could not be read just now. Try again.');
  const { payment: line, events, entries } = answer.body, [words, tone] = outcome(line);
  $('sum').textContent = `${line.direction === 'OUT' ? '−' : '+'}${rand(line.amount)}`;
  $('state').textContent = words;
  $('state').className = tone;
  facts('facts', [[line.direction === 'OUT' ? 'To' : 'From', title(line).replace(/^(To|From|Sent back to) /, '')], ['Your note', line.note], ['When', when(line.at)], ['Payment number', line.id]]);
  const told = events.map(event => [step(event, line), event.at]).filter(([text]) => text);
  $('steps').replaceChildren(...told.filter(([text], i) => told.findIndex(([same]) => same === text) === i).map(([text, at]) => {
    const row = el('li', '', text);
    row.append(el('small', '', when(at, true)));
    return row;
  }));
  $('no-entries').hidden = entries.length > 0;
  $('entries').replaceChildren(...(entries.length ? [row('th', 'Account', 'Debit', 'Credit')] : []), ...entries.flatMap(entry => {
    const head = el('td', 'entry', `${LEDGER[entry.type] ?? entry.type}, entry ${entry.id}`);
    head.colSpan = 3;
    const first = el('tr', '', '');
    first.append(head);
    return [first, ...entry.lines.map(each => row('td', each.account, each.debit && rand(each.debit), each.credit && rand(each.credit)))];
  }));
  if (!$('details').open) $('details').showModal();
}

function row(tag, ...cells) {
  const line = el('tr', '', '');
  line.append(...cells.map(text => el(tag, '', text ?? '')));
  return line;
}

/** A day that somebody chose, as the moment it begins where they are. */
const begins = (day, plus = 0) => {
  const [year, month, date] = day.split('-').map(Number);
  return new Date(year, month - 1, date + plus).toISOString();
};

let older = null;

async function statement(more = false) {
  const asked = new URLSearchParams({ limit: PAGE });
  if ($('from').value) asked.set('from', begins($('from').value));
  if ($('until').value) asked.set('to', begins($('until').value, 1));
  if (more) asked.set('cursor', older);
  if ($('from').value && $('until').value && $('from').value > $('until').value) return say('period-notice', 'The first day must not be after the last.');
  say('period-notice', '');
  const answer = await call(`/me/statement?${asked}`);
  if (loggedOut(answer)) return;
  if (!answer.ok) return say('period-notice', answer.status === 400 ? sentence(answer.body.detail) : 'The statement could not be read just now. Try again.');
  older = answer.body.next;
  const rows = answer.body.items.map(({ at, type, direction, amount, balanceAfter, payment: line }) => {
    const what = [LEDGER[type] ?? type, line && title(line)].filter(Boolean).join(': ');
    const each = row('td', when(at, true), what, `${direction === 'DEBIT' ? '−' : '+'}${rand(amount)}`, rand(balanceAfter));
    if (line?.note) each.children[1].append(el('small', 'note', line.note));
    return each;
  });
  if (more) $('movements').append(...rows); else $('movements').replaceChildren(...rows);
  $('no-movements').hidden = $('movements').childElementCount > 0;
  $('older').hidden = !older;
}

$('older').addEventListener('click', () => statement(true));
$('period').addEventListener('change', () => statement());
$('period').addEventListener('submit', event => event.preventDefault());

/** Three pages in one, so that going to another does not lose what is in a form. */
function turn(first) {
  const id = ['statement', 'profile'].find(name => location.hash === `#${name}`) ?? 'money';
  document.querySelectorAll('main').forEach(main => { main.hidden = main.id !== id; });
  document.querySelectorAll('nav a').forEach(link => link.hash === `#${id}` ? link.setAttribute('aria-current', 'page') : link.removeAttribute('aria-current'));
  document.title = `${{ money: 'My account', statement: 'Statement', profile: 'Profile' }[id]} · Settle`;
  if (id === 'statement') statement();
  if (first) return;
  scrollTo(0, 0);
  $(id).querySelector('h1').focus({ preventScroll: true });
}
addEventListener('hashchange', () => turn(false));

$('password-form').addEventListener('submit', async event => {
  event.preventDefault();
  for (const [id, text] of [['old-password', 'Enter the password you have now.'], ['new-password', 'Enter a new password.']]) {
    if (!$(id).value) {
      say('password-notice', text);
      return $(id).focus();
    }
  }
  $('change-password').disabled = true;
  const answer = await call('/me/password', 'POST', { password: $('old-password').value, newPassword: $('new-password').value });
  $('change-password').disabled = false;
  if (loggedOut(answer)) return;
  if (answer.ok) $('old-password').value = $('new-password').value = '';
  say('password-notice', answer.ok ? 'Your password is changed.' : refusal(answer, 'change your password'), answer.ok);
});

function refusal(answer, what) {
  return answer.status === 429 ? `Too many wrong passwords. Try again in ${answer.retryAfter} s.`
    : answer.status === 0 ? 'No answer from Settle. Try again.' : sentence(answer.body?.detail ?? `Settle could not ${what} just now.`);
}

$('copy').addEventListener('click', async () => {
  try {
    await navigator.clipboard.writeText($('number').textContent);
    $('copy').textContent = 'Copied';
    setTimeout(() => { $('copy').textContent = 'Copy the number'; }, 2000);
  } catch {
    getSelection().selectAllChildren($('number')); // not allowed here; it can be copied by hand
  }
});

$('logout').addEventListener('click', async () => {
  const answer = await call('/logout', 'POST');
  if (answer.status === 0) return say('offline', 'No answer from Settle. You are still logged in.');
  location.href = '/console/login.html?signed-out';
});

$('delete').addEventListener('submit', async event => {
  event.preventDefault();
  if (!$('password').value) {
    say('delete-notice', 'Enter your password to delete your account.');
    return $('password').focus();
  }
  $('remove').disabled = true;
  const answer = await call('/me/deletion', 'POST', { password: $('password').value });
  $('remove').disabled = false;
  if (answer.ok) {
    location.href = '/console/login.html?deleted';
  } else if (!loggedOut(answer)) {
    say('delete-notice', refusal(answer, 'delete your account'));
  }
});

document.addEventListener('visibilitychange', () => { if (document.hidden) clearTimeout(timer); else refresh(); });
// The console is open to customers where guests are let in.
call('/login/options').then(({ body }) => { $('explore').hidden = !body?.guest; });
turn(true);
refresh();
