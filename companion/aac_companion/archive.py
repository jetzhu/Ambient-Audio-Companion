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
- 采集和转写段:手机是它们的来源。电脑自己还不转写(第 4 步第 3 段才有),所以同一条采集再交一次就整份替换。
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
from zoneinfo import ZoneInfo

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
"""
STUB_PREFIX = "[stub transcription"         # 老版本电脑的占位引擎回的字(不是转写)
QWEN_FIELDS = ("qwenText", "qwenEngine", "qwenAt")   # 重转的三样


def _is_stub(q) -> bool:
    return isinstance(q, str) and q.lstrip().startswith(STUB_PREFIX)


def _drop_stub(seg: dict) -> bool:
    """把一段转写里的占位字去掉(9.1、9.2):qwenText 是占位字 → 重转的三样当成没有;
    第一遍的 text 是占位字(老版本手机的"实时云端"先问电脑,存下了占位引擎回的字)→ text 清空、needsQwen 记成要重转。
    返回改没改。"""
    changed = False
    if _is_stub(seg.get("qwenText")):
        seg.update({k: None for k in QWEN_FIELDS})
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
            self.db.execute("UPDATE segments SET body=? WHERE capture_id=? AND start_ms=?", (self._enc(seg, aad), cid, a))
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
            self._drop_index()
            self.db.close()

    def erase(self) -> None:
        """抹掉这份归档(HH-12「抹掉我在家里电脑上的归档」,以及主人的 people remove)。
        先删包着的数据密钥 —— 之后剩下的文件谁也打不开(备份里的旧副本也一样,只要备份里没有 key.json),再删整个目录。
        这个对象之后不能再用。"""
        with self.lock:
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
        # 手机的这一版整份替换电脑上的(电脑自己还不转写)
        self.db.execute("DELETE FROM segments WHERE capture_id=?", (cid,))
        for s in c.get("segments") or []:
            s0, s1 = int(s["startMs"]), int(s["endMs"])
            a0, a1 = start + s0, start + s1
            if any(_segment_hits(a0, a1, f0, f1) for f0, f1 in forgotten):
                continue
            body = {k: s.get(k) for k in ("text", "qwenText", "language", "engine", "qwenEngine", "qwenAt", "confidence", "needsQwen")}
            _drop_stub(body)                               # 占位字不是转写:不收(9.2 合并表)
            self.db.execute("INSERT OR REPLACE INTO segments VALUES(?,?,?,?,?,?)",
                            (cid, s0, s1, a0, a1, self._enc(body, f"seg/{cid}/{s0}")))
        touches_forgotten = any(_overlaps(start, max(end, start + 1), f0, f1) for f0, f1 in forgotten)
        if touches_forgotten:
            audio = "forgotten"
        elif row and row[0]:
            audio = "have"
        else:
            audio = "need" if c.get("hasAudio") else "none"
        return CaptureResult(cid, "ok", audio)

    def _drop_capture(self, cid: str):
        row = self.db.execute("SELECT audio_path FROM captures WHERE id=?", (cid,)).fetchone()
        if row and row[0]:
            _unlink(self.root / row[0])
        self.db.execute("DELETE FROM segments WHERE capture_id=?", (cid,))
        self.db.execute("DELETE FROM captures WHERE id=?", (cid,))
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
            return self._finish_upload(cid, row[0], total, sha256)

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
        self.db.execute("UPDATE captures SET audio_path=?, audio_size=?, audio_sha256=?, audio_received_at=? WHERE id=?",
                        (rel, total, sha256, _now(), cid))
        self._drop_upload(cid)
        return {"received": total, "done": True}

    def _part(self, cid: str) -> Path:
        return self.root / "incoming" / f"{cid}.part"

    def _drop_upload(self, cid: str):
        _unlink(self._part(cid))
        self.db.execute("DELETE FROM uploads WHERE capture_id=?", (cid,))

    def capture_at(self, ms: int) -> dict | None:
        """[ms] 那一刻落在哪段录音里(网页上听出处用):{id, startMs, endMs, hasAudio}。"""
        with self.lock:
            row = self.db.execute("SELECT id, start_ms, end_ms, audio_path FROM captures WHERE start_ms<=? AND end_ms>=? "
                                  "ORDER BY start_ms DESC LIMIT 1", (ms, ms)).fetchone()
        return None if not row else {"id": row[0], "startMs": row[1], "endMs": row[2], "hasAudio": bool(row[3])}

    def audio(self, capture_id: str) -> bytes | None:
        with self.lock:
            row = self.db.execute("SELECT audio_path FROM captures WHERE id=?", (capture_id,)).fetchone()
        if not row or not row[0]:
            return None
        return _open(self.key, (self.root / row[0]).read_bytes(), f"audio/{capture_id}")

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
            if not self.db.execute("SELECT 1 FROM segments WHERE capture_id=? LIMIT 1", (cid,)).fetchone():
                self.db.execute("DELETE FROM captures WHERE id=?", (cid,))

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
            out = []
            for cid, a, abs0, abs1, body, tz in rows:
                seg = self._dec(body, f"seg/{cid}/{a}")
                better = (seg.get("qwenText") or "").strip()
                out.append({"startMs": abs0, "endMs": max(abs1, abs0), "text": better or (seg.get("text") or ""),
                            "stamp": int(seg.get("qwenAt") or 0) if better else 0,
                            "awaiting": bool(seg.get("needsQwen")) and not seg.get("qwenAt"), "tz": tz})
            return out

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

    def get(self, person_id: str) -> Archive:
        with self._lock:
            a = self._open.get(person_id)
            if a is None:
                a = self._open[person_id] = Archive(self.data_dir, person_id)
            return a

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
