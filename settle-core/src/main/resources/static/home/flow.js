// The moving picture on the homepage. It runs in the browser alone and never asks Settle for anything.

const MOST = 560, MOST_SMALL = 260; // payments drawn at once; fewer on a phone
const NAMES = { A: 'SIMA', B: 'SIMB', S: 'Settle' };
const FONT = "'Schibsted Grotesk', sans-serif";

/**
 * Payments fall from the card into Settle and on to one of two banks. What happens to each one:
 *
 *   in -> out -> done     paid
 *   in -> hold -> out     Settle was down; the payment waits around it
 *   out -> wait -> done   the bank was down; the payment waits around it
 *   in -> no              a further copy of a payment that Settle already has
 */
export class Flow {
  down = { A: false, B: false, S: false };
  paused = false;
  cleared = 0;
  waiting = 0;

  #payments = [];
  #auto = true; // the demo runs until the visitor does something
  #clock = 0;
  #visible = true;
  #due = 0;
  #sinceNews = 0;
  #spin = 0;
  #most = 0; // waiting at one place, at most
  #mouse = { x: 0, y: 0 };
  #lean = { x: 0, y: 0 };
  #glows = {};
  #frame;
  #last;
  #still = matchMedia('(prefers-reduced-motion: reduce)');

  /** `changed` is called when something the page shows in words or numbers is different. */
  constructor(canvas, card, changed) {
    this.canvas = canvas;
    this.card = card;
    this.changed = changed;
    this.g = canvas.getContext('2d');
    this.#size();
    for (let i = 0; i < 200; i++) this.#step(1 / 60); // starts with payments on their way
    this.#still.addEventListener('change', () => this.#wake());
    document.addEventListener('visibilitychange', () => this.#wake());
    new ResizeObserver(() => { this.#size(); this.#draw(); }).observe(canvas);
    new IntersectionObserver(seen => { this.#visible = seen.at(-1).isIntersecting; this.#wake(); }).observe(canvas);
    document.fonts.ready.then(() => this.#draw());
    this.#picture();
    this.#wake();
  }

  /** Stops or revives a bank ('A', 'B') or Settle ('S'), by the visitor's hand. */
  flip(node) {
    this.#auto = false;
    this.#set(node, !this.down[node]);
  }

  /** Sends five copies of one payment, which the visitor wants to see, so a paused picture goes on. */
  sendCopies() {
    this.#auto = false;
    const bank = this.down.A && !this.down.B ? 'B' : 'A';
    for (let copy = 0; copy < 5; copy++) {
      this.#payments.push({ state: 'in', t: 0.1 - copy * 0.07, bank, speed: 0.5, offset: 0, r: 4, copy, x: -40, y: 0 });
    }
    if (this.paused) this.pause(false);
    this.#picture(156); // when the copies have just met Settle
  }

  pause(paused) {
    this.paused = paused;
    this.#wake();
    this.changed();
  }

  /** The bank or Settle under the mouse, if any. */
  at(event) {
    const box = this.canvas.getBoundingClientRect();
    const x = event.clientX - box.left, y = event.clientY - box.top;
    return ['A', 'B', 'S'].find(node => Math.hypot(this[node].x - x, this[node].y - y) < 52);
  }

  /** Where the mouse is, each from -0.5 to 0.5. The card leans towards it. */
  lean(x, y) {
    this.#mouse = { x, y };
  }

  #set(node, down) {
    this.down = { ...this.down, [node]: down };
    this.#picture();
    this.#draw();
    this.changed();
  }

  #size() {
    const scale = Math.min(devicePixelRatio || 1, 2), w = this.canvas.clientWidth, h = this.canvas.clientHeight;
    const width = Math.round(w * scale), height = Math.round(h * scale);
    if (this.canvas.width !== width || this.canvas.height !== height) {
      this.canvas.width = width;
      this.canvas.height = height;
    }
    this.w = w;
    this.h = h;
    this.scale = scale;
    this.small = w < 460;
    this.C = { x: w * 0.5, y: h * 0.23 }; // the card
    this.S = { x: w * 0.5, y: h * 0.575 };
    this.A = { x: w * (this.small ? 0.22 : 0.2), y: h * 0.83 };
    this.B = { x: w * (this.small ? 0.78 : 0.8), y: h * 0.83 };
  }

  /** Runs only while somebody can see it and wants it to move. */
  #wake() {
    cancelAnimationFrame(this.#frame);
    if (this.#still.matches || this.paused || !this.#visible || document.hidden) return;
    this.#last = performance.now();
    const loop = now => {
      const dt = Math.min((now - this.#last) / 1000, 0.05);
      this.#last = now;
      this.#step(dt);
      this.#draw();
      this.#sinceNews += dt;
      if (this.#sinceNews > 0.25) this.#count();
      if (this.#auto) this.#demo(dt);
      this.#frame = requestAnimationFrame(loop);
    };
    this.#frame = requestAnimationFrame(loop);
  }

  #demo(dt) {
    const was = this.#clock;
    this.#clock += dt;
    const at = second => was < second && this.#clock >= second;
    if (at(1)) this.#set('A', true);
    if (at(9)) this.#set('A', false);
    if (at(14)) this.#set('B', true);
    if (at(21)) this.#set('B', false);
    if (this.#clock > 25) this.#clock = 0;
  }

  /** With reduced motion there is no movement, only the picture some seconds later. */
  #picture(steps = 240) {
    if (!this.#still.matches) return;
    for (let i = 0; i < steps; i++) this.#step(1 / 60);
    this.#count();
    this.#draw();
  }

  #count() {
    this.#sinceNews = 0;
    this.waiting = this.#payments.filter(p => p.state === 'wait' || p.state === 'hold').length;
    this.changed();
  }

  #curve(a, b, t) {
    const u = 1 - t, m = (b.y - a.y) * 0.6;
    return {
      x: u * u * u * a.x + 3 * u * u * t * a.x + 3 * u * t * t * b.x + t * t * t * b.x,
      y: u * u * u * a.y + 3 * u * u * t * (a.y + m) + 3 * u * t * t * (b.y - m) + t * t * t * b.y,
    };
  }

  /** The n-th seat around a place, arranged like the seeds of a sunflower. */
  #seat(center, n, inner) {
    const reach = this.small ? 74 : 122, r = Math.min(this.small ? 4.6 : 6.8, reach / Math.sqrt(this.#most + inner));
    const angle = n * 2.39996 + this.#spin;
    return { x: center.x + Math.cos(angle) * r * Math.sqrt(n + inner), y: center.y + Math.sin(angle) * r * Math.sqrt(n + inner) };
  }

  #step(dt) {
    if (!this.w) return;
    const down = this.down, seated = { A: 0, B: 0, S: 0 }, waiting = { A: 0, B: 0, S: 0 };
    for (const p of this.#payments) {
      if (p.state === 'hold') waiting.S++;
      else if (p.state === 'wait') waiting[p.bank]++;
    }
    this.#most = Math.max(waiting.A, waiting.B, waiting.S);
    this.#spin += dt * 0.12;
    this.#due += dt * (this.small ? 26 : 46);
    while (this.#due > 1) {
      this.#due -= 1;
      if (this.#payments.length < (this.small ? MOST_SMALL : MOST)) {
        this.#payments.push({ state: 'in', t: 0, bank: Math.random() < 0.5 ? 'A' : 'B', speed: 0.42 + Math.random() * 0.2, offset: Math.random() - 0.5, r: 2 + Math.random() * 2.2, x: -10, y: 0 });
      }
    }
    for (const p of this.#payments) {
      if (p.state === 'in' || p.state === 'out') {
        const out = p.state === 'out';
        p.t += p.speed * dt * (out ? 1.25 : 1);
        const from = out ? this.S : { x: this.C.x + p.offset * Math.min(330, this.w * 0.6), y: this.C.y + 30 };
        const q = this.#curve(from, out ? this[p.bank] : this.S, Math.max(0, Math.min(p.t, 1)));
        p.x = q.x + (out ? Math.sin(Math.min(p.t, 1) * Math.PI) * p.offset * 54 : 0);
        p.y = q.y;
        if (p.t >= 1) {
          if (out) this.#arrive(p);
          else if (down.S) p.state = 'hold';
          else this.#accept(p);
        }
      } else if (p.state === 'wait' || p.state === 'hold') {
        const place = p.state === 'hold' ? 'S' : p.bank;
        const q = this.#seat(this[place], seated[place]++, this.small ? 50 : 42), e = 1 - Math.exp(-dt * 5);
        p.x += (q.x - p.x) * e;
        p.y += (q.y - p.y) * e;
        if (!down[place] && Math.random() < dt * 2.2) {
          if (place === 'S') this.#accept(p);
          else this.#arrive(p);
        }
      } else if (p.state === 'no') {
        p.t += dt * 0.7;
        p.x += Math.cos(p.copy * 1.3 + 1.2) * dt * 170;
        p.y += (Math.sin(p.copy * 1.3 + 1.2) * 90 - 40 + p.t * 260) * dt;
      } else {
        p.t += dt * 1.8;
      }
    }
    this.#payments = this.#payments.filter(p => !((p.state === 'done' || p.state === 'no') && p.t >= 1));
  }

  /** Settle takes a payment. Copies after the first are not sent on. */
  #accept(p) {
    p.state = p.copy > 0 ? 'no' : 'out';
    p.t = 0;
  }

  #arrive(p) {
    if (this.down[p.bank]) {
      p.state = 'wait';
      return;
    }
    p.state = 'done';
    p.t = 0;
    this.cleared++;
  }

  /** A soft dot of one colour, painted once and then copied. */
  #glow(color) {
    if (this.#glows[color]) return this.#glows[color];
    const dot = document.createElement('canvas');
    dot.width = dot.height = 64;
    const g = dot.getContext('2d'), fill = g.createRadialGradient(32, 32, 0, 32, 32, 32);
    fill.addColorStop(0, '#ffffff');
    fill.addColorStop(0.16, color);
    fill.addColorStop(0.3, color + '66');
    fill.addColorStop(1, color + '00');
    g.fillStyle = fill;
    g.fillRect(0, 0, 64, 64);
    return (this.#glows[color] = dot);
  }

  #draw() {
    if (!this.w) return;
    const g = this.g;
    g.setTransform(this.scale, 0, 0, this.scale, 0, 0);
    g.clearRect(0, 0, this.w, this.h);
    for (const bank of [this.A, this.B]) {
      const m = (bank.y - this.S.y) * 0.6;
      for (const [width, color] of [[16, 'rgba(95,227,208,0.10)'], [2, 'rgba(95,227,208,0.45)']]) {
        g.lineWidth = width;
        g.strokeStyle = color;
        g.beginPath();
        g.moveTo(this.S.x, this.S.y);
        g.bezierCurveTo(this.S.x, this.S.y + m, bank.x, bank.y - m, bank.x, bank.y);
        g.stroke();
      }
    }
    for (const p of this.#payments) {
      const held = p.state === 'wait' || p.state === 'hold';
      g.globalAlpha = p.state === 'done' || p.state === 'no' ? 1 - p.t : 1;
      const color = p.state === 'no' ? '#ff5a4a' : held || p.copy === 0 || p.state === 'in' ? '#ffd84d' : '#5fe3d0';
      const r = p.copy >= 0 && p.state !== 'done' ? (this.small ? 20 : 30) : held ? (this.small ? 7 : 10) : p.state === 'done' ? 10 + p.t * 50 : p.r * 3.6;
      g.drawImage(this.#glow(color), p.x - r, p.y - r, r * 2, r * 2);
    }
    g.globalAlpha = 1;
    const r = this.small ? 32 : 43;
    this.#node('S', r + 5);
    this.#node('A', r);
    this.#node('B', r);
    if (!this.#still.matches) this.#tilt();
  }

  #node(node, r) {
    const g = this.g, { x, y } = this[node], dead = this.down[node];
    const halo = g.createRadialGradient(x, y, r * 0.8, x, y, r * 2);
    halo.addColorStop(0, dead ? 'rgba(255,70,50,0.6)' : 'rgba(95,227,208,0.5)');
    halo.addColorStop(1, 'rgba(0,0,0,0)');
    g.fillStyle = halo;
    g.beginPath();
    g.arc(x, y, r * 2, 0, 2 * Math.PI);
    g.fill();
    const ball = g.createRadialGradient(x - r * 0.35, y - r * 0.45, r * 0.05, x, y, r);
    for (const [stop, color] of dead ? [[0, '#ff9a8c'], [0.35, '#d2301f'], [1, '#7c0f08']]
      : [[0, '#ffffff'], [0.3, '#a8f5e8'], [0.78, '#4fd3c1'], [1, '#1c9c8e']]) ball.addColorStop(stop, color);
    g.fillStyle = ball;
    g.beginPath();
    g.arc(x, y, r, 0, 2 * Math.PI);
    g.fill();
    g.fillStyle = dead ? '#ffffff' : '#06312e';
    g.textAlign = 'center';
    g.textBaseline = 'middle';
    g.font = `800 ${this.small ? 13 : 17}px ${FONT}`;
    g.fillText(dead ? 'DOWN' : NAMES[node], x, y + 1);
  }

  #tilt() {
    this.#lean.x += (this.#mouse.x - this.#lean.x) * 0.08;
    this.#lean.y += (this.#mouse.y - this.#lean.y) * 0.08;
    this.card.style.transform = `translateY(${(Math.sin(this.#spin * 9) * 7).toFixed(2)}px) rotateX(${(8 - this.#lean.y * 22).toFixed(2)}deg) rotateY(${(-14 + this.#lean.x * 34).toFixed(2)}deg) rotateZ(-5deg)`;
  }
}

/** One dot for each payment of the published chaos runs (docs/design/chaos-testing.md#results). */
export function drawDots(canvas, count) {
  const scale = Math.min(devicePixelRatio || 1, 2), w = canvas.clientWidth, h = canvas.clientHeight;
  if (!w || canvas.width === Math.round(w * scale)) return;
  canvas.width = Math.round(w * scale);
  canvas.height = Math.round(h * scale);
  const g = canvas.getContext('2d');
  g.scale(scale, scale);
  g.fillStyle = '#06403c';
  const columns = Math.ceil(Math.sqrt(count * w / h)), rows = Math.ceil(count / columns);
  const dx = w / columns, dy = h / rows, r = Math.min(dx, dy) * 0.32;
  g.beginPath();
  for (let i = 0; i < count; i++) {
    const x = (i % columns + 0.5) * dx, y = (Math.floor(i / columns) + 0.5) * dy;
    g.moveTo(x + r, y);
    g.arc(x, y, r, 0, 2 * Math.PI);
  }
  g.fill();
}
