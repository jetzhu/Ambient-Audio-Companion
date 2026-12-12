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
  usePasskey: "用通行密钥登录", passkeyFailed: "通行密钥登录不成功。", passkeyCancelled: "取消了,或者这个浏览器里没有这台电脑的通行密钥。",
  passkeyIpHost: "通行密钥只在 localhost 这个地址上能用(不能是 127.0.0.1)。",
  passkeys: "通行密钥", passkeyCount: n => n ? `你在这台电脑上有 ${n} 把通行密钥。` : "你还没有通行密钥。",
  passkeyHow: "加一把:在手机上点 设置 → 我的电脑 → 网页访问 →「在网页上加通行密钥」,把手机上显示的 8 位码填在这里。之后用这个浏览器、手机或安全钥匙上的指纹 / 面容 / PIN 就能登录,不用口令。",
  enrolCode: "手机上显示的 8 位码", addPasskey: "加通行密钥", passkeyAdded: "加好了。下次登录点「用通行密钥登录」。",
  enrolWrong: "码不对。", enrolExpired: "这个码过期了或者试错太多,在手机上重新拿一个。", passkeyAddFailed: "没加上(取消了,或者这个浏览器、设备不支持)。",
  passkeyTooMany: "通行密钥最多 10 把,先在手机上删掉不用的。", passkeyDup: "这个设备上已经有一把了。",
  codesLeft: n => `抄写码还剩 ${n} 个`, codesLow: "抄写码快用完了,在手机上重新生成一组。",
  ask: "提问", notes: "笔记", signins: "登录记录", signout: "登出", signoutAll: "所有浏览器都登出",
  askHint: "问你的记录,比如:上周二和王经理说的预算是多少?", send: "问", thinking: "正在查、正在想…",
  notFound: "没找到", newConv: "新对话", unknownCite: "这个编号没有给过模型,可能是编的",
  uncited: "这个回答没写出处,不一定可靠。", noArchive: "这台电脑上没有你的归档。",
  sources: "出处", around: "前后的原话", listen: "听这一段", noAudio: "这段录音已经不在了(过期删掉了),文字还在。",
  digest: "这天的摘要", noNotes: "这一天没有笔记。", prev: "上个月", nextMonth: "下个月", close: "关上",
  kinds: { action: "待办", decision: "决定", person: "人物", fact: "事实" },
  events: { signin: "登录", signin_new_browser: "登录(新浏览器)", email_code_sent: "发了邮件验证码", passkey_added: "加了通行密钥", passkey_removed: "删了通行密钥", passkey_code: "手机给了确认码", phone_added: "加了手机", codes_set: "手机上换了一套抄写码", stepup: "加手机前确认了一次", signin_failed: "登录失败", code_used: "用了抄写码", paused: "试错太多,停了一会儿", signout_all: "所有浏览器登出" },
  methods: { "password+totp": "口令 + 验证器", "password+email": "口令 + 邮件验证码", code: "抄写码", passkey: "通行密钥", password: "口令", totp: "验证器", web: "网页", phone: "手机" },
  errors: { busy_conversation: "上一个问题还在答。", no_model: "这台电脑没有可用的模型。", no_model_allowed: "你不允许用外面的模型,这台电脑的模型在外面。", no_archive: "这台电脑上没有你的归档。" },
  signedOut: "已经登出(15 分钟没动或者满 8 小时会自动登出)。", browser: "这个浏览器",
  phones: "手机", yourPhones: "你的手机", lastSeen: t => t ? `最后连上 ${t.slice(0, 16).replace("T", " ")}` : "还没连上来过",
  addPhone: "加一部手机", confirmFirst: "加手机前要再确认一次(5 分钟内有效),用下面任一种。只有口令和验证器不够:手机是长期的钥匙。",
  confirmed: s => `已确认,还剩 ${Math.floor(s / 60)}:${String(s % 60).padStart(2, "0")}。`,
  phoneCode: "手机上给的 8 位确认码(网页访问 →「在网页上加通行密钥」那个)", writtenCode: "或者一个抄写码(会用掉)", confirmBtn: "确认", confirmPasskey: "用通行密钥确认",
  confirmFailed: "没确认成。", ask2: "让新手机来申请(推荐)", ask2How: "新手机上:设置 → 我的电脑 →「扫码添加电脑」,扫下面这个码。它只能用来申请,被别人看到也连不上;申请出现后,核对两边的数字再批准。",
  waitingRequests: "等新手机来申请…", request: (n, m) => `「${n}」${m ? "(" + m + ")" : ""}申请加到你名下`, numberHint: "手机上显示的数字一样才批准:",
  approve: "是这部手机,批准", reject: "拒绝", approved: n => `批准了「${n}」,等它连上来…`, connected: n => `「${n}」已连上。`,
  rejected: "拒绝了。", showQr1: "直接显示连接二维码", showQr1How: "快,但这个码就是钥匙:显示时别让别人拍到,别开着屏幕共享。10 分钟、用一次。",
  phoneName: "新手机的名字(直接显示二维码时用)", reveal: "显示二维码", hideAgain: "切到别的窗口时会自动盖上。", cancel: "取消", expiresIn: s => `还剩 ${Math.floor(s / 60)}:${String(s % 60).padStart(2, "0")}`,
  expired: "过期了,重新开一个。", stepupNeeded: "先在上面确认一次。", noLink: "这台电脑没配碰头点,网页上加不了手机;在电脑上用 aac pair。",
} : {
  title: "AAC", signin: "Sign in", name: "Your name on this computer", password: "Password", code: "Written-down code",
  usePassword: "Use password", useCode: "Use a written-down code", next: "Next", totp: "6-digit code from your authenticator app", working: "Working…",
  failed: "Sign-in did not succeed.", wait: s => `You can try again in ${s} s (each failure doubles the wait, up to 2 minutes).`, paused: s => `Please wait ${s} s before trying again.`, noSecond: "No second factor is set up yet (set up an authenticator app or an email address on your phone). For now, sign in with a written-down code.",
  emailCode: "8-digit code from the email", sendEmail: to => `Send a code to ${to}`, resendEmail: "Send another", useEmail: "Use an email code instead", useTotp: "Use the authenticator app instead",
  emailSent: to => `A code was sent to ${to}. It is valid for 10 minutes.`, mailWait: s => `You can send another email in ${s} s.`, mailFailed: "The email could not be sent. Try again later, or use the authenticator app or a written-down code.",
  restart: "Too many wrong codes for this sign-in. Start again with your password.",
  usePasskey: "Sign in with a passkey", passkeyFailed: "Passkey sign-in did not succeed.", passkeyCancelled: "Cancelled, or this browser has no passkey for this computer.",
  passkeyIpHost: "Passkeys only work at the localhost address (not 127.0.0.1).",
  passkeys: "Passkeys", passkeyCount: n => n ? `You have ${n} passkey(s) for this computer.` : "You have no passkeys yet.",
  passkeyHow: "To add one: on your phone open Settings → 我的电脑 → 网页访问 → \"Add a passkey on the web\", and enter the 8-digit code it shows here. After that you can sign in with the fingerprint, face or PIN of this browser, your phone or a security key, without a password.",
  enrolCode: "8-digit code shown on your phone", addPasskey: "Add passkey", passkeyAdded: "Added. Next time choose \"Sign in with a passkey\".",
  enrolWrong: "Wrong code.", enrolExpired: "This code has expired or had too many wrong tries. Get a new one on your phone.", passkeyAddFailed: "Not added (cancelled, or this browser or device does not support it).",
  passkeyTooMany: "You can have at most 10 passkeys. Remove unused ones on your phone first.", passkeyDup: "This device already has one.",
  codesLeft: n => `${n} written-down codes left`, codesLow: "You are running out of written-down codes. Generate a new set on your phone.",
  ask: "Ask", notes: "Notes", signins: "Sign-ins", signout: "Sign out", signoutAll: "Sign out all browsers",
  askHint: "Ask about your records, e.g. what budget did we agree with Wang last Tuesday?", send: "Ask", thinking: "Searching and thinking…",
  notFound: "Not found", newConv: "New conversation", unknownCite: "This number was never given to the model; it may be made up",
  uncited: "This answer cites no source and may not be reliable.", noArchive: "This computer keeps no archive for you.",
  sources: "Sources", around: "Around this moment", listen: "Listen", noAudio: "The audio of this moment is gone (expired); the text remains.",
  digest: "Digest of the day", noNotes: "No notes on this day.", prev: "Previous month", nextMonth: "Next month", close: "Close",
  kinds: { action: "To-do", decision: "Decision", person: "Person", fact: "Fact" },
  events: { signin: "Signed in", signin_new_browser: "Signed in (new browser)", email_code_sent: "Email code sent", passkey_added: "Passkey added", passkey_removed: "Passkey removed", passkey_code: "Phone issued a confirmation code", phone_added: "Phone added", codes_set: "New written-down codes set on the phone", stepup: "Confirmed before adding a phone", signin_failed: "Failed sign-in", code_used: "Used a code", paused: "Paused after failures", signout_all: "Signed out everywhere" },
  methods: { "password+totp": "password + authenticator", "password+email": "password + email code", code: "written-down code", passkey: "passkey", password: "password", totp: "authenticator", web: "web", phone: "phone" },
  errors: { busy_conversation: "The previous question is still being answered.", no_model: "No model is available on this computer.", no_model_allowed: "You do not allow a remote model, and this computer's model is remote.", no_archive: "This computer keeps no archive for you." },
  signedOut: "Signed out (after 15 minutes idle or 8 hours).", browser: "This browser",
  phones: "Phones", yourPhones: "Your phones", lastSeen: t => t ? `last connected ${t.slice(0, 16).replace("T", " ")}` : "never connected yet",
  addPhone: "Add a phone", confirmFirst: "Confirm once more before adding a phone (valid 5 minutes), with any of these. Password and authenticator alone are not enough: a phone is a lasting key.",
  confirmed: s => `Confirmed, ${Math.floor(s / 60)}:${String(s % 60).padStart(2, "0")} left.`,
  phoneCode: "8-digit confirmation code from your phone (网页访问 → \"Add a passkey on the web\")", writtenCode: "or a written-down code (it gets used up)", confirmBtn: "Confirm", confirmPasskey: "Confirm with a passkey",
  confirmFailed: "Not confirmed.", ask2: "Let the new phone ask (recommended)", ask2How: "On the new phone: Settings → 我的电脑 → \"Scan to add a computer\", scan the code below. It can only ask to join; seeing it doesn't let anyone in. When the request shows up, compare the numbers on both screens, then approve.",
  waitingRequests: "Waiting for the new phone to ask…", request: (n, m) => `"${n}"${m ? " (" + m + ")" : ""} asks to join your account`, numberHint: "Approve only if your phone shows the same number:",
  approve: "This is my phone: approve", reject: "Reject", approved: n => `Approved "${n}", waiting for it to connect…`, connected: n => `"${n}" is connected.`,
  rejected: "Rejected.", showQr1: "Show a connection QR code directly", showQr1How: "Quicker, but this code is a key: don't let anyone photograph it, and don't share your screen while it shows. 10 minutes, works once.",
  phoneName: "Name for the new phone (for the direct QR code)", reveal: "Show QR code", hideAgain: "It covers itself when you switch to another window.", cancel: "Cancel", expiresIn: s => `${Math.floor(s / 60)}:${String(s % 60).padStart(2, "0")} left`,
  expired: "Expired. Start again.", stepupNeeded: "Confirm above first.", noLink: "This computer has no meeting point set up, so phones can't be added from the web. Use aac pair on the computer.",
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

// 通行密钥:只在能当 RP ID 的主机名上(IP 地址不行)
const passkeyHere = () => !!window.PublicKeyCredential && !/^[0-9.]+$|^\[/.test(location.hostname);

async function passkeyLogin() {
  const o = await api("/api/passkey/login/options");
  if (o.status !== 200) return o;
  const pub = o.body.publicKey;
  let cred;
  try {
    cred = await navigator.credentials.get({ publicKey: { ...pub, challenge: unb64url(pub.challenge) } });
  } catch (_) { return { status: 0, body: { error: "cancelled" } }; }
  if (!cred) return { status: 0, body: { error: "cancelled" } };
  const r = cred.response;
  return api("/api/passkey/login", { challengeId: o.body.challengeId, id: b64url(cred.rawId),
    clientDataJSON: b64url(r.clientDataJSON), authenticatorData: b64url(r.authenticatorData),
    signature: b64url(r.signature), userHandle: r.userHandle ? b64url(r.userHandle) : null });
}

async function passkeyRegister(code) {
  const o = await api("/api/passkey/register/options", { code });
  if (o.status !== 200) return o;
  const pub = o.body.publicKey;
  let cred;
  const make = withPrf => navigator.credentials.create({ publicKey: { ...pub, challenge: unb64url(pub.challenge),
    user: { ...pub.user, id: unb64url(pub.user.id) },
    excludeCredentials: (pub.excludeCredentials || []).map(c => ({ ...c, id: unb64url(c.id) })),
    ...(withPrf ? { extensions: { prf: {} } } : {}) } });
  try {
    try {
      cred = await make(true);
    } catch (e) {
      // Windows Hello(Firefox、Edge 走系统那一套时)见到空的 prf 请求会回 UnknownError:不要 prf 再试一次
      if (!e || (e.name !== "UnknownError" && e.name !== "NotSupportedError")) throw e;
      cred = await make(false);
    }
  } catch (e) { return { status: 0, body: { error: e && e.name === "InvalidStateError" ? "already_added" : "cancelled", why: e && e.name } }; }
  if (!cred || !cred.response.getPublicKey) return { status: 0, body: { error: "cancelled", why: "NoPublicKey" } };
  const r = cred.response;
  const ext = cred.getClientExtensionResults ? cred.getClientExtensionResults() : {};
  return api("/api/passkey/register", { challengeId: o.body.challengeId, code, id: b64url(cred.rawId),
    clientDataJSON: b64url(r.clientDataJSON), authenticatorData: b64url(r.getAuthenticatorData()),
    publicKey: b64url(r.getPublicKey()), alg: r.getPublicKeyAlgorithm(), prf: !!(ext.prf && ext.prf.enabled) });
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
  const pkBtn = el("button", { class: "plain" }, T.usePasskey);
  pkBtn.onclick = async () => {
    pkBtn.disabled = true; msg.className = "warn"; msg.textContent = "";
    try {
      const r = await passkeyLogin();
      if (r.status === 200) return start();
      if (r.status === 0) msg.textContent = T.passkeyCancelled;
      else if (r.status === 400) msg.textContent = T.passkeyIpHost;
      else { fail(r); if (r.status === 401) msg.textContent = T.passkeyFailed + (r.body.retryAfter ? " " + T.wait(r.body.retryAfter) : ""); }
    } finally { pkBtn.disabled = false; }
  };
  app.replaceChildren(el("h1", {}, T.title), el("div", { class: "card" },
    el("h2", {}, T.signin), passkeyHere() ? el("div", { class: "row" }, pkBtn) : "",
    el("label", {}, T.name), name, secretLabel, secret, secondBox, msg,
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
  const tabs = [["ask", T.ask], ["notes", T.notes], ["phones", T.phones], ["signins", T.signins]];
  const nav = el("nav", {}, tabs.map(([k, label]) => el("button", { class: k === tab ? "on" : "", on: { click: () => showMain(k) } }, label)));
  const body = el("div");
  app.replaceChildren(head, me.codesLeft <= 2 ? el("p", { class: "warn" }, T.codesLow) : "", nav, body);
  // 没有归档时只是提问和笔记没东西;登录记录(和加通行密钥)照样能用
  if (!me.hasArchive && tab !== "signins" && tab !== "phones") { body.append(el("p", { class: "muted" }, T.noArchive)); return; }
  if (tab === "ask") showAsk(body);
  else if (tab === "phones") showPhones(body);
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
  const code = el("input", { inputmode: "numeric", autocomplete: "off", maxlength: "9" });
  const add = el("button", {}, T.addPasskey);
  const note = el("p", { class: "muted" });
  add.onclick = async () => {
    add.disabled = true; note.className = "warn"; note.textContent = "";
    try {
      const r = await passkeyRegister(code.value);
      if (r.status === 200) { code.value = ""; note.className = "muted"; note.textContent = T.passkeyAdded; me.passkeys = (me.passkeys || 0) + 1; count.textContent = T.passkeyCount(me.passkeys); return; }
      const e = r.body.error || "";
      note.textContent = e === "code_wrong" ? T.enrolWrong : e === "code_expired" || e === "expired" ? T.enrolExpired
        : e === "too_many" ? T.passkeyTooMany : e === "already_added" ? T.passkeyDup : e === "no_passkey_here" ? T.passkeyIpHost
        : r.status === 429 ? T.paused(Number(r.body.retryAfter) || 3) : T.passkeyAddFailed + (r.body.why ? ` [${r.body.why}]` : "");
      if (r.body.retryAfter && e.startsWith("code_")) note.textContent += " " + T.wait(r.body.retryAfter);
    } catch (_) { /* 已经回到登录页 */ } finally { add.disabled = false; }
  };
  const count = el("p", {}, T.passkeyCount(me.passkeys || 0));
  body.append(el("div", { class: "card" }, el("h3", {}, T.passkeys), count,
    passkeyHere() ? [el("p", { class: "muted" }, T.passkeyHow), el("label", {}, T.enrolCode), code, el("div", { class: "row" }, add), note]
                  : el("p", { class: "muted" }, T.passkeyIpHost)));
  body.append(el("table", {}, (me.log || []).slice().reverse().map(e => el("tr", {},
    el("td", {}, fmtTime(e.at, true)), el("td", {}, T.events[e.event] || e.event),
    el("td", { class: "muted" }, T.methods[e.method] || e.method || ""), el("td", { class: "muted" }, e.browser || ""),
    el("td", { class: "muted" }, e.source || "")))));
}

// ------------------------------------------------------------------ 手机(HH-22:网页上加手机)
async function passkeyStepup() {
  const o = await api("/api/phones/confirm/passkey/options");
  if (o.status !== 200) return o;
  const pub = o.body.publicKey;
  let cred;
  try {
    cred = await navigator.credentials.get({ publicKey: { ...pub, challenge: unb64url(pub.challenge),
      allowCredentials: (pub.allowCredentials || []).map(c => ({ ...c, id: unb64url(c.id) })) } });
  } catch (e) { return { status: 0, body: { error: "cancelled", why: e && e.name } }; }
  if (!cred) return { status: 0, body: { error: "cancelled" } };
  const r = cred.response;
  return api("/api/phones/confirm/passkey", { challengeId: o.body.challengeId, id: b64url(cred.rawId),
    clientDataJSON: b64url(r.clientDataJSON), authenticatorData: b64url(r.authenticatorData), signature: b64url(r.signature) });
}

async function getPhones() {
  const r = await fetch("/api/phones", { cache: "no-store", credentials: "same-origin" });
  if (r.status === 401) { me = null; showLogin(T.signedOut); throw new Error("signed_out"); }
  return r.json();
}

function showPhones(body) {
  const list = el("div", { class: "card" });
  const confirmBox = el("div");
  const flow = el("div");
  const note = el("p", { class: "muted" });
  let st = null, approvedName = null, codeName = null, until = 0;

  function qrBox(uri, hidden) {
    const img = el("img", { src: uri, alt: "QR", class: hidden ? "qr covered" : "qr" });
    if (!hidden) return img;
    const btn = el("button", { class: "plain" }, T.reveal);
    btn.onclick = () => { img.classList.remove("covered"); };
    document.addEventListener("visibilitychange", () => { if (document.hidden) img.classList.add("covered"); });
    return el("div", {}, img, el("div", { class: "row" }, btn, el("span", { class: "muted" }, T.hideAgain)));
  }

  function renderList() {
    list.replaceChildren(el("h3", {}, T.yourPhones), el("ul", {}, st.phones.map(p => el("li", {}, p.name, " ",
      el("span", { class: "muted" }, T.lastSeen(p.lastSeen))))));
  }

  // 输入框在重画时不能丢:只在"有没有确认"变了的时候重画
  let confirmShown = null;
  function renderConfirm() {
    const ok = st.stepupLeft > 0;
    if (ok) { confirmBox.replaceChildren(el("p", { class: "muted" }, T.confirmed(st.stepupLeft))); confirmShown = true; return; }
    if (confirmShown === false) return;
    confirmShown = false;
    const pc = el("input", { inputmode: "numeric", autocomplete: "off", maxlength: "9" });
    const wc = el("input", { autocomplete: "off", maxlength: "40" });
    const msg = el("p", { class: "warn" });
    const go = async (method, value) => {
      msg.textContent = "";
      const r = await api("/api/phones/confirm", { method, code: value });
      if (r.status === 200) { await refresh(); return; }
      msg.textContent = r.status === 429 ? T.paused(Number(r.body.retryAfter) || 3) : T.confirmFailed + (r.body.retryAfter ? " " + T.wait(r.body.retryAfter) : "");
    };
    const kids = [el("p", { class: "muted" }, T.confirmFirst),
      el("label", {}, T.phoneCode), pc, el("div", { class: "row" }, el("button", { on: { click: () => go("phone", pc.value) } }, T.confirmBtn))];
    if (st.confirmWith.writtenCode) kids.push(el("label", {}, T.writtenCode), wc,
      el("div", { class: "row" }, el("button", { class: "plain", on: { click: () => go("code", wc.value) } }, T.confirmBtn)));
    if (st.confirmWith.passkey && passkeyHere()) kids.push(el("div", { class: "row" }, el("button", { class: "plain", on: { click: async () => {
      const r = await passkeyStepup();
      if (r.status === 200) await refresh(); else msg.textContent = T.confirmFailed + (r.body.why ? ` [${r.body.why}]` : "");
    } } }, T.confirmPasskey)));
    kids.push(msg);
    confirmBox.replaceChildren(...kids);
  }

  // 申请列表也一样:只在申请的样子变了时重画(不然按钮会在点的时候被换掉)
  let reqKey = "";
  function renderFlow() {
    const left = Math.max(0, Math.round((until - Date.now()) / 1000));
    const leftEl = flow.querySelector(".left");
    if (st.ticket && !approvedName && flow.querySelector(".reqs")) {
      const reqs = st.requests.filter(r => r.state === "ready");
      const key = reqs.map(r => r.id).join(",") + "|" + (st.stepupLeft > 0);
      if (key !== reqKey) {
        reqKey = key;
        const rows = reqs.map(r => el("div", { class: "card" }, el("p", {}, T.request(r.name, r.model)),
          el("p", { class: "muted" }, T.numberHint), el("div", { class: "number" }, r.number.replace(/(\d{3})(\d{3})/, "$1 $2")),
          el("div", { class: "row" },
            el("button", { disabled: st.stepupLeft <= 0, on: { click: async () => {
              const a = await api("/api/phones/approve", { requestId: r.id });
              if (a.status === 200) { approvedName = a.body.name; await refresh(); }
              else note.textContent = a.body.error === "stepup_needed" ? T.stepupNeeded : T.confirmFailed;
            } } }, T.approve),
            el("button", { class: "plain", on: { click: async () => { await api("/api/phones/reject", { requestId: r.id }); note.textContent = T.rejected; await refresh(); } } }, T.reject))));
        flow.querySelector(".reqs").replaceChildren(...(rows.length ? rows : [el("p", { class: "muted" }, T.waitingRequests)]));
      }
      if (leftEl) leftEl.textContent = left > 0 ? T.expiresIn(left) : T.expired;
    } else if (approvedName) {
      const done = st.phones.some(p => p.name === approvedName && !p.waiting);
      flow.replaceChildren(el("p", {}, done ? T.connected(approvedName) : T.approved(approvedName)));
      if (done) approvedName = null;
    } else if (codeName && st.code) {
      if (st.code.state === "claimed") { flow.replaceChildren(el("p", {}, T.connected(codeName))); codeName = null; }
      else if (st.code.state === "expired" || left <= 0) { flow.replaceChildren(el("p", { class: "warn" }, T.expired)); codeName = null; }
      else if (leftEl) leftEl.textContent = T.expiresIn(left);
    }
  }

  async function refresh() {
    st = await getPhones();
    renderList(); renderConfirm(); renderFlow();
  }

  async function cancel() { await api("/api/phones/cancel"); approvedName = null; codeName = null; reqKey = ""; flow.replaceChildren(); await refresh(); }

  const start2 = el("button", { on: { click: async () => {
    note.textContent = ""; approvedName = null; codeName = null; reqKey = "";
    const r = await api("/api/phones/ticket");
    if (r.status !== 200) { note.textContent = r.body.error === "no_link_settings" ? T.noLink : T.confirmFailed; return; }
    until = r.body.until;
    flow.replaceChildren(el("p", { class: "muted" }, T.ask2How), qrBox(r.body.qr, false), el("p", { class: "muted left" }),
      el("div", { class: "reqs" }), el("div", { class: "row" }, el("button", { class: "plain", on: { click: cancel } }, T.cancel)));
    await refresh();
  } } }, T.ask2);
  const nameIn = el("input", { autocomplete: "off", maxlength: "40", placeholder: T.phoneName });
  const start1 = el("button", { class: "plain", on: { click: async () => {
    note.textContent = ""; approvedName = null; reqKey = "";
    const r = await api("/api/phones/code", { name: nameIn.value });
    if (r.status !== 200) { note.textContent = r.body.error === "stepup_needed" ? T.stepupNeeded : r.body.error === "no_link_settings" ? T.noLink : T.confirmFailed; return; }
    until = r.body.until; codeName = r.body.name;
    flow.replaceChildren(el("p", { class: "muted" }, T.showQr1How), qrBox(r.body.qr, true), el("p", { class: "muted left" }),
      el("div", { class: "row" }, el("button", { class: "plain", on: { click: cancel } }, T.cancel)));
    await refresh();
  } } }, T.showQr1);

  body.append(list, el("div", { class: "card" }, el("h3", {}, T.addPhone), confirmBox,
    el("div", { class: "row" }, start2), el("label", {}, T.phoneName), nameIn, el("div", { class: "row" }, start1),
    flow, note));
  refresh().catch(() => {});
  const timer = setInterval(() => {
    if (!body.isConnected) { clearInterval(timer); return; }
    refresh().catch(() => clearInterval(timer));
  }, 2000);
}

start();
