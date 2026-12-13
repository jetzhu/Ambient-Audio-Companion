"""节点的设置:speech.toml(docs/speech-service-design.md 12.4),用标准库的 tomllib 读。

相对路径都相对于 speech.toml 所在的目录。读的时候就把不许的组合挡掉:
- 这一版没有 TLS、没有封(S1 之前),所以**只许听回环**(字面上的 127.0.0.1 或 ::1;`localhost` 不认,6.7);
- `allow_unsealed = true` 而监听地址不是回环的:拒绝启动(6.7 的第 ② 条);
- 暂存(6.3)这一版不做,写了 `enabled = true` 也拒绝启动,免得以为开了。
- `[limits]` 每一项查类型和范围(写成字符串的数、负的时限都挡掉,报 ConfigError 而不是一串回溯),
  另查几样互相的关系:`queue_mb` 不小于 `max_job_mb`(不然最大的作业永远 429),`max_job_mb` 不超过管道一条消息的上限。
"""
from __future__ import annotations

import ipaddress
import os
import tomllib
from dataclasses import dataclass, field
from pathlib import Path

PACKAGE_ROOT = Path(__file__).resolve().parent.parent      # speech/
MAX_JOB_MB = 64                    # 一批交给工作进程的音频是一条管道消息,最多 64 MiB(aac_speech_proto.pipe.MAX_PAYLOAD)
DEFAULT_LOCK = PACKAGE_ROOT / "models.lock"
ADAPTERS = ("stub", "sherpa_onnx")


class ConfigError(ValueError):
    pass


@dataclass
class ServiceCfg:
    name: str = "this-pc"
    host: str = "127.0.0.1"
    port: int = 8790
    tls: bool = False
    allow_unsealed: bool = True
    data_dir: Path = Path("data")
    runtime_dir: Path | None = None        # None = $XDG_RUNTIME_DIR/aac-speech(没有就用系统临时目录下一个只有自己能进的)
    log_file: Path | None = None           # None = 标准错误(systemd 收进日志)
    models_lock: Path = DEFAULT_LOCK
    engine_output: str = "discard"         # discard | keep(调试用;启动时大字警告:引擎的输出可能含内容)
    bench_sample: Path | None = None       # 量速度、自测用的公开样本(16 kHz 单声道 16 位 WAV);不配就用合成的声音

    @property
    def listen(self) -> str:
        return f"[{self.host}]:{self.port}" if ":" in self.host else f"{self.host}:{self.port}"


@dataclass
class LimitsCfg:
    max_inflight: int = 4          # 一台电脑在这里排着和在算的 fresh + bulk 作业最多几个
    max_live: int = 4              # live 另算,不被大批量占掉(8.6)
    queue_mb: int = 256            # 排着的 PCM 一共多少
    max_job_mb: int = 8            # 一个作业的请求体
    max_item_sec: int = 30
    threads: int = 2               # 引擎线程数;0 = 自己看核数
    idle_unload_s: int = 600       # 0 = 不卸
    live_worker: str = "auto"      # auto | on | off:给 live 留一个常驻的工作进程(没有显卡时 auto = on)
    live_quiet_s: int = 20         # live 做完后这么多秒里 fresh、bulk 不派新的话段
    fresh_on_battery: bool = False
    bulk_on_battery: bool = False
    result_ttl_s: int = 900
    queued_ttl_s: int = 3600       # 排着的作业电脑多久不来问(也没有进展)就过期;电脑一直在问就一直等(8.7)
    timeout_base_s: float = 30.0   # 一批话段的时限 = base + factor × 人声秒数 × 实时率(8.7)
    timeout_factor: float = 4.0
    tombstones_max: int = 100000   # 每台电脑最多记多少个见过的编号(不封的这一版没有会话,记到服务重启)
    enrol_claim_s: int = 900       # 本机登记的那个文件多久作废(4.2:15 分钟)
    batch_items: int = 1           # 一次交给工作进程几段;段与段之间是能插队、能取消的点


@dataclass
class WorkerCfg:
    family: str
    python: str = ""               # 这一类运行库的虚拟环境里的 python;空 = 和管事的进程同一个


@dataclass
class EngineCfg:
    name: str
    adapter: str
    worker: str
    model: Path | None = None
    lock: str = ""                 # models.lock 里的哪一项
    device: str = "cpu"
    precision: str = "fp32"
    threads: int = 0               # 0 = 用 [limits] threads
    decode: dict = field(default_factory=dict)   # 会改变输出的设置,进引擎键
    rtf_estimate: float = 1.0      # 还没量过速度时估时限用
    test: bool = False             # 占位引擎:只给测试和故障注入,路由器平时不用

    @property
    def is_stub(self) -> bool:
        return self.adapter == "stub"


@dataclass
class Config:
    service: ServiceCfg
    limits: LimitsCfg
    workers: dict[str, WorkerCfg]
    engines: dict[str, EngineCfg]
    base_dir: Path
    path: Path | None = None

    @property
    def data_dir(self) -> Path:
        return self.service.data_dir

    def worker_python(self, family: str) -> str:
        """这一类工作进程用哪个 python。设置里写了就用写的;没写时,装好的版本里有
        `releases/<版本>/venvs/<类>/` 就用它(install.sh 的布局,12.2);都没有就回空,和管事的进程同一个。"""
        w = self.workers.get(family)
        if w and w.python:
            return w.python
        return str(release_venv_python(family) or "")


def release_venv_python(family: str) -> Path | None:
    """装好的布局里,这一版自己的 `venvs/<类>/` 里的 python;不是装好的布局(比如在仓库里跑测试)回 None。
    代码在 `releases/<版本>/code/`,所以虚拟环境在 `PACKAGE_ROOT.parent / "venvs"`。"""
    venv = PACKAGE_ROOT.parent / "venvs" / family
    exe = venv / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
    return exe if exe.exists() else None


def is_loopback_literal(host: str) -> bool:
    """字面上的 127.0.0.1 或 ::1(和 127/8 里的别的地址)。主机名一律不认,localhost 也不认。"""
    try:
        return ipaddress.ip_address(host).is_loopback
    except ValueError:
        return False


def _split_listen(s: str) -> tuple[str, int]:
    s = s.strip()
    if s.startswith("["):
        host, _, port = s[1:].partition("]:")
    else:
        host, _, port = s.rpartition(":")
    if not host or not port.isdigit():
        raise ConfigError("service.listen 要写成 地址:端口")
    p = int(port)
    if not 0 <= p <= 65535:
        raise ConfigError("service.listen 的端口不对")
    return host, p


def _path(base: Path, v, default: Path | None = None) -> Path | None:
    if v in (None, ""):
        return default
    p = Path(os.path.expanduser(str(v)))
    return p if p.is_absolute() else (base / p)


def _pick(d: dict, cls, skip=()) -> dict:
    names = {f for f in cls.__dataclass_fields__} - set(skip)
    unknown = set(d) - names - set(skip)
    if unknown:
        raise ConfigError(f"不认识的设置:{', '.join(sorted(unknown))}")
    return {k: v for k, v in d.items() if k in names}


def from_dict(d: dict, base_dir: Path, path: Path | None = None) -> Config:
    base_dir = Path(base_dir)
    sd = dict(d.get("service") or {})
    listen = sd.pop("listen", "127.0.0.1:8790")
    host, port = _split_listen(listen)
    for key in ("data_dir", "runtime_dir", "log_file", "models_lock", "bench_sample"):
        sd.pop(key, None)
    svc = ServiceCfg(**_pick(sd, ServiceCfg, skip=("host", "port")), host=host, port=port)
    raw = d.get("service") or {}
    svc.data_dir = _path(base_dir, raw.get("data_dir"), base_dir / "data")  # type: ignore[assignment]
    svc.runtime_dir = _path(base_dir, raw.get("runtime_dir"))
    svc.log_file = _path(base_dir, raw.get("log_file"))
    svc.models_lock = _path(base_dir, raw.get("models_lock"), DEFAULT_LOCK)  # type: ignore[assignment]
    svc.bench_sample = _path(base_dir, raw.get("bench_sample"))
    if svc.engine_output not in ("discard", "keep"):
        raise ConfigError("service.engine_output 只能是 discard 或 keep")

    lim = LimitsCfg(**_pick(dict(d.get("limits") or {}), LimitsCfg))
    _check_limits(lim)
    if lim.threads <= 0:
        lim.threads = max(1, (os.cpu_count() or 2) // 2)

    if (d.get("spool") or {}).get("enabled"):
        raise ConfigError("暂存(spool)这一版没有做;节点上什么内容都不落盘(6.3)")

    # ---- 这一版的硬规矩:只听回环 ----
    if svc.allow_unsealed and not is_loopback_literal(svc.host):
        raise ConfigError("allow_unsealed = true 只许和回环地址(127.0.0.1 或 ::1)一起用(6.7)")
    if not is_loopback_literal(svc.host):
        raise ConfigError("这一版没有 TLS 和封(S1 之前),只许听回环地址(127.0.0.1 或 ::1)")
    if svc.tls:
        raise ConfigError("TLS 这一版还没有做(S1);本机节点写 tls = false")

    workers: dict[str, WorkerCfg] = {}
    for fam, wd in (d.get("workers") or {}).items():
        workers[fam] = WorkerCfg(family=fam, **_pick(dict(wd or {}), WorkerCfg, skip=("family",)))
        if workers[fam].python:
            workers[fam].python = str(_path(base_dir, workers[fam].python))

    engines: dict[str, EngineCfg] = {}
    for name, ed in ((d.get("engines") or {}).get("asr") or {}).items():
        ed = dict(ed or {})
        model = _path(base_dir, ed.pop("model", None))
        e = EngineCfg(name=name, model=model, **_pick(ed, EngineCfg, skip=("name", "model")))
        if e.adapter not in ADAPTERS:
            raise ConfigError(f"引擎 {name}:不认识的适配器 {e.adapter}")
        if e.adapter == "stub":
            e.test = True
        elif e.model is None:
            raise ConfigError(f"引擎 {name}:没有写 model")
        if not isinstance(e.decode, dict):
            raise ConfigError(f"引擎 {name}:decode 要是一张表")
        if e.threads <= 0:
            e.threads = lim.threads
        workers.setdefault(e.worker, WorkerCfg(family=e.worker))
        engines[name] = e
    if (d.get("engines") or {}).get("tts"):
        raise ConfigError("合成(engines.tts)这一版还没有做(S12)")
    return Config(service=svc, limits=lim, workers=workers, engines=engines, base_dir=base_dir, path=path)


def _check_limits(lim: LimitsCfg) -> None:
    for name, f in LimitsCfg.__dataclass_fields__.items():
        v = getattr(lim, name)
        want = f.type if isinstance(f.type, str) else getattr(f.type, "__name__", "")
        if want == "bool":
            ok = isinstance(v, bool)
        elif want == "int":
            ok = isinstance(v, int) and not isinstance(v, bool)
        elif want == "float":
            ok = isinstance(v, (int, float)) and not isinstance(v, bool)
        elif want == "str":
            ok = isinstance(v, str)
        else:
            ok = True
        if not ok:
            raise ConfigError(f"limits.{name} 要是 {want}")
    if lim.live_worker not in ("auto", "on", "off"):
        raise ConfigError("limits.live_worker 只能是 auto、on、off")
    for k in ("max_inflight", "max_live", "queue_mb", "max_job_mb", "max_item_sec", "batch_items", "tombstones_max"):
        if getattr(lim, k) < 1:
            raise ConfigError(f"limits.{k} 至少是 1")
    for k in ("idle_unload_s", "live_quiet_s", "timeout_factor", "threads"):
        if getattr(lim, k) < 0:
            raise ConfigError(f"limits.{k} 不能是负的")
    for k in ("result_ttl_s", "queued_ttl_s", "timeout_base_s", "enrol_claim_s"):
        if not getattr(lim, k) > 0:
            raise ConfigError(f"limits.{k} 要大于 0")
    if lim.max_job_mb > MAX_JOB_MB:
        raise ConfigError(f"limits.max_job_mb 最多 {MAX_JOB_MB}(一批音频是一条管道消息)")
    if lim.queue_mb < lim.max_job_mb:
        raise ConfigError("limits.queue_mb 不能小于 max_job_mb(不然最大的作业永远 429)")


def load(path: str | os.PathLike) -> Config:
    p = Path(path).resolve()
    try:
        with open(p, "rb") as f:
            d = tomllib.load(f)
    except FileNotFoundError:
        raise ConfigError(f"没有找到设置文件 {p}") from None
    except tomllib.TOMLDecodeError as e:
        raise ConfigError(f"设置文件写得不对:{type(e).__name__}") from None
    return from_dict(d, p.parent, p)


def default_path() -> Path:
    env = os.environ.get("AAC_SPEECH_CONFIG")
    return Path(env) if env else Path.cwd() / "speech.toml"
