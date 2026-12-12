#!/usr/bin/env python3
"""
问答评测(EVAL-1):把一组问题逐个交给手机 / 模拟器上的 App 回答,按期望答案和出处打分,按模型出报告。

用法:
  python3 eval/eval_ask.py eval/seed-questions.jsonl --serial emulator-5554 --label ornith-35b --out ~/aac-eval/run1

- 走 App 的 debug 自测动作 `ask`(debug 包):问题经文件交给 App,不出现在命令行上;每题开新对话,
  带 "followup_of" 的题接着那一题的对话问(QA-5)。用的是 App 设置里当前的模型链,--label 只是报告里的名字。
- 结果里有转写原文,所以 --out 必须在仓库外面(脚本会检查)。
- 问题文件一行一题(JSON),字段:
    id          题号
    q           问题
    expect      回答必须包含的词:列表里每一组都要中,一组里写几个说法,中一个就算
                例 [["两百万", "200万", "2 million"]]
    support     出处要落到的原话片段:回答引用的原话(S)里至少有一条包含其中一段,才算"有出处"
    answerable  false = 记录里没有答案,答"没找到"才算对(EVAL-1 要求至少 15 道)
    followup_of 追问:接着哪一题的对话问(那一题要排在前面)
- 打分:能答的题,found=true 且 expect 全中 → 答对;另外看出处有没有落到 support 上。
  不能答的题,found=false → 答对。答错的题把回答原文写进结果文件,自己看。
"""
import argparse, json, os, pathlib, statistics, subprocess, sys, time, unicodedata

PKG = "com.jetzhu.aac.debug"
REPO = pathlib.Path(__file__).resolve().parent.parent


def norm(s: str) -> str:
    return unicodedata.normalize("NFKC", s).lower().replace(" ", "")


def adb(serial, *args, input_bytes=None, check=True):
    return subprocess.run(["adb", "-s", serial, *args], input=input_bytes, capture_output=True, check=check)


def ask(serial, question, new, timeout_s, old_engine=False):
    adb(serial, "shell", f"run-as {PKG} sh -c 'cat > files/q.txt; rm -f files/ask-out.json'", input_bytes=question.encode())
    extra = (["--ez", "new", "true"] if new else []) + (["--ez", "old", "true"] if old_engine else [])
    adb(serial, "shell", "am", "start", "-n", f"{PKG}/com.jetzhu.aac.MainActivity", "--activity-clear-task",
        "--es", "aac_action", "ask", "--es", "q_file", "q.txt", *extra)
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        if adb(serial, "shell", f"run-as {PKG} test -s files/ask-out.json", check=False).returncode == 0:
            out = adb(serial, "exec-out", f"run-as {PKG} cat files/ask-out.json").stdout
            try:
                return json.loads(out)
            except json.JSONDecodeError:
                pass  # 还在写
        time.sleep(0.5)
    return {"error": f"{timeout_s} 秒没答完", "answer": "", "found": False, "citations": [], "elapsedMs": timeout_s * 1000}


def score(q, r):
    answer = norm(r.get("answer") or "")
    answerable = q.get("answerable", True)
    if r.get("error"):
        return {"correct": False, "supported": False, "why": "出错: " + str(r["error"])}
    if not answerable:
        ok = not r.get("found", False)
        return {"correct": ok, "supported": None, "why": "" if ok else "记录里没有答案,却答了"}
    missing = [g for g in q.get("expect", []) if not any(norm(alt) in answer for alt in g)]
    sentences = [norm(c["text"]) for c in r.get("citations", []) if c.get("kind") == "SENTENCE"]
    supports = [norm(s) for s in q.get("support", [])]
    supported = any(s in t for s in supports for t in sentences) if supports else None
    ok = bool(r.get("found")) and not missing
    why = []
    if not r.get("found"):
        why.append("答了没找到")
    if missing:
        why.append("缺: " + " / ".join(g[0] for g in missing))
    return {"correct": ok, "supported": supported, "why": "; ".join(why)}


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[1])
    ap.add_argument("questions")
    ap.add_argument("--serial", required=True, help="adb 设备号(模拟器或手机)")
    ap.add_argument("--label", required=True, help="报告里这一轮的名字,通常是模型名")
    ap.add_argument("--out", required=True, help="结果目录,必须在仓库外面")
    ap.add_argument("--timeout", type=int, default=180, help="每题最多等几秒")
    ap.add_argument("--only", help="只跑这些题号,逗号分开")
    ap.add_argument("--old-engine", action="store_true", help="用老的问答引擎(AskEngine)跑,做对照")
    a = ap.parse_args()

    out = pathlib.Path(os.path.expanduser(a.out)).resolve()
    if out == REPO or REPO in out.parents:
        sys.exit("--out 在仓库里面:结果里有转写原文,不能放进仓库")
    out.mkdir(parents=True, exist_ok=True)

    qs = [json.loads(l) for l in pathlib.Path(a.questions).read_text(encoding="utf-8").splitlines() if l.strip() and not l.startswith("//")]
    ids = [q["id"] for q in qs]
    if len(set(ids)) != len(ids):
        sys.exit("题号有重复")
    if a.only:
        keep = set(a.only.split(","))
        qs = [q for q in qs if q["id"] in keep or q["id"] in {x.get("followup_of") for x in qs if x["id"] in keep}]

    rows = []
    last_id = None
    for q in qs:
        parent = q.get("followup_of")
        if parent and parent != last_id:
            sys.exit(f"{q['id']} 追问的 {parent} 要紧挨在它前面")
        r = ask(a.serial, q["q"], new=not parent, timeout_s=a.timeout, old_engine=a.old_engine)
        s = score(q, r)
        rows.append({"id": q["id"], "q": q["q"], "answerable": q.get("answerable", True), **s,
                     "answer": r.get("answer"), "found": r.get("found"), "tools": r.get("tools"),
                     "toolCalls": r.get("toolCalls"), "elapsedMs": r.get("elapsedMs"),
                     "unknownHandles": r.get("unknownHandles"), "uncited": r.get("uncited"),
                     "citations": r.get("citations")})
        mark = "✓" if s["correct"] else "✗"
        sup = {True: " 出处✓", False: " 出处✗", None: ""}[s["supported"]]
        print(f"{mark}{sup} {q['id']:>5} {r.get('elapsedMs', 0) / 1000:5.1f}s  {s['why']}", flush=True)
        last_id = q["id"]

    stamp = time.strftime("%Y%m%d-%H%M%S")
    (out / f"results-{a.label}-{stamp}.jsonl").write_text("".join(json.dumps(r, ensure_ascii=False) + "\n" for r in rows), encoding="utf-8")

    ans = [r for r in rows if r["answerable"]]
    unans = [r for r in rows if not r["answerable"]]
    sup = [r for r in ans if r["supported"] is not None]
    pct = lambda n, d: f"{n}/{d} ({100 * n / d:.0f}%)" if d else "-"
    times = [r["elapsedMs"] / 1000 for r in rows if r.get("elapsedMs")]
    report = "\n".join([
        f"# 问答评测:{a.label}",
        f"",
        f"题目 {a.questions},共 {len(rows)} 题,{time.strftime('%Y-%m-%d %H:%M')}",
        f"",
        f"| | |",
        f"|---|---|",
        f"| 能答的题答对 | {pct(sum(r['correct'] for r in ans), len(ans))} |",
        f"| 其中出处落到原话上 | {pct(sum(bool(r['supported']) for r in sup), len(sup))} |",
        f"| 不能答的题答了没找到 | {pct(sum(r['correct'] for r in unans), len(unans))} |",
        f"| 引用了没给过的编号 | {sum(1 for r in rows if r.get('unknownHandles'))} 题 |",
        f"| 回答没标出处 | {sum(1 for r in rows if r.get('uncited'))} 题 |",
        f"| 用时中位数 / 最长 | {statistics.median(times):.1f} s / {max(times):.1f} s |" if times else "| 用时 | - |",
        f"| 平均工具调用 | {statistics.mean(r.get('toolCalls') or 0 for r in rows):.1f} |" if rows else "",
        f"",
        f"答错的题(回答原文在 results 文件里):",
        *[f"- {r['id']}:{r['why']}" for r in rows if not r["correct"]],
    ])
    (out / f"report-{a.label}-{stamp}.md").write_text(report + "\n", encoding="utf-8")
    print("\n" + report)
    print(f"\n结果在 {out}")


if __name__ == "__main__":
    main()
