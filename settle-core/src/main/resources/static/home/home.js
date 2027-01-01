// The homepage's buttons, words and numbers. The picture itself is in flow.js.
import { Flow, drawDots } from '/home/flow.js';

const PAYMENTS = 8646; // in the chaos runs with seeds 1001 to 1008
const NAMES = { A: 'SIMA', B: 'SIMB', S: 'Settle' };

const $ = id => document.getElementById(id);
const hero = $('hero'), canvas = $('flow'), status = $('status'), switches = [...document.querySelectorAll('.switch')];
let flow = null; // not there yet when it first asks for the words to be shown
let copiesShown; // timer, while the words about the five copies are shown

flow = new Flow(canvas, $('card'), show);
show();

function show() {
  if (!flow) return;
  const dead = ['A', 'B', 'S'].filter(node => flow.down[node]).map(node => NAMES[node]);
  hero.classList.toggle('down', dead.length > 0);
  switches.forEach(button => button.classList.toggle('down', flow.down[button.dataset.node]));
  $('card').classList.toggle('copies', Boolean(copiesShown));
  write(status, copiesShown ? 'Five copies of one payment. Settle pays once and gives every copy the same answer.'
    : dead.length ? `${list(dead)} ${dead.length > 1 ? 'are' : 'is'} down. The money waits. Nobody is refunded on a guess.`
      : 'Everything is up. Press a button, or click a bank.');
  status.classList.toggle('waits', Boolean(copiesShown) || dead.length > 0);
  write($('cleared'), flow.cleared.toLocaleString('en-US'));
  write($('waiting'), String(flow.waiting));
  write($('pause'), flow.paused ? 'Play' : 'Pause');
}

function write(node, text) {
  if (node.textContent !== text) node.textContent = text;
}

const list = names => names.length < 2 ? names.join() : `${names.slice(0, -1).join(', ')} and ${names.at(-1)}`;

/** From now on a screen reader says what the visitor's own actions did. */
function takeOver() {
  status.setAttribute('aria-live', 'polite');
}

function flip(node) {
  takeOver();
  clearTimeout(copiesShown);
  copiesShown = null;
  flow.flip(node);
}

switches.forEach(button => button.addEventListener('click', () => flip(button.dataset.node)));
canvas.addEventListener('click', event => {
  const node = flow.at(event);
  if (node) flip(node);
});
canvas.addEventListener('mousemove', event => { canvas.style.cursor = flow.at(event) ? 'pointer' : 'default'; });
hero.addEventListener('mousemove', event => {
  const box = hero.getBoundingClientRect();
  flow.lean((event.clientX - box.left) / box.width - 0.5, (event.clientY - box.top) / box.height - 0.5);
});
$('copies').addEventListener('click', () => {
  takeOver();
  clearTimeout(copiesShown);
  copiesShown = setTimeout(() => { copiesShown = null; show(); }, 7000);
  flow.sendCopies();
  show();
});
$('pause').addEventListener('click', () => flow.pause(!flow.paused));

new ResizeObserver(() => drawDots($('dots'), PAYMENTS)).observe($('dots'));

/** Only offered where Settle lets guests in. */
fetch('/login/options').then(r => r.json()).then(options => { $('guest').hidden = !options.guest; }).catch(() => {});
