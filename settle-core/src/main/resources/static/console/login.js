import { $, securityHeaders } from './common.js';

const EXPIRED = 'The page expired. Reload it and try again.';

const params = new URLSearchParams(location.search);
if (params.has('error')) show('That user name and password did not match.');
if (params.has('signed-out')) show('You are signed out.', true);

function show(text, calm = false) {
  const notice = $('notice');
  notice.textContent = text;
  notice.style.background = calm ? 'var(--teal)' : '';
  notice.hidden = false;
}

$('login').addEventListener('submit', async event => {
  event.preventDefault();
  const body = new URLSearchParams({ username: $('username').value, password: $('password').value });
  let response;
  try {
    response = await fetch('/login', {
      method: 'POST',
      headers: { ...securityHeaders('POST'), 'Content-Type': 'application/x-www-form-urlencoded' },
      body,
    });
  } catch {
    show('Settle does not answer. Is it running?');
    return;
  }
  if (!response.ok || response.url.includes('error')) {
    show(response.status === 403 ? EXPIRED
      : response.status === 429 ? `Too many failed attempts. Try again in ${response.headers.get('Retry-After')} s.` : 'That user name and password did not match.');
    return;
  }
  location.href = response.url.includes('/console/') ? response.url : '/console/desk.html';
});

/** Only offered where Settle lets guests in. */
fetch('/login/options', { headers: securityHeaders() }).then(r => r.json()).then(options => { $('guest').hidden = !options.guest; }).catch(() => {});

$('enter').addEventListener('click', async () => {
  try {
    const response = await fetch('/login/guest', { method: 'POST', headers: securityHeaders('POST') });
    if (response.ok) location.href = '/console/desk.html';
    else show(response.status === 429 ? 'Too many guests are looking around. Try again in a minute.' : EXPIRED);
  } catch {
    show('Settle does not answer. Is it running?');
  }
});
