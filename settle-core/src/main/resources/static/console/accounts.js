import { $, api, el, failed, fill, guest, loaded, money, newKey, notice, showDetail, when } from './common.js';

const REFRESH_MS = 5000;

const isGuest = await guest;

let customers = [];
let next = null;
let pages = 1;
let loadedAt;
let selected = null;   // an account's id
let statement = null;  // { account, lines, next }
let linePages = 1;
let depositKey = null;

const search = () => $('find').value.trim();

function row(customer) {
  const button = el('button', 'item account');
  button.type = 'button';
  button.dataset.key = customer.id;
  button.setAttribute('aria-pressed', customer.id === selected);
  button.append(el('span', 'who', customer.name), el('span', 'amount', money(customer.balance, customer.currency)), el('span', 'small muted', customer.code));
  button.onclick = () => choose(customer.id);
  return button;
}

function renderList() {
  const none = customers.length === 0;
  fill($('list'), customers.map(row));
  $('found').textContent = !none ? `${customers.length}${next ? ' shown, and there are more' : customers.length === 1 ? ' account' : ' accounts'}`
    : search() ? 'No account begins like that.' : isGuest ? 'You have no account yet. Open one to try payments with.' : 'No account has been opened yet.';
  $('more').hidden = !next;
}

function lineRow(line, currency) {
  const tr = el('tr');
  tr.setAttribute('role', 'row');
  const what = el('span', '', line.counterparty ? `${line.description} ${line.counterparty}` : line.description);
  const name = el('div');
  const target = line.paymentId ? 'payments.html#payment-' + line.paymentId : line.incomingPaymentId ? 'incoming.html#payment-' + line.incomingPaymentId : null;
  if (target) {
    const link = el('a', '', what.textContent);
    link.href = target;
    name.append(link);
  } else {
    name.append(what);
  }
  if (line.reference) name.append(el('span', 'small muted', line.reference));
  const sign = line.direction === 'DEBIT' ? '\u2212' : '+';
  const cells = [['when muted', when(line.at)], ['name', name], ['amount', `${sign}\u00a0${money(line.amount, currency)}`], ['more muted', `${signed(line.balanceAfter, currency)} left`]];
  cells.forEach(([kind, content]) => {
    const cell = el('td', kind);
    cell.setAttribute('role', 'cell');
    cell.append(content);
    tr.append(cell);
  });
  return tr;
}

const signed = (amount, currency) => amount.startsWith('-') ? '\u2212' + money(amount.slice(1), currency) : money(amount, currency);

function renderDetail() {
  $('nothing-selected').hidden = !!statement;
  $('nothing-selected').textContent = selected ? 'Loading this account.' : 'Choose an account to see its statement.';
  $('selected').hidden = !statement;
  if (!statement) return;
  const { account, lines } = statement;
  $('code').textContent = account.code;
  $('name-of').textContent = account.name;
  $('balance').textContent = signed(account.balance, account.currency);
  const overdraft = account.floor?.startsWith('-');
  $('overdraft').hidden = !overdraft;
  if (overdraft) $('overdraft').textContent = `Can go down to ${signed(account.floor, account.currency)}.`;
  $('pay-from').href = 'payments.html?from-account=' + account.id;
  $('its-payments').href = 'payments.html?account=' + account.id;
  $('no-lines').hidden = lines.length > 0;
  $('lines').parentElement.hidden = lines.length === 0;
  $('lines').replaceChildren(...lines.map(line => lineRow(line, account.currency)));
  $('more-lines').hidden = !statement.next;
}

function choose(id) {
  if (id !== selected) {
    statement = null;
    linePages = 1;
    $('deposit-amount').value = '';
    $('deposit-error').hidden = true;
  }
  selected = id;
  window.history.replaceState(window.history.state, '', '#account-' + id);
  showDetail();
  return refresh();
}

/** Further pages stay as they were read. Only what is at the top can change. */
async function refresh() {
  try {
    const wanted = selected;
    const text = search();
    const [page, chosen] = await Promise.all([pages === 1 ? api('/accounts' + (text ? '?search=' + encodeURIComponent(text) : '')) : null,
      wanted && linePages === 1 ? api(`/accounts/${wanted}/statement`).catch(e => ({ failed: e.message })) : statement]);
    if (wanted !== selected || text !== search()) return;
    if (page && pages === 1) { customers = page.items; next = page.next; }
    if (linePages === 1 && !chosen?.failed) statement = chosen;
    loadedAt = new Date();
    notice(chosen?.failed && chosen.failed + '.');
    renderList();
    renderDetail();
    loaded();
  } catch (e) {
    failed(e, 'Accounts cannot be shown', loadedAt, refresh);
  }
}

async function more(button, read) {
  button.disabled = true;
  try { await read(); } catch (e) { notice(e.message + '.'); } finally { button.disabled = false; }
}

$('more').addEventListener('click', () => more($('more'), async () => {
  const text = search();
  const page = await api(`/accounts?cursor=${encodeURIComponent(next)}${text ? '&search=' + encodeURIComponent(text) : ''}`);
  if (text !== search()) return;
  pages++;
  customers = [...customers, ...page.items];
  next = page.next;
  renderList();
}));

$('more-lines').addEventListener('click', () => more($('more-lines'), async () => {
  const of = selected;
  const page = await api(`/accounts/${of}/statement?cursor=${encodeURIComponent(statement.next)}`);
  if (of !== selected) return;
  linePages++;
  statement = { account: statement.account, lines: [...statement.lines, ...page.lines], next: page.next };
  renderDetail();
}));

let typing;
function find() {
  clearTimeout(typing);
  pages = 1;
  refresh();
}
$('search').addEventListener('submit', event => { event.preventDefault(); find(); });
$('find').addEventListener('input', () => { clearTimeout(typing); typing = setTimeout(find, 300); });

// ---- Only a simulation opens accounts here and puts money into them.

function problem(place, error) {
  $(place).textContent = error.noAnswer ? 'Settle did not answer, so it is not known whether this was done.' : error.message + '.';
  $(place).hidden = false;
}

$('new').addEventListener('click', () => {
  const open = $('make').hidden;
  $('make').hidden = !open;
  $('new').setAttribute('aria-expanded', open);
  $('new').textContent = open ? 'Close the form' : 'Open an account';
  if (open) $('name').focus();
});

$('make').addEventListener('submit', async event => {
  event.preventDefault();
  const name = $('name').value.trim();
  $('make-error').hidden = true;
  $('open').disabled = true;
  try {
    const account = await api('/sim/accounts', 'POST', { ...(name ? { name } : {}), currency: $('currency').value.trim().toUpperCase() });
    $('name').value = '';
    $('find').value = '';
    $('new').click();
    pages = 1;
    await choose(account.id);
  } catch (e) {
    problem('make-error', e);
  } finally {
    $('open').disabled = false;
  }
});

$('deposit').addEventListener('submit', async event => {
  event.preventDefault();
  const amount = $('deposit-amount').value.trim().replace(',', '.');
  if (!/^\d+(\.\d+)?$/.test(amount)) return problem('deposit-error', new Error('Give the amount in digits, such as 100.00'));
  const request = JSON.stringify([selected, amount]);
  if (depositKey?.request !== request) depositKey = { request, key: newKey() };
  $('deposit-submit').disabled = true;
  $('deposit-error').hidden = true;
  try {
    await api(`/sim/accounts/${selected}/deposits`, 'POST', { amount }, { 'Idempotency-Key': depositKey.key });
    depositKey = null;
    $('deposit-amount').value = '';
    linePages = 1;
    await refresh();
  } catch (e) {
    problem('deposit-error', e);
  } finally {
    $('deposit-submit').disabled = false;
  }
});

if (isGuest) $('intro').textContent = 'The accounts you opened in this visit. Other people do not see them, and you do not see theirs.';
await api('/sim/banks').then(() => { $('new').hidden = $('deposit').hidden = false; }, () => {});

const accountInAddress = () => Number(location.hash.match(/^#account-(\d+)$/)?.[1]) || null;
addEventListener('hashchange', () => { const id = accountInAddress(); if (id && id !== selected) choose(id); });

async function loop() {
  if (!document.hidden) await refresh();
  setTimeout(loop, REFRESH_MS);
}
selected = accountInAddress();
if (selected) showDetail();
loop();
