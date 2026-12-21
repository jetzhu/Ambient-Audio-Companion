"""每个成员一份归档(构建顺序第 4 步第 2 段;docs/household-design.md 第 6 节,protocol/records.md §6)。

    data/archive.key                     外面那一层的钥匙(file-v1:只有主人能读的文件;见下)
    data/people/<personId>/
      manifest.json                      格式版本、personId、外面那一层是什么
      key.json                           这个成员的数据密钥,被外面那一层包着
      records.sqlite                     采集、转写段、笔记、页面、链接、忘掉的时间段
      audio/2026/12/09/<captureId>.opus.enc
      incoming/<captureId>.part          正在传的音频(每一块单独加密)

**内容都加密**:转写的字、笔记和页面的正文、音频,用这个成员的数据密钥(AES-256-GCM)加密;
时间、id、标记(用户改过、墓碑)是明文,查询和"忘掉"要用。读错了成员的文件只拿到密文。

**外面那一层(HH-8)**:数据密钥被 `data/archive.key` 包着(file-v1)。这把钥匙和数据在同一块盘上,
所以挡不住偷走整块盘的人 —— 那要靠整盘加密;它挡的是"拷走某个人的目录"和备份里的单个目录。
系统密钥库(keyring / DPAPI / TPM)和"上锁的归档"(第 13.2 节)以后换掉的只是这一层,盘上格式不变。

**规则(records.md §5、§5a)**:
- 采集和转写段:手机是它们的来源。同一条采集再交一次:按 (采集, startMs) 一句一句合(9.2、计划 B.2):第一遍的字、语言、
  引擎、needsQwen 跟手机的;重转的三样(qwenText、qwenEngine、qwenAt)两份比一比留好的(speech/quality.py:电脑的 FireRed
  不会被手机后来交的 SenseVoice 盖掉);电脑留了自己的、而手机交来的不一样时记一条 `seg_changes`(S9 拿它告诉手机)。
  手机这一份里没有了的句子删掉(手机是来源)。
- **电脑自己的重转**(S5 的一部分;speech/repass.py):`asr_state` 记每条采集转到哪了(只有时间、数、代码);
  `write_pc_segments` 在一个事务里再查一遍(音频没换、句子没动、没被忘掉)才写进重转的三样,`qwenEngine = "pc/<引擎>"`;
  盖掉别人的重转时把原来的三样存进加密的正文里的 `prev`(撤回时放回去)。`closed` 以后什么都不写。
  占位字(`[stub transcription …]`,老版本电脑的占位引擎回的,不是转写)不收;升级后第一次打开时把以前收下的清掉一次
  (docs/speech-service-design.md 9.1、第 18 节第 20 条),清了哪几条采集记在 `seg_changes`(S9 的拉取拿它告诉手机跟着清)。
- 笔记和页面:按 updatedAt 新的为准;墓碑也是一个版本。收到一条笔记时,和它严格重叠的、不是用户改过的、不是墓碑的旧笔记删掉
  (规则 6:手机上的生成器换了切法时就是这样删的,不留墓碑)。
- 忘掉的时间段:收到就照同一张判定表删自己这一份;之后落在里面的转写段、笔记、音频都不收。

**电脑自己写的笔记和日摘要(第 4 步第 3 段,NOTE-11、NOTE-12;notewriter.py)**:`origin='pc'`。
- 写法和手机上的生成器一样(records.md §2a):用户改过 / 删过的那段时间不碰;时间段一样的沿用原来的 id;
  被换掉的笔记里用户动过的条目接到新的一版上。
- 手机交来的**临时稿**(provisional)不替换电脑写的笔记:电脑那一版会经 `/v1/sync/pull` 回到手机,换掉临时稿。
- 电脑写的东西记在 `changes` 里(只有种类、id、序号),手机按序号来取。
- 哪几天有新的转写记在 `dirty_days`,写笔记的那边照着这张表去看。
"""
from __future__ import annotations

import base64
import functools
import hashlib
import json
import os
import shutil
import sqlite3
import struct
import threading
import time
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from pathlib import Path
from zoneinfo import ZoneInfo, available_timezones

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from .recordsearch import RecordIndex


FORMAT = 1
WRAP_FILE = "file-v1"
MAX_AUDIO_BYTES = 64 * 1024 * 1024          # 一个切片最大(15 分钟的切片远小于它)
LEVELS = ("full", "processing")         # HH-12 的两档(第三档"不连"电脑看不到)
DAY_START_HOUR = 4                          # 一天从当地凌晨 4 点开始(REC-11,和手机端 DayClock 一样)

SCHEMA = """
CREATE TABLE IF NOT EXISTS captures (
  id TEXT PRIMARY KEY, device_id TEXT, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL,
  duration_ms INTEGER, time_zone TEXT, sample_rate INTEGER, bitrate_bps INTEGER,
  audio_path TEXT, audio_size INTEGER, audio_sha256 TEXT,
  text_received_at INTEGER, audio_received_at INTEGER
);
CREATE INDEX IF NOT EXISTS captures_start ON captures(start_ms);
CREATE INDEX IF NOT EXISTS captures_dev_start ON captures(device_id, start_ms, id);   -- 网页"前一段 / 后一段":同一台手机按时间找
CREATE TABLE IF NOT EXISTS segments (
  capture_id TEXT NOT NULL, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL,
  abs_start_ms INTEGER NOT NULL, abs_end_ms INTEGER NOT NULL,
  body BLOB NOT NULL,                       -- 加密的 JSON:text、qwenText、language、engine、qwenEngine、qwenAt、confidence、needsQwen
  PRIMARY KEY (capture_id, start_ms)
);
CREATE INDEX IF NOT EXISTS segments_abs ON segments(abs_start_ms);
CREATE TABLE IF NOT EXISTS notes (
  id TEXT PRIMARY KEY, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL,
  updated_at INTEGER NOT NULL, deleted_at INTEGER, user_edited INTEGER NOT NULL DEFAULT 0,
  body BLOB                                 -- 加密的 JSON:整条笔记连同条目;墓碑为空
);
CREATE INDEX IF NOT EXISTS notes_start ON notes(start_ms);
CREATE TABLE IF NOT EXISTS pages (
  id TEXT PRIMARY KEY, kind TEXT NOT NULL, page_key TEXT NOT NULL, start_ms INTEGER, end_ms INTEGER,
  updated_at INTEGER NOT NULL, deleted_at INTEGER, user_edited INTEGER NOT NULL DEFAULT 0,
  body BLOB
);
CREATE TABLE IF NOT EXISTS links (
  from_kind TEXT NOT NULL, from_id TEXT NOT NULL, relation TEXT NOT NULL, to_kind TEXT NOT NULL, to_id TEXT NOT NULL,
  PRIMARY KEY (from_kind, from_id, relation, to_kind, to_id)
);
CREATE TABLE IF NOT EXISTS forgotten (
  id TEXT PRIMARY KEY, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL, created_at INTEGER, applied_at INTEGER
);
CREATE TABLE IF NOT EXISTS uploads (
  capture_id TEXT PRIMARY KEY, total INTEGER NOT NULL, sha256 TEXT NOT NULL, received INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS note_book (      -- 问过模型、但没有笔记的段(和手机的 note_sections 一样;没有内容)
  start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL, outcome TEXT NOT NULL, source_stamp INTEGER NOT NULL,
  attempts INTEGER NOT NULL DEFAULT 0, tried_at INTEGER NOT NULL, detail TEXT, PRIMARY KEY (start_ms, end_ms)
);
CREATE TABLE IF NOT EXISTS assistant_turns (  -- AAC 在对话里说的话(CONV-7;records.md §3a);时间是明文,文字加密
  id TEXT PRIMARY KEY, thread_id TEXT NOT NULL, seq INTEGER NOT NULL, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL,
  reply_start_ms INTEGER, reply_end_ms INTEGER,
  sources TEXT NOT NULL DEFAULT '[]',       -- 给模型看过的记录的时间区间 [[start,end],…],只有时间
  updated_at INTEGER NOT NULL,
  body BLOB NOT NULL                        -- 加密的 JSON:同步协议交上来的整条
);
CREATE INDEX IF NOT EXISTS assistant_turns_start ON assistant_turns(start_ms);
CREATE TABLE IF NOT EXISTS meta (k TEXT PRIMARY KEY, v TEXT);
CREATE TABLE IF NOT EXISTS changes (seq INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, id TEXT NOT NULL, at INTEGER);
CREATE TABLE IF NOT EXISTS dirty_days (day TEXT PRIMARY KEY, since INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS seg_changes (seq INTEGER PRIMARY KEY AUTOINCREMENT, capture_id TEXT NOT NULL, at INTEGER);
CREATE TABLE IF NOT EXISTS asr_state (      -- 电脑的归档重转记到哪了(9.1 的一部分;只有时间、数、代码,没有内容)
  capture_id TEXT PRIMARY KEY,
  audio_sha256 TEXT,                        -- 空 = 音频还没到电脑
  first_seen_at INTEGER NOT NULL,           -- 文字到电脑的时刻(补登的用 text_received_at)
  audio_at INTEGER,
  day TEXT NOT NULL,                        -- 采集开始那一天(凌晨 4 点换天):排序、按天开批
  lane TEXT NOT NULL DEFAULT 'bulk',        -- fresh | bulk(交给节点的那一档;每次派活前按"今天、昨天"重算)
  batch_day TEXT,                           -- 在哪一天开着的批里(C6);空 = 不在批里
  state TEXT NOT NULL,                      -- pending | running | done | failed | skipped
  skip_reason TEXT,                         -- no_audio | no_text | forgotten | aac_only
  spans_hash TEXT,                          -- 手机有字的句子的 (startMs, endMs) 的散列;手机改了句子就重做
  speech_ms INTEGER,                        -- 实际交出去的音频毫秒数(放宽、接上以后)
  engine_id TEXT, engine_key TEXT, node TEXT, work_key TEXT,
  done_at INTEGER, written INTEGER, kept INTEGER, suspicious INTEGER,
  attempts INTEGER NOT NULL DEFAULT 0, next_try_at INTEGER, last_error TEXT
);
CREATE INDEX IF NOT EXISTS asr_state_todo ON asr_state(state, day);
CREATE TABLE IF NOT EXISTS asr_batches (    -- 开着的按天的批(C6):批里的采集都转完才标一次那几天要重写笔记
  day TEXT PRIMARY KEY, opened_at INTEGER NOT NULL, progress_at INTEGER NOT NULL, days TEXT NOT NULL DEFAULT '[]'
);
"""
STUB_PREFIX = "[stub transcription"         # 老版本电脑的占位引擎回的字(不是转写)
QWEN_FIELDS = ("qwenText", "qwenEngine", "qwenAt")   # 重转的三样
# 电脑写的那一份还记着它用了哪几截音频(pcWin:[[绝对开始, 绝对结束], …],放宽的、跨切片接上的都在里面;只在加密的正文里)。
# 忘掉一段时间时按它找出"字里有那段时间的话"的句子(不只看句子自己的起止)。明文列 pc_lo_abs、pc_hi_abs 是这一份和
# prev 的 pcWin 合起来的最早、最晚,只为找得快(只有时间)。
PC_FIELDS = QWEN_FIELDS + ("pcWin",)
PHONE_FIELDS = ("text", "language", "engine", "confidence", "needsQwen")   # 手机第一遍的那几样(总是跟手机的)
NO_AUDIO_KEEP_MS = 90 * 86_400_000          # 补登时没有音频的采集:90 天以内的还等音频,更老的记成 skipped(no_audio)
FRESH_MS = 24 * 3_600_000                   # 文字到电脑不到 24 小时的采集:一条转完就标那几天(C6);更老的按天开批
BATCH_STALE_MS = 24 * 3_600_000             # 开着的批 24 小时没进展就关上(7.6)
FAIL_MAX = 6                                # 失败 6 次 → failed
BACKOFF_MIN_MS, BACKOFF_MAX_MS = 60_000, 2 * 3_600_000
TODO = ("pending", "running")
PENDING_CACHE_S = 60.0                      # pending_speech_ms 的数留多久
# 一段录音最长多久(around 找"盖住这一刻的录音"时只往回看这么远,不扫整张表)。手机切片最长 15 分钟 + 30 秒硬上限,留足余量
LONGEST_CAPTURE_MS = 3_600_000
AROUND_PAD_MS = 30_000                      # 网页翻到前一段 / 后一段录音时,列表在这段录音前后再多列多久(同一台手机的)
AROUND_SCAN_BATCH = 64                      # 找前一段 / 后一段时一次看几段录音(没声音、没话的跳过)
AROUND_SCAN_MAX = 16                        # 最多看几批(连着 1000 来段都是空的就当没有了)
AUTO_TZ_SPAN_MS = 30 * 86_400_000           # 自动时区:看最近 30 天哪台设备录得最久
TZ_SETTING_KEY = "time_zone"                # meta 里主人定的时区


@functools.lru_cache(maxsize=1)
def _tz_names() -> frozenset:
    # 要扫一遍时区目录,只扫一次。有的系统把 localtime(本机的设置)也算进去:它不是时区名,跟着这台电脑变
    return frozenset(available_timezones()) - {"localtime", "posixrules"}


def valid_tz(tz: str | None) -> bool:
    """IANA 时区名(Asia/Shanghai 这种)。系统有时区表就只认表里的(不认 localtime、文件路径这些)。"""
    if not tz or not isinstance(tz, str):
        return False
    try:
        names = _tz_names()
        if names:
            return tz in names
        ZoneInfo(tz)
        return tz not in ("localtime", "posixrules")
    except Exception:  # noqa: BLE001
        return False


class ArchiveClosed(RuntimeError):
    """归档已经关上或者抹掉了:不写。"""


def _is_stub(q) -> bool:
    return isinstance(q, str) and q.lstrip().startswith(STUB_PREFIX)


def _drop_stub(seg: dict) -> bool:
    """把一段转写里的占位字去掉(9.1、9.2):qwenText 是占位字 → 重转的三样当成没有;
    第一遍的 text 是占位字(老版本手机的"实时云端"先问电脑,存下了占位引擎回的字)→ text 清空、needsQwen 记成要重转。
    返回改没改。"""
    changed = False
    if _is_stub(seg.get("qwenText")):
        seg.update({k: None for k in PC_FIELDS})
        changed = True
    if _is_stub(seg.get("text")):
        seg["text"] = ""
        seg["needsQwen"] = True
        changed = True
    return changed


def _write_private(path: Path, text: str) -> None:
    """只有自己能读;先写临时文件再改名。"""
    tmp = path.with_name(path.name + f".tmp{os.getpid()}")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        f.write(text)
    os.replace(tmp, path)


class ArchiveError(ValueError):
    """请求本身不对(400):格式错、超限。"""


def day_key(ms: int, tz: str | None) -> str:
    """这一刻属于哪一天(当地凌晨 4 点换天),和手机端 DayClock.dayKey 一样。"""
    zone = None
    if tz:
        try:
            zone = ZoneInfo(tz)
        except Exception:
            zone = None
    # 没有时区(老数据)就按这台电脑现在的时区算,和手机端"按设备现在的时区"一样
    t = datetime.fromtimestamp(ms / 1000, tz=zone) if zone else datetime.fromtimestamp(ms / 1000).astimezone()
    return (t - timedelta(hours=DAY_START_HOUR)).date().isoformat()


def _overlaps(a0: int, a1: int, b0: int, b1: int) -> bool:
    """严格重叠(规则 6):一条的结束等于另一条的开始不算。"""
    return a0 < b1 and b0 < a1


def _spans(v) -> list[tuple[int, int]]:
    """AAC 说的话的 sources:[[start,end],…](列表或 JSON 字符串);读不了的当没有。"""
    if isinstance(v, str):
        try:
            v = json.loads(v)
        except ValueError:
            return []
    out = []
    for x in v or []:
        if isinstance(x, (list, tuple)) and len(x) >= 2:
            try:
                out.append((int(x[0]), int(x[1])))
            except (TypeError, ValueError):
                pass
    return out


def _segment_hits(abs_start: int, abs_end: int, f0: int, f1: int) -> bool:
    """转写段 [a, b] 算在忘掉的 [f0, f1) 里:a < f1 且 max(b, a+1) > f0(records.md §5a)。"""
    return abs_start < f1 and max(abs_end, abs_start + 1) > f0


def _wins(v) -> list[tuple[int, int]]:
    """pcWin 读成 [(a, b), …];读不了的当没有。"""
    out = []
    for x in v if isinstance(v, list) else []:
        if isinstance(x, (list, tuple)) and len(x) == 2:
            try:
                a, b = int(x[0]), int(x[1])
            except (TypeError, ValueError):
                continue
            if b > a:
                out.append((a, b))
    return out


def _pc_env(seg: dict) -> tuple[int | None, int | None]:
    """这一句的电脑那一份(和它 prev 里的)用过的音频的最早、最晚(绝对时间);没有是 (None, None)。"""
    ws = _wins(seg.get("pcWin"))
    if isinstance(seg.get("prev"), dict):
        ws += _wins(seg["prev"].get("pcWin"))
    if not ws:
        return None, None
    return min(a for a, _ in ws), max(b for _, b in ws)


def _wins_hit(ws, forgotten) -> bool:
    return any(_overlaps(a, b, f0, f1) for a, b in ws for f0, f1 in forgotten)


# ---- 密钥 ----

def _master_key(data_dir: Path) -> bytes:
    p = data_dir / "archive.key"
    if p.exists():
        text = p.read_text().strip()
        raw = base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))
        if len(raw) != 32:
            raise RuntimeError(f"{p} 坏了(不是 32 字节)")
        os.chmod(p, 0o600)
        return raw
    raw = AESGCM.generate_key(bit_length=256)
    _write_private(p, base64.urlsafe_b64encode(raw).decode().rstrip("=") + "\n")
    return raw


def _seal(key: bytes, data: bytes, aad: str) -> bytes:
    nonce = os.urandom(12)
    return nonce + AESGCM(key).encrypt(nonce, data, aad.encode())


def _open(key: bytes, blob: bytes, aad: str) -> bytes:
    return AESGCM(key).decrypt(blob[:12], blob[12:], aad.encode())


@dataclass
class CaptureResult:
    id: str
    text: str           # ok / forgotten
    audio: str          # have / need / none / forgotten


class Archive:
    """一个成员的归档。一个对象一把锁,方法都可以从线程里调(前门用 asyncio.to_thread)。"""

    def __init__(self, data_dir: Path, person_id: str):
        if not person_id or "/" in person_id or person_id.startswith("."):
            raise ValueError("bad person id")
        self.root = data_dir / "people" / person_id
        self.person_id = person_id
        self.lock = threading.Lock()
        self.root.mkdir(parents=True, exist_ok=True, mode=0o700)
        os.chmod(self.root, 0o700)
        self.key = self._data_key(data_dir)
        manifest = self.root / "manifest.json"
        if not manifest.exists():
            _write_private(manifest, json.dumps(
                {"format": FORMAT, "personId": person_id, "keyWrap": WRAP_FILE, "createdAt": int(time.time() * 1000)},
                indent=2) + "\n")
        self.db = sqlite3.connect(self.root / "records.sqlite", check_same_thread=False, isolation_level=None)
        os.chmod(self.root / "records.sqlite", 0o600)
        self.db.execute("PRAGMA journal_mode=WAL")
        self.db.execute("PRAGMA secure_delete=ON")       # 删掉的页写零
        self.db.executescript(SCHEMA)
        for table in ("notes", "pages"):          # 第 4 步第 3 段加的列:谁写的('pc' = 电脑自己写的)
            if "origin" not in {r[1] for r in self.db.execute(f"PRAGMA table_info({table})")}:
                self.db.execute(f"ALTER TABLE {table} ADD COLUMN origin TEXT")
        seg_cols = {r[1] for r in self.db.execute("PRAGMA table_info(segments)")}
        for col in ("pc_lo_abs", "pc_hi_abs"):    # 重转加的列(见 PC_FIELDS):电脑那一份用过的音频的最早、最晚
            if col not in seg_cols:
                self.db.execute(f"ALTER TABLE segments ADD COLUMN {col} INTEGER")
        # 检索索引只在内存里(recordsearch.py 说为什么);第一次查询时建,之后随写入更新,忘掉一段后作废重建
        self._index: RecordIndex | None = None
        # 第 4 步第 3 段以前同步进来的转写没有记"哪天要看":升级后第一次打开时,把已有的每一天都记上,电脑才会替它们写笔记
        if self.db.execute("SELECT 1 FROM meta WHERE k='days_backfilled'").fetchone() is None:
            with self.lock:
                self.db.execute("BEGIN")
                for (cid,) in self.db.execute("SELECT id FROM captures").fetchall():
                    self._mark_days_of_capture(cid)
                self.db.execute("INSERT INTO meta(k, v) VALUES('days_backfilled', '1')")
                self.db.execute("COMMIT")
        # 老版本电脑的占位引擎回的 [stub transcription …] 被手机当成重转结果交了回来:升级后第一次打开时清掉一次(9.1、第 18 节第 20 条)
        self.stub_cleaned_now = 0              # 这一次打开时清了几句(给前门的日志;以前清过的是 0)
        if self.db.execute("SELECT 1 FROM meta WHERE k='stub_cleaned'").fetchone() is None:
            with self.lock:
                self.db.execute("BEGIN IMMEDIATE")
                try:
                    n = self._clean_stub_text()
                    self.db.execute("INSERT INTO meta(k, v) VALUES('stub_cleaned', ?)", (json.dumps({"n": n, "at": _now()}),))
                    self.db.execute("COMMIT")
                except BaseException:
                    self.db.execute("ROLLBACK")
                    raise
                self.stub_cleaned_now = n
        # 归档重转(S5):关上以后不写;两个钩子(前门的重转工作设):音频收齐了、忘掉了哪几条采集
        self.closed = False
        self.on_audio = None                   # callable(person_id, capture_id)
        self.on_forget = None                  # callable(person_id, [capture_id, …])
        self.ledger_awaits = None              # callable() -> bool:重转开着、管着这个人时笔记要等它(lines_between)
        self._forgot_cids: list[str] = []
        # 已有的每条采集在重转的账上记一行(一次;9.1 的 asr_backfilled)
        if self.db.execute("SELECT 1 FROM meta WHERE k='asr_backfilled'").fetchone() is None:
            with self.lock:
                self.db.execute("BEGIN IMMEDIATE")
                try:
                    n = self._backfill_ledger()
                    self.db.execute("INSERT INTO meta(k, v) VALUES('asr_backfilled', ?)", (json.dumps({"n": n, "at": _now()}),))
                    self.db.execute("COMMIT")
                except BaseException:
                    self.db.execute("ROLLBACK")
                    raise

    def _backfill_ledger(self) -> int:
        """在事务里调用。每条采集一行:有音频 → pending;没音频的 90 天以内 → pending(等音频),更老的 → skipped(no_audio)。"""
        now = _now()
        n = 0
        forgotten = self._forgotten()
        for cid, start, end, tz, sha, audio_at, seen in self.db.execute(
                "SELECT id, start_ms, end_ms, time_zone, audio_sha256, audio_received_at, text_received_at FROM captures").fetchall():
            if sha is None and any(_overlaps(start, max(end, start + 1), f0, f1) for f0, f1 in forgotten):
                state, reason = "skipped", "forgotten"          # 碰到忘掉的时间段:音频永远不收了
            elif sha is None and now - int(start) > NO_AUDIO_KEEP_MS:
                state, reason = "skipped", "no_audio"
            else:
                state, reason = "pending", None
            cur = self.db.execute(
                "INSERT OR IGNORE INTO asr_state(capture_id, audio_sha256, first_seen_at, audio_at, day, lane, state, skip_reason, "
                "spans_hash) VALUES(?,?,?,?,?,'bulk',?,?,?)",
                (cid, sha, int(seen or start), audio_at, day_key(int(start), tz), state, reason, self._spans_hash_of(cid)))
            n += cur.rowcount
        return n

    def _spans_hash_of(self, cid: str) -> str:
        """在锁里调用:这条采集有字的句子的 (startMs, endMs) 的散列(要解密看有没有字)。"""
        from .speech.prep import spans_hash
        spans = []
        for a, b, body in self.db.execute("SELECT start_ms, end_ms, body FROM segments WHERE capture_id=?", (cid,)).fetchall():
            if _best(self._dec(body, f"seg/{cid}/{a}")).strip():
                spans.append((a, b))
        return spans_hash(spans)

    def _check_open(self) -> None:
        if self.closed:
            raise ArchiveClosed("closed")

    def _clean_stub_text(self) -> int:
        """在事务里调用。把以占位字开头的 qwenText 连同 qwenEngine、qwenAt 清掉(needsQwen 不动:手机会再重转),
        以占位字开头的第一遍 text 清空、needsQwen 记成要重转(_drop_stub);
        每条受影响的采集记一条 seg_changes、标脏那几天;检索索引作废重建。返回清了几句(一句两样都清也算一句)。"""
        n = 0
        touched: set[str] = set()
        for cid, a, body in self.db.execute("SELECT capture_id, start_ms, body FROM segments").fetchall():
            aad = f"seg/{cid}/{a}"
            seg = self._dec(body, aad)
            if not _drop_stub(seg):
                continue
            self._set_seg(cid, a, seg)
            touched.add(cid)
            n += 1
        for cid in sorted(touched):
            self.db.execute("INSERT INTO seg_changes(capture_id, at) VALUES(?, ?)", (cid, _now()))
            self._mark_days_of_capture(cid)
        if n:
            self._drop_index()
        return n

    @staticmethod
    def peek_stub_cleaned(data_dir: Path, person_id: str) -> dict | None | str:
        """不打开归档(不做 __init__ 里那几样一次性的升级、不写)只读一次性清占位字的结果:给 aac speech status 这种
        另一个进程里的命令用。只读方式打开 SQLite,只看 meta 里的那一行(明文,只有数字)。
        返回 {"n", "at"};还没清过是 None;读不了(文件不在、被锁、坏了)是 "unreadable"。"""
        if not person_id or "/" in person_id or person_id.startswith("."):
            return "unreadable"
        db = data_dir / "people" / person_id / "records.sqlite"
        if not db.is_file():
            return "unreadable"
        try:
            con = sqlite3.connect(f"{db.resolve().as_uri()}?mode=ro", uri=True, timeout=2.0)
            try:
                row = con.execute("SELECT v FROM meta WHERE k='stub_cleaned'").fetchone()
            finally:
                con.close()
        except sqlite3.Error:
            return "unreadable"
        if row is None:
            return None
        try:
            v = json.loads(row[0])
            return v if isinstance(v, dict) else "unreadable"
        except (TypeError, ValueError):
            return "unreadable"

    def stub_cleaned(self) -> dict | None:
        """一次性清占位字的结果 {"n": 句数, "at": 毫秒};还没清过是 None。"""
        v = self.meta("stub_cleaned")
        try:
            return json.loads(v) if v else None
        except ValueError:
            return None

    def _data_key(self, data_dir: Path) -> bytes:
        master = _master_key(data_dir)
        p = self.root / "key.json"
        aad = f"aac-archive/key/{self.person_id}"
        if p.exists():
            k = json.loads(p.read_text())
            if k.get("wrap") != WRAP_FILE:
                raise RuntimeError(f"不认识的密钥包法 {k.get('wrap')}")
            return _open(master, base64.b64decode(k["wrapped"]), aad)
        key = AESGCM.generate_key(bit_length=256)
        _write_private(p, json.dumps({"wrap": WRAP_FILE, "wrapped": base64.b64encode(_seal(master, key, aad)).decode()}) + "\n")
        return key

    def close(self):
        with self.lock:
            self.closed = True
            self._drop_index()
            self.db.close()

    def erase(self) -> None:
        """抹掉这份归档(HH-12「抹掉我在家里电脑上的归档」,以及主人的 people remove)。
        先删包着的数据密钥 —— 之后剩下的文件谁也打不开(备份里的旧副本也一样,只要备份里没有 key.json),再删整个目录。
        这个对象之后不能再用。"""
        with self.lock:
            self.closed = True
            self._drop_index()
            try:
                self.db.close()
            except Exception:  # noqa: BLE001
                pass
            _unlink(self.root / "key.json")
            shutil.rmtree(self.root)

    # ---- 小工具 ----

    def _enc(self, obj, aad: str) -> bytes:
        return _seal(self.key, json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode(), aad)

    def _dec(self, blob: bytes, aad: str):
        return json.loads(_open(self.key, blob, aad))

    def _forgotten(self) -> list[tuple[int, int]]:
        return [(a, b) for a, b in self.db.execute("SELECT start_ms, end_ms FROM forgotten")]

    def _set_seg(self, cid: str, s0: int, seg: dict) -> None:
        """在锁里调用:改一句的正文,连同 pc_lo_abs、pc_hi_abs(PC_FIELDS)。"""
        lo, hi = _pc_env(seg)
        self.db.execute("UPDATE segments SET body=?, pc_lo_abs=?, pc_hi_abs=? WHERE capture_id=? AND start_ms=?",
                        (self._enc(seg, f"seg/{cid}/{s0}"), lo, hi, cid, s0))

    def _tx(self):
        return _Tx(self.db)

    # ---- 采集和转写段 ----

    def put_captures(self, device_id: str | None, captures: list[dict]) -> list[CaptureResult]:
        out = []
        with self.lock, self._tx():
            forgotten = self._forgotten()
            for c in captures:
                out.append(self._put_capture(device_id, c, forgotten))
                if out[-1].text == "ok":
                    self._mark_days_of_capture(out[-1].id)
            if self._index is not None:
                for r in out:
                    self._index_capture(r.id)
        return out

    def _put_capture(self, device_id, c: dict, forgotten) -> CaptureResult:
        cid = _id(c.get("id"))
        start, end = int(c["startTime"]), int(c["endTime"])
        if end < start:
            raise ArchiveError("endTime < startTime")
        if any(f0 <= start and end <= f1 for f0, f1 in forgotten):
            self._drop_capture(cid)
            return CaptureResult(cid, "forgotten", "forgotten")
        now = _now()
        row = self.db.execute("SELECT audio_path FROM captures WHERE id=?", (cid,)).fetchone()
        self.db.execute(
            """INSERT INTO captures(id, device_id, start_ms, end_ms, duration_ms, time_zone, sample_rate, bitrate_bps, text_received_at)
               VALUES(?,?,?,?,?,?,?,?,?)
               ON CONFLICT(id) DO UPDATE SET start_ms=excluded.start_ms, end_ms=excluded.end_ms, duration_ms=excluded.duration_ms,
                 time_zone=excluded.time_zone, sample_rate=excluded.sample_rate, bitrate_bps=excluded.bitrate_bps,
                 text_received_at=excluded.text_received_at, device_id=COALESCE(captures.device_id, excluded.device_id)""",
            (cid, device_id, start, end, c.get("durationMs"), _tz(c.get("timeZone")), c.get("sampleRate"), c.get("bitrateBps"), now))
        # 手机的这一版和电脑上的按 (采集, startMs) 一句一句合(9.2;计划 B.2):第一遍跟手机的,重转的三样留好的
        from .speech.quality import pick
        stored = {a: (b, self._dec(body, f"seg/{cid}/{a}")) for a, b, body in self.db.execute(
            "SELECT start_ms, end_ms, body FROM segments WHERE capture_id=?", (cid,)).fetchall()}
        keep: set[int] = set()
        differs = False                                    # 电脑留了自己的、手机交来的不一样(S9 要告诉手机)
        spans = []
        for s in c.get("segments") or []:
            s0, s1 = int(s["startMs"]), int(s["endMs"])
            a0, a1 = start + s0, start + s1
            if any(_segment_hits(a0, a1, f0, f1) for f0, f1 in forgotten):
                continue
            body = {k: s.get(k) for k in PHONE_FIELDS + QWEN_FIELDS}
            _drop_stub(body)                               # 占位字不是转写:不收(9.2 合并表)
            old = stored.get(s0)
            if old is not None and old[0] == s1:           # 只有同一句(起止都一样)才接着用存着的重转;改了句子的按手机的来
                ob = old[1]
                if pick(ob, body) == "stored":
                    inc_q = (body.get("qwenText") or "").strip()
                    if inc_q and inc_q != (ob.get("qwenText") or "").strip():
                        differs = True
                    body.update({k: ob.get(k) for k in PC_FIELDS})
                    if ob.get("prev"):
                        body["prev"] = ob["prev"]
                elif ob.get("pcWin") and (body.get("qwenText") or "").strip() == (ob.get("qwenText") or "").strip() \
                        and body.get("qwenEngine") == ob.get("qwenEngine"):
                    body["pcWin"] = ob["pcWin"]            # 手机交回来的是电脑那一份:用过哪几截音频照旧记着
            keep.add(s0)
            if _best(body).strip():
                spans.append((s0, s1))
            lo, hi = _pc_env(body)
            self.db.execute("INSERT OR REPLACE INTO segments(capture_id, start_ms, end_ms, abs_start_ms, abs_end_ms, body, "
                            "pc_lo_abs, pc_hi_abs) VALUES(?,?,?,?,?,?,?,?)",
                            (cid, s0, s1, a0, a1, self._enc(body, f"seg/{cid}/{s0}"), lo, hi))
        for s0 in stored:                                   # 手机这一份里没有了的句子:删(手机是来源)
            if s0 not in keep:
                self.db.execute("DELETE FROM segments WHERE capture_id=? AND start_ms=?", (cid, s0))
        if differs:
            self.db.execute("INSERT INTO seg_changes(capture_id, at) VALUES(?, ?)", (cid, now))
        touches_forgotten = any(_overlaps(start, max(end, start + 1), f0, f1) for f0, f1 in forgotten)
        self._ledger_on_text(cid, start, _tz(c.get("timeZone")), spans, now, bool(c.get("hasAudio")), touches_forgotten)
        if touches_forgotten:
            audio = "forgotten"
        elif row and row[0]:
            audio = "have"
        else:
            audio = "need" if c.get("hasAudio") else "none"
        return CaptureResult(cid, "ok", audio)

    def _ledger_on_text(self, cid: str, start: int, tz: str | None, spans, now: int, has_audio: bool = True,
                        touches_forgotten: bool = False) -> None:
        """在事务里调用:手机交来(或者再交)了这条采集的字。账上没有就记一行 pending;句子变了:做完的回到 pending,
        正在做的只改散列(写的那一步看到不一样就不算做完,C2)。
        电脑上没有音频、音频又不会来的不记 pending(不然一直"等音频",进度里那几天永远做不完):手机说它没有音频 →
        skipped(no_audio)(手机后来又有了、或者音频到了,C16,照样回到 pending);碰到忘掉的时间段(音频永远不收)→
        skipped(forgotten)。"""
        from .speech.prep import spans_hash
        h = spans_hash(spans)
        day = day_key(start, tz)
        sha, audio_at = self.db.execute("SELECT audio_sha256, audio_received_at FROM captures WHERE id=?", (cid,)).fetchone()
        never = None
        if sha is None:
            never = "forgotten" if touches_forgotten else (None if has_audio else "no_audio")
        row = self.db.execute("SELECT state, spans_hash, skip_reason FROM asr_state WHERE capture_id=?", (cid,)).fetchone()
        if row is None:
            self.db.execute("INSERT INTO asr_state(capture_id, audio_sha256, first_seen_at, audio_at, day, lane, state, skip_reason, "
                            "spans_hash) VALUES(?,?,?,?,?,'bulk',?,?,?)",
                            (cid, sha, now, audio_at, day, "skipped" if never else "pending", never, h))
            return
        state, old_h, reason = row
        if never and state == "pending":
            self.db.execute("UPDATE asr_state SET state='skipped', skip_reason=?, spans_hash=?, day=?, batch_day=NULL "
                            "WHERE capture_id=?", (never, h, day, cid))
            return
        if sha is None and not never and state == "skipped" and reason == "no_audio":
            self.db.execute("UPDATE asr_state SET state='pending', skip_reason=NULL, spans_hash=?, day=?, attempts=0, "
                            "next_try_at=NULL, last_error=NULL WHERE capture_id=?", (h, day, cid))
            return
        if old_h == h:
            self.db.execute("UPDATE asr_state SET day=? WHERE capture_id=?", (day, cid))
            return
        if state in ("done", "failed") or (state == "skipped" and reason == "no_text"):
            self.db.execute("UPDATE asr_state SET state='pending', skip_reason=NULL, spans_hash=?, day=?, attempts=0, "
                            "next_try_at=NULL, last_error=NULL WHERE capture_id=?", (h, day, cid))
        else:
            self.db.execute("UPDATE asr_state SET spans_hash=?, day=? WHERE capture_id=?", (h, day, cid))

    def _drop_capture(self, cid: str):
        row = self.db.execute("SELECT audio_path FROM captures WHERE id=?", (cid,)).fetchone()
        if row and row[0]:
            _unlink(self.root / row[0])
        self.db.execute("DELETE FROM segments WHERE capture_id=?", (cid,))
        self.db.execute("DELETE FROM captures WHERE id=?", (cid,))
        self.db.execute("DELETE FROM asr_state WHERE capture_id=?", (cid,))
        self._drop_upload(cid)
        if self._index is not None:
            self._index.remove_prefix("segment", cid + ":")

    def segments(self, capture_id: str) -> list[dict]:
        """给测试和以后(第 4 步第 3 段)用:解密后的转写段。"""
        with self.lock:
            rows = self.db.execute("SELECT start_ms, end_ms, body FROM segments WHERE capture_id=? ORDER BY start_ms",
                                   (capture_id,)).fetchall()
            return [{"startMs": a, "endMs": b, **self._dec(body, f"seg/{capture_id}/{a}")} for a, b, body in rows]

    # ---- 音频:一块一块传,断了接着传 ----

    def put_audio_chunk(self, capture_id: str, offset: int, total: int, sha256: str, chunk: bytes) -> dict:
        cid = _id(capture_id)
        if not (0 < total <= MAX_AUDIO_BYTES):
            raise ArchiveError("total out of range")
        sha256 = sha256.lower()
        if len(sha256) != 64 or any(ch not in "0123456789abcdef" for ch in sha256):
            raise ArchiveError("bad sha256")
        with self.lock:
            row = self.db.execute("SELECT start_ms, end_ms, audio_path FROM captures WHERE id=?", (cid,)).fetchone()
            if row is None:
                return {"error": "unknown_capture"}
            if row[2]:
                return {"received": total, "done": True}
            if any(_overlaps(row[0], max(row[1], row[0] + 1), f0, f1) for f0, f1 in self._forgotten()):
                self._drop_upload(cid)
                return {"error": "forgotten"}
            up = self.db.execute("SELECT total, sha256, received FROM uploads WHERE capture_id=?", (cid,)).fetchone()
            if up and (up[0] != total or up[1] != sha256):
                self._drop_upload(cid)             # 手机那边的文件变了:从头来
                up = None
            received = up[2] if up else 0
            if offset != received:
                return {"error": "offset", "received": received}
            if received + len(chunk) > total:
                raise ArchiveError("chunk past total")
            part = self._part(cid)
            part.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
            sealed = _seal(self.key, chunk, f"part/{cid}/{offset}")
            with open(part, "ab") as f:
                os.chmod(part, 0o600)
                f.write(struct.pack(">I", len(sealed)) + sealed)
            received += len(chunk)
            self.db.execute("INSERT OR REPLACE INTO uploads VALUES(?,?,?,?)", (cid, total, sha256, received))
            if received < total:
                return {"received": received, "done": False}
            r = self._finish_upload(cid, row[0], total, sha256)
        if r.get("done") and self.on_audio is not None:
            try:
                self.on_audio(self.person_id, cid)          # 叫醒重转(它自己决定什么时候做)
            except Exception:  # noqa: BLE001
                pass
        return r

    def _finish_upload(self, cid: str, start_ms: int, total: int, sha256: str) -> dict:
        part = self._part(cid)
        data = bytearray()
        with open(part, "rb") as f:
            while head := f.read(4):
                (n,) = struct.unpack(">I", head)
                data += _open(self.key, f.read(n), f"part/{cid}/{len(data)}")
        if len(data) != total or hashlib.sha256(data).hexdigest() != sha256:
            self._drop_upload(cid)
            return {"error": "checksum", "received": 0}
        t = datetime.fromtimestamp(start_ms / 1000, tz=timezone.utc)
        rel = f"audio/{t:%Y/%m/%d}/{cid}.opus.enc"
        dest = self.root / rel
        dest.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        tmp = dest.with_suffix(".tmp")
        with open(tmp, "wb") as f:
            os.chmod(tmp, 0o600)
            f.write(_seal(self.key, bytes(data), f"audio/{cid}"))
        os.replace(tmp, dest)
        now = _now()
        self.db.execute("BEGIN IMMEDIATE")
        try:
            self.db.execute("UPDATE captures SET audio_path=?, audio_size=?, audio_sha256=?, audio_received_at=? WHERE id=?",
                            (rel, total, sha256, now, cid))
            # 重转的账:音频到了。做完的(用的是别的音频)、没等到音频的(C16:手机晚交的)回到 pending
            led = self.db.execute("SELECT state, audio_sha256, skip_reason FROM asr_state WHERE capture_id=?", (cid,)).fetchone()
            if led is None:
                st_, tz_ = self.db.execute("SELECT start_ms, time_zone FROM captures WHERE id=?", (cid,)).fetchone()
                self.db.execute("INSERT INTO asr_state(capture_id, audio_sha256, first_seen_at, audio_at, day, lane, state, spans_hash) "
                                "VALUES(?,?,?,?,?,'bulk','pending',?)", (cid, sha256, now, now, day_key(st_, tz_), self._spans_hash_of(cid)))
            else:
                state, old_sha, reason = led
                again = (state in ("done", "failed") and old_sha != sha256) or (state == "skipped" and reason == "no_audio")
                self.db.execute("UPDATE asr_state SET audio_sha256=?, audio_at=?" +
                                (", state='pending', skip_reason=NULL, attempts=0, next_try_at=NULL, last_error=NULL" if again else "") +
                                " WHERE capture_id=?", (sha256, now, cid))
            self.db.execute("COMMIT")
        except BaseException:
            self.db.execute("ROLLBACK")
            raise
        self._drop_upload(cid)
        return {"received": total, "done": True}

    def _part(self, cid: str) -> Path:
        return self.root / "incoming" / f"{cid}.part"

    def _drop_upload(self, cid: str):
        _unlink(self._part(cid))
        self.db.execute("DELETE FROM uploads WHERE capture_id=?", (cid,))

    def audio(self, capture_id: str) -> bytes | None:
        with self.lock:
            row = self.db.execute("SELECT audio_path FROM captures WHERE id=?", (capture_id,)).fetchone()
        if not row or not row[0]:
            return None
        return _open(self.key, (self.root / row[0]).read_bytes(), f"audio/{capture_id}")

    def audio_sha256(self, capture_id: str) -> str | None:
        """这段录音现在存着的音频的 sha256(没有音频、忘掉了的:None)。网页拿它当缓存的钥匙,换了音频就不会放旧的。"""
        with self.lock:
            row = self.db.execute("SELECT audio_path, audio_sha256 FROM captures WHERE id=?", (capture_id,)).fetchone()
        return row[1] if row and row[0] and row[1] else None

    # ---- 笔记、页面、链接 ----

    def put_records(self, notes: list[dict], pages: list[dict], links: list[dict], turns: list[dict] | None = None) -> dict:
        out = {"notes": [], "pages": [], "assistantTurns": []}
        with self.lock, self._tx():
            forgotten = self._forgotten()
            for t in turns or []:
                out["assistantTurns"].append(self._put_turn(t, forgotten))
            for n in notes:
                out["notes"].append(self._put_note(n, forgotten))
            for p in pages:
                out["pages"].append(self._put_page(p))
            touched = {(l["fromKind"], _id(l["fromId"])) for l in links}
            for kind, rid in touched:
                self.db.execute("DELETE FROM links WHERE from_kind=? AND from_id=?", (kind, rid))
            for l in links:
                self.db.execute("INSERT OR IGNORE INTO links VALUES(?,?,?,?,?)",
                                (str(l["fromKind"]), _id(l["fromId"]), str(l["relation"]), str(l["toKind"]), _id(l["toId"])))
            if self._index is not None:
                # 规则 6 可能顺带删了别的笔记、自然键替换可能删了别的页面:简单起见,笔记和页面整组重建(数量少)
                self._index_notes_and_pages()
        return out

    def _put_note(self, n: dict, forgotten) -> dict:
        nid = _id(n.get("id"))
        start, end, updated = int(n["startMs"]), int(n["endMs"]), int(n["updatedAt"])
        deleted = n.get("deletedAt")
        if deleted is None and any(_overlaps(start, end, f0, f1) for f0, f1 in forgotten):
            return {"id": nid, "result": "forgotten", "updatedAt": updated}
        cur = self.db.execute("SELECT updated_at FROM notes WHERE id=?", (nid,)).fetchone()
        if cur and cur[0] > updated:
            return {"id": nid, "result": "stale", "updatedAt": updated}
        if deleted is None and n.get("provisional") and not n.get("userEdited") and self.db.execute(
                "SELECT 1 FROM notes WHERE id<>? AND start_ms<? AND end_ms>? AND origin='pc' AND user_edited=0 AND deleted_at IS NULL",
                (nid, end, start)).fetchone():
            # 手机在电脑够不着时先写的临时稿,电脑已经写了正式的:不收(电脑那一版会回到手机,换掉它)
            return {"id": nid, "result": "superseded", "updatedAt": updated}
        self._mark_day(day_key(start, self._tz_at(start)))     # 日摘要要跟着笔记变
        if deleted is None:
            # 规则 6:新的这条替换和它重叠的、生成的旧笔记(用户改过的和墓碑不动)
            for (old,) in self.db.execute(
                    "SELECT id FROM notes WHERE id<>? AND start_ms<? AND end_ms>? AND user_edited=0 AND deleted_at IS NULL",
                    (nid, end, start)).fetchall():
                self._delete_note(old)
        body = None if deleted is not None else self._enc(n, f"note/{nid}")
        self.db.execute("INSERT OR REPLACE INTO notes(id, start_ms, end_ms, updated_at, deleted_at, user_edited, body, origin) "
                        "VALUES(?,?,?,?,?,?,?,NULL)",
                        (nid, start, end, updated, deleted, 1 if n.get("userEdited") else 0, body))
        if deleted is not None:
            self.db.execute("DELETE FROM links WHERE (from_kind='note' AND from_id=?) OR (to_kind='note' AND to_id=?)", (nid, nid))
        return {"id": nid, "result": "ok", "updatedAt": updated}

    def _put_turn(self, t: dict, forgotten) -> dict:
        """AAC 说的一条话。说话的时间、回答的那一轮、看过的任何一段记录碰到忘掉的时间段就不收(§5a)。"""
        tid = _id(t.get("id"))
        start, end, updated = int(t["startMs"]), int(t["endMs"]), int(t["updatedAt"])
        rs, re_ = t.get("replyToStartMs"), t.get("replyToEndMs")
        spans = _spans(t.get("sources"))
        def hit(a, b):
            return any(_segment_hits(a, b, f0, f1) for f0, f1 in forgotten)
        if hit(start, end) or (rs is not None and re_ is not None and hit(int(rs), int(re_))) or any(hit(a, b) for a, b in spans):
            return {"id": tid, "result": "forgotten", "updatedAt": updated}
        cur = self.db.execute("SELECT updated_at FROM assistant_turns WHERE id=?", (tid,)).fetchone()
        if cur and cur[0] > updated:
            return {"id": tid, "result": "stale", "updatedAt": updated}
        self._mark_day(day_key(start, self._tz_at(start)))     # 那一天的笔记要看得到它
        self.db.execute(
            "INSERT OR REPLACE INTO assistant_turns(id, thread_id, seq, start_ms, end_ms, reply_start_ms, reply_end_ms, sources, updated_at, body) "
            "VALUES(?,?,?,?,?,?,?,?,?,?)",
            (tid, str(t.get("threadId") or ""), int(t.get("seq") or 0), start, end,
             None if rs is None else int(rs), None if re_ is None else int(re_),
             json.dumps(spans), updated, self._enc(t, f"turn/{tid}")))
        return {"id": tid, "result": "ok", "updatedAt": updated}

    def assistant_turns(self, from_ms: int = 0, to_ms: int = 2**62) -> list[dict]:
        """和这段时间有交集的 AAC 说的话(解密后的整条),按时间。"""
        with self.lock:
            rows = self.db.execute("SELECT id, body FROM assistant_turns WHERE start_ms<=? AND end_ms>=? ORDER BY start_ms",
                                   (to_ms, from_ms)).fetchall()
        return [self._dec(b, f"turn/{tid}") for tid, b in rows]

    def assistant_turn(self, tid: str) -> dict | None:
        with self.lock:
            row = self.db.execute("SELECT body FROM assistant_turns WHERE id=?", (tid,)).fetchone()
        return self._dec(row[0], f"turn/{tid}") if row else None

    def _turns_to_forget(self, f0: int, f1: int) -> list[tuple[str, int, int]]:
        """§5a 第 9.6 节的五条(和手机的 Forgetter.assistantTurnsToForget 一样)。返回 (id, start, end)。"""
        rows = self.db.execute("SELECT id, thread_id, seq, start_ms, end_ms, reply_start_ms, reply_end_ms, sources FROM assistant_turns").fetchall()
        spans = {r[0]: _spans(r[7]) for r in rows}
        out: set[str] = set()
        for tid, _th, _seq, a, b, rs, re_, _src in rows:
            if (_segment_hits(a, b, f0, f1) or (rs is not None and re_ is not None and _segment_hits(rs, re_, f0, f1))
                    or any(_segment_hits(x, y, f0, f1) for x, y in spans[tid])):
                out.add(tid)
        while True:
            before = len(out)
            gone = [r for r in rows if r[0] in out]
            first: dict[str, int] = {}
            for r in gone:
                first[r[1]] = min(first.get(r[1], 1 << 30), r[2])
            for r in rows:
                if r[0] not in out and first.get(r[1], 1 << 30) < r[2]:
                    out.add(r[0])
            for r in rows:
                if r[0] not in out and any(_segment_hits(x, y, g[3], g[4] + 1) for g in gone for x, y in spans[r[0]]):
                    out.add(r[0])
            if len(out) == before:
                return [(r[0], r[3], r[4]) for r in rows if r[0] in out]

    def _delete_note(self, nid: str):
        self.db.execute("DELETE FROM notes WHERE id=?", (nid,))
        self.db.execute("DELETE FROM links WHERE (from_kind='note' AND from_id=?) OR (to_kind='note' AND to_id=?)", (nid, nid))

    def _put_page(self, p: dict) -> dict:
        pid = _id(p.get("id"))
        updated = int(p["updatedAt"])
        cur = self.db.execute("SELECT updated_at FROM pages WHERE id=?", (pid,)).fetchone()
        if cur and cur[0] > updated:
            return {"id": pid, "result": "stale", "updatedAt": updated}
        deleted = p.get("deletedAt")
        # 自然键 (kind, key) 相同而 id 不同:手机上这一页换了 id(比如忘掉后重写),旧的那页拿掉
        self.db.execute("DELETE FROM pages WHERE kind=? AND page_key=? AND id<>? AND user_edited=0",
                        (str(p["kind"]), str(p["pageKey"]), pid))
        body = None if deleted is not None else self._enc(p, f"page/{pid}")
        if (not p.get("userEdited") and p.get("provisional") and self.db.execute(
                "SELECT 1 FROM pages WHERE kind=? AND page_key=? AND id<>? AND origin='pc' AND user_edited=0 AND deleted_at IS NULL",
                (str(p["kind"]), str(p["pageKey"]), pid)).fetchone()):
            return {"id": pid, "result": "superseded", "updatedAt": updated}
        self.db.execute("INSERT OR REPLACE INTO pages(id, kind, page_key, start_ms, end_ms, updated_at, deleted_at, user_edited, body, origin) "
                        "VALUES(?,?,?,?,?,?,?,?,?,NULL)",
                        (pid, str(p["kind"]), str(p["pageKey"]), p.get("startMs"), p.get("endMs"), updated, deleted,
                         1 if p.get("userEdited") else 0, body))
        return {"id": pid, "result": "ok", "updatedAt": updated}

    def note(self, nid: str) -> dict | None:
        with self.lock:
            row = self.db.execute("SELECT body, deleted_at FROM notes WHERE id=?", (nid,)).fetchone()
        if row is None:
            return None
        return {"id": nid, "deletedAt": row[1]} if row[0] is None else self._dec(row[0], f"note/{nid}")

    # ---- 忘掉 ----

    def forget(self, spans: list[dict]) -> list[str]:
        """照 records.md §5a 的判定表删自己这一份。返回照办了的记号 id(已经有的也算)。"""
        done = []
        self._forgot_cids: list[str] = []
        with self.lock, self._tx():
            for s in spans:
                sid = _id(s.get("id"))
                f0, f1 = int(s["startMs"]), int(s["endMs"])
                if f1 <= f0:
                    raise ArchiveError("empty span")
                if self.db.execute("SELECT 1 FROM forgotten WHERE id=?", (sid,)).fetchone():
                    done.append(sid)
                    continue
                self._apply_forget(f0, f1)
                self.db.execute("INSERT INTO forgotten VALUES(?,?,?,?,?)", (sid, f0, f1, s.get("createdAt"), _now()))
                self._drop_index()          # 内存里的分词文本也要扔掉;下次查询时重建
                done.append(sid)
        with self.lock:
            self.db.execute("PRAGMA wal_checkpoint(TRUNCATE)")   # 日志里的旧内容一起清掉
            for d in {r[0] for r in self.db.execute("SELECT day FROM asr_batches")}:
                self._maybe_close_batch(d)                     # 批里的采集被忘掉了:批可能就做完了
        cids, self._forgot_cids = list(dict.fromkeys(self._forgot_cids)), []
        if cids and self.on_forget is not None:
            try:
                self.on_forget(self.person_id, cids)          # 重转:这几条在做的作业取消、准备好的音频扔掉
            except Exception:  # noqa: BLE001
                pass
        return done

    def _apply_forget(self, f0: int, f1: int):
        days: set[str] = set()
        # 转写段
        for cid, a0, a1, tz in self.db.execute(
                "SELECT s.capture_id, s.abs_start_ms, s.abs_end_ms, c.time_zone FROM segments s JOIN captures c ON c.id=s.capture_id "
                "WHERE s.abs_start_ms < ?", (f1,)).fetchall():
            if _segment_hits(a0, a1, f0, f1):
                self.db.execute("DELETE FROM segments WHERE capture_id=? AND abs_start_ms=?", (cid, a0))
                days.add(day_key(a0, tz))
        # 电脑重转的字:句子自己不在这段时间里,可是它用过的音频(放宽的、从上一条采集接过来的)碰到了 →
        # 电脑那一份不要了(prev 没碰到的放回 prev,不然清空,剩手机的字);这条采集回到 pending,下一遍躲开这段时间
        for cid, a, abs0, body, tz in self.db.execute(
                "SELECT s.capture_id, s.start_ms, s.abs_start_ms, s.body, c.time_zone FROM segments s "
                "JOIN captures c ON c.id=s.capture_id WHERE s.pc_lo_abs IS NOT NULL AND s.pc_lo_abs < ? AND s.pc_hi_abs > ?",
                (f1, f0)).fetchall():
            seg = self._dec(body, f"seg/{cid}/{a}")
            span = [(f0, f1)]
            prev = seg.get("prev") if isinstance(seg.get("prev"), dict) else None
            if _wins_hit(_wins(seg.get("pcWin")), span):
                seg.pop("prev", None)
                if prev is not None and (prev.get("qwenText") or "").strip() and not _wins_hit(_wins(prev.get("pcWin")), span):
                    seg.update({k: prev.get(k) for k in PC_FIELDS})
                else:
                    seg.update({k: None for k in PC_FIELDS})
            elif prev is not None and _wins_hit(_wins(prev.get("pcWin")), span):
                seg.pop("prev", None)                       # 撤回时放回去的那一份也有那段时间的话:扔掉
            else:
                continue
            self._set_seg(cid, a, seg)
            self.db.execute("INSERT INTO seg_changes(capture_id, at) VALUES(?, ?)", (cid, _now()))
            self.db.execute("UPDATE asr_state SET state='pending', work_key=NULL, attempts=0, next_try_at=NULL, last_error=NULL "
                            "WHERE capture_id=? AND state IN ('done','failed') AND audio_sha256 IS NOT NULL", (cid,))
            days.add(day_key(abs0, tz))
            self._forgot_cids.append(cid)                   # 在做的也取消(它准备好的音频可能有那段时间)
        # AAC 说的话(CONV-15):照五条删;和它们说话的时间重叠的笔记一起删、重写
        turn_spans = []
        for tid, a, b in self._turns_to_forget(f0, f1):
            self.db.execute("DELETE FROM assistant_turns WHERE id=?", (tid,))
            days.add(day_key(a, self._tz_at(a)))
            turn_spans.append((a, max(b, a + 1)))
        # 笔记:严格重叠的,包括用户改过的,真删不留墓碑;已有的墓碑不动
        notes = self.db.execute("SELECT id, start_ms FROM notes WHERE start_ms<? AND end_ms>? AND deleted_at IS NULL", (f1, f0)).fetchall()
        for a, b in turn_spans:
            notes += self.db.execute("SELECT id, start_ms FROM notes WHERE start_ms<? AND end_ms>? AND deleted_at IS NULL", (b, a)).fetchall()
        notes = list(dict.fromkeys(notes))
        note_ids = {nid for nid, _ in notes}
        for nid, start in notes:
            days.add(day_key(start, self._tz_at(start)))
        # 页面:链接到这些笔记的(哪个方向都算),和这些天的日页面
        page_ids = set()
        for nid in note_ids:
            for (pid,) in self.db.execute(
                    "SELECT from_id FROM links WHERE from_kind='page' AND to_kind='note' AND to_id=? "
                    "UNION SELECT to_id FROM links WHERE to_kind='page' AND from_kind='note' AND from_id=?", (nid, nid)):
                page_ids.add(pid)
        for nid in note_ids:
            self._delete_note(nid)
        days.add(day_key(f0, self._tz_at(f0)))
        days.add(day_key(max(f0, f1 - 1), self._tz_at(f1 - 1)))
        for d in days:
            self._mark_day(d)
            for (pid,) in self.db.execute("SELECT id FROM pages WHERE kind='day' AND page_key=?", (d,)):
                page_ids.add(pid)
        for pid in page_ids:
            self.db.execute("DELETE FROM pages WHERE id=?", (pid,))
            self.db.execute("DELETE FROM links WHERE (from_kind='page' AND from_id=?) OR (to_kind='page' AND to_id=?)", (pid, pid))
        # 音频:和这段时间有交集的切片整片删;删完既没音频也没转写段的采集整行删
        for cid, start, end, path in self.db.execute(
                "SELECT id, start_ms, end_ms, audio_path FROM captures WHERE start_ms<? AND end_ms>=?", (f1, f0)).fetchall():
            if not _overlaps(start, max(end, start + 1), f0, f1):
                continue
            if path:
                _unlink(self.root / path)
            self._drop_upload(cid)
            self.db.execute("UPDATE captures SET audio_path=NULL, audio_size=NULL, audio_sha256=NULL WHERE id=?", (cid,))
            # 重转的账(C4):音频整片删了,这条采集不再重转;连采集也删了的,账上那一行一起删
            self.db.execute("UPDATE asr_state SET state='skipped', skip_reason='forgotten', audio_sha256=NULL, batch_day=NULL "
                            "WHERE capture_id=?", (cid,))
            self._forgot_cids.append(cid)
            if not self.db.execute("SELECT 1 FROM segments WHERE capture_id=? LIMIT 1", (cid,)).fetchone():
                self.db.execute("DELETE FROM captures WHERE id=?", (cid,))
                self.db.execute("DELETE FROM asr_state WHERE capture_id=?", (cid,))

    # ---- 写笔记那边用的(notewriter.py) ----

    def _mark_day(self, day: str):
        self.db.execute("INSERT INTO dirty_days VALUES(?,?) ON CONFLICT(day) DO UPDATE SET since=excluded.since", (day, _now()))

    def _mark_days_of_capture(self, cid: str):
        tz = (self.db.execute("SELECT time_zone FROM captures WHERE id=?", (cid,)).fetchone() or (None,))[0]
        for (a0,) in self.db.execute("SELECT DISTINCT abs_start_ms FROM segments WHERE capture_id=?", (cid,)).fetchall():
            self._mark_day(day_key(a0, tz))

    def dirty_days(self) -> list[tuple[str, int]]:
        """有新转写(或者笔记、忘掉)要重新看的那几天,新的在前。"""
        with self.lock:
            return list(self.db.execute("SELECT day, since FROM dirty_days ORDER BY day DESC"))

    def clear_dirty(self, day: str, since: int):
        """这一天看完了。看的这段时间里又有新东西进来(since 变了)就不清。"""
        with self.lock:
            self.db.execute("DELETE FROM dirty_days WHERE day=? AND since=?", (day, since))

    def settings(self) -> dict:
        with self.lock:
            row = self.db.execute("SELECT v FROM meta WHERE k='settings'").fetchone()
        return json.loads(row[0]) if row else {}

    def set_settings(self, settings: dict):
        """这个成员手机上的选择(HH-6),比如允不允许远程模型写笔记。只存认得的几项。"""
        keep = {k: bool(settings[k]) for k in ("notesRemoteAllowed", "askRemoteAllowed") if k in settings}
        if settings.get("archive") in LEVELS:      # HH-12:给这台电脑多少(full 整份归档 / processing 只处理不留)
            keep["archive"] = settings["archive"]
        if not keep:
            return
        with self.lock:
            merged = {**(json.loads(r[0]) if (r := self.db.execute("SELECT v FROM meta WHERE k='settings'").fetchone()) else {}), **keep}
            self.db.execute("INSERT OR REPLACE INTO meta VALUES('settings', ?)", (json.dumps(merged),))

    def meta(self, k: str) -> str | None:
        with self.lock:
            row = self.db.execute("SELECT v FROM meta WHERE k=?", (k,)).fetchone()
        return row[0] if row else None

    def set_meta(self, k: str, v: str):
        with self.lock:
            self.db.execute("INSERT OR REPLACE INTO meta VALUES(?,?)", (k, v))

    def lines_between(self, from_ms: int, to_ms: int) -> list[dict]:
        """开始时刻在 [from_ms, to_ms) 里的转写段(空白的也要:它们决定段的边界),带录音时的时区。"""
        with self.lock:
            rows = self.db.execute(
                "SELECT s.capture_id, s.start_ms, s.abs_start_ms, s.abs_end_ms, s.body, c.time_zone FROM segments s "
                "JOIN captures c ON c.id=s.capture_id WHERE s.abs_start_ms >= ? AND s.abs_start_ms < ? ORDER BY s.abs_start_ms",
                (from_ms, to_ms)).fetchall()
            # 电脑的重转开着时(9.4):这条采集还在账上等着(文字到电脑不到 24 小时)、或者在开着的批里,也算"还在等"
            waiting: set[str] = set()
            awaits = self.ledger_awaits
            if rows and awaits is not None and awaits():
                cids = sorted({r[0] for r in rows})
                since = _now() - FRESH_MS
                for i in range(0, len(cids), 500):
                    part = cids[i:i + 500]
                    waiting.update(r[0] for r in self.db.execute(
                        f"SELECT capture_id FROM asr_state WHERE capture_id IN ({','.join('?' * len(part))}) AND "
                        f"((state IN ('pending','running') AND first_seen_at >= ? AND audio_sha256 IS NOT NULL) "
                        f"OR batch_day IS NOT NULL)", (*part, since)))
            out = []
            for cid, a, abs0, abs1, body, tz in rows:
                seg = self._dec(body, f"seg/{cid}/{a}")
                better = (seg.get("qwenText") or "").strip()
                out.append({"startMs": abs0, "endMs": max(abs1, abs0), "text": better or (seg.get("text") or ""),
                            "stamp": int(seg.get("qwenAt") or 0) if better else 0,
                            "awaiting": (bool(seg.get("needsQwen")) and not seg.get("qwenAt")) or cid in waiting, "tz": tz})
            return out

    # ---- 电脑的归档重转(S5 的一部分;speech/repass.py 用;只有时间和数,手机的字只在进程里给 sanity 数数) ----

    def repass_input(self, cid: str, carry_gap_ms: int = 2000):
        """准备重转一条采集要的东西(prep.RepassInput);采集没了、归档关了返回 None。"""
        from .speech.prep import Prev, RepassInput, Sentence
        with self.lock:
            if self.closed:
                return None
            row = self.db.execute("SELECT device_id, start_ms, end_ms, duration_ms, time_zone, audio_sha256 FROM captures WHERE id=?",
                                  (cid,)).fetchone()
            led = self.db.execute("SELECT first_seen_at, day, spans_hash FROM asr_state WHERE capture_id=?", (cid,)).fetchone()
            if row is None or led is None:
                return None
            dev, start, end, dur, tz, sha = row
            dur = int(dur if dur is not None else max(0, end - start))
            sents = []
            for a, b, body in self.db.execute("SELECT start_ms, end_ms, body FROM segments WHERE capture_id=? ORDER BY start_ms",
                                              (cid,)).fetchall():
                seg = self._dec(body, f"seg/{cid}/{a}")
                t = (seg.get("text") or "").strip() or (seg.get("qwenText") or "").strip()
                if t:
                    sents.append(Sentence(int(a), int(b), t))
            avoid = self._avoid(start, start + dur)
            prev = None
            nxt = False
            if dev and carry_gap_ms > 0:
                p = self.db.execute(
                    "SELECT id, start_ms, end_ms, duration_ms, audio_sha256 FROM captures WHERE device_id=? AND id<>? AND "
                    "end_ms>? AND end_ms<? AND audio_sha256 IS NOT NULL ORDER BY end_ms DESC LIMIT 1",
                    (dev, cid, start - carry_gap_ms, start + carry_gap_ms)).fetchone()
                if p is not None and p[4]:
                    pdur = int(p[3] if p[3] is not None else max(0, p[2] - p[1]))
                    # 尾巴从它最后一句**有字的**结束起(和那一句不往后放宽对得上;后面没字的句子也在尾巴里)
                    tail = 0
                    for b, body, a in self.db.execute("SELECT end_ms, body, start_ms FROM segments WHERE capture_id=?", (p[0],)):
                        if int(b) > tail and self._seg_text(p[0], a, body):
                            tail = int(b)
                    prev = Prev(p[0], p[4], pdur, min(pdur, tail), self._avoid(p[1], p[1] + pdur))
                nxt = self._next_takes_tail(cid, dev, end, carry_gap_ms)
            return RepassInput(cid=cid, device_id=dev, capture_start_ms=int(start), duration_ms=dur, audio_sha256=sha,
                               day=led[1], first_seen_at=int(led[0]), spans_hash=led[2] or "", sentences=sents, avoid=avoid,
                               prev=prev, next_carries=bool(nxt))

    def _seg_text(self, cid: str, a: int, body: bytes) -> str:
        seg = self._dec(body, f"seg/{cid}/{a}")
        return (seg.get("text") or "").strip() or (seg.get("qwenText") or "").strip()

    def _next_takes_tail(self, cid: str, dev: str, end: int, gap: int) -> bool:
        """在锁里调用:同一部手机的下一条采集会不会真的把这条的尾巴接过去(和 cut_items 接上的条件一样):
        它有音频、上一条找到的正是这一条、它从 0 开始的那一句有字、那一句不碰忘掉的时间或者 AAC 说的话。"""
        for ncid, nstart, ndur, nend in self.db.execute(
                "SELECT id, start_ms, duration_ms, end_ms FROM captures WHERE device_id=? AND id<>? AND start_ms>? AND start_ms<? "
                "AND audio_sha256 IS NOT NULL", (dev, cid, end - gap, end + gap)).fetchall():
            back = self.db.execute("SELECT id FROM captures WHERE device_id=? AND id<>? AND end_ms>? AND end_ms<? AND "
                                   "audio_sha256 IS NOT NULL ORDER BY end_ms DESC LIMIT 1",
                                   (dev, ncid, nstart - gap, nstart + gap)).fetchone()
            if back is None or back[0] != cid:
                continue
            first = None                                   # 它第一句有字的
            for a, b, body in self.db.execute("SELECT start_ms, end_ms, body FROM segments WHERE capture_id=? ORDER BY start_ms",
                                              (ncid,)).fetchall():
                if self._seg_text(ncid, a, body):
                    first = (int(a), int(b))
                    break
            if first is None or first[0] != 0:
                continue
            e0 = max(first[1], 1)
            nd = int(ndur if ndur is not None else max(0, nend - nstart))
            if any(x < e0 and 0 < y for x, y, _k in self._avoid(nstart, nstart + nd)):
                continue
            return True
        return False

    def _avoid(self, a: int, b: int) -> list[tuple[int, int, str]]:
        """[a, b) 里不转的时间,相对 a:忘掉的时间段,AAC 说话的时间 + 300 毫秒(8.3;宁可多躲)。"""
        from .speech.prep import AAC_TAIL_MS
        out = []
        for f0, f1 in self._forgotten():
            if f0 < b and a < f1:
                out.append((max(0, f0 - a), min(b, f1) - a, "forgotten"))
        for t0, t1 in self.db.execute("SELECT start_ms, end_ms FROM assistant_turns WHERE start_ms<? AND end_ms+?>?",
                                      (b, AAC_TAIL_MS, a)).fetchall():
            out.append((max(0, t0 - a), min(b, max(t1, t0) + AAC_TAIL_MS) - a, "aac"))
        return out

    def write_pc_segments(self, cid: str, audio_sha256: str, spans_hash: str, results: list[dict], engine_id: str,
                          engine_key: str, node: str, work_key: str, speech_ms: int, suspicious: int = 0,
                          now: int | None = None, prev: tuple[str, str] | None = None) -> dict:
        """把电脑的重转写进去(9.2;计划 B.2、C2、C3、C7)。results = [{startMs, endMs, text, lo, hi, carry}](sanity 过了的;
        lo、hi = 这条采集里真正用了的那一截,相对采集开始;carry = 从上一条采集接过来的那一截 [a, b],相对上一条的开始;
        没给 lo、hi 就当是句子自己的起止)。prev = (上一条采集, 它当时的音频散列),有 carry 时要给。
        一个事务里再查一遍:采集还在、音频还是这一份、句子 (startMs, endMs) 原样还在、**真正用了的每一截音频**(放宽的、
        接过来的)都没碰到忘掉的时间段、接过来的那条采集的音频还是那一份;存着的重转比这个好(quality.pick)就不动。
        用了哪几截记在正文的 pcWin 里(以后忘掉一段时间时按它找)。返回 {"outcome", "changed", "kept", "dropped", "moved"}(只有数)。"""
        from .speech.quality import pick
        now = now or _now()
        out = {"outcome": "done", "changed": 0, "kept": 0, "dropped": 0, "moved": 0}
        with self.lock:
            if self.closed:
                return {**out, "outcome": "closed"}
            self.db.execute("BEGIN IMMEDIATE")
            try:
                cap = self.db.execute("SELECT start_ms, end_ms, time_zone, audio_sha256 FROM captures WHERE id=?", (cid,)).fetchone()
                led = self.db.execute("SELECT spans_hash, first_seen_at, batch_day, state FROM asr_state WHERE capture_id=?",
                                      (cid,)).fetchone()
                if cap is None or led is None:
                    self.db.execute("DELETE FROM asr_state WHERE capture_id=?", (cid,))
                    self.db.execute("COMMIT")
                    return {**out, "outcome": "gone"}
                start, end, tz, sha = cap
                forgotten = self._forgotten()
                if sha is None:
                    hit = any(_overlaps(start, max(end, start + 1), f0, f1) for f0, f1 in forgotten)
                    self.db.execute("UPDATE asr_state SET state=?, skip_reason=?, audio_sha256=NULL WHERE capture_id=?",
                                    ("skipped", "forgotten", cid) if hit else ("pending", None, cid))
                    self.db.execute("COMMIT")
                    return {**out, "outcome": "forgotten" if hit else "no_audio"}
                if sha != audio_sha256:
                    self.db.execute("UPDATE asr_state SET state='pending', audio_sha256=? WHERE capture_id=?", (sha, cid))
                    self.db.execute("COMMIT")
                    return {**out, "outcome": "new_audio"}
                eng = f"pc/{engine_id}"
                touched_days: set[str] = set()
                prev_start = None                          # 上一条采集还在、音频还是那一份时它的开始
                if prev is not None:
                    pr = self.db.execute("SELECT start_ms, audio_sha256 FROM captures WHERE id=?", (prev[0],)).fetchone()
                    if pr is not None and pr[1] is not None and pr[1] == prev[1]:
                        prev_start = int(pr[0])
                for r in results:
                    s0, s1, text = int(r["startMs"]), int(r["endMs"]), str(r.get("text") or "").strip()
                    a0, a1 = start + s0, start + s1
                    if any(_segment_hits(a0, a1, f0, f1) for f0, f1 in forgotten):
                        out["dropped"] += 1
                        continue
                    lo, hi = int(r.get("lo", s0)), int(r.get("hi", s1))
                    wins = [(start + lo, start + max(hi, lo + 1))]
                    if r.get("carry"):
                        if prev_start is None:              # 接过来的那条采集被忘掉、换了音频:这一句不写
                            out["dropped"] += 1
                            continue
                        ca, cb = int(r["carry"][0]), int(r["carry"][1])
                        wins.append((prev_start + ca, prev_start + max(cb, ca + 1)))
                    if _wins_hit(wins, forgotten):
                        out["dropped"] += 1
                        continue
                    seg_row = self.db.execute("SELECT end_ms, body FROM segments WHERE capture_id=? AND start_ms=?", (cid, s0)).fetchone()
                    if seg_row is None or seg_row[0] != s1:
                        out["moved"] += 1                    # 手机改了这一句(C2):不写,下一遍按新的做
                        continue
                    if not text:
                        continue
                    aad = f"seg/{cid}/{s0}"
                    seg = self._dec(seg_row[1], aad)
                    if (seg.get("qwenText") or "").strip() == text:
                        continue
                    inc = {"qwenText": text, "qwenEngine": eng, "qwenAt": now, "pcWin": [list(w) for w in wins]}
                    if pick(seg, inc) == "stored":
                        out["kept"] += 1
                        continue
                    if (seg.get("qwenText") or "").strip() and seg.get("qwenEngine") != eng:
                        seg["prev"] = {k: seg.get(k) for k in PC_FIELDS}         # C7:撤回时放回去(只在加密的正文里)
                    seg.update(inc)
                    self._set_seg(cid, s0, seg)
                    out["changed"] += 1
                    touched_days.add(day_key(a0, tz))
                if out["changed"]:
                    self.db.execute("INSERT INTO seg_changes(capture_id, at) VALUES(?, ?)", (cid, now))
                done = led[0] == spans_hash and not out["moved"]
                out["outcome"] = "done" if done else "pending"
                self.db.execute(
                    "UPDATE asr_state SET state=?, engine_id=?, engine_key=?, node=?, work_key=?, done_at=?, speech_ms=?, written=?, "
                    "kept=?, suspicious=?, next_try_at=NULL, last_error=NULL, skip_reason=NULL WHERE capture_id=?",
                    ("done" if done else "pending", engine_id, engine_key, node, work_key if done else None, now if done else None,
                     int(speech_ms), out["changed"], out["kept"], int(suspicious), cid))
                # 笔记跟着(9.4、C6):文字刚到的(< 24 小时)一条一标;在批里的等整批做完标一次
                batch = led[2]
                b_row = self.db.execute("SELECT days FROM asr_batches WHERE day=?", (batch,)).fetchone() if batch else None
                if b_row is not None:
                    days = set(json.loads(b_row[0] or "[]")) | touched_days
                    self.db.execute("UPDATE asr_batches SET days=?, progress_at=? WHERE day=?", (json.dumps(sorted(days)), now, batch))
                    self._maybe_close_batch(batch)
                elif touched_days or led[1] >= now - FRESH_MS:
                    self._mark_days_of_capture(cid)
                self.db.execute("COMMIT")
            except BaseException:
                self.db.execute("ROLLBACK")
                raise
            if out["changed"] and self._index is not None:
                self._index_capture(cid)
        return out

    def _maybe_close_batch(self, day: str) -> bool:
        """在锁里调用:这一天的批里没有还要做的了 → 标一次那几天要重写笔记,关上。"""
        b = self.db.execute("SELECT days FROM asr_batches WHERE day=?", (day,)).fetchone()
        if b is None:
            return False
        if self.db.execute("SELECT 1 FROM asr_state WHERE batch_day=? AND state IN ('pending','running') LIMIT 1", (day,)).fetchone():
            return False
        self._close_batch(day, b[0])
        return True

    def _close_batch(self, day: str, days_json: str) -> None:
        for d in set(json.loads(days_json or "[]")) | {day}:
            self._mark_day(d)
        self.db.execute("UPDATE asr_state SET batch_day=NULL WHERE batch_day=?", (day,))
        self.db.execute("DELETE FROM asr_batches WHERE day=?", (day,))

    def repass_open_batch(self, day: str, now: int | None = None) -> dict:
        """开这一天的批(C6):这一天有音频、还要做的、文字到电脑超过 24 小时的采集都记上 batch_day。
        返回 {"opened": 是不是新开的, "n": 记上了几条}。"""
        now = now or _now()
        with self.lock:
            self._check_open()
            with self._tx():
                opened = self.db.execute("INSERT OR IGNORE INTO asr_batches(day, opened_at, progress_at) VALUES(?,?,?)",
                                         (day, now, now)).rowcount == 1
                n = self.db.execute("UPDATE asr_state SET batch_day=? WHERE day=? AND state IN ('pending','running') AND "
                                    "audio_sha256 IS NOT NULL AND batch_day IS NULL AND first_seen_at < ?",
                                    (day, day, now - FRESH_MS)).rowcount
                if not n and opened:
                    self.db.execute("DELETE FROM asr_batches WHERE day=?", (day,))
                    opened = False
                return {"opened": opened, "n": n}

    def repass_housekeeping(self, now: int | None = None) -> int:
        """开着 24 小时没进展的批关上(7.6);返回关了几个。"""
        now = now or _now()
        with self.lock:
            self._check_open()
            with self._tx():
                rows = self.db.execute("SELECT day, days FROM asr_batches WHERE progress_at < ?", (now - BATCH_STALE_MS,)).fetchall()
                for day, days in rows:
                    self._close_batch(day, days)
                for (day,) in self.db.execute("SELECT day FROM asr_batches").fetchall():
                    self._maybe_close_batch(day)
                return len(rows)

    def repass_next(self, now: int, today: str, yesterday: str, limit: int = 1, allow_new_batch: bool = True,
                    since_day: str | None = None) -> list[dict]:
        """下一条要做的(B.2 的顺序):今天、昨天的先(一天里从早到晚),再往前一天一天(新的一天先),一天里按时间。
        要开新批的(文字到电脑超过 24 小时、还不在批里)只在 allow_new_batch 时给。since_day:只要这一天以后的(试一天)。"""
        with self.lock:
            if self.closed:
                return []
            rows = self.db.execute(
                "SELECT a.capture_id, a.day, a.first_seen_at, a.batch_day, c.start_ms FROM asr_state a JOIN captures c ON c.id=a.capture_id "
                "WHERE a.state='pending' AND a.audio_sha256 IS NOT NULL AND (a.next_try_at IS NULL OR a.next_try_at<=?)",
                (now,)).fetchall()
        fresh_cut = now - FRESH_MS
        out = []
        for cid, day, seen, batch, start in rows:
            if since_day and day < since_day:
                continue
            needs_batch = seen < fresh_cut and batch is None
            if needs_batch and not allow_new_batch:
                continue
            out.append({"cid": cid, "day": day, "firstSeenAt": seen, "batchDay": batch, "startMs": start, "needsBatch": needs_batch})

        def key(r):
            d = int(r["day"].replace("-", "")) if r["day"].replace("-", "").isdigit() else 0
            if r["day"] in (today, yesterday):
                return (0, d, r["startMs"])
            return (1, -d, r["startMs"])          # 旧的日子:新的一天先,一天里按时间
        out.sort(key=key)
        return out[:limit]

    def _ledger(self, sql: str, args: tuple) -> int:
        with self.lock:
            self._check_open()
            with self._tx():
                n = self.db.execute(sql, args).rowcount
                for (day,) in self.db.execute("SELECT day FROM asr_batches").fetchall():
                    self._maybe_close_batch(day)
                return n

    def repass_mark_running(self, cid: str, lane: str) -> bool:
        with self.lock:
            self._check_open()
            n = self.db.execute("UPDATE asr_state SET state='running', lane=? WHERE capture_id=? AND state='pending'",
                                (lane, cid)).rowcount
            return n == 1

    def repass_mark_pending(self, cid: str, code: str | None = None) -> None:
        """回到 pending,不算失败(节点不在、引擎一会儿不能用、前门停了)。"""
        self._ledger("UPDATE asr_state SET state='pending', last_error=? WHERE capture_id=? AND state='running'", (code, cid))

    def repass_mark_failed(self, cid: str, code: str, now: int | None = None) -> str:
        """失败一次:1 分钟起、翻倍到 2 小时再试;6 次 → failed。返回现在的状态。"""
        now = now or _now()
        with self.lock:
            self._check_open()
            with self._tx():
                row = self.db.execute("SELECT attempts FROM asr_state WHERE capture_id=?", (cid,)).fetchone()
                if row is None:
                    return "gone"
                n = int(row[0]) + 1
                if n >= FAIL_MAX:
                    self.db.execute("UPDATE asr_state SET state='failed', attempts=?, last_error=?, next_try_at=NULL WHERE capture_id=?",
                                    (n, code[:40], cid))
                    state = "failed"
                else:
                    wait = min(BACKOFF_MAX_MS, BACKOFF_MIN_MS * 2 ** (n - 1))
                    self.db.execute("UPDATE asr_state SET state='pending', attempts=?, last_error=?, next_try_at=? WHERE capture_id=?",
                                    (n, code[:40], now + wait, cid))
                    state = "pending"
                for (day,) in self.db.execute("SELECT day FROM asr_batches").fetchall():
                    self._maybe_close_batch(day)
                return state

    def repass_mark_skipped(self, cid: str, reason: str) -> None:
        self._ledger("UPDATE asr_state SET state='skipped', skip_reason=? WHERE capture_id=?", (reason[:20], cid))

    def repass_reset_running(self) -> int:
        """前门起来时:上次在做的都回到 pending(不算失败)。"""
        with self.lock:
            if self.closed:
                return 0
            return self.db.execute("UPDATE asr_state SET state='pending' WHERE state='running'").rowcount

    def repass_retry(self) -> int:
        return self._ledger("UPDATE asr_state SET state='pending', attempts=0, next_try_at=NULL, last_error=NULL WHERE state='failed'", ())

    def repass_redo(self, engine_id: str | None = None, since_day: str | None = None) -> int:
        """做完的回到 pending(用新的引擎或者新的切法再做一遍;只在有人叫的时候,D.6)。"""
        sql = "UPDATE asr_state SET state='pending', work_key=NULL, attempts=0, next_try_at=NULL WHERE state='done'"
        args: list = []
        if engine_id:
            sql += " AND engine_id=?"
            args.append(engine_id)
        if since_day:
            sql += " AND day>=?"
            args.append(since_day)
        return self._ledger(sql, tuple(args))

    def repass_revert(self, engine_id: str, now: int | None = None) -> dict:
        """撤回一个引擎写的(B.12 (c)、C7):qwenEngine == pc/<引擎> 的句子,有 prev 的放回去,没有的三样清空。
        每条改了的采集记一条 seg_changes;改了的那几天放进"要标的日子"里,由重转工作按每天开批的份额慢慢标(C6)。"""
        now = now or _now()
        eng = f"pc/{engine_id}"
        touched: dict[str, set] = {}
        n = 0
        with self.lock:
            self._check_open()
            with self._tx():
                for cid, a, abs0, body, tz in self.db.execute(
                        "SELECT s.capture_id, s.start_ms, s.abs_start_ms, s.body, c.time_zone FROM segments s "
                        "JOIN captures c ON c.id=s.capture_id").fetchall():
                    aad = f"seg/{cid}/{a}"
                    seg = self._dec(body, aad)
                    if seg.get("qwenEngine") != eng:
                        continue
                    prev = seg.pop("prev", None) or {}
                    seg.update({k: prev.get(k) for k in PC_FIELDS})
                    self._set_seg(cid, a, seg)
                    touched.setdefault(cid, set()).add(day_key(abs0, tz))
                    n += 1
                days: set[str] = set()
                for cid, ds in touched.items():
                    self.db.execute("INSERT INTO seg_changes(capture_id, at) VALUES(?, ?)", (cid, now))
                    days |= ds
                q = set(json.loads(self.db.execute("SELECT v FROM meta WHERE k='repass_mark_queue'").fetchone()[0]
                                   if self.db.execute("SELECT 1 FROM meta WHERE k='repass_mark_queue'").fetchone() else "[]"))
                self.db.execute("INSERT OR REPLACE INTO meta VALUES('repass_mark_queue', ?)", (json.dumps(sorted(q | days)),))
            if touched:
                self._drop_index()
        return {"sentences": n, "captures": len(touched), "days": len(days)}

    def repass_mark_queued_days(self, limit: int) -> int:
        """撤回以后排着要标的日子:标最多 limit 天(新的先)。返回标了几天。"""
        if limit <= 0:
            return 0
        with self.lock:
            self._check_open()
            row = self.db.execute("SELECT v FROM meta WHERE k='repass_mark_queue'").fetchone()
            q = sorted(json.loads(row[0]) if row else [], reverse=True)
            if not q:
                return 0
            with self._tx():
                for d in q[:limit]:
                    self._mark_day(d)
                self.db.execute("INSERT OR REPLACE INTO meta VALUES('repass_mark_queue', ?)", (json.dumps(sorted(q[limit:])),))
            return min(limit, len(q))

    def repass_progress(self) -> dict:
        """进度(B.10):只有数和日期。"天做完了" = 那一天每一行都是 done 或 skipped。"""
        with self.lock:
            if self.closed:
                return {}
            caps = {k: 0 for k in ("pending", "running", "done", "failed", "skipped", "waitingAudio")}
            for state, has_audio, n in self.db.execute(
                    "SELECT state, audio_sha256 IS NOT NULL, COUNT(*) FROM asr_state GROUP BY state, audio_sha256 IS NOT NULL"):
                if state == "pending" and not has_audio:
                    caps["waitingAudio"] += n
                elif state in caps:
                    caps[state] += n
            per_day: dict[str, set] = {}
            for day, state in self.db.execute("SELECT day, state FROM asr_state"):
                per_day.setdefault(day, set()).add(state)
            days = {"done": 0, "partial": 0, "pending": 0}
            newest_done = oldest_pending = None
            for day, sts in per_day.items():
                if sts <= {"done", "skipped"}:
                    days["done"] += 1
                    newest_done = max(newest_done or day, day)
                elif sts & {"done"}:
                    days["partial"] += 1
                else:
                    days["pending"] += 1
                if sts & {"pending", "running", "failed"}:
                    oldest_pending = min(oldest_pending or day, day)
            sm = lambda sql: int(self.db.execute(sql).fetchone()[0] or 0)  # noqa: E731
            return {"captures": caps, "days": days,
                    "speechMsDone": sm("SELECT SUM(speech_ms) FROM asr_state WHERE state='done'"),
                    "changed": sm("SELECT SUM(written) FROM asr_state WHERE state='done'"),
                    "kept": sm("SELECT SUM(kept) FROM asr_state WHERE state='done'"),
                    "suspicious": sm("SELECT SUM(suspicious) FROM asr_state WHERE state='done'"),
                    "oldestPendingDay": oldest_pending, "newestDoneDay": newest_done,
                    "batches": sm("SELECT COUNT(*) FROM asr_batches")}

    def pending_speech_ms(self, p: dict) -> int:
        """还没做的采集照切法估要交出去多少毫秒的音频(只看时间,不解密)。只读还没做的那几条前后的行,在锁里只读,
        算在锁外;同一套切法 60 秒内用上次的数(网页、状态文件常来问,别让同步和提问一直等锁)。"""
        from .speech.prep import params_hash
        key = params_hash(p)
        hit = getattr(self, "_pending_cache", None)
        if hit is not None and hit[0] == key and time.monotonic() - hit[1] < PENDING_CACHE_S:
            return hit[2]
        with self.lock:
            if self.closed:
                return 0
            cids = {r[0] for r in self.db.execute("SELECT capture_id FROM asr_state WHERE state IN ('pending','running','failed')")}
            rng = self.db.execute("SELECT MIN(c.start_ms), MAX(c.start_ms) FROM asr_state a JOIN captures c ON c.id=a.capture_id "
                                  "WHERE a.state IN ('pending','running','failed')").fetchone()
            rows = speech_load_fetch(self.db, rng[0], rng[1] + 1) if cids and rng and rng[0] is not None else None
        n = sum(v["speechMs"] for v in speech_load_plan(rows[0], rows[1], rng[0], rng[1] + 1, p, only=cids).values()) if rows else 0
        self._pending_cache = (key, time.monotonic(), n)
        return n

    def speech_load(self, since_ms: int, until_ms: int, p: dict, audio_before: int | None = None) -> dict:
        """[since, until) 里开始的采集,每一天:录了多少、照切法要交出去多少(每条采集分开算)、一个人所有采集合起来多少。
        只读明文的时间列,不解密(D.2)。audio_before 见 speech_load_rows。"""
        with self.lock:
            if self.closed:
                return {}
            caps, segs = speech_load_fetch(self.db, since_ms, until_ms)
        return _load_days(speech_load_plan(caps, segs, since_ms, until_ms, p, audio_before=audio_before))

    def forgotten_between(self, from_ms: int, to_ms: int) -> list[tuple[int, int]]:
        with self.lock:
            return list(self.db.execute("SELECT start_ms, end_ms FROM forgotten WHERE start_ms<? AND end_ms>?", (to_ms, from_ms)))

    def forgotten_overlaps(self, a: int, b: int) -> bool:
        with self.lock:
            return any(_overlaps(a, b, f0, f1) for f0, f1 in self._forgotten())

    def note_rows(self, from_ms: int, to_ms: int) -> list[dict]:
        """和这段时间有交集的笔记,墓碑和用户改过的也在(写笔记前要看它们);有内容的带上解密后的整条。"""
        with self.lock:
            rows = self.db.execute(
                "SELECT id, start_ms, end_ms, deleted_at, user_edited, origin, body FROM notes WHERE start_ms<? AND end_ms>? "
                "ORDER BY start_ms", (to_ms, from_ms)).fetchall()
            return [{"id": i, "startMs": a, "endMs": b, "deletedAt": d, "userEdited": bool(u), "origin": o,
                     "note": self._dec(body, f"note/{i}") if body else None} for i, a, b, d, u, o, body in rows]

    def book(self, start: int, end: int) -> dict | None:
        with self.lock:
            r = self.db.execute("SELECT outcome, source_stamp, attempts, tried_at, detail FROM note_book WHERE start_ms=? AND end_ms=?",
                                (start, end)).fetchone()
        return None if r is None else {"outcome": r[0], "sourceStamp": r[1], "attempts": r[2], "triedAt": r[3], "detail": r[4]}

    def put_book(self, start: int, end: int, outcome: str, source_stamp: int, attempts: int, detail: str | None):
        with self.lock:
            self.db.execute("INSERT OR REPLACE INTO note_book VALUES(?,?,?,?,?,?,?)",
                            (start, end, outcome, source_stamp, attempts, _now(), detail))

    def save_pc_note(self, note: dict, replace_ids: list[str]) -> bool:
        """
        存一条电脑写的笔记(notewriter 已经照规则挑好了要换掉谁)。在同一个事务里再挡一次:
        和忘掉的时间段重叠、或者要换掉的里面有用户改过 / 删过的(写的这段时间里手机交来了用户的修改),就不存。
        """
        nid = _id(note["id"])
        start, end = int(note["startMs"]), int(note["endMs"])
        with self.lock, self._tx():
            if any(_overlaps(start, end, f0, f1) for f0, f1 in self._forgotten()):
                return False
            for row in self.db.execute("SELECT id, deleted_at, user_edited FROM notes WHERE start_ms<? AND end_ms>?", (end, start)):
                if row[1] is not None or row[2]:
                    return False
                if row[0] != nid and row[0] not in replace_ids:
                    return False                    # 写的这段时间里又来了一条(手机交的):下一轮再看
            for old in replace_ids:
                if old != nid:
                    self._delete_note(old)
            self.db.execute("INSERT OR REPLACE INTO notes(id, start_ms, end_ms, updated_at, deleted_at, user_edited, body, origin) "
                            "VALUES(?,?,?,?,NULL,0,?,'pc')", (nid, start, end, int(note["updatedAt"]), self._enc(note, f"note/{nid}")))
            self.db.execute("DELETE FROM note_book WHERE start_ms=? AND end_ms=?", (start, end))
            self.db.execute("INSERT INTO changes(kind, id, at) VALUES('note', ?, ?)", (nid, _now()))
            if self._index is not None:
                self._index_notes_and_pages()
        return True

    def save_pc_page(self, page: dict, contains: list[str], forgotten_count: int) -> bool:
        """存电脑写的日摘要。用户改过 / 删过这一页,或者写的这段时间里又忘掉了一段([forgotten_count] 变了),就不存。"""
        pid = _id(page["id"])
        with self.lock, self._tx():
            if self.db.execute("SELECT COUNT(*) FROM forgotten").fetchone()[0] != forgotten_count:
                return False
            row = self.db.execute("SELECT id, deleted_at, user_edited FROM pages WHERE kind=? AND page_key=?",
                                  (page["kind"], page["pageKey"])).fetchone()
            if row and (row[1] is not None or row[2]):
                return False
            if row and row[0] != pid:
                self.db.execute("DELETE FROM pages WHERE id=?", (row[0],))
                self.db.execute("DELETE FROM links WHERE (from_kind='page' AND from_id=?) OR (to_kind='page' AND to_id=?)", (row[0], row[0]))
            self.db.execute("INSERT OR REPLACE INTO pages(id, kind, page_key, start_ms, end_ms, updated_at, deleted_at, user_edited, body, origin) "
                            "VALUES(?,?,?,?,?,?,NULL,0,?,'pc')",
                            (pid, page["kind"], page["pageKey"], page.get("startMs"), page.get("endMs"), int(page["updatedAt"]),
                             self._enc(page, f"page/{pid}")))
            self.db.execute("DELETE FROM links WHERE from_kind='page' AND from_id=? AND relation='contains'", (pid,))
            for nid in contains:
                self.db.execute("INSERT OR IGNORE INTO links VALUES('page', ?, 'contains', 'note', ?)", (pid, nid))
            self.db.execute("INSERT INTO changes(kind, id, at) VALUES('page', ?, ?)", (pid, _now()))
            if self._index is not None:
                self._index_notes_and_pages()
        return True

    def page_row(self, kind: str, key: str) -> dict | None:
        with self.lock:
            r = self.db.execute("SELECT id, deleted_at, user_edited, origin FROM pages WHERE kind=? AND page_key=?", (kind, key)).fetchone()
        return None if r is None else {"id": r[0], "deletedAt": r[1], "userEdited": bool(r[2]), "origin": r[3]}

    def forgotten_count(self) -> int:
        with self.lock:
            return self.db.execute("SELECT COUNT(*) FROM forgotten").fetchone()[0]

    def changes_since(self, since: int, limit: int) -> dict:
        """电脑写的、序号大于 [since] 的笔记和页面(手机来取;sync-protocol.md §4c)。已经不在了的跳过。"""
        with self.lock:
            rows = self.db.execute("SELECT seq, kind, id FROM changes WHERE seq>? ORDER BY seq LIMIT ?", (since, limit + 1)).fetchall()
            more = len(rows) > limit
            rows = rows[:limit]
            notes, pages, links, seen = [], [], [], set()
            for _seq, kind, rid in reversed(rows):              # 同一条改了几次:只要最新的一版
                if (kind, rid) in seen:
                    continue
                seen.add((kind, rid))
                if kind == "note":
                    r = self.db.execute("SELECT body FROM notes WHERE id=? AND deleted_at IS NULL AND body IS NOT NULL", (rid,)).fetchone()
                    if r:
                        notes.append(self._dec(r[0], f"note/{rid}"))
                elif kind == "page":
                    r = self.db.execute("SELECT body FROM pages WHERE id=? AND deleted_at IS NULL AND body IS NOT NULL", (rid,)).fetchone()
                    if r:
                        pages.append(self._dec(r[0], f"page/{rid}"))
                        links += [{"fromKind": "page", "fromId": rid, "relation": rel, "toKind": tk, "toId": ti}
                                  for rel, tk, ti in self.db.execute(
                                      "SELECT relation, to_kind, to_id FROM links WHERE from_kind='page' AND from_id=?", (rid,))]
            notes.reverse()
            pages.reverse()
            nxt = rows[-1][0] if rows else since
            return {"notes": notes, "pages": pages, "links": links, "next": nxt, "more": more}

    def latest_tz(self) -> str | None:
        """最近一段录音的时区(问答"今天"按它算;请求里没带时区时用)。"""
        return self._tz_at(2**62)

    def tz_at(self, ms: int) -> str | None:
        """[ms] 那一刻(往前最近的一段录音)的时区。"""
        with self.lock:
            return self._tz_at(ms)

    def tz_setting(self) -> str | None:
        """主人给这个人定的时区(aac people tz <成员> <时区>);没定(自动)是 None。存在归档的 meta 里,跟着人走。"""
        return self.meta(TZ_SETTING_KEY) or None

    def set_tz_setting(self, tz: str | None) -> None:
        """定时区;None 是回到自动。不认识的时区不收(ValueError)。"""
        if tz is None:
            with self.lock:
                self.db.execute("DELETE FROM meta WHERE k=?", (TZ_SETTING_KEY,))
            return
        if not valid_tz(tz):
            raise ValueError(f"不认识的时区:{tz}(要 IANA 的名字,比如 Asia/Shanghai、America/Los_Angeles)")
        self.set_meta(TZ_SETTING_KEY, tz)

    def auto_tz_pick(self, span_ms: int = AUTO_TZ_SPAN_MS) -> tuple[str | None, str] | None:
        """没定时区时自动用的:(设备编号, 时区)。哪台设备:最近 [span_ms](从最新一段带时区的录音往回算)里
        录得最久的那台(各段录音的长度加起来);一样久的,总共录的段数多的那台;再一样按设备编号。
        时区用这台设备最新一段录音的。不用"最新一段录音的时区":同一个人两台手机设了不同时区时,
        它跟着哪台刚传上来来回跳(差十几个小时);按设备 30 天的总量算,另一台传上来一段也翻不过来。"""
        with self.lock:
            last = self.db.execute("SELECT MAX(start_ms) FROM captures WHERE time_zone IS NOT NULL").fetchone()[0]
            if last is None:
                return None
            rows = self.db.execute(
                "SELECT device_id, SUM(MAX(end_ms - start_ms, 0)) FROM captures WHERE start_ms >= ? AND time_zone IS NOT NULL "
                "GROUP BY device_id", (last - span_ms,)).fetchall()
            if not rows:
                return None
            most = max(r[1] for r in rows)
            tied = [r[0] for r in rows if r[1] == most]
            if len(tied) > 1:        # 一样久(少见):看总共的段数,只数这几台
                counts = {d: self.db.execute("SELECT COUNT(*) FROM captures WHERE device_id IS ?", (d,)).fetchone()[0] for d in tied}
                tied.sort(key=lambda d: (-counts[d], d or ""))
            dev = tied[0]
            row = self.db.execute("SELECT time_zone FROM captures WHERE device_id IS ? AND time_zone IS NOT NULL "
                                  "ORDER BY start_ms DESC LIMIT 1", (dev,)).fetchone()
        return (dev, row[0]) if row else None

    def auto_tz(self) -> str | None:
        pick = self.auto_tz_pick()
        return pick[1] if pick else None

    def person_tz(self) -> tuple[str | None, str]:
        """网页显示和"哪一天"按哪个时区算:(时区, 从哪来)。先看主人定的("set"),
        再看自动的("auto",auto_tz_pick),再看最新一段录音的("latest");都没有是 (None, "none")。认不得的跳过。"""
        for get, source in ((self.tz_setting, "set"), (self.auto_tz, "auto"), (self.latest_tz, "latest")):
            tz = get()
            if valid_tz(tz):
                return tz, source
        return None, "none"

    def _tz_at(self, ms: int) -> str | None:
        row = self.db.execute("SELECT time_zone FROM captures WHERE start_ms<=? ORDER BY start_ms DESC LIMIT 1", (ms,)).fetchone()
        return row[0] if row else None

    # ---- 检索索引(内存里) ----

    def _drop_index(self):
        if self._index is not None:
            self._index.close()
            self._index = None

    def _ensure_index(self) -> RecordIndex:
        """在 self.lock 里调用。"""
        if self._index is None:
            self._index = RecordIndex()
            for (cid,) in self.db.execute("SELECT id FROM captures").fetchall():
                self._index_capture(cid)
            self._index_notes_and_pages()
        return self._index

    def _index_capture(self, cid: str):
        idx = self._index
        idx.remove_prefix("segment", cid + ":")
        for a, abs0, body in self.db.execute(
                "SELECT start_ms, abs_start_ms, body FROM segments WHERE capture_id=?", (cid,)).fetchall():
            idx.put("segment", f"{cid}:{a}", abs0, _best(self._dec(body, f"seg/{cid}/{a}")))

    def _index_notes_and_pages(self):
        idx = self._index
        for kind in ("note", "item", "page", "assistant"):
            idx.db.execute("DELETE FROM fts WHERE rowid IN (SELECT id FROM docs WHERE kind=?)", (kind,))
            idx.db.execute("DELETE FROM docs WHERE kind=?", (kind,))
        for nid, start, body in self.db.execute(
                "SELECT id, start_ms, body FROM notes WHERE deleted_at IS NULL AND body IS NOT NULL").fetchall():
            n = self._dec(body, f"note/{nid}")
            items = _live_items(n)
            text = "\n".join([n.get("title") or "", n.get("summary") or ""] +
                             [(i.get("text") or "") + (" " + i["owner"] if i.get("owner") else "") for i in items])
            idx.put("note", nid, start, text)
            for i in items:
                # 条目单独一条(手机端 2026-12-09 起也这样):时间是说这句话的那一刻
                idx.put("item", f"{nid}/{i['id']}", i.get("atMs") or start,
                        (i.get("text") or "") + (" " + i["owner"] if i.get("owner") else ""))
        # AAC 说的话(CONV-7):单独一类,找到时标着"AAC 当时说"
        for tid, start, body in self.db.execute("SELECT id, start_ms, body FROM assistant_turns").fetchall():
            idx.put("assistant", tid, start, str(self._dec(body, f"turn/{tid}").get("text") or ""))
        for pid, start, updated, body in self.db.execute(
                "SELECT id, start_ms, updated_at, body FROM pages WHERE deleted_at IS NULL AND body IS NOT NULL").fetchall():
            pg = self._dec(body, f"page/{pid}")
            idx.put("page", pid, start if start is not None else updated, (pg.get("title") or "") + "\n" + (pg.get("body") or ""))

    def search(self, query: str, mode: str, kinds: list[str], from_ms: int, to_ms: int, limit: int) -> list[dict]:
        with self.lock:
            hits, _ = self._ensure_index().search(query, mode, kinds, from_ms, to_ms, limit)
            return hits

    # ---- 读(解密后的;给记录工具用) ----

    def sentences_between(self, from_ms: int, to_ms: int, limit: int = 2000) -> list[dict]:
        """开始时刻在 [from_ms, to_ms] 里的转写段,按时间先后;空白的不要。"""
        with self.lock:
            rows = self.db.execute(
                "SELECT capture_id, start_ms, abs_start_ms, abs_end_ms, body FROM segments "
                "WHERE abs_start_ms BETWEEN ? AND ? ORDER BY abs_start_ms LIMIT ?", (from_ms, to_ms, limit)).fetchall()
            out = []
            for cid, a, abs0, abs1, body in rows:
                text = _best(self._dec(body, f"seg/{cid}/{a}")).strip()
                if text:
                    out.append({"ref": f"{cid}:{a}", "startMs": abs0, "endMs": abs1, "text": text})
            return out

    def around(self, ms: int, window_ms: int = 3 * 60_000, limit: int = 2000) -> dict:
        """网页"前后的原话":[ms] 前后 [window_ms] 的话和能听的那段录音,只取说这句话的那台手机。
        同一个人两台手机同时在录时,两边的话不掺在一起,录音也不拿另一台手机的(那是另一个地方的声音)。
        哪台手机:离 [ms] 最近的那句话(不算空白段)所在的录音的手机(笔记、回答引用的就是一句话的开头,正好落在它上面);
        一样近的,有音频的录音优先。附近没有话就看盖住 [ms] 的录音(有音频的优先)。
        录音:这台手机盖住 [ms]、有音频的录音,接缝上取后一段;没有就是 None。
        回 {sentences, audio: {capture, offsetS} | None, cited: 那句的 ref | None, otherPhones: 别的手机同一时间的句数,
            capture: 现在这段录音 {id, startMs, endMs, hasAudio} | None, phone: 认这台手机用的(设备编号的哈希前 8 位,不是设备编号),
            prev / next: 同一台手机紧挨着的前一段 / 后一段录音(同 capture 的样子;没有就是 None;见 step)}。"""
        lo, hi = ms - window_ms, ms + window_ms
        near_sql = ("SELECT c.device_id, s.capture_id, s.start_ms, s.body FROM segments s JOIN captures c ON c.id=s.capture_id "
                    "WHERE s.abs_start_ms BETWEEN ? AND ? ORDER BY ABS(s.abs_start_ms-?), c.audio_path IS NULL, c.start_ms DESC")

        def nearest_spoken(a: int, b: int):
            # 按远近一句句看,跳过空白段:空白段留在表里是为了分段(笔记一段的开头可能就是它),网页上不列,
            # 不能拿它定是哪台手机、当"引的那句"(不然加粗不到任何一行,两台手机时还可能挑错手机)
            for row in self.db.execute(near_sql, (a, b, ms)):
                if _best(self._dec(row[3], f"seg/{row[1]}/{row[2]}")).strip():
                    return row
            return None

        with self.lock:
            near = nearest_spoken(ms - 1500, ms + 1500)
            # 盖住这一刻的录音:开始时刻只往回看一段录音最长的长度(走 captures_start 索引,不扫整张表);
            # 同一刻盖住的只有几台手机各一段,LIMIT 只防万一。哪台手机在下面按设备挑
            covering = self.db.execute(
                "SELECT id, device_id, start_ms, end_ms FROM captures WHERE start_ms BETWEEN ? AND ? AND end_ms>=? "
                "AND audio_path IS NOT NULL ORDER BY start_ms DESC LIMIT 64", (ms - LONGEST_CAPTURE_MS, ms, ms)).fetchall()
            found = True                 # 认出了是哪台手机(设备编号本身可以是 NULL,不能拿 dev is None 当"没认出")
            if near is not None:
                dev = near[0]
            elif covering:      # 1.5 秒内没有话:看盖住它的录音,再不行就看窗口里最近的一句
                dev = covering[0][1]
            else:
                row = nearest_spoken(lo, hi)
                found = row is not None
                dev = row[0] if row else None
            cap = next((c for c in covering if c[1] == dev), None) if found else None
            out, others = self._around_lines(dev, lo, hi, limit)
            # 现在这段录音:有音频的那段;没有就是引的那句所在的那段(音频还没传上来、或者删了,文字还在)
            cur = None
            if cap:
                cur = (cap[0], cap[2], cap[3], 1)
            elif near is not None:
                cur = self.db.execute("SELECT id, start_ms, end_ms, audio_path IS NOT NULL FROM captures WHERE id=?",
                                      (near[1],)).fetchone()
            nav = self._around_nav(dev, cur, ms) if found else {"capture": None, "phone": None, "prev": None, "next": None}
        audio = {"capture": cap[0], "offsetS": (ms - cap[2]) / 1000} if cap else None
        cited = f"{near[1]}:{near[2]}" if near is not None else None
        return {"sentences": out, "audio": audio, "cited": cited, "otherPhones": others, **nav}

    def step(self, direction: str, capture_id: str | None = None, at_ms: int | None = None, phone: str | None = None,
             limit: int = 2000) -> dict:
        """网页"前一段 / 后一段":同一台手机紧挨着的前一段(direction="prev")/ 后一段("next")录音,回的样子和 around 一样:
        列表是那段录音的话加前后各 AROUND_PAD_MS(只有这台手机的),audio 从 0 秒开始,cited 为 None,
        otherPhones 是这一段时间里别的手机的句数。从哪段算:capture_id(网页上现在开着的那段);
        网页上没有现在这段(这一刻没有录音盖着)时用 at_ms + phone(around 回的 phone)。
        找不到:LookupError("no_capture" | "no_phone" | "no_more")。只在这个人自己的归档里找。"""
        back = direction == "prev"
        with self.lock:
            if capture_id is not None:
                row = self.db.execute("SELECT id, device_id, start_ms FROM captures WHERE id=?", (capture_id,)).fetchone()
                if row is None:
                    raise LookupError("no_capture")
                dev = row[1]
                nb = self._around_neighbour(dev, row[2], row[0], back)
            else:
                devs = [d for d in self._devices() if self._phone_key(d) == phone]
                if not devs:
                    raise LookupError("no_phone")
                dev = devs[0]
                nb = self._around_neighbour(dev, int(at_ms), None, back)
            if nb is None:
                raise LookupError("no_more")
            cid, start, end, has_audio = nb
            last = self.db.execute("SELECT MAX(abs_start_ms) FROM segments WHERE capture_id=?", (cid,)).fetchone()[0]
            # 话可能拖到录音结束以后(长度为 0 的录音、切片后补进来的话):按最晚的一句再往后多列
            lo, hi = start - AROUND_PAD_MS, max(end, last if last is not None else end) + AROUND_PAD_MS
            out, others = self._around_lines(dev, lo, hi, limit)
            nav = self._around_nav(dev, nb, start)
        audio = {"capture": cid, "offsetS": 0.0} if has_audio else None
        return {"sentences": out, "audio": audio, "cited": None, "otherPhones": others, **nav}

    # ---- around / step 用的(调用时已经拿着锁) ----

    def _around_lines(self, dev, lo: int, hi: int, limit: int) -> tuple[list[dict], int]:
        """[lo, hi] 里这台手机的话(不要空白段),和别的手机同一段时间的句数。"""
        rows = self.db.execute(
            "SELECT s.capture_id, s.start_ms, s.abs_start_ms, s.abs_end_ms, s.body, c.device_id IS ? FROM segments s "
            "JOIN captures c ON c.id=s.capture_id WHERE s.abs_start_ms BETWEEN ? AND ? ORDER BY s.abs_start_ms, s.capture_id LIMIT ?",
            (dev, lo, hi, limit)).fetchall()
        out, others = [], 0
        for cid, a, abs0, abs1, body, mine in rows:
            text = _best(self._dec(body, f"seg/{cid}/{a}")).strip()
            if text and mine:
                out.append({"ref": f"{cid}:{a}", "startMs": abs0, "endMs": abs1, "text": text})
            elif text:
                others += 1
        return out, others

    def _around_nav(self, dev, cur, ms: int) -> dict:
        """现在这段录音、认手机用的 phone、前一段 / 后一段。cur:(id, start, end, 有没有音频) 或 None(按时刻 ms 找)。"""
        if cur is not None:
            prev = self._around_neighbour(dev, cur[1], cur[0], True)
            nxt = self._around_neighbour(dev, cur[1], cur[0], False)
        else:
            prev = self._around_neighbour(dev, ms, None, True)
            nxt = self._around_neighbour(dev, ms, None, False)
        info = lambda r: {"id": r[0], "startMs": r[1], "endMs": r[2], "hasAudio": bool(r[3])} if r else None
        return {"capture": info(cur), "phone": self._phone_key(dev), "prev": info(prev), "next": info(nxt)}

    def _around_neighbour(self, dev, start: int, cid: str | None, back: bool):
        """同一台手机按 (开始时刻, 编号) 排、紧挨着 (start, cid) 的前一段 / 后一段值得看的录音 (id, start, end, 有没有音频)。
        cid 为 None:按时刻找(前一段 = 开始在 start 以前的,后一段 = 开始在 start 或以后的)。
        走 captures_dev_start 索引,一次看 AROUND_SCAN_BATCH 段,最多看 AROUND_SCAN_MAX 批。"""
        for _ in range(AROUND_SCAN_MAX):
            if cid is None:
                cond, args = ("start_ms < ?" if back else "start_ms >= ?"), (start,)
            elif back:
                cond, args = "start_ms <= ? AND (start_ms < ? OR id < ?)", (start, start, cid)
            else:
                cond, args = "start_ms >= ? AND (start_ms > ? OR id > ?)", (start, start, cid)
            order = "start_ms DESC, id DESC" if back else "start_ms, id"
            rows = self.db.execute(
                f"SELECT id, start_ms, end_ms, audio_path IS NOT NULL FROM captures WHERE device_id IS ? AND {cond} "
                f"ORDER BY {order} LIMIT ?", (dev, *args, AROUND_SCAN_BATCH)).fetchall()
            for r in rows:
                if self._worth_showing(dev, r):
                    return r
            if len(rows) < AROUND_SCAN_BATCH:
                return None
            start, cid = rows[-1][1], rows[-1][0]
        return None

    def _worth_showing(self, dev, row) -> bool:
        """翻页时这段录音值不值得停:有音频的都停。没音频的,要有话(不算空白段),而且这些话不是全落在
        同一台手机另一段有音频的录音里(长度为 0 的录音常见这样:它的话在接着的那片的列表里本来就有,停下来只多一页没声音的)。"""
        cid, start, end, has_audio = row
        if has_audio:
            return True
        last = None
        for a, body in self.db.execute("SELECT start_ms, body FROM segments WHERE capture_id=? ORDER BY start_ms DESC", (cid,)):
            if _best(self._dec(body, f"seg/{cid}/{a}")).strip():
                last = start + a
                break
        if last is None:
            return False
        upto = max(end, last)
        covered = self.db.execute(
            "SELECT 1 FROM captures WHERE device_id IS ? AND start_ms BETWEEN ? AND ? AND end_ms>=? AND audio_path IS NOT NULL "
            "AND id<>? LIMIT 1", (dev, upto - LONGEST_CAPTURE_MS, start, upto, cid)).fetchone()
        return covered is None

    def _devices(self) -> list:
        """这个归档里有录音的设备编号(NULL 也算一个)。按索引一台台跳着找,不扫整张表;最多 256 台。"""
        out: list = []
        if self.db.execute("SELECT 1 FROM captures WHERE device_id IS NULL LIMIT 1").fetchone():
            out.append(None)
        d = self.db.execute("SELECT MIN(device_id) FROM captures WHERE device_id IS NOT NULL").fetchone()[0]
        while d is not None and len(out) < 256:
            out.append(d)
            d = self.db.execute("SELECT MIN(device_id) FROM captures WHERE device_id > ?", (d,)).fetchone()[0]
        return out

    def _phone_key(self, dev) -> str:
        # 网页上认手机用的:设备编号的哈希前 8 位(带上成员编号;网页拿不到原样的设备编号)
        return hashlib.sha256(f"aac-web-phone/{self.person_id}/{'-' if dev is None else '=' + dev}".encode()).hexdigest()[:8]

    def sentence(self, ref: str) -> dict | None:
        cid, _, a = ref.rpartition(":")
        if not cid or not a.lstrip("-").isdigit():
            return None
        with self.lock:
            row = self.db.execute("SELECT abs_start_ms, abs_end_ms, body FROM segments WHERE capture_id=? AND start_ms=?",
                                  (cid, int(a))).fetchone()
            if row is None:
                return None
            return {"ref": ref, "startMs": row[0], "endMs": row[1], "text": _best(self._dec(row[2], f"seg/{cid}/{a}")).strip()}

    def notes_overlapping(self, from_ms: int, to_ms: int) -> list[dict]:
        """和 [from_ms, to_ms] 有交集的笔记(不含墓碑),按开始时间。"""
        with self.lock:
            rows = self.db.execute(
                "SELECT id, body FROM notes WHERE deleted_at IS NULL AND body IS NOT NULL AND start_ms<=? AND end_ms>=? "
                "ORDER BY start_ms", (to_ms, from_ms)).fetchall()
            return [self._dec(b, f"note/{nid}") for nid, b in rows]

    def page(self, kind: str, key: str) -> dict | None:
        with self.lock:
            row = self.db.execute("SELECT id, body FROM pages WHERE kind=? AND page_key=? AND deleted_at IS NULL AND body IS NOT NULL",
                                  (kind, key)).fetchone()
            return self._dec(row[1], f"page/{row[0]}") if row else None

    def page_by_id(self, pid: str) -> dict | None:
        with self.lock:
            row = self.db.execute("SELECT body FROM pages WHERE id=? AND deleted_at IS NULL AND body IS NOT NULL", (pid,)).fetchone()
            return self._dec(row[0], f"page/{pid}") if row else None

    # ---- 概况(只有数量) ----

    def stats(self) -> dict:
        with self.lock:
            q = lambda sql: self.db.execute(sql).fetchone()[0]
            return {
                "captures": q("SELECT COUNT(*) FROM captures"),
                "segments": q("SELECT COUNT(*) FROM segments"),
                "audio": q("SELECT COUNT(*) FROM captures WHERE audio_path IS NOT NULL"),
                "audioBytes": q("SELECT COALESCE(SUM(audio_size),0) FROM captures"),
                "notes": q("SELECT COUNT(*) FROM notes WHERE deleted_at IS NULL"),
                "assistantTurns": q("SELECT COUNT(*) FROM assistant_turns"),
                "pages": q("SELECT COUNT(*) FROM pages WHERE deleted_at IS NULL"),
                "forgotten": q("SELECT COUNT(*) FROM forgotten"),
                "firstMs": q("SELECT MIN(start_ms) FROM captures"),
                "lastMs": q("SELECT MAX(end_ms) FROM captures"),
            }


class _Tx:
    def __init__(self, db):
        self.db = db

    def __enter__(self):
        self.db.execute("BEGIN IMMEDIATE")

    def __exit__(self, et, ev, tb):
        self.db.execute("ROLLBACK" if et else "COMMIT")


class Archives:
    """前门用:按成员拿归档(第一次用到时建)。"""

    def __init__(self, data_dir: Path):
        self.data_dir = data_dir
        self._open: dict[str, Archive] = {}
        self._lock = threading.Lock()
        # 重转工作(speech/repass.py)设的钩子:新开的归档都带上
        self.on_audio = None                   # callable(person_id, capture_id)
        self.on_forget = None                  # callable(person_id, [capture_id, …])
        self.repass_awaits = None              # callable(person_id) -> bool

    def _new(self, person_id: str) -> Archive:
        a = Archive(self.data_dir, person_id)
        a.on_audio = lambda pid, cid: self.on_audio(pid, cid) if self.on_audio else None
        a.on_forget = lambda pid, cids: self.on_forget(pid, cids) if self.on_forget else None
        a.ledger_awaits = lambda: bool(self.repass_awaits and self.repass_awaits(person_id))
        return a

    def get(self, person_id: str) -> Archive:
        with self._lock:
            a = self._open.get(person_id)
            if a is None:
                a = self._open[person_id] = self._new(person_id)
            return a

    def open_existing(self, person_id: str) -> Archive | None:
        """有归档就打开(查和开在同一把锁里,C5);没有就 None,**从不建**。重转工作只用这个。"""
        with self._lock:
            a = self._open.get(person_id)
            if a is not None and not a.closed:
                return a
            if not self.exists(person_id):
                return None
            a = self._open[person_id] = self._new(person_id)
            return a

    def opened(self) -> list[Archive]:
        with self._lock:
            return [a for a in self._open.values() if not a.closed]

    def exists(self, person_id: str) -> bool:
        return (self.data_dir / "people" / person_id / "records.sqlite").exists()

    def erase(self, person_id: str) -> dict | None:
        """抹掉一个成员的归档。返回抹掉以前的数量(只有数字);本来就没有归档返回 None。"""
        with self._lock:
            a = self._open.pop(person_id, None)
            if a is None:
                if not self.exists(person_id):
                    root = self.data_dir / "people" / person_id
                    if root.exists():                  # 只剩个空壳(比如中途断了):照样清掉
                        _unlink(root / "key.json")
                        shutil.rmtree(root)
                    return None
                a = Archive(self.data_dir, person_id)
            stats = a.stats()
            a.erase()
            return stats

    def prune(self, keep: set[str]) -> list[str]:
        """关掉不在名单上的成员的归档(主人在别的进程里 people remove 了;内存里的索引也一起丢掉)。"""
        with self._lock:
            gone = [pid for pid in self._open if pid not in keep or not self.exists(pid)]
            for pid in gone:
                try:
                    self._open.pop(pid).close()
                except Exception:  # noqa: BLE001
                    pass
            return gone

    def disk_usage(self, person_id: str) -> int:
        root = self.data_dir / "people" / person_id
        return sum(f.stat().st_size for f in root.rglob("*") if f.is_file()) if root.exists() else 0

    def close(self):
        with self._lock:
            for a in self._open.values():
                a.close()
            self._open.clear()


def speech_load_fetch(db, since_ms: int | None, until_ms: int | None) -> tuple[list, dict]:
    """speech_load_rows 要的明文行(在归档的锁里调用;算在锁外,speech_load_plan)。"""
    lo = -(1 << 62) if since_ms is None else since_ms - 86_400_000       # 往前多拿一天:找上一条采集(跨切片接上)
    hi = (1 << 62) if until_ms is None else until_ms
    caps = db.execute("SELECT id, device_id, start_ms, end_ms, duration_ms, time_zone, audio_sha256 IS NOT NULL FROM captures "
                      "WHERE start_ms>=? AND start_ms<? ORDER BY start_ms", (lo, hi + 86_400_000)).fetchall()
    segs: dict[str, list] = {}
    for cid, a, b in db.execute("SELECT s.capture_id, s.start_ms, s.end_ms FROM segments s JOIN captures c ON c.id=s.capture_id "
                                "WHERE c.start_ms>=? AND c.start_ms<? ORDER BY s.capture_id, s.start_ms", (lo, hi + 86_400_000)):
        segs.setdefault(cid, []).append((int(a), int(b)))
    return caps, segs


def speech_load_rows(db, since_ms: int | None, until_ms: int | None, p: dict, only: set | None = None,
                     audio_before: int | None = None) -> dict:
    """每条采集(开始在 [since, until) 里的):{day, device, recordedMs, speechMs, windows(绝对时间)}。
    只读明文的时间列(采集的起止、转写段的起止),不解密:所以没字的句子也算进去(偏多;只有接过来的尾巴按所有句子
    最后的结束算,后面有没字的句子时偏短一点)。切法和重转一样
    (prep.plan_spans 加跨切片接上;接上的两条都要有音频),只是不躲忘掉的时间和 AAC 说的话。
    audio_before:开始在它以前、电脑上又没有音频的采集不算(重转转不了它们;更近的还在等音频,算上)。"""
    caps, segs = speech_load_fetch(db, since_ms, until_ms)
    return speech_load_plan(caps, segs, since_ms, until_ms, p, only, audio_before)


def speech_load_plan(caps: list, segs: dict, since_ms: int | None, until_ms: int | None, p: dict, only: set | None = None,
                     audio_before: int | None = None) -> dict:
    from .speech.prep import merge, plan_spans
    hi = (1 << 62) if until_ms is None else until_ms
    gap = int(p.get("carryInGapMs", 2000)) if p.get("carryIn") else 0
    import bisect
    ends: dict[str, list] = {}
    starts: dict[str, list] = {}
    for c in caps:
        if c[1] and c[6]:                      # 跨切片接上只在两条都有音频时(和 Archive.repass_input 一样)
            ends.setdefault(c[1], []).append((c[3], c[0], c))
            starts.setdefault(c[1], []).append((c[2], c[0], c))
    for v in list(ends.values()) + list(starts.values()):
        v.sort(key=lambda x: (x[0], x[1]))

    def near(idx, t):
        """idx = (排好的时刻, 对应的行):时刻在 (t − gap, t + gap) 里的那几条采集。"""
        keys, lst = idx
        return [x[2] for x in lst[bisect.bisect_left(keys, t - gap + 1):bisect.bisect_left(keys, t + gap)]]
    idx_e = {d: ([x[0] for x in v], v) for d, v in ends.items()}
    idx_s = {d: ([x[0] for x in v], v) for d, v in starts.items()}
    none = ([], [])

    def latest_end_near(dev, t, not_id):
        got = [c for c in near(idx_e.get(dev, none), t) if c[0] != not_id]
        return got[-1] if got else None
    out = {}
    for cid, dev, start, end, dur, tz, has_audio in caps:
        if (since_ms is not None and start < since_ms) or start >= hi or (only is not None and cid not in only):
            continue
        if audio_before is not None and not has_audio and start < audio_before:
            continue
        dur = int(dur if dur is not None else max(0, end - start))
        sp = segs.get(cid, [])
        prev = nxt = None
        if gap and dev:
            prev = latest_end_near(dev, start, cid)
            for c in near(idx_s.get(dev, none), end):
                if c[0] != cid and any(a == 0 for a, _b in segs.get(c[0], [])):
                    back = latest_end_near(dev, c[2], c[0])     # 下一条找的上一条正是这一条,才会接走尾巴
                    if back is not None and back[0] == cid:
                        nxt = c
        bounds = plan_spans(sp, dur, p["padBeforeMs"], p["padAfterMs"], p.get("padCap", "midpoint"), nxt is not None)
        wins = merge(w for w in bounds if w)
        absw = [(start + a, start + b) for a, b in wins]
        if prev is not None and sp and sp[0][0] == 0:
            pdur = int(prev[4] if prev[4] is not None else max(0, prev[3] - prev[2]))
            tail = max((b for _a, b in segs.get(prev[0], [])), default=0)
            a = min(pdur, tail)
            if p.get("carryInMaxMs"):
                a = max(a, pdur - int(p["carryInMaxMs"]))
            if pdur > a:
                absw.append((prev[2] + a, prev[2] + pdur))
        out[cid] = {"day": day_key(start, tz), "device": dev, "recordedMs": dur, "windows": absw,
                    "speechMs": sum(b - a for a, b in absw)}
    return out


def speech_load_days(db, since_ms: int, until_ms: int, p: dict, audio_before: int | None = None) -> dict:
    """{day: {recordedMs, speechMs(每条采集分开算的和), unionMs(这个人所有采集合起来), captures}}。"""
    return _load_days(speech_load_rows(db, since_ms, until_ms, p, audio_before=audio_before))


def _load_days(rows: dict) -> dict:
    from .speech.prep import merge
    days: dict[str, dict] = {}
    wins: dict[str, list] = {}
    for r in rows.values():
        d = days.setdefault(r["day"], {"recordedMs": 0, "speechMs": 0, "unionMs": 0, "captures": 0})
        d["recordedMs"] += r["recordedMs"]
        d["speechMs"] += r["speechMs"]
        d["captures"] += 1
        wins.setdefault(r["day"], []).extend(r["windows"])
    for day, w in wins.items():
        days[day]["unionMs"] = sum(b - a for a, b in merge(w))
    return days


def _id(v) -> str:
    s = str(v or "")
    if not (1 <= len(s) <= 64) or not all(c.isalnum() or c in "-_" for c in s):
        raise ArchiveError("bad id")
    return s


def _tz(v) -> str | None:
    if not v:
        return None
    s = str(v)[:64]
    try:
        ZoneInfo(s)
        return s
    except Exception:
        return None


def _best(seg: dict) -> str:
    """一句话的最好版本:重转过的(qwenText)不空就用它。"""
    q = seg.get("qwenText")
    return q if q and q.strip() else (seg.get("text") or "")


def _live_items(note: dict) -> list[dict]:
    """用户删掉的条目不算,按位置排。"""
    return sorted((i for i in note.get("items") or [] if not i.get("dismissed")), key=lambda i: i.get("position") or 0)


def _now() -> int:
    return int(time.time() * 1000)


def _unlink(p: Path):
    try:
        p.unlink()
    except FileNotFoundError:
        pass
