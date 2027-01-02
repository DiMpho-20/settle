// The sign-up page. The plant grows with the form and blooms only when Settle has opened the account.
import { call, logIn } from '/home/call.js';
import { Flower } from '/home/flower.js';

const $ = id => document.getElementById(id);
const FIELDS = ['firstName', 'email', 'password'];
const still = matchMedia('(prefers-reduced-motion: reduce)');
const flower = new Flower($('flower'), { width: 0.36, height: 0.245, closed: 0.66, y: 0.665, sway: 7, lean: 50 });
let done = false, x = 0, y = 0;

/** From here on only the lengths are used, except for the first name, which is written on the card. */
function grow() {
  const name = $('firstName').value.trim();
  const full = (Math.min(1, name.length / 3) + Math.min(1, $('email').value.length / 10) + Math.min(1, $('password').value.length / 12)) / 3;
  flower.aim(done ? 1 : 0.66 + 0.28 * full, done ? 1 : 0.12 + 0.34 * full);
  $('who').textContent = name || 'Your name';
}

function tilt() {
  $('card').style.transform = `rotateX(${(7 - y * 22).toFixed(1)}deg) rotateY(${((done ? 360 : 0) - 12 + x * 32).toFixed(1)}deg) rotateZ(-4deg)`;
}

grow();
$('form').addEventListener('input', event => {
  event.target.removeAttribute('aria-invalid');
  grow();
});
$('flower').addEventListener('click', () => flower.scatter());
document.addEventListener('mousemove', event => {
  if (still.matches) return;
  x = event.clientX / innerWidth - 0.5;
  y = event.clientY / innerHeight - 0.5;
  flower.lean(x);
  tilt();
});

$('reveal').addEventListener('click', () => {
  const hidden = $('password').type === 'password';
  $('password').type = hidden ? 'text' : 'password';
  $('reveal').textContent = hidden ? 'Hide' : 'Show';
  $('reveal').setAttribute('aria-label', hidden ? 'Hide password' : 'Show password');
});

function complain(text, field) {
  $('notice').textContent = text;
  $('notice').hidden = false;
  if (field && $(field)) {
    $(field).setAttribute('aria-invalid', 'true');
    $(field).focus();
  } else {
    $('notice').scrollIntoView({ block: 'nearest' });
  }
}

/** Settle checks again. This only saves the visitor the wait. */
function mistake() {
  if (!$('firstName').value.trim()) return ['Enter your first name.', 'firstName'];
  if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test($('email').value.trim())) return ['Enter an email address, such as name@example.com.', 'email'];
  const length = [...$('password').value].length;
  if (length < 12) return [length ? `That password has ${length} ${length === 1 ? 'character' : 'characters'}. Use at least 12.` : 'Choose a password with at least 12 characters.', 'password'];
  return null;
}

$('form').addEventListener('submit', async event => {
  event.preventDefault();
  if ($('create').disabled) return;
  $('notice').hidden = true;
  const wrong = mistake();
  if (wrong) return complain(...wrong);
  $('create').disabled = true;
  $('create').textContent = 'Opening your account';
  const answer = await call('/sign-up', 'POST', Object.fromEntries(FIELDS.map(id => [id, $(id).value])));
  const inside = answer.ok && await logIn($('email').value.trim(), $('password').value);
  $('create').disabled = false;
  $('create').textContent = 'Create account';
  if (answer.ok) return bloom(inside);
  if (answer.status === 0) return complain('No answer from Settle. Check your connection and press the button again. You will not get two accounts.');
  if (answer.status === 422) return complain(answer.body.detail, answer.body.field);
  if (answer.status === 429) return complain(`Too many sign-ups for now. Try again in ${wait(answer.retryAfter)}.`);
  if (answer.status === 403) return complain('The page expired. Reload it and try again.');
  if (answer.status === 404) return closed();
  complain('Settle could not open your account just now. Try again in a moment.');
});

const wait = seconds => seconds > 90 ? `${Math.ceil(seconds / 60)} minutes` : `${seconds || 60} seconds`;

function bloom(inside) {
  done = true;
  if (!inside) {
    // No answer, or the address was known with another password. Settle does not say which.
    $('next').textContent = 'Your account is ready. Log in to make your first payment.';
    $('go').textContent = 'Log in';
    $('go').href = '/console/login.html';
    $('before').hidden = false;
  }
  $('password').value = '';
  $('blooming').textContent = `It’s blooming, ${$('firstName').value.trim()}.`;
  $('pill').textContent = 'Open';
  $('form').hidden = true;
  $('done').hidden = false;
  $('blooming').focus();
  $('card').classList.add('open');
  tilt();
  grow();
  flower.scatter();
  setTimeout(() => flower.scatter(), 700);
}

function closed(login = true) {
  $('why').textContent = login ? 'Settle takes no new customers at the moment.'
    : 'This copy of Settle runs without a login, so there are no accounts to open. Start it with compose.login.yaml to try sign-up.';
  $('form').hidden = true;
  $('closed').hidden = false;
}

call('/login/options').then(({ body }) => { if (body && !body.signUp) closed(body.login); });
