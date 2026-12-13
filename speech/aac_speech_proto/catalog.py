"""引擎目录(计划 C.1):`catalog.json` 的读法。只用标准库,节点和前门(S4 把 aac_speech_proto 拷过去)用同一份。

目录里每个引擎:编号(= speech.toml 里的引擎名 = qwenEngine 的 `pc/<编号>`)、怎么跑(适配器、runtime、设备、精度、
工作进程那一类和要不要 live 进程)、会改变输出的设置(decode,和 speech.toml 里写的一样,所以引擎键一样)、
发表过的对话错误率(Open VN 普通话对话组 CER,一个出处;没有的写 null 加一句另外的数 `alt`,不拿来排序)、
在哪台机器上量过多快(`rtfRef`,不是这台节点量的就只是参考)。下载的细节在 models.lock。
"""
from __future__ import annotations

import json
from dataclasses import dataclass
from functools import lru_cache
from pathlib import Path

PATH = Path(__file__).with_name("catalog.json")


@dataclass(frozen=True)
class Catalog:
    schema: int
    updated: str
    sources: dict
    references: list
    entries: list

    def get(self, engine_id: str) -> dict | None:
        for e in self.entries:
            if e["id"] == engine_id:
                return e
        return None

    def by_family(self, family: str) -> list[dict]:
        return [e for e in self.entries if e.get("family") == family]

    def conv_error(self, engine_id: str) -> tuple[float | None, str | None]:
        """(Open VN 对话组 CER,出处的编号);没有这个引擎或没有数时值是 None。"""
        e = self.get(engine_id)
        if not e:
            return None, None
        ce = e.get("convError") or {}
        return ce.get("value"), ce.get("source")

    def ids(self) -> list[str]:
        return [e["id"] for e in self.entries]

    def default_repass(self) -> str | None:
        return next((e["id"] for e in self.entries if e.get("defaultRepassHere")), None)


def parse(d: dict) -> Catalog:
    if not isinstance(d, dict) or d.get("schema") != 1 or not isinstance(d.get("engines"), list):
        raise ValueError("catalog")
    return Catalog(schema=1, updated=str(d.get("updated", "")), sources=dict(d.get("sources") or {}),
                   references=list(d.get("references") or []), entries=list(d["engines"]))


@lru_cache(maxsize=4)
def load(path: str | None = None) -> Catalog:
    with open(path or PATH, encoding="utf-8") as f:
        return parse(json.load(f))
