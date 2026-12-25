"use strict";

const $ = (id) => document.getElementById(id);
const pages = {overview: "Genel bakış", history: "Geçmiş istatistikler", models: "Model kitaplığı", chat: "Sohbet", lab: "Model testi", downloads: "İndirmeler", activity: "Aktivite", router: "Router", health: "Sağlık", noc: "NOC"};
const families = {"llama-server": "llama.cpp", vllm: "vLLM", raw: "Özel komut"};
const stateNames = {ready: "Yüklü", loaded: "Yüklü", running: "Yüklü", sleeping: "Uyuyor", starting: "Yükleniyor", loading: "Yükleniyor", stopping: "Durduruluyor", stopped: "Kapalı", unloaded: "Kapalı", failed: "Hata", unknown: "Bilinmiyor"};
const loadedStates = new Set(["ready", "loaded", "running", "sleeping"]);
const colors = {llama: "#f1b65a", vllm: "#86d3b5"};
const drawer = $("drawer");
const modelForm = $("model-form");
const codeForm = $("code-form");
let config, paths = {}, statuses = {}, active = {}, page = "", selection = {}, modelTab = "", activityPage = 1;
let locks = new Set(), logController, catalog, toastTimer;
let rawBase, configSaving = false;
let requestSerial = 0, eventSource, family = "llama-server", routerOnline;
const inflight = new Map();

function node(tag, content, className) {
  const el = document.createElement(tag);
  if (content !== undefined && content !== null) el.textContent = content;
  if (className) el.className = className;
  return el;
}

function button(label, action, options = {}) {
  const el = node("button", label, options.className);
  el.type = "button";
  el.disabled = Boolean(options.disabled);
  el.onclick = action;
  return el;
}

async function api(path, method = "GET", body) {
  const headers = method === "GET" ? {} : {"Content-Type": "application/json", "X-Llama-Swap-Admin": "1"};
  const response = await fetch("/api/" + path, {
    method, headers, cache: "no-store", body: body === undefined ? undefined : JSON.stringify(body),
  });
  const result = await response.json().catch(() => null);
  if (!response.ok) {
    const detail = result?.detail;
    throw new Error(typeof detail === "string" ? detail : detail ? JSON.stringify(detail) : "İşlem başarısız (" + response.status + ").");
  }
  return result;
}

async function readServerEvents(response, consume) {
  if (!response.ok) {
    const error = await response.json().catch(() => null);
    const detail = typeof error?.detail === "string" ? error.detail : error?.error?.message;
    throw new Error(detail || "İstek başarısız (" + response.status + ").");
  }
  if (response.headers.get("content-type")?.includes("application/json")) {
    consume(await response.json());
    return;
  }
  if (!response.body) throw new Error("Sunucu bir yanıt akışı açmadı.");
  let buffer = "", lines = [];
  function collect(line) {
    if (line.startsWith("data:")) lines.push(line.slice(5).trimStart());
    if (line || !lines.length) return;
    const data = lines.join("\n");
    lines = [];
    if (data === "[DONE]") consume(null);
    else consume(JSON.parse(data));
  }
  const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
  try {
    for (;;) {
      const {done, value} = await reader.read();
      if (done) break;
      buffer += value;
      let end;
      while ((end = buffer.indexOf("\n")) !== -1) {
        const line = buffer.slice(0, end).replace(/\r$/, "");
        buffer = buffer.slice(end + 1);
        collect(line);
      }
    }
    if (buffer) collect(buffer.replace(/\r$/, ""));
    collect("");
  } finally {
    await reader.cancel().catch(() => {});
  }
}

function engineRate(result) {
  const rate = result.timings?.predicted_per_second ?? result.timings?.decode_tok_s;
  if (Number.isFinite(rate) && rate > 0) return {value: rate, source: "llama.cpp"};
  const interval = result.metrics?.mean_itl_ms;
  if (Number.isFinite(interval) && interval > 0) return {value: 1000 / interval, source: "vLLM"};
  return null;
}

async function copyText(text, confirmation) {
  try {
    if (navigator.clipboard) {
      await navigator.clipboard.writeText(text);
    } else {
      const field = node("textarea", text, "sr-only");
      field.readOnly = true;
      const focused = document.activeElement;
      document.body.append(field);
      try {
        field.select();
        if (!document.execCommand("copy")) throw new Error("Metni seçerek kopyalayabilirsin.");
      } finally {
        field.remove();
        focused?.focus({preventScroll: true});
      }
    }
    tell(confirmation);
  } catch (error) { tell(error.message); }
}

function tell(text) {
  const el = $("notice");
  el.textContent = text;
  el.hidden = false;
  el.classList.remove("going");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => {
    el.classList.add("going");
    toastTimer = setTimeout(() => { el.hidden = true; }, 200);
  }, 6500);
}

function metric(label, value) {
  const el = node("div", null, "metric");
  el.append(node("small", label), node("strong", value));
  return el;
}

function format(value, suffix = "", digits = 0) {
  return value == null || value === "" || !Number.isFinite(Number(value))
    ? "—" : Number(value).toLocaleString("tr-TR", {maximumFractionDigits: digits}) + suffix;
}

function bytes(size) {
  if (size == null) return "—";
  if (size >= 1e9) return format(size / 1e9, " GB", 2);
  return format(size / 1e6, " MB", 1);
}

function progress(value, max, label) {
  const el = node("progress");
  el.max = max;
  if (value != null && Number.isFinite(Number(value))) el.value = value;
  el.setAttribute("aria-label", label);
  return el;
}

function empty(message) {
  return node("div", message, "empty");
}

function stateOf(id) {
  const item = statuses[id];
  return (typeof item === "string" ? item : item?.value || item?.state || "unknown").toLowerCase();
}

function badge(state) {
  const accent = loadedStates.has(state) ? " ready"
    : ["starting", "loading", "stopping", "failed"].includes(state) ? " pending" : "";
  return node("span", stateNames[state] || state, "state" + accent);
}

function familyTag(backend) {
  return node("span", families[backend] || backend, "tag " + backend);
}

function updateSampleState(sampledAt, boards) {
  const flag = $("sample-state");
  flag.hidden = !sampledAt || !boards.length;
  const age = Math.max(0, Math.floor(Date.now() / 1000 - sampledAt));
  flag.classList.toggle("pending", age > 20);
  $("sample-age").textContent = age > 20 ? "Son ölçüm " + age + " sn önce" : "Canlı · " + age + " sn";
}

let gpuHistory = [];
let gpuBoards = [];
let gpuMetric = "memory";
let gpuCursor = null;
// The stone lies on the first card's line where "now" is and rolls to the place that is being read.
const gpuStone = Motion.follow(1, Motion.roll, () => drawGpuPlot());
function paletteColors() {
  const css = getComputedStyle(document.documentElement);
  return ["--accent", "--graph-second", "--good", "--error"].map((key) => css.getPropertyValue(key).trim());
}
const gpuPlot = $("gpu-plot");
const timeFormat = new Intl.DateTimeFormat("tr-TR", {hour: "2-digit", minute: "2-digit", second: "2-digit"});
const dayTimeFormat = new Intl.DateTimeFormat("tr-TR", {day: "numeric", month: "short", hour: "2-digit", minute: "2-digit"});

function plotValue(sample, board) {
  if (!sample) return null;
  if (gpuMetric === "load") return sample.load;
  return sample.memory == null || !Number(board.total) ? null : sample.memory / Number(board.total) * 100;
}

function drawGpuPlot() {
  const gpuPalette = paletteColors();
  const width = gpuPlot.clientWidth;
  const height = gpuPlot.clientHeight;
  if (!width || !height) return;
  const scale = devicePixelRatio || 1;
  gpuPlot.width = width * scale;
  gpuPlot.height = height * scale;
  const ctx = gpuPlot.getContext("2d");
  ctx.scale(scale, scale);
  ctx.font = "11px ui-monospace, monospace";
  const frame = {left: 42, right: width - 13, top: 14, bottom: height - 26};
  const gridHeight = frame.bottom - frame.top;
  const gridWidth = frame.right - frame.left;
  const range = gpuHistory.length ? [gpuHistory[0], gpuHistory.at(-1)] : [0, 0];
  const toX = at => frame.left + gridWidth * (at - range[0]) / (range[1] - range[0] || 1);
  const highest = Math.max(0, ...gpuBoards.flatMap(board =>
    (board.history || []).map(point => plotValue(point, board) ?? 0)));
  const maxValue = [5, 10, 25, 50, 75, 100].find(limit => highest <= limit) || 100;
  const toY = value => frame.bottom - Math.max(0, Math.min(maxValue, value)) * gridHeight / maxValue;
  const length = range[1] - range[0];
  const window = length >= 60 ? "Son " + Math.round(length / 60) + " dk" : "Son " + length + " sn";
  $("gpu-plot-window").textContent = length ? window + " · ortak ölçek 0–" + maxValue + "%" : "Yeni ölçümler toplanıyor";

  const theme = getComputedStyle(document.documentElement);
  ctx.fillStyle = theme.getPropertyValue("--dim").trim();
  ctx.strokeStyle = theme.getPropertyValue("--line").trim();
  ctx.textAlign = "right";
  for (let i = 5; i >= 0; i -= 1) {
    const tick = i * maxValue / 5;
    const y = toY(tick);
    ctx.fillText(tick + "%", 35, y + 3);
    ctx.beginPath();
    ctx.moveTo(frame.left, y);
    ctx.lineTo(frame.right, y);
    ctx.stroke();
  }
  ctx.textAlign = "left";
  if (range[1]) {
    const labels = range[0] === range[1] ? [range[0]]
      : width > 490 ? [range[0], (range[0] + range[1]) / 2, range[1]] : range;
    labels.forEach((at, i) => {
      const label = timeFormat.format(at * 1000);
      const half = ctx.measureText(label).width / 2;
      const x = i === 0 && range[0] === range[1] ? frame.right : toX(at);
      ctx.fillText(label, Math.min(Math.max(x - half, 0), width - 2 * half), height - 6);
    });
  }
  gpuBoards.forEach((board, i) => {
    ctx.strokeStyle = gpuPalette[i % gpuPalette.length];
    ctx.lineWidth = 1.75;
    ctx.setLineDash(i % 2 ? [6, 4] : []);
    ctx.beginPath();
    let previous;
    for (const point of board.history || []) {
      const value = plotValue(point, board);
      if (value == null) { previous = undefined; continue; }
      const x = toX(point.at);
      if (previous == null || point.at - previous > 28) ctx.moveTo(x, toY(value));
      else ctx.lineTo(x, toY(value));
      previous = point.at;
    }
    ctx.stroke();
  });
  ctx.setLineDash([]);

  const selected = gpuCursor ?? gpuHistory.at(-1);
  const line = (gpuBoards[0]?.history || []).map((point) => [toX(point.at), plotValue(point, gpuBoards[0])]).filter((point) => point[1] != null);
  if (line.length > 1) {
    gpuStone.to((toX(selected) - frame.left) / gridWidth);
    const x = frame.left + gridWidth * gpuStone.value, after = Math.max(1, line.findIndex((point) => point[0] >= x)) || line.length - 1;
    const [a, b] = [line[after - 1], line[after]], value = a[1] + (b[1] - a[1]) * Math.min(1, Math.max(0, (x - a[0]) / (b[0] - a[0] || 1)));
    Scene.drawStone(ctx, x, toY(value) - 9, 8.5, Scene.turnAfter(x, 8.5), theme.getPropertyValue("--dim").trim(), "255,255,255", 0.45);
  }
  const readout = $("gpu-plot-readout");
  if (selected == null) {
    readout.textContent = "Grafik için ölçüm bekleniyor.";
    return;
  }
  const readings = gpuBoards.map((board, i) => {
    const value = plotValue(board.history?.find(point => point.at === selected), board);
    if (gpuCursor != null && value != null) {
      ctx.beginPath();
      ctx.fillStyle = gpuPalette[i % gpuPalette.length];
      ctx.arc(toX(selected), toY(value), 3, 0, 2 * Math.PI);
      ctx.fill();
    }
    return "GPU " + board.index + " " + format(value, "%", 1);
  });
  if (gpuCursor != null) {
    ctx.strokeStyle = "#a7aa97";
    ctx.lineWidth = .65;
    ctx.beginPath();
    ctx.moveTo(toX(selected), frame.top);
    ctx.lineTo(toX(selected), frame.bottom);
    ctx.stroke();
  }
  const label = timeFormat.format(selected * 1000) + "   ·   " + readings.join("   /   ");
  if (readout.textContent !== label) readout.textContent = label;
}

function renderGPUs(boards) {
  gpuBoards = boards;
  gpuHistory = [...new Set(boards.flatMap(board => (board.history || []).map(point => point.at)))].sort((a, b) => a - b);
  if (gpuCursor != null && !gpuHistory.includes(gpuCursor)) gpuCursor = null;
  const totals = boards.filter(board => Number.isFinite(Number(board.used)) && Number(board.total) > 0);
  let used = 0, capacity = 0;
  for (const board of totals) {
    used += Number(board.used);
    capacity += Number(board.total);
  }
  Motion.digits($("summary-memory"), capacity ? format(used / 1024, " GiB", 1) : "—");
  $("summary-memory-detail").textContent = capacity ? format(capacity / 1024, " GiB kapasite") + " · " + boards.length + " GPU" : "";
  const power = boards.map(b=>Number(b.power));
  const temps = boards.map(b=>Number(b.temperature)).filter(Number.isFinite);
  Motion.digits($("watts"), power.length && power.every(Number.isFinite) ? format(power.reduce((a,b)=>a+b), " W", 1) : "—");
  $("degrees").textContent = temps.length ? "En sıcak GPU " + format(Math.max(...temps)," °C") : "";
  $("gpu-legend").replaceChildren(...boards.map((board, i) => {
    const label = node("span", "GPU " + board.index, i % 2 ? "trace trace-alt" : "trace");
    return label;
  }));
  $("gpus").replaceChildren(...(boards.length ? boards.map(board => {
    const row = node("div", null, "device-row");
    const title = node("div", null, "device-name");
    title.append(node("strong", "GPU " + board.index), node("small", board.name.replace("NVIDIA ", "")));
    row.append(title, metric("VRAM", format(board.used, " MiB")), metric("Yük", format(board.utilization, "%")),
      metric("Sıcaklık", format(board.temperature, " °C")), metric("Güç", format(board.power, " W", 1)));
    return row;
  }) : [empty("GPU ölçümü bekleniyor.")]));
  drawGpuPlot();
}

function setGpuCursor(index) {
  if (!gpuHistory.length) return;
  gpuCursor = gpuHistory[Math.max(0, Math.min(gpuHistory.length - 1, index))];
  drawGpuPlot();
}

new ResizeObserver(drawGpuPlot).observe(gpuPlot);
gpuPlot.addEventListener("pointermove", event => {
  const x = (event.offsetX - 42) / Math.max(1, gpuPlot.clientWidth - 55);
  const at = gpuHistory[0] + (gpuHistory.at(-1) - gpuHistory[0]) * x;
  const index = gpuHistory.findIndex((point, i) => i === gpuHistory.length - 1 || (point + gpuHistory[i + 1]) / 2 >= at);
  setGpuCursor(index);
});
gpuPlot.addEventListener("pointerleave", () => { gpuCursor = null; drawGpuPlot(); });
gpuPlot.addEventListener("keydown", event => {
  if (!["ArrowLeft", "ArrowRight", "Home", "End"].includes(event.key)) return;
  event.preventDefault();
  const index = gpuCursor == null ? gpuHistory.length - 1 : gpuHistory.indexOf(gpuCursor);
  setGpuCursor(event.key === "Home" ? 0 : event.key === "End" ? gpuHistory.length - 1
    : index + (event.key === "ArrowLeft" ? -1 : 1));
});
$("gpu-mode").querySelectorAll("button").forEach(button => button.onclick = () => {
  gpuMetric = button.dataset.metric;
  $("gpu-mode").querySelectorAll("button").forEach(item => item.setAttribute("aria-pressed", String(item === button)));
  drawGpuPlot();
});

$("load-picked").onclick = async function() {
  if (!$("picker").value) return;
  this.disabled = $("picker").disabled = true;
  this.textContent = "Yükleniyor…";
  try { await modelAction($("picker").value, "load"); }
  finally { this.disabled = $("picker").disabled = false; this.textContent = "Yükle"; }
};
$("copy-api").onclick = () => {
  const url = location.origin + "/v1";
  copyText(url, "Kopyalandı · " + url);
};
function renderActive(rows) {
  $("quick").hidden = rows.length > 0;
  active = Object.fromEntries(rows.map((item) => [item.model, item]));
  $("active-models").replaceChildren(...(rows.length ? rows.map((item) => {
    const model = config?.models.find((m) => m.name === item.model);
    const card = node("article", null, "active-card");
    const header = node("div", null, "section-head");
    const title = node("div", null, "active-title");
    title.append(node("h3", item.model));
    if (model) title.append(node("small", families[model.backend] || model.backend));
    header.append(title, badge(item.state));
    const measurements = [
      ["Model süreci VRAM", item.memory_mib, " MiB"],
      ["KV kullanım oranı", item.kv_utilization == null ? null : 100 * item.kv_utilization, "%", 1],
      ["İlk token", item.ttft_ms, " ms"],
      ["Motor üretim hızı", item.engine_decode, " tok/sn", 1],
      ["Bağlam", model?.fields?.context || model?.fields?.["max-model-len"], " token"],
    ];
    const stats = node("div", null, "stat-grid");
    for (const [label, value, unit, digits] of measurements) {
      if (value != null && value !== "") stats.append(metric(label, format(value, unit, digits)));
    }
    if (item.processing != null || item.waiting != null) {
      stats.append(metric("İşleniyor / kuyruk", [item.processing, item.waiting].map(v => format(v)).join(" / ")));
    }
    card.append(header);
    if (stats.childElementCount) card.append(stats);
    else card.append(node("p", "Model hazır olduğunda ölçümler burada görünür.", "active-note"));
    if (model) {
      const controls = node("div", null, "controls active-actions");
      if (!model.embeddings) {
        if (loadedStates.has(item.state)) controls.append(button("Sohbet et", () => openChat(model.name)));
        controls.append(button("Test et", () => openLab(model.name)));
      }
      controls.append(button("Telemetri", () => openDrawer(model, {tab: "stats"})));
      card.append(controls);
    }
    return card;
  }) : []));
}

function renderLibrary() {
  if (!config) return;
  const query = $("model-search").value.trim().toLowerCase();
  const tabs = Object.entries(families).filter(([backend]) => backend !== "raw" || config.models.some((model) => model.backend === backend));
  if (!tabs.some(([backend]) => backend === family)) family = "llama-server";
  const tabBar = $("family-tabs");
  if (tabBar.children.length !== tabs.length) {
    tabBar.replaceChildren(...tabs.map(([backend, label]) => {
      const tab = button(label, () => { family = backend; renderLibrary(); });
      tab.dataset.family = backend;
      return tab;
    }));
  }
  for (const tab of tabBar.children) {
    const backend = tab.dataset.family;
    tab.textContent = families[backend] + " · " + config.models.filter((model) => model.backend === backend).length;
    tab.setAttribute("aria-pressed", String(backend === family));
  }
  const all = config.models.filter((model) => model.backend === family);
  const matches = all.filter((item) => [item.name, item.path, ...(item.aliases || [])].some((value) => value?.toLowerCase().includes(query)));
  $("model-count").textContent = matches.length + " / " + all.length + " model";
  const models = matches;
    const list = node("div", null, "model-list");
    for (const model of models) {
      const row = node("article", null, "model-row");
      const text = node("div");
      const heading = node("div", null, "model-title");
      const state = stateOf(model.name);
      heading.append(node("h3", model.name), badge(state));
      if (model.tuned) {
        const tuned = node("span", "Canlı ayar", "state");
        tuned.title = "Bu modelin istekleri, istemcinin gönderdiği değerlerin üzerine canlı ayarlarla çalışır.";
        heading.append(tuned);
      }
      const location = node("p", model.path || model.cmd);
      location.title = model.path || model.cmd;
      text.append(heading, location);
      const controls = node("div", null, "controls");
      const running = loadedStates.has(state);
      const changing = ["starting", "stopping", "loading"].includes(state);
      const loading = !running && (locks.has(model.name) || ["starting", "loading"].includes(state));
      const toggle = button(loading ? "Yükleniyor…" : running ? "Boşalt" : "Yükle", () => modelAction(model.name, running ? "unload" : "load"), {disabled: changing || locks.has(model.name)});
      if (!running) toggle.dataset.task = "load";
      controls.append(
        toggle,
        button("Klonla", () => openDrawer(model, {clone: true})),
        button("Düzenle", () => openDrawer(model)),
      );
      if (!model.embeddings) {
        controls.prepend(button("Test et", () => openLab(model.name)));
        if (running) controls.prepend(button("Sohbet et", () => openChat(model.name)));
      }
      row.append(text, controls);
      list.append(row);
    }
  $("model-groups").replaceChildren(models.length ? list : empty("Eşleşen model yok."));
}

function openChat(model) {
  location.hash = "#chat";
  window.dispatchEvent(new CustomEvent("chat-model", {detail: model}));
}

function openLab(model) {
  location.hash = "#lab";
  window.dispatchEvent(new CustomEvent("lab-select", {detail: model}));
}

async function overview() {
  try {
    const [status, stats] = await Promise.allSettled([api("status"), api("overview")]);
    const online = status.status === "fulfilled";
    const connectionChanged = routerOnline !== online;
    const statesChanged = online && JSON.stringify(status.value) !== JSON.stringify(statuses);
    routerOnline = online;
    $("connection").textContent = online ? "Router bağlı" : "Router erişilemiyor";
    $("connection-dot").classList.toggle("online", online);
    if (statesChanged) {
      statuses = status.value;
      if (page === "models") renderLibrary();
    }
    if (statesChanged || connectionChanged) window.dispatchEvent(new Event("model-status-changed"));
    if (stats.status === "fulfilled") {
      renderGPUs(stats.value.gpus || []);
      updateSampleState(stats.value.sampled_at, stats.value.gpus || []);
      renderActive(stats.value.active || []);
      sayState(stats.value.active || []);
    }
    window.dispatchEvent(new CustomEvent("panel-overview", {detail: stats.status === "fulfilled" ? stats.value : null}));
  } catch (error) {
    tell(error.message);
  }
}

/** One sentence about the server; the stone on the hill and the one in the corner stand for the same. */
let hill;
function sayState(rows) {
  const starting = Object.keys(statuses).find((name) => ["starting", "loading"].includes(stateOf(name)));
  const loaded = Object.keys(statuses).filter((name) => loadedStates.has(stateOf(name))), writing = rows.find((row) => row.processing > 0);
  const text = !routerOnline ? "Yönlendirici cevap vermiyor" : starting ? starting + " yükleniyor" : writing ? writing.model + " yazıyor"
    : loaded.length > 1 ? loaded.length + " model hazır" : loaded.length ? loaded[0] + " hazır" : "Yüklü model yok";
  if ($("hill-says").textContent !== text) $("hill-says").textContent = text;
  hill ||= Hill.scene($("hill"));
  hill.show(!routerOnline ? 0 : loaded.length ? 1 : 0.3, Boolean(routerOnline && (starting || writing)));
  $("brand-stone").setAttribute("state", !routerOnline ? "down" : starting || writing ? "busy" : "up");
}

async function modelAction(name, action) {
  if (locks.has(name)) return;
  locks.add(name);
  if (action === "load") loadMonitor.begin(name);
  renderLibrary();
  try {
    await api("models/" + action, "POST", {model: name});
    tell(action === "load" ? "Model hazır." : "Model boşaltıldı.");
  } catch (error) {
    tell(error.message);
  } finally {
    locks.delete(name);
    if (action === "load") loadMonitor.end(name);
    await overview();
    renderLibrary();
  }
}

function rawHasChanges() {
  return Boolean(rawBase && $("yaml").value !== rawBase.text);
}

function syncRawEditor() {
  const editor = $("yaml");
  const dirty = rawHasChanges();
  if (config && !dirty && rawBase?.revision !== config.revision) {
    editor.value = config.text;
    rawBase = {revision: config.revision, text: editor.value};
  }
  const stale = dirty && rawBase.revision !== config.revision;
  const status = $("raw-draft-status");
  status.textContent = stale
    ? "Taslak önceki sürüme ait. Düzenlemelerini kopyala, güncel YAML’ı yükle ve değişikliklerini yeniden uygula."
    : "Bu YAML taslağında kaydedilmemiş değişiklikler var.";
  status.hidden = !dirty;
  editor.readOnly = !config || configSaving;
  $("raw-save").disabled = !dirty || stale || configSaving;
  $("raw-discard").hidden = !dirty;
  $("raw-discard").disabled = configSaving;
}

function showConfig(data) {
  config = data;
  const picker = $("picker"), prior = picker.value;
  picker.replaceChildren();
  for (const backend of new Set(data.models.map(m=>m.backend))) {
    const group = document.createElement("optgroup");
    group.label = families[backend] || backend;
    for(const m of data.models.filter(m=>m.backend===backend)) group.append(new Option(m.name,m.name));
    picker.append(group);
  }
  if(data.models.some(m=>m.name===prior)) picker.value=prior;
  syncRawEditor();
  for (const name of ["ttl", "healthCheckTimeout", "globalConcurrencyLimit"]) $("globals").elements[name].value = data[name];
  const filter = $("activity-filter");
  const selected = filter.value;
  filter.replaceChildren(new Option("Tüm modeller", ""), ...data.models.map((m) => new Option(m.name, m.name)));
  filter.value = selected;
  renderLibrary();
  renderRouting();
  if (Object.keys(active).length) renderActive(Object.values(active));
  window.dispatchEvent(new Event("models-changed"));
}

// llama-swap reloads after every save: it stops all models and cuts running answers.
async function confirmReload() {
  let impact;
  try { impact = await api("config/impact"); } catch { impact = {known: false}; }
  if (impact.known === false) {
    return confirm("Kaydetmek llama-swap’ı yeniden yükler. Hangi modellerin yüklü olduğu ve çalışan istek olup olmadığı okunamadı. "
      + "Yüklü modeller durdurulabilir ve süren yanıtlar yarıda kesilebilir. Yine de kaydedilsin mi?");
  }
  if (!impact.loaded && !impact.inflight) return true;
  return confirm("Kaydetmek llama-swap’ı yeniden yükler. " + impact.loaded + " model yüklü, " + impact.inflight
    + " istek çalışıyor. Modeller durdurulur ve süren yanıtlar yarıda kesilir. Yine de kaydedilsin mi?");
}

async function save(action, payload) {
  if (!config) throw new Error("Yapılandırma yükleniyor.");
  if (configSaving) throw new Error("Bir kayıt işlemi sürüyor.");
  const revision = action === "raw" ? rawBase.revision : config.revision;
  if (revision !== config.revision) throw new Error("YAML taslağı önceki sürüme ait. Önce güncel YAML’ı yükle.");
  configSaving = true;
  syncRawEditor();
  try {
    if (!await confirmReload()) throw new Error("Kayıt iptal edildi.");
    const revised = await api("config", "PUT", {revision, action, payload});
    if (action === "raw") rawBase = undefined;
    showConfig(revised);
    tell(revised.reloaded === false
      ? "Yapılandırma kaydedildi. Yeniden yükleme henüz görünmedi, birkaç saniye sonra durumu kontrol edin."
      : "Yapılandırma kaydedildi.");
    overview();
  } finally {
    configSaving = false;
    syncRawEditor();
  }
}

const parameterLabels = {
  "tensor-parallel-size": ["Tensor paralelliği", "Ağırlıkları GPU’lara böler. 1 GPU paralelliği kapatır. 2 GPU iki kartı kullanır ve motor yeniden başlatıldığında uygulanır."],
  dtype: ["Ağırlık / aktivasyon tipi", "Motorun hesaplama tipini seçer. Auto, model yapılandırmasını izler."],
  "attention-backend": ["Attention backend’i", "Attention çekirdeğini seçer. Uygunluk GPU, model ve KV biçimine bağlıdır. Kararsızsan Otomatik’i seç."],
  "kv-cache-dtype": ["KV cache tipi", "Bağlam önbelleğinin biçimi. Daha küçük türler VRAM’i azaltabilir. FP8 cache seçimi, FP8 hesaplama desteği anlamına gelmez."],
  "max-model-len": ["Context sınırı", "İstem ve yanıt için toplam token sınırı. Büyük bağlam daha fazla KV belleği gerektirir."],
  "gpu-memory-utilization": ["GPU bellek hedefi", "Her GPU için vLLM’in planladığı VRAM oranı. İki motor birlikte çalışırken diğer model için pay bırak."],
  "reasoning-parser": ["Akıl yürütme ayrıştırıcısı", "Akıl yürütme alanını model çıktısından ayırır. Model ailesiyle uyumlu bir ayrıştırıcı seç."],
  "tool-call-parser": ["Araç çağrısı ayrıştırıcısı", "Yapılandırılmış araç çağrılarını model çıktısından çıkarır. Otomatik araç seçimi de gelişmiş seçeneklerden etkinleştirilebilir."],
  "speculative-config": ["Spekülatif çıkarım", "JSON ayarı. Model destekliyorsa MTP gibi bir yöntemle birden fazla token tahmin eder."],
  ngl: ["GPU katmanları", "GPU’ya taşınacak katman sayısı. 0 CPU, all tüm katmanlar, auto motorun kararı."],
  context: ["Context sınırı", "0 modelden okur. Büyük bağlam daha fazla KV belleği gerektirir."],
  parallel: ["Eşzamanlı slot", "llama.cpp sunucusunda aynı anda işlenebilen dizilerin sayısı."],
  device: ["GPU cihazları", "Offload için kullanılacak cihazlar. none, GPU offload’u kapatır."],
  "tensor-split": ["GPU ağırlık oranları", "GPU’lar için göreli paylar, örneğin 1,1. Split mode ile birlikte kullanılır."],
  "split-mode": ["GPU bölme kipi", "Layer katmanları dağıtır. Row ağırlıkları satır bazında böler. Tensor ağırlık ve KV’yi böler ve bu derlemede deneysel."],
  "flash-attn": ["Flash Attention", "Flash Attention kullanımı. Auto seçimi motora bırakır."],
};

const gpuCacheTypes = ["f32", "f16", "bf16", "q8_0", "q4_0", "q4_1", "iq4_nl", "q5_0", "q5_1"];
const suggestedContexts = ["4096", "8192", "16384", "32768", "65536", "131072", "262144"];
const suggestions = {
  ngl: ["auto", "all", "0", "32", "64"], context: ["0", ...suggestedContexts],
  "max-model-len": suggestedContexts, "gpu-memory-utilization": ["0.50", "0.70", "0.80", "0.90", "0.92"],
  parallel: ["1", "2", "4", "8"], "tensor-split": ["1,1", "3,1", "1,3"],
  "batch-size": ["512", "1024", "2048", "4096"], "ubatch-size": ["128", "256", "512", "1024"],
};
const localChoices = {
  "tensor-parallel-size": [["1", "1 GPU · kapalı"], ["2", "2 GPU · açık"]],
  "attention-backend": ["FLASH_ATTN", "FLASHINFER", "TRITON_ATTN"],
  "cache-type-k": gpuCacheTypes, "cache-type-v": gpuCacheTypes,
  device: [["CUDA0", "GPU 0"], ["CUDA1", "GPU 1"], ["CUDA0,CUDA1", "GPU 0 ve 1"], ["none", "CPU"]],
};
let engineOptions = {}, optionDraft = [], unlistedOptions = [], fieldDrafts = {}, optionDrafts = {};
let latestFit, fitSerial = 0;

function optionFor(backend, flag) {
  return engineOptions[backend]?.find((entry) => entry.aliases.includes(flag));
}

function fieldChoices(select, choices, value, emptyLabel = "Motor varsayılanı") {
  if (emptyLabel) select.append(new Option(emptyLabel, ""));
  for (const choice of choices) {
    const [key, label] = Array.isArray(choice) ? choice : [choice, choice];
    if (key) select.append(new Option(label, key));
  }
  if (value && !Array.from(select.options).some((option) => option.value === value)) {
    select.append(new Option(value + " · kayıtlı", value));
  }
  select.value = value || select.options[0]?.value || "";
}

function parameterField(title, description, input, wide = false) {
  const box = node("div", null, "parameter" + (wide ? " wide" : ""));
  const heading = node("div", null, "parameter-heading");
  input.id ||= "parameter-" + ++parameterSerial;
  const label = node("label", title);
  label.htmlFor = input.id;
  heading.append(label);
  if (description) {
    const hint = node("p", description, "parameter-help");
    hint.id = input.id + "-help";
    hint.hidden = true;
    const info = button("i", () => {
      hint.hidden = !hint.hidden;
      info.setAttribute("aria-expanded", String(!hint.hidden));
    }, {className: "info-button"});
    info.setAttribute("aria-label", title + " açıklaması");
    info.setAttribute("aria-expanded", "false");
    info.setAttribute("aria-controls", hint.id);
    input.setAttribute("aria-describedby", hint.id);
    heading.append(info);
    box.append(heading, input, hint);
  } else {
    box.append(heading, input);
  }
  return box;
}
let parameterSerial = 0;

function activeFields() {
  return Object.fromEntries(Array.from($("backend-fields").querySelectorAll("[name]"))
    .map((input) => [input.name.slice(5), input.value]));
}

function gpuMask() {
  const line = modelForm.elements.env.value.split("\n").findLast((item) => item.startsWith("CUDA_VISIBLE_DEVICES="));
  return line?.slice("CUDA_VISIBLE_DEVICES=".length);
}

function renderBackend(values = {}) {
  const backend = modelForm.elements.backend.value;
  $("model-path").hidden = backend === "raw";
  $("advanced-params").hidden = backend === "raw";
  modelForm.elements.path.required = backend !== "raw";
  $("paths").replaceChildren(...(paths[backend] || []).map((p) => new Option(p, p)));
  const fields = Object.entries(config.fields[backend] || {}).map(([key, flag]) => {
    const option = optionFor(backend, flag);
    const [title, help] = parameterLabels[key] || [key, option?.help];
    let options = localChoices[key] || option?.choices;
    if (key === "kv-cache-dtype") options = options?.filter((choice) => !choice.startsWith("nvfp4") && !choice.startsWith("fp8_ds"));
    const input = node(options ? "select" : key === "speculative-config" ? "textarea" : "input");
    input.name = "flag-" + key;
    input.id = "flag-" + key;
    if (options) {
      fieldChoices(input, options, values[key], key === "attention-backend" ? "Otomatik" : "Motor varsayılanı");
    } else {
      input.value = values[key] || "";
      input.placeholder = key === "speculative-config" ? '{"method":"mtp","num_speculative_tokens":3}' : "Motor varsayılanı";
    }
    if (key === "speculative-config") input.rows = 2;
    const box = parameterField(title, help, input, key === "speculative-config");
    if (suggestions[key]) {
      const select = node("select", null, "suggested-options");
      select.setAttribute("aria-label", title + " için hazır değerler");
      fieldChoices(select, suggestions[key], "", "Hazır değerler");
      select.onchange = () => {
        if (select.value) input.value = select.value;
        select.value = "";
        renderFit();
      };
      input.after(select);
    }
    input.oninput = renderFit;
    return box;
  });
  if (backend === "vllm") {
    const gpuSelect = node("select");
    gpuSelect.id = "visible-gpus";
    fieldChoices(gpuSelect, [["0", "GPU 0"], ["1", "GPU 1"], ["0,1", "GPU 0 ve 1"]], gpuMask(), "Tüm görünür GPU’lar");
    gpuSelect.value = gpuMask() || "";
    gpuSelect.onchange = () => {
      const env = modelForm.elements.env;
      const lines = env.value.split("\n").filter((line) => !line.startsWith("CUDA_VISIBLE_DEVICES="));
      if (gpuSelect.value) lines.push("CUDA_VISIBLE_DEVICES=" + gpuSelect.value);
      env.value = lines.filter(Boolean).join("\n");
      renderFit();
    };
    fields.splice(1, 0, parameterField("Görünür GPU’lar", "vLLM için CUDA_VISIBLE_DEVICES değerini ayarlar. 2 GPU tensor paralelliği için iki cihazı görünür bırak.", gpuSelect));
  }
  $("backend-fields").replaceChildren(...fields);
  renderAdvanced();
}

function renderAdvanced() {
  const backend = modelForm.elements.backend.value;
  $("advanced-count").textContent = optionDraft.length ? String(optionDraft.length) : "";
  $("advanced-unlisted").hidden = backend === "raw" || !unlistedOptions.length;
  $("advanced-rows").replaceChildren(...optionDraft.map((row, index) => {
    const option = optionFor(backend, row.flag);
    if (!option) return node("p", row.flag, "callout");
    const wrapper = node("div", null, "advanced-row");
    const inputs = node("div", null, "advanced-values");
    if (option.kind === "switch") {
      const input = node("select");
      fieldChoices(input, option.aliases.filter((flag) => flag.startsWith("--")), row.flag, null);
      input.onchange = () => { row.flag = input.value; };
      inputs.append(parameterField(option.flag, option.help, input));
    } else if (option.kind === "many") {
      const input = node("textarea");
      input.rows = 2;
      input.placeholder = "Her satıra bir değer";
      input.value = row.args.join("\n");
      input.oninput = () => { row.args = input.value.split("\n").filter((value) => value.length); };
      inputs.append(parameterField(row.flag, option.help, input));
    } else {
      for (let i = 0; i < option.arity; i++) {
        const input = node(option.choices ? "select" : "input");
        input.required = true;
        if (option.choices) fieldChoices(input, option.choices, row.args[i], "Değer seç");
        else input.value = row.args[i] || "";
        input.oninput = () => { row.args[i] = input.value; };
        inputs.append(parameterField(option.arity > 1 ? row.flag + " · " + (i + 1) : row.flag, i === 0 ? option.help : "", input));
      }
    }
    const remove = button("×", () => { optionDraft.splice(index, 1); renderAdvanced(); }, {className: "icon-button"});
    remove.setAttribute("aria-label", row.flag + " seçeneğini kaldır");
    wrapper.append(inputs, remove);
    return wrapper;
  }));
  renderOptionPicker();
}

function renderOptionPicker() {
  const backend = modelForm.elements.backend.value;
  const provided = Object.values(config.fields[backend] || {});
  const query = $("option-search").value.trim().toLowerCase();
  const matches = (engineOptions[backend] || []).filter((option) =>
    !provided.some((flag) => option.aliases.includes(flag))
    && (option.flag + " " + option.group + " " + option.help).toLowerCase().includes(query));
  const select = $("option-picker");
  const previous = select.value;
  select.replaceChildren();
  for (const group of [...new Set(matches.map((option) => option.group))]) {
    const section = node("optgroup");
    section.label = group || "Diğer";
    section.append(...matches.filter((item) => item.group === group).map((item) => new Option(item.flag, item.flag)));
    select.append(section);
  }
  if (matches.some((option) => option.flag === previous)) select.value = previous;
  $("option-add").disabled = !matches.length;
}

function renderFit() {
  const box = $("model-fit");
  box.hidden = !latestFit;
  if (!latestFit) return;
  const {weight_bytes: weight, peak_mib: peak, incomplete, gpus} = latestFit;
  const backend = modelForm.elements.backend.value;
  const values = activeFields();
  const ranks = Number(values["tensor-parallel-size"] || 1);
  const capacity = Math.min(...gpus.map((gpu) => Number(gpu.total)));
  const mask = gpuMask();
  const visible = mask === undefined ? gpus.length : mask.split(",").filter((id) => id && id !== "-1").length;
  const lines = [];
  if (peak != null) lines.push(node("span", bytes(peak * 1048576) + " ölçülen VRAM zirvesi · son 7 gün"));
  if (weight != null) lines.push(node("span", bytes(weight) + (incomplete ? " beklenen ağırlık" : " yerel ağırlık")));
  if (gpus.length) lines.push(node("span", gpus.map((gpu) => "GPU " + gpu.index + " · " + bytes((gpu.total - gpu.used) * 1048576) + " boş").join(" / ")));
  const title = node("strong", "VRAM planı");
  const notes = [];
  const actions = [];
  if (incomplete) notes.push("Bazı ağırlık dosyaları henüz diskte yok.");
  if (backend === "vllm" && ranks > visible && (mask !== undefined || gpus.length)) notes.push("Seçilen paralellik, görünür GPU sayısını aşıyor.");
  if (backend === "vllm" && weight != null && gpus.length) {
    const target = Number(values["gpu-memory-utilization"] || 0.9);
    const perGpu = weight / ranks / 1048576;
    notes.push(bytes(perGpu * 1048576) + " / GPU tahmini ağırlık · " + bytes(capacity * target * 1048576) + " / GPU bellek hedefi.");
    if (ranks === 1 && visible >= 2 && perGpu >= capacity * target) {
      notes.push("Ağırlık tahmini tek GPU’nun bellek hedefini aşıyor.");
      actions.push(button("2 GPU seç", () => { $("flag-tensor-parallel-size").value = "2"; renderFit(); }));
    }
    if (perGpu >= capacity * target && ranks > 1) notes.push("Ağırlık tahmini seçilen bellek hedefini dolduruyor.");
    if (capacity * target - perGpu < 4096 && !values["max-model-len"]) {
      actions.push(button("8.192 context ile başla", () => { $("flag-max-model-len").value = "8192"; renderFit(); }));
    }
    notes.push("Tahmin KV cache ve motorun ayırdığı belleği içermez.");
  }
  if (backend === "llama-server" && weight != null) {
    if (capacity < weight / 1048576) notes.push("Öneri: GPU katmanlarını auto bırak veya iki GPU için Layer bölmeyi dene.");
    notes.push("VRAM kullanımı GPU’ya taşınan katmanlara ve context’e bağlı.");
  }
  if (peak != null && weight != null) notes.push("Ölçülen zirve geçmişteki başlatma ayarlarına ait.");
  box.replaceChildren(title, node("div", null, "fit-metrics"), ...notes.map((line) => node("p", line)));
  box.querySelector(".fit-metrics").append(...lines);
  if (actions.length) {
    const controls = node("div", null, "controls");
    controls.append(...actions);
    box.append(controls);
  }
}

async function refreshFit() {
  const serial = ++fitSerial;
  const fields = modelForm.elements;
  latestFit = null;
  renderFit();
  if (fields.backend.value === "raw") return;
  try {
    const query = new URLSearchParams({backend: fields.backend.value, path: fields.path.value, model: selection.model?.name || ""});
    const result = await api("model-fit?" + query);
    if (serial !== fitSerial || !drawer.open) return;
    latestFit = result;
    renderFit();
  } catch {
    if (serial !== fitSerial || !drawer.open) return;
    $("model-fit").hidden = false;
    $("model-fit").textContent = "VRAM ölçümleri erişilemiyor.";
  }
}

function openDrawer(model, options = {}) {
  if (!config) return;
  const {clone, backend, path, tab = "form"} = options;
  selection = {model, ids: clone ? {source: model.name} : {old: model?.name}, clone,
    backend: model?.backend || backend || "llama-server"};
  const initialName = model ? model.name + (clone ? "-copy" : "") : "";
  modelForm.reset();
  codeForm.reset();
  $("drawer-title").textContent = clone ? "Model klonla" : model?.name || "Model ekle";
  $("drawer-eyebrow").textContent = families[model?.backend || backend || "llama-server"];
  $("delete-model").hidden = !model || !!clone;
  const fields = modelForm.elements;
  fields.name.value = initialName;
  fields.backend.value = model?.backend || backend || "llama-server";
  fields.path.value = model?.path || path || "";
  fields.ttl.value = model?.ttl ?? -1;
  fields.env.value = model?.env || "";
  fields.concurrencyLimit.value = model?.concurrencyLimit || "";
  codeForm.elements.name.value = initialName;
  codeForm.elements.yaml.value = model?.yaml || "cmd: ''\n";
  fieldDrafts = {[fields.backend.value]: model?.fields || {}};
  optionDraft = structuredClone(model?.options || []);
  optionDrafts = {[fields.backend.value]: optionDraft};
  unlistedOptions = model?.unlisted || [];
  $("advanced-params").open = false;
  $("option-search").value = "";
  renderBackend(model?.fields);
  document.querySelectorAll('[data-tab="live"], [data-tab="stats"]').forEach((el) => { el.disabled = !model || !!clone; });
  drawer.showModal();
  switchTab(tab);
  refreshFit();
}

function switchTab(tab) {
  modelTab = tab;
  $("drawer-error").textContent = "";
  $("drawer-tabs").querySelectorAll("button").forEach((el) => el.setAttribute("aria-pressed", String(el.dataset.tab === tab)));
  document.querySelectorAll("[data-drawer]").forEach((el) => { el.hidden = el.dataset.drawer !== tab; });
  $("drawer-controls").hidden = tab !== "form" && tab !== "code";
  $("save-form").hidden = tab !== "form";
  $("save-code").hidden = tab !== "code";
  $("delete-model").hidden = tab !== "form" || !selection.model || !!selection.clone;
  $("drawer").querySelector(".drawer-body").scrollTop = 0;
  if (tab === "live") refreshTuning();
  if (tab === "stats") refreshModelStats();
}

function chart(points, options = {}) {
  const surface = node("canvas", null, options.compact ? "sparkline" : "chart");
  surface.setAttribute("aria-label", options.label || "Son VRAM ölçümleri");
  surface.setAttribute("role", "img");
  requestAnimationFrame(() => {
    const traces = (options.series || [{key: "memory", color: colors.llama}]).map(series => ({
      color: series.color,
      values: points.map(point => point[series.key]),
    }));
    if (points.length < 2 || !surface.isConnected) return;
    const scale = devicePixelRatio || 1;
    const width = surface.clientWidth, height = surface.clientHeight;
    if (!width || !height) return;
    surface.width = width * scale;
    surface.height = height * scale;
    const ctx = surface.getContext("2d");
    ctx.scale(scale, scale);
    const max = options.max || Math.max(1, ...traces.flatMap(trace => trace.values.filter(value => value != null)));
    ctx.strokeStyle = "#252d3b";
    for (let row = 1; row < 4; row += 1) {
      ctx.beginPath();
      ctx.moveTo(9, row * height / 4);
      ctx.lineTo(width - 9, row * height / 4);
      ctx.stroke();
    }
    ctx.lineWidth = options.compact ? 1.5 : 2;
    for (const {color, values} of traces) {
      ctx.beginPath();
      ctx.strokeStyle = color;
      let gap = true;
      values.forEach((value, i) => {
        if (value == null) { gap = true; return; }
        const x = 9 + i * (width - 18) / (values.length - 1);
        const y = height - 9 - Math.min(value, max) / max * (height - 18);
        if (gap) ctx.moveTo(x, y); else ctx.lineTo(x, y);
        gap = false;
      });
      ctx.stroke();
    }
  });
  return surface;
}

function statBlock(title, entries) {
  const box = node("div", null, "panel");
  box.append(node("h3", title));
  const grid = node("div", null, "stat-grid");
  for (const [key, val] of entries) grid.append(metric(key, val));
  box.append(grid);
  return box;
}

async function refreshModelStats() {
  const model = selection.model;
  if (!model) return;
  const target = $("stats-panel");
  try {
    const data = await api("telemetry?model=" + encodeURIComponent(model.name));
    if (!drawer.open || modelTab !== "stats" || selection.model !== model) return;
    const now = active[model.name] || {};
    const summary = data.summary || {};
    const requests = data.requests || {};
    const memory = statBlock("GPU belleği", [
      ["Aktif süreç", format(now.memory_mib, " MiB")],
      ["Tepe (7 gün)", format(summary.memory_peak, " MiB")],
      ["Ortalama (7 gün)", format(summary.memory_avg, " MiB", 1)],
      ["GPU sıcaklığı", format(summary.temperature_avg, " °C", 1)],
      ["Ağırlık", format(now.weights_mib ?? summary.weights_mib, " MiB", 1)],
      ["KV / context", format(now.kv_mib ?? summary.kv_mib, " MiB", 1)],
      ["Ağırlık / rank", format(now.weights_mib_per_rank ?? summary.weights_mib_per_rank, " MiB", 1)],
      ["KV bütçesi / rank", format(now.kv_mib_per_rank ?? summary.kv_mib_per_rank, " MiB", 1)],
      ["KV tahmini kullanım / rank", format(
        now.kv_mib_per_rank != null && now.kv_utilization != null ? now.kv_mib_per_rank * now.kv_utilization : null,
        " MiB", 1,
      )],
    ]);
    const rows = Object.entries(now.gpus || {});
    if (rows.length) memory.append(node("p", rows.map(([i, gpu]) => "GPU " + i + " · " + format(gpu.memory, " MiB")).join(" / ")));
    const performance = statBlock("İstekler · son 24 saat, en fazla 200 kayıt", [
      ["Ortalama üretim", format(requests.decode, " tok/sn", 1)],
      ["Ortalama gecikme", format(requests.latency, " ms")],
      ["P95 gecikme", format(requests.p95, " ms")],
      ["İstek / hata", format(requests.count) + " / " + format(requests.errors)],
    ]);
    const history = node("a", "Geçmiş istatistikler ↗", "history-link");
    history.href = "#history";
    history.onclick = () => {
      drawer.close();
      window.dispatchEvent(new CustomEvent("history-model", {detail: model.name}));
    };
    target.replaceChildren(memory, performance, history);
    if (data.history?.filter((p) => p.memory != null).length > 1) {
      target.append(node("h3", "VRAM geçmişi"), chart(data.history));
    } else {
      target.append(empty("Grafik için henüz yeterli model ölçümü yok."));
    }
  } catch (error) {
    if (selection.model === model) target.replaceChildren(empty(error.message));
  }
}

const tuningFields = {
  temperature: ["Sıcaklık", 0, 2, .01], top_p: ["Top-p", 0, 1, .01],
  top_k: ["Top-k", -1, 1000000, 1], min_p: ["Min-p", 0, 1, .01],
  frequency_penalty: ["Frekans cezası", -2, 2, .01], presence_penalty: ["Varlık cezası", -2, 2, .01],
  repeat_penalty: ["Tekrar cezası", .01, 10, .01], repetition_penalty: ["Tekrar cezası", .01, 10, .01],
  max_tokens: ["En çok çıkış tokenı", 1, 1000000, 1], seed: ["Seed", -1, undefined, 1],
};

function renderTuning(values) {
  $("tuning-json").value = JSON.stringify(values, null, 2);
  const exclude = selection.model?.backend === "vllm" ? "repeat_penalty" : "repetition_penalty";
  $("tuning-fields").replaceChildren(...Object.entries(tuningFields).filter(([key]) => key !== exclude).map(([key, specification]) => {
    const [title, min, max, step] = specification;
    const label = node("label", title);
    const input = node("input");
    input.type = "number";
    input.min = min;
    if (max != null) input.max = max;
    input.step = step;
    input.value = values[key] ?? "";
    input.placeholder = "Varsayılan";
    input.dataset.key = key;
    input.oninput = () => {
      const current = Object.fromEntries(Array.from($("tuning-fields").querySelectorAll("input"))
        .filter((el) => el.value !== "").map((el) => [el.dataset.key, Number(el.value)]));
      $("tuning-json").value = JSON.stringify(current, null, 2);
    };
    label.append(input);
    return label;
  }));
}

async function refreshTuning() {
  const model = selection.model;
  if (!model) return;
  try {
    const values = await api("tuning?model=" + encodeURIComponent(model.name));
    if (selection.model === model && modelTab === "live") renderTuning(values || {});
  } catch (error) { $("drawer-error").textContent = error.message; }
}

async function setTuning(values) {
  try {
    if (!values || Array.isArray(values) || typeof values !== "object") throw new Error("JSON bir nesne olmalı.");
    const result = await api("tuning", "PUT", {model: selection.model.name, values});
    selection.model.tuned = Object.keys(result).length > 0;
    renderLibrary();
    renderTuning(result);
    tell("Yeni isteklere uygulanacak.");
  } catch (error) { $("drawer-error").textContent = error.message; }
}

/** The time of an older request without its day would look like one of today. */
function activityTime(timestamp) {
  const at = new Date(timestamp);
  return at.toDateString() === new Date().toDateString() ? timeFormat.format(at) : dayTimeFormat.format(at);
}

let newestRequest = "";
/** Marks a row that was not there at the last look: it lights up once. */
function markFresh(line, item, newest) {
  if (newest && item.timestamp > newest) line.className = "fresh";
}

function activityTable(rows) {
  if (!rows?.length) return empty("Henüz istek kaydı yok.");
  const newest = newestRequest;
  newestRequest = rows.reduce((last, item) => item.timestamp > last ? item.timestamp : last, newest);
  const wrap = node("div", null, "table-wrap");
  const table = node("table", null, "activity-table");
  const columns = node("colgroup");
  const titles = ["Zaman", "Model", "HTTP", "Giriş", "Çıkış", "Prefill", "Üretim (TPS)", "Süre"];
  const header = node("tr");
  titles.forEach((title, index) => {
    columns.append(node("col"));
    const cell = node("th", title, index >= 2 ? "num" : "");
    cell.scope = "col";
    if (index === 5) cell.title = "İstemi işleme hızı. Önbellekten gelen tokenlar hariç.";
    if (index === 6) cell.title = "Motor ölçümlerinden gelen üretim hızı. İstem işleme ve soğuk açılış hariç.";
    if (index === 7) cell.title = "İsteğin toplam yanıt süresi.";
    header.append(cell);
  });
  const head = node("thead");
  head.append(header);
  const body = node("tbody");
  for (const item of rows) {
    const tokens = item.tokens || {};
    const count = (n, unit, digits) => format(n >= 0 ? n : null, unit, digits);
    const cells = [activityTime(item.timestamp), item.model, item.resp_status_code,
      count(tokens.input_tokens), count(tokens.output_tokens), count(tokens.prompt_per_second, " tok/sn", 1),
      count(tokens.tokens_per_second, " tok/sn", 1), format(item.duration_ms, " ms")];
    const line = node("tr");
    cells.forEach((text, index) => {
      const cell = node("td", text, index >= 2 ? "num" : index === 1 ? "activity-model" : "");
      if (index === 2) cell.classList.add(text >= 200 && text < 300 ? "http-ok" : "http-fail");
      if (index === 1) cell.title = text;
      line.append(cell);
    });
    markFresh(line, item, newest);
    body.append(line);
  }
  table.append(columns, head, body);
  wrap.append(table);
  return wrap;
}

async function refreshActivity(recent = false) {
  const serial = ++requestSerial;
  const output = $(recent ? "recent-activity" : "activity-table");
  const params = new URLSearchParams({page: recent ? "1" : String(activityPage), model: recent ? "" : $("activity-filter").value});
  try {
    const result = await api("activity?" + params);
    if (serial !== requestSerial) return;
    if (recent) {
      const sample = result.data || [];
      const names = [...new Set(sample.map(r=>r.model))].filter(name=>config?.models.some(m=>m.name===name)).slice(0,3);
      const shortcuts = $("shortcuts");
      if (config && shortcuts.dataset.names !== JSON.stringify(names)) {
        $("last-used").hidden = !names.length;
        shortcuts.dataset.names = JSON.stringify(names);
        shortcuts.replaceChildren(...names.map(name=>button(name,()=>{
          if (!$("picker").disabled) {
            $("picker").value=name;
            $("picker").focus();
          }
        })));
      }
      const ok = sample.filter(r=>r.resp_status_code>=200 && r.resp_status_code<300);
      const times = ok.map(r=>r.duration_ms).filter(Number.isFinite).sort((a,b)=>a-b);
      const middle = Math.floor(times.length/2);
      Motion.digits($("success"), sample.length ? format(100*ok.length/sample.length,"%",1) : "—");
      $("sample-size").textContent = sample.length ? "Son " + sample.length + " istekte " + (sample.length-ok.length) + " hata" : "Henüz istek yok";
      Motion.digits($("median"), times.length ? format((times[middle]+times[Math.floor((times.length-1)/2)])/2," ms") : "—");
    }
    const rows = recent ? result.data?.slice(0, 5) : result.data;
    output.replaceChildren(activityTable(rows));
    if (!recent) {
      $("activity-page").textContent = result.total ? result.page + " / " + result.total_pages : "0 kayıt";
      $("activity-prev").disabled = result.page <= 1;
      $("activity-next").disabled = result.page >= result.total_pages;
    }
  } catch (error) {
    if (serial === requestSerial) {
      output.replaceChildren(empty("Aktivite kaynağı erişilemiyor."));
      if(recent) {
        for (const id of ["success", "median"]) Motion.digits($(id), "—");
        $("sample-size").textContent = "Veri alınamadı";
        $("last-used").hidden = true;
        delete $("shortcuts").dataset.names;
      }
    }
  }
}

const hf = $("hf-form");
const hfSearch = $("hf-search");
let hfSearchSerial = 0;

async function discoverHf(event) {
  event.preventDefault();
  const serial = ++hfSearchSerial;
  const results = $("hf-results");
  results.replaceChildren(node("p", "Hugging Face aranıyor…"));
  try {
    const data = await api("huggingface/search?" + new URLSearchParams({
      query: hfSearch.elements.query.value.trim(), backend: hf.elements.backend.value,
    }));
    if (serial !== hfSearchSerial) return;
    results.replaceChildren(...data.map((match) => {
      const row = node("article", null, "hf-result");
      const info = node("div");
      const title = node("strong", match.repo);
      const meta = [match.task, match.downloads != null ? new Intl.NumberFormat("tr", {notation: "compact"}).format(match.downloads) + " indirme" : null].filter(Boolean);
      if (match.gated) meta.push("Erişim onayı gerekli");
      info.append(title, node("small", meta.join(" · ")));
      row.append(info, button("Dosyaları gör", () => {
        hf.elements.repo.value = match.repo;
        hf.elements.revision.value = "";
        inspectRepo();
      }));
      return row;
    }));
    if (!data.length) results.append(empty("Bu backend için sonuç bulunamadı."));
  } catch (error) {
    if (serial === hfSearchSerial) results.replaceChildren(empty(error.message));
  }
}
hfSearch.onsubmit = discoverHf;

function downloadEstimate(files) {
  const file = hf.elements.file.value;
  const shard = file.match(/^(.*)-\d{5}-of-(\d{5})\.gguf$/i);
  if (hf.elements.backend.value === "llama-server") {
    files = files.filter(({path}) => shard ? path.startsWith(shard[1] + "-") && path.endsWith("-of-" + shard[2] + ".gguf") : path === file);
  }
  return files.reduce((sum, item) => sum + item.bytes, 0);
}
function catalogView() {
  const gguf = hf.elements.backend.value === "llama-server";
  const files = catalog?.files || [];
  const relevant = files.filter((item) => gguf ? /\.gguf$/i.test(item.path) : !/\.gguf$/i.test(item.path));
  $("hf-file-label").hidden = !gguf || !relevant.length;
  const selected = hf.elements.file.value;
  hf.elements.file.replaceChildren(...relevant.filter(() => gguf).map((file) => new Option(file.path + " · " + bytes(file.bytes), file.path)));
  if (Array.from(hf.elements.file.options).some((option) => option.value === selected)) hf.elements.file.value = selected;
  const valid = gguf ? relevant.length > 0 : relevant.some((f) => f.path === "config.json") && relevant.some((f) => f.path.endsWith(".safetensors"));
  const estimate = downloadEstimate(relevant);
  const deficit = valid && catalog?.free_bytes < estimate;
  hf.querySelector('[type="submit"]').disabled = !valid;
  $("hf-summary").textContent = !catalog ? "" : !valid ? "Bu backend için uygun ağırlık yok."
    : bytes(estimate) + " seçili · " + bytes(catalog.free_bytes) + " boş disk"
      + (deficit ? " · İlk indirme için yetersiz alan" : "") + " · " + catalog.revision.slice(0, 8);
}

async function inspectRepo() {
  if (!hf.elements.repo.reportValidity()) return;
  catalog = null;
  catalogView();
  $("scan-hf").disabled = true;
  $("hf-summary").textContent = "Hugging Face sorgulanıyor…";
  try {
    const requested = hf.elements.repo.value.trim();
    const version = hf.elements.revision.value.trim();
    const result = await api("huggingface?" + new URLSearchParams({repo: requested, revision: version}));
    if (requested === hf.elements.repo.value.trim() && version === hf.elements.revision.value.trim()) {
      catalog = result;
      catalogView();
    }
  } catch (error) { $("hf-summary").textContent = error.message; }
  finally { $("scan-hf").disabled = false; }
}

async function refreshDownloads() {
  try {
    const jobs = await api("downloads");
    const underway = jobs.find((job) => ["queued", "running"].includes(job.status));
    const summary = $("transfer-summary");
    summary.hidden = !underway;
    if (underway) {
      const title = node("h2", "Süren indirme");
      title.id = "transfer-title";
      const header = node("div", null, "section-head");
      const destination = node("a", "İndirmeler ↗");
      destination.href = "#downloads";
      header.append(title, destination);
      const transferName = node("p", underway.repo, "transfer-name");
      transferName.title = underway.repo;
      const detail = node("div", null, "transfer-detail");
      const seconds = underway.speed > 0 && underway.bytes > underway.downloaded
        ? (underway.bytes - underway.downloaded) / underway.speed : null;
      detail.append(node("small", bytes(underway.downloaded) + " / " + bytes(underway.bytes)));
      if (seconds != null) detail.append(node("small", "~" + Math.ceil(seconds / 60) + " dk"));
      const nameRow = node("div", null, "transfer-detail");
      nameRow.append(transferName);
      if (underway.speed > 0) nameRow.append(node("small", bytes(underway.speed) + "/sn", "transfer-speed"));
      summary.replaceChildren(header, nameRow,
        progress(underway.downloaded, underway.bytes || 1, "Hugging Face indirmesi"), detail);
    }
    const labels = {queued:"Sırada", running:"İndiriliyor", completed:"Tamamlandı", interrupted:"Kesildi", cancelled:"İptal", failed:"Hata"};
    $("download-jobs").replaceChildren(...(jobs.length ? jobs.map((job) => {
      const card = node("article", null, "panel download-card");
      const heading = node("div", null, "model-title");
      heading.append(node("h3", job.repo), familyTag(job.backend), node("span", labels[job.status] || job.status, "state"));
      const action = node("div", null, "controls");
      if (job.status === "completed") action.append(button("Model formuna ekle", async () => {
        await updatePaths();
        location.hash = "#models";
        openDrawer(null, {backend: job.backend, path: job.path});
      }));
      if (["queued", "running"].includes(job.status)) action.append(button("İptal et", async () => {
        try { await api("downloads/" + job.id, "DELETE"); await refreshDownloads(); } catch (error) { tell(error.message); }
      }));
      if (["interrupted", "cancelled", "failed"].includes(job.status)) action.append(button("Sürdür", async () => {
        try {
          await api("downloads", "POST", {repo: job.repo, revision: job.revision, backend: job.backend, file: job.file});
          await refreshDownloads();
        } catch (error) { tell(error.message); }
      }));
      const remaining = job.speed > 0 && job.bytes > job.downloaded ? Math.ceil((job.bytes - job.downloaded) / job.speed / 60) : null;
      card.append(heading, progress(job.downloaded, job.bytes || 1, "İndirme"),
        node("p", bytes(job.downloaded) + " / " + bytes(job.bytes) + (job.speed ? " · " + bytes(job.speed) + "/sn" : "") + (remaining ? " · ~" + remaining + " dk" : "")),
        node("p", job.error || job.detail || job.path), action);
      return card;
    }) : [empty("Panelden başlatılmış indirme yok.")]));
  } catch (error) { $("download-jobs").replaceChildren(empty(error.message)); }
}

function stopLogs() {
  if (logController) logController.abort();
  logController = null;
  $("log-toggle").textContent = "Akışı aç";
}

async function toggleLogs() {
  if (logController) return stopLogs();
  const controller = new AbortController();
  logController = controller;
  $("log-toggle").textContent = "Akışı kapat";
  const out = $("log-output");
  out.textContent = "";
  try {
    const response = await fetch("/api/logs?stream=" + encodeURIComponent($("log-source").value), {signal: controller.signal});
    if (!response.ok) throw new Error("Günlük kaynağı erişilemiyor.");
    const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
    for (;;) {
      const {value, done} = await reader.read();
      if (done) break;
      out.textContent = (out.textContent + value).slice(-45000);
      out.scrollTop = out.scrollHeight;
    }
  } catch (error) {
    if (error.name !== "AbortError") out.textContent = error.message;
  } finally {
    if (logController === controller) stopLogs();
  }
}

function renderRouting() {
  const {mode, sets} = config.routing;
  $("routing-mode").textContent = {custom: "Özel YAML", exclusive: "Tek model", matrix: "Model kümeleri"}[mode];
  $("routing-note").textContent = mode === "custom" ? "Özel yönlendirme ayarlarını tam YAML editöründen düzenleyin."
    : "Aynı kümedeki modeller bellekte birlikte kalabilir. GPU paylaşımı backend ayarlarına ve kullanılabilir VRAM’e bağlı.";
  $("routing-form").hidden = mode === "custom";
  $("routing-sets").replaceChildren(...sets.map((members, index) => {
    const row = node("div", null, "routing-set");
    const models = node("div", null, "model-title");
    models.append(...members.map((model) => node("span", model, "state")));
    row.append(models, button("Kümeyi kaldır", async () => {
      if (!confirm("Bu eşzamanlı model kümesi kaldırılsın mı?")) return;
      try { await save("routing", {sets: sets.filter((_, i) => i !== index)}); }
      catch (error) { tell(error.message); }
    }));
    return row;
  }));
  const container = $("routing-choices");
  const checked = new Set(Array.from(container.querySelectorAll(":checked")).map((item) => item.value));
  container.replaceChildren(...config.models.map((model) => {
    const label = node("label", null, "check-label");
    const input = node("input");
    input.type = "checkbox";
    input.name = "members";
    input.value = model.name;
    input.checked = checked.has(model.name);
    label.append(input, node("span", model.name), familyTag(model.backend));
    return label;
  }));
}

$("routing-form").onsubmit = async (event) => {
  event.preventDefault();
  const members = new FormData(event.currentTarget).getAll("members");
  if (members.length < 2) return tell("En az iki model seçin.");
  try {
    await save("routing", {sets: [...config.routing.sets, members]});
    $("routing-choices").querySelectorAll(":checked").forEach((input) => { input.checked = false; });
    $("routing-form").querySelector("details").open = false;
  } catch (error) { tell(error.message); }
};

async function refreshProfiles() {
  try {
    const data = await api("router");
    $("profiles").replaceChildren(new Option("Varsayılan", ""), ...(data.profiles || []).map((p) => new Option(p.id, p.id)));
    $("profiles").value = data.active || "";
  } catch (error) {
    $("profiles").replaceChildren(new Option("Profil bilgisi erişilemiyor", ""));
  }
}

async function confirmed(message, path, method = "POST", body) {
  if (message && !confirm(message)) return;
  try { await api(path, method, body); tell("İşlem tamamlandı."); await overview(); }
  catch (error) { tell(error.message); }
}

async function updatePaths() {
  try { paths = await api("paths"); }
  catch (error) { tell(error.message); }
}

function connectInflight() {
  const box = $("inflight");
  box.replaceChildren(empty("Süren istek yok."));
  if (eventSource) return;
  eventSource = new EventSource("/api/inflight");
  eventSource.onmessage = (message) => {
    const event = JSON.parse(message.data);
    if (event.operation === "snapshot") {
      inflight.clear();
      (event.requests || []).forEach((item) => inflight.set(item.id, item));
    } else if (event.operation === "upsert") inflight.set(event.request.id, event.request);
    else if (event.operation === "remove") inflight.delete(event.id);
    box.replaceChildren(...(inflight.size ? [...inflight.values()].map((item) => {
      const row = node("div", null, "panel download-card");
      const layout = node("div", null, "page-header");
      const title = node("div");
      title.append(node("h3", item.model), node("small", item.req_path + " · " + new Date(item.timestamp).toLocaleTimeString("tr-TR")));
      layout.append(title, button("İptal et", () => confirmed("İstek iptal edilsin mi?", "inflight/" + encodeURIComponent(item.id) + "/cancel")));
      row.append(layout);
      return row;
    }) : [empty("Süren istek yok.")]));
    window.dispatchEvent(new CustomEvent("inflight-changed", {detail: true}));
  };
  eventSource.onerror = () => {
    box.replaceChildren(empty("Süren istek akışı yeniden bağlanıyor."));
    window.dispatchEvent(new CustomEvent("inflight-changed", {detail: false}));
  };
}

function navigate() {
  const wanted = location.hash.slice(1);
  page = Object.hasOwn(pages, wanted) ? wanted : "overview";
  $("breadcrumb").textContent = pages[page];
  $("top-download").hidden = page === "downloads";
  document.querySelectorAll(".page").forEach((section) => { section.hidden = section.id !== "page-" + page; });
  document.querySelectorAll("#navigation a").forEach((link) => {
    if (link.hash === "#" + page) link.setAttribute("aria-current", "page"); else link.removeAttribute("aria-current");
  });
  if (page !== "router") stopLogs();
  if (page === "models") renderLibrary();
  if (page === "downloads") refreshDownloads();
  if (page === "activity") refreshActivity();
  if (page === "activity" || page === "noc") {
    connectInflight();
  } else if (eventSource) {
    eventSource.close();
    eventSource = null;
    inflight.clear();
  }
  if (page === "overview") refreshActivity(true);
  if (page === "router") refreshProfiles();
  window.dispatchEvent(new CustomEvent("panel-page", {detail: page}));
}

async function drawerSave(action, payload) {
  $("drawer-error").textContent = "";
  try {
    await save(action, payload);
    drawer.close();
  } catch (error) { $("drawer-error").textContent = error.message; }
}

$("model-search").oninput = renderLibrary;
$("top-download").onclick = () => { location.hash = "#downloads"; };
$("add-model").onclick = () => openDrawer(null, {backend: family === "raw" ? "llama-server" : family});
$("close-drawer").onclick = () => drawer.close();
$("drawer-tabs").querySelectorAll("button").forEach((el) => { el.onclick = () => switchTab(el.dataset.tab); });
modelForm.elements.backend.onchange = () => {
  fieldDrafts[selection.backend] = activeFields();
  selection.backend = modelForm.elements.backend.value;
  optionDraft = optionDrafts[selection.backend] ||= [];
  unlistedOptions = selection.model?.backend === selection.backend ? selection.model.unlisted || [] : [];
  renderBackend(fieldDrafts[selection.backend]);
  refreshFit();
};
modelForm.elements.path.onchange = refreshFit;
modelForm.elements.env.oninput = () => {
  const select = $("visible-gpus");
  if (select) {
    const mask = gpuMask();
    if (mask && !Array.from(select.options).some((option) => option.value === mask)) {
      select.append(new Option(mask + " · özel", mask));
    }
    select.value = mask || "";
  }
  renderFit();
};
$("option-search").oninput = renderOptionPicker;
$("option-add").onclick = () => {
  const flag = $("option-picker").value;
  const option = optionFor(modelForm.elements.backend.value, flag);
  if (!option) return;
  optionDraft.push({flag, args: option.kind === "value" ? Array(option.arity).fill("") : []});
  renderAdvanced();
  $("advanced-rows").lastElementChild?.querySelector("input, textarea, select")?.focus();
};
modelForm.elements.name.oninput = () => { codeForm.elements.name.value = modelForm.elements.name.value; };
codeForm.elements.name.oninput = () => { modelForm.elements.name.value = codeForm.elements.name.value; };
modelForm.onsubmit = async (event) => {
  event.preventDefault();
  const {name, backend, path, ttl, env, concurrencyLimit} = Object.fromEntries(new FormData(modelForm));
  await drawerSave("model", {...selection.ids, name,
    form: {backend, path, ttl, env, concurrencyLimit, fields: activeFields(), options: optionDraft}});
};
codeForm.onsubmit = async (event) => {
  event.preventDefault();
  await drawerSave("model_yaml", {...selection.ids, ...Object.fromEntries(new FormData(codeForm))});
};
$("delete-model").onclick = () => {
  if (confirm(selection.model.name + " kaydı kaldırılsın mı? Model dosyaları diskte kalır.")) drawerSave("delete", {old: selection.model.name});
};
$("apply-tuning").onclick = () => {
  try { setTuning(JSON.parse($("tuning-json").value)); } catch (error) { $("drawer-error").textContent = error.message; }
};
$("reset-tuning").onclick = () => setTuning({});
$("tuning-json").onchange = () => {
  try {
    const values = JSON.parse($("tuning-json").value);
    if (values && !Array.isArray(values) && typeof values === "object") renderTuning(values);
  } catch { /* The Apply button reports JSON errors. */ }
};
$("globals").onsubmit = async (event) => {
  event.preventDefault();
  try { await save("globals", Object.fromEntries(new FormData(event.currentTarget))); }
  catch (error) { tell(error.message); }
};
$("yaml").oninput = syncRawEditor;
$("raw-discard").onclick = () => {
  if (!confirm("YAML taslağını atıp kaydedilmiş yapılandırmayı yüklemek istiyor musun?")) return;
  rawBase = undefined;
  syncRawEditor();
  $("yaml").focus();
};
$("raw").onsubmit = async (event) => {
  event.preventDefault();
  if (!rawHasChanges()) return;
  try { await save("raw", {text: $("yaml").value}); } catch (error) { tell(error.message); }
};
$("scan-hf").onclick = inspectRepo;
hf.elements.backend.onchange = () => {
  catalogView();
  if (hfSearch.elements.query.validity.valid) hfSearch.requestSubmit();
};
hf.elements.file.onchange = catalogView;
for (const name of ["repo", "revision"]) hf.elements[name].oninput = () => { catalog = null; catalogView(); };
hf.onsubmit = async (event) => {
  event.preventDefault();
  const form = Object.fromEntries(new FormData(hf));
  try {
    await api("downloads", "POST", {...form, repo: catalog.repo, revision: catalog.revision});
    await refreshDownloads();
  } catch (error) { $("hf-summary").textContent = error.message; }
};
$("activity-filter").onchange = () => { activityPage = 1; refreshActivity(); };
$("activity-prev").onclick = () => { activityPage -= 1; refreshActivity(); };
$("activity-next").onclick = () => { activityPage += 1; refreshActivity(); };
$("profiles").onchange = (event) => confirmed("", "router/profile", "PUT", {name: event.target.value || null});
document.querySelectorAll("[data-router-action]").forEach((el) => {
  el.onclick = () => confirmed(el.textContent.trim() + "?", "router/" + el.dataset.routerAction);
});
$("restart").onclick = () => confirmed("llama-swap yeniden başlatılsın mı?", "restart");
$("log-toggle").onclick = toggleLogs;
$("log-source").onchange = () => { if (logController) { stopLogs(); toggleLogs(); } };
const themeButton = $("theme-toggle");
function loadTheme() {
  try { return localStorage.getItem("llama-admin-theme") === "light" ? "light" : "dark"; }
  catch { return "dark"; }
}
function setTheme(theme) {
  const light = theme === "light";
  document.documentElement.dataset.theme = theme;
  themeButton.setAttribute("aria-pressed", String(light));
  themeButton.setAttribute("aria-label", light ? "Koyu temayı aç" : "Açık temayı aç");
  themeButton.title = light ? "Koyu tema" : "Açık tema";
  themeButton.firstElementChild.textContent = light ? "☾" : "☀";
}
setTheme(loadTheme());
themeButton.onclick = () => {
  const theme = document.documentElement.dataset.theme === "light" ? "dark" : "light";
  Motion.spread(themeButton, () => { setTheme(theme); drawGpuPlot(); });
  try { localStorage.setItem("llama-admin-theme", theme); } catch { /* Session theme remains active. */ }
};
const paletteMenu = $("palette-menu");
function setPalette(palette) {
  const options = Array.from(paletteMenu.querySelectorAll("button[data-palette]"));
  if (!options.some((choice) => choice.dataset.palette === palette)) palette = "iris";
  document.documentElement.dataset.palette = palette;
  for (const choice of options) choice.setAttribute("aria-pressed", String(choice.dataset.palette === palette));
}
paletteMenu.addEventListener("click", (event) => {
  const choice = event.target.closest("button[data-palette]");
  if (!choice) return;
  const palette = choice.dataset.palette;
  Motion.spread(choice, () => {
    setPalette(palette);
    paletteMenu.open = false;
    drawGpuPlot();
  });
  paletteMenu.querySelector("summary").focus();
  try { localStorage.setItem("sisyphos-palette", palette); } catch { /* Session palette remains active. */ }
});
document.addEventListener("click", (event) => {
  if (!paletteMenu.contains(event.target)) paletteMenu.open = false;
});
document.addEventListener("keydown", (event) => {
  if (event.key === "Escape" && paletteMenu.open) {
    paletteMenu.open = false;
    paletteMenu.querySelector("summary").focus();
  }
});
try { setPalette(localStorage.getItem("sisyphos-palette")); } catch { setPalette("iris"); }
window.addEventListener("hashchange", () => {
  const links = Array.from(document.querySelectorAll("#navigation a"), (link) => link.hash.slice(1)), next = location.hash.slice(1);
  Motion.change(navigate, page === "noc" || next === "noc" ? "wall" : "page", Math.sign(links.indexOf(next) - links.indexOf(page)));
});
Promise.all([api("config"), api("backend-options").catch((error) => { tell(error.message); return {}; })])
  .then(([data, options]) => { engineOptions = options; showConfig(data); if(page === "overview") refreshActivity(true); else if(page === "noc") overview(); })
  .catch((error) => tell(error.message));
updatePaths();
navigate();

async function refresh() {
  const updates = [overview()];
  if (page === "overview" || page === "activity") updates.push(refreshActivity(page === "overview"));
  if (page === "downloads" || page === "overview") updates.push(refreshDownloads());
  if (drawer.open && modelTab === "stats") updates.push(refreshModelStats());
  await Promise.allSettled(updates);
  setTimeout(refresh, 5000);
}
refresh();

// A stable disclosure per model keeps the current event and keyboard focus
// intact while the router publishes new startup events.
const loadMonitor = (() => {
  const panel = $("loading-monitor"), list = $("loading-items");
  const cards = new Map(), pending = new Set(), dismissed = new Map();
  const minutes = (seconds) => Math.floor(seconds / 60) + ":" + String(seconds % 60).padStart(2, "0");
  let usually = {};  // model -> the seconds its last start took
  try { usually = JSON.parse(localStorage.getItem("sisyphos-load-times")) || {}; } catch { /* It is only a nicety. */ }
  const labels = {starting: "Yükleniyor", ready: "Hazır", failed: "Yükleme başarısız", stopped: "Durduruldu"};
  const clock = new Intl.DateTimeFormat("tr-TR", {timeStyle:"medium"});
  function makeCard(name) {
    const card = node("article");
    const details = node("details");
    details.open = matchMedia("(min-width: 900px)").matches && page !== "chat";
    const summary = node("summary");
    const title = node("strong", name);
    const elapsed = node("time");
    const stage = node("span");
    stage.setAttribute("role", "status");
    const stone = document.createElement("climbing-stone");
    summary.append(stone, title, elapsed, stage);
    const meta = node("small");
    const events = node("ol");
    events.tabIndex = 0;
    events.setAttribute("aria-label", name + " yükleme adımları");
    details.append(summary, meta, events);
    const close = button("×", () => {
      dismissed.set(name, card.dataset.run);
      remove(name);
    });
    close.setAttribute("aria-label", name + " yükleme bildirimini kapat");
    card.append(details, close);
    list.prepend(card);
    const view = {card, details, elapsed, stage, meta, events, close, stone};
    cards.set(name, view);
    return view;
  }
  function remove(name) {
    cards.get(name)?.card.remove();
    cards.delete(name);
    panel.hidden = !cards.size;
  }
  function update(item) {
    const {model, state, started_at, elapsed_s} = item;
    const run = String(started_at);
    if (dismissed.get(model) === run && state !== "starting") return;
    const v = cards.get(model) || makeCard(model);
    panel.hidden = false;
    if (v.card.dataset.run !== run) {
      v.card.dataset.run = run;
      v.events.replaceChildren();
    }
    if (state === "failed" && v.card.dataset.state !== state) v.details.open = true;
    if (state === "ready" && v.card.dataset.state !== state && !v.card.contains(document.activeElement)) v.details.open = false;
    v.card.dataset.state = state;
    v.close.hidden = state === "starting";
    const seconds = Math.max(0, Math.floor(elapsed_s));
    v.elapsed.textContent = minutes(seconds);
    // The last time this model took so long: the stone is that far up the slope. Without it nobody knows, and it climbs and slips.
    const usual = usually[model];
    if (state === "ready") {
      v.stone.setAttribute("state", "up");
      v.stone.setAttribute("at", 1);
      if (seconds > 2 && started_at && usual !== seconds) {
        usually[model] = seconds;
        try { localStorage.setItem("sisyphos-load-times", JSON.stringify(usually)); } catch { /* Known for this visit only. */ }
      }
    } else if (state === "starting") {
      const part = usual ? seconds / usual : 0;
      if (usual) v.stone.setAttribute("at", part < 0.85 ? part : 0.85 + 0.1 * (1 - Math.exp(-4 * (part - 0.85))));
      else { v.stone.removeAttribute("at"); v.stone.setAttribute("state", "busy"); }
    } else {
      v.stone.removeAttribute("at");
      v.stone.setAttribute("state", "down");
    }
    const label = [labels[state], state === "starting" ? item.stage : "", state === "starting" && item.events?.at(-1)?.detail?.includes("safetensors") ? item.events.at(-1).detail : ""].filter((text,i,a)=>text && a.indexOf(text)===i).join(" · ");
    if (v.stage.textContent !== label) v.stage.textContent = label;
    v.meta.textContent = [families[item.backend] || item.backend, started_at && "Başlangıç " + clock.format(started_at * 1000),
      state === "starting" && usual && "genelde " + minutes(usual) + " sürer"].filter(Boolean).join(" · ");
    const events = v.events;
    const follow = events.scrollHeight - events.clientHeight - events.scrollTop < 12 && document.activeElement !== events;
    const rows = item.events || [];
    const previous = new Map(Array.from(events.children, li => [li.dataset.key, li]));
    for (const e of rows) {
      const key = JSON.stringify([e.at, e.text, e.detail]);
      if (previous.delete(key)) continue;
      const li = node("li");
      li.dataset.key = key;
      li.append(node("time", clock.format(e.at * 1000)), node("span", e.text));
      if (e.detail && e.detail !== e.text) li.append(node("code", e.detail));
      events.append(li);
    }
    previous.forEach(li => li.remove());
    if (follow) events.scrollTop = events.scrollHeight;
  }
  async function poll() {
    try {
      const res = await fetch("/api/loading", {cache:"no-store", signal:AbortSignal.timeout(6000)});
      if (!res.ok) throw Error();
      const {items, online} = await res.json();
      if (online === false) throw Error();
      $("loading-stale").hidden = true;
      const live = new Set(pending.keys());
      for (const item of items) {
        if (pending.has(item.model) && item.state !== "starting") continue;
        live.add(item.model);
        update(item);
      }
      for (const [name, v] of cards) {
        if (live.has(name)) continue;
        if (!v.details.open && !v.card.contains(document.activeElement)) remove(name);
        else if (v.card.dataset.state === "starting") {
          v.card.dataset.state = "stopped";
          v.stage.textContent = "Yükleme takibi sona erdi";
          v.close.hidden = false;
        }
      }
    } catch {
      $("loading-stale").hidden = false;
    } finally {
      setTimeout(poll, 2000);
    }
  }
  poll();
  return {
    begin(model) {
      pending.add(model);
      dismissed.delete(model);
      update({model, state:"starting", stage:"İstek gönderiliyor", started_at:0, elapsed_s:0});
    },
    end(model) {
      pending.delete(model);
      if (cards.get(model)?.card.dataset.run === "0") remove(model);
    }
  };
})();
