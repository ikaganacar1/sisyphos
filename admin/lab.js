"use strict";

const labForm = $("lab-form");
const labPresets = {
  reason: "17 × 19 işlemini hesapla. Sonucu ve kısa bir doğrulama adımını yaz.",
  code: "JavaScript'te bir dizinin benzersiz öğelerini ilk sıralarını koruyarak döndüren kısa bir fonksiyon yaz.",
  summary: "Şu metni iki maddede özetle: İlk deneyde ortalama yanıt süresi 2,4 saniyeydi. Önbellek açıldıktan sonra süre 1,3 saniyeye indi, GPU kullanımı aynı kaldı.",
};
const labRuns = [];
let labBaseline, labAbort, labSequence = 0;

function labModels(wanted = labForm.elements.model.value) {
  if (!config) return;
  const models = config.models.filter(model => !model.embeddings);
  labForm.elements.model.replaceChildren(...models.map(model =>
    new Option(model.name + " · " + families[model.backend], model.name)));
  const preferred = models.find(model => model.name === wanted)
    || models.find(model => active[model.name]?.state === "ready")
    || models.find(model => model.backend === "vllm")
    || models[0];
  if (preferred) labForm.elements.model.value = preferred.name;
  $("lab-run").disabled = !preferred || Boolean(labAbort);
}

window.addEventListener("models-changed", () => labModels());
window.addEventListener("lab-select", event => labModels(event.detail));
labModels();

for (const button of labForm.querySelectorAll("[data-preset]")) {
  button.onclick = () => {
    labForm.elements.prompt.value = labPresets[button.dataset.preset];
    labForm.elements.prompt.focus();
  };
}

if (isPreview) {
  $("lab-run").textContent = "Örneği çalıştır";
  $("lab-mode").textContent = "Önizlemede örnek yanıt ve ölçümler gösterilir.";
  labForm.elements.prompt.value = labPresets.reason;
} else {
  $("lab-mode").textContent = "Seçili model yüklü değilse ilk çıktı süresine model yüklemesi de girer.";
}

function labMetrics(run = {}) {
  const label = run.source === "engine" ? "Motor üretimi"
    : run.source === "sample" ? "Örnek üretim" : "Akış hızı (tahmini)";
  $("lab-metrics").replaceChildren(
    metric("İlk çıktı", format(run.first, " ms")),
    metric("Toplam süre", format(run.duration, " ms")),
    metric("Çıkış tokenı", format(run.tokens)),
    metric(label, format(run.rate, " tok/sn", 1)),
  );
}

function labStatus(message, state = "") {
  const label = $("lab-status");
  if (label.textContent !== message) label.textContent = message;
  label.className = "state" + (state ? " " + state : "");
}

function labOutput(answer, reasoning) {
  $("lab-output").textContent = answer || "Yanıt bekleniyor…";
  $("lab-reasoning").hidden = !reasoning;
  $("lab-reasoning-text").textContent = reasoning;
  $("lab-copy").disabled = !answer;
}

function relative(value, reference, unit) {
  return value == null || reference == null ? "—" : (value >= reference ? "+" : "") + format(value - reference, unit, 1);
}

function labHistory() {
  const box = $("lab-history");
  const baseline = labRuns.find(run => run.id === labBaseline);
  $("lab-baseline").textContent = baseline ? "Referans: " + baseline.model : "";
  if (!labRuns.length) {
    box.replaceChildren(empty("Karşılaştırmak için iki test çalıştırabilirsiniz."));
    return;
  }
  const wrapper = node("div", null, "table-wrap");
  const table = node("table");
  const header = node("tr");
  for (const label of ["Model", "İlk çıktı", "Toplam", "Çıkış", "Üretim", "Referansa fark", ""]) {
    header.append(node("th", label));
  }
  const head = node("thead");
  head.append(header);
  const body = node("tbody");
  for (const run of labRuns) {
    const row = node("tr");
    const same = baseline && run !== baseline && run.prompt === baseline.prompt
      && run.sample === baseline.sample && run.max_tokens === baseline.max_tokens;
    const difference = same
      ? relative(run.first, baseline.first, " ms") + " ilk çıktı" +
        (run.source === baseline.source && run.rate != null && baseline.rate != null
          ? " · " + relative(run.rate, baseline.rate, " tok/sn") : "")
      : run === baseline ? "Referans" : "—";
    const name = node("td", run.model);
    const metrics = [
      format(run.first, " ms"), format(run.duration, " ms"), format(run.tokens),
      format(run.rate, " tok/sn", 1),
    ].map(value => node("td", value, "num"));
    const actions = node("td");
    const options = node("div", null, "controls");
    options.append(button("Yanıtı aç", () => {
      if (labAbort) return;
      $("lab-output-model").textContent = run.model;
      labOutput(run.answer || "Model metin yanıtı döndürmedi.", run.reasoning);
      if (!run.answer) $("lab-copy").disabled = true;
      labMetrics(run);
      labStatus(run.sample ? "Örnek veri" : "Geçmiş test", "ready");
      $("lab-output").focus({preventScroll: true});
      $("lab-output").scrollIntoView({block: "nearest", behavior: "auto"});
    }, {disabled: Boolean(labAbort)}));
    options.append(button(run === baseline ? "Referansı kaldır" : "Referans al", () => {
      labBaseline = run === baseline ? null : run.id;
      labHistory();
    }));
    actions.append(options);
    row.append(name, ...metrics, node("td", difference), actions);
    body.append(row);
  }
  table.append(head, body);
  wrapper.append(table);
  box.replaceChildren(wrapper);
}

async function simulateTrial(run, signal) {
  if (run.prompt === labPresets.reason) {
    run.reasoning = "19 = 20 − 1. 17 × 20 = 340, ardından 17 çıkarılır.";
    run.answer = "17 × 19 = 323. Kontrol: 340 − 17 = 323.";
  } else if (run.prompt === labPresets.code) {
    run.answer = "const unique = (items) => [...new Set(items)];";
  } else if (run.prompt === labPresets.summary) {
    run.answer = "• Önbellek sonrası yanıt süresi 2,4 saniyeden 1,3 saniyeye indi.\n• GPU kullanımı değişmedi.";
  } else {
    run.answer = "Bu örnek akış, istemi işlemek için bir model başlatmadan test alanını gösterir.";
  }
  await new Promise(resolve => setTimeout(resolve, 180));
  if (signal.aborted) throw new DOMException("Aborted", "AbortError");
  run.first = 280;
  run.duration = 1320;
  run.tokens = 42;
  run.rate = 39.4;
  run.source = "sample";
  labOutput(run.answer, run.reasoning);
}

async function startLab(event) {
  event.preventDefault();
  if (labAbort) return;
  const fields = labForm.elements;
  const prompt = fields.prompt.value.trim();
  if (!prompt) return fields.prompt.focus();
  const params = {model: fields.model.value, prompt, max_tokens: Number(fields.max_tokens.value),
                  temperature: Number(fields.temperature.value), use_tuning: fields.use_tuning.checked};
  const run = {id: ++labSequence, ...params, sample: isPreview, first: null, tokens: null,
               reasoning: "", answer: "", rate: null};
  const aborter = new AbortController();
  labAbort = aborter;
  const inputs = [...labForm.querySelectorAll("input,select,textarea,button[data-preset]")];
  inputs.forEach(el => { el.disabled = true; });
  $("lab-run").disabled = true;
  $("lab-stop").disabled = false;
  $("lab-output-model").textContent = run.model;
  labStatus(isPreview ? "Örnek" : "Bekleniyor", "pending");
  labOutput("", "");
  labMetrics();
  const start = performance.now();
  let last, complete = false;
  try {
    if (isPreview) {
      await simulateTrial(run, aborter.signal);
      complete = true;
    } else {
      const response = await fetch("/api/lab", {
        method: "POST", headers: {"Content-Type": "application/json", "X-Llama-Swap-Admin": "1"},
        signal: aborter.signal, body: JSON.stringify(params),
      });
      await readServerEvents(response, data => {
        if (!data) { complete = true; return; }
        if (data.error) throw new Error(data.error.message || "Motor test isteğini reddetti.");
        const choice = data.choices?.[0];
        const content = choice?.delta || choice?.message;
        const reasoning = content?.reasoning_content || content?.reasoning || "";
        const text = typeof content?.content === "string" ? content.content : "";
        if (text || reasoning) {
          const now = performance.now() - start;
          if (choice.delta) {
            if (run.first == null) {
              run.first = now;
              labMetrics(run);
            }
            last = now;
          }
          run.answer += text;
          run.reasoning += reasoning;
          labStatus("Akıyor", "ready");
          labOutput(run.answer, run.reasoning);
        }
        if (choice?.finish_reason) complete = true;
        if (Number.isInteger(data.usage?.completion_tokens)) run.tokens = data.usage.completion_tokens;
        const measured = engineRate(data);
        if (measured) {
          run.rate = measured.value;
          run.source = "engine";
        }
      });
      if (!complete) throw new Error("Model akışı sonlandırılmadan kesildi.");
      run.duration = performance.now() - start;
      if (run.rate == null && run.tokens > 1 && run.first != null && last > run.first) {
        run.rate = 1000 * (run.tokens - 1) / (last - run.first);
        run.source = "stream";
      }
    }
    labOutput(run.answer || "Model metin yanıtı döndürmedi.", run.reasoning);
    if (!run.answer) $("lab-copy").disabled = true;
    labMetrics(run);
    labStatus(isPreview ? "Örnek veri" : "Tamamlandı", "ready");
    labRuns.unshift(run);
    labRuns.length = Math.min(labRuns.length, 8);
  } catch (error) {
    run.duration = performance.now() - start;
    labMetrics(run);
    labStatus(error.name === "AbortError" ? "Durduruldu" : "Hata", "pending");
    if (error.name !== "AbortError") tell(error.message);
  } finally {
    labAbort = null;
    inputs.forEach(el => { el.disabled = false; });
    $("lab-run").disabled = false;
    $("lab-stop").disabled = true;
    // Draw the table only now: while labAbort is set its "Yanıtı aç" buttons are disabled.
    labHistory();
  }
}

labForm.onsubmit = startLab;
$("lab-stop").onclick = () => labAbort?.abort();
$("lab-copy").onclick = () => copyText($("lab-output").textContent, "Yanıt kopyalandı.");
labForm.addEventListener("keydown", event => {
  if ((event.ctrlKey || event.metaKey) && event.key === "Enter") {
    event.preventDefault();
    labForm.requestSubmit($("lab-run"));
  }
});

labMetrics();
labHistory();
