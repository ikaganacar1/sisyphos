"use strict";

(() => {
  const section = $("page-history");
  const charts = $("history-charts");
  const entitySelect = $("history-entity");
  const dateForm = $("history-dates");
  const readout = $("history-readout");
  const tableMetric = $("history-table-metric");
  const labels = {
    gpu: {
      memory_mib: ["VRAM kullanımı", "GiB"],
      load: ["GPU yükü", "%"],
      temperature: ["Sıcaklık", "°C"],
      power: ["Güç", "W"],
    },
    model: {
      memory_mib: ["Model VRAM’i", "GiB"],
      temperature: ["GPU sıcaklığı", "°C"],
      weights_mib: ["Ağırlık belleği", "GiB"],
      weights_mib_per_rank: ["Ağırlık belleği · GPU başına", "GiB"],
      kv_mib: ["KV cache belleği", "GiB"],
      kv_mib_per_rank: ["KV cache belleği · GPU başına", "GiB"],
      kv_utilization: ["KV cache doluluğu", "%"],
      kv_used_mib_per_rank: ["Tahmini KV kullanımı · GPU başına", "GiB"],
      recurrent_mib: ["Tekrarlayan durum belleği", "GiB"],
      waiting: ["Bekleyen istek", ""],
      processing: ["İşlenen istek", ""],
      engine_decode: ["Motorun raporladığı üretim hızı", "tok/sn"],
      ttft_ms: ["Motorun raporladığı ilk token süresi", "ms"],
      latency_ms: ["Motorun raporladığı yanıt süresi", "ms"],
    },
    requests: {
      requests: ["İstek sayısı", "", true],
      errors: ["Başarısız istek", "", true],
      latency_ms: ["Başarılı istek süresi", "ms"],
      tokens_per_second: ["Üretim hızı", "tok/sn"],
      prompt_per_second: ["Prefill hızı", "tok/sn"],
      input_tokens: ["Giriş tokeni", "tok"],
      output_tokens: ["Çıkış tokeni", "tok"],
      cache_tokens: ["Cache’den okunan token", "tok"],
      reasoning_tokens: ["Akıl yürütme tokeni", "tok"],
      draft_tokens: ["Taslak token", "tok"],
      draft_acc_tokens: ["Kabul edilen taslak token", "tok"],
    },
  };
  const scopes = Object.keys(labels);
  const shortDate = new Intl.DateTimeFormat("tr-TR", {day: "numeric", month: "short", timeZone: "UTC"});
  const fullDate = new Intl.DateTimeFormat("tr-TR", {day: "numeric", month: "long", year: "numeric", timeZone: "UTC"});
  const whole = new Intl.NumberFormat("tr-TR", {maximumFractionDigits: 0});
  const fraction = new Intl.NumberFormat("tr-TR", {maximumFractionDigits: 1});
  const compact = new Intl.NumberFormat("tr-TR", {notation: "compact", maximumFractionDigits: 1});
  let scope = "gpu", days = 30, custom, data, serial = 0, panels = [], calendar = [], cursor = null;
  const entities = {};
  const resize = new ResizeObserver(() => redraw());

  function dateText(day, formatter = fullDate) {
    return formatter.format(new Date(day + "T00:00:00Z"));
  }

  function datesBetween(start, end) {
    const result = [];
    const last = Date.parse(end);
    for (let at = Date.parse(start); at <= last; at += 86400000) {
      result.push(new Date(at).toISOString().slice(0, 10));
    }
    return result;
  }

  function display(value, unit) {
    return value == null ? "—" : fraction.format(unit === "GiB" ? value / 1024 : value) + (unit ? " " + unit : "");
  }

  function chartCard(key, spec, values) {
    const [title, unit, totalOnly] = spec;
    const card = node("article", null, "history-card");
    const heading = node("header", null, "history-card-head");
    const summary = node("div", null, "history-card-summary");
    const total = values.reduce((sum, row) => sum + row.total, 0);
    const count = values.reduce((sum, row) => sum + row.samples, 0);
    const peak = Math.max(...values.map((row) => row.peak));
    summary.append(node("strong", totalOnly ? whole.format(total) : display(total / count, unit)),
      node("small", totalOnly ? "Dönem toplamı" : "Dönem ortalaması"));
    heading.append(node("h2", title), summary);
    if (!totalOnly) {
      const badge = node("span", "Zirve " + display(peak, unit), "history-peak");
      heading.append(badge);
    }
    const canvas = node("canvas");
    canvas.tabIndex = 0;
    canvas.setAttribute("role", "img");
    canvas.setAttribute("aria-label", title + " günlük grafiği. Gün değiştirmek için yön tuşlarını kullan.");
    canvas.setAttribute("aria-describedby", "history-readout");
    const detail = node("p", "\u00a0", "history-card-detail");
    const byDay = new Map(values.map((row) => [row.day, row]));
    const panel = {key, spec, byDay, canvas, detail};
    canvas.onpointermove = (event) => {
      const box = canvas.getBoundingClientRect();
      setCursor(Math.round((event.clientX - box.left - 47) / Math.max(1, box.width - 60) * (calendar.length - 1)));
    };
    canvas.onpointerleave = () => { if (document.activeElement !== canvas) setCursor(null); };
    canvas.onkeydown = (event) => {
      const steps = {ArrowLeft: -1, ArrowRight: 1};
      if (event.key in steps) {
        event.preventDefault();
        setCursor(cursor == null ? calendar.length - 1 : cursor + steps[event.key]);
      } else if (event.key === "Home" || event.key === "End") {
        event.preventDefault();
        setCursor(event.key === "Home" ? 0 : calendar.length - 1);
      } else if (event.key === "Escape") {
        setCursor(null);
      }
    };
    card.append(heading, canvas, detail);
    panels.push(panel);
    resize.observe(canvas);
    return card;
  }

  function draw(panel, theme) {
    const {canvas, spec, byDay} = panel;
    const [, unit, totalOnly] = spec;
    const width = canvas.clientWidth, height = canvas.clientHeight;
    if (!width || !height) return;
    const density = window.devicePixelRatio || 1;
    if (canvas.width !== Math.round(width * density) || canvas.height !== Math.round(height * density)) {
      canvas.width = Math.round(width * density);
      canvas.height = Math.round(height * density);
    }
    const ctx = canvas.getContext("2d");
    const tone = (name) => theme.getPropertyValue(name).trim();
    const scale = unit === "GiB" ? 1 / 1024 : 1;
    const left = 47, right = width - 13, top = 11, bottom = height - 24;
    const x = (index) => calendar.length === 1 ? (left + right) / 2 : left + index * (right - left) / (calendar.length - 1);
    const vals = [...byDay.values()];
    const limit = unit === "%" ? 100 : Math.max(1, ...vals.map((row) => totalOnly ? row.total : row.peak)) * 1.1;
    const low = Math.min(0, ...vals.map((row) => row.average));
    const y = (value) => bottom - (value - low) * (bottom - top) / (limit - low);
    ctx.setTransform(density, 0, 0, density, 0, 0);
    ctx.clearRect(0, 0, width, height);
    ctx.font = "11px ui-monospace, monospace";
    ctx.textBaseline = "middle";
    ctx.fillStyle = tone("--dim");
    ctx.strokeStyle = tone("--line");
    ctx.textAlign = "right";
    for (let tick = 0; tick <= 4; tick++) {
      const value = low + (limit - low) * tick / 4;
      const at = y(value);
      ctx.beginPath();
      ctx.moveTo(left, at);
      ctx.lineTo(right, at);
      ctx.stroke();
      ctx.fillText(compact.format(value * scale), left - 6, at);
    }
    const marks = new Set([0, Math.floor((calendar.length - 1) / 2), calendar.length - 1]);
    for (const index of marks) {
      ctx.textAlign = index === 0 ? "left" : index === calendar.length - 1 ? "right" : "center";
      ctx.fillText(dateText(calendar[index], shortDate), x(index), height - 10);
    }
    if (cursor != null) {
      ctx.strokeStyle = tone("--soft");
      ctx.setLineDash([3, 4]);
      ctx.beginPath();
      ctx.moveTo(x(cursor), top);
      ctx.lineTo(x(cursor), bottom);
      ctx.stroke();
      ctx.setLineDash([]);
    }
    if (totalOnly) {
      ctx.fillStyle = tone("--accent");
      const barWidth = Math.min(16, (right - left) / Math.max(calendar.length, 1) * .7);
      calendar.forEach((day, index) => {
        const value = byDay.get(day)?.total;
        if (value != null) ctx.fillRect(x(index) - barWidth / 2, y(value), barWidth, Math.max(1, bottom - y(value)));
      });
      return;
    }

    function line(key, color, dashed) {
      ctx.strokeStyle = color;
      ctx.fillStyle = color;
      ctx.lineWidth = 1.8;
      ctx.setLineDash(dashed ? [4, 4] : []);
      ctx.beginPath();
      let separated = true;
      calendar.forEach((day, index) => {
        const value = byDay.get(day)?.[key];
        if (value == null) { separated = true; return; }
        if (separated) ctx.moveTo(x(index), y(value));
        else ctx.lineTo(x(index), y(value));
        separated = false;
      });
      ctx.stroke();
      ctx.setLineDash([]);
      calendar.forEach((day, index) => {
        const value = byDay.get(day)?.[key];
        if (value == null) return;
        const connects = byDay.has(calendar[index - 1]) || byDay.has(calendar[index + 1]);
        if (connects && index !== cursor) return;
        ctx.beginPath();
        ctx.arc(x(index), y(value), index === cursor ? 3.4 : 2.4, 0, Math.PI * 2);
        ctx.fill();
      });
    }

    line("p95", tone("--good"), true);
    line("peak", tone("--graph-second"), true);
    line("average", tone("--accent"), false);
  }

  function redraw() {
    if (section.hidden) return;
    const theme = getComputedStyle(document.documentElement);
    panels.forEach((panel) => draw(panel, theme));
  }

  function setCursor(index) {
    const next = index == null ? null : Math.max(0, Math.min(calendar.length - 1, index));
    if (cursor === next) return;
    cursor = next;
    const day = calendar[cursor];
    readout.textContent = day ? dateText(day) : "Bir gün seçmek için grafikte gez.";
    for (const panel of panels) {
      const [, unit, totalOnly] = panel.spec;
      const item = panel.byDay.get(day);
      panel.detail.textContent = !day ? "\u00a0" : !item ? "Bu gün ölçüm yok"
        : totalOnly ? whole.format(item.total) + " kayıt"
          : display(item.average, unit) + " ortalama  ·  " + display(item.peak, unit) + " zirve"
              + (item.p95 == null ? "" : "  ·  " + display(item.p95, unit) + " ≈P95")
              + "  ·  " + whole.format(item.samples) + " örnek";
    }
    redraw();
  }

  function renderTable() {
    if (!data || !tableMetric.value || !$("history-details").open) return;
    const key = tableMetric.value;
    const [, unit, totalOnly] = labels[data.scope][key];
    const table = node("table");
    const head = table.createTHead().insertRow();
    const hasP95 = data.metrics[key].some((item) => item.p95 != null);
    const columns = totalOnly ? ["Tarih", "Toplam"] : ["Tarih", "Ortalama", "Zirve", ...(hasP95 ? ["≈P95"] : []), "Örnek"];
    for (const title of columns) {
      const cell = node("th", title);
      cell.scope = "col";
      head.append(cell);
    }
    const body = table.createTBody();
    for (const item of data.metrics[key].slice().reverse()) {
      const tr = body.insertRow();
      const values = totalOnly ? [whole.format(item.total)]
        : [display(item.average, unit), display(item.peak, unit),
            ...(hasP95 ? [display(item.p95, unit)] : []), whole.format(item.samples)];
      [dateText(item.day), ...values].forEach((value, index) => tr.append(node("td", value, index ? "num" : "")));
    }
    $("history-table").replaceChildren(table);
  }

  function render(result) {
    data = result;
    calendar = datesBetween(result.start, result.end);
    $("history-window").textContent = dateText(result.start) + " – " + dateText(result.end) + " · İstanbul saati";
    dateForm.elements.start.value = result.start;
    dateForm.elements.end.value = result.end;
    const choices = result.entities.map((item) => new Option(item.label, item.id));
    if (scope === "requests") choices.unshift(new Option("Tüm modeller", ""));
    if (result.entity && !choices.some((option) => option.value === result.entity)) {
      choices.push(new Option(result.entity, result.entity));
    }
    entitySelect.replaceChildren(...choices);
    entitySelect.disabled = !choices.length;
    entitySelect.value = result.entity || "";
    if (result.entity) entities[scope] = result.entity;

    resize.disconnect();
    panels = [];
    cursor = null;
    readout.textContent = "Bir gün seçmek için grafikte gez.";
    const available = Object.entries(labels[scope]).filter(([key]) => result.metrics[key]?.length);
    const details = $("history-details");
    details.hidden = !available.length;
    $("history-legend").hidden = !available.length;
    $("history-legend").querySelectorAll("[data-legend]").forEach((item) => {
      if (item.dataset.legend === "p95") {
        item.hidden = scope !== "requests" || !result.metrics.latency_ms?.some((row) => row.p95 != null);
      } else {
        item.hidden = !available.some(([, spec]) => Boolean(spec[2]) === (item.dataset.legend === "total"));
      }
    });
    if (!available.length) {
      charts.replaceChildren(empty("Seçilen tarih aralığında ölçüm yok."));
      return;
    }
    charts.replaceChildren(...available.map(([key, spec]) => chartCard(key, spec, result.metrics[key])));
    const previousMetric = tableMetric.value;
    tableMetric.replaceChildren(...available.map(([key, spec]) => new Option(spec[0], key)));
    if (available.some(([key]) => key === previousMetric)) tableMetric.value = previousMetric;
    renderTable();
    redraw();
  }

  async function loadHistory() {
    if (section.hidden) return;
    const requested = ++serial;
    const params = new URLSearchParams({scope, days, ...custom});
    if (entities[scope]) params.set("entity", entities[scope]);
    charts.setAttribute("aria-busy", "true");
    entitySelect.disabled = true;
    try {
      const result = await api("history?" + params);
      if (requested === serial) render(result);
    } catch (error) {
      if (requested === serial) {
        resize.disconnect();
        panels = [];
        charts.replaceChildren(empty(error.message));
        $("history-details").hidden = true;
        $("history-legend").hidden = true;
      }
    } finally {
      if (requested === serial) charts.setAttribute("aria-busy", "false");
    }
  }

  function refreshControls() {
    $("history-scopes").querySelectorAll("button").forEach((button) =>
      button.setAttribute("aria-pressed", String(button.dataset.scope === scope)));
    $("history-periods").querySelectorAll("button").forEach((button) =>
      button.setAttribute("aria-pressed", String(!custom && Number(button.dataset.days) === days)));
  }

  $("history-scopes").onclick = (event) => {
    const selected = event.target.closest("[data-scope]")?.dataset.scope;
    if (!scopes.includes(selected) || selected === scope) return;
    scope = selected;
    refreshControls();
    loadHistory();
  };
  $("history-periods").onclick = (event) => {
    const selected = event.target.closest("[data-days]")?.dataset.days;
    if (!selected) return;
    days = Number(selected);
    custom = undefined;
    refreshControls();
    loadHistory();
  };
  entitySelect.onchange = () => {
    entities[scope] = entitySelect.value;
    loadHistory();
  };
  dateForm.onsubmit = (event) => {
    event.preventDefault();
    custom = Object.fromEntries(new FormData(dateForm));
    $("history-date-range").open = false;
    refreshControls();
    loadHistory();
  };
  $("history-details").ontoggle = renderTable;
  tableMetric.onchange = renderTable;
  window.addEventListener("panel-page", (event) => { if (event.detail === "history") loadHistory(); });
  window.addEventListener("history-model", (event) => {
    scope = "model";
    entities.model = event.detail;
    refreshControls();
    loadHistory();
  });
  new MutationObserver(redraw).observe(document.documentElement, {
    attributes: true, attributeFilter: ["data-theme", "data-palette"],
  });
  setInterval(() => { if (cursor == null && !dateForm.contains(document.activeElement)) loadHistory(); }, 60000);
  if (!section.hidden) loadHistory();
})();
