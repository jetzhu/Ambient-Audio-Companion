"""sherpa-onnx 的适配器:按模型种类(`decode.model_type`)一张表(docs/speech-service-design.md 7.2;计划 A.3、C.2)。

| model_type     | 构造                                   | 默认的文件(引擎设置里 `files = {…}` 可以改)                                 | 量过没有 |
|----------------|----------------------------------------|-----------------------------------------------------------------------------|----------|
| `sense_voice`  | `from_sense_voice`(不写 model_type 就是它,所以 SenseVoice 原来的引擎键不变) | model.int8.onnx、tokens.txt                     | 真模型   |
| `fire_red_asr` | `from_fire_red_asr`                    | encoder.int8.onnx、decoder.int8.onnx、tokens.txt                            | 真模型   |
| `transducer`   | `from_transducer`(X-ASR)             | encoder-epoch-99-avg-1.int8.onnx、decoder-epoch-99-avg-1.onnx、joiner-epoch-99-avg-1.int8.onnx、tokens.txt | 真模型 |
| `qwen3_asr`    | `from_qwen3_asr`                       | conv_frontend.onnx、encoder.int8.onnx、decoder.int8.onnx(旁边的 .data 由 onnxruntime 自己读)、tokenizer/ | 真模型(1.7B q8) |
| `paraformer`   | `from_paraformer`                      | model.int8.onnx、tokens.txt                                                 | 只用假的 sherpa 测过 |
| `funasr_nano`  | `from_funasr_nano`                     | encoder_adaptor.int8.onnx、llm.int8.onnx、embedding.int8.onnx、Qwen3-0.6B/(包里的实际名字没核,装的时候用 files 改) | 只用假的 sherpa 测过 |

- 只收内存里的数组(`accept_waveform`),不经文件。一次交来几段就用 `decode_streams` 一起算;一起算出错时一段一段重算,
  坏的那一段记 `decode`,不连累别的。
- `decode` 里除了 `model_type`、`postprocess`,别的键原样交给构造函数(每种只认表里那几个,写错了装载时报
  `unknown_decode_setting`,不悄悄忽略)。这些都改变输出,进引擎键;线程数不改变输出,不进。
- `device = "cuda…"` 时 `provider = "cuda"`(要 onnx-cuda 那套依赖);这台机器没有显卡就报 `no_gpu`,装的 sherpa-onnx
  不是显卡版就报 `runtime_no_cuda`(`check_cuda_build`):都不让 sherpa 悄悄退回 CPU。
  `cuda:N` 的 N 用 `CUDA_VISIBLE_DEVICES` 选(一个工作进程只用一块卡)。
- 语言:SenseVoice 自己报;别的有标记就用,没有就按字算(`textfix.lang_from_text`:CJK 字 80 % 以上 zh,拉丁字母 80 % 以上 en)。
- 太长的一段(FireRed 超过 55 秒)在最静的地方切开分开转再接起来(`split.py`);节点平时把每段卡在 30 秒,这一步平时用不上。
- `decode.postprocess` 是转完以后的整理(`textfix.py`,比如 FireRed 的 `en-case-1`),在 capabilities 里报出来。
"""
from __future__ import annotations

import os
from pathlib import Path

from . import textfix
from .base import AsrEngine, EngineError, empty_result
from .split import join_texts, split_on_silence

LANGS = {"zh": "zh", "en": "en", "yue": "yue", "ja": "ja", "ko": "ko"}

# 每种:构造函数、默认的文件、decode 里认哪几个键、报给 capabilities 的能力、一段最长几秒(超过就在静处切开)
TYPES: dict[str, dict] = {
    "sense_voice": {
        "ctor": "from_sense_voice", "files": {"model": "model.int8.onnx", "tokens": "tokens.txt"},
        "decode": ("use_itn", "language", "decoding_method"),
        "info": {"langs": ["zh", "en", "yue", "ja", "ko"], "codeSwitch": True, "punct": True, "maxItemSec": 30},
        "split_s": None},
    "fire_red_asr": {
        "ctor": "from_fire_red_asr",
        "files": {"encoder": "encoder.int8.onnx", "decoder": "decoder.int8.onnx", "tokens": "tokens.txt"},
        "decode": ("decoding_method",),
        "info": {"langs": ["zh", "en"], "codeSwitch": True, "punct": False, "itn": False, "maxItemSec": 60},
        "split_s": 55.0},
    "transducer": {
        "ctor": "from_transducer",
        "files": {"encoder": "encoder-epoch-99-avg-1.int8.onnx", "decoder": "decoder-epoch-99-avg-1.onnx",
                  "joiner": "joiner-epoch-99-avg-1.int8.onnx", "tokens": "tokens.txt"},
        "decode": ("decoding_method", "max_active_paths", "blank_penalty"),
        "info": {"langs": ["zh", "en"], "codeSwitch": True, "punct": True, "itn": False, "maxItemSec": 30},
        "split_s": None},
    "paraformer": {
        "ctor": "from_paraformer", "files": {"paraformer": "model.int8.onnx", "tokens": "tokens.txt"},
        "decode": ("decoding_method",),
        "info": {"langs": ["zh"], "codeSwitch": False, "punct": False, "itn": False, "maxItemSec": 30},
        "split_s": None},
    "funasr_nano": {
        "ctor": "from_funasr_nano",
        "files": {"encoder_adaptor": "encoder_adaptor.int8.onnx", "llm": "llm.int8.onnx",
                  "embedding": "embedding.int8.onnx", "tokenizer": "Qwen3-0.6B"},
        "decode": ("decoding_method", "system_prompt", "user_prompt", "max_new_tokens", "temperature", "top_p", "seed",
                   "language", "itn"),
        "info": {"langs": ["zh", "en", "ja"], "codeSwitch": True, "punct": True, "itn": True, "maxItemSec": 30},
        "split_s": 30.0},
    "qwen3_asr": {
        "ctor": "from_qwen3_asr",
        "files": {"conv_frontend": "conv_frontend.onnx", "encoder": "encoder.int8.onnx", "decoder": "decoder.int8.onnx",
                  "tokenizer": "tokenizer"},
        "decode": ("decoding_method", "max_total_len", "max_new_tokens", "temperature", "top_p", "seed"),
        "info": {"langs": ["zh", "en"], "codeSwitch": True, "punct": True, "itn": True, "maxItemSec": 30},
        "split_s": 30.0},
}
NOT_CTOR = ("model_type", "postprocess")      # decode 里不交给构造函数的键


def lang_of(tag: str) -> str | None:
    t = (tag or "").strip().strip("<|>").lower()
    return LANGS.get(t)


def provider_of(device: str) -> str:
    return "cuda" if (device or "cpu").startswith("cuda") else "cpu"


def check_cuda(device: str) -> None:
    """要显卡的引擎装载前:这台机器看不到那块卡就报 no_gpu(sherpa 自己会悄悄退回 CPU,慢十几倍还不说)。
    `cuda:N` 用 CUDA_VISIBLE_DEVICES 选;一个工作进程只用一块卡。"""
    from aac_speech import hw
    _, _, i = device.partition(":")
    idx = int(i) if i.isdigit() else 0
    if not any(g.get("index") == idx for g in hw.gpus()):
        raise EngineError("no_gpu")
    cur = os.environ.get("AAC_SPEECH_CUDA_INDEX")
    if cur is not None and cur != str(idx):
        raise EngineError("one_gpu_per_worker")
    os.environ["AAC_SPEECH_CUDA_INDEX"] = str(idx)
    os.environ["CUDA_VISIBLE_DEVICES"] = str(idx)


CUDA_PROVIDER_LIBS = ("libonnxruntime_providers_cuda.so", "onnxruntime_providers_cuda.dll")


def _dist_version(name: str) -> str | None:
    from importlib import metadata
    try:
        return metadata.version(name)
    except metadata.PackageNotFoundError:
        return None


def check_cuda_build(pkg) -> None:
    """装上的 sherpa-onnx 是不是显卡版(复审:看得到卡不等于能用卡)。CPU 版收到 provider = "cuda" 时只在标准错误
    (我们丢掉的)里说一句 "Fallback to cpu!",照样出字,慢十几倍。三样都要对,不然报 runtime_no_cuda:
    - sherpa-onnx 这个包的版本带 `+cuda`(k2-fsa 的显卡轮子是 2.0.4+cuda12.cudnn9.onnxruntime1.28.2 这种);
    - 没有另装一个不带 `+cuda` 的 sherpa-onnx-core(PyPI 上 CPU 版的核心,装上就盖掉轮子里的 onnxruntime);
    - 包的目录里有 onnxruntime 的 CUDA provider 库。
    会走到这里的情形:仓库里、开发时 worker_python 退回管事的进程的 python(装的是 CPU 版),或者依赖装错了。"""
    v = _dist_version("sherpa-onnx")
    core = _dist_version("sherpa-onnx-core")
    if v is None or "+cuda" not in v or (core is not None and "+cuda" not in core):
        raise EngineError("runtime_no_cuda")
    root = Path(getattr(pkg, "__file__", "") or ".").resolve().parent
    dirs = [root] + sorted(root.parent.glob("sherpa_onnx*.libs"))
    if not any(any(d.rglob(n)) for d in dirs for n in CUDA_PROVIDER_LIBS):
        raise EngineError("runtime_no_cuda")


class SherpaOnnxEngine(AsrEngine):
    adapter = "sherpa_onnx"

    def __init__(self, spec: dict):
        super().__init__(spec)
        self.model_dir = Path(spec["model"])
        self.kind = self.decode.get("model_type", "sense_voice")
        self.postprocess = self.decode.get("postprocess")
        self.device = spec.get("device") or "cpu"
        self._rec = None
        t = TYPES.get(self.kind)
        self.files = dict(t["files"]) if t else {}
        if t and self.kind == "sense_voice" and spec.get("model_file"):
            self.files["model"] = spec["model_file"]            # 早先的写法
        self.files.update(spec.get("files") or {})

    def info(self) -> dict:
        d = super().info()
        t = TYPES.get(self.kind)
        if t:
            d.update(t["info"])
        if self.kind == "sense_voice":
            d["itn"] = bool(self.decode.get("use_itn", True))
        d.update({"timestamps": "none", "hotwords": "none", "modelType": self.kind, "postprocess": self.postprocess})
        return d

    def _ctor_kwargs(self) -> dict:
        t = TYPES[self.kind]
        kw: dict = {}
        for k, v in self.decode.items():
            if k in NOT_CTOR:
                continue
            if k not in t["decode"]:
                raise EngineError("unknown_decode_setting")
            kw[k] = v
        if self.kind == "sense_voice":
            lang = kw.pop("language", "auto")
            kw["language"] = "" if lang == "auto" else lang
            kw["use_itn"] = bool(kw.get("use_itn", True))
            kw.setdefault("decoding_method", "greedy_search")
        if self.kind == "funasr_nano" and kw.get("language") == "auto":
            kw["language"] = ""
        return kw

    def load(self) -> None:
        if self.kind not in TYPES:
            raise EngineError("unsupported_model")
        if self.postprocess is not None and self.postprocess not in textfix.RULES:
            raise EngineError("unknown_postprocess")
        if provider_of(self.device) == "cuda":
            check_cuda(self.device)
        try:
            import sherpa_onnx
        except ImportError:
            raise EngineError("import_error") from None
        if provider_of(self.device) == "cuda":
            check_cuda_build(sherpa_onnx)
        paths = {}
        for arg, name in self.files.items():
            p = self.model_dir / name
            if not p.exists():
                raise EngineError("model_missing")
            paths[arg] = str(p)
        kw = self._ctor_kwargs()
        ctor = getattr(sherpa_onnx.OfflineRecognizer, TYPES[self.kind]["ctor"])
        self._rec = ctor(**paths, num_threads=self.threads, provider=provider_of(self.device), debug=False, **kw)

    def unload(self) -> None:
        self._rec = None
        super().unload()

    def _decode_one(self, a):
        s = self._rec.create_stream()
        s.accept_waveform(16000, a)
        self._rec.decode_stream(s)
        return s.result

    def _finish(self, raw_texts: list[str], tags: list[str]) -> dict:
        out = empty_result()
        text = textfix.apply(self.postprocess, join_texts(raw_texts))
        out["text"] = text
        lang = None
        for tag in tags:
            lang = lang or lang_of(tag)
        if lang is None and self.kind != "sense_voice":
            lang = textfix.lang_from_text(text)
        out["lang"] = lang
        return out

    def transcribe(self, items: list, opts: dict) -> list[dict]:
        if self._rec is None:
            raise EngineError("not_loaded")
        split_s = TYPES[self.kind]["split_s"]
        out = [empty_result() for _ in items]
        pieces: list[tuple[int, object]] = []          # (第几段, 一块数组)
        for i, a in enumerate(items):
            if len(a) == 0:
                continue
            for p in (split_on_silence(a, split_s) if split_s else [a]):
                if len(p):
                    pieces.append((i, p))
        if not pieces:
            return out
        results: list = [None] * len(pieces)
        failed: set[int] = set()
        try:
            streams = []
            for _, p in pieces:
                s = self._rec.create_stream()
                s.accept_waveform(16000, p)
                streams.append(s)
            self._rec.decode_streams(streams)
            results = [s.result for s in streams]
        except Exception:
            for k, (_, p) in enumerate(pieces):
                try:
                    results[k] = self._decode_one(p)
                except Exception:
                    failed.add(pieces[k][0])
        by_item: dict[int, tuple[list[str], list[str]]] = {}
        for k, (i, _) in enumerate(pieces):
            r = results[k]
            if r is None:
                continue
            texts, tags = by_item.setdefault(i, ([], []))
            texts.append((r.text or "").strip())
            tags.append(getattr(r, "lang", "") or "")
        for i in range(len(items)):
            if i in failed:
                out[i] = empty_result("decode")
            elif i in by_item:
                out[i] = self._finish(*by_item[i])
        return out
