"use strict";

// The hill the server is named after, alive: the sky is the real sky over the server's home (sun, moon and its phase), the
// light on the land follows it, and the stone tells how the server is doing. The phone app draws the same scene
// (android: ui/stone/Sky.kt and Hillside.kt); the two share their numbers, so change them together.
const Scene = (() => {
  const HOME = {latitude: 41, longitude: 29}, RAD = Math.PI / 180, still = matchMedia("(prefers-reduced-motion: reduce)");

  /* ---- the sky at one moment ---- */

  const lights = {  // high sky, low sky, the disc's light, then the land from far to near
    dawn: ["#6f82a3", "#f0c3a0", "#ffe9c4", "#b39fa8", "#83808f", "#565a63"],
    day: ["#8fb2c6", "#e2e9e0", "#fffdf2", "#b0c0bf", "#869891", "#5c6b62"],
    dusk: ["#3f4a6b", "#e39a76", "#ffcb9a", "#8f7489", "#5f5469", "#3d3d4b"],
    night: ["#0d121d", "#2f3d54", "#e6e8de", "#2c3747", "#222b38", "#191f29"],
  };
  const rgb = (hex) => [1, 3, 5].map((at) => parseInt(hex.slice(at, at + 2), 16) / 255);
  const mix = (a, b, t) => a.map((value, i) => value + (b[i] - value) * t);
  const step = (from, to, value) => { const t = Math.min(1, Math.max(0, (value - from) / (to - from))); return t * t * (3 - 2 * t); };
  const colours = Object.fromEntries(Object.entries(lights).map(([name, list]) => [name, list.map(rgb)]));

  /** Height of the sun in degrees and its hour angle (0 at noon, negative before it), good to about half a degree. */
  function sunAt(ms) {
    const days = ms / 86400000 + 2440587.5 - 2451545, mean = (357.529 + 0.98560028 * days) * RAD;
    const long = (280.459 + 0.98564736 * days + 1.915 * Math.sin(mean) + 0.02 * Math.sin(2 * mean)) * RAD, tilt = 23.439 * RAD;
    const declination = Math.asin(Math.sin(tilt) * Math.sin(long)), ascension = Math.atan2(Math.cos(tilt) * Math.sin(long), Math.cos(long));
    const sidereal = (18.697374558 + 24.06570982441908 * days) * 15 * RAD + HOME.longitude * RAD;
    const angle = Math.atan2(Math.sin(sidereal - ascension), Math.cos(sidereal - ascension)), at = HOME.latitude * RAD;
    const height = Math.asin(Math.sin(at) * Math.sin(declination) + Math.cos(at) * Math.cos(declination) * Math.cos(angle));
    return {height: height / RAD, angle: angle / RAD};
  }

  /** 0 new, 0.5 full, 1 new again: counted from the new moon of 6 January 2000. */
  const moonPhase = (ms) => (((ms / 86400000 - 10962.76) / 29.530588853) % 1 + 1) % 1;

  /** Everything the drawing needs to know about [ms]. Places are fractions of the picture, y from the top. */
  function skyAt(ms) {
    const {height, angle} = sunAt(ms), low = angle < 0 ? colours.dawn : colours.dusk;
    const day = step(3, 16, height), dark = 1 - step(-13, -1.5, height);
    const list = low.map((value, i) => mix(mix(value, colours.day[i], day), colours.night[i], dark));
    const phase = moonPhase(ms), moonAngle = ((angle - phase * 360) % 360 + 540) % 360 - 180;  // the full moon is highest at midnight
    const place = (hours, up) => ({x: 0.5 + 0.30 * Math.max(-1.3, Math.min(1.3, hours / 80)), y: 0.60 - 0.42 * up});
    return {
      height, dark, phase, high: list[0], low: list[1], disc: list[2], far: list[3], middle: list[4], near: list[5],
      sun: {...place(angle, Math.sin(Math.max(-20, height * 2) * RAD) * 1.15), shown: step(-9, -4, height)},
      moon: {...place(moonAngle, Math.cos(moonAngle * RAD * 0.92)), shown: step(0.25, 0.75, dark) * step(-0.05, 0.25, Math.cos(moonAngle * RAD * 0.92))},
    };
  }

  /* ---- the stone: a worn one with a few broken faces, lit from the upper left ---- */

  const stone = (() => {
    const polar = (degrees, r) => [Math.cos(degrees * RAD) * r, Math.sin(degrees * RAD) * r];
    const corners = [[-98, 1.05], [-46, 1.02], [2, 1.08], [47, 0.99], [97, 1.04], [150, 1.01], [207, 1.06]].map((c) => polar(...c));
    const inner = [[-70, 0.40], [18, 0.54], [112, 0.42], [203, 0.50]].map((c) => polar(...c)), count = corners.length;
    const worn = corners.map((corner, i) => {
      const from = mix(corner, corners[(i + count - 1) % count], 0.24), to = mix(corner, corners[(i + 1) % count], 0.24);
      return Array.from({length: 5}, (_, s) => mix(mix(from, corner, s / 4), mix(corner, to, s / 4), s / 4));
    });
    const side = (from, to, inside) => {
      const between = [];
      for (let i = (from + 1) % count; i !== to; i = (i + 1) % count) between.push(...worn[i]);
      const points = [...worn[from].slice(2), ...between, ...worn[to].slice(0, 3), ...inside.map((i) => inner[i])];
      const middle = points.reduce((sum, p) => [sum[0] + p[0], sum[1] + p[1]], [0, 0]);
      return {points, looks: Math.atan2(middle[1], middle[0])};
    };
    return {outline: worn.flat(), faces: [side(0, 1, [0]), side(1, 2, [1, 0]), side(2, 4, [2, 1]), side(4, 5, [3, 2]), side(5, 6, [3]), side(6, 0, [0, 3]), {points: inner, looks: null}]};
  })();

  function drawStone(c, x, y, r, degrees, colour, light = "255,255,255", relief = 0.5, from = -2) {
    const angle = degrees * RAD, cos = Math.cos(angle) * r, sin = Math.sin(angle) * r;
    const shape = (points, fill) => {
      c.beginPath();
      for (const [px, py] of points) c.lineTo(x + px * cos - py * sin, y + px * sin + py * cos);
      c.closePath();
      c.fillStyle = fill;
      c.fill();
    };
    shape(stone.outline, colour);
    for (const face of stone.faces) {
      const lit = face.looks === null ? 0.3 : Math.cos(face.looks + angle - from);
      shape(face.points, lit >= 0 ? `rgba(${light},${relief * lit})` : `rgba(0,0,0,${relief * -lit * 0.7})`);
    }
  }
  const turnAfter = (distance, r) => distance / (2 * Math.PI * r) * 360;

  /* ---- the land and the sky, drawn by the graphics card ---- */

  const vertex = "#version 300 es\nin vec2 p;void main(){gl_Position=vec4(p,0.,1.);}";
  const fragment = `#version 300 es
precision highp float;
uniform vec2 size; uniform float time, dark, rise, storm, phase, shift, land, fog;
uniform vec3 high, low, disc, far, middle, near, ground;
uniform vec3 sun, moon;           // x, y from the top, shown
uniform sampler2D load;           // the last hour of the two cards, one row each
out vec4 colour;

float hash(float n) { return fract(sin(n * 127.1) * 43758.5453); }
float hash2(vec2 p) { return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453); }
float noise(vec2 p) {
  vec2 i = floor(p), f = fract(p); f = f * f * (3. - 2. * f);
  return mix(mix(hash2(i), hash2(i + vec2(1, 0)), f.x), mix(hash2(i + vec2(0, 1)), hash2(i + vec2(1, 1)), f.x), f.y);
}
float cloud(vec2 p) { return noise(p) * .55 + noise(p * 2.1 + 7.) * .28 + noise(p * 4.3 + 3.) * .17; }
float crag(float x) { float i = floor(x); return mix(hash(i), hash(i + 1.), x - i); }   // straight between its corners: broken rock
float ridge(float x, float seed) { return crag(x + seed) * .60 + crag(x * 2.37 + seed * 3.1) * .27 + crag(x * 5.3 + seed * 7.7) * .13; }

// One range of mountains over [c]. crest: its height here; lean: which way the rock under it faces; foot: where the mist lies.
vec3 range(vec3 c, vec3 rock, float y, float crest, float lean, float foot, vec3 mist, float x, float seed, float edge) {
  float inside = smoothstep(-edge, edge, crest - y);
  float down = max(crest - y, 0.);
  float facing = lean * clamp((mix(moon.x, sun.x, step(.01, sun.z)) * size.x / size.y - x) * 3., -1., 1.);
  vec3 lit = rock + disc * clamp(facing, 0., 1.) * mix(.17, .07, dark) * exp(-down * 3.2);
  lit *= 1. - clamp(-facing, 0., 1.) * .20;
  lit += disc * mix(.20, .10, dark) * exp(-down * 90.) * clamp(facing + .35, 0., 1.);     // the crest catches the light
  float drift = cloud(vec2(x * 1.6 - time * .012 * (1. + seed * .1), y * 5. + seed));
  float veil = smoothstep(foot + .20 + drift * .16, foot - .10, y) * .80;
  return mix(c, mix(lit, mist, veil), inside);
}

float leaning(float x, float seed, float down) {   // the same broken line, followed down the slope: faces of rock
  float at = x + down * .42, e = .03;
  return clamp((ridge(at - e, seed) - ridge(at + e, seed)) * 9., -1., 1.);
}

void main() {
  vec2 q = gl_FragCoord.xy / size; float wide = size.x / size.y, x = q.x * wide, y = q.y, edge = 1.2 / size.y;
  float up = smoothstep(.22, 1., y);
  vec3 c = mix(low, high, pow(up, .85));
  vec2 here = vec2(x, y), s = vec2(sun.x * wide, 1. - sun.y), m = vec2(moon.x * wide, 1. - moon.y);
  float ds = distance(here, s), dm = distance(here, m), r = .055;

  vec2 cell = floor(gl_FragCoord.xy / size.y * 46.), in_cell = fract(gl_FragCoord.xy / size.y * 46.) - .5;
  float star = hash2(cell);
  if (star > .90) {
    vec2 off = (vec2(hash2(cell + 3.), hash2(cell + 9.)) - .5) * .7;
    float twinkle = .62 + .38 * sin(time * (.6 + 1.8 * hash2(cell + 5.)) + star * 90.);
    c += disc * smoothstep(.10 * (star - .82) * 6., 0., length(in_cell - off)) * twinkle * dark * smoothstep(.35, .75, y) * .85;
  }
  c += disc * (exp(-ds * 3.2) * .30 + exp(-ds * 11.) * .30) * sun.z * mix(1., .5, dark);
  c += disc * (exp(-dm * 4.) * .10 + exp(-dm * 13.) * .13) * moon.z;
  float veil = cloud(vec2(x * 1.1 - time * .008, y * 5.5)) * cloud(vec2(x * 2.6 + time * .005, y * 11. + 4.));
  float strips = smoothstep(.26, .52, veil) * smoothstep(.98, .55, y);
  c = mix(c, mix(low, disc, .35 + .35 * exp(-ds * 2.5) * sun.z), strips * mix(.42, .14, dark));
  c = mix(c, mix(disc, vec3(1), .35), smoothstep(r + edge * 1.5, r - edge * 1.5, ds) * sun.z);
  if (dm < r * 1.1) {
    vec2 o = (here - m) / (r * .86); float turn = cos(phase * 6.2831853), limb = sqrt(max(0., 1. - o.y * o.y));
    float side = phase < .5 ? o.x : -o.x, bright = smoothstep(-.06, .06, side - turn * limb);
    float seas = 1. - .16 * smoothstep(.42, .66, noise(o * 1.6 + vec2(4.3, 8.6)) * .7 + noise(o * 4.1 + 2.7) * .3);
    c = mix(c, disc * mix(.16, seas, bright) + high * (1. - bright) * .8, smoothstep(1. + edge * 9., 1. - edge * 9., length(o)) * moon.z);
  }

  vec3 mist = mix(low, disc, .10);
  float grow = rise;
  #define RANGE(rock, base, tall, scale, seed, foot, part) { float at = x * scale + shift * part; \
    float crest = (base + tall * ridge(at, seed)) * grow; \
    c = range(c, rock, y, crest, leaning(at, seed, max(crest - y, 0.) * scale), foot, mist, x, seed, edge); }
  if (land < .5) {
    RANGE(far, .30, .30, 1.9, 3., .20, .15)
    RANGE(mix(far, middle, .6), .22, .30, 2.4, 11., .12, .30)
    RANGE(middle, .14, .30, 2.9, 23., .05, .50)
    RANGE(near, .04, .30, 3.6, 41., -.08, .80)
    float t = q.x, hill = .05 + .3956 * (1. - (1. - t) * (1. - t)) + .012 * sin(t * 9.);
    c = mix(c, ground, smoothstep(-edge, edge, hill - y));
    c = mix(c, ground, fog * smoothstep(.58, 1., y));
  } else {
    RANGE(far, .36, .24, 1.5, 3., .26, .15)
    RANGE(mix(far, middle, .45), .30, .22, 2.0, 11., .20, .30)
    float e = .012, one = texture(load, vec2(q.x, .75)).r, two = texture(load, vec2(q.x, .25)).r;
    float leanOne = (texture(load, vec2(q.x - e, .75)).r - texture(load, vec2(q.x + e, .75)).r) * 5.;
    float leanTwo = (texture(load, vec2(q.x - e, .25)).r - texture(load, vec2(q.x + e, .25)).r) * 5.;
    float crestOne = (.17 + .30 * one + (.012 + .03 * one) * (ridge(x * 5.5, 17.) - .5)) * grow;
    float crestTwo = (.11 + .30 * two + (.010 + .03 * two) * (ridge(x * 6.5, 29.) - .5)) * grow;
    float underOne = max(crestOne - y, 0.), underTwo = max(crestTwo - y, 0.);
    c = range(c, middle, y, crestOne, clamp(leanOne * exp(-underOne * 7.) + leaning(x * 5.5, 17., underOne * 6.) * .45, -1., 1.), .02, mist, x, 5., edge);
    c = range(c, near, y, crestTwo, clamp(leanTwo * exp(-underTwo * 7.) + leaning(x * 6.5, 29., underTwo * 7.) * .45, -1., 1.), -.10, mist, x, 9., edge);
    c = mix(c, near * .45, smoothstep(.16, -.02, y) * .85);
  }
  vec3 grey = vec3(dot(c, vec3(.3, .5, .2)));
  c = mix(c, grey * vec3(1.15, .72, .66), storm * .75);
  c += (hash2(gl_FragCoord.xy + fract(time)) - .5) / 200.;                      // no bands in the dark sky
  colour = vec4(c, 1.);
}`;

  const NOW = 0.86, WIDTH = 512;  // where "now" is on the picture; the land goes on level behind it

  /** The last hour of two cards as rows of heights: points are [{at, load}], a pause in the measuring is flat ground. */
  function landOf(cards, now, into = new Uint8Array(WIDTH * 2)) {
    const every = 3600 / (WIDTH * NOW), reach = Math.round(75 / every);
    cards.slice(0, 2).forEach((points, row) => {
      const raw = new Float32Array(WIDTH);
      let next = 0;
      for (let i = 0; i < WIDTH; i++) {
        const at = now - 3600 + i * every;
        while (next < points.length && points[next].at < at) next++;
        const before = points[next - 1], after = points[next];
        if (at > now) raw[i] = points.at(-1)?.load ?? 0;
        else if (before && after) raw[i] = after.at - before.at > 45 ? 0 : before.load + (after.load - before.load) * (at - before.at) / (after.at - before.at);
        else if (before) raw[i] = now - before.at > 45 ? 0 : before.load;
      }
      for (let i = 0; i < WIDTH; i++) {
        let sum = 0, weight = 0;
        for (let k = -2 * reach; k <= 2 * reach; k++) {
          const w = Math.exp(-(k * k) / (reach * reach));
          sum += w * raw[Math.min(WIDTH - 1, Math.max(0, i + k))];
          weight += w;
        }
        into[row * WIDTH + i] = Math.min(255, 2.55 * sum / weight);
      }
    });
    return into;
  }
  const crestAt = (heights, row, x) => (row ? .17 : .11) + .30 * heights[row * WIDTH + Math.round(x * (WIDTH - 1))] / 255;  // as in the shader

  /** A living picture on [canvas]. state(): what to show now, read before each picture. Returns {wake, stop}. */
  function paint(canvas, state, {fps = 30, most = 1920} = {}) {
    const gl = canvas.getContext("webgl2", {antialias: false, alpha: false, powerPreference: "low-power"});
    if (!gl) return null;
    const build = (type, source) => {
      const shader = gl.createShader(type);
      gl.shaderSource(shader, source);
      gl.compileShader(shader);
      return shader;
    };
    let places, frame, last = 0;
    function prepare() {
      const program = gl.createProgram();
      gl.attachShader(program, build(gl.VERTEX_SHADER, vertex));
      gl.attachShader(program, build(gl.FRAGMENT_SHADER, fragment));
      gl.bindAttribLocation(program, 0, "p");
      gl.linkProgram(program);
      if (!gl.getProgramParameter(program, gl.LINK_STATUS)) {
        console.warn("scene:", gl.getProgramInfoLog(program));
        return false;
      }
      gl.useProgram(program);
      gl.bindBuffer(gl.ARRAY_BUFFER, gl.createBuffer());
      gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1, -1, 3, -1, -1, 3]), gl.STATIC_DRAW);
      gl.enableVertexAttribArray(0);
      gl.vertexAttribPointer(0, 2, gl.FLOAT, false, 0, 0);
      gl.bindTexture(gl.TEXTURE_2D, gl.createTexture());
      for (const [name, value] of [["MIN_FILTER", "LINEAR"], ["MAG_FILTER", "LINEAR"], ["WRAP_S", "CLAMP_TO_EDGE"], ["WRAP_T", "CLAMP_TO_EDGE"]]) gl.texParameteri(gl.TEXTURE_2D, gl["TEXTURE_" + name], gl[value]);
      gl.pixelStorei(gl.UNPACK_ALIGNMENT, 1);
      places = new Proxy({}, {get: (known, name) => known[name] ??= gl.getUniformLocation(program, name)});
      return true;
    }
    if (!prepare()) return null;
    function draw(now) {
      const wide = canvas.clientWidth, tall = canvas.clientHeight;
      if (!wide || !tall) return;
      const scale = Math.min(devicePixelRatio || 1, 2, most / wide), w = Math.round(wide * scale), h = Math.round(tall * scale);
      if (canvas.width !== w || canvas.height !== h) { canvas.width = w; canvas.height = h; }
      gl.viewport(0, 0, w, h);
      const {sky, ground = [0, 0, 0], dim = 0, load, ...rest} = state(now);
      const tone = (value) => mix(value, [0.078, 0.086, 0.106], dim * (1 - sky.dark));
      gl.uniform2f(places.size, w, h);
      for (const name of ["high", "low", "far", "middle", "near"]) gl.uniform3fv(places[name], tone(sky[name]));
      gl.uniform3fv(places.disc, sky.disc);
      gl.uniform3fv(places.ground, ground);
      gl.uniform3f(places.sun, sky.sun.x, sky.sun.y, sky.sun.shown);
      gl.uniform3f(places.moon, sky.moon.x, sky.moon.y, sky.moon.shown);
      for (const [name, value] of Object.entries({time: still.matches ? 40 : now / 1000 % 5000, dark: sky.dark, phase: sky.phase, rise: 1, storm: 0, shift: 0, land: 0, fog: 0, ...rest})) gl.uniform1f(places[name], value);
      if (load) gl.texImage2D(gl.TEXTURE_2D, 0, gl.R8, load.length / 2, 2, 0, gl.RED, gl.UNSIGNED_BYTE, load);
      gl.drawArrays(gl.TRIANGLES, 0, 3);
    }
    function loop(now) {
      frame = requestAnimationFrame(loop);
      if (now - last < 1000 / fps - 4 || document.hidden) return;
      last = now;
      draw(now);
    }
    canvas.addEventListener("webglcontextlost", (event) => event.preventDefault());
    canvas.addEventListener("webglcontextrestored", prepare);
    return {
      wake() { if (still.matches) draw(0); else if (!frame) frame = requestAnimationFrame(loop); },
      stop() { cancelAnimationFrame(frame); frame = 0; },
      once: draw,
    };
  }

  return {skyAt, sunAt, moonPhase, drawStone, turnAfter, paint, landOf, crestAt, NOW, WIDTH, mix, step, rgb, still};
})();
