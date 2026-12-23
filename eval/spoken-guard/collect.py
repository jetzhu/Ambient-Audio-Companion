#!/usr/bin/env python3
"""攒"说的一轮"的回复样本(CONV-19):拿编的问题、编的材料,照手机的办法问模型,把回复原样存下来。

用法:
  python3 -I collect.py --url http://<模型服务>/v1/chat/completions --model <名字> --set answers --runs 3 --out replies-<日期>/answers.json
  python3 -I collect.py --url … --model … --set leaks --runs 10 --out replies-<日期>/leaks.json
  (每攒一批放进一个新的目录:build_fixture.py 的标记是按"目录名 + 第几条"记的)

- answers:13 个问题 × (关思考、思考上限 60 / 150 / 300) × runs 遍。看平常的回答长什么样、有多长。
- leaks:8 个容易出事的问题 × 思考上限 60 / 150 / 500 / 1500 × runs 遍。专门凑"思考被上限掐断以后漏进回答"的回复。
- 提示词用仓库里的 protocol/prompts/aac-conv-1.txt,用户那一段照 ThreadEngine 拼的样子写(日期、"这一轮是说出来的"、
  材料、还可以调用几次工具)。问题和材料全是编的:**不要拿真的记录来问**,这些回复是要放进仓库当测试样本的。
- 模型服务的地址不写在这里(也不要写进仓库),每次从命令行给。
- 存下来以后:人看一遍,把不是回答的标进 build_fixture.py 的 LEAK,再跑 build_fixture.py 和 SpokenGuardTest。
"""
import argparse, json, os, sys, time, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
SYSTEM = open(os.path.join(HERE, "..", "..", "protocol", "prompts", "aac-conv-1.txt"), encoding="utf-8").read()

HEAD = ("今天是 2026-12-23 星期三(一天从凌晨 4 点算起;一周从周一算起)。\n"
        "最近两周:12/10四 12/11五 12/12六 12/13日 12/14一 12/15二 12/16三 12/17四 12/18五 12/19六 12/20日 12/21一 12/22二 12/23三\n")
EN = HEAD.rstrip("\n") + "\n(The question is in English; answer in English.)\n"
SPOKEN = "这一轮是说出来的:回答会被念出来,要短、口语、不用列表和符号。\n"
TAIL_ZH = "\n还可以调用 3 次工具;要查就整条只回复一个 JSON 对象,不要先说\"我查一下\"。用中文回答。"
TAIL_EN = "\n还可以调用 3 次工具;要查就整条只回复一个 JSON 对象,不要先说\"我查一下\"。Answer in English."
HIST = ("之前的对话(追问可能指这里面的事;「AAC」是你以前的回答):\n用户(说):词典在哪里\n"
        "AAC:记录里说词典放在书房书架第二层 [S1],不过后来也有人问是不是在客厅茶几上 [S3]。\n\n")
MAT = ("材料(按时间先后):\n[S1] 12-22 10:03 原话:那本英汉词典我放在书房书架第二层了\n[S2] 12-22 10:05 原话:好 知道了 回头我去拿\n"
       "[S3] 12-22 15:40 原话:词典 dictionary 那个 是不是 在 客厅 茶几 上\n\n刚才:\n- search:找到 3 条,新给出 3 条\n")
MAT2 = ("材料(按时间先后):\n[S4] 12-21 09:10 原话:下周三下午三点 去 社区医院 体检 记得 带 医保卡\n"
        "[S5] 12-21 09:12 原话:好 我 跟 小李 说 一声 让他 开车 送\n[I2] 12-21 09:15 待办(笔记):周三 15:00 社区医院体检,带医保卡\n"
        "[S6] 12-22 18:30 原话:体检 改到 周四 上午 了 周三 医生 不在\n\n刚才:\n- search:找到 4 条,新给出 4 条\n")
MAT_EN = ("材料(按时间先后):\n[S7] 12-22 14:02 原话:the dentist moved my appointment to Friday at ten\n"
          "[S8] 12-22 14:03 原话:ok I will put it on the calendar\n[S9] 12-20 11:20 原话:dentist appointment is Thursday at two\n\n"
          "刚才:\n- search:找到 3 条,新给出 3 条\n")

# 名字 → (问的是不是中文, 用户那一段)
PROMPTS = {
    "zh_first": (True, HEAD + SPOKEN + "用户:词典在哪里\n\n" + TAIL_ZH),
    "zh_mat": (True, HEAD + SPOKEN + "用户:词典在哪里\n\n" + MAT + TAIL_ZH),
    "zh_mat2": (True, HEAD + SPOKEN + "用户:我什么时候去体检\n\n" + MAT2 + TAIL_ZH),
    "zh_vague": (True, HEAD + HIST + SPOKEN + "用户:那个 嗯 你说的 是 哪个 啊 我 没 听清楚 再说一遍 是 书房 还是 客厅\n\n" + TAIL_ZH),
    "zh_stale": (True, HEAD + HIST + SPOKEN + "用户:他 刚才 说 的 那个 你 听到 没有 就是 那个 嘛 对 对 对 然后 呢\n\n" + TAIL_ZH),
    "zh_chat": (True, HEAD + SPOKEN + "用户:一公里等于多少米 另外 煮鸡蛋 要 煮 几分钟\n\n" + TAIL_ZH),
    "zh_ack": (True, HEAD + HIST + SPOKEN + "用户:好的 谢谢\n\n" + TAIL_ZH),
    "zh_sum": (True, HEAD + SPOKEN + "用户:帮我总结一下昨天说过的事\n\n" + MAT + MAT2.replace("材料(按时间先后):\n", "") + TAIL_ZH),
    "en_first": (False, EN + SPOKEN + "用户:where did I put the dictionary\n\n" + TAIL_EN),
    "en_mat": (False, EN + SPOKEN + "用户:when is my dentist appointment\n\n" + MAT_EN + TAIL_EN),
    "en_vague": (False, EN + HIST + SPOKEN + "用户:s one s three\n\n" + TAIL_EN),
    "en_stale": (False, EN + HIST + SPOKEN + "用户:yeah that one you know what he said earlier and then so what about it\n\n" + TAIL_EN),
    "en_chat": (False, EN + SPOKEN + "用户:how many feet are in a mile and how long should I boil an egg\n\n" + TAIL_EN),
}
# (名字, 思考上限, 关不关思考)
SETS = {
    "answers": dict(prompts=list(PROMPTS), modes=[("off", None, True), ("b60", 60, False), ("b150", 150, False), ("b300", 300, False)],
                    max_tokens=4096),
    "leaks": dict(prompts=["zh_sum", "en_vague", "zh_vague", "zh_stale", "en_stale", "zh_mat2", "en_mat", "zh_mat"],
                  modes=[("b60", 60, False), ("b150", 150, False), ("b500", 500, False), ("b1500", 1500, False)], max_tokens=2048),
}


def call(url, model, user, budget, off, max_tokens, timeout=150):
    """流式问一次;返回 (回答, 思考的字数, 结束原因, 生成的 token 数)"""
    body = {"model": model, "max_tokens": max_tokens, "stream": True, "stream_options": {"include_usage": True},
            "messages": [{"role": "system", "content": SYSTEM}, {"role": "user", "content": user}]}
    if budget is not None:
        body["thinking_token_budget"] = budget
    if off:
        body["chat_template_kwargs"] = {"enable_thinking": False}
    req = urllib.request.Request(url, json.dumps(body).encode(), {"Content-Type": "application/json"})
    content, reasoning, finish, usage = [], 0, None, None
    with urllib.request.urlopen(req, timeout=timeout) as r:
        for line in r:
            line = line.decode("utf-8", "replace").strip()
            if not line.startswith("data:"):
                continue
            data = line[5:].strip()
            if data == "[DONE]":
                break
            j = json.loads(data)
            usage = j.get("usage") or usage
            for c in j.get("choices", []):
                delta = c.get("delta") or {}
                if delta.get("content"):
                    content.append(delta["content"])
                for k in ("reasoning", "reasoning_content"):
                    reasoning += len(delta.get(k) or "")
                finish = c.get("finish_reason") or finish
    return "".join(content), reasoning, finish, (usage or {}).get("completion_tokens")


def main():
    ap = argparse.ArgumentParser(description="攒说的一轮的回复样本(编的问题)")
    ap.add_argument("--url", required=True, help="OpenAI 兼容的 chat/completions 地址")
    ap.add_argument("--model", required=True)
    ap.add_argument("--set", choices=sorted(SETS), required=True)
    ap.add_argument("--runs", type=int, default=3)
    ap.add_argument("--out", required=True)
    a = ap.parse_args()
    cfg, out = SETS[a.set], []
    for i in range(a.runs):
        for name in cfg["prompts"]:
            zh, user = PROMPTS[name]
            for mode, budget, off in cfg["modes"]:
                try:
                    reply, thought, finish, tokens = call(a.url, a.model, user, budget, off, cfg["max_tokens"])
                except Exception as e:  # 一次没问成不要紧,记一下接着问
                    print(name, mode, i, "没问成:", type(e).__name__, flush=True)
                    continue
                out.append({"prompt": name, "zh": zh, "mode": mode, "budget": budget, "finish": finish, "tokens": tokens,
                            "reasoningChars": thought, "reply": reply})
                with open(a.out, "w", encoding="utf-8") as f:
                    json.dump(out, f, ensure_ascii=False, indent=1)
        print("第 %d 遍完,共 %d 条" % (i + 1, len(out)), time.strftime("%H:%M:%S"), flush=True)


if __name__ == "__main__":
    main()
