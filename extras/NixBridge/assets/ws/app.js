// Workstation page: renders what ws-agent sends (through WorkstationActivity's message
// port) and sends the user's decisions back. Everything from the agent is text: it is
// escaped before it reaches the DOM; the small markdown renderer only builds tags from
// already-escaped text.
"use strict";
let port = null;
const $ = (id) => document.getElementById(id);
const chat = $("chat");
const S = { busy: false, project: "", root: "", host: "phone", streaming: null, replaying: false,
            tools: new Map(), asks: new Map(), sidePath: ".",
            ed: null, edPath: null, edHash: null, dirty: false, attach: [] };

const send = (o) => port && port.postMessage(JSON.stringify(o));
const esc = (t) => String(t ?? "").replace(/[&<>"']/g,
  (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
const shortPath = (p) => (S.root && p.startsWith(S.root) ? "~" + p.slice(S.root.length) : p) || "~";

// ---- markdown (enough for Claude's replies) ---------------------------------------------
function inline(t) {
  return esc(t)
    .replace(/`([^`]+)`/g, "<code>$1</code>")
    .replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>")
    .replace(/(^|[\s(])\*([^*\s][^*]*)\*/g, "$1<em>$2</em>")
    .replace(/\[([^\]]+)\]\((https?:\/\/[^\s)]+)\)/g,
      (m, txt, url) => `<a href="#" data-url="${url}">${txt}</a>`);
}
function md(text) {
  const out = [];
  // split keeps each fence's capture (the closing fence's too): text, lang, code, close, …
  const parts = String(text).split(/^```([^\n]*)\n?/m);
  parts.forEach((part, i) => {
    if (i % 4 === 1 || i % 4 === 3) return;   // fence captures (language / closing fence)
    if (i % 4 === 2) {         // inside a fence; shell blocks also get "Run" (typed into the
      // terminal without Enter; the native side confirms several lines)
      const lang = (parts[i - 1] || "").trim().toLowerCase();
      const run = ["", "sh", "bash", "shell", "console", "zsh", "fish"].includes(lang)
        ? `<button class="chip small run" title="Type into the terminal (not run until you press Enter)">Run</button>` : "";
      out.push(`<pre class="code"><span class="code-actions">${run}<button class="chip small copy">Copy</button></span><code>${esc(part.replace(/\n$/, ""))}</code></pre>`);
      return;
    }
    let list = null, para = [];
    const flush = () => { if (para.length) { out.push(`<p>${inline(para.join("\n")).replace(/\n/g, "<br>")}</p>`); para = []; } };
    const endList = () => { if (list) { out.push(`</${list}>`); list = null; } };
    for (const line of part.split("\n")) {
      let m;
      if (!line.trim()) { flush(); endList(); continue; }
      if ((m = line.match(/^(#{1,3})\s+(.*)/))) { flush(); endList(); out.push(`<h${m[1].length}>${inline(m[2])}</h${m[1].length}>`); continue; }
      if ((m = line.match(/^\s*([-*]|\d+\.)\s+(.*)/))) {
        flush();
        const kind = /\d/.test(m[1]) ? "ol" : "ul";
        if (list !== kind) { endList(); out.push(`<${kind}>`); list = kind; }
        out.push(`<li>${inline(m[2])}</li>`);
        continue;
      }
      endList();
      para.push(line);
    }
    flush(); endList();
  });
  return out.join("");
}
function diffHtml(unified) {
  return String(unified).split("\n").map((l) => {
    const cls = l.startsWith("@@") ? "hunk" : l.startsWith("+") && !l.startsWith("+++") ? "add"
      : l.startsWith("-") && !l.startsWith("---") ? "del" : "";
    return cls ? `<span class="${cls}">${esc(l)}</span>` : esc(l) + "\n";
  }).join("");
}

// ---- chat -------------------------------------------------------------------------------
const nearBottom = () => chat.scrollHeight - chat.scrollTop - chat.clientHeight < 120;
function add(el) {
  const stick = nearBottom() || S.replaying;
  chat.appendChild(el);
  if (stick) chat.scrollTop = chat.scrollHeight;
  return el;
}
function div(cls, html) { const d = document.createElement("div"); d.className = cls; d.innerHTML = html; return d; }
function note(text, cls = "note") { add(div(cls, esc(text))); }

function endStream() { if (S.streaming) { S.streaming.remove(); S.streaming = null; } }

function toolCard(ev) {
  const c = div("card tool", `<div class="head"><span class="name">${esc(ev.name)}</span><span class="sum">${esc(ev.summary)}</span></div><pre class="result"></pre>`);
  c.addEventListener("click", () => c.classList.toggle("open"));
  S.tools.set(ev.id, c);
  return add(c);
}

function askCard(ev) {
  const edit = ev.diff && ["Edit", "MultiEdit", "Write"].includes(ev.tool);
  let detail;
  if (edit) detail = `<pre class="detail diff">${diffHtml(ev.diff.unified || "(no change)")}</pre>`;
  else if (ev.tool === "Bash") detail = `<pre class="detail">${esc(ev.input?.command || "")}${ev.input?.description ? "\n\n# " + esc(ev.input.description) : ""}</pre>`;
  else detail = `<pre class="detail">${esc(JSON.stringify(ev.input, null, 2))}</pre>`;
  const q = edit ? `Claude wants to ${ev.diff.new_file ? "create" : "change"} <code>${esc(ev.diff.path)}</code>`
    : `Claude wants to use <strong>${esc(ev.tool)}</strong>`;
  const yes = edit ? "Keep" : "Allow", no = edit ? "Drop" : "Deny";
  const c = div("card ask", `<div class="head"><span class="name">${esc(ev.tool)}</span><span class="sum">${esc(ev.summary)}</span></div>
    <div class="q">${q}</div>${detail}
    <div class="actions"><button class="yes">${yes}</button>${ev.can_always ? `<button class="yes always">Always</button>` : ""}<button class="no">${no}</button></div>`);
  const decide = (allow, always) => {
    send({ op: "decision", id: ev.id, allow, always: !!always });
    settle(c, allow, edit);
  };
  c.querySelector(".actions .yes:not(.always)").onclick = () => decide(true, false);
  if (ev.can_always) c.querySelector(".always").onclick = () => decide(true, true);
  c.querySelector(".no").onclick = () => decide(false, false);
  S.asks.set(ev.id, { card: c, edit });
  add(c);
  // a real diff view (side by side when there's room) instead of the text diff
  if (edit && ev.diff.before != null && ev.diff.after != null && window.WSCM) {
    const box = div("cmdiff", "");
    c.querySelector(".detail").replaceWith(box);
    WSCM.diff(box, { before: ev.diff.before, after: ev.diff.after, path: ev.diff.path,
                     sideBySide: chat.clientWidth > 700 });
  }
}
function settle(card, allow, edit) {
  const a = card.querySelector(".actions");
  if (!a) return;
  a.replaceWith(div("verdict", allow ? (edit ? "✓ kept" : "✓ allowed") : (edit ? "✗ dropped" : "✗ denied")));
}

function setBusy(b) {
  S.busy = b;
  const st = $("state");
  st.textContent = b ? "working…" : "";
  st.classList.toggle("busy", b);
}

// ---- events from the agent --------------------------------------------------------------
function onEvent(ev) {
  switch (ev.ev) {
    case "starting": note("Starting Claude in the Nix environment…"); break;
    case "link":
      if (ev.up) { $("banner").hidden = true; }
      else {
        const b = $("banner");
        b.hidden = false;
        b.innerHTML = ev.gone ? `Claude isn't running any more. <button class="chip small" id="restart">Start again</button>`
                              : "Connection lost, reconnecting…";
        if (ev.gone) $("restart").onclick = () => { b.hidden = true; send({ ui: "restart" }); };
      }
      break;
    case "replay": chat.innerHTML = ""; S.tools.clear(); S.asks.clear(); S.streaming = null; S.replaying = true; break;
    case "replay_done":
      S.replaying = false; S.root = ev.root; setProject(ev.project, ev.host); setBusy(ev.busy);
      if (Array.isArray(ev.hosts)) HOSTS = [["phone", "📱 Phone"], ...ev.hosts.map((h) => [String(h), "🖥 " + String(h)])];
      if (!chat.children.length) hint();
      chat.scrollTop = chat.scrollHeight;
      if (S.sidePath === ".") send({ op: "ls", path: "." });
      if (ev.stale) {   // phone-update installed a newer ws-agent than the running one
        const b = $("banner");
        b.hidden = false;
        b.innerHTML = `Workstation was updated. <button class="chip small" id="restart">Restart</button>
          <span class="note">Shells in tmux reconnect; others end.</span>`;
        $("restart").onclick = () => { b.hidden = true; send({ ui: "restart" }); };
      }
      break;
    case "ready":
      setProject(ev.project, ev.host || "phone");
      if (!S.replaying) { chat.innerHTML = ""; hint(); send({ op: "ls", path: "." }); S.sidePath = "."; }
      break;
    case "you": {
      chat.querySelector(".hint")?.remove();
      add(div("msg you", esc(ev.text)));
      break;
    }
    case "delta":
      if (!S.streaming) S.streaming = add(div("msg claude streaming", ""));
      S.streaming.textContent += ev.text;
      if (nearBottom()) chat.scrollTop = chat.scrollHeight;
      break;
    case "message": endStream(); add(div("msg claude", md(ev.text))); break;
    case "thinking": $("state").textContent = "thinking…"; break;
    case "tool": endStream(); toolCard(ev); break;
    case "tool_result": {
      const c = S.tools.get(ev.id);
      if (c) { c.querySelector(".result").textContent = ev.text || "(no output)"; c.classList.toggle("err", !!ev.error); }
      break;
    }
    case "ask": {
      endStream();
      const plain = ev.tool_use_id && S.tools.get(ev.tool_use_id);   // same call: one card is enough
      if (plain) plain.hidden = true;
      askCard(ev);
      break;
    }
    case "answered": { const a = S.asks.get(ev.id); if (a) settle(a.card, ev.allow, a.edit); break; }
    case "status":
      setBusy(ev.busy);
      // Claude may have changed the open file: reload it unless it has unsaved edits
      if (ev.busy === false && !S.replaying && S.edPath && !S.dirty) send({ op: "read", path: S.edPath });
      if (ev.busy === false && ev.result && !S.replaying) {
        endStream();
        if (ev.result !== "success") note(ev.result === "error_during_execution" ? "Stopped." : `Ended: ${ev.result}`);
      }
      break;
    case "error":
      if (ev.op === "folders" || ev.op === "project" || ev.op === "remote") closeSheet();
      note(`${ev.op ? ev.op + ": " : ""}${ev.message}`, "note err");
      break;
    case "listing": showListing(ev); break;
    case "file": showFile(ev); break;
    case "saved": S.edHash = ev.hash; setDirty(false); viewerNote(""); break;
    case "conflict": conflict(ev); break;
    case "_compose": compose(ev.text); break;
    case "_attach_text": {   // selected terminal text (long press → Attach to chat)
      const n = ev.text.split("\n").length;
      const label = `${ev.label}: ${n} line${n === 1 ? "" : "s"}`;
      S.attach.push({ terminal: ev.label, text: ev.text, label: S.attach.some((x) => x.label === label) ? label + " (" + (S.attach.length + 1) + ")" : label });
      renderTray();
      break;
    }
    case "_posture": document.body.dataset.posture = ev.value; break;
    case "folders": showFolders(ev); break;
    case "sessions": showSessions(ev); break;
  }
}

function hint() {
  add(div("hint", `Ask Claude about <strong>${esc(shortPath(S.project))}</strong>.<br>Tap the project name to switch folders.`));
}
function setProject(p, host) {
  S.project = p;
  if (host) S.host = host;
  const name = (S.host === "phone" ? shortPath(p) : p).split("/").pop() || "~";
  $("project").textContent = S.host === "phone" ? name : `${S.host} · ${name}`;
}

// ---- files (left pane when unfolded, overlay when folded) -------------------------------
function showListing(ev) {
  S.sidePath = ev.path;
  $("side-path").textContent = ev.path === "." ? shortPath(S.project) : ev.path;
  const t = $("tree");
  t.innerHTML = "";
  for (const e of ev.entries) {
    const li = document.createElement("li");
    li.textContent = e.name;
    if (e.dir) li.className = "dir";
    const rel = ev.path === "." ? e.name : ev.path + "/" + e.name;
    li.onclick = () => {
      if (!e.dir && S.dirty && !confirm(`Open ${rel}? Unsaved changes in ${S.edPath} are lost.`)) return;
      if (!e.dir) S.dirty = false;
      send(e.dir ? { op: "ls", path: rel } : { op: "read", path: rel });
    };
    t.appendChild(li);
  }
  if (!S.ed) { $("viewer").hidden = true; $("browser").hidden = false; }   // an open editor stays
}
function showFile(ev) {
  if (S.ed && ev.path === S.edPath) {          // same file: refresh in place, keep the view
    if (S.dirty) return;
    if (S.ed.getText() !== ev.text) { S.ed.setText(ev.text); }
    S.edHash = ev.hash; setDirty(false);
    return;
  }
  if (S.ed) S.ed.destroy();
  $("editor").innerHTML = "";
  S.edPath = ev.path; S.edHash = ev.hash;
  $("viewer-name").textContent = ev.path;
  viewerNote("");
  S.ed = window.WSCM ? WSCM.editor($("editor"), { text: ev.text, path: ev.path, onChange: () => setDirty(true) })
                     : null;
  if (!S.ed) $("editor").textContent = ev.text;
  setDirty(false);
  $("browser").hidden = true; $("viewer").hidden = false;
}
function setDirty(d) {
  S.dirty = d;
  $("viewer-save").hidden = !d;
  $("viewer-name").textContent = (d ? "● " : "") + (S.edPath || "");
}
function viewerNote(html) { const n = $("viewer-note"); n.hidden = !html; n.innerHTML = html; }
function conflict(ev) {
  viewerNote(`${esc(ev.path)} changed since you opened it (Claude?). <br>
    <button class="chip small" id="cf-reload">Load the new version</button>
    <button class="chip small" id="cf-mine">Keep mine (save over it)</button>`);
  $("cf-reload").onclick = () => { setDirty(false); S.ed.setText(ev.text); S.edHash = ev.hash; viewerNote(""); };
  $("cf-mine").onclick = () => { S.edHash = ev.hash; viewerNote(""); save(); };
}
function save() { if (S.ed && S.edPath) send({ op: "write", path: S.edPath, text: S.ed.getText(), base_hash: S.edHash }); }
$("viewer-save").onclick = save;
$("side-up").onclick = () => {
  if (S.sidePath === ".") return;
  const up = S.sidePath.includes("/") ? S.sidePath.replace(/\/[^/]*$/, "") : ".";
  send({ op: "ls", path: up });
};
$("viewer-close").onclick = () => {
  if (S.dirty && !confirm("Close without saving?")) return;
  if (S.ed) S.ed.destroy();
  S.ed = null; S.edPath = null; S.dirty = false;
  $("viewer").hidden = true; $("browser").hidden = false;
};

// ---- attachments: the open file or its selected lines go with the next message ----------
$("viewer-attach").onclick = () => {
  if (!S.edPath) return;
  const sel = S.ed ? S.ed.selection() : { text: "" };
  const item = sel.text ? { path: S.edPath, selection: sel.text, label: `${S.edPath}:${sel.from_line}-${sel.to_line}` }
                        : { path: S.edPath, label: S.edPath };
  if (!S.attach.some((x) => x.label === item.label)) S.attach.push(item);
  renderTray();
  document.body.classList.remove("files-open");
};
// the file open in the editor goes with every message (like an IDE integration: Claude
// knows what you're looking at), with the selected lines if any; ✕ leaves it out once
S.skipOpen = null;
function openContext() {
  if (!S.edPath || S.skipOpen === S.edPath) return null;
  if (S.attach.some((x) => x.path === S.edPath)) return null;
  const sel = S.ed ? S.ed.selection() : { text: "" };
  return sel.text ? { path: S.edPath, selection: sel.text, open: true, label: `${S.edPath}:${sel.from_line}-${sel.to_line}` }
                  : { path: S.edPath, open: true, label: S.edPath };
}
function renderTray() {
  const t = $("tray");
  t.innerHTML = "";
  const oc = openContext();
  if (oc) {
    const chip = div("att open", `📄 ${esc(oc.label)}<button aria-label="leave out">✕</button>`);
    chip.querySelector("button").onclick = () => { S.skipOpen = S.edPath; renderTray(); };
    t.appendChild(chip);
  }
  S.attach.forEach((a, i) => {
    const chip = div("att", `📎 ${esc(a.label)}<button aria-label="remove">✕</button>`);
    chip.querySelector("button").onclick = () => { S.attach.splice(i, 1); renderTray(); };
    t.appendChild(chip);
  });
  t.hidden = !t.children.length;
}
function compose(text) {
  const items = [...S.attach];
  const oc = openContext();
  if (oc) items.unshift(oc);
  send({ op: "prompt", text, attachments: items.map(({ path, selection, open, terminal, text: t }) =>
    terminal !== undefined ? { terminal, text: t }
      : ({ path, ...(selection ? { selection } : {}), ...(open ? { open: true } : {}) })) });
  S.attach = []; S.skipOpen = null; renderTray();
}
// keep the 📄 chip current: file opened/closed, selection changed
setInterval(() => { if (S.ed || !$("tray").hidden) renderTray(); }, 1500);
$("btn-files").onclick = () => document.body.classList.toggle("files-open");
$("btn-term").onclick = () => send({ ui: "terminal" });

// ---- sheets: project picker, history ----------------------------------------------------
function sheet(title, rows) {
  $("sheet-title").textContent = title;
  const body = $("sheet-body");
  body.innerHTML = "";
  for (const r of rows) {
    if (r.tabs) {
      const bar = div("tabs", "");
      for (const t of r.tabs) {
        const b = document.createElement("button");
        b.className = "chip" + (t.active ? " active" : "");
        b.textContent = t.label;
        b.onclick = t.onclick;
        bar.appendChild(b);
      }
      body.appendChild(bar);
      continue;
    }
    const d = div("row" + (r.action ? " action" : ""), esc(r.text) + (r.sub ? `<div class="sub">${esc(r.sub)}</div>` : ""));
    d.onclick = r.onclick;
    body.appendChild(d);
  }
  $("overlay").hidden = false;
}
const closeSheet = () => { $("overlay").hidden = true; };
$("sheet-close").onclick = closeSheet;
$("overlay").onclick = (e) => { if (e.target.id === "overlay") closeSheet(); };

// project picker: the phone's home or another machine's (ws-agent relays over SSH; the agent
// names the machines in replay_done "hosts" — this page names none)
let HOSTS = [["phone", "📱 Phone"]];
$("project").onclick = () => {
  const local = S.host === "phone" && S.project && S.root && S.project.startsWith(S.root);
  send({ op: "folders", host: S.host, path: local ? (S.project.slice(S.root.length + 1) || ".") : "." });
  if (S.host !== "phone") sheet("Choose a project folder", [{ text: `Connecting to ${S.host}…` }]);
};
function showFolders(ev) {
  const host = ev.host || "phone";
  const parent = ev.path.includes("/") ? ev.path.replace(/\/[^/]*$/, "") : ".";
  const rows = [{ tabs: HOSTS.map(([h, label]) => ({ label, active: h === host,
      onclick: () => { if (h !== host) { send({ op: "folders", host: h, path: "." });
                                          if (h !== "phone") sheet("Choose a project folder", [{ text: `Connecting to ${h}…` }]); } } })) }];
  rows.push({ text: `Open ${ev.path === "." ? "~" : "~/" + ev.path}${host === "phone" ? "" : " on " + host} as the project`, action: true,
    onclick: () => { closeSheet(); send({ op: "project", host, path: ev.path }); } });
  if (ev.path !== ".") rows.push({ text: "↑ up", onclick: () => send({ op: "folders", host, path: parent }) });
  for (const n of ev.entries) rows.push({ text: "▸ " + n, onclick: () => send({ op: "folders", host, path: ev.path === "." ? n : ev.path + "/" + n }) });
  sheet("Choose a project folder", rows);
}
$("btn-history").onclick = () => send({ op: "sessions" });
function showSessions(ev) {
  const rows = ev.sessions.map((s) => ({
    text: s.title || "(untitled)", sub: new Date(s.modified_ms).toLocaleString(),
    onclick: () => { closeSheet(); send({ op: "resume", id: s.id }); } }));
  if (!rows.length) rows.push({ text: "No earlier conversations in this project." });
  sheet("Earlier conversations", rows);
}

// ---- links + copy in replies ------------------------------------------------------------
chat.addEventListener("click", (e) => {
  const a = e.target.closest("a[data-url]");
  if (a) { e.preventDefault(); send({ ui: "open", url: a.dataset.url }); return; }
  const c = e.target.closest(".copy");
  if (c) { send({ ui: "copy", text: c.closest("pre").querySelector("code").textContent }); c.textContent = "Copied"; }
  const r = e.target.closest(".run");
  if (r) send({ ui: "run", text: r.closest("pre").querySelector("code").textContent });
});

// ---- the port from WorkstationActivity --------------------------------------------------
window.addEventListener("message", (e) => {
  if (port || !e.ports || !e.ports.length) return;
  port = e.ports[0];
  port.onmessage = (m) => { try { onEvent(JSON.parse(m.data)); } catch (err) { note("page: " + err, "note err"); } };
  send({ ui: "ready" });
});
