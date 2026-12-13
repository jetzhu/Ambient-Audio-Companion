"""aac-speech:语音服务的管事的进程(docs/speech-service-design.md 第 3、5、7、12 节)。

这一版(S2 + S3 的一部分,2026-12-12 jet 定的"先在这台电脑上把本机服务和 SenseVoice 做起来,不加密"):
只听回环、只收不封的请求(6.7)、只有本机登记的那台电脑;引擎跑在工作进程里(7.1),
现在有 `stub`(测试用)和 `sherpa_onnx`(SenseVoice-Small int8)。握手和封(S1)、TLS、远程节点、暂存、合成以后再加。
"""

__version__ = "0.1.0"
