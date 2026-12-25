// AAC 网页访问(HH-15 到 HH-21)。只看和问:登录、提问、按天翻笔记、看出处、听录音、看登录记录。
// 例外(都要再确认一次):加手机;管理员改电脑的语音设置(重转引擎、开关、放宽、每天小时、实时引擎)和叫节点量速度。
// 样式只用 class 和 CSSOM(el.style.x = …):CSP 不许 style 属性。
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
  onlyAac: "出处只有 AAC 自己以前的回答,不是记录里有人说的话。",
  sources: "出处", around: "前后的原话", listen: "听这一段", noAudio: "电脑上没有这一刻的录音(手机还没传上来,或者已经删了),文字还在。",
  audioFailed: "录音放不出来,关上再点一次试试。", otherPhones: n => `同一时间另一台手机还录到 ${n} 句,这里没列出。`,
  earlier: "◀ 前一段", later: "后一段 ▶", recording: "录音", recSpan: s => `这段录音:${s}`, noEarlier: "这台手机前面没有录音了", noLater: "这台手机后面没有录音了",
  gapBefore: g => `前面隔了 ${g}`, gapAfter: g => `后面隔了 ${g}`, gapMin: m => `${m} 分钟`, gapHour: (h, m) => m ? `${h} 小时 ${m} 分钟` : `${h} 小时`, gapDay: d => `${d} 天`,
  keepPlaying: "接着放下一段", keepTitle: "这段放完,自动接着放这台手机的后一段", lastOne: "已经是最后一段了。", pressPlay: "浏览器不让自动放,按一下播放键接着听。",
  autoNow: s => `接着放下一段:${s}`, autoSkipped: (n, s) => `跳过了 ${n} 段没有声音的,接着放:${s}`,
  noAudioStop: "这段电脑上没有声音,自动接着放停在这里;后面的要按“后一段 ▶”再按播放。", noAudioLast: "这段电脑上没有声音,也是这台手机最后一段了。", idleStop: "一个小时没人动这个框,先停下了;要接着听请按“后一段 ▶”。",
  navFailed: "没拿到那一段,稍后再试。", noAudioRec: "电脑上没有这段录音的声音(手机还没传上来,或者已经删了),文字还在。", noLines: "这段录音里没有转写出来的话。",
  digest: "这天的摘要", digestTz: z => `摘要按录音时的时区(${z})分日子,和下面的笔记差几个小时。`, noNotes: "这一天没有笔记。", prev: "上个月", nextMonth: "下个月", close: "关上",
  kinds: { action: "待办", decision: "决定", person: "人物", fact: "事实" },
  events: { signin: "登录", signin_new_browser: "登录(新浏览器)", email_code_sent: "发了邮件验证码", passkey_added: "加了通行密钥", passkey_removed: "删了通行密钥", passkey_code: "手机给了确认码", phone_added: "加了手机", codes_set: "手机上换了一套抄写码", stepup: "再确认了一次", speech_policy_set: "网页上改了语音设置", signin_failed: "登录失败", code_used: "用了抄写码", paused: "试错太多,停了一会儿", signout_all: "所有浏览器登出" },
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
  // ---- 语音(计划 D)----
  speech: "语音", spTitle: "转写引擎",
  spIntro: "电脑把手机已经转出字的句子(前后放宽一点)用更准的引擎再转一遍,写在旁边;手机原来的字留着。按这台电脑上的速度排:实时率 RTF 越小越快(1 小时的音频要 RTF 小时)。",
  spReadOnly: "只有管理员能改。", spNeedAdmin: "这台电脑还没有管理员:在电脑上运行 aac speech admins add <名字> 以后,那个人在这里能改。",
  spConfirmFirst: "改语音设置、叫节点量速度以前要再确认一次(5 分钟内有效),用下面任一种。",
  spNoPolicy: "这台电脑的前门还不认识语音设置(要升级),现在只能看。",
  spNodeHw: (cpu, t, ram, g) => `${cpu || "?"} · ${t || "?"} 线程 · 内存 ${ram || "?"} GB · ${g ? "显卡 " + g : "没有显卡"}`,
  spLocal: "本机", spNoNode: "这台电脑还没有语音节点,下面只是目录里的引擎(在电脑上:aac speech nodes add-local)。",
  spNotProbed: "还没从语音节点拿到它的引擎表,稍后再看。", spBattery: "用电池中:重转和量速度停着",
  colEngine: "引擎", colSpeed: "速度(RTF)", colErr: "对话错误率", colDay: "每天转得完", colMem: "内存", colLic: "许可",
  rtfSrc: { work: "这台干活时量的", bench: "这台量速度量的", "catalog-same-cpu": "参考:同型号 CPU 上量的", "catalog-other": "参考:别的机器上量的", none: "没有数" },
  rtfWhere: (h, t) => `${h || "?"}${t ? "," + t + " 线程" : ""}`,
  lineAll: (r, b) => `100% 处理:RTF ${r}(每天 ${b} 小时能把录下的全部转完)`,
  lineSpeech: (r, sp, un) => `只转有人声的部分:RTF ${r}(人声加放宽每天 ${sp} 小时,每部手机分开算${un !== null ? ";合起来 " + un + " 小时" : ""})`,
  lineHours: (d, rec, sp, mr, ms) => `最近 ${d || 7} 天平均:每天录 ${rec} 小时(最多 ${mr ?? "?"}),人声 ${sp} 小时(最多 ${ms ?? "?"})。时间都从记录的时间戳算,没听录音。`,
  lineNone: "至少要一天的录音才画得出两条线。", lineUnavail: "两条线现在算不出来。",
  zone: { all: "全部", speech: "只转人声", partial: p => `约 ${p}%` },
  errCs: v => `中英混说 CER ${v}`, errEn: v => `英文对话 WER ${v}`, noNumber: "没有公开的数",
  states: { ok: "能用", failed: "装了但没起来", not_configured: "没装", model_missing: "模型文件不在", runtime_missing: "缺运行环境",
    needs_gpu: "要显卡,这台没有", vram_short: "显存不够", not_in_models_lock: "模型清单里没有", no_node: "没有节点", not_probed: "还不知道",
    not_verified: "没测过不落盘", unknown: "不知道" },
  installHint: "在电脑上装:见 speech/README.md", gpuBadge: "显卡", cpuBadge: "CPU",
  pinRepass: "重转用的", pinLive: "实时用的", susp: p => `可疑 ${p}%`, refRow: "参考", liveOk: "能做实时",
  measure: "量一下", measuring: "在量…", measured: r => `量完了:RTF ${r}`, measureFailed: "没量成。", onBattery: "节点在用电池,插上电源再量。",
  benchRunning: "这个节点正在量别的。",
  enabled: "打开电脑重转", pad: "句子前后放宽多少毫秒(0–3000)", hours: "每天给重转多少小时(只在插着电源时干)",
  liveEngine: "实时转写(手机等着的)用", auto: "自动", save: "保存", saved: "存好了。",
  partialConfirm: p => `这个引擎每天只转得完约 ${p}% 的人声,剩下的排队越积越多。还是选它?`,
  spErrors: { stepup_needed: "先在上面确认一次。", not_allowed: "只有管理员能改。", no_engine: "打开重转要先选一个引擎。",
    not_ready: "前门还不认识语音设置(要升级)。", save_failed: "没存上。", bad_request: "填的数不对。",
    engine_unusable: r => `这个引擎现在用不了(${r})。`, cli_only: f => `${f} 只能在电脑上用命令改。` },
  progTitle: "你的录音的重转进度", progNone: "这台电脑上没有你的归档。",
  progState: { off: "关着", running: "在转", idle: "没有要转的", paused_battery: "电脑在用电池,停着", budget: "今天的小时数用完了,明天 4 点接着",
    engine_unavailable: "选的引擎现在用不了,等它回来(不换别的引擎)", suspicious_rate: "可疑的结果太多,停下来等人看", not_running: "开着,但重转还没起来", unknown: "不知道",
    paused: "在电脑上暂停了(aac speech repass resume 接着)", error: "上一轮出错了,过一会儿再试", not_member: "重转不管你的录音(在电脑上设)",
    no_nodes: "这台电脑没有登记语音服务", speech_off: "这台电脑的语音服务关着" },
  progDays: (d, p, n) => `天:转完 ${d},转了一部分 ${p},还没转 ${n}`, progHours: (d, p) => `人声:转完 ${d} 小时,还剩 ${p} 小时`,
  progEta: n => n === 0 ? "都转完了" : `照现在的速度,这台电脑约 ${n} 天转完全家积下的(每天的小时数全家共用,新录的也算进去了)`,
  progBehind: "照现在每天的小时数追不上:每天新录的人声比这台电脑每天转得掉的还多", progToday: h => `今天这台电脑用了 ${h} 小时`,
  progNewest: d => `转完的最新一天:${d}`, progWaiting: n => `${n} 段录音的音频还没传到电脑`,
  sourcesTitle: "错误率的出处", speedHint: "条越短越快(对数刻度)。",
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
  onlyAac: "The only sources are AAC's own earlier answers, not anything said in your records.",
  sources: "Sources", around: "Around this moment", listen: "Listen", noAudio: "This computer has no audio of this moment (the phone has not uploaded it yet, or it was deleted); the text remains.",
  audioFailed: "The audio could not be played. Close this and try again.", otherPhones: n => `Another phone of yours recorded ${n} more lines at the same time; they are not listed here.`,
  earlier: "◀ Earlier", later: "Later ▶", recording: "Recording", recSpan: s => `This recording: ${s}`, noEarlier: "No earlier recording from this phone", noLater: "No later recording from this phone",
  gapBefore: g => `${g} gap before`, gapAfter: g => `${g} gap after`, gapMin: m => `${m} min`, gapHour: (h, m) => m ? `${h} h ${m} min` : `${h} h`, gapDay: d => d === 1 ? "1 day" : `${d} days`,
  keepPlaying: "Keep playing", keepTitle: "When this recording ends, play the next one from this phone", lastOne: "That was the last recording.", pressPlay: "The browser did not start it by itself; press play to go on.",
  autoNow: s => `Now playing the next recording: ${s}`, autoSkipped: (n, s) => `Skipped ${n} recording${n === 1 ? "" : "s"} without audio; now playing: ${s}`,
  noAudioStop: "This computer has no audio of this recording, so Keep playing stopped here; press Later ▶ and then play for the next one.", noAudioLast: "This computer has no audio of this recording, and it is the last one from this phone.", idleStop: "Stopped: nobody has used this window for an hour. Press Later ▶ to go on.",
  navFailed: "Could not load that recording; try again later.", noAudioRec: "This computer has no audio of this recording (the phone has not uploaded it yet, or it was deleted); the text remains.", noLines: "No transcribed lines in this recording.",
  digest: "Digest of the day", digestTz: z => `The digest counts days in the time zone of the recordings (${z}), so its day is a few hours off from the notes below.`, noNotes: "No notes on this day.", prev: "Previous month", nextMonth: "Next month", close: "Close",
  kinds: { action: "To-do", decision: "Decision", person: "Person", fact: "Fact" },
  events: { signin: "Signed in", signin_new_browser: "Signed in (new browser)", email_code_sent: "Email code sent", passkey_added: "Passkey added", passkey_removed: "Passkey removed", passkey_code: "Phone issued a confirmation code", phone_added: "Phone added", codes_set: "New written-down codes set on the phone", stepup: "Confirmed once more", speech_policy_set: "Changed speech settings on the web", signin_failed: "Failed sign-in", code_used: "Used a code", paused: "Paused after failures", signout_all: "Signed out everywhere" },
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
  // ---- speech (plan D) ----
  speech: "Speech", spTitle: "Transcription engines",
  spIntro: "The computer transcribes again, with a more accurate engine, the sentences your phones already turned into text (with a little margin before and after), and keeps the result beside the phone's text, which stays. Sorted by speed on this computer: the smaller the real-time factor (RTF), the faster (one hour of audio takes RTF hours).",
  spReadOnly: "Only an admin can change this.", spNeedAdmin: "This computer has no admin yet. After someone runs aac speech admins add <name> on the computer, that person can change this here.",
  spConfirmFirst: "Confirm once more before changing speech settings or measuring a node (valid 5 minutes), with any of these.",
  spNoPolicy: "This computer's companion does not know the speech settings yet (it needs an upgrade); you can only look.",
  spNodeHw: (cpu, t, ram, g) => `${cpu || "?"} · ${t || "?"} threads · ${ram || "?"} GB RAM · ${g ? "GPU " + g : "no GPU"}`,
  spLocal: "this computer", spNoNode: "This computer has no speech node yet; these are the engines in the catalogue (on the computer: aac speech nodes add-local).",
  spNotProbed: "The engine list has not come from the speech node yet. Look again shortly.", spBattery: "On battery: re-transcription and measuring are paused",
  colEngine: "Engine", colSpeed: "Speed (RTF)", colErr: "Conversation error", colDay: "Done per day", colMem: "Memory", colLic: "Licence",
  rtfSrc: { work: "measured here while working", bench: "measured here by a speed test", "catalog-same-cpu": "reference: same CPU model", "catalog-other": "reference: another machine", none: "no number" },
  rtfWhere: (h, t) => `${h || "?"}${t ? ", " + t + " threads" : ""}`,
  lineAll: (r, b) => `100% processing: RTF ${r} (${b} hours a day transcribe everything recorded)`,
  lineSpeech: (r, sp, un) => `Speech only: RTF ${r} (speech plus margin ${sp} h a day, each phone counted separately${un !== null ? "; combined " + un + " h" : ""})`,
  lineHours: (d, rec, sp, mr, ms) => `Average of the last ${d || 7} days: ${rec} h recorded a day (max ${mr ?? "?"}), ${sp} h of speech (max ${ms ?? "?"}). Computed from record timestamps only; no audio was listened to.`,
  lineNone: "At least one day of recordings is needed to draw the two lines.", lineUnavail: "The two lines cannot be computed right now.",
  zone: { all: "everything", speech: "speech only", partial: p => `about ${p}%` },
  errCs: v => `code-switching CER ${v}`, errEn: v => `English conversation WER ${v}`, noNumber: "no published number",
  states: { ok: "ready", failed: "installed but not running", not_configured: "not installed", model_missing: "model files missing", runtime_missing: "runtime missing",
    needs_gpu: "needs a GPU; this computer has none", vram_short: "not enough GPU memory", not_in_models_lock: "not in the model list", no_node: "no node", not_probed: "not known yet",
    not_verified: "not checked for disk writes", unknown: "unknown" },
  installHint: "To install on the computer: see speech/README.md", gpuBadge: "GPU", cpuBadge: "CPU",
  pinRepass: "used for re-transcription", pinLive: "used for live", susp: p => `suspicious ${p}%`, refRow: "reference", liveOk: "can do live",
  measure: "Measure", measuring: "Measuring…", measured: r => `Done: RTF ${r}`, measureFailed: "Measuring failed.", onBattery: "The node is on battery. Plug it in and measure again.",
  benchRunning: "This node is measuring something else.",
  enabled: "Re-transcribe on the computer", pad: "Margin before and after each sentence, in ms (0–3000)", hours: "Hours a day for re-transcription (only on mains power)",
  liveEngine: "Live transcription (the phone waits) uses", auto: "automatic", save: "Save", saved: "Saved.",
  partialConfirm: p => `This engine gets through only about ${p}% of each day's speech; the rest piles up. Choose it anyway?`,
  spErrors: { stepup_needed: "Confirm above first.", not_allowed: "Only an admin can change this.", no_engine: "Pick an engine before switching re-transcription on.",
    not_ready: "The companion does not know the speech settings yet (it needs an upgrade).", save_failed: "Not saved.", bad_request: "A number is out of range.",
    engine_unusable: r => `This engine cannot be used right now (${r}).`, cli_only: f => `${f} can only be changed with a command on the computer.` },
  progTitle: "Re-transcription of your recordings", progNone: "This computer keeps no archive for you.",
  progState: { off: "off", running: "running", idle: "nothing to do", paused_battery: "paused: the computer is on battery", budget: "today's hours are used up; continues tomorrow at 04:00",
    engine_unavailable: "the chosen engine is not available; waiting (no other engine is used)", suspicious_rate: "too many suspicious results; paused until someone looks", not_running: "on, but not started yet", unknown: "unknown",
    paused: "paused on the computer (aac speech repass resume continues)", error: "the last round failed; trying again shortly", not_member: "re-transcription does not cover your recordings (set on the computer)",
    no_nodes: "no speech service is registered on this computer", speech_off: "the speech service is off on this computer" },
  progDays: (d, p, n) => `Days: ${d} done, ${p} partly, ${n} to do`, progHours: (d, p) => `Speech: ${d} h done, ${p} h to do`,
  progEta: n => n === 0 ? "All done" : `At this speed the computer needs about ${n} days to clear the household's backlog (the daily hours are shared, new recordings included)`,
  progBehind: "Cannot catch up at this daily budget: more new speech arrives each day than the computer can process", progToday: h => `This computer used ${h} h today`,
  progNewest: d => `Newest day done: ${d}`, progWaiting: n => `${n} recordings still waiting for their audio`,
  sourcesTitle: "Where the error rates come from", speedHint: "Shorter bar = faster (log scale).",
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

// 时间按记录的时区显示(和回答里、手机上一致),不按这台浏览器的时区;withSec:带秒(前后原话里一句接一句,只到分钟分不出先后)
function fmtTime(ms, withDay, withSec) {
  const parts = {};
  for (const x of new Intl.DateTimeFormat("en-GB", { timeZone: (me && me.tz) || undefined, month: "2-digit", day: "2-digit",
    hour: "2-digit", minute: "2-digit", second: "2-digit", hourCycle: "h23" }).formatToParts(new Date(ms))) parts[x.type] = x.value;
  return (withDay ? `${parts.month}-${parts.day} ` : "") + `${parts.hour}:${parts.minute}` + (withSec ? `:${parts.second}` : "");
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
  const tabs = [["ask", T.ask], ["notes", T.notes], ["phones", T.phones], ["speech", T.speech], ["signins", T.signins]];
  const nav = el("nav", {}, tabs.map(([k, label]) => el("button", { class: k === tab ? "on" : "", on: { click: () => showMain(k) } }, label)));
  const body = el("div");
  app.replaceChildren(head, me.codesLeft <= 2 ? el("p", { class: "warn" }, T.codesLow) : "", nav, body);
  // 没有归档时只是提问和笔记没东西;登录记录(和加通行密钥)、手机、语音的引擎表照样能用
  if (!me.hasArchive && tab !== "signins" && tab !== "phones" && tab !== "speech") { body.append(el("p", { class: "muted" }, T.noArchive)); return; }
  if (tab === "ask") showAsk(body);
  else if (tab === "phones") showPhones(body);
  else if (tab === "speech") showSpeech(body).catch(() => {});
  else if (tab === "notes") showNotes(body, new Date().toISOString().slice(0, 7));
  else showSignins(body);
}

function renderAnswer(t) {
  const byHandle = new Map(t.citations.map(c => [c.handle, c]));
  const out = el("div", { class: "a" });
  // u:括号里最多 80 个字按"字"数(和电脑、手机一样),不按 UTF-16 的码元数
  const re = /[\[【]([^\]】]{1,80})[\]】]/gu;
  let last = 0, m;
  while ((m = re.exec(t.answer)) !== null) {
    out.append(t.answer.slice(last, m.index));
    // 出处编号:种类字母 S I N D A(A = AAC 自己以前的回答)加数字,和电脑的 cited_handles、手机的 AskEngine.HANDLE 一样
    // 前后不能紧挨着英文字母或数字(挨着汉字、标点可以),数字只认半角。不用 (?<!…):旧一点的 Safari 不认
    const handles = [];
    const hre = /(?:^|[^A-Z0-9])([SINDA][0-9]{1,5})(?![A-Z0-9])/g;
    let hm;
    while ((hm = hre.exec(m[1].toUpperCase())) !== null) handles.push(hm[1]);
    if (!handles.length) out.append(m[0]);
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
    t.onlyAacSources ? el("p", { class: "muted warn" }, T.onlyAac) : "",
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
    d.digest ? el("div", { class: "card" }, el("h3", {}, T.digest),
      d.digestTz ? el("p", { class: "muted" }, T.digestTz(d.digestTz)) : "", el("div", { class: "digest" }, d.digest)) : "",
    d.notes.length ? d.notes.map(n => el("div", { class: "card" },
      el("h3", {}, el("span", { class: "muted" }, `${fmtTime(n.startMs)}–${fmtTime(n.endMs)} `), n.title),
      el("p", {}, n.summary),
      n.items.map(i => el("div", { class: "item" },
        el("span", { class: "t", on: { click: () => openAround(i.atMs || n.startMs, i.text) } }, fmtTime(i.atMs || n.startMs)), " ",
        el("strong", {}, `${T.kinds[i.kind] || i.kind}`), ":", i.done ? el("s", {}, i.text) : i.text,
        i.owner ? el("span", { class: "muted" }, ` · ${i.owner}`) : "", i.due ? el("span", { class: "muted" }, ` · ${i.due}`) : "")))) : el("p", { class: "muted" }, T.noNotes)).childNodes);
}

// 录音的起止:同一天只写一次日期;长度为 0 的只写开头
function fmtSpan(a, b) {
  const x = fmtTime(a, true, true), y = fmtTime(b, true, true);
  return b <= a ? x : x + "–" + (y.slice(0, 5) === x.slice(0, 5) ? y.slice(6) : y);
}

function fmtGap(ms) {
  const m = Math.round(ms / 60_000);
  if (m < 120) return T.gapMin(m);
  if (m < 48 * 60) return T.gapHour(Math.floor(m / 60), m % 60);
  return T.gapDay(Math.round(m / 1440));
}

// 出处框"接着放下一段"开不开:每个浏览器记自己的(localStorage);存不了、读不了(隐私模式、关了存储)就当默认的"开"
const KEEP_KEY = "aac.keepPlaying";
function keepPlayingOn() { try { return localStorage.getItem(KEEP_KEY) !== "0"; } catch (_) { return true; } }
function setKeepPlaying(on) { try { localStorage.setItem(KEEP_KEY, on ? "1" : "0"); } catch (_) { /* 记不住:这个框里照样管用 */ } }
const KEEP_IDLE_MS = 60 * 60_000;    // 框里一个小时没人动(点、按键、摸、滚),放完这段就不再自动接(免得一屋子放一整天)
const KEEP_SKIP_MAX = 3;             // 自动接时连着跳过几段没声音的录音,再多就停下说一声

// 预取后一段(勾着"接着放下一段"时,这段在放的时候在后台把后一段整段拿进这个框的内存,放完马上接上)。
// 什么时候开始拿按这个浏览器到电脑的线路量出来的快慢定,不写死哪里的线路。尽量晚拿(剩下的放的时间刚够下完、再留余量):
// 用的人听一会儿就关的话(用手机流量的人常这样)后一段不白下
const PRE_SAFETY = 2, PRE_MARGIN_S = 10;   // needed:估的下载时间乘 2 再加 10 秒;剩下的放的时间不到 needed 就开始拿
const PRE_FORCE_AHEAD_S = 10;        // 这段还没整段下完时提前拿:这段前面至少还要缓冲着 10 秒(不能把正在放的饿断)
const PRE_SHARE_RATIO = 2.5;         // 线路比录音的码率快 2.5 倍以上才跟这段的下载一起下(各分一半还比码率快);不然等这段整段下完
const PRE_FIT = 1.2;                 // 开始时估的下载时间乘 1.2 还放得进剩下的时间才下整段录音,下不完就只拿样子(不白下)
const PRE_WAIT_MS = 1500;            // 放完时后一段只差这么点就等它下完(否则不等,边下边放)
const PRE_SLOW_RATIO = 1.5;          // 线路比录音的码率快不到 1.5 倍:保证不了连着放(记下来;一放起来就只拿后一段的样子,不下录音)
const TYPICAL_MEDIA_BPS = 9000;      // 不知道录音多大时按每秒 9 KB 估(手机的 Opus 录音大约这么大;只是录音的大小,不是线路)
// 线路:来回一趟多久(latMs)、每秒下多少字节(bps)。第一回从这个页面第一次听录音时量(Resource Timing,
// 量不到就看浏览器缓冲涨得多快),之后每次预取都拿自己下载的快慢再更新(EWMA)。只在这个标签页的内存里。
// 一次都没量到才用这个保守的默认值。from:最近一次的数是怎么来的;last:最近一次为什么开始预取(只是数,没有内容)
const LINK = { latMs: 500, bps: 50_000, from: "default", n: 0, mediaBps: 0, tooSlow: false, first: null, last: null };
// low:这个数只是线路的下限(跟这段的下载抢着线路时量的,只拿到一部分):只用来往上调,不往下拉
function linkSample(latMs, bps, from, low = false) {
  if (!(bps > 0) || !isFinite(bps)) return;
  if (low && LINK.n && bps <= LINK.bps) return;
  const a = LINK.n ? 0.5 : 1;          // 第一回直接用量到的,以后新旧各一半
  if (latMs > 0 && isFinite(latMs)) LINK.latMs = Math.round(a * latMs + (1 - a) * LINK.latMs);
  LINK.bps = Math.round(a * bps + (1 - a) * LINK.bps);
  LINK.from = from; LINK.n++;
  if (LINK.n === 1) LINK.first = { latMs: LINK.latMs, bps: LINK.bps, from };
}
// 量到的线路(一份拷贝;只有数,没有录音的内容):给自动测试读
function linkInfo() { return JSON.parse(JSON.stringify(LINK)); }

// 出处框:那一刻前后的原话和录音。"前一段 / 后一段"在同一个框里换成同一台手机紧挨着的录音(不叠新框),
// 点一句(在开着的这段录音里的)就从那句开始放;勾着"接着放下一段"时,这段放完自己换成后一段、从头放
async function openAround(atMs, hint) {
  const r = await api("/api/around", { atMs });
  const dlg = el("dialog");
  let view = null, rec = null, closed = false, first = true, place = null;
  // 在路上的那次换段:"click"(点的)/ "auto"(放完自动接的)/ "";seq 认最新的那次,晚回来的旧回答扔掉
  let pending = "", seq = 0;
  let lastTouch = performance.now();           // 框里最后一次有人动的时候
  // 线路还没量过:清掉旧的 Resource Timing 记录,让第一次听录音的那几条放得下(这个页面别处不用它)
  if (!LINK.n && performance.clearResourceTimings) performance.clearResourceTimings();
  // 整个框只用这一个播放器,换段只换来源:iPhone / iPad(WebKit)只让点过播放的那个播放器以后自己接着放,
  // 每段新建一个的话自动接的每次都会被拦下。rec:现在装着的那段(没声音的时候是 null)
  const p = el("audio", { controls: true, preload: "metadata" });
  const failed = el("p", { class: "muted", hidden: true }, T.audioFailed);
  const playerBox = el("div", {}, el("div", { class: "muted" }, T.listen), p, failed);
  const noAudioP = el("p", { class: "muted" });
  // 停掉现在的录音、拿掉来源(不然关了、换了还在后台下、在响);这段是内存里的整段(blob:)就一起放掉
  const stop = () => {
    const old = rec;
    rec = null; p.pause(); if (p.hasAttribute("src")) { p.removeAttribute("src"); p.load(); }
    if (old && old.blob) URL.revokeObjectURL(old.blob);
  };
  // 预取(勾着"接着放下一段"、这段在放的时候):在后台先拿后一段的样子(/api/around),没声音的接着往后找
  // (最多跳 KEEP_SKIP_MAX 段,跟自动接一样),再把要放的那段整段录音拿进这个框的内存(blob: 地址;不进缓存、不存到本地)。
  // 同一时间只拿一个、只拿后面一段(加上中间跳过的)。pre:{ base(为哪段拿的,rec), view(为哪个样子拿的),
  // views(后面一段段的样子,最后一个是要放的), walked(样子拿齐了), done(整段下完了), url(下完的 blob: 地址),
  // ac(叫停用), got / total / tHead(下了多少、一共多少、头回来的时候), waiter(放完时在等它的), waited }
  let pre = null;
  // 叫停没下完的那次(按已经下的量一下线路,下得够多才算;跟这段的下载一起下的只往上调)
  const partialSample = x => {
    if (!x.done && x.tHead && x.got >= 65536) linkSample(0, x.got * 1000 / Math.max(50, performance.now() - x.tHead), "partial", x.shared);
  };
  // 不是后一段了(换段、关框、取消勾、一小时没人动):马上叫停、放掉内存
  const dropPre = () => {
    const x = pre;
    if (!x) return;
    pre = null; x.ac.abort(); partialSample(x);
    if (x.url) URL.revokeObjectURL(x.url);
    if (x.waiter) x.waiter();
  };
  const head = el("div"), top = el("div", {}, head), bottom = el("div");   // 按钮那一行不跟着换(换了焦点会丢,键盘用的人接不着按)
  const earlier = el("button", { class: "plain", on: { click: () => go("prev") } }, T.earlier);
  const later = el("button", { class: "plain", on: { click: () => go("next") } }, T.later);
  const gapBefore = el("span", { class: "muted gap" }), gapAfter = el("span", { class: "muted gap" });
  const navFailed = el("p", { class: "warn", hidden: true }, T.navFailed);
  const closeBtn = el("button", { on: { click: () => dlg.close() } }, T.close);
  const navRow = el("div", { class: "row aroundnav" }, earlier, gapBefore, el("span", { class: "spacer" }), gapAfter, later);
  // 在路上的自动接不要了(用的人自己动了:取消勾、又放起刚放完的那段);晚回来的回答按 seq 扔掉
  const dropAuto = () => { if (pending === "auto") { seq++; pending = ""; } };
  // 接着放下一段:勾子跟按钮一样不跟着换;旁边一句短话(换到哪段了、到头了、浏览器没让自动放……)。
  // 这句一直在页面上、没话时是空的:先藏着再一下子露出来的话,读屏常常不念
  // 取消勾:在路上的自动接、预取都不要了(再勾上这段还能再拿一次);放着的时候勾上:按规矩开始预取
  const keepBox = el("input", { type: "checkbox", on: { change: () => {
    setKeepPlaying(keepBox.checked); clearNote();
    if (!keepBox.checked) { dropAuto(); dropPre(); if (rec) rec.preDone = false; } else considerPre();
  } } });
  keepBox.checked = keepPlayingOn();
  const autoNote = el("span", { class: "muted autonote", role: "status" });
  const keepRow = el("div", { class: "row keeprow" }, el("label", { class: "check", title: T.keepTitle }, keepBox, " ", T.keepPlaying), autoNote);
  let noteKind = "";
  const say = (text, kind) => { autoNote.textContent = text; noteKind = kind; };
  const clearNote = () => { autoNote.textContent = ""; noteKind = ""; };

  // 播放器的事件只挂一次,都对着现在的 rec
  p.addEventListener("loadedmetadata", () => {
    if (!rec) return;
    rec.meas.metaAt = performance.now();
    p.currentTime = rec.wanted !== null ? rec.wanted : rec.startAt;
  });
  // 放不出来要说出来:登出了(401)就回登录页,别的情况在框里说一句(原来什么都不显示,看着就是 0:00)。
  // 关了的、没装录音的时候的错不算(换来源时浏览器会丢掉旧来源还没报的事件);每段只查一次
  p.addEventListener("error", async () => {
    const my = rec;
    if (closed || !my || my.errored) return;
    my.errored = true;
    failed.hidden = false;
    try {
      const g = await fetch(my.src, { headers: { Range: "bytes=0-0" }, credentials: "same-origin", cache: "no-store" });
      if (g.status === 401) { dlg.close(); me = null; showLogin(T.signedOut); }
    } catch (_) { /* 网络断了:就是上面那句 */ }
  });
  p.addEventListener("play", () => {
    if (noteKind === "press" || noteKind === "last" || noteKind === "idle") clearNote();
    dropAuto();                                // 自动接的回答还没回来,用的人又放起这段(重听最后一句):听他的
    if (rec && !rec.meas.playAt) rec.meas.playAt = performance.now();
  });
  // 浏览器自己停下不下了(够了、或者等人按播放):这一段空着的时间不算下载的时间
  p.addEventListener("suspend", () => { if (rec) rec.meas.susp = true; });
  // 放完了:勾着就换成后一段(跟点"后一段"走同一条路,预取好了就不等网络);没有后一段、或者一个小时没人动,就停下说一声。
  // 暂停不算放完
  p.addEventListener("ended", () => {
    if (closed || !rec || !keepBox.checked) return;
    if (!view.next) say(T.lastOne, "last");
    else if (performance.now() - lastTouch > KEEP_IDLE_MS) { dropPre(); say(T.idleStop, "idle"); }
    else go("next", true);
  });
  // 放起来了、在放、又下了一些:看看该不该开始预取后一段(第一回还顺便量线路)
  p.addEventListener("playing", () => { if (rec && !rec.playingAt) rec.playingAt = performance.now(); considerPre(); });
  p.addEventListener("progress", () => { if (rec) { watchBuffer(rec); considerPre(); } });
  p.addEventListener("timeupdate", () => { if (rec && rec.tick) rec.tick(rec.cap.startMs + p.currentTime * 1000); considerPre(); });

  // 浏览器缓冲着的总秒数(几块加起来)
  const bufferedSum = () => { let s = 0; for (let i = 0; i < p.buffered.length; i++) s += p.buffered.end(i) - p.buffered.start(i); return s; };
  // 第一回量线路的后备办法:从设好来源起,缓冲着的总秒数涨得多快(Firefox 打开框、跳到那一刻时不等按播放就下了大半段)。
  // 只加"在下"的时间:两次涨之间浏览器说过停下(suspend:够了、或者等人按播放)、或者暂停着隔了一秒多,那一段不算
  // (从下一次涨重新算起),框开着没人按播放的时间就不会算成在下;中间等回答、网络卡一下都算进去,只会偏慢(保守)
  function watchBuffer(my) {
    const m = my.meas;
    if (LINK.n || my.blob || m.done || !m.last) return;
    const s = bufferedSum(), t = performance.now();
    if (s <= m.last.s + 0.01) return;
    if (!m.susp && !(p.paused && t - m.last.t > 1000)) { m.actS += s - m.last.s; m.actMs += t - m.last.t; }
    m.last = { t, s }; m.susp = false;
  }
  // 这段录音一共多少字节(把缓冲的秒数换成字节用):只要一个字节,看 Content-Range 里的总长;顺便量一次来回。
  // 拿不到(登出了、断网)不说话,按常见的码率估;放不出来的事由 error 那边管
  async function probeSize(my) {
    my.meas.probe = "wait";
    try {
      const t = performance.now();
      const g = await fetch(my.src, { headers: { Range: "bytes=0-0" }, credentials: "same-origin", cache: "no-store" });
      my.meas.probeMs = performance.now() - t;
      const m = /\/(\d+)\s*$/.exec(g.headers.get("Content-Range") || "");
      if (g.status === 206 && m) my.size = Number(m[1]);
      await g.arrayBuffer();
    } catch (_) { /* 按常见的码率估 */ }
    my.meas.probe = "done";
  }
  // 第一回量线路:就用这个页面第一次听的这段录音。先看 Resource Timing(这段的几次分段请求:
  // responseStart − requestStart 是来回一趟,字节数 / (responseEnd − responseStart) 是下载速度;
  // transferSize 是 0 的是缓存或者看不到,不算;按播放以前就开始回答的请求中间可能停着等人按,只拿来量来回,不算速度);
  // 量不到速度(Firefox 播放器的请求常常这样)就看缓冲涨得多快(在下的时候至少涨了 64 KB、在下的时间够 1 秒,
  // 或者已经下完 / 浏览器停下不下了)。来回一趟量不到就用"小请求的回答时间",再不行用"设好来源到读出长度"
  function measureFirst(my, dur) {
    const m = my.meas;
    if (m.done || m.probe === "wait") return;
    const lats = [];
    let bytes = 0, ms = 0;
    try {
      for (const e of performance.getEntriesByName(new URL(my.src, location.href).href)) {
        if (!e.transferSize) continue;
        if (e.requestStart > 0 && e.responseStart > e.requestStart) lats.push(e.responseStart - e.requestStart);
        if (m.playAt && e.responseStart >= m.playAt - 50 && e.encodedBodySize >= 65536 && e.responseEnd - e.responseStart >= 100) {
          bytes += e.encodedBodySize; ms += e.responseEnd - e.responseStart;
        }
      }
    } catch (_) { /* 没有 Resource Timing:用后备的 */ }
    const lat = lats.length ? lats.reduce((a, b) => a + b) / lats.length : m.probeMs || (m.metaAt && m.srcAt ? m.metaAt - m.srcAt : 0);
    let bps = ms ? bytes * 1000 / ms : 0, from = "rt";
    if (!bps) {
      const B = my.size ? my.size / dur : TYPICAL_MEDIA_BPS;
      if (m.actS * B < 65536) return;
      const full = bufferedSum() >= dur - 0.5;
      if (m.actMs < 1000 && !full && !m.susp && performance.now() - m.last.t < 1000) return;
      bps = m.actS * B * 1000 / Math.max(300, m.actMs);
      from = "buffered";
    }
    m.done = true;
    linkSample(lat, bps, from);
  }
  // 该不该开始预取后一段。dl:按量到的线路,把这段还没下的和后一段(不知道多大就当跟这段一样大)下完要多久;
  // needed = dl 乘 2 再加 10 秒。剩下的放的时间不到 needed 才开始(尽量晚:听一会儿就关的话后一段不白下):
  //   force:这段整段下完了;或者线路比码率快 2.5 倍以上、这段前面还缓冲着 10 秒(两个各分一半也都比码率快,这段不会卡);
  //         线路没那么快就等这段整段下完再拿(一起下的话这段自己会卡)。
  //   开始时 dl 乘 1.2 已经放不进剩下的时间(下不完)、或者浏览器开着省流量:只拿后一段的样子,不下录音(下了也白下)。
  //   slow:线路比录音的码率快不到 1.5 倍,保证不了连着放:记下来,一放起来就只拿样子(放完时少问一趟),不下录音
  function considerPre() {
    const my = rec;
    if (closed || !my) return;
    const dur = p.duration;
    if (!(dur > 0) || !isFinite(dur)) return;
    // 第一回量线路不管勾没勾都量(勾上的那一刻就有数可用)
    if (!LINK.n && !my.blob) {
      if (!my.meas.probe) probeSize(my);
      measureFirst(my, dur);
    }
    if (!keepBox.checked || pre || my.preDone || !view || !view.next || p.paused || !my.playingAt) return;
    if (performance.now() - lastTouch > KEEP_IDLE_MS) return;
    const B = my.size ? my.size / dur : LINK.mediaBps || TYPICAL_MEDIA_BPS;     // 这段录音每秒多少字节
    const t = p.currentTime, remaining = dur - t;
    // 线路还没量出来(这段刚开始下、那一个字节的请求还没回来):等量出来再定;快放完了还量不出来才用保守的默认值
    if (!LINK.n && !my.blob && remaining > PRE_MARGIN_S) return;
    let ahead = 0;
    for (let i = 0; i < p.buffered.length; i++) if (p.buffered.start(i) <= t + 0.5 && t <= p.buffered.end(i)) ahead = p.buffered.end(i) - t;
    const full = !!my.blob || ahead >= remaining - 0.5 || bufferedSum() >= dur - 0.5;   // 放到头要的都在了
    const rest = full ? 0 : Math.max(0, remaining - ahead) * B;
    const dl = 3 * LINK.latMs / 1000 + (rest + (my.size || dur * B)) / LINK.bps;
    const needed = dl * PRE_SAFETY + PRE_MARGIN_S;
    const slow = LINK.n > 0 && LINK.bps < PRE_SLOW_RATIO * B;
    LINK.tooSlow = slow;
    const share = LINK.n > 0 && LINK.bps >= PRE_SHARE_RATIO * B;   // 还没量过的线路不跟这段抢(默认值不可靠)
    const why = slow ? "slow"
      : remaining <= needed && (full || (share && ahead >= PRE_FORCE_AHEAD_S)) ? "force" : "";
    if (!why) return;
    const saveData = !!(navigator.connection && navigator.connection.saveData);
    const audio = !slow && !saveData && dl * PRE_FIT <= remaining;
    LINK.last = { why, audio, shared: !full, atS: Math.round(t * 10) / 10, playedMs: Math.round(performance.now() - my.playingAt),
                  remainingS: Math.round(remaining), neededS: Math.round(needed), dlS: Math.round(dl), latMs: LINK.latMs, bps: LINK.bps };
    prefetch(my, audio, !full);
  }

  // 在后台拿后一段。拿不到(登出了、没有了、断网、叫停了)都不说话、不重试,也不回登录页:放完时照平常的路走
  // (登出了那边会回登录页,没有了那边会说放不出来)。每段录音只拿一次。audio:要不要下整段录音(不要就只拿样子);
  // shared:这段自己还在下(跟它抢着线路,量出来的只是下限)
  async function prefetch(base, audio, shared) {
    const x = { base, view, views: [], walked: false, done: false, url: "", ac: new AbortController(), got: 0, total: 0, tHead: 0,
                waiter: null, waited: false, shared };
    pre = x; base.preDone = true;
    const mine = () => pre === x && !closed;   // 还是不是现在的后一段(换段、关框、取消勾都会换掉)
    const opts = { credentials: "same-origin", cache: "no-store", signal: x.ac.signal, priority: "low" };
    try {
      let v = view, lat = 0;
      for (;;) {
        const t = performance.now();
        const r = await fetch("/api/around", { ...opts, method: "POST", headers: { "Content-Type": "application/json", "X-AAC": "1" },
          body: JSON.stringify(v.capture ? { captureId: v.capture.id, dir: "next" } : { atMs, phone: v.phone, dir: "next" }) });
        if (!lat) lat = performance.now() - t;   // 电脑查后一段只要一两毫秒:这就是来回一趟
        const b = r.status === 200 ? await r.json() : null;
        if (!mine()) return;
        if (!b || !Array.isArray(b.sentences)) throw new Error("around");
        x.views.push(b);
        if (b.audio || !b.next || x.views.length > KEEP_SKIP_MAX) break;
        v = b;
      }
      x.walked = true;
      const last = x.views[x.views.length - 1];
      if (last.audio && audio) {
        const r = await fetch(`/api/audio/${encodeURIComponent(last.audio.capture)}`, opts);
        if (r.status !== 200 || !r.body) throw new Error("audio");
        x.tHead = performance.now();
        x.total = Number(r.headers.get("Content-Length")) || 0;
        const reader = r.body.getReader(), parts = [];
        for (;;) {
          const { done, value } = await reader.read();
          if (!mine()) return;
          if (done) break;
          parts.push(value); x.got += value.byteLength;
        }
        // 这次下载量一下线路(跟这段的下载抢着时只是下限,只往上调);也记下录音每秒多少字节
        linkSample(lat, x.got * 1000 / Math.max(50, performance.now() - x.tHead), "prefetch", x.shared);
        const c = last.capture, d = c ? (c.endMs - c.startMs) / 1000 : 0;
        if (d > 0) LINK.mediaBps = x.got / d;
        x.url = URL.createObjectURL(new Blob(parts, { type: r.headers.get("Content-Type") || "audio/ogg" }));
      }
      x.done = true;
    } catch (_) {
      if (pre !== x) return;                     // 是叫停的(或者已经不要了):dropPre 管了
      pre = null; x.ac.abort();
    }
    if (x.waiter) x.waiter();
  }
  // 预取的整段只差一点(按这次下载到现在的速度,剩下的不到 1.5 秒)
  const almostDone = x => {
    if (x.waited || x.done || !x.tHead || !x.total || !x.got) return false;
    return (x.total - x.got) * Math.max(1, performance.now() - x.tHead) / x.got < PRE_WAIT_MS;
  };

  // blob:预取好的这段整段录音(blob: 地址),有就从内存放、不用再下;size:它多大。
  // rec.src 一直是真的地址(放不出来时拿它问电脑是不是登出了)
  function render(v, blob = "", size = 0) {
    dropPre();                                 // 换了样子:为上一段拿的后一段不算数了(拿走的那个已经不在 pre 上)
    stop();
    view = v;
    const a = v.audio, cap = v.capture;
    const src = a ? `/api/audio/${encodeURIComponent(a.capture)}` : "";
    failed.hidden = true;
    // wanted:还没读出长度时点了一句,读出来以后跳过去;preload metadata:一打开就读出长度并跳到那一刻。
    // playingAt:第一次放起来的时候;preDone:这段已经预取过(拿到没拿到都不再拿);meas:第一回量线路用的
    const my = src ? { src, blob, size: blob ? size : 0, cap, wanted: null, startAt: first ? Math.max(0, a.offsetS - 3) : 0, errored: false,
                       tick: null, playingAt: 0, preDone: false,
                       meas: { srcAt: 0, metaAt: 0, playAt: 0, last: null, susp: false, actS: 0, actMs: 0, probe: "", probeMs: 0, done: false } } : null;
    if (!my && blob) URL.revokeObjectURL(blob);
    const seek = s => {
      if (rec !== my) return;
      const t = Math.max(0, (s.startMs - cap.startMs) / 1000 - 1);
      if (p.readyState >= 1) p.currentTime = t; else my.wanted = t;
      p.play().catch(() => { /* 放不了:上面的 error 会说 */ });
    };
    // 电脑说引的是哪句就加粗那句;列表里没有那句(老的电脑、或者没给)就按时间差 1.5 秒内、或者文字一样来认(只在刚打开时)
    const sents = v.sentences || [];
    const cited = v.cited && sents.some(s => s.ref === v.cited) ? v.cited : null;
    const live = [];                           // 这段录音里的话(能对上播放位置的)
    const rows = sents.map(s => {
      const hit = cited ? s.ref === cited : first && (Math.abs(s.startMs - atMs) < 1500 || (hint && s.text === hint));
      // 在开着的这段录音里的话点了能从那句放;前后多列的(别的录音里的)淡一点
      const inRec = !!(my && cap && s.ref.slice(0, s.ref.lastIndexOf(":")) === a.capture);
      const cls = "sent" + (hit ? " hit" : "") + (my && cap ? (inRec ? " seek" : " ctx") : "");
      const attrs = { class: cls };
      if (inRec) Object.assign(attrs, { tabindex: "0", role: "button", on: {
        click: () => seek(s), keydown: e => { if (e.key === "Enter" || e.key === " ") { e.preventDefault(); seek(s); } } } });
      const row = el("div", attrs, el("span", { class: "t" }, fmtTime(s.startMs, false, true)), s.text);
      if (inRec) live.push({ row, s });
      return row;
    });
    const title = first ? `${T.around} · ${fmtTime(atMs, true)}` : cap ? `${T.recording} · ${fmtSpan(cap.startMs, cap.endMs)}` : T.recording;
    const box = el("div", { class: "sents" }, rows.length || first ? rows : el("p", { class: "muted" }, T.noLines));
    place = row => { box.scrollTop = row.offsetTop - (box.clientHeight - row.offsetHeight) / 2; };
    if (my && live.length) ({ tick: my.tick, place } = follow(box, live));
    const h2 = el("h2", { tabindex: "-1" }, title);
    head.replaceChildren(h2, first && cap ? el("p", { class: "muted" }, T.recSpan(fmtSpan(cap.startMs, cap.endMs))) : "");
    // 播放器有声音时一直留在原处(焦点在它上面的话换段也不丢);没声音的这段把它拿下来,换上一句说明
    if (my) { noAudioP.remove(); if (playerBox.parentNode !== top) top.append(playerBox); }
    else { playerBox.remove(); noAudioP.textContent = first ? T.noAudio : T.noAudioRec; if (noAudioP.parentNode !== top) top.append(noAudioP); }
    bottom.replaceChildren(v.otherPhones ? el("p", { class: "muted" }, T.otherPhones(v.otherPhones)) : "", box);
    if (my) { rec = my; p.src = blob || src; my.meas.srcAt = performance.now(); my.meas.last = { t: my.meas.srcAt, s: 0 }; }
    // 前一段 / 后一段:没有就灰掉;中间隔了一分钟以上就说隔了多久
    earlier.disabled = !v.prev; later.disabled = !v.next;
    earlier.title = v.prev ? fmtSpan(v.prev.startMs, v.prev.endMs) : T.noEarlier;
    later.title = v.next ? fmtSpan(v.next.startMs, v.next.endMs) : T.noLater;
    const gb = v.prev && cap ? cap.startMs - v.prev.endMs : 0, ga = v.next && cap ? v.next.startMs - cap.endMs : 0;
    gapBefore.textContent = gb >= 60_000 ? T.gapBefore(fmtGap(gb)) : "";
    gapAfter.textContent = ga >= 60_000 ? T.gapAfter(fmtGap(ga)) : "";
    return { rows, h2 };
  }

  // 正在放的那句加亮(aria-current),出了列表的可见范围就滚回中间。只在换句时动 class、量位置;
  // 两句之间不到 2 秒的空当上一句接着亮着(不一闪一闪)。用的人自己滚了、摸了、点了列表,5 秒内不自动滚(不跟人抢)。
  // place:框自己滚(刚打开时滚到引的那句)也走这里,记下 scrollTop,不当成人滚的
  function follow(box, live) {
    let cur = null, holdUntil = 0, setTop = -1;
    const hold = () => { holdUntil = performance.now() + 5000; };
    for (const ev of ["wheel", "touchstart", "pointerdown", "keydown"]) box.addEventListener(ev, hold, { passive: true });
    // 自己滚的那次 scrollTop 记下了;对不上的滚动(拖滚动条、键盘翻页)就是人滚的
    box.addEventListener("scroll", () => { if (Math.abs(box.scrollTop - setTop) > 1) hold(); }, { passive: true });
    const place = row => { box.scrollTop = Math.max(0, row.offsetTop - (box.clientHeight - row.offsetHeight) / 2); setTop = box.scrollTop; };
    const tick = t => {
      let at = null;                           // 盖住这一刻的话里开始得最晚的那句
      for (const x of live) if (x.s.startMs <= t && t < x.s.endMs && (!at || x.s.startMs >= at.s.startMs)) at = x;
      if (!at && cur && t >= cur.s.startMs && t < cur.s.endMs + 2000) at = cur;
      if (at === cur) return;
      if (cur) { cur.row.classList.remove("playing"); cur.row.removeAttribute("aria-current"); }
      cur = at;
      if (!at) return;
      const row = at.row;
      row.classList.add("playing"); row.setAttribute("aria-current", "true");
      if (performance.now() < holdUntil) return;
      const y = row.offsetTop, h = row.offsetHeight, vt = box.scrollTop, vh = box.clientHeight;
      if (y < vt || y + h > vt + vh) place(row);
    };
    return { tick, place };
  }

  // 换成同一台手机的前一段 / 后一段。auto:放完自动接的(换好了从头放;skipped:前面连着跳过了几段没声音的)。
  // 点的盖过在路上的自动接(自动接的回答晚到就扔掉);点的在路上时再点、再自动接,都不理。
  // 后一段已经在后台拿好了(为现在这段拿的)就不等网络,马上换(同样 ++seq,在路上的旧回答照样扔掉):
  // 整段录音下好了从内存放;只差一点就等它;差得多就用拿好的样子、叫停整段下载、照平常边下边放
  async function go(dir, auto, skipped = 0) {
    if (closed || !view || !(dir === "prev" ? view.prev : view.next)) return;
    if (pending === "click" || (auto && pending)) return;
    navFailed.hidden = true; clearNote();
    const btn = dir === "prev" ? earlier : later, focused = document.activeElement === btn;
    const x = dir === "next" && !skipped && pre && pre.walked && pre.base === rec && pre.view === view ? pre : null;
    if (x) {
      // 自动接的跳过没声音的、直接到最后一段(要放的那段);点的只到紧挨着的那段
      const end = x.views.length - 1, v = auto ? x.views[end] : x.views[0];
      const wantBlob = v === x.views[end] && !!v.audio;
      if (wantBlob && almostDone(x)) {
        // 等它下完(最多等 3 秒;用的人这时点了别的、又放起这段、取消勾、关框,都按 seq 作废)
        const my = ++seq;
        pending = auto ? "auto" : "click"; x.waited = true;
        if (!auto) p.pause();                  // 点的:旧的这段马上停(放完自动接的本来就停了)
        const timer = setTimeout(() => { if (x.waiter) x.waiter(); }, PRE_WAIT_MS * 2);
        x.waiter = () => { x.waiter = null; clearTimeout(timer); if (my !== seq || closed) return; pending = ""; go(dir, auto); };
        return;
      }
      ++seq; pending = "";
      pre = null;
      const url = wantBlob && x.done ? x.url : "";
      if (!url) { x.ac.abort(); partialSample(x); if (x.url) URL.revokeObjectURL(x.url); }
      arrive(v, auto, auto ? end : 0, url, x.got);
      refocus(btn, auto, focused);
      return;
    }
    // 先认这次(++seq),再丢掉后台没拿完的预取(走网络的话别跟这次抢线路):在等它下完的那次(waiter)看到 seq 变了就作废,
    // 不会又自己发一次
    const my = ++seq;
    pending = auto ? "auto" : "click";
    dropPre();
    p.pause();                                 // 先停住旧的;换成新的时再换来源
    let g;
    try {
      g = await api("/api/around", view.capture ? { captureId: view.capture.id, dir } : { atMs, phone: view.phone, dir });
    } catch (e) {
      // 登出了:已经回到登录页,关掉对话框。别的(断网、前门在重启,fetch 自己抛的):这段留着(停在原处),
      // 说一声没拿到,前一段 / 后一段还能再点;自动接的也只试这一次,不来回重试
      if (e && e.message === "signed_out") { dlg.close(); return; }
      if (my !== seq) return;                  // 已经被后点的那次换掉了
      pending = "";
      if (!closed) navFailed.hidden = false;
      return;
    }
    if (my !== seq) return;
    pending = "";
    if (closed) return;
    if (g.status === 200 && g.body && Array.isArray(g.body.sentences)) {
      if (arrive(g.body, auto, skipped)) return;
    } else {
      navFailed.hidden = false;
    }
    refocus(btn, auto, focused);
  }

  // 换到的那段装上(从网络拿到的、或者预取好的;blob / size:预取好的整段录音):自动接的从头放、说一声。
  // 返回 true 表示接着往后找了(这次就不管焦点了)
  function arrive(v, auto, skipped, blob = "", size = 0) {
    first = false;
    // 焦点在列表里的一句上(键盘按 Enter 从那句放的):那些行要换掉,换完把焦点放到播放器上(没声音就放到标题上)
    const lost = bottom.contains(document.activeElement) || head.contains(document.activeElement);
    const { h2 } = render(v, blob, size);
    if (lost) { if (rec) p.focus(); if (!rec || document.activeElement !== p) h2.focus(); }
    if (blob && rec) stillSignedIn(rec);
    const span = view.capture ? fmtSpan(view.capture.startMs, view.capture.endMs) : "";
    if (auto && rec) {
      // 自动接的:从头放,说一声换到哪段了(读屏念得出来)。浏览器不让自动放(NotAllowedError)就说一句请按播放;
      // 别的放不了由 error 那边说
      const r0 = rec;
      say(skipped ? T.autoSkipped(skipped, span) : T.autoNow(span), "auto");
      p.play().catch(e => { if (!closed && rec === r0 && e && e.name === "NotAllowedError") say(T.pressPlay, "press"); });
    } else if (auto) {
      // 自动接到一段没声音的(手机还没传上来):接着往后找有声音的,最多跳几段;找不到就停下说清楚
      if (keepBox.checked && view.next && skipped < KEEP_SKIP_MAX) { go("next", true, skipped + 1); return true; }
      say(view.next ? T.noAudioStop : T.noAudioLast, "stop");
    }
    return false;
  }

  // 从内存放的这段没问过电脑:同时问一下还登着没有(要这段录音的头一个字节,电脑刚给过、有缓存)。
  // 这期间登出了(到期了、别处退出了全部、管的人关了网页):停下、回登录页,跟走网络时一样(最多多响一趟来回的时间)。
  // 断网之类的不管:录音已经在这儿了
  async function stillSignedIn(my) {
    try {
      const g = await fetch(my.src, { headers: { Range: "bytes=0-0" }, credentials: "same-origin", cache: "no-store" });
      if (g.status === 401 && rec === my && !closed) { dlg.close(); me = null; showLogin(T.signedOut); return; }
      await g.arrayBuffer();
    } catch (_) { /* 断网:接着放内存里的 */ }
  }

  // 点的那个按钮灰掉了(到头了):焦点挪到另一个、或者"关上",键盘还能接着用(自动接的只在焦点本来就在那个按钮上时挪)
  function refocus(btn, auto, focused) {
    if (btn.disabled && (!auto || focused)) (!earlier.disabled ? earlier : !later.disabled ? later : closeBtn).focus();
  }

  const { rows } = render(r.body || {});
  dlg.append(top, keepRow, navRow, navFailed, bottom, el("div", { class: "row" }, el("span", { class: "spacer" }), closeBtn));
  // 框里有人动过(点、按键、摸、滚):一个小时没人动的话自动接放就停下
  for (const ev of ["pointerdown", "keydown", "touchstart", "wheel"]) dlg.addEventListener(ev, () => { lastTouch = performance.now(); }, { capture: true, passive: true });
  // 不管怎么关(按钮、Esc):停掉录音、拿掉对话框,免得关了还在后台响、越叠越多
  dlg.addEventListener("close", () => { closed = true; dropPre(); stop(); dlg.remove(); });
  document.body.append(dlg);
  dlg.showModal();
  // 引的那句滚到列表中间;只滚列表,上面的播放器一直看得到
  const hit = rows.find(x => x.classList.contains("hit"));
  if (hit) place(hit);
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

async function getJSON(path) {
  const r = await fetch(path, { cache: "no-store", credentials: "same-origin" });
  if (r.status === 401) { me = null; showLogin(T.signedOut); throw new Error("signed_out"); }
  return r.json();
}
const getPhones = () => getJSON("/api/phones");

// 再确认一次(加手机、改语音设置共用):手机给的确认码、抄写码、或者通行密钥。过了就叫 onDone()。
function stepupBox(confirmWith, onDone, intro) {
  const pc = el("input", { inputmode: "numeric", autocomplete: "off", maxlength: "9" });
  const wc = el("input", { autocomplete: "off", maxlength: "40" });
  const msg = el("p", { class: "warn" });
  const go = async (method, value) => {
    msg.textContent = "";
    const r = await api("/api/phones/confirm", { method, code: value });
    if (r.status === 200) { await onDone(); return; }
    msg.textContent = r.status === 429 ? T.paused(Number(r.body.retryAfter) || 3) : T.confirmFailed + (r.body.retryAfter ? " " + T.wait(r.body.retryAfter) : "");
  };
  const kids = [el("p", { class: "muted" }, intro || T.confirmFirst),
    el("label", {}, T.phoneCode), pc, el("div", { class: "row" }, el("button", { on: { click: () => go("phone", pc.value) } }, T.confirmBtn))];
  if (confirmWith && confirmWith.writtenCode) kids.push(el("label", {}, T.writtenCode), wc,
    el("div", { class: "row" }, el("button", { class: "plain", on: { click: () => go("code", wc.value) } }, T.confirmBtn)));
  if (confirmWith && confirmWith.passkey && passkeyHere()) kids.push(el("div", { class: "row" }, el("button", { class: "plain", on: { click: async () => {
    const r = await passkeyStepup();
    if (r.status === 200) await onDone(); else msg.textContent = T.confirmFailed + (r.body.why ? ` [${r.body.why}]` : "");
  } } }, T.confirmPasskey)));
  kids.push(msg);
  return el("div", {}, ...kids);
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
    confirmBox.replaceChildren(stepupBox(st.confirmWith, refresh, T.confirmFirst));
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

// ------------------------------------------------------------------ 语音(计划 D):引擎按速度排、两条线、重转进度、管理员改设置
const num = (x, d) => (x === null || x === undefined || !isFinite(x)) ? "—" : String(Number(Number(x).toFixed(d === undefined ? 2 : d)));

// 两条线(和 web.py speech_lines 同一个算法):B / 每天录的小时、B / 每天人声的小时。改「每天小时数」时页面上当场重算。
function linesFor(hours, b) {
  if (!hours || !(hours.recordedHoursPerDay > 0)) return null;
  return { ...hours, budgetHoursPerDay: b, rtfAll: b / hours.recordedHoursPerDay,
           rtfSpeech: hours.speechHoursPerDay > 0 ? b / hours.speechHoursPerDay : null };
}
function zoneOf(rtf, L) {
  if (rtf === null || rtf === undefined || !L) return { zone: null, share: null };
  if (rtf * L.recordedHoursPerDay <= L.budgetHoursPerDay) return { zone: "all", share: 1 };
  if (!(L.speechHoursPerDay > 0) || rtf * L.speechHoursPerDay <= L.budgetHoursPerDay) return { zone: "speech", share: 1 };
  return { zone: "partial", share: Math.min(1, L.budgetHoursPerDay / (L.speechHoursPerDay * rtf)) };
}
// 速度条:对数刻度,RTF 0.03 → 很短,10 → 满格。宽度经 CSSOM 设(CSP 不许 style 属性)
function rtfBar(rtf, zone) {
  const bar = el("div", { class: "bar" + (zone ? " zone-" + zone : "") });
  const lo = Math.log10(0.03), hi = Math.log10(10);
  bar.style.width = rtf ? `${Math.max(2, Math.min(100, (Math.log10(rtf) - lo) / (hi - lo) * 100))}%` : "0%";
  return el("div", { class: "barbox" }, bar);
}

async function showSpeech(body) {
  const d = await getJSON("/api/speech");
  const pol = d.policy;
  const draft = { engine: pol.repass.engine, node: pol.repass.node, enabled: pol.repass.enabled, padMs: pol.repass.padMs,
                  hoursPerDay: pol.repass.hoursPerDay, live: pol.live.engine };
  const can = !!d.canChange && d.policyWritable;
  const msg = el("p", { class: "warn" });
  const stepHolder = el("div");
  const tables = el("div");
  const reload = () => showSpeech(body).catch(() => {});

  const showStepup = () => stepHolder.replaceChildren(el("div", { class: "card" }, stepupBox(d.confirmWith, reload, T.spConfirmFirst)));
  if (can && d.stepupLeftS <= 0) showStepup();
  else if (can) stepHolder.replaceChildren(el("p", { class: "muted" }, T.confirmed(d.stepupLeftS)));

  const convTip = r => {
    const src = (d.sources || {})[r.convErrorSource] || null;
    return [src ? src.title : "", src ? src.url : "", src && src.note ? src.note : "", r.convErrorAlt || "",
      r.csCer !== null && r.csCer !== undefined ? T.errCs(r.csCer) : "", r.enConvWer !== null && r.enConvWer !== undefined ? T.errEn(r.enConvWer) : ""]
      .filter(Boolean).join("\n");
  };

  async function bench(r, btn, note) {
    btn.disabled = true; note.className = "muted"; note.textContent = T.measuring;
    const b = await api("/api/speech/bench", { node: r.node, engine: r.id, seconds: 60 });
    if (b.status !== 202) {
      btn.disabled = false; note.className = "warn";
      note.textContent = b.body.error === "on_battery" ? T.onBattery : b.body.error === "bench_running" ? T.benchRunning
        : b.body.error === "stepup_needed" ? (showStepup(), T.stepupNeeded) : T.measureFailed;
      return;
    }
    const t0 = Date.now();
    while (Date.now() - t0 < 6 * 60 * 1000) {
      await new Promise(res => setTimeout(res, 3000));
      if (!body.isConnected) return;
      const g = await getJSON(`/api/speech/bench/${encodeURIComponent(b.body.bench)}`);
      if (g.state === "done") { note.textContent = T.measured(num(g.rtf, 3)); setTimeout(reload, 1500); return; }
      if (g.state === "failed" || g.error === "no_bench") break;
    }
    btn.disabled = false; note.className = "warn"; note.textContent = T.measureFailed;
  }

  // 一个节点一张表:按速度排好的行(服务器排的),两条线插在它们落下的地方
  function drawTables() {
    const groups = new Map();
    for (const r of d.engines) { const k = r.node || ""; if (!groups.has(k)) groups.set(k, []); groups.get(k).push(r); }
    if (!groups.size) groups.set("", []);
    const out = [];
    let refsShown = false;
    for (const [nid, rows] of groups) {
      const node = d.nodes.find(n => n.id === nid) || null;
      const b = node && !node.local ? node.budgetHoursPerDay : Number(draft.hoursPerDay) || 0;
      const L = d.lines ? linesFor(d.lines, b) : null;
      const head = node ? el("div", {},
        el("h3", {}, node.local && node.name !== T.spLocal && node.name !== "本机" ? `${node.name} · ${T.spLocal}` : node.local ? T.spLocal : node.name),
        el("div", { class: "muted" }, node.hardware ? T.spNodeHw(node.hardware.cpu, node.hardware.threads, node.hardware.ramGb,
          (node.hardware.gpus || []).map(g => g && g.name ? g.name : "GPU").join(", ")) : ""),
        (node.paused || []).includes("bulk") ? el("p", { class: "warn" }, T.spBattery) : "")
        : el("p", { class: "muted" }, d.nodes.length ? T.spNotProbed : T.spNoNode);
      const cols = 6 + (L ? 1 : 0);
      const tbody = el("tbody");
      const marks = L ? [{ at: L.rtfAll, label: T.lineAll(num(L.rtfAll), num(b, 1)) }] : [];
      if (L && L.rtfSpeech !== null) marks.push({ at: L.rtfSpeech, label: T.lineSpeech(num(L.rtfSpeech), num(L.speechHoursPerDay, 1),
        L.speechUnionHoursPerDay === null || L.speechUnionHoursPerDay === undefined ? null : num(L.speechUnionHoursPerDay, 1)) });
      marks.sort((a, c) => a.at - c.at);
      const line = m => el("tr", { class: "rtfline" }, el("td", { colspan: String(cols) }, `—— ${m.label} ——`));
      for (const r of rows) {
        while (marks.length && r.rtf !== null && r.rtf > marks[0].at) tbody.append(line(marks.shift()));
        if (r.rtf === null) while (marks.length) tbody.append(line(marks.shift()));
        const z = zoneOf(r.rtf, L);
        const selectable = can && r.usable && (draft.node === null || draft.node === undefined || draft.node === r.node);
        const radio = el("input", { type: "radio", name: "repass-engine", value: `${r.node}|${r.id}`, disabled: !selectable,
          "aria-label": r.name });
        radio.checked = draft.engine === r.id && (draft.node === null || draft.node === undefined || draft.node === r.node);
        radio.addEventListener("change", () => {
          if (z.zone === "partial" && !confirm(T.partialConfirm(Math.round(z.share * 100)))) {
            radio.checked = false;
            const prev = tbody.querySelector(`input[value="${CSS.escape(`${r.node}|${draft.engine}`)}"]`);
            if (prev) prev.checked = true;
            return;
          }
          draft.engine = r.id;
        });
        const badges = [el("span", { class: "badge" }, r.gpu ? T.gpuBadge : T.cpuBadge)];
        if (r.pinned && r.pinned.repass) badges.push(el("span", { class: "badge on" }, T.pinRepass));
        if (r.pinned && r.pinned.live) badges.push(el("span", { class: "badge on" }, T.pinLive));
        if (r.liveWorker && r.usable) badges.push(el("span", { class: "badge" }, T.liveOk));
        if (r.suspiciousShare !== null && r.suspiciousShare > 0.01) badges.push(el("span", { class: "badge warnb" }, T.susp(num(r.suspiciousShare * 100, 1))));
        const stateText = r.usable ? "" : r.state === "ok" ? T.states.not_verified : (T.states[r.state] || r.state) + (r.reason && !T.states[r.state] ? ` (${r.reason})` : "");
        const note = el("div", { class: "muted small" });
        const benchBtn = can && r.usable && !["work", "bench"].includes(r.rtfSource)
          ? el("button", { class: "plain small", on: { click: e => bench(r, e.currentTarget, note).catch(() => {}) } }, T.measure) : "";
        const nameCell = el("td", {}, el("div", { class: "ename", title: (r.notes || []).join("\n") }, r.name),
          el("div", { class: "badges" }, badges),
          stateText ? el("div", { class: "muted small" }, stateText, r.state === "not_configured" ? ` · ${T.installHint}` : "") : "",
          benchBtn, note);
        const speedCell = el("td", {}, rtfBar(r.rtf, L ? z.zone : null),
          el("div", { class: "small" }, num(r.rtf, 3), " ", el("span", { class: "muted", title: r.rtfHost || r.rtfThreads ? T.rtfWhere(r.rtfHost, r.rtfThreads) : "" },
            T.rtfSrc[r.rtfSource] || r.rtfSource)));
        const errCell = el("td", { title: convTip(r) }, r.convError !== null ? `${num(r.convError)}%` : "—",
          r.convError === null && r.convErrorAlt ? el("span", { class: "muted" }, " *") : "");
        const dayCell = L ? el("td", { class: z.zone ? "zone-" + z.zone + "-t" : "" },
          z.zone === "partial" ? T.zone.partial(Math.round(z.share * 100)) : z.zone ? T.zone[z.zone] : "—") : null;
        const mem = r.ramMb ? `${Math.round(r.ramMb)} MB` : Array.isArray(r.vramMb) ? `${num(r.vramMb[0] / 1000, 1)}–${num(r.vramMb[1] / 1000, 1)} GB VRAM` : "—";
        tbody.append(el("tr", { class: r.usable ? "" : "unusable" }, el("td", {}, radio), nameCell, speedCell, errCell, dayCell,
          el("td", { class: "small" }, mem), el("td", { class: "small muted" }, r.licence || "")));
      }
      while (marks.length) tbody.append(line(marks.shift()));
      if (!refsShown) {
        refsShown = true;
        for (const x of d.references || []) tbody.append(el("tr", { class: "unusable ref" }, el("td", {}, ""),
          el("td", {}, el("div", { class: "ename" }, x.name), el("div", { class: "badges" }, el("span", { class: "badge" }, T.refRow))),
          el("td", {}, "—"), el("td", { title: x.convErrorAlt || "" }, x.convError !== null ? `${num(x.convError)}%` : T.noNumber),
          L ? el("td", {}, "—") : null, el("td", {}, ""), el("td", {}, "")));
      }
      const thead = el("thead", {}, el("tr", {}, el("th", {}, ""), el("th", {}, T.colEngine), el("th", {}, T.colSpeed), el("th", {}, T.colErr),
        L ? el("th", {}, T.colDay) : null, el("th", {}, T.colMem), el("th", {}, T.colLic)));
      out.push(el("div", { class: "card" }, head, el("div", { class: "scroll" }, el("table", { class: "engines" }, thead, tbody)),
        el("p", { class: "muted small" }, T.speedHint)));
    }
    tables.replaceChildren(...out);
  }

  // 管理员的设置
  let controls = "";
  if (can) {
    const en = el("input", { type: "checkbox" }); en.checked = !!draft.enabled;
    en.addEventListener("change", () => { draft.enabled = en.checked; });
    const pad = el("input", { type: "number", min: String(d.limits.padMs[0]), max: String(d.limits.padMs[1]), step: "100", value: String(draft.padMs) });
    pad.addEventListener("input", () => { draft.padMs = Number(pad.value); });
    const hours = el("input", { type: "number", min: String(d.limits.hoursPerDay[0]), max: String(d.limits.hoursPerDay[1]), step: "0.5", value: String(draft.hoursPerDay) });
    hours.addEventListener("input", () => { draft.hoursPerDay = Number(hours.value); drawTables(); });
    const live = el("select", {}, el("option", { value: "auto" }, T.auto),
      [...new Set(d.engines.filter(r => r.usable && r.liveWorker).map(r => r.id))].map(id => el("option", { value: id }, (d.engines.find(r => r.id === id) || {}).name || id)));
    live.value = draft.live || "auto";
    live.addEventListener("change", () => { draft.live = live.value; });
    const save = el("button", {}, T.save);
    save.onclick = async () => {
      msg.className = "warn"; msg.textContent = "";
      const rp = {}, lv = {};
      if (draft.engine !== pol.repass.engine) rp.engine = draft.engine;
      if (draft.enabled !== pol.repass.enabled) rp.enabled = draft.enabled;
      if (draft.padMs !== pol.repass.padMs) rp.padMs = draft.padMs;
      if (draft.hoursPerDay !== pol.repass.hoursPerDay) rp.hoursPerDay = draft.hoursPerDay;
      if (draft.live !== pol.live.engine) lv.engine = draft.live;
      const o = {};
      if (Object.keys(rp).length) o.repass = rp;
      if (Object.keys(lv).length) o.live = lv;
      if (!Object.keys(o).length) { msg.className = "muted"; msg.textContent = T.saved; return; }
      save.disabled = true;
      try {
        const r = await api("/api/speech/policy", o);
        if (r.status === 200) { msg.className = "muted"; msg.textContent = T.saved; setTimeout(reload, 800); return; }
        const e = r.body.error || "";
        if (e === "stepup_needed") showStepup();
        const f = T.spErrors[e];
        msg.textContent = typeof f === "function" ? f(r.body.reason || r.body.field || "") : f || e || String(r.status);
      } finally { save.disabled = false; }
    };
    controls = el("div", { class: "card" },
      el("label", { class: "check" }, en, " ", T.enabled),
      el("label", {}, T.pad), pad, el("label", {}, T.hours), hours, el("label", {}, T.liveEngine), live,
      el("div", { class: "row" }, save), msg);
  }

  // 两条线的小时数(管理员)
  let hoursNote = "";
  if (d.lines) hoursNote = el("p", { class: "muted small" }, T.lineHours(d.lines.days, num(d.lines.recordedHoursPerDay, 1), num(d.lines.speechHoursPerDay, 1),
    d.lines.maxDay ? num(d.lines.maxDay.recorded, 1) : null, d.lines.maxDay ? num(d.lines.maxDay.speech, 1) : null));
  else if (d.linesWhy === "no_full_day") hoursNote = el("p", { class: "muted small" }, T.lineNone);
  else if (d.linesWhy === "unavailable") hoursNote = el("p", { class: "muted small" }, T.lineUnavail);

  // 自己的进度
  const p = d.progress;
  const prog = el("div", { class: "card" }, el("h3", {}, T.progTitle), !p ? el("p", { class: "muted" }, T.progNone) : [
    el("p", {}, (T.progState[p.state] || p.state) + (p.reason && (p.state === "engine_unavailable" || p.state === "error") ? `(${p.reason})` : "")),
    p.days ? el("div", {}, T.progDays(p.days.done || 0, p.days.partial || 0, p.days.pending || 0)) : "",
    p.speechHoursDone !== undefined ? el("div", {}, T.progHours(num(p.speechHoursDone, 1), num(p.speechHoursPending, 1))) : "",
    p.etaDays !== null && p.etaDays !== undefined ? el("div", { class: "muted" }, T.progEta(p.etaDays))
      : (p.keepsUp === false ? el("div", { class: "muted" }, T.progBehind) : ""),
    p.newestDoneDay ? el("div", { class: "muted" }, T.progNewest(p.newestDoneDay)) : "",
    p.captures && p.captures.waitingAudio ? el("div", { class: "muted" }, T.progWaiting(p.captures.waitingAudio)) : "",
    p.todayBudgetUsedH !== undefined ? el("div", { class: "muted" }, T.progToday(num(p.todayBudgetUsedH, 1))) : ""]);

  const srcs = Object.values(d.sources || {});
  const sources = srcs.length ? el("details", { class: "muted small" }, el("summary", {}, T.sourcesTitle),
    srcs.map(x => el("p", {}, x.title, " ", x.url ? el("a", { href: x.url, target: "_blank", rel: "noopener noreferrer" }, x.url) : "", x.note ? el("div", {}, x.note) : ""))) : "";

  drawTables();
  body.replaceChildren(
    el("div", { class: "card" }, el("h3", {}, T.spTitle), el("p", { class: "muted" }, T.spIntro),
      !d.policyWritable ? el("p", { class: "muted" }, T.spNoPolicy)
        : d.canChange ? "" : el("p", { class: "muted" }, d.needAdminCli ? T.spNeedAdmin : T.spReadOnly), hoursNote),
    stepHolder, tables, controls, prog, sources);
}

start();
