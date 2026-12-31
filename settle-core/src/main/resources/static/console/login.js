import { $, securityHeaders } from './common.js';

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
    show(response.status === 403 ? 'The page expired. Reload it and try again.'
      : response.status === 429 ? `Too many failed attempts. Try again in ${response.headers.get('Retry-After')} s.` : 'That user name and password did not match.');
    return;
  }
  location.href = response.url.includes('/console/') ? response.url : '/console/desk.html';
});
