"use strict";

// The stone in the panel: it climbs while something is on its way, lies under the open page in the menu, and stands on the
// hill above the overview, where it can be pushed around.
const Hill = (() => {
  const {still} = Motion, climbTime = 2600;

  /** Where on the slope the stone is at [t] (both 0..1): slower the higher it gets, then it slips and falls. */
  const climbAt = (t) => t < 0.70 ? 0.94 * (1 - (1 - t / 0.70) ** 2) : t < 0.76 ? 0.94 : 0.94 * (1 - ((t - 0.76) / 0.24) ** 2);
  const colour = (name) => getComputedStyle(document.documentElement).getPropertyValue(name).trim();

  function sharp(canvas) {
    const scale = Math.min(devicePixelRatio || 1, 2), w = Math.round(canvas.clientWidth * scale), h = Math.round(canvas.clientHeight * scale);
    if (canvas.width !== w || canvas.height !== h) { canvas.width = w; canvas.height = h; }
    const c = canvas.getContext("2d");
    c.setTransform(scale, 0, 0, scale, 0, 0);
    c.clearRect(0, 0, w, h);
    return c;
  }

  /* ---- "something is happening": <climbing-stone state="busy|up|down" at="0..1"> ---- */

  // busy: nobody knows the end, it climbs and slips. at: known work, the stone is that far up. up: done, it goes over the top.
  customElements.define("climbing-stone", class extends HTMLElement {
    static observedAttributes = ["state", "at"];
    #canvas = document.createElement("canvas"); #frame = 0; #seen = false; #place = Motion.follow(0.94, {damping: 0.75, stiffness: 60}, () => this.#wake());
    #eyes = new IntersectionObserver(([entry]) => { this.#seen = entry.isIntersecting; this.#wake(); });
    connectedCallback() {
      this.setAttribute("aria-hidden", "true");
      this.append(this.#canvas);
      this.#place.set(this.#wanted ?? 0);
      this.#eyes.observe(this);
    }
    disconnectedCallback() { this.#eyes.disconnect(); cancelAnimationFrame(this.#frame); this.#frame = 0; }
    attributeChangedCallback() { if (this.isConnected && this.#wanted !== null) this.#place.to(this.#wanted); this.#wake(); }
    get #wanted() {
      const state = this.getAttribute("state") || "busy";
      return this.hasAttribute("at") ? 0.94 * Math.min(1, Number(this.getAttribute("at"))) : state === "up" ? 0.94 : state === "down" ? 0 : null;
    }
    #wake() { this.#frame ||= requestAnimationFrame((now) => this.#draw(now)); }
    #draw(now) {
      this.#frame = 0;
      if (!this.isConnected || !this.#seen) return;
      const climbs = this.#wanted === null, at = climbs ? still.matches ? 0.62 : climbAt(now % climbTime / climbTime) : this.#place.value;
      const c = sharp(this.#canvas), w = this.clientWidth, h = this.clientHeight, r = h * 0.24, thick = Math.max(1, h / 12);
      const from = [r * 1.1, h - r * 0.2], to = [w - r * 0.6, h * 0.52], run = [to[0] - from[0], to[1] - from[1]], length = Math.hypot(...run);
      c.strokeStyle = colour("--line");
      c.lineWidth = thick;
      c.lineCap = "round";
      c.beginPath();
      c.moveTo(thick / 2, from[1]);
      c.lineTo(w - thick / 2, to[1]);
      c.stroke();
      const lift = r + thick / 2;
      Scene.drawStone(c, from[0] + run[0] * at + run[1] / length * lift, from[1] + run[1] * at - run[0] / length * lift, r, Scene.turnAfter(length * at, r), getComputedStyle(this).color, "255,255,255", 0.34);
      if (climbs && !still.matches) this.#wake();
    }
  });

  /** A stone with a word beside it, for every place where the panel waits. */
  function waiting(text) {
    const el = node("span", null, "waiting");
    el.append(document.createElement("climbing-stone"), node("span", text));
    return el;
  }

  /* ---- the menu: the stone lies under the open page and rolls over to another ---- */

  const menu = $("navigation"), plate = document.createElement("canvas");
  plate.className = "nav-stone";
  plate.setAttribute("aria-hidden", "true");
  menu.prepend(plate);
  const lying = Motion.follow(0, Motion.roll, (y) => {
    if (!plate.clientWidth) return;
    const c = sharp(plate), r = 17, light = document.documentElement.dataset.theme === "light";
    const icon = menu.querySelector("a svg"), x = icon.getBoundingClientRect().left - plate.getBoundingClientRect().left + icon.clientWidth / 2;
    c.globalAlpha = light ? 0.28 : 0.34;
    Scene.drawStone(c, x, y, r, Scene.turnAfter(y, r), colour("--accent"), "255,255,255", light ? 0.8 : 0.42);
  });
  function lie(at) {
    const link = menu.querySelector("[aria-current]");
    if (link) lying[at ? "set" : "to"](link.offsetTop + link.offsetHeight / 2);
  }
  addEventListener("panel-page", () => lie(!lying.value));
  addEventListener("resize", () => lie(true));
  new MutationObserver(() => lying.set(lying.value)).observe(document.documentElement, {attributeFilter: ["data-theme", "data-palette"]});

  lie(true);

  /* ---- the hill above the overview ---- */

  // The slope of the scene (scene.js, "hill"): how high the ground is at x, both 0..1, from the bottom.
  const ground = (x) => 0.05 + 0.3956 * (1 - (1 - x) * (1 - x)) + 0.012 * Math.sin(x * 9);
  const FOOT = 0.13, WAY = 0.72, G = 1.5;

  function scene(box) {
    const land = document.createElement("canvas"), front = document.createElement("canvas"), dust = [];
    land.className = "hill-land";
    front.className = "hill-front";
    box.append(land, front);
    let sky, skyAt = 0, back = [0, 0, 0], light = false, picture, frame = 0, last = 0, seen = false;
    let wanted = 1, busy = false, at = 0, speed = 0, held = null, mode = "pushed", slip = 0;

    const look = () => {
      light = document.documentElement.dataset.theme === "light";
      const parts = colour("--bg");
      const probe = document.createElement("canvas").getContext("2d", {willReadFrequently: true});
      probe.fillStyle = parts;
      probe.fillRect(0, 0, 1, 1);
      back = [...probe.getImageData(0, 0, 1, 1).data].slice(0, 3).map((value) => value / 255);
    };
    const place = (climb) => {
      const w = front.clientWidth, h = front.clientHeight, r = Math.min(w, h) * 0.085, x = FOOT + WAY * climb;
      const slope = (ground(x + 0.004) - ground(x - 0.004)) / 0.008 * h / w, length = Math.hypot(1, slope);
      return {x: x * w - slope / length * r * 0.94, y: h - ground(x) * h - r * 0.94 / length, r, slope, w, h, foot: [x * w, h - ground(x) * h]};
    };
    const burst = (count, force) => {
      const {foot} = place(at);
      for (let i = 0; i < count && dust.length < 90; i++) dust.push({x: foot[0], y: foot[1], vx: (Math.random() - 0.5) * 70 * force, vy: -Math.random() * 46 * force, life: 1, size: 0.8 + Math.random() * 2.2});
    };

    function move(dt, now) {
      if (held !== null) {
        const before = at;
        at += (held - at) * Math.min(1, dt * 18);
        speed = (at - before) / dt;
        if (speed > 0.25 && Math.random() < speed) burst(1, 0.5);
      } else if (mode === "rolling") {
        speed -= G * dt;
        at += speed * dt;
        if (at >= 1.06) { at = 1.06; speed = Math.min(0, speed) * 0.3; }
        if (at <= 0) {
          at = 0;
          if (speed < -0.35) burst(Math.round(-speed * 22), Math.min(1.6, -speed));
          speed = -speed * 0.26;
          if (speed < 0.12) { speed = 0; mode = "pushed"; slip = now + 500; }
        }
      } else if (now > slip) {
        if (busy) {
          // Writing: up in five seconds, then it slips a little: the work is not over.
          const goal = speed < 0 ? 0.30 : 0.88;
          speed = speed < 0 ? speed - 0.55 * dt : 0.02 + 0.22 * Math.max(0.02, 0.88 - at);
          at += speed * dt;
          if (speed > 0 && at > goal - 0.012) { speed = -0.05; }
          else if (speed < 0 && at < goal) { burst(5, 0.6); speed = 0.05; }
        } else {
          speed += ((wanted - at) * 18 - speed * 2 * 0.9 * Math.sqrt(18)) * dt;
          at += speed * dt;
        }
      }
      for (const grain of dust) {
        grain.vy += 90 * dt;
        grain.x += grain.vx * dt;
        grain.y += grain.vy * dt;
        grain.life -= dt * 1.5;
      }
      while (dust.length && dust[0].life <= 0) dust.shift();
    }
    function draw() {
      const c = sharp(front), {x, y, r, foot, w} = place(at), sun = sky.sun.shown > 0.3 ? sky.sun : sky.moon;
      const from = Math.atan2(sun.y * front.clientHeight - y, sun.x * w - x), warm = sky.disc.map((value) => Math.round(value * 255)).join(",");
      c.fillStyle = `rgba(0,0,0,${light ? 0.16 : 0.34})`;
      c.beginPath();
      c.ellipse(foot[0] - Math.cos(from) * r * 0.5, foot[1] + 1, r * 1.05, r * 0.16, -Math.atan(place(at).slope), 0, 7);
      c.fill();
      const turned = Scene.turnAfter(WAY * at * w, r);
      Scene.drawStone(c, x, y, r, turned, light ? "#8b8d84" : "#6f7269", warm, 0.40, from);
      for (const grain of dust) {
        c.globalAlpha = Math.max(0, grain.life) * 0.6;
        c.fillStyle = light ? "#6d6f66" : "#b9bbb0";
        c.beginPath();
        c.arc(grain.x, Math.min(grain.y, front.clientHeight), grain.size, 0, 7);
        c.fill();
      }
      c.globalAlpha = 1;
      front.style.setProperty("--stone", `${x}px ${y}px`);
    }
    function tick(now) {
      frame = seen && !document.hidden ? requestAnimationFrame(tick) : 0;
      if (now - last < 15) return;
      if (now - skyAt > 20000 || !sky) { sky = Scene.skyAt(Date.now()); skyAt = now; }
      if (still.matches) at = busy ? 0.6 : wanted;
      else move(Math.min(0.04, (now - last) / 1000), now);
      last = now;
      draw();
      if (still.matches) { picture?.once(0); cancelAnimationFrame(frame); frame = 0; }
    }
    const wake = () => {
      if (!seen || document.hidden) { picture?.stop(); return; }
      sky ||= Scene.skyAt(Date.now());
      picture ??= Scene.paint(land, () => ({sky, ground: back, dim: light ? 0 : 0.26, shift: at * 0.10}), {fps: 24, most: 1600}) || false;
      box.classList.toggle("flat", !picture);
      if (picture) picture.wake();
      if (!frame) { last = performance.now(); frame = requestAnimationFrame(tick); }
    };
    new IntersectionObserver(([entry]) => { seen = entry.isIntersecting; wake(); }).observe(box);
    document.addEventListener("visibilitychange", wake);
    new MutationObserver(() => { look(); wake(); }).observe(document.documentElement, {attributeFilter: ["data-theme", "data-palette"]});
    look();

    const near = (event) => {
      const area = front.getBoundingClientRect(), {x, y, r} = place(at);
      return Math.hypot(event.clientX - area.left - x, event.clientY - area.top - y) < r * 2;
    };
    front.addEventListener("pointermove", (event) => {
      if (held === null) { front.classList.toggle("near", near(event)); return; }
      const area = front.getBoundingClientRect();
      held = Math.min(1.02, Math.max(0, ((event.clientX - area.left) / area.width - FOOT) / WAY));
    });
    front.addEventListener("pointerdown", (event) => {
      if (!near(event) || still.matches) return;
      event.preventDefault();
      front.setPointerCapture(event.pointerId);
      held = at;
      wake();
    });
    const release = () => {
      if (held === null) return;
      held = null;
      mode = "rolling";
      speed = Math.max(-2, Math.min(1.6, speed));
    };
    front.addEventListener("pointerup", release);
    front.addEventListener("pointercancel", release);
    return {
      /** How the server is doing: 1 ready, 0 out of reach; [working] while a model writes. */
      show(rest, working) { wanted = rest; if (busy !== working) { busy = working; speed = Math.max(0, speed); } wake(); },
    };
  }

  return {scene, waiting, lie, climbAt};
})();
