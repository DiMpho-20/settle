// A customer's own page: what they have, what they send, and what became of it.
import { call } from '/home/call.js';

const $ = id => document.getElementById(id);
const HERE = 'SETTLE';
const ON_ITS_WAY = ['RECEIVED', 'ACCEPTED', 'ROUTED', 'UNKNOWN'];

let banks = [];
let key; // names the payment in the form, so that sending it again cannot pay twice
let timer, quick = 0;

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

const loggedOut = answer => {
  if (answer.status === 401) location.href = '/console/login.html';
  return answer.status === 401;
};

async function refresh() {
  clearTimeout(timer);
  const [me, payments] = await Promise.all([call('/me'), call('/me/payments')]);
  if (loggedOut(me) || loggedOut(payments)) return;
  if (me.ok && payments.ok) {
    show(me.body);
    list(payments.body);
  }
  // Often while a payment is on its way, then less so. Not at all while nobody looks.
  const waits = payments.ok && payments.body.some(line => ON_ITS_WAY.includes(line.state));
  clearTimeout(timer);
  if (!document.hidden) timer = setTimeout(refresh, waits && quick++ < 30 ? 2000 : 15000);
}

function show(me) {
  $('name').textContent = `, ${me.firstName}`;
  $('balance').textContent = rand(me.balance);
  $('number').textContent = me.accountNumber;
  if (banks.length) return;
  banks = me.banks;
  $('bank').replaceChildren(...[...banks, { code: HERE, name: 'Settle, where you are' }].map(bank => new Option(bank.name, bank.code)));
  hint();
}

function hint() {
  $('to-help').textContent = $('bank').value === HERE ? 'It begins with CUST- and is on the other person’s card.'
    : 'Try B-100, B-200 or B-300. The bank is simulated, and these are its accounts.';
}

function list(lines) {
  $('more').hidden = lines.length < 50;
  const rows = lines.map(line => {
    const row = el('li', '', ''), [words, tone] = outcome(line), out = line.direction === 'OUT';
    const sum = el('span', `sum ${tone === 'failed' ? 'not' : out ? '' : 'in'}`, `${out ? '−' : '+'}${rand(line.amount)}`);
    row.append(el('strong', '', title(line)), sum, el('small', tone, words), el('small', '', when(line.at)));
    return row;
  });
  const text = rows.map(row => row.textContent).join('\n');
  if (text === list.shown) return; // so that a screen reader and a selection are left alone
  list.shown = text;
  $('payments').replaceChildren(...rows);
}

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

const when = iso => new Date(iso).toLocaleString('en-ZA', { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit', hour12: false });

const newKey = () => [...crypto.getRandomValues(new Uint8Array(16))].map(byte => byte.toString(16).padStart(2, '0')).join('');

$('send').addEventListener('input', event => {
  key = null; // another payment from here on
  event.target.removeAttribute('aria-invalid');
  say('notice', '');
  if (event.target === $('bank')) hint();
  const amount = typed($('amount').value);
  $('pay').textContent = amount ? `Send ${rand(amount)}` : 'Send';
});

function wrong(field, text) {
  say('notice', text);
  $(field).setAttribute('aria-invalid', 'true');
  $(field).focus();
}

$('send').addEventListener('submit', async event => {
  event.preventDefault();
  if ($('pay').disabled) return;
  const amount = typed($('amount').value), accountNumber = $('to').value.trim();
  if (!accountNumber) return wrong('to', 'Enter the account number to pay to.');
  if (!amount) return wrong('amount', 'Enter an amount, such as 50 or 49.90.');
  key ??= newKey();
  $('pay').disabled = true;
  const answer = await call('/me/payments', 'POST', { bank: $('bank').value, accountNumber, amount }, { 'Idempotency-Key': key });
  $('pay').disabled = false;
  if (loggedOut(answer)) return;
  if (answer.status === 0 || answer.status >= 500 || answer.status === 409) {
    // The key stays, so this payment is made once however often it is sent.
    return say('notice', 'No answer, so it may or may not have gone. Press Send again: it will be paid once, never twice.');
  }
  key = null;
  if (!answer.ok) {
    return say('notice', answer.status === 403 ? 'The page expired. Reload it and try again.' : sentence(answer.body?.detail ?? 'Settle could not send it.'));
  }
  if (answer.body.state === 'REJECTED') {
    say('notice', `${outcome({ state: 'REJECTED', rejectionReason: answer.body.rejectionReason })[0]}.`);
  } else {
    say('notice', answer.body.state === 'COMPLETED' ? `${rand(answer.body.amount)} has arrived.` : `${rand(answer.body.amount)} has left your account. Follow it below.`, true);
    $('amount').value = '';
    $('pay').textContent = 'Send';
  }
  quick = 0;
  refresh();
});

const sentence = text => text[0].toUpperCase() + text.slice(1) + (/[.!?]$/.test(text) ? '' : '.');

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
  if (answer.status === 0) return say('notice', 'No answer from Settle. You are still logged in.');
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
    say('delete-notice', answer.status === 429 ? `Too many wrong passwords. Try again in ${answer.retryAfter} s.`
      : answer.status === 0 ? 'No answer from Settle. Try again.' : sentence(answer.body?.detail ?? 'Settle could not delete your account just now.'));
  }
});

document.addEventListener('visibilitychange', () => { if (document.hidden) clearTimeout(timer); else refresh(); });
refresh();
