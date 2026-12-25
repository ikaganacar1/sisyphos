"use strict";

(() => {
  const form = $("chat-form"), input = $("chat-input"), selector = $("chat-model");
  const transcript = $("chat-transcript"), notice = $("chat-error"), sidebar = $("chat-sidebar");
  // One storage key per conversation, so two tabs never overwrite each other's lists.
  const legacyKey = "sisyphos-chat-history-v1";
  const threadPrefix = "sisyphos-chat-v2-t-", gonePrefix = "sisyphos-chat-v2-gone-";
  const activeKey = "sisyphos-chat-v2-active";
  const goneDays = 30;
  const fileLimit = 128 * 1024;
  const textExtensions = /\.(txt|md|csv|json|ya?ml|ini|log|py|js|ts|html|css|c|cpp|sh|xml)$/i;
  const threads = new Map();
  let activeId = "", selected = "", request, edit, attachments = [];

  const markdown = window.markdownit?.({html: false, linkify: false, breaks: true});
  if (markdown) {
    markdown.renderer.rules.image = (tokens, index) =>
      markdown.utils.escapeHtml(tokens[index].content || "Görsel");
    markdown.renderer.rules.link_open = (tokens, index, options, env, renderer) => {
      tokens[index].attrSet("target", "_blank");
      tokens[index].attrSet("rel", "noopener noreferrer");
      return renderer.renderToken(tokens, index, options, env);
    };
  }

  function cleanMessages(messages, model) {
    return messages.filter((entry) => entry && ["user", "assistant"].includes(entry.role)
        && typeof entry.content === "string").map((entry) => ({
      role: entry.role, content: entry.content, model: typeof entry.model === "string" ? entry.model : model,
      reasoning: typeof entry.reasoning === "string" ? entry.reasoning : "",
      stopped: entry.stopped === true, cutoff: entry.cutoff === true,
      rate: Number.isFinite(entry.rate) && entry.rate > 0 ? entry.rate : undefined,
      timingSource: ["llama.cpp", "vLLM"].includes(entry.timingSource) ? entry.timingSource : undefined,
      tokens: Number.isInteger(entry.tokens) && entry.tokens >= 0 ? entry.tokens : undefined,
      files: Array.isArray(entry.files) ? entry.files.filter((file) => file
        && typeof file.name === "string" && typeof file.content === "string").map(({name, content}) => ({name, content})) : [],
    }));
  }

  function branchTitle(title) {
    const prefix = title.replace(/ · Dal(?: \d+)?$/, "").slice(0, 52) + " · Dal";
    const existing = new Set([...threads.values()].map((item) => item.title));
    if (!existing.has(prefix)) return prefix;
    let number = 2;
    while (existing.has(prefix + " " + number)) number++;
    return prefix + " " + number;
  }

  function createThread(model, title, messages = []) {
    const id = Array.from(crypto.getRandomValues(new Uint8Array(12)), (v) => v.toString(16).padStart(2, "0")).join("");
    const thread = {id, model, title, messages, updated: Date.now()};
    threads.set(id, thread);
    return thread;
  }

  function validThread(thread) {
    return thread && typeof thread.id === "string" && typeof thread.model === "string"
      && typeof thread.title === "string" && Array.isArray(thread.messages);
  }

  function stamp(thread) { return Number.isFinite(thread.saved) ? thread.saved : thread.updated || 0; }

  function storedThread(id) {
    try {
      const thread = JSON.parse(localStorage.getItem(threadPrefix + id) || "null");
      return validThread(thread) && thread.id === id
        ? {...thread, messages: cleanMessages(thread.messages, thread.model)} : null;
    } catch { return null; }
  }

  function isGone(id) {
    try { return localStorage.getItem(gonePrefix + id) !== null; } catch { return false; }
  }

  function sameMessage(a, b) { return a.role === b.role && a.content === b.content; }

  // Another tab saved this conversation after us. Nothing we hold may be lost, and its title and model win.
  // Returns true when our messages still have to be written.
  function mergeStored(thread, stored) {
    const mine = thread.messages, theirs = stored.messages;
    let common = 0;
    while (common < mine.length && common < theirs.length && sameMessage(mine[common], theirs[common])) common++;
    const writeMine = common === theirs.length && mine.length > theirs.length;
    if (common === mine.length || common === theirs.length) {
      // One history contains the other: keep the longer one.
      Object.assign(thread, stored, {messages: writeMine ? mine : theirs});
      if (thread.id === activeId) selected = thread.model;
      return writeMine;
    }
    // The histories really diverged: the finished answer becomes its own conversation.
    const branch = createThread(thread.model, branchTitle(stored.title), mine);
    persistThread(branch);
    Object.assign(thread, stored);
    activeId = branch.id;
    selected = branch.model;
    tell("“" + stored.title + "” sohbeti başka bir sekmede de değişmişti. Biten yanıt “" + branch.title
      + "” adlı ayrı bir sohbet olarak kaydedildi.");
    return false;
  }

  // Writes one conversation. Another tab's newer copy is merged in, a deleted one stays deleted.
  function persistThread(thread) {
    if (isGone(thread.id)) { forget(thread.id); return true; }
    const stored = storedThread(thread.id);
    if (stored && stamp(stored) > stamp(thread)) {
      if (!mergeStored(thread, stored)) return true;
      thread.saved = stamp(stored);
    }
    thread.saved = Math.max(Date.now(), stamp(thread) + 1);
    try {
      localStorage.setItem(threadPrefix + thread.id, JSON.stringify(thread));
      return true;
    } catch {
      tell("Tarayıcı depolaması dolu, sohbet kaydedilemedi. Sohbeti JSON olarak dışa aktarabilirsin.");
      return false;
    }
  }

  function forget(id) {
    threads.delete(id);
    if (activeId === id) activeId = "";
  }

  function deleteThread(id) {
    forget(id);
    try {
      localStorage.removeItem(threadPrefix + id);
      localStorage.setItem(gonePrefix + id, String(Date.now()));
    } catch { /* Without storage there is nothing to delete. */ }
  }

  function rememberActive() {
    try {
      sessionStorage.setItem(activeKey, activeId);
      localStorage.setItem(activeKey, activeId);
    } catch { /* The conversation list still works without it. */ }
  }

  // Moves the old single key one conversation at a time, smallest first, shrinking it as it goes.
  // At every step each conversation is in the old key, the new key or both, so a crash or a full
  // storage loses nothing and the next run carries on.
  function migrateLegacy() {
    try {
      const old = JSON.parse(localStorage.getItem(legacyKey) || "null");
      if (!old || !Array.isArray(old.threads)) return {threads: [], active: ""};
      const all = old.threads.filter(validThread);
      let remaining = all;
      for (const thread of [...all].sort((a, b) => JSON.stringify(a).length - JSON.stringify(b).length)) {
        if (!storedThread(thread.id) && !isGone(thread.id)) {
          localStorage.setItem(threadPrefix + thread.id, JSON.stringify({...thread, saved: thread.updated || 0}));
        }
        remaining = remaining.filter((item) => item !== thread);
        if (remaining.length) localStorage.setItem(legacyKey, JSON.stringify({...old, threads: remaining}));
        else localStorage.removeItem(legacyKey);
      }
      return {threads: all, active: typeof old.activeId === "string" ? old.activeId : ""};
    } catch {
      let all = [];
      try { all = JSON.parse(localStorage.getItem(legacyKey) || "{}").threads.filter(validThread); } catch { /* none */ }
      return {threads: all, active: ""};
    }
  }

  function loadThreads() {
    const {threads: legacy, active: legacyActive} = migrateLegacy();
    try {
      const limit = Date.now() - goneDays * 86400000;
      for (const key of Object.keys(localStorage)) {
        if (key.startsWith(gonePrefix) && Number(localStorage.getItem(key)) < limit) localStorage.removeItem(key);
      }
      for (const key of Object.keys(localStorage)) {
        if (!key.startsWith(threadPrefix)) continue;
        const id = key.slice(threadPrefix.length), thread = storedThread(id);
        if (thread && !isGone(id)) threads.set(id, thread);
      }
    } catch { /* A new conversation can be started if browser storage is unavailable. */ }
    for (const thread of legacy) {
      if (!threads.has(thread.id) && !isGone(thread.id)) {
        threads.set(thread.id, {...thread, messages: cleanMessages(thread.messages, thread.model)});
      }
    }
    let wanted = "";
    try { wanted = sessionStorage.getItem(activeKey) || localStorage.getItem(activeKey) || legacyActive; } catch { /* no storage */ }
    activeId = threads.has(wanted) ? wanted : "";
    selected = threads.get(activeId)?.model || "";
    if (!threads.size) {
      try {
        const old = JSON.parse(sessionStorage.getItem("sisyphos-chat-session") || "{}");
        for (const [model, messages] of old.threads || []) {
          if (typeof model !== "string" || !Array.isArray(messages) || !messages.length) continue;
          const thread = createThread(model, messages[0]?.content?.slice(0, 54) || model, cleanMessages(messages, model));
          if (old.model === model) { activeId = thread.id; selected = model; }
        }
        if ([...threads.values()].map(persistThread).every(Boolean) && threads.size) {
          sessionStorage.removeItem("sisyphos-chat-session");
        }
      } catch { /* Nothing to carry over. */ }
    }
  }
  loadThreads();

  function thread() { return threads.get(activeId); }
  function messages() { return thread()?.messages || []; }

  function isReady(model) {
    return routerOnline === true && loadedStates.has(stateOf(model));
  }

  function status(label, tone = "") {
    const state = $("chat-status");
    if (state.textContent !== label) state.textContent = label;
    state.className = "state" + (tone ? " " + tone : "");
  }

  function error(message) {
    notice.textContent = message;
    notice.hidden = !message;
  }

  function actions() {
    const ready = isReady(selected), busy = Boolean(request);
    $("chat-send").disabled = !ready || busy || !(input.value.trim() || attachments.length);
    $("chat-attach").disabled = !ready || busy;
    input.disabled = !ready && !busy;
    input.placeholder = ready || busy ? "Mesaj yaz…" : "Sohbet için yüklü bir model seç";
    selector.disabled = !selector.value || busy;
    ["chat-rename", "chat-clear", "chat-export"].forEach((id) => { $(id).disabled = !thread() || busy; });
    $("chat-new").disabled = $("chat-import").disabled = busy;
    $("chat-stop").hidden = !busy;
    $("chat-branch").hidden = !edit;
  }

  function availability() {
    if (request) return;
    if (routerOnline === false) status("Router erişilemiyor", "pending");
    else if (!config || routerOnline === undefined) status("Model durumu alınıyor", "pending");
    else if (isReady(selected)) status(stateOf(selected) === "sleeping" ? "Model uyuyor" : "Model hazır", "ready");
    else status(selected ? "Model yüklü değil" : "Yüklü sohbet modeli yok");
  }

  function renderSidebar() {
    const query = $("chat-search").value.toLocaleLowerCase("tr-TR").trim();
    const items = [...threads.values()].sort((a, b) => b.updated - a.updated)
      .filter((item) => [item.title, item.model, ...item.messages.map((entry) => entry.content)]
        .some((text) => text.toLocaleLowerCase("tr-TR").includes(query)));
    const buttons = items.map((item) => {
      const entry = button("", () => selectThread(item.id), {className: "chat-thread", disabled: !!request});
      entry.append(node("span", item.title), node("small", item.model));
      if (item.id === activeId) entry.setAttribute("aria-current", "true");
      return entry;
    });
    $("chat-threads").replaceChildren(...(buttons.length ? buttons : [empty(query ? "Sohbet bulunamadı." : "Kayıtlı sohbet yok.")]));
  }

  function renderAttachmentDraft() {
    const box = $("chat-files");
    box.hidden = !attachments.length;
    box.replaceChildren(...attachments.map((file, index) => button(file.name + " ×", () => {
      attachments.splice(index, 1);
      renderAttachmentDraft();
      actions();
    }, {disabled: !!request})));
  }

  function scrollToEnd() { transcript.scrollTop = transcript.scrollHeight; }

  function renderAnswer(content, target) {
    if (markdown) {
      target.innerHTML = markdown.render(content);
      for (const pre of target.querySelectorAll("pre")) {
        pre.classList.add("chat-code-rendered");
        const code = pre.querySelector("code");
        if (code) pre.before(button("Kodu kopyala", () => copyText(code.textContent, "Kod kopyalandı."), {className: "chat-code-copy"}));
      }
    } else {
      target.textContent = content;
    }
  }

  /** Goes down to the end with the words, unless the reader takes over. */
  let gliding = 0;
  function glideToEnd() {
    if (Motion.still.matches) return scrollToEnd();
    const down = () => {
      const left = transcript.scrollHeight - transcript.clientHeight - transcript.scrollTop;
      if (left < 1) { gliding = 0; return; }
      transcript.scrollTop += Math.max(1, left * 0.16);
      gliding = requestAnimationFrame(down);
    };
    gliding ||= requestAnimationFrame(down);
  }
  for (const sign of ["wheel", "touchstart", "pointerdown", "keydown"]) {
    transcript.addEventListener(sign, () => { cancelAnimationFrame(gliding); gliding = 0; }, {passive: true});
  }

  /** Shows an answer that is still being written: only the blocks that changed are rendered again. */
  function renderGrowing(target) {
    const blocks = [], paper = document.createElement("template");
    if (markdown) target.style.whiteSpace = "normal";
    return Motion.ink(target, (content) => {
      const follow = gliding || transcript.scrollHeight - transcript.scrollTop - transcript.clientHeight < 48;
      if (markdown) {
        paper.innerHTML = markdown.render(content);
        const next = [...paper.content.children], from = next.findIndex((block, i) => block.outerHTML !== blocks[i]);
        if (from >= 0) {
          blocks.splice(from, blocks.length, ...next.slice(from).map((block) => block.outerHTML));
          while (target.children.length > from) target.lastElementChild.remove();
          target.append(...next.slice(from));
        }
      } else target.textContent = content;
      if (follow) glideToEnd();
    });
  }

  function messageCard(entry, index, streaming = false) {
    const article = node("article", null, "chat-message " + entry.role + (streaming ? " streaming" : ""));
    article.append(node("h2", entry.role === "user" ? "Sen" : entry.model || selected));
    const details = node("details", null, "reasoning chat-reasoning");
    const notes = node("pre");
    details.append(node("summary", "Akıl yürütme"), notes);
    if (entry.role === "assistant") article.append(details);

    const content = node("div", null, "chat-message-content");
    article.append(content);
    if (entry.files?.length) {
      const files = node("div", null, "chat-message-files");
      files.append(...entry.files.map((file) => node("small", file.name)));
      article.append(files);
    }

    const grow = streaming && renderGrowing(content), stone = streaming && Hill.waiting("Yanıt bekleniyor");
    if (stone) article.append(stone);
    function update() {
      details.hidden = !entry.reasoning;
      notes.textContent = entry.reasoning || "";
      if (streaming) {
        stone.lastChild.textContent = entry.content ? "" : entry.reasoning ? "Düşünüyor" : "Yanıt bekleniyor";
        if (entry.content) grow(entry.content);
      } else if (entry.role === "user") content.textContent = entry.content || "";
      else renderAnswer(entry.content || "Model metin yanıtı döndürmedi.", content);
    }
    update();
    if (!streaming) {
      const meta = node("div", null, "chat-message-meta");
      const stats = [entry.stopped ? "Durduruldu" : null, entry.cutoff ? "Yanıt sınırı" : null,
        Number.isInteger(entry.tokens) ? format(entry.tokens) + " token" : null,
        entry.rate ? format(entry.rate, " tok/sn", 1) + " · " + entry.timingSource : null].filter(Boolean);
      const controls = node("div", null, "controls");
      if (entry.role === "user") controls.append(button("Düzenle", () => editMessage(index), {disabled: !!request}));
      else {
        controls.append(button("Yeniden üret", () => regenerate(index), {disabled: !isReady(selected) || !!request}));
        if (entry.content) controls.append(button("Kopyala", () => copyText(entry.content, "Yanıt kopyalandı.")));
      }
      meta.append(node("small", stats.join(" · ")), controls);
      article.append(meta);
    }
    return {article, update};
  }

  function renderMessages(entries = messages()) {
    transcript.replaceChildren(...(entries.length
      ? entries.map((entry, index) => messageCard(entry, index).article)
      : [empty(isReady(selected) ? "Sohbete bir mesajla başla." : "Model kitaplığından bir model yükle.")]));
    scrollToEnd();
  }

  function render() {
    $("chat-title").textContent = thread()?.title || "Yeni sohbet";
    renderSidebar();
    renderAttachmentDraft();
    if (!request) renderMessages();
    actions();
  }

  function refreshModels() {
    const ready = (config?.models || []).filter((model) => !model.embeddings && isReady(model.name));
    if (!request && !thread() && !ready.some((model) => model.name === selected)) selected = ready[0]?.name || "";
    const choices = ready.map((model) => new Option(model.name, model.name));
    if (selected && !choices.some((option) => option.value === selected)) {
      choices.unshift(new Option(selected + " · " + (request ? "yanıt üretiyor" : "kapalı"), selected));
    }
    if (!choices.length) choices.push(new Option("Yüklü model yok", ""));
    selector.replaceChildren(...choices);
    selector.value = selected;
    availability();
    render();
  }

  function selectThread(id, model) {
    if (request) return;
    activeId = threads.has(id) ? id : "";
    selected = thread()?.model || model || selected;
    edit = undefined;
    attachments = [];
    input.value = "";
    error("");
    rememberActive();
    refreshModels();
  }

  function editMessage(index) {
    const previous = messages()[index];
    if (request || !previous || previous.role !== "user") return;
    edit = index;
    input.value = previous.content;
    attachments = [...(previous.files || [])];
    renderAttachmentDraft();
    actions();
    if (!input.disabled) input.focus({preventScroll: true});
  }

  function regenerate(index) {
    if (request || !isReady(selected)) return;
    const prior = messages().slice(0, index);
    const userIndex = prior.findLastIndex((entry) => entry.role === "user");
    if (userIndex >= 0) runTurn(prior[userIndex], userIndex);
  }

  function payload(entry) {
    const parts = [entry.content, ...(entry.files || []).map((file) => "Ek dosya: " + file.name + "\n" + file.content)];
    return {role: entry.role, content: parts.filter(Boolean).join("\n\n")};
  }

  async function runTurn(user, branchAt) {
    if (request || !isReady(selected)) return;
    const priorId = activeId, prior = thread(), oldEdit = edit;
    const branching = branchAt !== undefined;
    const base = branching ? messages().slice(0, branchAt) : messages();
    const target = !prior || branching
      ? createThread(selected, branching ? branchTitle(prior.title)
        : (user.content || user.files[0].name).replace(/\s+/g, " ").slice(0, 56), base)
      : prior;
    activeId = target.id;
    // Keep the question even if the tab closes before the answer is done.
    target.messages = [...base, user];
    target.updated = Date.now();
    target.model = selected;
    persistThread(target);
    rememberActive();
    const answer = {role: "assistant", model: selected, content: "", reasoning: ""};
    const controller = new AbortController();
    request = controller;
    edit = undefined;
    attachments = [];
    input.value = "";
    error("");
    status("Yanıt bekleniyor", "pending");
    renderMessages(base);
    const card = messageCard(answer, base.length + 1, true);
    if (!base.length) transcript.replaceChildren();
    const sent = messageCard(user, base.length).article;
    sent.classList.add("sent");
    transcript.append(sent, card.article);
    render();
    scrollToEnd();

    let done = false;
    function append() {
      target.messages = [...base, user, answer];
      target.updated = Date.now();
      target.model = selected;
    }
    try {
      const messages = [...base, user].map(payload).filter((entry) => entry.content);
      const response = await fetch("/v1/chat/completions", {
        method: "POST", headers: {"Content-Type": "application/json"}, signal: controller.signal,
        body: JSON.stringify({model: selected, messages, stream: true, stream_options: {include_usage: true}}),
      });
      await readServerEvents(response, (data) => {
        if (!data) { done = true; return; }
        if (data.error) throw new Error(data.error.message || "Model isteği reddetti.");
        const choice = data.choices?.[0], delta = choice?.delta || choice?.message;
        const text = typeof delta?.content === "string" ? delta.content : "";
        const raw = delta?.reasoning_content || delta?.reasoning;
        const reasoning = typeof raw === "string" ? raw : "";
        if (text || reasoning) {
          answer.content += text;
          answer.reasoning += reasoning;
          card.update();
          status("Yanıt üretiliyor", "ready");
        }
        if (Number.isInteger(data.usage?.completion_tokens)) answer.tokens = data.usage.completion_tokens;
        const measured = engineRate(data);
        if (measured) { answer.rate = measured.value; answer.timingSource = measured.source; }
        if (choice?.finish_reason) {
          done = true;
          answer.cutoff = choice.finish_reason === "length";
        }
      });
      if (!done) throw new Error("Yanıt akışı tamamlanmadan bağlantı kesildi.");
      append();
    } catch (failure) {
      if (answer.content || answer.reasoning) {
        answer.stopped = true;
        append();
      } else {
        if (target.id !== priorId) {
          deleteThread(target.id);
          activeId = priorId;
        } else {
          target.messages = base;
          persistThread(target);
        }
        edit = oldEdit;
        if (!input.value) input.value = user.content;
        attachments = user.files || [];
      }
      if (!controller.signal.aborted) error(failure.message);
    } finally {
      request = undefined;
      if (threads.has(target.id)) persistThread(target);
      rememberActive();
      refreshModels();
      if (controller.signal.aborted) status("Yanıt durduruldu");
      if (!input.disabled && !$("page-chat").hidden) input.focus({preventScroll: true});
    }
  }

  async function addFiles(files) {
    if (request || !isReady(selected)) return;
    error("");
    const staged = [...attachments];
    const conversation = activeId, model = selected;
    try {
      for (const file of files) {
        if (!textExtensions.test(file.name) && !file.type.startsWith("text/")) {
          throw new Error("Bu seçim metin ve kaynak kodu dosyalarını kabul ediyor.");
        }
        if (file.size > fileLimit || staged.length >= 3) {
          throw new Error("Her mesajda en fazla üç metin dosyası ve dosya başına 128 KiB ekleyebilirsin.");
        }
        const content = new TextDecoder("utf-8", {fatal: true}).decode(await file.arrayBuffer());
        if (content.includes("\u0000")) throw new Error("UTF-8 bir metin dosyası seç.");
        staged.push({name: file.name, content});
      }
      if (request || activeId !== conversation || selected !== model) return;
      attachments = staged;
      renderAttachmentDraft();
      actions();
    } catch (failure) { error(failure.message); }
  }

  selector.onchange = () => {
    selected = selector.value;
    if (thread()) { thread().model = selected; persistThread(thread()); }
    refreshModels();
  };
  input.oninput = actions;
  input.onkeydown = (event) => {
    if (event.key === "Enter" && !event.shiftKey && !event.isComposing) {
      event.preventDefault();
      if (!$("chat-send").disabled) form.requestSubmit();
    }
  };
  form.onsubmit = (event) => {
    event.preventDefault();
    const prompt = input.value.trim();
    if (prompt || attachments.length) runTurn({role: "user", content: prompt, files: attachments}, edit);
  };
  $("chat-stop").onclick = () => { request?.abort(); status("Durduruluyor", "pending"); };
  $("chat-new").onclick = () => { selectThread(""); if (!input.disabled) input.focus(); };
  $("chat-search").oninput = renderSidebar;
  $("chat-rename").onclick = () => {
    if (request || !thread()) return;
    const value = prompt("Sohbet adı", thread().title)?.trim();
    if (value) { thread().title = value.slice(0, 96); persistThread(thread()); render(); }
  };
  $("chat-clear").onclick = () => {
    if (!request && thread() && confirm(thread().title + " sohbeti silinsin mi?")) {
      deleteThread(activeId);
      selectThread("");
    }
  };
  $("chat-edit-cancel").onclick = () => {
    edit = undefined; input.value = ""; attachments = []; renderAttachmentDraft(); actions();
  };
  $("chat-attach").onclick = () => $("chat-file-input").click();
  $("chat-file-input").onchange = (event) => {
    addFiles([...event.target.files]); event.target.value = "";
  };
  form.addEventListener("dragover", (event) => {
    if (event.dataTransfer.types.includes("Files")) event.preventDefault();
  });
  form.addEventListener("drop", (event) => {
    if (event.dataTransfer.files.length) { event.preventDefault(); addFiles([...event.dataTransfer.files]); }
  });
  $("chat-import").onclick = () => $("chat-import-file").click();
  $("chat-import-file").onchange = async (event) => {
    const [file] = event.target.files;
    event.target.value = "";
    if (!file || request) return;
    try {
      if (file.size > 4 * 1024 ** 2) throw new Error("En fazla 4 MiB boyutunda sohbet dosyası açılabilir.");
      const entry = JSON.parse(await file.text());
      if (!entry || entry.version !== 1 || typeof entry.title !== "string" || typeof entry.model !== "string"
          || !Array.isArray(entry.messages)) throw new Error("Geçerli bir Sisyphos sohbet JSON’u seç.");
      const imported = createThread(entry.model, entry.title.slice(0, 96), cleanMessages(entry.messages, entry.model));
      persistThread(imported);
      selectThread(imported.id);
      tell("Sohbet içe aktarıldı.");
    } catch (failure) { error(failure.message); }
  };
  $("chat-export").onclick = () => {
    if (!thread()) return;
    const {title, model, messages} = thread();
    const link = node("a");
    const url = URL.createObjectURL(new Blob([JSON.stringify({version: 1, title, model, messages}, null, 2)], {type: "application/json"}));
    link.href = url;
    link.download = "sisyphos-sohbet.json";
    link.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  };
  if (matchMedia("(max-width: 690px)").matches) sidebar.open = false;
  // Follow what another tab saves or deletes.
  window.addEventListener("storage", (event) => {
    const key = event.key || "";
    if (key.startsWith(gonePrefix) && event.newValue !== null) {
      const id = key.slice(gonePrefix.length);
      if (!request || id !== activeId) forget(id);
    } else if (key.startsWith(threadPrefix) && event.newValue !== null) {
      const stored = storedThread(key.slice(threadPrefix.length)), current = stored && threads.get(stored.id);
      if (!stored || isGone(stored.id) || (current && (stamp(current) >= stamp(stored) || (request && stored.id === activeId)))) return;
      threads.set(stored.id, stored);
    } else return;
    if (request) renderSidebar(); else render();
  });
  window.addEventListener("models-changed", refreshModels);
  window.addEventListener("model-status-changed", refreshModels);
  window.addEventListener("chat-model", (event) => {
    if (!request && event.detail !== selected) {
      const last = [...threads.values()].reverse().find((item) => item.model === event.detail);
      selectThread(last?.id, event.detail);
    }
  });
  window.addEventListener("panel-page", (event) => { if (event.detail === "chat") refreshModels(); });
  refreshModels();
})();
