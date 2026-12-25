"use strict";

// How things move in the panel, with the numbers of the phone app (android: ui/theme/Motion.kt). Places move on springs,
// colour and opacity never overshoot, and with "reduce motion" nothing travels.
const Motion = (() => {
  const still = matchMedia("(prefers-reduced-motion: reduce)"), root = document.documentElement;
  const quick = {damping: 0.82, stiffness: 900}, settle = {damping: 0.86, stiffness: 380}, roll = {damping: 0.80, stiffness: 210};

  /** The way of a spring from 0 to 1 at [t] seconds. */
  function way({damping, stiffness}, t) {
    const w = Math.sqrt(stiffness), wd = w * Math.sqrt(1 - damping * damping);
    return 1 - Math.exp(-damping * w * t) * (Math.cos(wd * t) + damping * w / wd * Math.sin(wd * t));
  }
  /** The same spring for CSS: a linear() curve and how long it takes. */
  function curve(spring) {
    const time = 7 / (spring.damping * Math.sqrt(spring.stiffness));
    return {time: Math.round(time * 1000), easing: "linear(" + Array.from({length: 33}, (_, i) => i === 32 ? 1 : way(spring, time * i / 32).toFixed(4)).join(",") + ")"};
  }
  const curves = {quick: curve(quick), settle: curve(settle), roll: curve(roll)};
  for (const [name, {time, easing}] of Object.entries(curves)) {
    root.style.setProperty("--" + name, time + "ms " + easing);
  }

  /** A number on a spring: to(target) sends it there from wherever it is, with the speed it has. */
  function follow(value, spring, show) {
    let target = value, speed = 0, frame = 0, last = 0;
    function tick(now) {
      let left = Math.min(0.05, (now - last) / 1000);
      last = now;
      for (; left > 0; left -= 0.004) {
        const dt = Math.min(0.004, left);
        speed += ((target - value) * spring.stiffness - speed * 2 * spring.damping * Math.sqrt(spring.stiffness)) * dt;
        value += speed * dt;
      }
      const done = Math.abs(target - value) < 0.001 && Math.abs(speed) < 0.01;
      if (done) { value = target; speed = 0; }
      frame = done ? 0 : requestAnimationFrame(tick);
      show(value, speed);
    }
    return {
      get value() { return value; },
      to(next) {
        target = next;
        if (value === target && !speed) return;
        if (still.matches) { value = next; speed = 0; show(value, 0); }
        else if (!frame) { last = performance.now(); frame = requestAnimationFrame(tick); }
      },
      set(next) { cancelAnimationFrame(frame); frame = 0; value = target = next; speed = 0; show(value, 0); },
    };
  }

  /* ---- one picture becomes another ---- */

  /** Changes the page: the old one goes before the new one comes, in the direction of the menu. */
  function change(update, kind, where = 0) {
    if (still.matches || !document.startViewTransition || document.hidden) return update();
    root.dataset.change = kind;
    root.style.setProperty("--way", where);
    const run = document.startViewTransition(update);
    run.ready.catch(() => {});
    run.finished.finally(() => { if (document.activeViewTransition === run || !document.activeViewTransition) delete root.dataset.change; });
    return run;
  }

  /** Another light on everything, spreading from [from] like the day does. */
  function spread(from, update) {
    const run = change(update, "light");
    if (!run) return;
    const box = from.getBoundingClientRect(), x = box.left + box.width / 2, y = box.top + box.height / 2;
    const far = Math.hypot(Math.max(x, innerWidth - x), Math.max(y, innerHeight - y));
    run.ready.then(() => root.animate({clipPath: [`circle(0 at ${x}px ${y}px)`, `circle(${far}px at ${x}px ${y}px)`]},
      {duration: 720, easing: "cubic-bezier(.3,.05,.2,1)", pseudoElement: "::view-transition-new(root)"})).catch(() => {});
  }

  /* ---- numbers ---- */

  /** Writes a measured value: only the digits that changed roll, up when it grows and down when it falls. */
  function digits(el, text) {
    text = String(text);
    if (el.dataset.shown === text) return;
    const before = el.dataset.shown, number = (value) => Number.parseFloat(String(value).replace(/\./g, "").replace(",", ".").replace(/[^\d.-]/g, ""));
    el.dataset.shown = text;
    if (before === undefined || still.matches || document.hidden || !el.offsetParent) { el.textContent = text; return; }
    const up = number(text) >= number(before) ? 1 : -1, row = node("span", null, "digits"), letters = [...text], old = [...before];
    row.setAttribute("aria-hidden", "true");
    letters.forEach((letter, i) => {
      const place = letters.length - i, was = old[old.length - place], cell = node("span", letter);  // counted from the right
      row.append(cell);
      if (letter === was || !/\d/.test(letter)) return;
      cell.animate([{transform: `translateY(${up * 55}%)`, opacity: 0}, {transform: "none", opacity: 1}], {duration: curves.settle.time, easing: curves.settle.easing});
      if (was === undefined || !/\d/.test(was)) return;
      const gone = node("i", was);
      cell.append(gone);
      gone.animate([{transform: "none", opacity: 1}, {transform: `translateY(${-up * 55}%)`, opacity: 0}], {duration: 170, easing: "ease-out", fill: "forwards"}).onfinish = () => gone.remove();
    });
    el.replaceChildren(node("span", text, "sr-only"), row);
  }

  /* ---- lists ---- */

  /** Runs [update] on the children of [box]: what stays glides to its new place, what is new unfolds. */
  function glide(box, update) {
    if (still.matches || document.hidden || !box.offsetParent) return update();
    const places = new Map([...box.children].map((el) => [el, el.getBoundingClientRect().top]));
    update();
    for (const el of box.children) {
      const from = places.get(el);
      if (from === undefined) {
        if (places.size) el.animate([{opacity: 0, transform: "translateY(-10px)"}, {opacity: 1, transform: "none"}], {duration: curves.settle.time, easing: curves.settle.easing});
      } else {
        const moved = from - el.getBoundingClientRect().top;
        if (Math.abs(moved) > 1) el.animate([{transform: `translateY(${moved}px)`}, {transform: "none"}], {duration: curves.settle.time, easing: curves.settle.easing});
      }
    }
  }

  /* ---- fresh ink ---- */

  const WET = 650;
  /**
   * An answer that is being written: words come out in the accent colour and dry into ink. The text is rendered again for
   * every piece, so each word remembers when it was written and goes on drying where it was.
   */
  function ink(target, render) {
    const born = [];
    const words = (now) => {
      const walker = document.createTreeWalker(target, NodeFilter.SHOW_TEXT), texts = [];
      while (walker.nextNode()) if (!walker.currentNode.parentElement.closest("pre, table")) texts.push(walker.currentNode);
      let count = 0;
      for (const text of texts) {
        const word = text.parentElement;
        if (word.className === "wet") {  // of a block that did not change: it dries by itself
          if (++count > born.length) born.push(now);
          if (now - born[count - 1] >= WET) word.replaceWith(text);
          continue;
        }
        const parts = text.data.split(/(?<=\s)(?=\S)/), first = count;
        count += parts.length;
        for (let i = born.length; i < count; i++) born.push(now);
        if (now - born[count - 1] >= WET) continue;  // the last word is the youngest: all of this text is dry
        const line = document.createDocumentFragment();
        let dry = "";
        parts.forEach((part, i) => {
          const age = now - born[first + i];
          if (age >= WET) { dry += part; return; }
          const fresh = node("span", part, "wet");
          fresh.style.animationDelay = -age + "ms";
          line.append(fresh);
        });
        if (dry) line.prepend(dry);
        text.replaceWith(line);
      }
      born.length = count;
    };
    let frame = 0, waiting;
    return (content) => {
      waiting = content;
      frame ||= requestAnimationFrame(() => {
        frame = 0;
        render(waiting);
        if (!still.matches) words(performance.now());
      });
    };
  }

  return {still, follow, change, spread, digits, glide, ink, curves, quick, settle, roll};
})();
