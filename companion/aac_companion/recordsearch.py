"""检索:分词和查询照手机端 records/SearchText.kt(两边对同一句话、同一个查询要查出同样的东西),索引只在内存里。

为什么只在内存里:归档里的字是加密的(archive.py);把分好词的原文写进盘上的索引,等于把加密绕过去。
所以每个成员的索引在第一次查询时从归档解密建起来,之后随着同步写入一条一条更新;忘掉一段时间后整个重建。
一个人一年的文字大约 70 MB,建一次要几秒到几十秒(没有量过真数据)。

- 中日韩文字逐字一个词;其余连续的字母数字一个词,小写;含数字且超过 6 字节的词按字母 / 数字拆开、数字 6 位一组。
- ALL:每个词都要有;ANY:任一个;LOOSE(整句问题):中文拆成相邻二字组,英文按词(两个字母以上),任一个。
- 排序用 FTS5 的 bm25(手机端是自己算的 idf × tf/(tf+1),结果相近,不完全一样)。
"""
from __future__ import annotations

import re
import sqlite3
import unicodedata

MAX_DIGIT_TOKEN_BYTES = 6
CANDIDATE_CAP = 50_000
_WS = re.compile(r"\s+")

_CJK_RANGES = (
    (0x3040, 0x30FF), (0x31F0, 0x31FF),            # 平假名、片假名
    (0x3400, 0x4DBF), (0x4E00, 0x9FFF), (0xF900, 0xFAFF), (0x20000, 0x323AF),   # 汉字
    (0x1100, 0x11FF), (0x3130, 0x318F), (0xAC00, 0xD7AF),                       # 谚文
    (0x3005, 0x3007), (0x3021, 0x3029), (0x2E80, 0x2FDF),                       # 汉字的部首、〆々〇
)


def _is_cjk(ch: str) -> bool:
    cp = ord(ch)
    return any(a <= cp <= b for a, b in _CJK_RANGES)


def _emit_word(word: str, out: list[str]) -> None:
    if not any("0" <= c <= "9" for c in word) or len(word.encode()) <= MAX_DIGIT_TOKEN_BYTES:
        out.append(word)
        return
    for m in re.finditer(r"[0-9]+|[^0-9]+", word):
        piece = m.group(0)
        if piece[0].isdigit():
            out.extend(piece[i:i + MAX_DIGIT_TOKEN_BYTES] for i in range(0, len(piece), MAX_DIGIT_TOKEN_BYTES))
        else:
            out.append(piece)


def tokens(text: str) -> list[str]:
    if not text:
        return []
    out: list[str] = []
    word: list[str] = []

    def flush():
        if word:
            _emit_word("".join(word), out)
            word.clear()

    for ch in unicodedata.normalize("NFKC", text):
        if _is_cjk(ch):
            flush()
            out.append(ch)
        elif ch.isalnum():
            word.append(ch.lower())
        else:
            flush()
    flush()
    return out


def index_text(text: str) -> str:
    return " ".join(tokens(text))


def _q(t: str) -> str:
    return '"' + t.replace('"', "") + '"'


def _phrase(toks: list[str]) -> str | None:
    if not toks:
        return None
    return _q(" ".join(toks))


def _loose_terms(query: str) -> list[str]:
    out: list[str] = []
    run: list[str] = []

    def flush_run():
        if len(run) == 1:
            out.append(_q(run[0]))
        else:
            out.extend(_q(f"{run[j]} {run[j + 1]}") for j in range(len(run) - 1))
        run.clear()

    for t in tokens(query):
        if len(t) == 1 and _is_cjk(t):
            run.append(t)
        else:
            flush_run()
            if len(t) >= 2:
                out.append(_q(t))
    flush_run()
    return out


def match_query(query: str, mode: str = "ALL") -> str | None:
    """查询 → FTS5 MATCH 表达式。每一项都加了引号,输入里的任何 FTS 语法都用不上。"""
    mode = (mode or "ALL").upper()
    if mode == "LOOSE":
        terms = _loose_terms(query)
    else:
        terms = [p for p in (_phrase(tokens(w)) for w in _WS.split(query.strip())) if p]
    terms = list(dict.fromkeys(terms))
    if not terms:
        return None
    return (" " if mode == "ALL" else " OR ").join(terms)


class RecordIndex:
    """一个成员的检索索引(内存里的 SQLite FTS5)。不加锁:由 Archive 在自己的锁里调用。"""

    def __init__(self):
        self.db = sqlite3.connect(":memory:", check_same_thread=False)
        self.db.executescript("""
            CREATE TABLE docs (id INTEGER PRIMARY KEY, kind TEXT NOT NULL, ref TEXT NOT NULL, time_ms INTEGER NOT NULL);
            CREATE INDEX docs_ref ON docs(kind, ref);
            CREATE INDEX docs_time ON docs(time_ms);
            CREATE VIRTUAL TABLE fts USING fts5(body, tokenize = 'porter unicode61');
        """)

    def put(self, kind: str, ref: str, time_ms: int, text: str) -> None:
        self.remove(kind, ref)
        body = index_text(text)
        if not body:
            return
        cur = self.db.execute("INSERT INTO docs(kind, ref, time_ms) VALUES(?,?,?)", (kind, ref, int(time_ms)))
        self.db.execute("INSERT INTO fts(rowid, body) VALUES(?,?)", (cur.lastrowid, body))

    def remove(self, kind: str, ref: str) -> None:
        for (rid,) in self.db.execute("SELECT id FROM docs WHERE kind=? AND ref=?", (kind, ref)).fetchall():
            self.db.execute("DELETE FROM fts WHERE rowid=?", (rid,))
            self.db.execute("DELETE FROM docs WHERE id=?", (rid,))

    def remove_prefix(self, kind: str, prefix: str) -> None:
        for (rid,) in self.db.execute("SELECT id FROM docs WHERE kind=? AND substr(ref, 1, ?)=?",
                                      (kind, len(prefix), prefix)).fetchall():
            self.db.execute("DELETE FROM fts WHERE rowid=?", (rid,))
            self.db.execute("DELETE FROM docs WHERE id=?", (rid,))

    def search(self, query: str, mode: str, kinds: list[str], from_ms: int, to_ms: int, limit: int) -> tuple[list[dict], bool]:
        match = match_query(query, mode)
        if match is None or limit <= 0 or not kinds:
            return [], False
        marks = ",".join("?" * len(kinds))
        try:
            rows = self.db.execute(
                f"""SELECT d.kind, d.ref, d.time_ms, bm25(fts) AS s FROM fts JOIN docs d ON d.id = fts.rowid
                    WHERE fts MATCH ? AND d.time_ms BETWEEN ? AND ? AND d.kind IN ({marks})
                    ORDER BY s ASC, d.time_ms DESC LIMIT ?""",
                (match, int(from_ms), int(to_ms), *kinds, min(limit, CANDIDATE_CAP))).fetchall()
        except sqlite3.OperationalError:
            return [], False
        return [{"kind": k, "refId": r, "timeMs": t} for k, r, t, _ in rows], False

    def close(self):
        self.db.close()
