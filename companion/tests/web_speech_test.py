"""网页上的「语音」页(计划 D、R1–R4、P1–P2;web.py、webui/app.js):引擎按这台电脑上的实时率排(这台量的 > 目录里同型号
CPU 的 > 别的机器的 > 没有数的放最后)、两条线(100% 处理 / 只转人声)和每一行每天转得完多少、对话错误率和出处、显卡行的样子、
重转进度只给本人的、一家录了多少小时只给管理员看;管理员在再确认 5 分钟里能改重转引擎、开关、放宽、每天小时、实时引擎,
叫节点量速度;别人只能看;repass.node 之类只能在电脑上改(经 Tailscale 也一样);改了记进登录记录、给每个管理员发信。

另一位同时在写的几块这里用替身:路由器的 engines_view() / nodes_view()、重转工作的 progress() / kick() 一律替掉;
policy.py、stats.py 还没有时用这里的替身(有了就用真的 policy.py;stats.py 真的有了再多跑一段按种下的时间算两条线的检查)。
不连真的语音节点(量速度时节点的回答也是替身),发信用本机的假邮件服务。全在临时目录里,不碰 companion/data。

跑法:cd companion && .venv/bin/python -m tests.web_speech_test
"""
from __future__ import annotations

import base64
import hashlib
import importlib
import json
import logging
import math
import os
import re
import sys
import tempfile
import time
import types
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
try:
    sys.stdout.reconfigure(encoding="utf-8")
except (AttributeError, ValueError):
    pass

from aac_companion import webauth as wa  # noqa: E402
from tests.web_test import auth_of, b64  # noqa: E402

passed = 0
HOST = "localhost:8770"
X = {"X-AAC": "1"}
CANARY = "金丝雀暗号七七四九"
CPU = "Intel(R) Core(TM) i7-6600U CPU @ 2.60GHz"
DAY = 86_400_000


def check(what: str, ok: bool) -> None:
    global passed
    if not ok:
        print(f"  ✗ {what}")
        raise SystemExit(1)
    passed += 1
    print(f"  ok  {what}")


# ---------------------------------------------------------------- 替身
class _StubPolicy:
    """policy.py 还没有时的替身:B.7 的 JSON,update 锁不锁不管(测试里只有一个线程写)。"""

    def __init__(self, data_dir: Path, d: dict):
        self.data_dir = Path(data_dir)
        self.repass, self.live = d.get("repass") or {}, d.get("live") or {"engine": "auto"}
        self.admins, self.nodes, self.prior = list(d.get("admins") or []), d.get("nodes") or {}, d.get("prior") or {}

    @staticmethod
    def path(data_dir) -> Path:
        return Path(data_dir) / "speech" / "policy.json"

    @classmethod
    def load(cls, data_dir):
        p = cls.path(data_dir)
        d = json.loads(p.read_text()) if p.exists() else {}
        return cls(data_dir, d)

    def update(self, fn, by):
        p = _StubPolicy.load(self.data_dir)
        fn(p)
        p.repass["setAt"], p.repass["setBy"] = int(time.time() * 1000), by
        out = {"format": 2, "prior": p.prior, "repass": p.repass, "live": p.live, "admins": p.admins, "nodes": p.nodes}
        path = self.path(self.data_dir)
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp = path.with_suffix(".tmp")
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            json.dump(out, f)
        os.replace(tmp, path)
        return p


STATS = {"value": None, "calls": []}


def _stub_stats(archives, registry, pad_ms=None, now=None):
    """记下算线时用的放宽:网页不给(None)时 stats 用策略里的切法,这里照样读出来。"""
    if pad_ms is None:
        try:
            from aac_companion.speech.policy import Policy
            pad_ms = Policy.load(archives.data_dir).cut_params()["padBeforeMs"]
        except Exception:  # noqa: BLE001
            pad_ms = None
    STATS["calls"].append(pad_ms)
    return STATS["value"]


def install_stubs() -> tuple[bool, bool]:
    """返回 (用的是真的 policy.py, 用的是真的 stats.py)。"""
    import aac_companion.speech as sp
    try:
        importlib.import_module("aac_companion.speech.policy")
        real_policy = True
    except ImportError:
        m = types.ModuleType("aac_companion.speech.policy")
        m.Policy = _StubPolicy
        sys.modules["aac_companion.speech.policy"] = m
        sp.policy = m
        real_policy = False
    try:
        importlib.import_module("aac_companion.speech.stats")
        real_stats = True
    except ImportError:
        real_stats = False
    return real_policy, real_stats


def use_stub_stats(on: bool):
    """开:stats 换成替身(返回 STATS["value"]);关:放回原来的(真的,或者没有)。"""
    import aac_companion.speech as sp
    if on:
        use_stub_stats.saved = sys.modules.get("aac_companion.speech.stats")
        m = types.ModuleType("aac_companion.speech.stats")
        m.load_stats = _stub_stats
        sys.modules["aac_companion.speech.stats"] = m
        sp.stats = m
    else:
        saved = getattr(use_stub_stats, "saved", None)
        if saved is None:
            sys.modules.pop("aac_companion.speech.stats", None)
        else:
            sys.modules["aac_companion.speech.stats"] = saved
            sp.stats = saved


def write_policy(data_dir: Path, **over) -> None:
    """像在电脑上用命令改那样直接写 policy.json(B.7)。"""
    d = {"format": 2, "prior": {},
         "repass": {"enabled": True, "engine": "fireredasr2-aed-int8", "node": None, "padMs": 1000, "hoursPerDay": 10,
                    "bulkDaysPerDay": 5, "overlap": "all", "setAt": 1, "setBy": "cli"},
         "live": {"engine": "auto"}, "admins": []}
    for k, v in over.items():
        d[k] = v
    p = data_dir / "speech" / "policy.json"
    p.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    p.write_text(json.dumps(d))
    os.chmod(p, 0o600)


NODE = "fa4e0de0fa4e0de0"


def rows_view() -> list[dict]:
    """路由器的 engines_view() 的替身:字段跟着节点的 /v1/engines(rtf 是 {value, source, …},或者干脆没有)。"""
    return [
        {"node": NODE, "id": "fireredasr2-aed-int8", "configured": True, "state": "ok", "reason": None, "device": "cpu",
         "gpuRequired": False, "liveWorker": False, "diskClean": "verified", "usable": True,
         "rtf": {"value": 0.875, "source": "work", "threads": 2, "host": None}, "speed": {"peakRssMb": 2290},
         "suspiciousShare": 0.004},
        {"node": NODE, "id": "sensevoice-small", "configured": True, "state": "ok", "device": "cpu", "gpuRequired": False,
         "liveWorker": True, "diskClean": "verified", "rtf": 0.075, "rtfKind": "bench"},
        {"node": NODE, "id": "qwen3-asr-1.7b-q8", "configured": False, "state": "not_configured", "device": "cpu",
         "gpuRequired": False, "liveWorker": False, "modelPresent": True},
        {"node": NODE, "id": "xasr-zh-en", "configured": False, "state": "not_configured", "device": "cpu"},
        {"node": NODE, "id": "qwen3-asr-0.6b-int8", "configured": True, "state": "ok", "device": "cpu",
         "liveWorker": False, "diskClean": "unverified"},
        {"node": NODE, "id": "fireredasr2-aed-cuda", "configured": False, "state": "needs_gpu", "reason": "no_gpu",
         "device": "cuda", "gpuRequired": True},
        {"node": NODE, "id": "whisper-large-v3-cuda", "configured": False, "state": "needs_gpu", "reason": "no_gpu",
         "device": "cuda", "gpuRequired": True},
    ]


def nodes_view() -> list[dict]:
    return [{"id": NODE, "name": "本机", "local": True, "state": "available", "paused": {"bulk": False},
             "hardware": {"cpu": CPU, "threads": 4, "ramGb": 19, "gpus": [], "secret": "不该出现"}}]


class FakeRepass:
    def __init__(self, mom: str):
        self.mom, self.kicks, self.asked = mom, 0, []

    def progress(self, pid: str) -> dict:
        self.asked.append(pid)
        if pid == self.mom:
            return {"captures": {"pending": 5, "running": 1, "done": 20, "failed": 0, "skipped": 2, "waitingAudio": 3},
                    "days": {"done": 12, "partial": 1, "pending": 40}, "speechMsDone": 180_720_000, "speechMsPending": 756_000_000,
                    "changed": 100, "kept": 3, "suspicious": 2, "oldestPendingDay": "2026-10-01", "newestDoneDay": "2026-12-11",
                    "state": "running", "todayBudgetUsedH": 3.2}
        return {"captures": {"pending": 1}, "days": {"done": 0, "partial": 0, "pending": 1}, "speechMsDone": 0,
                "speechMsPending": 3_600_000, "state": "budget", "todayBudgetUsedH": 10.0, "newestDoneDay": None,
                "oldestPendingDay": "2026-12-10; DROP"}

    def kick(self) -> None:
        self.kicks += 1


class LogTrap(logging.Handler):
    def __init__(self):
        super().__init__(logging.DEBUG)
        self.lines: list[str] = []

    def emit(self, record):
        try:
            self.lines.append(record.getMessage())
        except Exception:  # noqa: BLE001
            self.lines.append(str(record.msg))


# ---------------------------------------------------------------- 纯函数
def test_units() -> None:
    print("算法:两条线、每天转得完多少、排序、出处")
    from aac_companion.web import norm_engine_row, sort_engine_rows, speech_lines, speech_zone
    import aac_companion.speech  # noqa: F401
    from aac_speech_proto import catalog as cm
    cat = cm.load()

    L = speech_lines({"days": 7, "recordedHoursPerDay": 20.0, "speechHoursPerDay": 9.0, "speechUnionHoursPerDay": 6.0,
                      "maxDay": {"recorded": 37.0, "speech": 12.0}}, 10.0)
    check("两条线:100% = B / 录的小时,只转人声 = B / 人声小时", L["rtfAll"] == 0.5 and L["rtfSpeech"] == 1.111
          and L["speechUnionHoursPerDay"] == 6.0 and L["maxDay"]["recorded"] == 37.0)
    check("每天转得完:0.075 全部、0.875 只转人声、1.309 约 85%",
          speech_zone(0.075, L) == ("all", 1.0) and speech_zone(0.875, L) == ("speech", 1.0)
          and speech_zone(1.309, L) == ("partial", round(10 / (9 * 1.309), 3)))
    check("刚好在线上算转得完", speech_zone(0.5, L)[0] == "all" and speech_zone(10 / 9, L)[0] == "speech")
    check("B 换成 24(别的机器)线跟着动", speech_zone(1.309, L, 24.0) == ("speech", 1.0))
    check("没有一整天的录音:没有线", speech_lines({"days": 0, "recordedHoursPerDay": 0}, 10) is None
          and speech_lines(None, 10) is None and speech_lines({"recordedHoursPerDay": 0.0, "speechHoursPerDay": 0}, 10) is None)
    check("没有实时率或者没有线:不说转得完多少", speech_zone(None, L) == (None, None) and speech_zone(0.1, None) == (None, None))
    L0 = speech_lines({"days": 3, "recordedHoursPerDay": 5.0, "speechHoursPerDay": 0.0}, 10.0)
    check("录了但没有人声:人声那条线没有,慢的也算只转人声", L0["rtfSpeech"] is None and speech_zone(5.0, L0)[0] == "speech")

    other = norm_engine_row({"id": "xasr-zh-en", "state": "not_configured"}, cat.get("xasr-zh-en"), "AMD Ryzen 7 7840U")
    same = norm_engine_row({"id": "xasr-zh-en", "state": "not_configured"}, cat.get("xasr-zh-en"), CPU)
    check("目录的参考速度:别的 CPU 标「别的机器」,同型号标「同型号」(R1)", other["rtfSource"] == "catalog-other"
          and same["rtfSource"] == "catalog-same-cpu" and same["rtf"] == 0.057 and other["rtfHost"] == "i7-6600U")
    mine = norm_engine_row({"id": "xasr-zh-en", "state": "ok", "rtf": {"value": 0.05, "source": "bench"}}, cat.get("xasr-zh-en"), CPU)
    check("这台量过的盖过目录的", mine["rtf"] == 0.05 and mine["rtfSource"] == "bench" and mine["usable"])
    gpu = norm_engine_row({"id": "fireredasr2-aed-cuda", "state": "needs_gpu"}, cat.get("fireredasr2-aed-cuda"), CPU)
    check("要显卡的:没有数、不能用、标显卡", gpu["rtf"] is None and gpu["rtfSource"] == "none" and not gpu["usable"] and gpu["gpu"])
    fr = norm_engine_row({"id": "fireredasr2-aed-int8", "state": "ok"}, cat.get("fireredasr2-aed-int8"), CPU)
    check("对话错误率和出处从目录来;中英混说的数也在(R4)", fr["convError"] == 11.11 and fr["convErrorSource"] == "openvn-conv"
          and fr["csCer"] == 6.93 and fr["name"].startswith("FireRedASR2"))
    ws = norm_engine_row({"id": "whisper-small-int8", "state": "not_configured"}, cat.get("whisper-small-int8"), CPU)
    check("没有 Open VN 数的:值是空,另外的数在 alt 里(不拿来排序)", ws["convError"] is None and ws["convErrorAlt"])
    unver = norm_engine_row({"id": "x", "state": "ok", "diskClean": "unverified"}, None)
    check("没测过不落盘的不能选", unver["usable"] is False)
    rows = sort_engine_rows([gpu, fr, other, ws, mine,
                             norm_engine_row({"id": "whisper-large-v3-cuda", "state": "needs_gpu"}, cat.get("whisper-large-v3-cuda"))])
    check("一张表按实时率排,没有数的放最后按错误率排", [r["id"] for r in rows] ==
          ["xasr-zh-en", "xasr-zh-en", "fireredasr2-aed-int8", "whisper-small-int8", "fireredasr2-aed-cuda", "whisper-large-v3-cuda"]
          and rows[0]["rtf"] == 0.05)


# ---------------------------------------------------------------- 接口
def test_api() -> None:
    print("「语音」页的接口")
    from fastapi.testclient import TestClient

    from aac_companion.config import load
    from aac_companion.household import Registry, http_token_of
    from aac_companion.server import create_app
    from aac_companion.speech.nodes import NodeBook, NodeRecord
    from aac_companion.web import create_web_app
    from aac_speech_proto.messages import new_node_key
    from tests.smtp_sink import SmtpSink

    real_policy, real_stats = install_stubs()
    print(f"  (policy.py:{'真的' if real_policy else '替身'};stats.py:{'真的' if real_stats else '还没有,用替身'})")
    use_stub_stats(True)
    STATS["value"] = {"days": 7, "recordedHoursPerDay": 20.0, "speechHoursPerDay": 9.0, "speechUnionHoursPerDay": 6.0,
                      "maxDay": {"recorded": 37.0, "speech": 12.0}, "padMs": 1000, "computedAt": 1}

    os.environ["AAC_COMPANION_NOTES"] = "0"
    os.environ["AAC_COMPANION_SPEECH"] = "0"            # 不让后台去看节点(这里的节点是假的地址)
    os.environ.pop("AAC_COMPANION_WEB_HOSTS", None)
    trap = LogTrap()
    logging.getLogger().addHandler(trap)
    logging.getLogger().setLevel(logging.DEBUG)

    d = Path(tempfile.mkdtemp(prefix="aac-webspeech-"))
    reg = Registry(d, computer_name="测试电脑")
    mom, dad = reg.add_person("妈妈"), reg.add_person("爸爸")
    _, mk = reg.add_device(mom.id, "妈妈的手机")
    _, dk = reg.add_device(dad.id, "爸爸的手机")
    M = {"Authorization": f"Bearer {http_token_of(mk)}"}
    D = {"Authorization": f"Bearer {http_token_of(dk)}"}
    NodeBook(d).add(NodeRecord(id=NODE, name="本机", key=new_node_key(), addresses=["http://127.0.0.1:9"], local=True))
    write_policy(d, admins=[mom.id])
    PW = "correct horse battery staple"

    def web_on(c, H, pid_name):
        salt = b64(os.urandom(16))
        verifier = hashlib.sha256(base64.urlsafe_b64decode(auth_of(PW, salt, wa.KDF) + "==")).hexdigest()
        codes = [wa.new_code() for _ in range(wa.CODES)]
        c.post("/v1/web/set", headers=H, json={"enabled": True, "password": {"salt": salt, "kdf": wa.KDF, "verifier": verifier},
                                               "codes": [wa.code_hash(wa.normalize_code(x)) for x in codes]})
        return codes

    with SmtpSink() as sink, TestClient(create_app(load(d), registry=reg)) as c:
        st = c.app.state
        router = st.speech.router
        router.engines_view = rows_view
        router.nodes_view = nodes_view
        rp = FakeRepass(mom.id)
        st.repass = rp
        for H, cid, t0 in ((M, "m1", 1_765_270_800_000), (D, "d1", 1_765_270_900_000)):
            c.post("/v1/sync/hello", headers=H, json={"settings": {"archive": "full"}})
            c.post("/v1/sync/captures", headers=H, json={"captures": [{
                "id": cid, "startTime": t0, "endTime": t0 + 20_000, "durationMs": 20_000, "timeZone": "Asia/Shanghai",
                "hasAudio": False, "segments": [{"startMs": 1000, "endMs": 6000, "text": f"{CANARY} 预算五十万", "language": "zh",
                                                 "engine": "sherpa"}]}]})
        mcodes, dcodes = web_on(c, M, "妈妈"), web_on(c, D, "爸爸")
        auth = st.webauth
        web = create_web_app(c.app, 8770)
        w = TestClient(web, base_url=f"http://{HOST}")
        wd = TestClient(web, base_url=f"http://{HOST}")
        check("妈妈、爸爸登录", w.post("/api/login/code", headers=X, json={"name": "妈妈", "code": mcodes[0]}).status_code == 200
              and wd.post("/api/login/code", headers=X, json={"name": "爸爸", "code": dcodes[0]}).status_code == 200)
        check("没登录看不到", TestClient(web, base_url=f"http://{HOST}").get("/api/speech").status_code == 401)

        # ---- 管理员看 ----
        r = w.get("/api/speech")
        check("页面的响应头照旧(CSP 没放宽)", r.status_code == 200 and r.headers["content-security-policy"].startswith("default-src 'none'")
              and "style-src 'self';" in r.headers["content-security-policy"])
        g = r.json()
        ids = [e["id"] for e in g["engines"]]
        check("管理员:能改,还没再确认", g["canChange"] is True and g["stepupLeftS"] == 0 and g["policyWritable"])
        check("一张表按实时率排,装没装不影响位置,显卡行在最后(R1)", ids == [
            "xasr-zh-en", "sensevoice-small", "qwen3-asr-0.6b-int8", "fireredasr2-aed-int8", "qwen3-asr-1.7b-q8",
            "fireredasr2-aed-cuda", "whisper-large-v3-cuda"])
        E = {e["id"]: e for e in g["engines"]}
        check("速度的出处:干活时量的、量速度量的、同型号 CPU 的参考",
              E["fireredasr2-aed-int8"]["rtfSource"] == "work" and E["sensevoice-small"]["rtfSource"] == "bench"
              and E["qwen3-asr-1.7b-q8"]["rtfSource"] == "catalog-same-cpu" and E["qwen3-asr-1.7b-q8"]["rtf"] == 1.309)
        check("要显卡的:needs_gpu、不能选、没有数", all(E[x]["state"] == "needs_gpu" and not E[x]["usable"] and E[x]["rtf"] is None
                                                    and E[x]["gpu"] for x in ("fireredasr2-aed-cuda", "whisper-large-v3-cuda")))
        check("没装的不能选;装了没测过不落盘的也不能选", not E["qwen3-asr-1.7b-q8"]["usable"] and not E["qwen3-asr-0.6b-int8"]["usable"]
              and E["fireredasr2-aed-int8"]["usable"] and E["sensevoice-small"]["usable"])
        Ln = g["lines"]
        check("两条线(管理员):100% 处理 RTF 0.5、只转人声 1.111,小时数都在", Ln and Ln["rtfAll"] == 0.5 and Ln["rtfSpeech"] == 1.111
              and Ln["recordedHoursPerDay"] == 20.0 and Ln["speechUnionHoursPerDay"] == 6.0 and Ln["budgetHoursPerDay"] == 10)
        check("算线时用的是策略里的放宽(1000 毫秒)", STATS["calls"] and STATS["calls"][-1] == 1000)
        check("每天转得完:SenseVoice 全部、FireRed 只转人声、Qwen 1.7B 约 85%",
              E["sensevoice-small"]["zone"] == "all" and E["fireredasr2-aed-int8"]["zone"] == "speech"
              and E["qwen3-asr-1.7b-q8"]["zone"] == "partial" and abs(E["qwen3-asr-1.7b-q8"]["share"] - 0.849) < 0.001)
        check("重转用的引擎有记号", E["fireredasr2-aed-int8"]["pinned"] == {"repass": True, "live": False}
              and not any(e["pinned"]["repass"] for e in g["engines"] if e["id"] != "fireredasr2-aed-int8"))
        check("对话错误率、出处、手机第一遍的参考行(R4)", E["fireredasr2-aed-int8"]["convError"] == 11.11
              and "openvn-conv" in g["sources"] and g["sources"]["openvn-conv"]["url"].startswith("https://")
              and [x["id"] for x in g["references"]] == ["phone-live"] and g["references"][0]["selectable"] is False)
        check("节点的硬件只给那几项", g["nodes"][0]["hardware"] == {"cpu": CPU, "threads": 4, "ramGb": 19, "gpus": []}
              and g["nodes"][0]["paused"] == [] and g["nodes"][0]["budgetHoursPerDay"] == 10)
        pg = g["progress"]
        check("进度:自己的,小时、天、今天用了多少、照现在的速度几天转完",
              rp.asked[-1] == mom.id and pg["state"] == "running" and pg["speechHoursDone"] == 50.2 and pg["speechHoursPending"] == 210.0
              and pg["etaDays"] == math.ceil(210 * 0.875 / (10 - 9.0 * 0.875)) and pg["keepsUp"] is True
              and pg["todayBudgetUsedH"] == 3.2 and pg["newestDoneDay"] == "2026-12-11"
              and pg["days"] == {"done": 12, "partial": 1, "pending": 40} and pg["captures"]["waitingAudio"] == 3)
        saved_stats = STATS["value"]
        STATS["value"] = {**saved_stats, "speechHoursPerDay": 12.0}
        pb = w.get("/api/speech").json()["progress"]
        check("每天新录的 × 实时率 ≥ 每天的小时数:追不上,不给天数", pb["etaDays"] is None and pb["keepsUp"] is False)
        STATS["value"] = saved_stats

        # ---- 别的成员:只能看,看不到一家录了多少 ----
        gd = wd.get("/api/speech").json()
        check("不是管理员:不能改,两条线不给,每天转得完多少也不给", gd["canChange"] is False and gd["lines"] is None
              and gd["linesWhy"] == "admins_only" and all(e["zone"] is None for e in gd["engines"]) and gd["needAdminCli"] is False)
        check("……引擎表照样看得到,进度是自己的", [e["id"] for e in gd["engines"]] == ids and rp.asked[-1] == dad.id
              and gd["progress"]["state"] == "budget" and gd["progress"]["speechHoursPending"] == 1.0)
        check("进度里不像日期的不往外给", gd["progress"]["oldestPendingDay"] is None)

        # ---- 改:谁能改、要再确认 ----
        body = {"repass": {"engine": "sensevoice-small"}}
        check("不是管理员:403 not_allowed", wd.post("/api/speech/policy", headers=X, json=body).json()["error"] == "not_allowed")
        check("管理员没再确认:403 stepup_needed", w.post("/api/speech/policy", headers=X, json=body).json()["error"] == "stepup_needed")
        check("不带 X-AAC:403", w.post("/api/speech/policy", json=body).status_code == 403)
        check("别的网站的 Origin:403", w.post("/api/speech/policy", headers={**X, "Origin": "http://evil.example"}, json=body).status_code == 403)
        check("叫节点量速度也要再确认", w.post("/api/speech/bench", headers=X, json={"engine": "sensevoice-small"}).json()["error"] == "stepup_needed")
        ok = w.post("/api/phones/confirm", headers=X, json={"method": "code", "code": mcodes[1]}).json()
        check("再确认一次(和加手机同一个口)", ok["ok"] and w.get("/api/speech").json()["stepupLeftS"] > 200)

        def post(b, cl=w):
            r_ = cl.post("/api/speech/policy", headers=X, json=b)
            return r_.status_code, r_.json()
        check("repass.node 只能在电脑上改(P1)", post({"repass": {"node": NODE}}) == (400, {"error": "cli_only", "field": "repass.node"}))
        check("members、admins 也不行", post({"repass": {"members": "all"}})[0] == 400 and post({"admins": [dad.id]})[0] == 400)
        check("没装的引擎:409 engine_unusable", post({"repass": {"engine": "qwen3-asr-1.7b-q8"}}) ==
              (409, {"error": "engine_unusable", "reason": "not_configured"}))
        check("没测过不落盘的:409", post({"repass": {"engine": "qwen3-asr-0.6b-int8"}}) == (409, {"error": "engine_unusable", "reason": "not_verified"}))
        check("要显卡的:409 needs_gpu", post({"repass": {"engine": "fireredasr2-aed-cuda"}}) == (409, {"error": "engine_unusable", "reason": "needs_gpu"}))
        check("不认识的引擎:409", post({"repass": {"engine": "no-such-engine"}}) == (409, {"error": "engine_unusable", "reason": "unknown"}))
        check("实时引擎要有 live 进程:FireRed 不行", post({"live": {"engine": "fireredasr2-aed-int8"}}) ==
              (409, {"error": "engine_unusable", "reason": "no_live_worker"}))
        check("数不对:400", post({"repass": {"padMs": 5000}})[0] == 400 and post({"repass": {"hoursPerDay": 0.1}})[0] == 400
              and post({"repass": {"enabled": "yes"}})[0] == 400 and post({"repass": {"padMs": 10.5}})[0] == 400 and post({})[0] == 400)
        check("开着重转却把引擎清掉:400 no_engine", post({"repass": {"engine": None}}) == (400, {"error": "no_engine"}))
        before = json.loads((d / "speech" / "policy.json").read_text())
        check("被拒的都没动 policy.json", before["repass"]["engine"] == "fireredasr2-aed-int8" and rp.kicks == 0)

        auth.mailer.save({"host": "127.0.0.1", "port": sink.port, "security": "none", "sender": "aac@example.org"})
        for pid, addr in ((mom.id, "mom@example.org"), (dad.id, "dad@example.org")):
            dd = auth.load(pid)
            dd["email"] = addr
            auth.save(pid, dd)
        write_policy(d, admins=[mom.id, dad.id])        # 像在电脑上加了一个管理员
        n_mail = len(sink.messages)
        code, res = post({"repass": {"engine": "sensevoice-small", "padMs": 1500, "hoursPerDay": 8}, "live": {"engine": "sensevoice-small"}})
        after = json.loads((d / "speech" / "policy.json").read_text())
        check("管理员再确认以后:改成功", code == 200 and res["policy"]["repass"]["engine"] == "sensevoice-small"
              and res["policy"]["repass"]["padMs"] == 1500 and res["policy"]["live"]["engine"] == "sensevoice-small")
        check("policy.json 改了、只有自己能读,别的键没动(管理员名单还在)", after["repass"]["engine"] == "sensevoice-small"
              and after["repass"]["hoursPerDay"] == 8 and oct((d / "speech" / "policy.json").stat().st_mode & 0o777) == "0o600"
              and set(after["admins"]) == {mom.id, dad.id} and after["repass"].get("bulkDaysPerDay") == 5)
        check("叫醒了重转", rp.kicks == 1)
        me = w.get("/api/me").json()
        ev = [e for e in me["log"] if e["event"] == "speech_policy_set"]
        check("登录记录里有「改了语音设置」,只有引擎名和数", ev and "repass.engine=sensevoice-small" in ev[-1]["method"]
              and "repass.padMs=1500" in ev[-1]["method"])
        new_mail = sink.messages[n_mail:]
        check("每个管理员都收到一封信(P2)", sorted(m[0][0] for m in new_mail) == ["dad@example.org", "mom@example.org"])
        check("信里有引擎名,没有记录内容", all("sensevoice-small" in sink.body(i) and CANARY not in sink.body(i)
                                            for i in range(n_mail, len(sink.messages))))
        g2 = w.get("/api/speech").json()
        check("改完:新的引擎有记号,线跟着每天 8 小时走", g2["policy"]["repass"]["engine"] == "sensevoice-small"
              and {e["id"]: e for e in g2["engines"]}["sensevoice-small"]["pinned"] == {"repass": True, "live": True}
              and g2["lines"]["rtfAll"] == 0.4 and STATS["calls"][-1] == 1500)
        pj = json.loads((d / "speech" / "policy.json").read_text())
        pj["admins"] = [mom.id]                         # 像在电脑上把爸爸从管理员里拿掉
        (d / "speech" / "policy.json").write_text(json.dumps(pj))

        # ---- 量速度 ----
        ns = router._sync()[0]
        ns.state, ns.next_probe = "available", time.monotonic() + 3600
        ns.caps = {"asr": [{"id": "sensevoice-small", "key": "sensevoice-small@abc+int8"},
                           {"id": "stub", "key": "stub@none", "test": True}]}
        ns.paused = {"bulk": True}
        bb = w.post("/api/speech/bench", headers=X, json={"node": NODE, "engine": "sensevoice-small", "seconds": 60})
        check("节点用电池:409 on_battery", bb.status_code == 409 and bb.json()["error"] == "on_battery")
        ns.paused = {}
        check("节点上没配的引擎、占位引擎:409", w.post("/api/speech/bench", headers=X, json={"node": NODE, "engine": "stub"}).status_code == 409)
        check("秒数不对:400", w.post("/api/speech/bench", headers=X, json={"node": NODE, "engine": "sensevoice-small", "seconds": 5}).status_code == 400)
        from aac_companion.speech import client as sc
        sent: list[dict] = []

        async def fake_control(self, cmd, timeout=10.0):
            sent.append(cmd)
            return {"bench": "b0001"}

        async def fake_result(self, bid):
            return {"state": "done", "result": {"rtf": 0.07, "audioSec": 60.0, "engine": "sensevoice-small@abc+int8", "text": CANARY}}
        orig = sc.SpeechClient.control, sc.SpeechClient.bench_result
        sc.SpeechClient.control, sc.SpeechClient.bench_result = fake_control, fake_result
        try:
            bb = w.post("/api/speech/bench", headers=X, json={"node": NODE, "engine": "sensevoice-small", "seconds": 60})
            check("量速度:202,给节点的是引擎键、秒数、公开样本", bb.status_code == 202 and bb.json() == {"bench": "b0001"}
                  and sent[-1] == {"op": "bench", "kind": "asr", "engine": "sensevoice-small@abc+int8", "seconds": 60, "sample": "public"})
            check("同一个节点同时只量一个", w.post("/api/speech/bench", headers=X, json={"node": NODE, "engine": "sensevoice-small"}).json()["error"]
                  == "bench_running")
            gr = w.get("/api/speech/bench/b0001").json()
            check("量的结果:只有状态和数", gr == {"state": "done", "engine": "sensevoice-small", "rtf": 0.07, "audioSec": 60.0, "error": None})
            check("不是管理员不能叫节点量", wd.post("/api/speech/bench", headers=X, json={"node": NODE, "engine": "sensevoice-small"}).json()["error"]
                  == "not_allowed")
        finally:
            sc.SpeechClient.control, sc.SpeechClient.bench_result = orig

        # ---- 过了 5 分钟 ----
        for sess in web.state.sessions.values():
            sess.stepup_until = 0
        check("再确认过期:又要再确认", post({"repass": {"hoursPerDay": 9}}) == (403, {"error": "stepup_needed"}))

        # ---- 经 Tailscale(P1)----
        os.environ["AAC_COMPANION_WEB_HOSTS"] = "pc.example.ts.net:8770"
        tweb = create_web_app(c.app, 8770)
        os.environ.pop("AAC_COMPANION_WEB_HOSTS")
        TSO = "https://pc.example.ts.net:8770"
        FWD = {"X-AAC": "1", "Origin": TSO, "X-Forwarded-Proto": "https", "X-Forwarded-For": "100.64.0.7"}
        ts = TestClient(tweb, base_url=TSO, client=("127.0.0.1", 40000))
        check("经 Tailscale 登录、再确认", ts.post("/api/login/code", headers=FWD, json={"name": "妈妈", "code": mcodes[2]}).status_code == 200
              and ts.post("/api/phones/confirm", headers=FWD, json={"method": "code", "code": mcodes[3]}).json()["ok"])
        r1 = ts.post("/api/speech/policy", headers=FWD, json={"repass": {"engine": "fireredasr2-aed-int8"}})
        r2 = ts.post("/api/speech/policy", headers=FWD, json={"repass": {"node": None}})
        check("经 Tailscale:管理员再确认后能换引擎;repass.node 还是 400", r1.status_code == 200 and r2.status_code == 400
              and json.loads((d / "speech" / "policy.json").read_text())["repass"]["engine"] == "fireredasr2-aed-int8")

        # ---- policy.py 不在(前门旧):只能看 ----
        saved = sys.modules.get("aac_companion.speech.policy")
        sys.modules["aac_companion.speech.policy"] = None          # import 它会 ImportError
        try:
            g3 = w.get("/api/speech").json()
            check("认不得语音设置:页面照样有表,说改不了;改的口 503 或者先要再确认",
                  g3["policyWritable"] is False and len(g3["engines"]) == 7
                  and w.post("/api/speech/policy", headers=X, json=body).status_code in (403, 503))
        finally:
            sys.modules["aac_companion.speech.policy"] = saved

        # ---- 隐私:记录内容不出现在页面、日志、policy.json ----
        everything = json.dumps([g, gd, g2, me], ensure_ascii=False) + "\n".join(trap.lines) + (d / "speech" / "policy.json").read_text()
        check("页面、日志、policy.json 里都没有记录内容", CANARY not in everything and "预算五十万" not in everything)

        # ---- 真的 stats.py 有了:按种下的时间算两条线(每部手机分开算 vs 合起来)----
        if real_stats:
            test_real_stats(c, w, M, d, mom, reg)
        else:
            print("  (stats.py 还没有:按种下的时间算线的那段跳过)")
    use_stub_stats(False)
    logging.getLogger().removeHandler(trap)


def test_real_stats(c, w, M, d, mom, reg) -> None:
    """妈妈的两部手机同一时间各录 1 小时,句子一样:每 30 秒一句、每句 10 秒,前后放宽 1 秒(间隔 20 秒,放得满)。
    每部手机 120 句 × 12 秒 = 1440 秒;两部加起来 2880 秒(0.8 小时),合起来 1440 秒(0.4 小时),录了 2 小时。
    除以几天由 stats.py 定(7 天,或者归档还没满 7 天就按它的年纪),这里只核比例。"""
    from aac_companion.household import http_token_of
    use_stub_stats(False)
    _, mk2 = reg.add_device(mom.id, "妈妈的第二部手机")
    M2 = {"Authorization": f"Bearer {http_token_of(mk2)}"}
    c.post("/v1/sync/hello", headers=M2, json={"settings": {"archive": "full"}})
    t0 = (int(time.time() * 1000) - 2 * DAY) // 3_600_000 * 3_600_000
    segs = [{"startMs": k * 30_000 + 5_000, "endMs": k * 30_000 + 15_000, "text": f"{CANARY}{k}", "language": "zh", "engine": "sherpa"}
            for k in range(120)]
    for H, cid in ((M, "rs-a"), (M2, "rs-b")):
        c.post("/v1/sync/captures", headers=H, json={"captures": [{"id": cid, "startTime": t0, "endTime": t0 + 3_600_000,
                                                                   "durationMs": 3_600_000, "timeZone": "Asia/Shanghai",
                                                                   "hasAudio": False, "segments": segs}]})
    write_policy(d, admins=[mom.id], repass={"enabled": True, "engine": "fireredasr2-aed-int8", "node": None, "padMs": 1000,
                                             "hoursPerDay": 10})
    g = w.get("/api/speech").json()
    L = g["lines"]
    ok = L is not None and L["recordedHoursPerDay"] > 0
    check("真的 stats.py:有线", ok)
    rec, sp, un = L["recordedHoursPerDay"], L["speechHoursPerDay"], L["speechUnionHoursPerDay"]
    # 先前种下的两条 20 秒的录音(各一句 5 秒)在 7 天以外(2025 年),不算
    check("人声 / 录的 ≈ 0.4(每部手机分开算)", abs(sp / rec - 0.4) < 0.06)
    check("合起来 / 录的 ≈ 0.2,比分开算的小", un is not None and abs(un / rec - 0.2) < 0.06 and un < sp)
    check("线 = B / 小时", abs(L["rtfAll"] - 10 / rec) < 0.02 and abs(L["rtfSpeech"] - 10 / sp) < 0.05)
    check("页面里没有句子的字", CANARY not in json.dumps(g, ensure_ascii=False))


def test_single_member_and_no_admins() -> None:
    print("管理员:只有一个成员时就是他;两个以上没设管理员时要在电脑上设(R3)")
    from fastapi.testclient import TestClient

    from aac_companion.config import load
    from aac_companion.household import Registry, http_token_of
    from aac_companion.server import create_app
    from aac_companion.web import create_web_app

    install_stubs()
    use_stub_stats(True)
    STATS["value"] = {"days": 0, "recordedHoursPerDay": 0.0, "speechHoursPerDay": 0.0, "speechUnionHoursPerDay": 0.0}
    os.environ["AAC_COMPANION_NOTES"] = "0"
    os.environ["AAC_COMPANION_SPEECH"] = "0"
    for n_people in (1, 2):
        d = Path(tempfile.mkdtemp(prefix="aac-webspeech-r3-"))
        reg = Registry(d, computer_name="甲")              # 新的名单里先有一个成员(名字是电脑名)
        ppl = list(reg.people.values()) + ([reg.add_person("乙")] if n_people == 2 else [])
        assert len(reg.people) == n_people
        _, k = reg.add_device(ppl[0].id, "甲的手机")
        H = {"Authorization": f"Bearer {http_token_of(k)}"}
        with TestClient(create_app(load(d), registry=reg)) as c:
            salt = b64(os.urandom(16))
            verifier = hashlib.sha256(base64.urlsafe_b64decode(auth_of("pw pw pw pw", salt, wa.KDF) + "==")).hexdigest()
            codes = [wa.new_code() for _ in range(wa.CODES)]
            c.post("/v1/web/set", headers=H, json={"enabled": True, "password": {"salt": salt, "kdf": wa.KDF, "verifier": verifier},
                                                   "codes": [wa.code_hash(wa.normalize_code(x)) for x in codes]})
            w = TestClient(create_web_app(c.app, 8770), base_url=f"http://{HOST}")
            w.post("/api/login/code", headers=X, json={"name": "甲", "code": codes[0]})
            g = w.get("/api/speech").json()
            if n_people == 1:
                check("一个成员、没有 policy.json:他就是管理员;没有节点时只列目录,都不能选",
                      g["canChange"] and not g["needAdminCli"] and g["policy"]["repass"]["enabled"] is False
                      and g["policy"]["repass"]["engine"] is None and g["engines"] and all(e["state"] == "no_node" and not e["usable"]
                                                                                          for e in g["engines"]))
                check("……没有录音:没有线,说至少要一天", g["lines"] is None and g["linesWhy"] == "no_full_day" and g["progress"] is None)
                check("……目录的行也按速度排,同型号 CPU 不知道时标「别的机器」",
                      [e["rtf"] for e in g["engines"] if e["rtf"] is not None] == sorted(e["rtf"] for e in g["engines"] if e["rtf"] is not None)
                      and {e["rtfSource"] for e in g["engines"]} <= {"catalog-other", "none"})
                w.post("/api/phones/confirm", headers=X, json={"method": "code", "code": codes[1]})
                r = w.post("/api/speech/policy", headers=X, json={"repass": {"hoursPerDay": 6}})
                check("……没有节点时改小时数可以,选引擎不行", r.status_code == 200 and w.post(
                    "/api/speech/policy", headers=X, json={"repass": {"engine": "sensevoice-small"}}).status_code == 409)
            else:
                check("两个成员、没设管理员:谁都不能改,提示在电脑上设", g["canChange"] is False and g["needAdminCli"] is True
                      and g["lines"] is None)
    use_stub_stats(False)


def test_page_rules() -> None:
    print("页面脚本:没有 style 属性(CSP),「语音」页的字两种语言都有")
    js = (Path(__file__).resolve().parent.parent / "aac_companion" / "webui" / "app.js").read_text(encoding="utf-8")
    check("没有 style=\"…\"、没有 setAttribute(\"style\")、el() 里不传 style", 'style="' not in js and 'setAttribute("style"' not in js
          and not re.search(r"[{,]\s*style\s*:", js))
    zh, en = js.split("} : {", 1)
    keys = ["speech:", "spTitle:", "lineAll:", "lineSpeech:", "rtfSrc:", "progTitle:", "spErrors:", "partialConfirm:", "speech_policy_set:"]
    check("中英文都有「语音」页的字", all(k in zh and k in en for k in keys))
    check("「语音」页在标签里,步骤确认的框两页共用", '["speech", T.speech]' in js and js.count("function stepupBox(") == 1
          and "stepupBox(st.confirmWith" in js and "stepupBox(d.confirmWith" in js)


def main() -> None:
    test_units()
    test_api()
    test_single_member_and_no_admins()
    test_page_rules()
    print(f"✅ 网页「语音」页测试全部通过({passed} 项)")


if __name__ == "__main__":
    main()
