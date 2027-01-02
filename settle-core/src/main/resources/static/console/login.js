import { $, securityHeaders } from './common.js';
import { Flower } from '/home/flower.js';

const EXPIRED = 'The page expired. Reload it and try again.';

const params = new URLSearchParams(location.search);
if (params.has('error')) show('That name and password did not match.');
if (params.has('signed-out')) show('You are signed out.', true);
if (params.has('deleted')) show('Your account is deleted. Settle has forgotten your name and email.', true);

function show(text, calm = false) {
  const notice = $('notice');
  notice.textContent = text;
  notice.classList.toggle('calm', calm);
  notice.hidden = false;
}

// The flower is told how long the two entries are. What they say stays in the form.
const flower = new Flower($('flower'));
const grow = () => flower.aim(1, 0.5 + 0.22 * Math.min(1, $('username').value.length / 12) + 0.28 * Math.min(1, $('password').value.length / 10));
grow();
$('login').addEventListener('input', grow);
$('flower').addEventListener('click', () => flower.scatter());
document.addEventListener('mousemove', event => flower.lean(event.clientX / innerWidth - 0.5));

$('reveal').addEventListener('click', () => {
  const hidden = $('password').type === 'password';
  $('password').type = hidden ? 'text' : 'password';
  $('reveal').textContent = hidden ? 'Hide' : 'Show';
  $('reveal').setAttribute('aria-label', hidden ? 'Hide password' : 'Show password');
});

$('login').addEventListener('submit', async event => {
  event.preventDefault();
  const empty = ['username', 'password'].find(id => !$(id).value);
  if (empty) {
    show(empty === 'username' ? 'Enter your email or user name.' : 'Enter your password.');
    $(empty).focus();
    return;
  }
  flower.scatter();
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
      : response.status === 429 ? `Too many failed attempts. Try again in ${response.headers.get('Retry-After')} s.` : 'That name and password did not match.');
    return;
  }
  // An operator goes to the overview or the page they asked for, a customer to their own account.
  location.href = /\/(console|account)\//.test(response.url) ? response.url : '/console/overview.html';
});

/** Guests are only offered where Settle lets them in, and the form only where there is a login. */
fetch('/login/options', { headers: securityHeaders() }).then(r => r.json()).then(options => {
  $('guest').hidden = !options.guest;
  $('login').hidden = !options.login;
  $('open').hidden = options.login;
}).catch(() => {});

$('enter').addEventListener('click', async () => {
  try {
    const response = await fetch('/login/guest', { method: 'POST', headers: securityHeaders('POST') });
    if (response.ok) location.href = response.headers.get('Location') ?? '/console/overview.html';
    else show(response.status === 429 ? 'Too many guests are looking around. Try again in a minute.' : EXPIRED);
  } catch {
    show('Settle does not answer. Is it running?');
  }
});
