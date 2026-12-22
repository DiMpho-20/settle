// Shared by the desk and the lab. Text from the API is only ever set as textContent.

export const $ = id => document.getElementById(id);

export function el(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text != null) node.textContent = text;
  return node;
}

/** Calls the API. Rejects with the problem's detail, in words a person can act on. */
export async function api(path, method = 'GET', body, headers = {}) {
  let response;
  try {
    response = await fetch(path, {
      method,
      headers: body ? { 'Content-Type': 'application/json', ...headers } : headers,
      body: body && JSON.stringify(body),
    });
  } catch {
    throw new Error('Settle does not answer. Is it running?');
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
