"use strict";

// The server doctor's report. It is measured when the page is opened and with "Yenile", never in the background.
// Never "no problem" while a place could not be looked at.
function healthSentence(findings, blind) {
  const count = (level) => findings.filter((row) => row.severity === level).length;
  const critical = count("critical"), warning = count("warning"), rest = findings.length - critical - warning;
  const parts = [];
  if (critical) parts.push(critical + " kritik sorun");
  if (warning) parts.push(warning + " uyarı");
  let text = parts.length ? parts.join(" ve ") + " var" : (blind ? "Bakılan yerlerde sorun yok" : "Sorun yok");
  if (rest) text += parts.length ? ", ayrıca " + rest + " bilgi" : ", " + rest + " bilgi var";
  return text + (blind ? "; " + blind + " yere bakılamadı" : "");
}

function healthLevel(findings, blind) {
  return ["critical", "warning"].find((level) => findings.some((row) => row.severity === level)) || (blind ? "unknown" : "good");
}

(() => {
  const refresh = $("health-refresh"), report = $("health-report"), verdict = $("health-verdict"), trouble = $("health-error");
  const levels = {critical: "Kritik", warning: "Uyarı", info: "Bilgi"};
  const number = new Intl.NumberFormat("tr-TR", {maximumFractionDigits: 1});
  const moment = new Intl.DateTimeFormat("tr-TR", {day: "numeric", month: "long", hour: "2-digit", minute: "2-digit", second: "2-digit"});
  let measuring = false, shown = false;

  function finding(row) {
    const item = node("li"), text = node("div");
    item.dataset.level = Object.hasOwn(levels, row.severity) ? row.severity : "info";
    text.append(node("h2", row.title), node("p", row.evidence), node("p", row.advice, "health-advice"));
    item.append(node("strong", levels[item.dataset.level]), text);
    return item;
  }

  function measure(name, value, detail, used) {
    const box = node("div");
    box.append(node("dt", name), node("dd", value));
    if (used !== undefined) {
      const bar = node("meter");
      bar.max = 100;
      bar.value = used;  // no colour of its own: what is a problem is for the doctor's rules to say
      bar.setAttribute("aria-label", name + " doluluğu");
      box.append(bar);
    }
    box.append(node("small", detail));
    return box;
  }

  function measures(numbers) {
    const missing = (name) => measure(name, "—", "Bakılamadı");
    const memory = numbers.memory, load = numbers.load_1_5_15, waits = numbers.pressure, gib = (mb) => number.format(mb / 1024);
    const boxes = [
      numbers.uptime_days == null ? missing("Açık kalma süresi") : measure("Açık kalma süresi", number.format(numbers.uptime_days) + " gün", "Son yeniden başlatmadan beri"),
      load && numbers.cpu_cores ? measure("İşlemci yükü", number.format(load[0]) + " / " + numbers.cpu_cores + " çekirdek", "Son 1 dakikanın ortalaması") : missing("İşlemci yükü"),
    ];
    if (memory) {
      boxes.push(measure("Bellek", gib(memory.available_mb) + " GB boş", "Toplam " + gib(memory.total_mb) + " GB", 100 - memory.available_pct));
      if (memory.swap_total_mb) {
        boxes.push(measure("Takas", gib(memory.swap_free_mb) + " GB boş", "Toplam " + gib(memory.swap_total_mb) + " GB",
          100 - 100 * memory.swap_free_mb / memory.swap_total_mb));
      }
    } else boxes.push(missing("Bellek"));
    boxes.push(waits ? measure("Disk beklemesi", "%" + number.format(waits.io_some_pct), "İşlerin diski beklediği süre") : missing("Disk beklemesi"));
    if (numbers.disks) {
      boxes.push(...numbers.disks.map((disk) => measure("Disk " + disk.mount, number.format(disk.free_gb) + " GB boş",
        "Toplam " + number.format(disk.total_gb) + " GB", 100 - disk.free_pct)));
    } else boxes.push(missing("Diskler"));
    return boxes;
  }

  function show(data) {
    $("health-time").textContent = moment.format(new Date(data.at.replace(" ", "T"))) + " ölçüldü";
    verdict.textContent = healthSentence(data.findings, data.unknown.length);
    verdict.dataset.level = healthLevel(data.findings, data.unknown.length);
    $("health-findings").replaceChildren(...data.findings.map(finding));
    $("health-findings").hidden = !data.findings.length;
    $("health-unknown-list").replaceChildren(...data.unknown.map((row) => {
      const item = node("li");
      item.append(node("strong", row.name), node("span", row.reason));
      return item;
    }));
    $("health-unknown").hidden = !data.unknown.length;
    $("health-measures").replaceChildren(...measures(data.numbers));
    $("health-numbers").hidden = false;
    shown = true;
  }

  async function update() {
    if (measuring) return;
    measuring = true;
    refresh.disabled = true;
    refresh.replaceChildren(Hill.waiting("Ölçülüyor"));
    report.setAttribute("aria-busy", "true");
    trouble.hidden = true;
    if (!shown) {
      report.hidden = false;
      verdict.textContent = "Ölçülüyor, birkaç saniye sürer";
    }
    try {
      show(await api("health-report", "POST"));
    } catch (error) {
      // An older report stays, with its own time above it.
      trouble.textContent = error.message + (shown ? " Aşağıdaki eski ölçüm." : "");
      trouble.hidden = false;
      report.hidden = !shown;
    } finally {
      measuring = false;
      refresh.disabled = false;
      refresh.textContent = "Yenile";
      report.setAttribute("aria-busy", "false");
    }
  }

  refresh.onclick = update;
  window.addEventListener("panel-page", (event) => { if (event.detail === "health") update(); });
  if (page === "health") update();
})();
