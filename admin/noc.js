"use strict";

// The wall screen: everything at once, readable from across the room. It stays grey while all is well; colour appears only
// where something is wrong. It works only while it is open, and never shows old numbers as if they were new.
(() => {
  const HOUR = 3600, DOCTOR_EVERY = 60_000, OLD_AFTER = 25, GAP = 45, SVG = "http://www.w3.org/2000/svg";
  const clock = new Intl.DateTimeFormat("tr-TR", {hour: "2-digit", minute: "2-digit", second: "2-digit"});
  const dayText = new Intl.DateTimeFormat("tr-TR", {weekday: "long", day: "numeric", month: "long"});
  const short = new Intl.DateTimeFormat("tr-TR", {hour: "2-digit", minute: "2-digit"});
  const levels = {critical: "Kritik", warning: "Uyarı", info: "Bilgi"};
  const units = {"llama-swap.service": "Yönlendirici", "llama-swap-admin.service": "Panel",
    "sisyphos-gateway.service": "Telefon geçidi", "sisyphos-edge.service": "Dış kapı"};
  const unitStates = {active: "Çalışıyor", activating: "Başlıyor", deactivating: "Duruyor", reloading: "Yenileniyor", inactive: "Kapalı", failed: "Çöktü"};
  const cards = new Map();  // uuid -> the card's elements and its last hour
  let report = null, doctorError = "", measuring = false, doctorTimer, tickTimer, sampledAt = 0, streaming = true, opened = 0;

  const open = () => page === "noc" && !document.hidden;
  const gb = (mib) => format(mib / 1024, "", 1);
  const percent = (value) => value == null || value === "" || !Number.isFinite(Number(value)) ? "—" : "%" + format(value);
  const seconds = (value) => value < 60 ? Math.floor(value) + " sn" : Math.floor(value / 60) + " dk " + Math.floor(value % 60) + " sn";

  // Browser dialogs would leave full screen, so the button itself asks: a second press within four seconds does it.
  function armed(label, action, className) {
    const el = button(label, async () => {
      if (!el.dataset.armed) {
        el.dataset.armed = "1";  // its colour runs out with the four seconds (style.css)
        el.textContent = "Emin misin?";
        el.timer = setTimeout(rest, 4000);
        return;
      }
      rest();
      el.disabled = true;
      try { await action(); } catch (error) { tell(error.message); } finally { el.disabled = false; }
    }, {className});
    function rest() {
      clearTimeout(el.timer);
      delete el.dataset.armed;
      el.textContent = label;
    }
    return el;
  }

  // A row is kept while its key stays: a button that was pressed once must survive the next refresh.
  function keep(box, items, key, make, fill, none) {
    const old = new Map([...box.children].map((el) => [el.dataset.key, el]));
    const rows = items.map((item) => {
      let el = old.get(String(key(item)));
      if (!el) {
        el = make(item);
        el.dataset.key = key(item);
      }
      fill(el, item);
      return el;
    });
    if (!rows.length) rows.push(node("p", none, "noc-none"));
    if (rows.length !== box.children.length || rows.some((el, index) => el !== box.children[index])) Motion.glide(box, () => box.replaceChildren(...rows));
  }

  function meter(used, label) {
    const el = node("meter");
    el.max = 100;
    el.value = used;
    el.setAttribute("aria-label", label);
    return el;
  }

  function fact(name, value, detail, used) {
    const box = node("div");
    box.append(node("dt", name), node("dd", value));
    if (used !== undefined) box.append(meter(used, name + " doluluğu"));
    if (detail) box.append(node("small", detail));
    return box;
  }

  /* ---- graphics cards ---- */

  const shape = (tag, attributes) => {
    const el = document.createElementNS(SVG, tag);
    for (const [name, value] of Object.entries(attributes)) el.setAttribute(name, value);
    return el;
  };

  function cardFor(gpu) {
    if (cards.has(gpu.uuid)) return cards.get(gpu.uuid);
    const root = node("article", null, "noc-box noc-card");
    const head = node("header"), title = node("h2", "GPU " + gpu.index), state = node("p", "", "noc-state");
    title.append(node("span", String(gpu.name).replace(/^NVIDIA (GeForce )?/, "")));
    head.append(title, state);
    const figures = node("dl", null, "noc-figures"), values = {};
    for (const [key, name] of [["load", "Yük"], ["temperature", "Sıcaklık"], ["memory", "Bellek"], ["power", "Güç"], ["fan", "Fan hedefi"]]) {
      const box = node("div");
      values[key] = node("dd", "—");
      box.append(node("dt", name), values[key]);
      figures.append(box);
    }
    const plots = node("div", null, "noc-plots"), readout = node("p", "", "noc-readout");
    plots.tabIndex = 0;
    plots.setAttribute("role", "img");
    const card = {root, title, state, values, plots, readout, points: [], cursor: null, stone: document.createElement("canvas")};
    card.load = plot(plots, "Yük", "%100", 0, 100);
    card.heat = plot(plots, "Sıcaklık", "sınır 85 °C", 20, 95, 85);
    card.stone.className = "noc-stone";
    card.load.box.append(card.stone);
    card.place = Motion.follow(1, Motion.roll, () => lay(card));
    root.append(head, figures, plots, readout);
    const move = (at) => { card.cursor = at; draw(card); };
    plots.addEventListener("pointermove", (event) => {
      const box = plots.getBoundingClientRect(), now = Date.now() / 1000;
      const at = now - HOUR + HOUR * (event.clientX - box.left) / box.width;
      move(card.points.reduce((best, point) => best === null || Math.abs(point.at - at) < Math.abs(best - at) ? point.at : best, null));
    });
    plots.addEventListener("pointerleave", () => move(null));
    plots.addEventListener("blur", () => move(null));
    plots.addEventListener("keydown", (event) => {
      const step = {ArrowLeft: -6, ArrowRight: 6}[event.key];
      if (!step || !card.points.length) return;
      event.preventDefault();
      const from = card.cursor === null ? card.points.length - 1 : card.points.findIndex((point) => point.at === card.cursor);
      move(card.points[Math.min(card.points.length - 1, Math.max(0, from + step))].at);
    });
    new ResizeObserver(() => draw(card)).observe(plots);
    cards.set(gpu.uuid, card);
    return card;
  }

  function plot(parent, name, scale, low, high, limit) {
    const box = node("div", null, "noc-plot"), svg = shape("svg", {"aria-hidden": "true"});
    const area = shape("path", {class: "noc-area"}), line = shape("path", {class: "noc-line"});
    const cursor = shape("line", {class: "noc-cursor"}), edge = shape("line", {class: "noc-limit"});
    svg.append(area, line);
    if (limit) svg.append(edge);
    svg.append(cursor);
    box.append(node("span", name), node("span", scale), svg);
    parent.append(box);
    return {box, svg, area, line, cursor, edge, low, high, limit};
  }

  /** The stone lies on the load where "now" is, and rolls over the land to the place that is being read. */
  function lay(card) {
    const {svg, low, high} = card.load, width = svg.clientWidth, height = svg.clientHeight, now = Date.now() / 1000;
    const points = card.points.filter((point) => point.load != null);
    card.stone.hidden = !points.length || !width;
    if (card.stone.hidden) return;
    const size = card.stone.clientWidth, r = size * 0.44, x = width * card.place.value, at = now - HOUR + HOUR * card.place.value;
    const after = points.findIndex((point) => point.at >= at), b = points[after < 0 ? points.length - 1 : after], a = points[Math.max(0, (after < 0 ? points.length : after) - 1)];
    const load = b.at === a.at ? b.load : a.load + (b.load - a.load) * Math.min(1, Math.max(0, (at - a.at) / (b.at - a.at)));
    const y = height - 1 - (height - 2) * (load - low) / (high - low), scale = Math.min(2, devicePixelRatio || 1), c = card.stone.getContext("2d");
    if (card.stone.width !== size * scale) card.stone.width = card.stone.height = size * scale;
    c.setTransform(scale, 0, 0, scale, 0, 0);
    c.clearRect(0, 0, size, size);
    Scene.drawStone(c, size / 2, size / 2, r, Scene.turnAfter(x, r), getComputedStyle(card.stone).color, "255,255,255", 0.42);
    card.stone.style.transform = `translate(${Math.min(x, width - r) - size / 2}px, ${card.load.box.clientHeight - height + y - r - size / 2}px)`;
  }

  function draw(card) {
    const now = Date.now() / 1000;
    for (const [key, view] of [["load", card.load], ["temperature", card.heat]]) {
      const width = view.svg.clientWidth, height = view.svg.clientHeight;
      if (!width || !height) continue;
      const x = (at) => (width * (at - now + HOUR) / HOUR).toFixed(1);
      const y = (value) => (height - 1 - (height - 2) * Math.min(1, Math.max(0, (value - view.low) / (view.high - view.low)))).toFixed(1);
      let line = "", area = "", start = null, previous = null;
      const close = () => { if (start !== null) area += "L" + x(previous) + " " + height + "L" + x(start) + " " + height + "Z"; };
      for (const point of card.points) {
        if (point[key] == null || point.at < now - HOUR) continue;
        const joined = previous !== null && point.at - previous <= GAP;  // the panel was away: no line over what nobody measured
        if (!joined) { close(); start = point.at; }
        const step = (joined ? "L" : "M") + x(point.at) + " " + y(point[key]);
        line += step;
        area += step;
        previous = point.at;
      }
      close();
      view.svg.setAttribute("viewBox", "0 0 " + width + " " + height);
      view.line.setAttribute("d", line);
      view.area.setAttribute("d", area);
      const spot = card.cursor === null ? -9 : x(card.cursor);
      for (const [name, value] of [["x1", spot], ["x2", spot], ["y1", 0], ["y2", height]]) view.cursor.setAttribute(name, value);
      if (view.limit) for (const [name, value] of [["x1", 0], ["x2", width], ["y1", y(view.limit)], ["y2", y(view.limit)]]) view.edge.setAttribute(name, value);
    }
    card.place.to(card.cursor === null ? 1 : (card.cursor - now + HOUR) / HOUR);
    lay(card);
    const point = card.cursor === null ? null : card.points.find((row) => row.at === card.cursor);
    card.readout.textContent = point
      ? [short.format(new Date(point.at * 1000)), "yük " + percent(point.load), format(point.temperature, " °C"), gb(point.memory) + " GB"].join(" · ")
      : "Son 1 saat";
  }

  function renderCards(gpus) {
    const box = $("noc-cards"), shown = gpus.map((gpu) => {
      const card = cardFor(gpu), last = card.points.at(-1)?.at ?? 0;
      card.points.push(...(gpu.history || []).filter((point) => point.at > last));
      while (card.points.length && card.points[0].at < Date.now() / 1000 - HOUR) card.points.shift();
      // What is a problem is for the doctor's rules to say, not for this page.
      const finding = report?.findings.find((row) => row.id.startsWith("gpu_") && row.id.endsWith(":" + gpu.index));
      card.root.dataset.level = finding ? finding.severity : "";
      card.state.textContent = finding ? finding.title.replace(/^GPU\d+ /, "").replace(/^./, (letter) => letter.toLocaleUpperCase("tr"))
        : gpu.utilization > 5 ? "Çalışıyor" : gpu.used > 1500 ? "Model yüklü, bekliyor" : "Boşta";
      card.figures = {load: percent(gpu.utilization), temperature: format(gpu.temperature, " °C"),
        memory: gb(gpu.used) + " / " + gb(gpu.total) + " GB", power: format(gpu.power, " W"), fan: percent(gpu.fan)};
      for (const [key, text] of Object.entries(card.figures)) Motion.digits(card.values[key], text);
      card.plots.setAttribute("aria-label", "GPU " + gpu.index + ", son bir saatin yükü ve sıcaklığı. Yön tuşlarıyla gez.");
      draw(card);
      return card.root;
    });
    if (!shown.length) shown.push(node("p", "Ekran kartları okunamıyor.", "noc-box noc-none"));
    if (shown.length !== box.children.length || shown.some((el, index) => el !== box.children[index])) box.replaceChildren(...shown);
  }

  /* ---- models and requests ---- */

  function renderModels(rows) {
    const known = new Map(rows.map((row) => [row.model, row]));
    const names = [...new Set([...known.keys(), ...Object.keys(statuses).filter((name) => !["stopped", "unloaded", "unknown"].includes(stateOf(name)))])];
    keep($("noc-models"), names, (name) => name, (name) => {
      const el = node("div", null, "noc-row");
      const text = node("div");
      text.append(node("strong", name), node("small"));
      el.append(text, node("span", "", "noc-word"), armed("Kaldır", () => modelAction(name, "unload")));
      return el;
    }, (el, name) => {
      const row = known.get(name) || {}, state = row.state || stateOf(name), ready = loadedStates.has(state);
      const facts = [];
      if (row.memory_mib) facts.push(gb(row.memory_mib) + " GB");
      if (row.engine_decode) facts.push(format(row.engine_decode, " token/sn"));
      if (row.waiting) facts.push(format(row.waiting) + " istek sırada");
      el.querySelector("small").textContent = ready ? facts.join(" · ") : "";
      el.querySelector(".noc-word").textContent = stateNames[state] || state;
      el.dataset.level = state === "failed" ? "critical" : "";
    }, "Yüklü model yok.");
    const picker = $("noc-picker"), choices = (config?.models || []).map((model) => model.name).filter((name) => !names.includes(name));
    if (picker.dataset.choices !== choices.join("\n") && document.activeElement !== picker) {
      const chosen = picker.value;
      picker.replaceChildren(new Option("Yüklenecek modeli seç", ""), ...choices.map((name) => new Option(name, name)));
      if (choices.includes(chosen)) picker.value = chosen;
      picker.dataset.choices = choices.join("\n");
    }
  }

  function renderLive() {
    $("noc-live-count").textContent = inflight.size || "";
    keep($("noc-live"), [...inflight.values()], (item) => item.id, (item) => {
      const el = node("div", null, "noc-row"), text = node("div");
      text.append(node("strong", item.model), node("small", item.req_path));
      el.append(text, node("time"), armed("İptal et", () => api("inflight/" + encodeURIComponent(item.id) + "/cancel", "POST")));
      return el;
    }, (el, item) => {
      el.querySelector("time").textContent = seconds(Math.max(0, (Date.now() - new Date(item.timestamp)) / 1000));
    }, streaming ? "Süren istek yok." : "İstek akışı yeniden bağlanıyor.");
  }

  let newest = "";
  async function renderRecent() {
    let rows;
    try { rows = (await api("activity?page=1")).data || []; }
    catch (error) {
      $("noc-recent-sum").textContent = "";
      $("noc-recent").replaceChildren(node("p", "İstek kaydı okunamıyor.", "noc-none"));
      return;
    }
    const fine = (row) => row.resp_status_code >= 200 && row.resp_status_code < 300;
    const failed = rows.filter((row) => !fine(row)).length;
    $("noc-recent-sum").textContent = rows.length ? "son " + rows.length + " istekte " + (failed ? failed + " hata" : "hata yok") : "";
    if (!rows.length) return $("noc-recent").replaceChildren(node("p", "Henüz istek kaydı yok.", "noc-none"));
    const table = node("table"), head = node("tr"), body = node("tbody"), top = node("thead");
    for (const name of ["Saat", "Model", "Sonuç", "Çıktı", "Hız", "Süre"]) {
      const cell = node("th", name);
      cell.scope = "col";
      head.append(cell);
    }
    for (const row of rows) {
      const tokens = row.tokens || {}, line = node("tr"), positive = (value) => value > 0 ? value : null;
      const values = [activityTime(row.timestamp), row.model, fine(row) ? "Tamam" : "Hata " + row.resp_status_code,
        format(positive(tokens.output_tokens), " token"), format(positive(tokens.tokens_per_second), " token/sn"),
        row.duration_ms < 1000 ? format(row.duration_ms, " ms") : format(row.duration_ms / 1000, " sn", 1)];
      line.append(...values.map((value) => node("td", value)));
      if (!fine(row)) line.dataset.level = "critical";
      markFresh(line, row, newest);
      body.append(line);
    }
    newest = rows.reduce((last, row) => row.timestamp > last ? row.timestamp : last, newest);
    top.append(head);
    table.append(top, body);
    const scroll = $("noc-recent").scrollTop;
    $("noc-recent").replaceChildren(table);
    $("noc-recent").scrollTop = scroll;
  }

  /* ---- the doctor's part ---- */

  let shownFindings = null;
  function renderReport() {
    const list = $("noc-findings"), findings = report?.findings || [];
    const before = shownFindings;
    shownFindings = new Set(findings.map((row) => row.id));
    const rows = findings.map((row) => {
      const item = node("li"), level = Object.hasOwn(levels, row.severity) ? row.severity : "info";
      item.dataset.level = level;
      if (before && !before.has(row.id)) item.className = "fresh";
      item.append(node("small", levels[level]), node("strong", row.title), node("p", row.evidence), node("p", row.advice));
      return item;
    });
    rows.push(...(report?.unknown || []).map((row) => {
      const item = node("li");
      item.append(node("small", "Bakılamadı"), node("strong", row.name), node("p", row.reason));
      return item;
    }));
    if (doctorError) rows.unshift(Object.assign(node("li", doctorError), {className: "error"}));
    if (!rows.length) rows.push(node("li", report ? "Bulgu yok." : "Ölçülüyor.", "noc-none"));
    list.replaceChildren(...rows);
    if (!report) return;

    const {own, containers, backup, gate} = report.services, numbers = report.numbers;
    const services = own ? Object.entries(own).map(([unit, state]) => {
      const box = fact(units[unit] || unit, unitStates[state] || state);
      if (state !== "active") box.dataset.level = "critical";
      return box;
    }) : [fact("Servisler", "—", "Bakılamadı")];
    if (containers) {
      const running = containers.filter((row) => row.state === "running");
      services.push(fact("Konteynerler", running.length + " / " + containers.length + " çalışıyor"));
    }
    if (backup) services.push(fact("Son yedek", backup.hours == null ? "Yok" : backup.hours < 1 ? "Az önce" : format(backup.hours) + " saat önce", backup.error || ""));
    $("noc-services").replaceChildren(...services);

    const memory = numbers.memory, load = numbers.load_1_5_15, machine = [];
    if (load && numbers.cpu_cores) machine.push(fact("İşlemci", format(load[0], "", 1) + " / " + numbers.cpu_cores + " çekirdek", "", Math.min(100, 100 * load[0] / numbers.cpu_cores)));
    if (memory) machine.push(fact("Bellek", gb(memory.available_mb) + " GB boş", "", 100 - memory.available_pct));
    for (const disk of numbers.disks || []) {
      if (disk.total_gb > 2) machine.push(fact("Disk " + disk.mount, format(disk.free_gb) + " GB boş", "", 100 - disk.free_pct));
    }
    $("noc-uptime").textContent = numbers.uptime_days == null ? ""
      : numbers.uptime_days < 1 ? format(numbers.uptime_days * 24) + " saattir açık" : format(numbers.uptime_days) + " gündür açık";
    $("noc-machine").replaceChildren(...(machine.length ? machine : [fact("Ölçümler", "—", "Bakılamadı")]));

    $("noc-gate").replaceChildren(...(gate ? [
      node("strong", format(gate.refused)),
      node("p", gate.refused ? "sertifikasız bağlantı reddedildi, " + format(gate.sources) + " ayrı adresten" : "sertifikasız bağlantı gelmedi"),
      node("p", gate.answered ? "Eşleşmiş telefonlara " + format(gate.answered) + " cevap" : "Eşleşmiş telefon bağlanmadı"),
    ] : [node("p", "Bakılamadı.", "noc-none")]));
  }

  async function measure() {
    if (measuring || !open()) return;
    measuring = $("noc-measure").disabled = true;
    clearTimeout(doctorTimer);
    try {
      report = await api("health-report", "POST");
      doctorError = "";
    } catch (error) {
      doctorError = error.message + (report ? " Gösterilenler eski ölçüm." : "");
    }
    measuring = $("noc-measure").disabled = false;
    renderReport();
    renderVerdict();
    if (open()) doctorTimer = setTimeout(measure, DOCTOR_EVERY);
  }

  /* ---- the sentence that can be read from across the room ---- */

  function renderVerdict() {
    const now = new Date(), age = sampledAt ? Math.round(now / 1000 - sampledAt) : null;
    const waiting = age === null && now - opened < 10_000, old = !waiting && (age === null || age > OLD_AFTER);
    let level, text, detail = [];
    if (old) {
      level = "critical";
      text = "Panelden yeni ölçüm gelmiyor";
      detail.push(age === null ? "Henüz hiç ölçüm alınamadı" : "Gösterilenler " + short.format(new Date(sampledAt * 1000)) + " ölçümü");
    } else if (routerOnline === false) {
      level = "critical";
      text = "Yönlendirici cevap vermiyor";
      detail.push("Modeller şu an kullanılamaz");
    } else if (!report) {
      level = "unknown";
      text = doctorError ? "Doktora ulaşılamıyor" : "Ölçülüyor";
    } else {
      const blind = report.unknown.length + (doctorError ? 1 : 0);
      level = healthLevel(report.findings, blind);
      text = healthSentence(report.findings, blind);
    }
    if (report) detail.push("Doktor " + report.at.slice(11, 16) + " ölçtü");
    if ($("noc-lamp").dataset.level !== level) {
      $("noc-lamp").dataset.level = $("noc-verdict").dataset.level = level;
      if (!Motion.still.matches) $("noc-lamp").animate([{clipPath: "inset(0 50%)"}, {clipPath: "inset(0)"}], {duration: 700, easing: "cubic-bezier(.22,1,.36,1)"});
    }
    if ($("noc-verdict").textContent !== text) {  // a live region: only news is news
      $("noc-verdict").textContent = text;
      if (!Motion.still.matches) $("noc-verdict").animate([{opacity: 0, filter: "blur(6px)"}, {opacity: 1, filter: "none"}], {duration: 420, easing: "ease-out"});
    }
    if (vista.open && WORSE[level] > seen) vista.stop();  // new trouble; what was known when it was opened may stay
    seen = WORSE[level];
    vista.show({
      verdict: text, detail: detail.join(" · "),
      points: [...cards.values()].map((card) => card.points),
      boards: [...cards.values()].map((card) => ({name: card.title.firstChild.data, values: [card.figures.load, card.figures.temperature, card.figures.power]})),
      live: writing(), tokens: inflight.size ? tokens || 40 : 0,
    });
    if (document.fullscreenElement && calm(level) && !vista.open && Date.now() - touched > QUIET) vista.start();
    $("noc-detail").textContent = detail.join(" · ");
    $("noc-grid").classList.toggle("noc-old", old);
    $("noc-clock").replaceChildren(node("strong", clock.format(now)), node("small", dayText.format(now)));
  }

  /* ---- the landscape for when nothing is wrong ---- */

  const QUIET = 180_000;  // in full screen the landscape comes by itself after three minutes without a touch
  const WORSE = {good: 0, unknown: 1, warning: 1, critical: 2};
  let touched = Date.now(), tokens = 0, seen = 0;
  const calm = (level) => level === "good";
  const vista = Vista($("noc-vista"), () => { touched = Date.now(); vista.stop(); });
  for (const sign of ["pointermove", "pointerdown", "keydown"]) addEventListener(sign, () => { touched = Date.now(); }, {passive: true});
  function writing() {
    const names = [...new Set([...inflight.values()].map((item) => item.model))];
    return names.length ? names.join(", ") + " yazıyor" + (inflight.size > 1 ? ", " + inflight.size + " istek" : "") : "";
  }
  $("noc-view").onclick = () => vista.start();  // by hand always: it shows the sentence about the trouble too

  function tick() {
    renderVerdict();
    renderLive();
  }

  async function start() {
    clearInterval(tickTimer);
    clearTimeout(doctorTimer);
    if (!open()) {
      if (page !== "noc") vista.stop();
      if (page !== "noc" && document.fullscreenElement) document.exitFullscreen();
      return;
    }
    opened = Date.now();
    overview();
    tickTimer = setInterval(tick, 1000);
    tick();
    measure();
    renderRecent();
    try {
      for (const [uuid, points] of Object.entries(await api("gpu-hour"))) {
        if (cards.has(uuid)) cards.get(uuid).points = points;
        else hours[uuid] = points;
      }
      cards.forEach(draw);
    } catch { /* the overview brings the last minutes by itself */ }
  }

  const hours = {};
  window.addEventListener("panel-overview", (event) => {
    if (!open()) return;
    if (event.detail) {
      sampledAt = event.detail.sampled_at || sampledAt;
      const gpus = event.detail.gpus || [];
      for (const gpu of gpus) {
        if (hours[gpu.uuid]) {
          cardFor(gpu).points = hours[gpu.uuid];
          delete hours[gpu.uuid];
        }
      }
      renderCards(gpus);
      renderModels(event.detail.active || []);
      tokens = (event.detail.active || []).reduce((sum, row) => sum + (row.engine_decode || 0), 0);
      renderRecent();
    }
    renderVerdict();
  });
  window.addEventListener("inflight-changed", (event) => {
    streaming = event.detail;
    if (open()) renderLive();
  });
  window.addEventListener("panel-page", start);
  document.addEventListener("visibilitychange", start);

  $("noc-measure").onclick = measure;
  $("noc-full").onclick = () => document.fullscreenElement ? document.exitFullscreen()
    : document.documentElement.requestFullscreen().catch(() => tell("Tarayıcı tam ekrana izin vermedi; F11 ile dene."));
  document.addEventListener("fullscreenchange", () => { $("noc-full").textContent = document.fullscreenElement ? "Tam ekrandan çık" : "Tam ekran"; });
  $("noc-load").onsubmit = async (event) => {
    event.preventDefault();
    const submit = event.currentTarget.querySelector("button"), name = $("noc-picker").value;
    if (!name) return;
    submit.disabled = true;
    try { await modelAction(name, "load"); } finally { submit.disabled = false; }
  };
  const routerAction = (path, done) => async () => { await api(path, "POST"); tell(done); await overview(); };
  $("noc-router").append(armed("Hepsini kaldır", routerAction("router/unload", "Bütün modeller kaldırıldı.")),
    armed("Yönlendiriciyi yeniden başlat", routerAction("restart", "Yönlendirici yeniden başladı.")));
  if (page === "noc") start();
})();
