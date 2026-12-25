"use strict";

// The wall screen while all is well: the last hour of the two graphics cards as mountains under the real sky. The stone
// stands at "now"; while a model writes, sparks rise from it. Trouble has no place here: the wall screen takes over again.
function Vista(box, leave) {
  const land = document.createElement("canvas"), front = document.createElement("canvas");
  const verdict = node("strong", ""), detail = node("p", ""), clock = node("strong", ""), day = node("p", "");
  const live = node("p", "", "vista-live"), boards = node("dl", null, "vista-boards"), then = node("small", "1 saat önce"), now = node("small", "şimdi");
  const said = node("div", null, "vista-said"), time = node("div", null, "vista-time"), foot = node("div", null, "vista-foot");
  said.append(verdict, detail);
  time.append(clock, day);
  foot.append(then, now, live, boards);
  box.append(land, front, said, time, foot);

  const hours = new Intl.DateTimeFormat("tr-TR", {hour: "2-digit", minute: "2-digit"});
  const days = new Intl.DateTimeFormat("tr-TR", {weekday: "long", day: "numeric", month: "long"});
  const heights = new Uint8Array(Scene.WIDTH * 2), sparks = [], glow = document.createElement("canvas");
  let picture, sky, skyDrawn = 0, landDrawn = 0, frame = 0, last = 0, opened = 0, walked = 0, stoneY = null, tokens = 0, debt = 0, data = null, moved = 0;

  function sprite() {
    glow.width = glow.height = 32;
    const c = glow.getContext("2d"), light = c.createRadialGradient(16, 16, 0, 16, 16, 16), tone = Scene.mix(sky.disc, [1, 0.78, 0.42], 0.55).map((v) => Math.round(v * 255)).join(",");
    for (const [at, alpha] of [[0, 1], [0.14, 0.9], [0.3, 0.25], [1, 0]]) light.addColorStop(at, `rgba(${tone},${alpha})`);
    c.fillStyle = light;
    c.fillRect(0, 0, 32, 32);
  }
  function light(at) {
    sky = Scene.skyAt(Date.now());
    skyDrawn = at;
    sprite();
    box.dataset.ink = sky.high.reduce((sum, v, i) => sum + v * [0.21, 0.72, 0.07][i], 0) > 0.42 ? "dark" : "light";
  }

  function tick(at) {
    frame = requestAnimationFrame(tick);
    if (at - last < 15 || document.hidden) return;
    const dt = Math.min(0.05, (at - last) / 1000);
    last = at;
    if (at - skyDrawn > 20000) light(at);
    if (at - landDrawn > 500 && data) { Scene.landOf(data.points, Date.now() / 1000, heights); landDrawn = at; }
    const w = front.clientWidth, h = front.clientHeight, scale = Math.min(devicePixelRatio || 1, 2);
    if (!w) return;
    if (front.width !== Math.round(w * scale) || front.height !== Math.round(h * scale)) { front.width = Math.round(w * scale); front.height = Math.round(h * scale); }
    const c = front.getContext("2d");
    c.setTransform(scale, 0, 0, scale, 0, 0);
    c.clearRect(0, 0, w, h);

    // The land passes under the stone as the hour goes by, so it never stops rolling.
    const r = h * 0.021, x = w * Scene.NOW, crest = h - Math.max(Scene.crestAt(heights, 0, Scene.NOW), Scene.crestAt(heights, 0, Scene.NOW + 0.008)) * risen(at) * h;
    stoneY = stoneY === null ? crest : stoneY + (crest - stoneY) * Math.min(1, dt * 2.5);
    walked += w * Scene.NOW / 3600 * dt;
    const sun = sky.sun.shown > 0.3 ? sky.sun : sky.moon, from = Math.atan2(sun.y * h - stoneY, sun.x * w - x);
    if (at - opened > 2600) debt = Math.min(20, debt + tokens / 7 * dt);  // not while the land is still rising
    while (debt >= 1) {
      debt -= 1;
      if (sparks.length < 160) sparks.push({x: x + (Math.random() - 0.5) * r * 1.6, y: stoneY - r * 0.9, vx: (Math.random() - 0.62) * 14, vy: -(16 + Math.random() * 34), size: 5 + Math.random() * 9, life: 1, pace: 0.16 + Math.random() * 0.16, turn: Math.random() * 7});
    }
    for (const spark of sparks) {
      spark.life -= spark.pace * dt;
      spark.vx += (Math.sin(at / 900 + spark.turn) * 16 - spark.vx * 0.6) * dt;
      spark.x += spark.vx * dt;
      spark.y += spark.vy * dt;
      c.globalAlpha = Math.max(0, Math.min(1, spark.life * 1.6, (1 - spark.life) * 9)) * (0.72 + 0.28 * Math.sin(at / 170 + spark.turn * 9));
      c.drawImage(glow, spark.x - spark.size, spark.y - spark.size, spark.size * 2, spark.size * 2);
    }
    for (let i = sparks.length - 1; i >= 0; i--) if (sparks[i].life <= 0) sparks.splice(i, 1);
    c.globalAlpha = 1;
    const own = Scene.mix([0.46, 0.47, 0.44], sky.near, 0.30 + sky.dark * 0.25).map((v) => Math.round(v * 255)).join(",");
    Scene.drawStone(c, x, stoneY - r * 0.92, r, Scene.turnAfter(walked, r), `rgb(${own})`, sky.disc.map((v) => Math.round(v * 255)).join(","), 0.36, from);
  }
  const risen = (at) => Scene.still.matches ? 1 : 0.35 + 0.65 * (1 - Math.pow(1 - Math.min(1, (at - opened) / 2600), 4));

  function words() {
    if (!data) return;
    Motion.digits(clock, hours.format(new Date()));
    if (day.textContent !== days.format(new Date())) day.textContent = days.format(new Date());
    if (verdict.textContent !== data.verdict) verdict.textContent = data.verdict;
    if (detail.textContent !== data.detail) detail.textContent = data.detail;
    if (live.textContent !== data.live) live.textContent = data.live;
    data.boards.forEach((board, i) => {
      const row = boards.children[i] || boards.appendChild(node("div"));
      if (!row.children.length) row.append(node("dt", board.name), node("dd"), node("dd"), node("dd"));
      board.values.forEach((value, k) => Motion.digits(row.children[k + 1], value));
    });
    tokens = data.tokens;
  }

  function away(event) {
    if (event.type === "pointermove") {
      moved += Math.abs(event.movementX) + Math.abs(event.movementY);
      if (performance.now() - opened < 1500) moved = 0;
      if (moved < 60) return;
    } else if (event.type === "keydown") {
      if (["Shift", "Control", "Alt", "Meta", "F11"].includes(event.key)) return;
      event.preventDefault();
    }
    leave();
  }
  const signs = ["pointermove", "pointerdown", "keydown"];

  return {
    get open() { return !box.hidden; },
    /** New numbers: points and boards of the cards, the sentence, and how many tokens a second are being written. */
    show(next) { data = next; if (!box.hidden) words(); },
    start() {
      if (!box.hidden) return;
      Motion.change(() => {
        box.hidden = false;
        opened = last = performance.now();
        landDrawn = moved = 0;
        stoneY = null;
        light(opened);
        if (data) Scene.landOf(data.points, Date.now() / 1000, heights);
        words();
        picture ??= Scene.paint(land, (at) => ({sky, load: heights, land: 1, dim: 0.10, rise: risen(at)}), {fps: 30, most: 2560}) || false;
        if (picture) { picture.once(opened); picture.wake(); }
        if (Scene.still.matches) { tick(opened + 20); cancelAnimationFrame(frame); } else frame = requestAnimationFrame(tick);
      }, "vista");
      for (const sign of signs) addEventListener(sign, away, {capture: true});
    },
    stop() {
      if (box.hidden) return;
      for (const sign of signs) removeEventListener(sign, away, {capture: true});
      Motion.change(() => { box.hidden = true; }, "vista");
      cancelAnimationFrame(frame);
      if (picture) picture.stop();
      sparks.length = 0;
    },
  };
}
