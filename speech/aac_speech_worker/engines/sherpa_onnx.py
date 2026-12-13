"""sherpa-onnx 的适配器:现在带 SenseVoice-Small(docs/speech-service-design.md 7.2,第 20 节复 2)。

- `sherpa_onnx.OfflineRecognizer.from_sense_voice`,数字规整(`use_itn`)开,语言 `auto`;线程数来自设置(这台电脑 2)。
- 只收内存里的数组(`accept_waveform`),不经文件。
- 回这一段的字和 SenseVoice 认出的语言(`<|en|>` → `en`)。时间戳这一版报 `none`:
  SenseVoice 给的是按词片的时间,拼成句子、按字的那一步(S10 按窗转时要)以后再做。
- 一次交来几段就用 `decode_streams` 一起算;一起算出错时一段一段重算,坏的那一段记 `decode`,不连累别的。
- 引擎键里的解码设置:`use_itn`、`language`、`decoding_method`(这几样改变输出;线程数不改变,不放进去)。
"""
from __future__ import annotations

from pathlib import Path

from .base import AsrEngine, EngineError, empty_result

LANGS = {"zh": "zh", "en": "en", "yue": "yue", "ja": "ja", "ko": "ko"}


def lang_of(tag: str) -> str | None:
    t = (tag or "").strip().strip("<|>").lower()
    return LANGS.get(t)


class SherpaOnnxEngine(AsrEngine):
    adapter = "sherpa_onnx"

    def __init__(self, spec: dict):
        super().__init__(spec)
        self.model_dir = Path(spec["model"])
        self.kind = self.decode.get("model_type", "sense_voice")
        self._rec = None

    def info(self) -> dict:
        d = super().info()
        d.update({"langs": ["zh", "en", "yue", "ja", "ko"], "codeSwitch": True, "timestamps": "none",
                  "hotwords": "none", "punct": True, "itn": bool(self.decode.get("use_itn", True)), "maxItemSec": 30})
        return d

    def load(self) -> None:
        if self.kind != "sense_voice":
            raise EngineError("unsupported_model")
        try:
            import sherpa_onnx
        except ImportError:
            raise EngineError("import_error") from None
        model = self.model_dir / self.spec.get("model_file", "model.int8.onnx")
        tokens = self.model_dir / "tokens.txt"
        if not model.exists() or not tokens.exists():
            raise EngineError("model_missing")
        lang = self.decode.get("language", "auto")
        self._rec = sherpa_onnx.OfflineRecognizer.from_sense_voice(
            model=str(model), tokens=str(tokens), num_threads=self.threads,
            use_itn=bool(self.decode.get("use_itn", True)), language="" if lang == "auto" else lang,
            decoding_method=self.decode.get("decoding_method", "greedy_search"), provider="cpu", debug=False)

    def unload(self) -> None:
        self._rec = None
        super().unload()

    def _one(self, a) -> dict:
        s = self._rec.create_stream()
        s.accept_waveform(16000, a)
        self._rec.decode_stream(s)
        return self._res(s.result)

    @staticmethod
    def _res(r) -> dict:
        out = empty_result()
        out["text"] = (r.text or "").strip()
        out["lang"] = lang_of(getattr(r, "lang", ""))
        return out

    def transcribe(self, items: list, opts: dict) -> list[dict]:
        if self._rec is None:
            raise EngineError("not_loaded")
        idx = [i for i, a in enumerate(items) if len(a) > 0]
        out = [empty_result() for _ in items]
        if not idx:
            return out
        try:
            streams = []
            for i in idx:
                s = self._rec.create_stream()
                s.accept_waveform(16000, items[i])
                streams.append(s)
            self._rec.decode_streams(streams)
            for i, s in zip(idx, streams):
                out[i] = self._res(s.result)
        except Exception:
            for i in idx:
                try:
                    out[i] = self._one(items[i])
                except Exception:
                    out[i] = empty_result("decode")
        return out
