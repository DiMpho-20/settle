// Shared by the desk and the lab. Text from the API is only ever set as textContent.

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
    throw new Error('Settle does not answer. Is it running?');
  }
  if (response.status === 401 && !path.startsWith('/participants/')) {
    location.href = '/console/login.html';
    throw new Error('Please sign in again.');
  }
  const text = await response.text();
  if (!response.ok) {
    let detail;
    try { detail = JSON.parse(text).detail; } catch { /* not a problem document */ }
    throw new Error(detail || `Settle answered ${response.status}`);
  }
  return text ? JSON.parse(text) : null;
}

/** Formats a decimal string without ever turning money into a floating-point number. */
export function money(amount, currency) {
  const [whole, cents] = amount.split('.');
  const grouped = whole.replace(/\B(?=(\d{3})+$)/g, '\u00a0');
  return (currency === 'ZAR' ? 'R' : currency + ' ') + grouped + (cents ? '.' + cents : '');
}

export const clock = iso => new Date(iso).toLocaleTimeString('en-GB');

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

export function notice(message) {
  $('notice').textContent = message || '';
  $('notice').hidden = !message;
}

/** Shows who is signed in, with a way to sign out, when Settle requires a login. */
async function showSession() {
  const menu = document.querySelector('.menu');
  if (!menu) return; // the sign-in page has no menu, and must not ask who is signed in
  let session;
  try { session = await api('/session'); } catch { return; }
  if (!session.loginRequired) return;
  const box = el('div', 'session');
  box.append(el('span', null, 'Signed in as ' + session.user));
  const out = el('button', 'link', 'Sign out');
  out.type = 'button';
  out.addEventListener('click', async () => {
    await fetch('/logout', { method: 'POST', headers: securityHeaders('POST') });
    location.href = '/console/login.html?signed-out';
  });
  box.append(out);
  menu.querySelector('p')?.before(box);
}
showSession();
