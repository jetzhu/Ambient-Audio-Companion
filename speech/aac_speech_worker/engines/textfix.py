"""引擎出字以后的整理:单独的、有名字的一步(计划 A.3、C13)。

整理的规则写在引擎设置的 `decode.postprocess` 里(比如 `"en-case-1"`),所以它是引擎键的一部分,也在 capabilities
里报出来:换一条规则 = 换一个引擎键,谁用哪条规则转的字一查就知道。引擎原来出的字不存(只在工作进程的内存里,算完就丢)。
只用标准库,管事的进程读设置时也拿 `RULES` 查名字。

`en-case-1`(FireRedASR2 用;它把英文全写成大写、不加标点):
0. 以哪种为主按"词"比:一个汉字(一个音节)算一个,一串连着的拉丁字母(一个英文词)也算一个(`word_share`)。
   复审:原来按字母数比,一个缩写有好几个字母、一个汉字只算一个,"用GPU跑"、"打开WIFI"、"这个API呢" 这种短句
   就成了以英文为主,缩写全被改成小写;
1. 以英文为主的一段(英文词占一半以上):每一串 ASCII 字母都改成小写;单独的 `i` 改成 `I`;
   英文词占 80 % 以上的一段,第一个字母大写;
2. 以汉字为主的一段:五个字母以内的一串照原样(GPU、AI、iPhone 这种缩写、牌子不动,"我们用GPU跑"、"用GPU跑" 不变),
   更长的一串改成小写(FireRed 在中文里夹的长英文词);
3. 连着的空白并成一个,去掉头尾的空白。
**不管的**:连在一起的词("ANDSO"、"FELLOWAMERICANS",要词表才能拆)、没有标点;英文缩写在以英文为主的句子里也变小写("gpu");
以汉字为主的句子里五个字母以内的普通英文词也照原样大写("今天我们讨论 MODEL IS GOOD" 不变:分不出缩写和普通的词,宁可不动)。
搜索不分大小写,显示不完美。以后要拆词或加标点(FireRedPunc)就是新的规则 `en-case-2`,也就是新的引擎键。

`xasr-punct-1`(X-ASR 用):全角的标点前后不要空格("你好 , 世界" → "你好,世界"),再并空白。
"""
from __future__ import annotations

import re

_ASCII_RUN = re.compile(r"[A-Za-z]+")
_LATIN_RUN = re.compile(r"[A-Za-z\u00C0-\u024F]+(?:'[A-Za-z]+)?")
_LONE_I = re.compile(r"(?<![A-Za-z'])i(?![A-Za-z])")
_FIRST = re.compile(r"[A-Za-z]")
_SPACES = re.compile(r"\s+")
_FW_PUNCT = "，。？！、；：「」『』（）《》〈〉…—"
_FW_SPACE = re.compile(r"\s*([" + re.escape(_FW_PUNCT) + r"])\s*")


def is_cjk(ch: str) -> bool:
    o = ord(ch)
    return (0x4E00 <= o <= 0x9FFF or 0x3400 <= o <= 0x4DBF or 0x20000 <= o <= 0x2FA1F or 0xF900 <= o <= 0xFAFF
            or 0x3040 <= o <= 0x30FF or 0xAC00 <= o <= 0xD7AF)


def is_latin(ch: str) -> bool:
    return ("a" <= ch <= "z") or ("A" <= ch <= "Z") or (0xC0 <= ord(ch) <= 0x24F and ch.isalpha())


def letter_counts(text: str) -> tuple[int, int]:
    """(汉字等 CJK 字数, 拉丁字母数)。"""
    cjk = lat = 0
    for ch in text:
        if is_cjk(ch):
            cjk += 1
        elif is_latin(ch):
            lat += 1
    return cjk, lat


def latin_share(text: str) -> float:
    cjk, lat = letter_counts(text)
    return lat / (cjk + lat) if cjk + lat else 0.0


def lang_from_text(text: str) -> str | None:
    """没有语言标记的引擎(FireRed、X-ASR)用:CJK 字占 80 % 以上 → zh,拉丁字母占 80 % 以上 → en,别的不说。"""
    cjk, lat = letter_counts(text)
    n = cjk + lat
    if not n:
        return None
    if cjk / n >= 0.8:
        return "zh"
    if lat / n >= 0.8:
        return "en"
    return None


def word_share(text: str) -> float:
    """英文词(一串连着的拉丁字母算一个)在"汉字 + 英文词"里占多少。"""
    cjk = sum(1 for ch in text if is_cjk(ch))
    words = len(_LATIN_RUN.findall(text))
    return words / (cjk + words) if cjk + words else 0.0


def en_case_1(text: str) -> str:
    share = word_share(text)
    if share >= 0.5:
        out = _ASCII_RUN.sub(lambda m: m.group(0).lower(), text)
        out = _LONE_I.sub("I", out)
        if share >= 0.8:
            m = _FIRST.search(out)
            if m:
                out = out[:m.start()] + out[m.start()].upper() + out[m.start() + 1:]
    else:
        out = _ASCII_RUN.sub(lambda m: m.group(0) if len(m.group(0)) <= 5 else m.group(0).lower(), text)
    return _SPACES.sub(" ", out).strip()


def xasr_punct_1(text: str) -> str:
    return _SPACES.sub(" ", _FW_SPACE.sub(r"\1", text)).strip()


RULES = {"en-case-1": en_case_1, "xasr-punct-1": xasr_punct_1}


def apply(rule: str | None, text: str) -> str:
    if not rule:
        return text
    return RULES[rule](text)
