"""faster-whisper(CTranslate2)的适配器:Whisper,CPU 或显卡(docs/speech-service-design.md 7.1;计划 C.5)。

- `WhisperModel(模型目录, device="cpu"|"cuda", device_index, compute_type, cpu_threads)`:模型是本地目录
  (model.bin、config.json、tokenizer.json、vocabulary.*),不给模型名,所以不会去 Hugging Face 拉;工作进程里另有
  `HF_HUB_OFFLINE=1` 和不往外连的钩子。
- 精度 → compute_type:int8 → int8,fp16 → float16,fp32 → float32,int8_fp16 → int8_float16,bf16 → bfloat16。
- `transcribe(数组, language=None(auto)或写的那个, beam_size, vad_filter=False, condition_on_previous_text=False)`:
  只收内存里的 float32 数组,不经文件;段落的字接起来;语言用它认出来的。词级时间戳它有(`word`),这一版不接。
- 要显卡(`device = "cuda…"`)而 CTranslate2 看不到显卡:装载时报 `no_gpu`;没装这个库:`import_error`。
  显卡这一套依赖(ct2-cuda.txt)是下一轮的,这一版在这台电脑上只跑 CPU。
- Whisper 在没人说话的地方会编字(第 20 节复 2):只该喂有人声的段(前门按手机的句子切,不送整段的静音)。
- decode 里认的键:`beam_size`、`language`、`temperature`、`initial_prompt`(都改变输出,进引擎键)、`postprocess`。
"""
from __future__ import annotations

from pathlib import Path

from . import textfix
from .base import AsrEngine, EngineError, empty_result
from .split import join_texts

COMPUTE = {"int8": "int8", "fp16": "float16", "fp32": "float32", "int8_fp16": "int8_float16", "bf16": "bfloat16",
           "int8_bf16": "int8_bfloat16"}
DECODE_KEYS = ("beam_size", "language", "temperature", "initial_prompt", "postprocess")


class FasterWhisperEngine(AsrEngine):
    adapter = "faster_whisper"

    def __init__(self, spec: dict):
        super().__init__(spec)
        self.model_dir = Path(spec["model"])
        self.device = spec.get("device") or "cpu"
        self.precision = spec.get("precision") or "int8"
        self.postprocess = self.decode.get("postprocess")
        self._model = None

    def info(self) -> dict:
        d = super().info()
        d.update({"langs": ["multi"], "codeSwitch": False, "timestamps": "none", "hotwords": "none", "punct": True,
                  "itn": False, "maxItemSec": 30, "modelType": "whisper", "postprocess": self.postprocess})
        return d

    def load(self) -> None:
        for k in self.decode:
            if k not in DECODE_KEYS:
                raise EngineError("unknown_decode_setting")
        if self.postprocess is not None and self.postprocess not in textfix.RULES:
            raise EngineError("unknown_postprocess")
        if self.precision not in COMPUTE:
            raise EngineError("unsupported_precision")
        try:
            import ctranslate2
            from faster_whisper import WhisperModel
        except ImportError:
            raise EngineError("import_error") from None
        cuda = self.device.startswith("cuda")
        _, _, i = self.device.partition(":")
        idx = int(i) if i.isdigit() else 0
        if cuda and ctranslate2.get_cuda_device_count() <= idx:
            raise EngineError("no_gpu")
        if not (self.model_dir / "model.bin").exists():
            raise EngineError("model_missing")
        self._model = WhisperModel(str(self.model_dir), device="cuda" if cuda else "cpu", device_index=idx,
                                   compute_type=COMPUTE[self.precision], cpu_threads=self.threads, num_workers=1,
                                   local_files_only=True)

    def unload(self) -> None:
        self._model = None
        super().unload()

    def _one(self, a) -> dict:
        lang = self.decode.get("language", "auto")
        kw = {}
        if "temperature" in self.decode:
            kw["temperature"] = self.decode["temperature"]
        if self.decode.get("initial_prompt"):
            kw["initial_prompt"] = self.decode["initial_prompt"]
        segments, info = self._model.transcribe(
            a, language=None if lang in ("auto", "", None) else lang, beam_size=int(self.decode.get("beam_size", 5)),
            vad_filter=False, condition_on_previous_text=False, **kw)
        texts = [s.text for s in segments]          # 生成器:走完才算完
        out = empty_result()
        out["text"] = textfix.apply(self.postprocess, join_texts(texts))
        out["lang"] = getattr(info, "language", None) or None
        return out

    def transcribe(self, items: list, opts: dict) -> list[dict]:
        if self._model is None:
            raise EngineError("not_loaded")
        out = []
        for a in items:
            if len(a) == 0:
                out.append(empty_result())
                continue
            try:
                out.append(self._one(a))
            except Exception:
                out.append(empty_result("decode"))
        return out
