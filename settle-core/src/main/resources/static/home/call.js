// How the sign-up page and the customer's page talk to Settle.

const cookie = name => document.cookie.split('; ').find(part => part.startsWith(`${name}=`))?.slice(name.length + 1);

/**
 * Sends a request and gives back the answer, also when it is a refusal. `status` is 0 if there was no
 * answer at all, and then nobody knows whether the request arrived.
 */
export async function call(path, method = 'GET', body, headers = {}) {
  try {
    const response = await fetch(path, {
      method,
      headers: {
        'X-Requested-With': 'fetch', // a plain 401 instead of the login page
        ...(method === 'GET' ? {} : { 'X-XSRF-TOKEN': decodeURIComponent(cookie('XSRF-TOKEN') ?? ''), 'Content-Type': 'application/json' }),
        ...headers,
      },
      body: body && JSON.stringify(body),
    });
    const text = await response.text();
    let answer = null;
    try { answer = text ? JSON.parse(text) : null; } catch { /* not from Settle itself */ }
    return { ok: response.ok, status: response.status, body: answer, retryAfter: Number(response.headers.get('Retry-After')) };
  } catch {
    return { ok: false, status: 0, body: null, retryAfter: 0 };
  }
}

/** Logs a customer in, as the login page does. False if that did not work, for whatever reason. */
export async function logIn(username, password) {
  try {
    const response = await fetch('/login', {
      method: 'POST',
      headers: { 'X-Requested-With': 'fetch', 'X-XSRF-TOKEN': decodeURIComponent(cookie('XSRF-TOKEN') ?? '') },
      body: new URLSearchParams({ username, password }),
    });
    return response.ok && new URL(response.url).pathname.startsWith('/account/');
  } catch {
    return false;
  }
}
