"""成员离开(构建顺序第 4 步第 4 段):导出一个成员的归档、主人去掉一个成员(连归档)、
手机上「抹掉我在家里电脑上的归档」、"只处理不留"这一档(HH-12)。
跑法:
    cd companion
    .venv/bin/python -m tests.people_test
全在临时目录里,不碰 companion/data。
"""
from __future__ import annotations

import json
import os
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
try:
    sys.stdout.reconfigure(encoding="utf-8")
except (AttributeError, ValueError):
    pass

from aac_companion.archive import Archive, Archives  # noqa: E402
from aac_companion.export import export_archive  # noqa: E402
from aac_companion.household import Registry, http_token_of  # noqa: E402

passed = 0
T0 = 1_765_270_800_000          # 2025-12-09 09:00 UTC(北京时间 17:00)
SECRET = "预算三十万交给李工"
ROOT = Path(__file__).resolve().parent.parent


def check(what: str, ok: bool) -> None:
    global passed
    if not ok:
        print(f"  ✗ {what}")
        raise SystemExit(1)
    passed += 1
    print(f"  ok  {what}")


def capture(cid: str, start: int, texts=(SECRET, "下周五之前给我")) -> dict:
    segs = [{"startMs": i * 20_000, "endMs": i * 20_000 + 15_000, "text": t, "language": "zh", "engine": "sherpa"}
            for i, t in enumerate(texts)]
    return {"id": cid, "startTime": start, "endTime": start + 180_000, "durationMs": 180_000,
            "timeZone": "Asia/Shanghai", "sampleRate": 16000, "bitrateBps": 24000, "hasAudio": True, "segments": segs}


def note(nid: str, start: int) -> dict:
    return {"id": nid, "startMs": start, "endMs": start + 180_000, "title": "预算会", "summary": "定了预算",
            "updatedAt": 1, "items": [{"id": "i1", "kind": "action", "text": "交方案", "owner": "李工", "due": "2025-12-12",
                                       "done": False, "position": 0, "atMs": start + 20_000}]}


def fill(a: Archive) -> None:
    import hashlib
    a.put_captures("dev", [capture("c1", T0), capture("c2", T0 + 3600_000, texts=("晚上去爬山",))])
    audio = b"OggS-fake-opus" * 100
    a.put_audio_chunk("c1", 0, len(audio), hashlib.sha256(audio).hexdigest(), audio)
    a.put_records([note("n1", T0)], [{"id": "p1", "kind": "day", "pageKey": "2025-12-09", "title": "2025-12-09",
                                      "body": "今天定了预算。", "startMs": T0, "endMs": T0 + 180_000, "updatedAt": 1}],
                  [{"fromKind": "page", "fromId": "p1", "relation": "contains", "toKind": "note", "toId": "n1"}])
    a.forget([{"id": "f1", "startMs": T0 + 2 * 86400_000, "endMs": T0 + 2 * 86400_000 + 60_000}])  # 别的一天(忘掉会让当天的摘要作废)


def test_export() -> None:
    print("导出")
    d = Path(tempfile.mkdtemp(prefix="aac-people-"))
    a = Archive(d, "p-mom")
    fill(a)
    out = d / "mom.zip"
    counts = export_archive(a, out, "妈妈", "测试电脑")
    check("数量对", counts["captures"] == 2 and counts["segments"] == 3 and counts["audio"] == 1
          and counts["notes"] == 1 and counts["pages"] == 1 and counts["links"] == 1 and counts["forgotten"] == 1)
    check("只有自己能读", (out.stat().st_mode & 0o077) == 0)
    check("没有留下半截的临时文件", [p.name for p in d.iterdir() if ".part" in p.name] == [])
    with zipfile.ZipFile(out) as z:
        names = set(z.namelist())
        check("目录结构", {"README.txt", "manifest.json", "records/captures.jsonl", "records/notes.jsonl",
                         "records/pages.jsonl", "records/links.jsonl", "records/forgotten.jsonl",
                         "text/2025-12-09.txt", "notes/2025-12-09.md"} <= names)
        check("音频解密后能拿到原样的字节", z.read("audio/2025/12/09/c1.opus") == b"OggS-fake-opus" * 100)
        caps = [json.loads(l) for l in z.read("records/captures.jsonl").decode().splitlines()]
        check("采集的字段和同步协议一样", caps[0]["id"] == "c1" and caps[0]["startTime"] == T0
              and caps[0]["segments"][0]["text"] == SECRET and caps[0]["audioFile"] == "audio/2025/12/09/c1.opus")
        txt = z.read("text/2025-12-09.txt").decode()
        check("每天的文字按当地时间", txt.startswith(f"17:00:00  {SECRET}") and "18:00:00  晚上去爬山" in txt)
        md = z.read("notes/2025-12-09.md").decode()
        check("每天的笔记:摘要 + 笔记 + 待办", "今天定了预算。" in md and "17:00–17:03  预算会" in md
              and "[ ] 待办 to-do:交方案(李工, 2025-12-12)" in md)
        man = json.loads(z.read("manifest.json"))
        check("manifest", man["format"] == "aac-export-1" and man["person"] == "妈妈" and man["counts"]["captures"] == 2)
        f = json.loads(z.read("records/forgotten.jsonl").decode())
        check("忘掉的只有时间", set(f) == {"id", "startMs", "endMs", "createdAt"} and f["startMs"] == T0 + 2 * 86400_000)
    a.close()


def test_erase() -> None:
    print("抹掉归档(先删密钥)")
    d = Path(tempfile.mkdtemp(prefix="aac-people-"))
    archives = Archives(d)
    a = archives.get("p-mom")
    fill(a)
    archives.get("p-dad").put_captures("dev", [capture("d1", T0, texts=("爸爸的话",))])
    st = archives.erase("p-mom")
    check("返回抹掉以前的数量", st is not None and st["captures"] == 2 and st["audio"] == 1)
    check("目录没了", not (d / "people" / "p-mom").exists() and not archives.exists("p-mom"))
    check("别人的不动", archives.get("p-dad").stats()["captures"] == 1)
    check("没有的再抹一次:None", archives.erase("p-mom") is None)
    check("外面那层钥匙还在(别人要用)", (d / "archive.key").exists())
    # 只剩个空壳(中途断了)也清得掉
    (d / "people" / "p-x").mkdir(parents=True)
    (d / "people" / "p-x" / "key.json").write_text("{}")
    check("空壳也清掉", archives.erase("p-x") is None and not (d / "people" / "p-x").exists())
    archives.close()


def test_endpoints() -> None:
    from fastapi.testclient import TestClient

    from aac_companion.config import load
    from aac_companion.server import create_app

    print("前门:只处理不留、抹掉我的归档")
    d = Path(tempfile.mkdtemp(prefix="aac-people-"))
    cfg = load(d)
    reg = Registry(d, computer_name="测试电脑")
    mom, dad = reg.add_person("妈妈"), reg.add_person("爸爸")
    _, mk = reg.add_device(mom.id, "妈妈的手机")
    _, dk = reg.add_device(dad.id, "爸爸的手机")
    M = {"Authorization": f"Bearer {http_token_of(mk)}"}
    D = {"Authorization": f"Bearer {http_token_of(dk)}"}
    with TestClient(create_app(cfg, registry=reg)) as c:
        archives = c.app.state.archives
        r = c.post("/v1/sync/hello", headers=D, json={"settings": {"archive": "processing"}})
        j = r.json()
        check("只处理不留:不建归档", r.status_code == 200 and j["kept"] is False and j["level"] == "processing"
              and j["stats"] is None and not archives.exists(dad.id) and j["notes"]["pc"] is False)
        check("hello 告诉手机这台电脑有几个成员", j["members"] == len(reg.people) >= 2)
        r = c.post("/v1/sync/forget", headers=D, json={"spans": [{"id": "f9", "startMs": T0, "endMs": T0 + 1}]})
        check("没有归档时忘掉的记号算照办了,也不建归档", r.json() == {"applied": ["f9"]} and not archives.exists(dad.id))
        check("交采集:409", c.post("/v1/sync/captures", headers=D, json={"captures": [capture("d1", T0)]}).status_code == 409)

        r = c.post("/v1/sync/hello", headers=M, json={"settings": {"archive": "full"}})
        check("整份归档:建", r.json()["kept"] is True and archives.exists(mom.id))
        c.post("/v1/sync/captures", headers=M, json={"captures": [capture("c1", T0)]})
        r = c.post("/v1/sync/hello", headers=M, json={"settings": {"archive": "processing"}})
        j = r.json()
        check("换成只处理不留:以前的原样留着", j["kept"] is True and j["stats"]["captures"] == 1 and j["notes"]["pc"] is False)
        check("……电脑也不再替她写笔记", c.app.state.notes.writes_for(mom.id) is False)

        check("抹掉要带确认:400", c.post("/v1/archive/erase", headers=M, json={}).status_code == 400
              and archives.exists(mom.id))
        r = c.post("/v1/archive/erase", headers=M, json={"confirm": "erase-my-archive"})
        check("抹掉:答抹掉以前的数量", r.status_code == 200 and r.json()["erased"] is True
              and r.json()["stats"]["captures"] == 1 and not archives.exists(mom.id))
        check("再交东西不会把它建回来", c.post("/v1/sync/captures", headers=M,
              json={"captures": [capture("c2", T0)]}).status_code == 409 and not archives.exists(mom.id))
        check("记录工具:404", c.post("/v1/records/search", headers=M, json={"query": "预算"}).status_code == 404)
        r = c.post("/v1/archive/erase", headers=D, json={"confirm": "erase-my-archive"})
        check("没有归档的抹:说本来就没有", r.json() == {"erased": False, "existed": False})
        check("没带钥匙:401", c.post("/v1/archive/erase", json={"confirm": "erase-my-archive"}).status_code == 401)


def test_admin() -> None:
    print("主人的命令:导出、去掉成员")
    d = Path(tempfile.mkdtemp(prefix="aac-people-"))
    reg = Registry(d, computer_name="测试电脑")
    mom, dad = reg.add_person("妈妈"), reg.add_person("爸爸")
    reg.add_device(mom.id, "妈妈的手机")
    reg.add_device(dad.id, "爸爸的手机")
    a = Archive(d, mom.id)
    fill(a)
    a.close()
    Archive(d, dad.id).close()
    env = {**os.environ, "AAC_COMPANION_DATA_DIR": str(d), "PYTHONIOENCODING": "utf-8"}

    def run(*args: str) -> tuple[int, str]:
        p = subprocess.run([sys.executable, "-m", "aac_companion", *args], cwd=ROOT, env=env, capture_output=True,
                           text=True, stdin=subprocess.DEVNULL)
        return p.returncode, p.stdout + p.stderr

    from aac_companion.webauth import WebAuth, new_code, code_hash, normalize_code
    web = WebAuth(d)
    web.set_codes(mom.id, [code_hash(normalize_code(new_code())) for _ in range(10)])
    web.set_enabled(mom.id, True)
    bid, _, _ = web.browser_for(mom.id, None, "Mozilla/5.0 (X11; Linux x86_64) Chrome/130")
    rc, out = run("people", "web", "妈妈")
    check("people web:只说有没有", rc == 0 and "开着" in out and "抄写码还剩 10 个" in out and "浏览器 1 个" in out)
    rc, out = run("devices", "list")
    check("devices list 里有浏览器", rc == 0 and bid[:8] in out and "网页访问登录过的浏览器" in out)
    rc, out = run("devices", "revoke", bid[:8])
    check("devices revoke 浏览器编号", rc == 0 and not web.browser_valid(mom.id, bid))
    rc, out = run("people", "web", "妈妈", "off")
    check("people web off:关掉", rc == 0 and not web.enabled(mom.id))
    web.set_enabled(mom.id, True)

    rc, out = run("usage")
    check("usage:每人的数量,没有内容", rc == 0 and "妈妈:占盘" in out and "采集 2 条" in out and SECRET not in out)
    rc, out = run("people", "export", "妈妈", "--out", str(d / "m.zip"))
    check("people export", rc == 0 and (d / "m.zip").exists() and "采集 2 条" in out and SECRET not in out)
    rc, out = run("people", "export", "妈妈", "--out", str(d / "m.zip"))
    check("不覆盖已有的文件", rc == 2)
    rc, out = run("people", "remove", "妈妈")
    check("不在终端里、没说导不导出:不动", rc == 2 and (d / "people" / mom.id).exists())
    rc, out = run("people", "remove", "妈妈", "--no-export", "--confirm", "爸爸")
    check("名字不对:不动", rc == 2 and (d / "people" / mom.id).exists() and "名字不对" in out)
    rc, out = run("people", "remove", "妈妈", "--export", str(d / "m2.zip"), "--confirm", "妈妈")
    reg2 = Registry(d)
    check("去掉:先导出,再抹归档、作废设备、出名单", rc == 0 and (d / "m2.zip").exists()
          and not (d / "people" / mom.id).exists() and reg2.find_person("妈妈") is None
          and all(not dv.active for dv in reg2.devices.values() if dv.person == mom.id))
    check("去掉成员也删网页访问的凭据", not (d / "web" / f"{mom.id}.sealed").exists() and not web.enabled(mom.id))
    check("爸爸的不动", (d / "people" / dad.id).exists() and reg2.find_person("爸爸") is not None)
    rc, out = run("people", "remove", "爸爸", "--no-export", "--confirm", "爸爸")
    check("没东西的也能去掉", rc == 0 and not (d / "people" / dad.id).exists())


def test_tz() -> None:
    """网页用的时区:主人能定(people tz),没定就是最近 30 天录得最多的那台手机的;另一台传上来一段翻不过来。"""
    print("网页时区:主人定的、自动的")
    from aac_companion.archive import valid_tz

    d = Path(tempfile.mkdtemp(prefix="aac-people-tz-"))
    reg = Registry(d, computer_name="测试电脑")
    gm = reg.add_person("奶奶")
    reg.add_person("没归档的")
    home, _ = reg.add_device(gm.id, "国内的手机")
    trip, _ = reg.add_device(gm.id, "美国的手机")
    DAY = 86_400_000

    def cap(cid, start, dur, tz):
        return {"id": cid, "startTime": start, "endTime": start + dur, "durationMs": dur, "timeZone": tz, "hasAudio": False,
                "segments": [{"startMs": 0, "endMs": 3_000, "text": "嗯", "language": "zh", "engine": "sherpa"}]}

    a = Archive(d, gm.id)
    check("没有录音:自动的没有", a.auto_tz_pick() is None and a.person_tz() == (None, "none"))
    # 国内这台:前 20 天每天 2 小时;美国这台:最近 3 天每天 3 小时(总的少),最新一段录音是它的
    a.put_captures(home.id, [cap(f"h{k}", T0 + k * DAY, 2 * 3_600_000, "Asia/Shanghai") for k in range(20)])
    a.put_captures(trip.id, [cap(f"t{k}", T0 + (20 + k) * DAY, 3 * 3_600_000, "America/Los_Angeles") for k in range(3)])
    check("自动:录得最多的那台(国内),不是最新一段的(美国)",
          a.auto_tz_pick() == (home.id, "Asia/Shanghai") and a.person_tz() == ("Asia/Shanghai", "auto"))
    a.put_captures(trip.id, [cap("t-new", T0 + 23 * DAY, 4 * 3_600_000, "America/Los_Angeles")])
    check("美国那台又传上来一段:不翻", a.auto_tz() == "Asia/Shanghai")
    # 国内那台换了时区(人搬了):用这台最新一段的时区
    a.put_captures(home.id, [cap("h-moved", T0 + 23 * DAY + 5 * 3_600_000, 600_000, "Asia/Tokyo")])
    check("录得最多的那台换了时区:跟着它最新一段", a.auto_tz() == "Asia/Tokyo")
    # 30 天以前录的不算:再过 40 天,只有美国那台在录
    a.put_captures(trip.id, [cap("t-later", T0 + 60 * DAY, 600_000, "America/New_York")])
    check("30 天以前录的不算:只看最近 30 天", a.auto_tz_pick() == (trip.id, "America/New_York"))
    a.close()

    b = Archive(d, "tie")
    b.put_captures("dev-b", [cap("b1", T0, 3_600_000, "Europe/London")])
    b.put_captures("dev-a", [cap("a1", T0 + 3_600_000, 1_800_000, "Europe/Paris"), cap("a2", T0 + 5_400_000, 1_800_000, "Europe/Paris")])
    check("一样久:总的段数多的那台", b.auto_tz_pick() == ("dev-a", "Europe/Paris"))
    b.put_captures("dev-c", [cap("c1", T0 + 7_200_000, 1_800_000, "Europe/Berlin"), cap("c2", T0 + 9_000_000, 1_800_000, "Europe/Berlin")])
    check("段数也一样:按设备编号", b.auto_tz_pick() == ("dev-a", "Europe/Paris"))
    b.set_tz_setting("Asia/Kolkata")
    check("主人定的:先用它", b.person_tz() == ("Asia/Kolkata", "set"))
    try:
        b.set_tz_setting("Mars/Base")
        bad = False
    except ValueError:
        bad = True
    check("不认识的时区不收,原来的不动", bad and b.tz_setting() == "Asia/Kolkata")
    b.set_tz_setting(None)
    check("回到自动", b.tz_setting() is None and b.person_tz() == ("Europe/Paris", "auto"))
    b.close()
    check("时区名:IANA 的才认", valid_tz("America/Los_Angeles") and valid_tz("UTC") and not valid_tz("localtime")
          and not valid_tz("../etc/passwd") and not valid_tz("") and not valid_tz(None) and not valid_tz("asia/shanghai"))

    env = {**os.environ, "AAC_COMPANION_DATA_DIR": str(d), "PYTHONIOENCODING": "utf-8"}

    def run(*args: str) -> tuple[int, str]:
        p = subprocess.run([sys.executable, "-m", "aac_companion", *args], cwd=ROOT, env=env, capture_output=True,
                           text=True, stdin=subprocess.DEVNULL)
        return p.returncode, p.stdout + p.stderr

    rc, out = run("people", "tz", "奶奶")
    check("people tz:看,说是自动的、哪台手机", rc == 0 and "America/New_York" in out and "自动" in out and "美国的手机" in out)
    rc, out = run("people", "tz", "奶奶", "Asia/Shanghai")
    check("people tz <时区>:定下来", rc == 0 and "定好了" in out and "Asia/Shanghai(主人定的)" in out)
    a = Archive(d, gm.id)
    check("……存在这个人的归档里", a.tz_setting() == "Asia/Shanghai" and a.person_tz() == ("Asia/Shanghai", "set"))
    a.close()
    rc, out = run("people", "tz", "奶奶", "Asia/Shanghia")
    check("拼错的时区:不收,原来的不动", rc == 2 and "不认识的时区" in out and Archive(d, gm.id).tz_setting() == "Asia/Shanghai")
    rc, out = run("people", "tz", "奶奶", "auto")
    check("people tz auto:回到自动", rc == 0 and "回到自动" in out and Archive(d, gm.id).tz_setting() is None)
    rc, out = run("people", "tz", "谁")
    check("没有这个成员", rc == 2 and "没有这个成员" in out)
    rc, out = run("people", "tz", "没归档的", "UTC")
    check("没有归档的:不建", rc == 2 and "还没有归档" in out and not Archives(d).exists(reg.find_person("没归档的").id))
    rc, out = run("help")
    check("帮助里有 people tz", "people tz <成员>" in out)


def test_prune() -> None:
    print("前门:名单上没有了就关掉那份归档")
    d = Path(tempfile.mkdtemp(prefix="aac-people-"))
    archives = Archives(d)
    archives.get("a")
    archives.get("b")
    check("关掉不在名单上的", archives.prune({"a"}) == ["b"])
    check("在的不动", archives.prune({"a"}) == [])
    archives.close()


if __name__ == "__main__":
    test_export()
    test_erase()
    test_endpoints()
    test_admin()
    test_tz()
    test_prune()
    print(f"✅ 成员离开测试全部通过({passed} 项)")
