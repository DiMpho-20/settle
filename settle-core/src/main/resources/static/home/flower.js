// The flower made of banknotes beside the login form and the sign-up form. It knows how far it should be open and nothing
// else: the page passes numbers, never what somebody typed.

const FONT = "'Schibsted Grotesk', sans-serif";
// From dark to light: two greens, gold, coral, and the green of the leaves.
const TONES = [['#08655d', '#2fb9a8', '#8ff0e1'], ['#3f9c8c', '#a8efe3', '#effffb'], ['#a8730b', '#ffc93a', '#fff0b0'],
  ['#b5402a', '#ff8d6a', '#ffd3bf'], ['#0b4d2f', '#2f9e5b', '#8fe0a6']];
const LEAF = 4;
const RINGS = [[13, 1, 0], [11, 0.82, 1], [9, 0.62, 2], [6, 0.41, 3]]; // how many petals, how long, which tone
const NOTE = 320, NOTE_HEIGHT = 150;
const RING = 2 * Math.PI;

// Where the head is and how big: shares of the picture's width and height. `closed` is its size as a bud.
const LOGIN = { width: 0.47, height: 0.36, closed: 0.72, y: 0.41, sway: 9, lean: 70 };

const between = (low, x, high) => Math.max(low, Math.min(x, high));

export class Flower {
  #grow = 0; // the stem, from 0 to 1
  #open = 0; // the head, from 0 to 1
  #aim = { grow: 1, open: 0.5 };
  #time = 0;
  #mouse = 0;
  #lean = 0;
  #visible = true;
  #flying = [];
  #dust = [];
  #notes = [];
  #frame;
  #last;
  #still = matchMedia('(prefers-reduced-motion: reduce)');

  constructor(canvas, shape = LOGIN) {
    this.shape = shape;
    this.canvas = canvas;
    this.g = canvas.getContext('2d');
    this.#still.addEventListener('change', () => this.#wake());
    document.addEventListener('visibilitychange', () => this.#wake());
    new ResizeObserver(() => { this.#size(); this.#paint(); }).observe(canvas);
    new IntersectionObserver(seen => { this.#visible = seen.at(-1).isIntersecting; this.#wake(); }).observe(canvas);
    document.fonts.ready.then(() => { this.#notes = []; this.#paint(); }); // the notes have writing on them
    this.#size();
    this.#wake();
  }

  /** How far the stem has grown and the head has opened, each from 0 to 1. It gets there by itself. */
  aim(grow, open) {
    this.#aim = { grow, open };
    if (this.#still.matches) this.#wake();
  }

  /** Where the mouse is, from -0.5 to 0.5. The flower bends towards it. */
  lean(x) {
    this.#mouse = x;
  }

  /** Throws some notes into the air. */
  scatter() {
    if (this.#still.matches || !this.w) return;
    const head = this.#head();
    for (let i = 0; i < 26 && this.#flying.length < 80; i++) {
      const angle = Math.random() * RING, speed = 160 + Math.random() * 330;
      this.#flying.push({ x: head.x, y: head.y, vx: Math.cos(angle) * speed, vy: Math.sin(angle) * speed - 130,
        angle, turn: (Math.random() - 0.5) * 6, tone: i % 4, size: 0.5 + Math.random() * 0.35, t: 0 });
    }
  }

  #head() {
    const shape = this.shape, y = this.h * shape.y;
    return {
      r: Math.min(this.w * shape.width, this.h * shape.height) * (shape.closed + (1 - shape.closed) * this.#open),
      x: this.w / 2 + Math.sin(this.#time * 0.8) * shape.sway + this.#lean * shape.lean,
      y: this.h - (this.h - y) * this.#grow,
    };
  }

  #size() {
    const scale = Math.min(devicePixelRatio || 1, 2);
    this.scale = scale;
    this.w = this.canvas.clientWidth;
    this.h = this.canvas.clientHeight;
    this.most = this.w < 460 ? 30 : 70; // specks of dust
    const width = Math.round(this.w * scale), height = Math.round(this.h * scale);
    if (this.canvas.width !== width || this.canvas.height !== height) {
      this.canvas.width = width;
      this.canvas.height = height;
    }
  }

  /** Runs only while somebody can see it. With reduced motion it shows the result at once. */
  #wake() {
    cancelAnimationFrame(this.#frame);
    if (this.#still.matches) {
      this.#grow = this.#aim.grow;
      this.#open = this.#aim.open;
      this.#dust = [];
      this.#flying = [];
      this.#paint();
      return;
    }
    if (!this.#visible || document.hidden) return;
    this.#last = performance.now();
    const loop = now => {
      const dt = Math.min((now - this.#last) / 1000, 0.05);
      this.#last = now;
      this.#move(dt);
      this.#paint();
      this.#frame = requestAnimationFrame(loop);
    };
    this.#frame = requestAnimationFrame(loop);
  }

  #move(dt) {
    this.#time += dt;
    this.#grow += (this.#aim.grow - this.#grow) * (1 - Math.exp(-dt * 2.6));
    if (this.#grow > this.#aim.grow * 0.7) this.#open += (this.#aim.open - this.#open) * (1 - Math.exp(-dt * 1.9));
    this.#lean += (this.#mouse - this.#lean) * 0.05;
    const head = this.#head();
    if (Math.random() < dt * 16 * this.#open && this.#dust.length < this.most) {
      const angle = Math.random() * RING;
      this.#dust.push({ x: head.x + Math.cos(angle) * head.r * 0.7, y: head.y + Math.sin(angle) * head.r * 0.5,
        speed: 18 + Math.random() * 34, sway: Math.random() * 6, r: 5 + Math.random() * 9, t: 0 });
    }
    for (const p of this.#dust) {
      p.t += dt * 0.3;
      p.y -= p.speed * dt;
      p.x += Math.sin(this.#time * 1.4 + p.sway) * 16 * dt;
    }
    this.#dust = this.#dust.filter(p => p.t < 1);
    for (const f of this.#flying) {
      f.t += dt * 0.38;
      f.vy += 70 * dt;
      f.vx *= 1 - dt * 0.7;
      f.vy *= 1 - dt * 0.7;
      f.x += (f.vx + Math.sin(this.#time * 3 + f.angle) * 30) * dt;
      f.y += f.vy * dt;
      f.angle += f.turn * dt;
    }
    this.#flying = this.#flying.filter(f => f.t < 1);
  }

  /** A banknote, painted once for each tone and then copied. */
  #note(tone) {
    if (this.#notes[tone]) return this.#notes[tone];
    const note = document.createElement('canvas'), L = NOTE, B = NOTE_HEIGHT;
    note.width = L + 40;
    note.height = B + 40;
    const g = note.getContext('2d');
    g.translate(20, 20);
    const shape = i => {
      g.beginPath();
      g.moveTo(i + 10, i);
      g.quadraticCurveTo(L * 0.5, i - 9 + i * 0.3, L - i - 14, i);
      g.quadraticCurveTo(L - i, i, L - i, i + 14);
      g.quadraticCurveTo(L - i + 7, B / 2, L - i, B - i - 14);
      g.quadraticCurveTo(L - i, B - i, L - i - 14, B - i);
      g.quadraticCurveTo(L * 0.5, B - i + 9 - i * 0.3, i + 10, B - i);
      g.quadraticCurveTo(i, B - i, i, B - i - 10);
      g.lineTo(i, i + 10);
      g.quadraticCurveTo(i, i, i + 10, i);
      g.closePath();
    };
    g.shadowColor = 'rgba(0,20,18,0.55)';
    g.shadowBlur = 16;
    const fill = g.createLinearGradient(0, 0, L, 0);
    TONES[tone].forEach((color, i) => fill.addColorStop(i / 2, color));
    g.fillStyle = fill;
    shape(0);
    g.fill();
    g.shadowBlur = 0;
    g.strokeStyle = 'rgba(3,31,29,0.5)';
    g.lineWidth = 2.5;
    shape(12);
    g.stroke();
    g.lineWidth = 1.5;
    g.strokeStyle = 'rgba(3,31,29,0.28)';
    for (let i = 0; i < 9; i++) {
      g.beginPath();
      g.ellipse(L * 0.5, B / 2, 22 + i * 7, 40, i * 0.35, 0, RING);
      g.stroke();
    }
    g.fillStyle = 'rgba(255,255,255,0.5)';
    g.beginPath();
    g.arc(L * 0.5, B / 2, 30, 0, RING);
    g.fill();
    g.fillStyle = '#052b28';
    g.textAlign = 'center';
    g.textBaseline = 'middle';
    g.font = `800 32px ${FONT}`;
    g.fillText('S', L * 0.5, B / 2 + 2);
    g.save();
    g.translate(L - 50, B / 2);
    g.rotate(Math.PI / 2);
    g.font = `800 38px ${FONT}`;
    g.fillText('R250', 0, 0);
    g.restore();
    return (this.#notes[tone] = note);
  }

  #petal(x, y, angle, length, tone, squash) {
    const g = this.g;
    g.save();
    g.translate(x, y);
    g.rotate(angle);
    g.scale(length / NOTE, length / NOTE * squash);
    g.drawImage(this.#note(tone), -20, -95);
    g.restore();
  }

  #speck() {
    if (this.speck) return this.speck;
    const speck = document.createElement('canvas');
    speck.width = speck.height = 48;
    const g = speck.getContext('2d'), fill = g.createRadialGradient(24, 24, 0, 24, 24, 24);
    fill.addColorStop(0, '#ffffff');
    fill.addColorStop(0.2, '#ffd84d');
    fill.addColorStop(1, '#ffd84d00');
    g.fillStyle = fill;
    g.fillRect(0, 0, 48, 48);
    return (this.speck = speck);
  }

  #paint() {
    if (!this.w) return;
    const g = this.g, time = this.#time, open = this.#open, head = this.#head();
    g.setTransform(this.scale, 0, 0, this.scale, 0, 0);
    g.clearRect(0, 0, this.w, this.h);
    const halo = g.createRadialGradient(head.x, head.y, 0, head.x, head.y, Math.min(head.r * 1.7, this.w * 0.44));
    halo.addColorStop(0, `rgba(255,216,77,${(0.18 + open * 0.34).toFixed(3)})`);
    halo.addColorStop(1, 'rgba(255,216,77,0)');
    g.fillStyle = halo;
    g.fillRect(0, 0, this.w, this.h);
    this.#stem(head);
    RINGS.forEach(([count, length, tone], ring) => {
      const e = between(0, open * 1.45 - ring * 0.13, 1), spread = e * e * (3 - 2 * e);
      for (let j = 0; j < count; j++) {
        const i = j % 2 ? count - 1 - (j >> 1) : j >> 1, u = (i + 0.5) / count - 0.5; // from the outside in
        const angle = -Math.PI / 2 + u * 0.75 * (1 - spread) + u * RING * spread + spread * (ring * 0.33 + Math.sin(time * 0.5) * 0.06) + Math.sin(time * 1.3 + i * 1.7 + ring) * 0.022;
        this.#petal(head.x, head.y, angle, head.r * length * (0.52 + 0.48 * spread), tone, 0.62 + 0.38 * spread);
      }
    });
    this.#coin(head);
    for (const p of this.#dust) {
      g.globalAlpha = Math.sin(p.t * Math.PI);
      g.drawImage(this.#speck(), p.x - p.r, p.y - p.r, p.r * 2, p.r * 2);
    }
    for (const f of this.#flying) {
      g.globalAlpha = Math.min(1, (1 - f.t) * 2);
      g.save();
      g.translate(f.x, f.y);
      g.rotate(f.angle);
      g.scale(f.size * 0.42, f.size * 0.42 * Math.cos(time * 4 + f.angle));
      g.drawImage(this.#note(f.tone), -180, -95);
      g.restore();
    }
    g.globalAlpha = 1;
  }

  #stem(head) {
    const g = this.g, bx = this.w / 2, by = this.h + 10, cx = bx - (head.x - bx) * 0.6 - 26, cy = (by + head.y) / 2;
    for (const [width, color] of [[13, '#0a5a3a'], [7, '#25a065'], [2, '#a6f0bf']]) {
      const shine = width < 3 ? 3 : 0;
      g.strokeStyle = color;
      g.lineWidth = width;
      g.lineCap = 'round';
      g.beginPath();
      g.moveTo(bx - shine, by);
      g.quadraticCurveTo(cx - shine, cy, head.x, head.y);
      g.stroke();
    }
    const grown = between(0, (this.#grow - 0.25) * 2, 1), sway = Math.sin(this.#time * 1.1) * 0.05;
    for (const [t, angle, size] of [[0.3, -0.5, 1], [0.44, Math.PI + 0.45, 0.9], [0.62, -0.7, 0.66]]) {
      const u = 1 - t;
      this.#petal(u * u * bx + 2 * t * u * cx + t * t * head.x, u * u * by + 2 * t * u * cy + t * t * head.y,
        angle + sway, head.r * 0.82 * size * grown, LEAF, 0.8);
    }
  }

  #coin(head) {
    const g = this.g, r = head.r * 0.17 * between(0, this.#open * 2 - 0.35, 1);
    if (r <= 1) return;
    const fill = g.createRadialGradient(head.x - r * 0.3, head.y - r * 0.4, r * 0.1, head.x, head.y, r);
    fill.addColorStop(0, '#fffbe0');
    fill.addColorStop(0.5, '#ffd84d');
    fill.addColorStop(1, '#b57b0a');
    g.fillStyle = fill;
    g.beginPath();
    g.arc(head.x, head.y, r, 0, RING);
    g.fill();
    g.strokeStyle = '#8a6508';
    g.lineWidth = 2;
    g.beginPath();
    g.arc(head.x, head.y, r * 0.8, 0, RING);
    g.stroke();
    g.fillStyle = '#3a2c00';
    g.textAlign = 'center';
    g.textBaseline = 'middle';
    g.font = `800 ${Math.round(r)}px ${FONT}`;
    g.fillText('R', head.x, head.y + 2);
  }
}
