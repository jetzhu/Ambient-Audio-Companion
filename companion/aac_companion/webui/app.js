// AAC 网页访问(HH-15 到 HH-21)。只看和问:登录、提问、按天翻笔记、看出处、听录音、看登录记录。
// 规矩:记录内容一律当文字放进页面(textContent),不拼 HTML;口令只在这里算成 auth 再发,口令本身不出浏览器;
// 问题用 POST 发,不进地址栏;不从外面加载任何东西。
"use strict";

const ZH = !(navigator.language || "zh").toLowerCase().startsWith("en");
const T = ZH ? {
  title: "AAC", signin: "登录", name: "名字(这台电脑上你的名字)", password: "口令", code: "抄写码",
  usePassword: "用口令", useCode: "用抄写码", next: "下一步", totp: "验证器 App 上的 6 位码", working: "正在算…",
  failed: "登录不成功。", wait: s => `${s} 秒后才能再试(每错一次多等一倍,最多 2 分钟)。`, paused: s => `还要等 ${s} 秒才能再试。`, noSecond: "还没设第二道验证(在手机上设验证器 App 或邮箱),现在只能用抄写码登录。",
  emailCode: "邮件里的 8 位码", sendEmail: to => `把验证码发到 ${to}`, resendEmail: "再发一封", useEmail: "改用邮件验证码", useTotp: "改用验证器 App",
  emailSent: to => `验证码发到 ${to} 了,10 分钟内有效。`, mailWait: s => `${s} 秒后才能再发一封。`, mailFailed: "信没发出去,稍后再试,或者用验证器 App / 抄写码。",
  restart: "这次登录错太多了,从口令重来。",
  codesLeft: n => `抄写码还剩 ${n} 个`, codesLow: "抄写码快用完了,在手机上重新生成一组。",
  ask: "提问", notes: "笔记", signins: "登录记录", signout: "登出", signoutAll: "所有浏览器都登出",
  askHint: "问你的记录,比如:上周二和王经理说的预算是多少?", send: "问", thinking: "正在查、正在想…",
  notFound: "没找到", newConv: "新对话", unknownCite: "这个编号没有给过模型,可能是编的",
  uncited: "这个回答没写出处,不一定可靠。", noArchive: "这台电脑上没有你的归档。",
  sources: "出处", around: "前后的原话", listen: "听这一段", noAudio: "这段录音已经不在了(过期删掉了),文字还在。",
  digest: "这天的摘要", noNotes: "这一天没有笔记。", prev: "上个月", nextMonth: "下个月", close: "关上",
  kinds: { action: "待办", decision: "决定", person: "人物", fact: "事实" },
  events: { signin: "登录", signin_new_browser: "登录(新浏览器)", email_code_sent: "发了邮件验证码", signin_failed: "登录失败", code_used: "用了抄写码", paused: "试错太多,停了一会儿", signout_all: "所有浏览器登出" },
  methods: { "password+totp": "口令 + 验证器", "password+email": "口令 + 邮件验证码", code: "抄写码", password: "口令", totp: "验证器", web: "网页", phone: "手机" },
  errors: { busy_conversation: "上一个问题还在答。", no_model: "这台电脑没有可用的模型。", no_model_allowed: "你不允许用外面的模型,这台电脑的模型在外面。", no_archive: "这台电脑上没有你的归档。" },
  signedOut: "已经登出(15 分钟没动或者满 8 小时会自动登出)。", browser: "这个浏览器",
} : {
  title: "AAC", signin: "Sign in", name: "Your name on this computer", password: "Password", code: "Written-down code",
  usePassword: "Use password", useCode: "Use a written-down code", next: "Next", totp: "6-digit code from your authenticator app", working: "Working…",
  failed: "Sign-in did not succeed.", wait: s => `You can try again in ${s} s (each failure doubles the wait, up to 2 minutes).`, paused: s => `Please wait ${s} s before trying again.`, noSecond: "No second factor is set up yet (set up an authenticator app or an email address on your phone). For now, sign in with a written-down code.",
  emailCode: "8-digit code from the email", sendEmail: to => `Send a code to ${to}`, resendEmail: "Send another", useEmail: "Use an email code instead", useTotp: "Use the authenticator app instead",
  emailSent: to => `A code was sent to ${to}. It is valid for 10 minutes.`, mailWait: s => `You can send another email in ${s} s.`, mailFailed: "The email could not be sent. Try again later, or use the authenticator app or a written-down code.",
  restart: "Too many wrong codes for this sign-in. Start again with your password.",
  codesLeft: n => `${n} written-down codes left`, codesLow: "You are running out of written-down codes. Generate a new set on your phone.",
  ask: "Ask", notes: "Notes", signins: "Sign-ins", signout: "Sign out", signoutAll: "Sign out all browsers",
  askHint: "Ask about your records, e.g. what budget did we agree with Wang last Tuesday?", send: "Ask", thinking: "Searching and thinking…",
  notFound: "Not found", newConv: "New conversation", unknownCite: "This number was never given to the model; it may be made up",
  uncited: "This answer cites no source and may not be reliable.", noArchive: "This computer keeps no archive for you.",
  sources: "Sources", around: "Around this moment", listen: "Listen", noAudio: "The audio of this moment is gone (expired); the text remains.",
  digest: "Digest of the day", noNotes: "No notes on this day.", prev: "Previous month", nextMonth: "Next month", close: "Close",
  kinds: { action: "To-do", decision: "Decision", person: "Person", fact: "Fact" },
  events: { signin: "Signed in", signin_new_browser: "Signed in (new browser)", email_code_sent: "Email code sent", signin_failed: "Failed sign-in", code_used: "Used a code", paused: "Paused after failures", signout_all: "Signed out everywhere" },
  methods: { "password+totp": "password + authenticator", "password+email": "password + email code", code: "written-down code", password: "password", totp: "authenticator", web: "web", phone: "phone" },
  errors: { busy_conversation: "The previous question is still being answered.", no_model: "No model is available on this computer.", no_model_allowed: "You do not allow a remote model, and this computer's model is remote.", no_archive: "This computer keeps no archive for you." },
  signedOut: "Signed out (after 15 minutes idle or 8 hours).", browser: "This browser",
};

const app = document.getElementById("app");
let me = null;
let conversation = null;
const turns = [];

function el(tag, attrs, ...kids) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs || {})) {
    if (k === "on") for (const [ev, fn] of Object.entries(v)) e.addEventListener(ev, fn);
    else if (k === "class") e.className = v;
    else if (v !== null && v !== undefined && v !== false) e.setAttribute(k, v === true ? "" : v);
  }
  for (const k of kids.flat()) if (k !== null && k !== undefined && k !== false) e.append(k instanceof Node ? k : String(k));
  return e;
}

async function api(path, body) {
  const r = await fetch(path, { method: "POST", headers: { "Content-Type": "application/json", "X-AAC": "1" },
    body: JSON.stringify(body || {}), credentials: "same-origin", cache: "no-store" });
  let j = {};
  try { j = await r.json(); } catch (_) { /* 空 */ }
  if (r.status === 401 && path.startsWith("/api/") && !path.startsWith("/api/login")) { me = null; showLogin(T.signedOut); throw new Error("signed_out"); }
  return { status: r.status, body: j };
}

function b64url(bytes) {
  let s = ""; for (const b of new Uint8Array(bytes)) s += String.fromCharCode(b);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}
function unb64url(s) {
  s = s.replace(/-/g, "+").replace(/_/g, "/"); while (s.length % 4) s += "=";
  return Uint8Array.from(atob(s), c => c.charCodeAt(0));
}

// 口令 → auth:PBKDF2-SHA256(口令, 盐, 轮数) 得口令钥匙,再 HMAC-SHA256(口令钥匙, "aac-web-login")。手机上算法一样。
async function loginAuth(password, salt, kdf) {
  if (kdf.name !== "pbkdf2-sha256") throw new Error("kdf");
  const base = await crypto.subtle.importKey("raw", new TextEncoder().encode(password.normalize("NFC")), "PBKDF2", false, ["deriveBits"]);
  const bits = await crypto.subtle.deriveBits({ name: "PBKDF2", hash: "SHA-256", salt: unb64url(salt), iterations: kdf.iter }, base, 256);
  const mac = await crypto.subtle.importKey("raw", bits, { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  return b64url(await crypto.subtle.sign("HMAC", mac, new TextEncoder().encode("aac-web-login")));
}

// 时间按记录的时区显示(和回答里、手机上一致),不按这台浏览器的时区
function fmtTime(ms, withDay) {
  const parts = {};
  for (const x of new Intl.DateTimeFormat("en-GB", { timeZone: (me && me.tz) || undefined, month: "2-digit", day: "2-digit",
    hour: "2-digit", minute: "2-digit", hourCycle: "h23" }).formatToParts(new Date(ms))) parts[x.type] = x.value;
  return (withDay ? `${parts.month}-${parts.day} ` : "") + `${parts.hour}:${parts.minute}`;
}

// ------------------------------------------------------------------ 登录
function showLogin(message) {
  let mode = "password";
  let pending = null;
  const msg = el("p", { class: "warn" }, message || "");
  const name = el("input", { autocomplete: "off", autocapitalize: "off", spellcheck: "false" });
  const secret = el("input", { type: "password", autocomplete: "off" });
  const secretLabel = el("label", {}, T.password);
  const second = el("input", { inputmode: "numeric", autocomplete: "one-time-code", maxlength: "9" });
  const secondLabel = el("label", {}, T.totp);
  // 第二道:验证器的 6 位码,或者发到邮箱的 8 位码(设了哪个用哪个,两个都设了能切换)
  let secondMode = "totp", factors = [], emailTo = "";
  const sendBtn = el("button", { class: "plain" }, "");
  const switchBtn = el("button", { class: "plain" }, "");
  const secondBox = el("div", { hidden: true }, secondLabel, second, el("div", { class: "row" }, sendBtn, el("span", { class: "spacer" }), switchBtn));
  const showSecond = () => {
    secondBox.hidden = false;
    secondLabel.textContent = secondMode === "email" ? T.emailCode : T.totp;
    second.hidden = secondMode === "email" && sendBtn.dataset.sent !== "1";
    sendBtn.hidden = secondMode !== "email";
    sendBtn.textContent = sendBtn.dataset.sent === "1" ? T.resendEmail : T.sendEmail(emailTo);
    switchBtn.hidden = factors.length < 2;
    switchBtn.textContent = secondMode === "email" ? T.useTotp : T.useEmail;
    if (!second.hidden) second.focus();
  };
  switchBtn.onclick = () => { secondMode = secondMode === "email" ? "totp" : "email"; second.value = ""; msg.textContent = ""; showSecond(); };
  sendBtn.onclick = async () => {
    sendBtn.disabled = true; msg.className = "warn"; msg.textContent = "";
    const r = await api("/api/login/email", { pending });
    if (r.status === 200) {
      sendBtn.dataset.sent = "1"; msg.className = "muted"; msg.textContent = T.emailSent(r.body.to || emailTo); showSecond();
      const w = Number(r.body.resendAfter) || 30;
      setTimeout(() => { sendBtn.disabled = false; }, w * 1000);
      return;
    }
    sendBtn.disabled = false;
    if (r.status === 429) msg.textContent = T.mailWait(Number(r.body.retryAfter) || 30);
    else if (r.status === 401) { pending = null; secondBox.hidden = true; msg.textContent = T.failed; }
    else msg.textContent = T.mailFailed;
  };
  const go = el("button", {}, T.next);
  const toggle = el("button", { class: "plain" }, T.useCode);
  toggle.onclick = () => {
    mode = mode === "password" ? "code" : "password";
    secretLabel.textContent = mode === "password" ? T.password : T.code;
    secret.type = mode === "password" ? "password" : "text";
    toggle.textContent = mode === "password" ? T.useCode : T.usePassword;
    secret.value = ""; secondBox.hidden = true; pending = null; msg.textContent = ""; delete sendBtn.dataset.sent;
  };
  // 错了以后:说要等几秒,按钮灰到那时候(电脑那边也会拒绝提前来的)
  let holdUntil = 0;
  const hold = s => {
    holdUntil = Date.now() + s * 1000;
    go.disabled = true;
    setTimeout(() => { if (Date.now() >= holdUntil) go.disabled = false; }, s * 1000 + 50);
  };
  const fail = r => {
    const s = Number(r.body.retryAfter) || 0;
    if (r.status === 429) msg.textContent = T.paused(s || 3);
    else if (r.body.error === "no_second_factor") msg.textContent = T.noSecond;
    else msg.textContent = s ? T.failed + " " + T.wait(s) : T.failed;
    if (s) hold(s);
  };
  go.onclick = async () => {
    go.disabled = true; msg.className = "warn"; msg.textContent = "";
    try {
      if (pending) {
        if (second.hidden) return;
        const r = await api("/api/login/second", secondMode === "email" ? { pending, email: second.value } : { pending, totp: second.value });
        second.value = "";
        if (r.status === 200) return start();
        if (r.body.restart || (r.status === 401 && r.body.error === "signin_failed" && !("retryAfter" in r.body))) {
          pending = null; secondBox.hidden = true; delete sendBtn.dataset.sent; fail(r);
          if (r.body.restart) msg.textContent = T.restart + (r.body.retryAfter ? " " + T.wait(r.body.retryAfter) : "");
          return;
        }
        fail(r); return;
      }
      if (mode === "code") {
        const r = await api("/api/login/code", { name: name.value.trim(), code: secret.value });
        secret.value = "";
        return r.status === 200 ? start() : fail(r);
      }
      go.textContent = T.working;
      const p = await api("/api/login/start", { name: name.value.trim() });
      const auth = await loginAuth(secret.value, p.body.salt, p.body.kdf);
      secret.value = "";
      const r = await api("/api/login/password", { name: name.value.trim(), auth });
      if (r.status === 200 && r.body.next === "second") {
        pending = r.body.pending; factors = r.body.factors || []; emailTo = r.body.emailTo || "";
        secondMode = factors.includes("totp") ? "totp" : "email"; delete sendBtn.dataset.sent;
        showSecond(); return;
      }
      fail(r);
    } finally { go.disabled = Date.now() < holdUntil; go.textContent = T.next; }
  };
  for (const i of [name, secret, second]) i.addEventListener("keydown", e => { if (e.key === "Enter") go.click(); });
  app.replaceChildren(el("h1", {}, T.title), el("div", { class: "card" },
    el("h2", {}, T.signin), el("label", {}, T.name), name, secretLabel, secret, secondBox, msg,
    el("div", { class: "row" }, go, el("span", { class: "spacer" }), toggle)));
  name.focus();
}

async function start() {
  const r = await fetch("/api/me", { cache: "no-store", credentials: "same-origin" });
  if (r.status !== 200) return showLogin();
  me = await r.json();
  showMain("ask");
}

// ------------------------------------------------------------------ 登录以后
function showMain(tab) {
  const head = el("div", { class: "row" },
    el("div", {}, el("h1", {}, `${me.name} @ ${me.computer}`), el("div", { class: "muted" }, `${T.browser}:${me.browser} · ${T.codesLeft(me.codesLeft)}`)),
    el("span", { class: "spacer" }),
    el("button", { class: "plain", on: { click: async () => { await api("/api/logout"); me = null; showLogin(); } } }, T.signout),
    el("button", { class: "plain", on: { click: async () => { await api("/api/logout-all"); me = null; showLogin(); } } }, T.signoutAll));
  const tabs = [["ask", T.ask], ["notes", T.notes], ["signins", T.signins]];
  const nav = el("nav", {}, tabs.map(([k, label]) => el("button", { class: k === tab ? "on" : "", on: { click: () => showMain(k) } }, label)));
  const body = el("div");
  app.replaceChildren(head, me.codesLeft <= 2 ? el("p", { class: "warn" }, T.codesLow) : "", nav, body);
  if (!me.hasArchive) { body.append(el("p", { class: "muted" }, T.noArchive)); return; }
  if (tab === "ask") showAsk(body);
  else if (tab === "notes") showNotes(body, new Date().toISOString().slice(0, 7));
  else showSignins(body);
}

function renderAnswer(t) {
  const byHandle = new Map(t.citations.map(c => [c.handle, c]));
  const out = el("div", { class: "a" });
  const re = /[\[【]([^\]】]{1,80})[\]】]/g;
  let last = 0, m;
  while ((m = re.exec(t.answer)) !== null) {
    out.append(t.answer.slice(last, m.index));
    const handles = m[1].toUpperCase().match(/\b[SIND]\d{1,5}\b/g);
    if (!handles) out.append(m[0]);
    else for (const h of handles) {
      const c = byHandle.get(h);
      out.append(c ? el("sup", { class: "cite", title: c.text, on: { click: () => openAround(c.startMs, c.text) } }, `[${c.number}]`)
                   : el("sup", { class: "cite bad", title: T.unknownCite }, "[?]"));
    }
    last = m.index + m[0].length;
  }
  out.append(t.answer.slice(last));
  return out;
}

function showAsk(body) {
  const list = el("div");
  const q = el("textarea", { placeholder: T.askHint, autocomplete: "off", spellcheck: "false" });
  const send = el("button", {}, T.send);
  const status = el("span", { class: "muted" });
  const draw = () => list.replaceChildren(...turns.map(t => el("div", { class: "turn card" },
    el("div", { class: "q" }, t.question),
    t.error ? el("p", { class: "warn" }, t.error) : renderAnswer(t),
    t.uncited ? el("p", { class: "muted warn" }, T.uncited) : "",
    t.citations && t.citations.length ? el("details", {}, el("summary", { class: "muted" }, `${T.sources}(${t.citations.length})`),
      t.citations.map(c => el("div", { class: "src", on: { click: () => openAround(c.startMs, c.text) } },
        el("span", { class: "muted" }, `[${c.number}] ${fmtTime(c.startMs, true)} `), c.label && c.kind !== "day" ? `${c.label}:` : "", c.text))) : "")));
  send.onclick = async () => {
    const question = q.value.trim();
    if (!question) return;
    send.disabled = true; status.textContent = T.thinking;
    try {
      const r = await api("/api/ask", { question, conversation });
      if (r.status === 200) { conversation = r.body.conversation; turns.push({ question, ...r.body }); q.value = ""; }
      else turns.push({ question, error: T.errors[r.body.error] || r.body.error || String(r.status), citations: [] });
      draw();
    } catch (_) { /* 已经回到登录页 */ } finally { send.disabled = false; status.textContent = ""; }
  };
  q.addEventListener("keydown", e => { if (e.key === "Enter" && (e.ctrlKey || e.metaKey)) send.click(); });
  const fresh = el("button", { class: "plain", on: { click: () => { conversation = null; turns.length = 0; draw(); } } }, T.newConv);
  body.append(list, el("div", { class: "card" }, q, el("div", { class: "row" }, send, status, el("span", { class: "spacer" }), fresh)));
  draw(); q.focus();
}

async function showNotes(body, month) {
  const r = await api("/api/days", { month });
  const m = r.body.month || month;
  const shift = d => { const [y, mo] = m.split("-").map(Number); const t = new Date(y, mo - 1 + d, 1); return `${t.getFullYear()}-${String(t.getMonth() + 1).padStart(2, "0")}`; };
  const dayBox = el("div");
  const grid = el("div", { class: "days" }, (r.body.days || []).map(d =>
    el("button", { on: { click: e => { for (const b of grid.children) b.classList.remove("on"); e.currentTarget.classList.add("on"); showDay(dayBox, d.day); } } },
      d.day.slice(5), el("div", { class: "muted" }, `${d.notes}${d.digest ? " · ✎" : ""}`))));
  body.replaceChildren(el("div", { class: "row" },
    el("button", { class: "plain", on: { click: () => showNotes(body, shift(-1)) } }, `‹ ${T.prev}`),
    el("strong", {}, m), el("button", { class: "plain", on: { click: () => showNotes(body, shift(1)) } }, `${T.nextMonth} ›`)),
    grid, dayBox);
}

async function showDay(box, day) {
  const r = await api("/api/day", { day });
  const d = r.body;
  box.replaceChildren(...el("div", {}, el("h2", {}, day),
    d.digest ? el("div", { class: "card" }, el("h3", {}, T.digest), el("div", { class: "digest" }, d.digest)) : "",
    d.notes.length ? d.notes.map(n => el("div", { class: "card" },
      el("h3", {}, el("span", { class: "muted" }, `${fmtTime(n.startMs)}–${fmtTime(n.endMs)} `), n.title),
      el("p", {}, n.summary),
      n.items.map(i => el("div", { class: "item" },
        el("span", { class: "t", on: { click: () => openAround(i.atMs || n.startMs, i.text) } }, fmtTime(i.atMs || n.startMs)), " ",
        el("strong", {}, `${T.kinds[i.kind] || i.kind}`), ":", i.done ? el("s", {}, i.text) : i.text,
        i.owner ? el("span", { class: "muted" }, ` · ${i.owner}`) : "", i.due ? el("span", { class: "muted" }, ` · ${i.due}`) : "")))) : el("p", { class: "muted" }, T.noNotes)).childNodes);
}

async function openAround(atMs, hint) {
  const r = await api("/api/around", { atMs });
  const dlg = el("dialog");
  const player = r.body.audio ? el("audio", { controls: true, preload: "none", src: `/api/audio/${encodeURIComponent(r.body.audio.capture)}` }) : null;
  if (player) player.addEventListener("loadedmetadata", () => { player.currentTime = Math.max(0, r.body.audio.offsetS - 3); }, { once: true });
  dlg.append(...el("div", {}, el("h2", {}, `${T.around} · ${fmtTime(atMs, true)}`),
    player ? el("div", {}, el("div", { class: "muted" }, T.listen), player) : el("p", { class: "muted" }, T.noAudio),
    (r.body.sentences || []).map(s => el("div", { class: "sent" + (Math.abs(s.startMs - atMs) < 1500 || (hint && s.text === hint) ? " hit" : "") },
      el("span", { class: "t" }, fmtTime(s.startMs)), s.text)),
    el("div", { class: "row" }, el("span", { class: "spacer" }), el("button", { on: { click: () => { if (player) player.pause(); dlg.close(); dlg.remove(); } } }, T.close))).childNodes);
  document.body.append(dlg);
  dlg.showModal();
}

function showSignins(body) {
  body.append(el("table", {}, (me.log || []).slice().reverse().map(e => el("tr", {},
    el("td", {}, fmtTime(e.at, true)), el("td", {}, T.events[e.event] || e.event),
    el("td", { class: "muted" }, T.methods[e.method] || e.method || ""), el("td", { class: "muted" }, e.browser || ""),
    el("td", { class: "muted" }, e.source || "")))));
}

start();
