"""模型文件的清单 models.lock(docs/speech-service-design.md 5.8、12.5)。

清单里每个模型:从哪儿来、每个文件的大小和 SHA-256。引擎键里的"模型版本"取主文件散列的前 12 位。
- **装和下载时**核一遍散列(`aac-speech models verify`,可以随时再核);
- **启动时**只对文件在不在、大小对不对,不把几百 MB 的文件重新算一遍;`models verify` 核过的,另记下每个文件的
  大小和修改时间(`data/models-verified.json`),启动时也对一下:换了、坏了而大小没变的,报 `model_changed`(5.8)。

**装的目录里模型按版本分开放**(复审):`models/<清单里的名字>/<这一项的散列前 12 位>/`(这一项里每个文件的名字和
SHA-256 合起来算的散列,只换了 tokens.txt 这种副文件也是新目录)。每一版代码按自己的
`models.lock` 找自己的那个子目录,所以升级时拷进来的新模型不会盖掉现用那一版的,自测没过、退回都不受影响。
没有这一层子目录时(开发时直接指到一个放着模型文件的目录)就用那个目录本身。

文件名里可以有 `/`(Qwen 的 `tokenizer/vocab.json`):就是模型目录下面的子目录。
`fetch` 表(从哪儿下、整包的散列)只是记录,下一轮的 `models fetch` 用;这里只读进来,别的都不看。
还没有散列的项(`provenance = "unverified"`、`files = []`)读得进来,但 `verified` 是 False:用它的引擎不装。
"""
from __future__ import annotations

import hashlib
import json
import re
import tomllib
from dataclasses import dataclass
from pathlib import Path


@dataclass
class LockedFile:
    name: str
    size: int
    sha256: str


@dataclass
class LockedModel:
    id: str
    source: str
    provenance: str
    files: list[LockedFile]
    main: str
    fetch: dict | None = None

    @property
    def verified(self) -> bool:
        """每个文件都有大小和散列(没下载过、还没算的那几项不算)。"""
        return bool(self.files) and all(len(f.sha256) == 64 for f in self.files)

    @property
    def dir_id(self) -> str:
        """装的目录里这一份模型的子目录名:每个文件的名字和散列合起来的散列,前 12 位。"""
        h = hashlib.sha256()
        for f in sorted(self.files, key=lambda x: x.name):
            h.update(f"{f.name}\0{f.size}\0{f.sha256}\n".encode())
        return h.hexdigest()[:12]

    @property
    def main_sha256(self) -> str:
        for f in self.files:
            if f.name == self.main:
                return f.sha256
        return self.files[0].sha256 if self.files else ""


def load_lock(path: Path) -> dict[str, LockedModel]:
    with open(path, "rb") as f:
        d = tomllib.load(f)
    out = {}
    for mid, m in (d.get("models") or {}).items():
        files = [LockedFile(name=x["name"], size=int(x["size"]), sha256=str(x["sha256"]).lower()) for x in m.get("files", [])]
        for f in files:
            parts = f.name.split("/")
            if f.name.startswith("/") or "\\" in f.name or any(x in ("", ".", "..") for x in parts):
                raise ValueError("models.lock: bad file name")
        fetch = m.get("fetch")
        out[mid] = LockedModel(id=mid, source=m.get("source", ""), provenance=m.get("provenance", "unverified"),
                               files=files, main=m.get("main", files[0].name if files else ""),
                               fetch=dict(fetch) if isinstance(fetch, dict) else None)
    return out


STAMPS = "models-verified.json"
_SHA12 = re.compile(r"^[0-9a-f]{12}$")


def model_dir_for(model: LockedModel, base: Path) -> Path:
    """这一版用的模型目录:有 `<base>/<dir_id>/` 就用它,没有就用 base 本身(开发时的平铺目录)。"""
    sub = Path(base) / model.dir_id
    return sub if sub.is_dir() else Path(base)


def versioned_dir(model: LockedModel, base: Path) -> Path:
    """装的时候往哪儿拷:总是带散列的那一层。"""
    return Path(base) / model.dir_id


def is_version_dir(p: Path) -> bool:
    return bool(_SHA12.match(p.name)) and p.is_dir() and not p.is_symlink()


def stamp_of(model: LockedModel, model_dir: Path) -> dict:
    """每个文件的大小和修改时间(纳秒)。只有数字。"""
    out = {}
    for f in model.files:
        st = (model_dir / f.name).stat()
        out[f.name] = [st.st_size, st.st_mtime_ns]
    return out


def load_stamps(data_dir: Path) -> dict:
    try:
        d = json.loads((Path(data_dir) / STAMPS).read_text())
        return d if isinstance(d, dict) else {}
    except (OSError, ValueError):
        return {}


def quick_check(model: LockedModel, model_dir: Path, stamp: dict | None = None) -> str | None:
    """启动时用:文件在不在、大小对不对;核过时记下的修改时间对不对。对就回 None,不对回原因代码。"""
    for f in model.files:
        p = model_dir / f.name
        try:
            st = p.stat()
        except OSError:
            return "model_missing"
        if st.st_size != f.size:
            return "model_size_mismatch"
        if stamp is not None:
            rec = stamp.get(f.name)
            if not isinstance(rec, list) or len(rec) != 2 or rec != [st.st_size, st.st_mtime_ns]:
                return "model_changed"           # 核过以后被换过、动过:再跑一遍 models verify
    return None


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def full_check(model: LockedModel, model_dir: Path) -> dict:
    """把每个文件的散列算一遍。返回 {文件名: ok | missing | size | sha256}。"""
    res = {}
    for f in model.files:
        p = model_dir / f.name
        if not p.exists():
            res[f.name] = "missing"
        elif p.stat().st_size != f.size:
            res[f.name] = "size"
        elif sha256_file(p) != f.sha256:
            res[f.name] = "sha256"
        else:
            res[f.name] = "ok"
    return res
