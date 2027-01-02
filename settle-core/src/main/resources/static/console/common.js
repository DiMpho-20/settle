// Shared by all pages of the console. Text from the API is only ever set as textContent.

export const $ = id => document.getElementById(id);

export function el(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text != null) node.textContent = text;
  return node;
}

function cookie(name) {
  const match = document.cookie.match(new RegExp('(?:^|; )' + name + '=([^;]*)'));
  return match ? decodeURIComponent(match[1]) : null;
}

/**
 * Headers every console request needs when Settle asks for a login: a marker so an expired
 * session gets a 401 instead of a redirect, and the CSRF token for anything that changes data.
 */
export function securityHeaders(method = 'GET') {
  const headers = { 'X-Requested-With': 'fetch' };
  const token = cookie('XSRF-TOKEN');
  if (method !== 'GET' && token) headers['X-XSRF-TOKEN'] = token;
  return headers;
}

let leaving = false; // signing out; a request on its way must not lead to another page first

/** Calls the API. Rejects with the problem's detail, in words a person can act on. */
export async function api(path, method = 'GET', body, headers = {}) {
  let response;
  try {
    response = await fetch(path, {
      method,
      headers: {
        ...securityHeaders(method),
        ...(body ? { 'Content-Type': 'application/json' } : {}),
        ...headers,
      },
      body: body && JSON.stringify(body),
    });
  } catch {
    throw Object.assign(new Error('Settle does not answer. Is it running?'), { noAnswer: true });
  }
  if (response.status === 401 && !path.startsWith('/participants/')) {
    if (!leaving) location.href = '/console/login.html';
    throw new Error('Please sign in again.');
  }
  const text = await response.text();
  if (!response.ok) {
    let detail;
    try { detail = JSON.parse(text).detail; } catch { /* not a problem document */ }
    throw Object.assign(new Error(detail || `Settle answered ${response.status}`), { status: response.status });
  }
  return text ? JSON.parse(text) : null;
}

/** A new Idempotency-Key. Browsers offer randomUUID only over HTTPS and on localhost. */
export const newKey = () => crypto.randomUUID?.() ?? `console-${Date.now()}-${Math.random()}`;

/** Formats a decimal string without ever turning money into a floating-point number. */
export function money(amount, currency) {
  const [whole, cents] = amount.split('.');
  const grouped = whole.replace(/\B(?=(\d{3})+$)/g, '\u00a0');
  return (currency === 'ZAR' ? 'R' : currency + ' ') + grouped + (cents ? '.' + cents : '');
}

/** Adds decimal strings of one currency, again without floating point. */
export function total(amounts) {
  const decimals = Math.max(0, ...amounts.map(a => (a.split('.')[1] ?? '').length));
  const sum = amounts.reduce((all, a) => {
    const [whole, cents = ''] = a.split('.');
    return all + BigInt(whole + cents.padEnd(decimals, '0'));
  }, 0n);
  const digits = String(sum < 0n ? -sum : sum).padStart(decimals + 1, '0');
  const at = digits.length - decimals;
  return (sum < 0n ? '-' : '') + digits.slice(0, at) + (decimals ? '.' + digits.slice(at) : '');
}

export const clock = iso => new Date(iso).toLocaleTimeString('en-GB');

/** The time, and the day with it unless it was today. */
export function when(iso) {
  const at = new Date(iso);
  const now = new Date();
  if (at.toDateString() === now.toDateString()) return clock(iso);
  const year = at.getFullYear() === now.getFullYear() ? {} : { year: 'numeric' };
  return `${at.toLocaleDateString('en-GB', { day: 'numeric', month: 'short', ...year })}, ${clock(iso).slice(0, 5)}`;
}

export function duration(ms) {
  const s = Math.max(0, Math.round(ms / 1000));
  if (s < 60) return `${s} s`;
  if (s < 3600) return `${Math.floor(s / 60)} min ${s % 60} s`;
  if (s < 86400) return `${Math.floor(s / 3600)} h ${Math.floor(s % 3600 / 60)} min`;
  return `${Math.floor(s / 86400)} d`;
}

export function pill(node, state) {
  node.className = 'pill ' + state.toLowerCase();
  node.textContent = state[0] + state.slice(1).toLowerCase();
  return node;
}

/** Replaces a list's rows without losing keyboard focus. */
export function fill(container, rows) {
  const key = container.contains(document.activeElement) ? document.activeElement.dataset.key : null;
  container.replaceChildren(...rows);
  if (key) [...container.querySelectorAll('button')].find(b => b.dataset.key === key)?.focus();
}

const ENTRIES = { PAYMENT_ACCEPTED: 'Accepted', PAYMENT_CLEARED: 'Cleared', PAYMENT_REVERSED: 'Reversed', ON_US_TRANSFER: 'Paid', INCOMING_CREDITED: 'Credited', SETTLEMENT: 'Settled' };

/** Settle's internal accounts have formal names. A customer's account keeps its own. */
function accountName(name, currency) {
  const internal = name.endsWith(' ' + currency) ? name.slice(0, -currency.length - 1) : name;
  if (internal === 'Payments in transit') return 'In transit';
  if (internal === 'Settlement account at the central bank') return 'Settlement account';
  if (internal !== name && internal.startsWith('Due from ')) return 'Owed by ' + internal.slice(9);
  return internal !== name && internal.startsWith('Due to ') ? 'Owed to ' + internal.slice(7) : name;
}

/** Ledger entries as a table of debits and credits, the way they were posted. */
export function entryRows(entries) {
  const head = el('tr');
  ['Account', 'Debit', 'Credit'].forEach(text => { const th = el('th', '', text); th.scope = 'col'; head.append(th); });
  return [head, ...entries.flatMap(entry => {
    const title = el('td');
    title.colSpan = 3;
    title.append(el('strong', '', ENTRIES[entry.type] ?? entry.type), el('span', 'small muted', ` entry ${entry.id}, ${clock(entry.createdAt)}`));
    const first = el('tr');
    first.append(title);
    return [first, ...entry.lines.map(line => {
      const row = el('tr');
      row.append(el('td', '', accountName(line.account, entry.currency)),
        ...[line.debit, line.credit].map(amount => el('td', '', amount && money(amount, entry.currency))));
      return row;
    })];
  })];
}

export function notice(message) {
  $('notice').textContent = message || '';
  $('notice').hidden = !message;
}

const app = document.querySelector('.app');
const heading = $('heading')?.textContent;
let failure;

/** The first answer is on the page. Until then it is laid out but not shown, so that nothing jumps. */
export function loaded() {
  // A page that always has the same heading gets it back. The others have written a new one by now.
  if (app.classList.contains('failed') && $('heading').textContent === failure) $('heading').textContent = heading;
  app.classList.remove('loading', 'failed');
}

/**
 * Nothing new could be read. What is on the page stays, with the time it is from. If there is nothing
 * yet, the page says so instead of loading forever.
 */
export function failed(error, what, loadedAt, retry) {
  const sentence = error.message + (/[.?]$/.test(error.message) ? '' : '.');
  if (loadedAt) {
    notice(`${sentence} This is what was known at ${clock(loadedAt)}.`);
    return;
  }
  app.classList.replace('loading', 'failed');
  failure = what;
  $('heading').textContent = what;
  const again = el('button', 'again', 'Try again');
  again.type = 'button';
  again.addEventListener('click', retry);
  const focused = $('notice').contains(document.activeElement);
  notice(sentence);
  $('notice').append(' ', again);
  if (focused) again.focus();
}

/** On a narrow screen the details take the place of the list, as a page of their own. */
const narrow = matchMedia('(max-width: 1119px)');
let listAt = 0;

export function showDetail() {
  if (app.classList.contains('reading')) return;
  listAt = scrollY;
  app.classList.add('reading');
  if (!narrow.matches) return;
  // It is the page now, also for somebody who hears it.
  document.querySelector('.detail').setAttribute('role', 'main');
  document.querySelector('.sum').setAttribute('role', 'heading');
  document.querySelector('.sum').setAttribute('aria-level', '1');
  window.history.pushState({ reading: true }, '');
  scrollTo(0, 0);
  $('back').focus({ preventScroll: true });
}

function hideDetail() {
  app.classList.remove('reading');
  document.querySelector('.detail').removeAttribute('role');
  ['role', 'aria-level'].forEach(name => document.querySelector('.sum').removeAttribute(name));
  scrollTo(0, listAt);
  document.querySelector('.work [aria-pressed="true"][data-key]')?.focus({ preventScroll: true });
}

$('back')?.addEventListener('click', () => window.history.state?.reading ? window.history.back() : hideDetail());
addEventListener('popstate', () => { if (app.classList.contains('reading') && !window.history.state?.reading) hideDetail(); });

$('menu-toggle')?.addEventListener('click', () => {
  const open = $('menu').classList.toggle('open');
  $('menu-toggle').setAttribute('aria-expanded', open);
});
addEventListener('keydown', event => {
  if (event.key !== 'Escape' || !$('menu')?.classList.contains('open')) return;
  $('menu-toggle').click();
  $('menu-toggle').focus();
});

/** Resolves to true for a guest. The server decides what a guest may do; this is so that nothing else is offered. */
export const guest = showSession();

/** Shows who is signed in, with a way to sign out, when Settle requires a login. */
async function showSession() {
  const menu = document.querySelector('.menu');
  if (!menu) return false; // the sign-in page has no menu, and must not ask who is signed in
  let session;
  try { session = await api('/session'); } catch { return false; }
  if (!session.loginRequired) return false;
  // The name on an action is the login's, so there is nothing to type.
  const name = $('operator');
  if (name) {
    name.value = session.user;
    name.readOnly = true;
    name.dispatchEvent(new Event('input', { bubbles: true }));
  }
  const box = el('div', 'session');
  // A customer looks around like a guest, and has a page of their own to go back to.
  const nobody = session.guest && !session.customer;
  box.append(el('span', null, nobody ? 'Looking around as a guest' : session.customer ? 'Looking around as a customer' : 'Signed in as ' + session.user));
  if (session.customer) {
    const mine = el('a', 'link', 'My account');
    mine.href = '/account/index.html';
    box.append(mine);
  }
  const out = el('button', 'link', nobody ? 'Sign in' : 'Sign out');
  out.type = 'button';
  out.addEventListener('click', async () => {
    leaving = true;
    await fetch('/logout', { method: 'POST', headers: securityHeaders('POST') });
    location.href = '/console/login.html' + (nobody ? '' : '?signed-out');
  });
  box.append(out);
  menu.querySelector('p')?.before(box);
  return session.guest;
}
