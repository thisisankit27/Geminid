/*
 * Geminid Meteor Hunter website: one sky behind the whole page.
 * Scrolling is the night passing: the stars turn about the celestial pole, Geminids streak out of the
 * radiant near Castor and Pollux, the city glow fades and dawn rises at the download section.
 * Only transforms and canvas; everything pauses when the tab is hidden; reduced motion gets a still sky.
 */
(() => {
  "use strict";

  const root = document.documentElement;
  const reduceMotion = window.matchMedia("(prefers-reduced-motion: reduce)");
  const finePointer = window.matchMedia("(pointer: fine)");
  const $ = (s, el = document) => el.querySelector(s);
  const $$ = (s, el = document) => Array.from(el.querySelectorAll(s));

  // ------------------------------------------------------------------ small UI
  const topbar = $(".topbar");
  const nav = $(".nav");
  const toggle = $(".nav__toggle");
  if (toggle && nav) {
    toggle.addEventListener("click", () => {
      const open = !nav.classList.contains("is-open");
      nav.classList.toggle("is-open", open);
      toggle.setAttribute("aria-expanded", String(open));
      toggle.textContent = open ? "Close" : "Menu";
    });
    $$(".nav__links a").forEach((a) =>
      a.addEventListener("click", () => {
        nav.classList.remove("is-open");
        toggle.setAttribute("aria-expanded", "false");
        toggle.textContent = "Menu";
      })
    );
    document.addEventListener("keydown", (e) => {
      if (e.key === "Escape" && nav.classList.contains("is-open")) {
        nav.classList.remove("is-open");
        toggle.setAttribute("aria-expanded", "false");
        toggle.textContent = "Menu";
        toggle.focus();
      }
    });
  }

  // Download details come from the deploy pipeline (downloads/latest.json); the HTML has fallbacks.
  fetch("downloads/latest.json", { cache: "no-cache" })
    .then((r) => (r.ok ? r.json() : Promise.reject(r.status)))
    .then((info) => {
      const mb = info.bytes ? `${(info.bytes / 1048576).toFixed(1)} MB` : null;
      $$('[data-dl="version"]').forEach((el) => info.version && (el.textContent = info.version));
      $$('[data-dl="size"]').forEach((el) => mb && (el.textContent = mb));
      $$('[data-dl="sha256"]').forEach((el) => info.sha256 && (el.textContent = info.sha256));
      $$("[data-dl-link]").forEach((a) => info.file && a.setAttribute("download", info.file));
    })
    .catch(() => {});

  // ------------------------------------------------------------------ sky
  const starsCanvas = $(".sky__stars");
  const meteorCanvas = $(".sky__meteors");
  if (!starsCanvas || !meteorCanvas) return;
  const sctx = starsCanvas.getContext("2d");
  const mctx = meteorCanvas.getContext("2d");

  const hero = $(".hero");
  const heroCopy = $(".hero__copy");
  const city = $(".horizon__city");
  const terrace = $(".horizon__terrace");
  const labels = {
    castor: $(".radiant__label--castor"),
    pollux: $(".radiant__label--pollux"),
  };
  const depthEls = $$(".screen[data-depth], .locked__phone");

  let W = 0, H = 0, dpr = 1;
  let pole = { x: 0, y: 0 };
  let field = null;          // pre-rendered far stars + Milky Way (rotated as one image)
  let fieldSize = 0;
  let bright = [];           // individually drawn stars that twinkle
  let gemini = [];           // constellation stars, sky coordinates relative to the pole
  let geminiLines = [];
  let theta = 0;             // current sky rotation (radians)
  let scrollY = 0;
  let progress = 0;
  let pointer = { x: 0, y: 0, tx: 0, ty: 0 };
  const meteors = [];
  let nextMeteorAt = 0;

  const rand = (a, b) => a + Math.random() * (b - a);
  // Skewed magnitudes: many faint stars, few bright ones.
  const mag = () => Math.pow(Math.random(), 3.2);

  function starColor(t) {
    // t in [0,1]: cool blue-white through warm white to faint orange.
    if (t < 0.18) return [196, 214, 255];
    if (t < 0.8) return [246, 242, 232];
    if (t < 0.94) return [255, 226, 186];
    return [255, 196, 150];
  }

  function buildSky() {
    dpr = Math.min(window.devicePixelRatio || 1, 2);
    W = window.innerWidth;
    H = window.innerHeight;
    for (const c of [starsCanvas, meteorCanvas]) {
      c.width = Math.round(W * dpr);
      c.height = Math.round(H * dpr);
    }
    sctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    mctx.setTransform(dpr, 0, 0, dpr, 0, 0);

    // The celestial pole sits above the top-left of the screen, so the sky sweeps across it.
    pole = { x: W * 0.08, y: -H * 0.55 };
    // The image must cover the viewport at any rotation around the pole.
    const far = Math.hypot(Math.max(pole.x, W - pole.x), H - pole.y);
    fieldSize = Math.ceil(far * 2);

    field = document.createElement("canvas");
    const fs = Math.ceil(fieldSize * Math.min(dpr, 1.5));
    field.width = fs;
    field.height = fs;
    const f = field.getContext("2d");
    const k = fs / fieldSize;
    f.scale(k, k);
    const c = fieldSize / 2;

    // Milky Way: a soft band of overlapping glows, then extra stars concentrated along it.
    const bandAngle = -0.62;
    const bandOffset = far * 0.42;
    const bx = Math.cos(bandAngle), by = Math.sin(bandAngle);
    const nx = -by, ny = bx;
    f.globalCompositeOperation = "lighter";
    for (let i = 0; i < 70; i++) {
      const t = rand(-1, 1) * far;
      const o = bandOffset + rand(-1, 1) * far * 0.07;
      const x = c + bx * t + nx * o;
      const y = c + by * t + ny * o;
      const r = rand(far * 0.05, far * 0.13);
      const g = f.createRadialGradient(x, y, 0, x, y, r);
      const warm = Math.random() < 0.5;
      g.addColorStop(0, warm ? "rgba(170,150,190,0.06)" : "rgba(130,150,210,0.06)");
      g.addColorStop(1, "rgba(0,0,0,0)");
      f.fillStyle = g;
      f.fillRect(x - r, y - r, r * 2, r * 2);
    }
    f.globalCompositeOperation = "source-over";

    const area = fieldSize * fieldSize;
    const count = Math.min(5200, Math.round(area / 1500));
    for (let i = 0; i < count; i++) {
      let x, y;
      if (i % 3 === 0) {
        // along the band
        const t = rand(-1, 1) * far;
        const o = bandOffset + (Math.random() + Math.random() - 1) * far * 0.09;
        x = c + bx * t + nx * o;
        y = c + by * t + ny * o;
      } else {
        x = Math.random() * fieldSize;
        y = Math.random() * fieldSize;
      }
      const m = mag();
      const [r, g, b] = starColor(Math.random());
      f.fillStyle = `rgba(${r},${g},${b},${0.18 + m * 0.6})`;
      const s = 0.45 + m * 1.1;
      f.beginPath();
      f.arc(x, y, s, 0, Math.PI * 2);
      f.fill();
    }

    // Bright stars, drawn each frame so they can twinkle.
    bright = [];
    const nBright = Math.round(Math.min(140, (W * H) / 9000));
    for (let i = 0; i < nBright; i++) {
      const ang = Math.random() * Math.PI * 2;
      const rad = Math.sqrt(Math.random()) * far;
      bright.push({
        a: ang, r: rad,
        s: 0.8 + Math.pow(Math.random(), 2) * 1.4,
        c: starColor(Math.random()),
        p: Math.random() * Math.PI * 2,
        w: rand(0.6, 1.6),
      });
    }

    // Gemini, placed in the upper right of the first screen at theta = 0.
    const place = (fx, fy) => {
      const x = W * fx - pole.x, y = H * fy - pole.y;
      return { a: Math.atan2(y, x), r: Math.hypot(x, y) };
    };
    // Wide screens: upper right, beside the headline. Narrow screens: in the open sky between the
    // text and the skyline (measured), so the labels never sit on the copy.
    const narrow = W < 700;
    let gx = 0.7, gy = 0.16, sc = 1;
    if (narrow) {
      const copyBottom = heroCopy ? heroCopy.getBoundingClientRect().bottom + (window.scrollY || 0) : H * 0.6;
      gx = 0.72; sc = 0.55;
      gy = Math.min(0.78, Math.max(0.5, (copyBottom + 28) / H));
    }
    const P = (dx, dy, s, c) => ({ ...place(gx + dx * sc, gy + dy * sc), s, c });
    gemini = [
      P(0.0, 0.0, 2.3, [236, 242, 255]),     // 0 Castor
      P(0.045, 0.06, 2.6, [255, 214, 160]),  // 1 Pollux (a touch brighter, orange)
      P(-0.05, 0.1, 1.2, [246, 242, 232]),   // 2 Castor's twin body
      P(-0.09, 0.2, 1.3, [246, 242, 232]),   // 3
      P(-0.13, 0.3, 1.5, [246, 242, 232]),   // 4 (feet)
      P(0.0, 0.17, 1.1, [246, 242, 232]),    // 5 Pollux's twin body
      P(-0.03, 0.28, 1.2, [246, 242, 232]),  // 6
      P(-0.06, 0.37, 1.6, [246, 242, 232]),  // 7 Alhena (feet)
    ];
    geminiLines = [[0, 2], [2, 3], [3, 4], [1, 5], [5, 6], [6, 7], [0, 1], [3, 6]];
  }

  const toScreen = (a, r, th) => ({
    x: pole.x + Math.cos(a + th) * r,
    y: pole.y + Math.sin(a + th) * r,
  });

  function drawStars(time) {
    sctx.clearRect(0, 0, W, H);
    const ox = pointer.x * 6, oy = pointer.y * 6;

    sctx.save();
    sctx.translate(pole.x + ox, pole.y + oy);
    sctx.rotate(theta);
    sctx.drawImage(field, -fieldSize / 2, -fieldSize / 2, fieldSize, fieldSize);
    sctx.restore();

    const still = reduceMotion.matches;
    for (const s of bright) {
      const p = toScreen(s.a, s.r, theta);
      const x = p.x + ox * 1.6, y = p.y + oy * 1.6;
      if (x < -4 || y < -4 || x > W + 4 || y > H + 4) continue;
      const tw = still ? 0.85 : 0.7 + 0.3 * Math.sin(time * 0.001 * s.w + s.p);
      const [r, g, b] = s.c;
      sctx.fillStyle = `rgba(${r},${g},${b},${0.55 * tw})`;
      sctx.beginPath();
      sctx.arc(x, y, s.s, 0, Math.PI * 2);
      sctx.fill();
    }

    // Gemini: faint stick figure, then the stars.
    const pts = gemini.map((s) => {
      const p = toScreen(s.a, s.r, theta);
      return { x: p.x + ox * 1.6, y: p.y + oy * 1.6, s };
    });
    sctx.strokeStyle = "rgba(243,238,226,0.12)";
    sctx.lineWidth = 1;
    sctx.beginPath();
    for (const [i, j] of geminiLines) {
      sctx.moveTo(pts[i].x, pts[i].y);
      sctx.lineTo(pts[j].x, pts[j].y);
    }
    sctx.stroke();
    for (const { x, y, s } of pts) {
      const [r, g, b] = s.c;
      const glow = sctx.createRadialGradient(x, y, 0, x, y, s.s * 5);
      glow.addColorStop(0, `rgba(${r},${g},${b},0.35)`);
      glow.addColorStop(1, "rgba(0,0,0,0)");
      sctx.fillStyle = glow;
      sctx.fillRect(x - s.s * 5, y - s.s * 5, s.s * 10, s.s * 10);
      sctx.fillStyle = `rgb(${r},${g},${b})`;
      sctx.beginPath();
      sctx.arc(x, y, s.s * 0.9, 0, Math.PI * 2);
      sctx.fill();
    }

    // Labels ride along while the hero is on screen.
    const heroVisible = scrollY < H * 1.1;
    for (const [key, idx, dx, dy] of [["castor", 0, 10, -14], ["pollux", 1, 12, 4]]) {
      const el = labels[key];
      if (!el) continue;
      if (heroVisible) {
        el.style.transform = `translate(${(pts[idx].x + dx).toFixed(1)}px, ${(pts[idx].y + dy + scrollY).toFixed(1)}px)`;
      }
    }
    return pts;
  }

  // ------------------------------------------------------------------ meteors
  function radiantPoint() {
    // Radiant sits between Castor and Pollux, slightly toward Castor.
    const c = toScreen(gemini[0].a, gemini[0].r, theta);
    const p = toScreen(gemini[1].a, gemini[1].r, theta);
    return { x: c.x * 0.6 + p.x * 0.4, y: c.y * 0.6 + p.y * 0.4 };
  }

  function spawnMeteor(now) {
    const R = radiantPoint();
    // Geminids appear away from the radiant and travel straight out of it.
    const dir = rand(0, Math.PI * 2);
    const start = rand(60, Math.min(W, H) * 0.55);
    const len = rand(90, 260) * (W < 700 ? 0.75 : 1);
    const x0 = R.x + Math.cos(dir) * start;
    const y0 = R.y + Math.sin(dir) * start;
    if (x0 < 0 || x0 > W || y0 < 0 || y0 > H * 0.78) return false;
    meteors.push({
      x0, y0, dx: Math.cos(dir), dy: Math.sin(dir),
      len, born: now, dur: rand(650, 1150), // slow, like real Geminids
      w: rand(1.1, 2.1),
      tint: Math.random() < 0.3 ? [214, 255, 226] : [255, 246, 220],
    });
    return true;
  }

  function drawMeteors(now) {
    mctx.clearRect(0, 0, W, H);
    for (let i = meteors.length - 1; i >= 0; i--) {
      const m = meteors[i];
      const t = (now - m.born) / m.dur;
      if (t >= 1) { meteors.splice(i, 1); continue; }
      const ease = 1 - Math.pow(1 - t, 2);
      const head = m.len * ease;
      const tail = Math.max(0, head - m.len * 0.55);
      const hx = m.x0 + m.dx * head, hy = m.y0 + m.dy * head;
      const tx = m.x0 + m.dx * tail, ty = m.y0 + m.dy * tail;
      const fade = t < 0.75 ? 1 : 1 - (t - 0.75) / 0.25;
      const [r, g, b] = m.tint;
      const grad = mctx.createLinearGradient(tx, ty, hx, hy);
      grad.addColorStop(0, `rgba(${r},${g},${b},0)`);
      grad.addColorStop(1, `rgba(${r},${g},${b},${0.95 * fade})`);
      mctx.strokeStyle = grad;
      mctx.lineWidth = m.w;
      mctx.lineCap = "round";
      mctx.beginPath();
      mctx.moveTo(tx, ty);
      mctx.lineTo(hx, hy);
      mctx.stroke();
      const glow = mctx.createRadialGradient(hx, hy, 0, hx, hy, 7);
      glow.addColorStop(0, `rgba(255,255,255,${0.8 * fade})`);
      glow.addColorStop(1, "rgba(255,255,255,0)");
      mctx.fillStyle = glow;
      mctx.fillRect(hx - 7, hy - 7, 14, 14);
    }
  }

  // ------------------------------------------------------------------ parallax
  function measureScroll() {
    scrollY = window.scrollY || window.pageYOffset || 0;
    const max = Math.max(1, document.documentElement.scrollHeight - H);
    progress = Math.min(1, Math.max(0, scrollY / max));
  }

  function applyParallax() {
    const still = reduceMotion.matches;
    // The night turns about 32 degrees from the top of the page to the bottom.
    theta = still ? 0 : progress * 0.56;
    root.style.setProperty("--dawn", Math.max(0, (progress - 0.68) / 0.32).toFixed(3));
    if (topbar) topbar.classList.toggle("is-scrolled", scrollY > 24);
    if (still) return;

    if (scrollY < H * 1.2) {
      const px = pointer.x, py = pointer.y;
      if (heroCopy) {
        heroCopy.style.transform = `translate3d(0, ${(scrollY * 0.28).toFixed(1)}px, 0)`;
        heroCopy.style.opacity = Math.max(0, 1 - scrollY / (H * 0.75)).toFixed(3);
      }
      // Far city lags most (it's farthest); the terrace you're standing on lags least.
      if (city) city.style.transform = `translate3d(${(px * -10).toFixed(1)}px, ${(scrollY * 0.38).toFixed(1)}px, 0)`;
      if (terrace) terrace.style.transform = `translate3d(${(px * -18).toFixed(1)}px, ${(scrollY * 0.12 + py * 4).toFixed(1)}px, 0)`;
    }
    for (const el of depthEls) {
      const r = el.getBoundingClientRect();
      if (r.bottom < -200 || r.top > H + 200) continue;
      const depth = parseFloat(el.dataset.depth || "0.1");
      const fromCenter = r.top + r.height / 2 - H / 2;
      el.style.transform = `translate3d(0, ${(fromCenter * -depth).toFixed(1)}px, 0)`;
    }
  }

  // ------------------------------------------------------------------ loop
  let dirty = true;
  let lastStarDraw = 0;

  function frame(now) {
    pointer.x += (pointer.tx - pointer.x) * 0.06;
    pointer.y += (pointer.ty - pointer.y) * 0.06;
    const pointerMoving = Math.abs(pointer.tx - pointer.x) + Math.abs(pointer.ty - pointer.y) > 0.002;
    if (pointerMoving) dirty = true;

    const still = reduceMotion.matches;
    if (dirty) {
      measureScroll();
      applyParallax();
    }
    // Stars: redraw on scroll/pointer, otherwise ~20 fps for the twinkle.
    if (dirty || (!still && now - lastStarDraw > 50)) {
      drawStars(now);
      lastStarDraw = now;
    }
    dirty = false;

    if (!still) {
      if (now >= nextMeteorAt) {
        if (spawnMeteor(now) || Math.random() < 0.5) nextMeteorAt = now + rand(1100, 3600);
      }
      if (meteors.length || mctx.__had) {
        drawMeteors(now);
        mctx.__had = meteors.length > 0;
      }
    }
    requestAnimationFrame(frame);
  }

  function onResize() {
    const w = window.innerWidth, h = window.innerHeight;
    // Mobile browsers resize when the URL bar slides; only rebuild on real changes.
    if (Math.abs(w - W) < 2 && Math.abs(h - H) < 120 && field) { H = h; dirty = true; return; }
    buildSky();
    dirty = true;
  }

  buildSky();
  window.addEventListener("scroll", () => { dirty = true; }, { passive: true });
  window.addEventListener("resize", onResize, { passive: true });
  if (finePointer.matches) {
    window.addEventListener("pointermove", (e) => {
      pointer.tx = (e.clientX / W - 0.5) * 2;
      pointer.ty = (e.clientY / H - 0.5) * 2;
    }, { passive: true });
  }
  reduceMotion.addEventListener?.("change", () => {
    meteors.length = 0;
    mctx.clearRect(0, 0, W, H);
    for (const el of [heroCopy, city, terrace, ...depthEls]) if (el) { el.style.transform = ""; el.style.opacity = ""; }
    dirty = true;
  });
  nextMeteorAt = performance.now() + 900; // the first one comes quickly
  requestAnimationFrame(frame);
})();
