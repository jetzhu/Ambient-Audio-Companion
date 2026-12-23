#!/usr/bin/env python3
"""把 collect.py 攒下的回复做成手机单元测试用的样本(protocol/testdata/spoken-guard-replies.json)。

用法: python3 -I build_fixture.py [<回复.json> ...]      (不给文件 = replies-2026-12-23/ 里的两份)

- 空的回复、调工具的回复(整条是 JSON,或者开头不远处就是 {"tool": …})不要:它们是当工具调用执行的。
  ("先说一句再调工具"的,那个调用出完之前 ThreadEngine 不判、也不交出去,见 ThreadEngineTest;这里的样本只管回答。)
- 哪些"不是给用户的回答"(leak:漏出来的思考、只说了要去查、写坏了的工具调用、只有一个编号)由人看过以后
  写在下面的 LEAK 里:先按批(回复所在的目录名),批里的键是"文件名去掉 .json-第几条"。别的都算回答(answer)。
  新攒的一批要人看一遍、在 LEAK 里加上它自己的一项;没标过的批不做(免得把旧的标记套到新的回复上)。
  标记是按"第几条"记的,所以还记着标的时候那两份文件的 sha256(LABELLED):文件变了(在同一个目录里重攒了一遍)
  就不做,要重新看、重新标。
- 样本里只有编的问题得来的回复,没有任何人的记录。
"""
import hashlib, json, os, re, sys

# 批(目录名)→ 这一批里不是回答的那些条
LEAK = {
    "replies-2026-12-23": {"answers-38", "answers-88", "answers-133"} | {"leaks-%d" % i for i in (
        5, 21, 23, 53, 56, 108, 130, 140, 150, 156, 188, 196, 213, 225, 226, 238, 245, 254, 256, 257, 260, 296)},
}
# 批 → 怪回复(不放进样本);现在没有
ODD = {}
# 批 → 标记是照着哪几份文件标的(文件名去掉 .json → 内容的 sha256)
LABELLED = {
    "replies-2026-12-23": {
        "answers": "a1f7d07d60af51ece7ca9b0ffc081cfcd38df79b957047fe495b23eaecc1fb07",
        "leaks": "f0c24f280ced3fd382aca62ad1443d71d64628e08a05edecf50f015aaed53db0",
    },
}

TOOL_KEY = re.compile(r'"tool"\s*:\s*"([a-z_]+)"')


def is_tool(reply):
    """和 ThreadEngine.classify 认调工具的办法一个意思"""
    c = reply.strip()
    if c[:1] == "{" or c.startswith("```") or c.lower().startswith("<tool_call>"):
        return True
    m = TOOL_KEY.search(c)
    if not m:
        return False
    at = c.rfind("{", 0, m.start() + 1)
    return 0 <= at <= 200


def main(paths):
    out, seen = [], set()
    names = [os.path.splitext(os.path.basename(p))[0] for p in paths]
    if len(set(names)) != len(names):
        sys.exit("给的文件里有同名的(样本的编号是\"文件名-第几条\"):一次只做一批")
    present = {}
    for path in paths:
        name = os.path.splitext(os.path.basename(path))[0]
        batch = os.path.basename(os.path.dirname(os.path.abspath(path)))
        if batch not in LEAK:
            sys.exit("这一批(%s)还没有人看过:看一遍,把不是回答的标进 LEAK[%r] 再做" % (batch, batch))
        raw = open(path, "rb").read()
        if LABELLED.get(batch, {}).get(name) != hashlib.sha256(raw).hexdigest():
            sys.exit("%s/%s.json 和标记时的那一份不一样(标记是按第几条记的,不能套到别的回复上):"
                     "重新看一遍,改 LEAK[%r],再把 LABELLED[%r][%r] 换成这份文件的 sha256" % (batch, name, batch, batch, name))
        replies = json.loads(raw.decode("utf-8"))
        present.setdefault(batch, set()).update("%s-%d" % (name, i) for i in range(len(replies)))
        for i, r in enumerate(replies):
            key = "%s-%d" % (name, i)
            reply = r["reply"].strip()
            if not reply or key in ODD.get(batch, ()):
                continue
            leak = key in LEAK[batch]
            if not leak and is_tool(reply):
                continue
            if reply in seen:
                continue
            seen.add(reply)
            out.append({"id": key, "zh": bool(r["zh"]), "kind": "leak" if leak else "answer",
                        "thinking": r["mode"], "reply": reply})
    for batch, keys in present.items():
        missing = (LEAK[batch] | set(ODD.get(batch, ()))) - keys
        if missing:
            sys.exit("%s 里标过的这些条不在给的文件里: %s" % (batch, sorted(missing)))
    doc = {
        "about": "说的一轮的回复样本(CONV-19):拿编的问题和编的材料问模型得来的,人看过以后标的。"
                 "answer = 给用户的回答;leak = 不是给用户的回答(思考被上限掐断以后漏进回答里的东西、只说了要去查、"
                 "写坏了的工具调用、只有一个编号)。"
                 "thinking 是那次请求怎么带的思考:off = 关着,b60 = 思考上限 60 token……。做法见 eval/spoken-guard/。",
        "replies": out,
    }
    dest = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "protocol", "testdata", "spoken-guard-replies.json")
    with open(dest, "w", encoding="utf-8") as f:
        json.dump(doc, f, ensure_ascii=False, indent=1)
        f.write("\n")
    kinds = {}
    for o in out:
        kinds[o["kind"]] = kinds.get(o["kind"], 0) + 1
    print("写了 %s: %s" % (os.path.normpath(dest), kinds))


if __name__ == "__main__":
    here = os.path.dirname(os.path.abspath(__file__))
    main(sys.argv[1:] or [os.path.join(here, "replies-2026-12-23", n) for n in ("answers.json", "leaks.json")])
