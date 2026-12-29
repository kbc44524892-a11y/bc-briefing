/* 폰용 연결 코드. PC 화면(src/briefing_ui.html)보다 먼저 실행되어 /api/... 요청을 폰 앱이 대신 처리하게 한다.
   구글 로그인 정보는 이 페이지로 넘어오지 않는다. 앱이 구글 일정·할 일 주소로만 대신 요청한다. */
(function(){
"use strict";
const QUICK = location.hash === "#quick";
const root = document.documentElement;
root.classList.add("phone");
if(QUICK) root.classList.add("quick");

/* ---------- 앱과 주고받기 ---------- */
const host = window.BCNative || null;
const waiting = new Map();
let seq = 0;
if(host) host.onmessage = (ev) => {
  let m; try{ m = JSON.parse(ev.data); }catch(_){ return; }
  const w = waiting.get(m.id);
  if(!w) return;
  waiting.delete(m.id);
  clearTimeout(w.timer);
  w.done(m);
};
function native(op, args, ms){
  if(!host) return Promise.resolve({ ok:false, code:"error", error:"BC 브리핑 앱에서 열어 주세요." });
  return new Promise(done => {
    const id = ++seq;
    const timer = ms === 0 ? 0 : setTimeout(() => {
      waiting.delete(id);
      done({ ok:false, code:"network", error:"응답이 너무 늦습니다. 인터넷 연결을 확인해 주세요." });
    }, ms || 60000);
    waiting.set(id, { done, timer });
    host.postMessage(JSON.stringify(Object.assign({ id, op }, args || {})));
  });
}
class ApiError extends Error{
  constructor(msg, code, retryable){ super(msg); this.code = code || "error"; this.retryable = Boolean(retryable); }
}

/* ---------- 구글 (PC의 integrations.py와 같은 형식) ---------- */
async function google(method, url, body){
  const r = await native("http", { method, url, body: body === undefined ? null : JSON.stringify(body) });
  if(!r.ok) throw new ApiError(r.error, r.code, r.code === "network");
  if(r.status === 401) throw new ApiError("구글 로그인이 만료되었습니다. ⚙ 설정에서 [구글 계정 연결]을 눌러 주세요.", "auth");
  if(method === "DELETE" && (r.status === 404 || r.status === 410)) return {};
  let data = {};
  if(r.body){ try{ data = JSON.parse(r.body); }catch(_){ throw new ApiError("구글 응답을 읽지 못했습니다.", "network", true); } }
  if(r.status >= 400){
    const detail = data.error && data.error.message ? " · " + data.error.message : "";
    const head = r.status === 403 ? "구글이 요청을 거절했습니다(권한 또는 사용량 제한)."
      : r.status === 404 ? "항목을 찾을 수 없습니다. 다른 기기에서 삭제되었을 수 있습니다."
      : "구글 서버 오류(HTTP " + r.status + ")입니다.";
    throw new ApiError(head + detail, "error", r.status === 429 || r.status >= 500);
  }
  return data;
}
const kst = v => { const s = String(v || ""); return s && !/(?:Z|[+\-]\d{2}:?\d{2})$/.test(s) ? s + "+09:00" : s; };
const seg = encodeURIComponent;
const pageLoop = async (url, params, onPage) => {
  for(let i = 0; i < 20; i++){
    const r = await google("GET", url + "?" + new URLSearchParams(params));
    onPage(r);
    if(!r.nextPageToken) return;
    params.pageToken = r.nextPageToken;
  }
};
function timeBody(inp, clear){
  const one = (v) => inp.allDay
    ? Object.assign({ date: String(v || "").slice(0,10) }, clear ? { dateTime: null } : {})
    : Object.assign({ dateTime: kst(v), timeZone: "Asia/Seoul" }, clear ? { date: null } : {});
  return { start: one(inp.startTime), end: one(inp.endTime) };
}
const calUrl = (inp, id) => "https://www.googleapis.com/calendar/v3/calendars/" + seg(inp.calendarId || settings().calendar_id) +
  "/events" + (id === undefined ? "" : "/" + seg(id));
const taskUrl = id => "https://tasks.googleapis.com/tasks/v1/lists/" + seg(settings().tasklist_id) +
  "/tasks" + (id === undefined ? "" : "/" + seg(id));
const nl = s => String(s == null ? "" : s).replace(/\r\n?/g, "\n");

const TOOLS = {
  async list_events(inp){
    if(QUICK) return { events: [] };
    const p = { singleEvents: "true", orderBy: inp.orderBy || "startTime", maxResults: String(inp.pageSize || 250) };
    if(inp.startTime) p.timeMin = inp.startTime;
    if(inp.endTime) p.timeMax = inp.endTime;
    const events = [];
    await pageLoop(calUrl(inp), p, r => events.push(...(r.items || [])));
    return { events };
  },
  create_event(inp){
    const body = Object.assign({ summary: inp.summary || "", description: inp.description || "" }, timeBody(inp, false));
    const rec = (inp.recurrence || []).filter(r => String(r).trim());
    if(rec.length) body.recurrence = rec;
    if((inp.overrideReminders || []).length) body.reminders = { useDefault: false, overrides: inp.overrideReminders };
    return google("POST", calUrl(inp), body);
  },
  update_event(inp){
    const body = {};
    for(const k of ["summary", "description"]) if(k in inp) body[k] = inp[k];
    if("startTime" in inp && "endTime" in inp) Object.assign(body, timeBody(inp, true));
    return google("PATCH", calUrl(inp, inp.eventId), body);
  },
  async delete_event(inp){
    await google("DELETE", calUrl(inp, inp.eventId));
    return { ok: true, eventId: inp.eventId };
  },
  async "find-tasks"(){
    if(QUICK) return { tasks: [] };
    const tasks = [];
    await pageLoop(taskUrl(), { showCompleted: "false", showHidden: "false", maxResults: "100" }, r => {
      for(const t of r.items || []){
        if(t.status === "completed") continue;
        tasks.push({ id: String(t.id || ""), content: t.title || "", description: nl(t.notes), priority: "p4", sectionId: null,
          projectId: settings().tasklist_id, addedAt: t.updated || "", due: t.due || "", checked: false });
      }
    });
    return { tasks };
  },
  async "add-tasks"(inp){
    const tasks = [];
    for(const t of inp.tasks || []) tasks.push(await google("POST", taskUrl(), Object.assign({ title: t.content || "" }, t.description ? { notes: t.description } : {})));
    return { tasks };
  },
  async "update-tasks"(inp){
    const tasks = [];
    for(const t of inp.tasks || []){
      const body = {};
      if("content" in t) body.title = t.content;
      if("description" in t) body.notes = nl(t.description);
      tasks.push(await google("PATCH", taskUrl(t.id), body));
    }
    return { tasks };
  },
  async "complete-tasks"(inp){
    for(const id of inp.ids || []) await google("PATCH", taskUrl(id), { status: "completed" });
    return { ok: true };
  },
  async "uncomplete-tasks"(inp){
    for(const id of inp.ids || []) await google("PATCH", taskUrl(id), { status: "needsAction", completed: null });
    return { ok: true };
  },
  async "delete-tasks"(inp){
    for(const id of inp.ids || []) await google("DELETE", taskUrl(id));
    return { ok: true, ids: inp.ids || [] };
  }
};

/* ---------- 폰 안에만 두는 메모·처리 기록·설정 ---------- */
const read = (k, d) => { try{ const v = JSON.parse(localStorage.getItem("bc.phone." + k)); return v == null ? d : v; }catch(_){ return d; } };
const write = (k, v) => {
  try{ localStorage.setItem("bc.phone." + k, JSON.stringify(v)); }
  catch(_){ throw new ApiError("폰에 저장할 공간이 부족합니다."); }
};
const settings = () => Object.assign({ calendar_id: "primary", tasklist_id: "@default" }, read("settings", {}));
const list = c => read(c, []).sort((a, b) => {
  const k = c === "notes" ? "createdAt" : "at";
  return String(b[k] || "").localeCompare(String(a[k] || ""));
});
function add(c, item){
  const rec = Object.assign({ id: Date.now().toString(36) + Math.random().toString(36).slice(2, 8) }, item);
  const k = c === "notes" ? "createdAt" : "at";
  if(!rec[k]) rec[k] = new Date().toISOString();
  write(c, [rec].concat(read(c, [])).slice(0, 1500));
  return rec;
}
const drop = (c, id) => write(c, read(c, []).filter(x => String(x.id) !== String(id)));

/* 글에서 일정 뽑기: 날짜가 있는 줄을 각각 한 건으로, 하나도 없으면 전체를 할 일 한 건으로 */
function extract(text){
  const lines = String(text || "").split(/\n+/).map(s => s.trim()).filter(Boolean);
  const items = [];
  for(const line of lines){
    const w = window.parseWhen(line);
    if(w.date) items.push({ title: w.title.slice(0, 120), date: w.date, time: w.time || "", memo: lines.length > 1 ? line : "", target: "calendar" });
  }
  if(!items.length && lines.length) items.push({ title: lines[0].slice(0, 120), date: "", time: "", memo: lines.length > 1 ? lines.join("\n") : "", target: "task" });
  return { engine: "rule", items };
}

async function api(path, body){
  switch(path){
    case "/api/meta": {
      const s = settings(), a = await native("auth");
      // 로그인 확인이 안 돼도(인터넷 끊김 등) 폰에 있는 메모는 보여야 한다. 연결한 적이 있으면 일정 불러오기에서 이유가 나온다.
      if(a.ok) write("linked", Boolean(a.authorized));
      return {
        config: { calendar_id: s.calendar_id, tasklist_id: s.tasklist_id, gemini_api_key: "", opacity_idle: 1,
          onboarding_dismissed: true, app_name: "BC 브리핑", app_version: document.querySelector('meta[name="bc-phone-page"]').content },
        status: { google_authorized: a.ok ? a.authorized : read("linked", false), credentials_exists: true },
        notes: list("notes"), history: list("history")
      };
    }
    case "/api/tool": {
      const fn = Object.prototype.hasOwnProperty.call(TOOLS, body.tool) && TOOLS[body.tool];
      if(!fn) throw new ApiError("지원하지 않는 기능입니다: " + body.tool);
      return await fn(body.input || {});
    }
    case "/api/auth/google": {
      const a = await native("login", {}, 0);
      if(!a.ok) throw new ApiError(a.error, a.code);
      return { ok: true };
    }
    case "/api/settings": {
      const s = settings();
      for(const k of ["calendar_id", "tasklist_id"]) if(k in body) s[k] = String(body[k] || "").trim() || (k === "calendar_id" ? "primary" : "@default");
      write("settings", s);
      return { ok: true };
    }
    case "/api/notes": {
      const text = String(body.text || "").trim();
      if(!text) throw new ApiError("메모 내용이 비어 있습니다.");
      const item = add("notes", { text, createdAt: body.createdAt, status: body.status || "open" });
      return { ok: true, item, notes: list("notes") };
    }
    case "/api/notes/update": {
      const all = read("notes", []), item = all.find(n => String(n.id) === String(body.id));
      if(item){ Object.assign(item, body.patch || {}); write("notes", all); }
      return { ok: true, item: item || null, notes: list("notes") };
    }
    case "/api/notes/remove": drop("notes", body.id); return { ok: true, notes: list("notes") };
    case "/api/history": { const item = add("history", body); return { ok: true, item, history: list("history") }; }
    case "/api/history/remove": drop("history", body.id); return { ok: true, history: list("history") };
    case "/api/extract": return extract(body.text);
    case "/api/update/check": return { has_update: false };
    case "/api/ai/status": return { enabled: false, attention: [], running: [], finished: [], targets: [], jobs: [], learned: {} };
  }
  throw new ApiError("이 기능은 PC에서만 쓸 수 있습니다.");
}
window.fetch = async (path, opt) => {
  const reply = (data, status) => new Response(JSON.stringify(data), { status, headers: { "Content-Type": "application/json" } });
  try{ return reply(await api(String(path), opt && opt.body ? JSON.parse(opt.body) : {}), 200); }
  catch(e){ return reply({ error: e.message || String(e), code: e.code || "error", retryable: Boolean(e.retryable) }, 502); }
};

/* ---------- PC 화면이 준비된 뒤 폰에 맞추기 ---------- */
document.addEventListener("DOMContentLoaded", () => {
  const $ = id => document.getElementById(id);
  bridge = {
    setMode(){}, startDrag(){}, setOpacity(){}, quitApp(){ native("close"); },
    async captureClipboard(){ const r = await native("clip"); window.receiveCapturedText(r.text || ""); }
  };
  document.addEventListener("click", e => {
    const a = e.target.closest && e.target.closest("a[href]");
    if(a && /^https?:/i.test(a.href)){ e.preventDefault(); native("open", { url: a.href }); }
  });
  const toTodo = document.createElement("button");
  toTodo.type = "button"; toTodo.id = "ph-todo"; toTodo.className = "tbtn"; toTodo.textContent = "할 일로";
  toTodo.onclick = () => $("parse-pill").dispatchEvent(new MouseEvent("contextmenu", { bubbles: true, cancelable: true }));
  $("parse-pill").after(toTodo);
  $("cfg-gemini-key").closest(".cfg-field").style.display = "none";
  $("cfg-backup-btn").parentElement.parentElement.style.display = "none"; // PC에만 있는 백업
  const input = $("note-input");
  input.placeholder = "예: 내일 오후 3시 회의";
  input.enterKeyHint = "done";
  $("main-q").placeholder = "일정 · 할 일 · 기록 검색";

  // 메모·제목 고치기 칸도 위 입력칸처럼 자판의 자동 수정·추천을 끈다(한글 조합과 부딪치지 않게).
  const calm = () => document.querySelectorAll("textarea:not([data-calm])").forEach(t => {
    t.dataset.calm = "1"; t.spellcheck = false;
    for(const k of ["autocomplete", "autocorrect", "autocapitalize"]) t.setAttribute(k, "off");
  });
  new MutationObserver(calm).observe(document.body, { childList: true, subtree: true });
  calm();

  if(QUICK) startQuick($, input);
  else setMode("quick");
  native("ready");
});

/* 홈 화면 위젯을 누르면 뜨는 한 줄 입력창 */
function startQuick($, input){
  const msg = document.createElement("div");
  msg.id = "ph-msg";
  $("shell").querySelector(".topbar").after(msg);
  const cancel = document.createElement("button");
  cancel.type = "button"; cancel.className = "tbtn"; cancel.id = "ph-cancel"; cancel.textContent = "취소";
  cancel.onclick = () => native("close");
  $("note-add").before(cancel);

  let failed = "", busy = false;
  const say = t => { msg.textContent = t; };
  window.showErr = t => { failed = String(t); };
  window.showAuthNeeded = () => { failed = "auth"; say("BC 브리핑 앱을 한 번 열어 구글 계정을 연결해 주세요."); };
  let done = "";
  window.showToast = t => { done = String(t); };
  const submit = window.addNote;
  window.addNote = async () => {
    if(busy || !input.value.trim()) return;
    busy = true; failed = ""; done = "";
    $("note-add").disabled = true;
    say("등록하고 있습니다...");
    await submit(true);
    busy = false;
    $("note-add").disabled = false;
    if(failed){
      say("등록하지 못해 앱의 즉석 메모에 담아 두었습니다. " + (failed === "auth" ? "" : failed));
      return;
    }
    await native("toast", { text: done || "✓ 등록했습니다." });
    native("close");
  };
  new ResizeObserver(() => native("size", { height: Math.ceil($("shell").querySelector(".topbar").offsetHeight + msg.offsetHeight + 2) }))
    .observe($("shell").querySelector(".topbar"));
  new ResizeObserver(() => native("size", { height: Math.ceil($("shell").querySelector(".topbar").offsetHeight + msg.offsetHeight + 2) }))
    .observe(msg);
  setMode("bar");
  input.focus();
}

/* 앱이 부르는 함수 */
window.bcBack = () => {
  const open = [["help-modal", "help-close-btn"], ["cfg-panel", "cfg-close-btn"]].find(([p]) => document.getElementById(p).classList.contains("show"));
  if(open) document.getElementById(open[1]).click();
  return Boolean(open);
};
window.bcIdle = () => !hasActiveInlineEditor() && !document.getElementById("note-input").value.trim() && !document.getElementById("capture-area").innerHTML.trim();
window.bcResume = () => { if(!QUICK && !hasActiveInlineEditor()) loadAll(); };
})();
