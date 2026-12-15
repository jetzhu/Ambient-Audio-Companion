# 现在的问答和对话是怎么答的(代码地图)

> 2026-12-13,分支 `conversation`(最后一次提交 82d322b)。只读代码、文档,外加对 jet 的模型服务发了 14 个编造的请求(第 9 节)。
> 目的:给"智能体(agentic)模式"的设计者一张准确的现状图:哪里已经是循环、哪里是单次调用、哪些地方可以接上新模式。
> 行号是写这份笔记时的;另一项工作正在改模型调用的回答长度上限,`LlmRouter` / `LocalLlmProvider` / `notesworker.py` 的行号可能会移动。

## 0. 先说结论

1. **jet 说的"简单 LLM 查询"其实已经是一个小的工具循环**,不是"检索 → 提示 → 调一次模型"。
   手机上正式在用的是 `ask/ThreadEngine`(对话页打字和说话都走它):模型每一轮自己定"调一个只读工具"还是"回答",
   打字最多 4 次工具、说话最多 3 次;电脑上的 `/v1/ask`(网页也走它)是另一套循环 `ask.py`(和手机老引擎 `AskEngine` 一样:代码先检索一次,模型每轮回一个 JSON)。
2. **工具调用不用各家的 function calling 接口**,而是提示词里约定的文本协议:回复第一个字是 `{` 就是 `{"tool": …}`,否则就是回答。
   代码里有一个宽容的解析器,能认 JSON、```json、`<tool_call>`、`<function=…><parameter=…>` 等写法(`ThreadEngine.classify`)。
   这样任何能聊天的模型(自己的、Claude、Gemini、OpenRouter)都走同一套。
3. **模型接口是单轮的**:`LLMProvider.ask(system, user)`,没有 messages 数组、没有 tools、没有 tool 结果消息。
   多轮循环靠每一轮把"时间说明 + 前几轮问答 + 全部材料 + 刚才的工具结果说明"重新拼成一条很长的 user 消息。
4. **每轮只能调一个工具**,工具全是只读的五个:`search`、`list_notes`、`list_items`、`read`、`read_day`。没有规划、没有反思/自检、没有并行工具、没有子任务、没有记忆写入。
5. **jet 的模型服务原生支持 OpenAI function calling**(vLLM 开着自动工具解析):流式和不流式都回 `tool_calls`,思考开着也能解析,一次能并行调两个工具;
   空闲时一轮工具约 2 秒,忙时第一个字要等 15 到 25 秒(服务是共用的)。详见第 9 节。

## 1. 三个入口

| 入口 | 界面 | 走到哪里 | 引擎 |
|---|---|---|---|
| 手机打字(问答 / 对话页的输入框) | `ui/screen/QueryScreen.kt:167` `AskRunner.ask(context, question)` | `AskRunner.ask` → `threadEngine().answer(spoken=false)` | `ThreadEngine` + 提示词 `aac-conv-1` |
| 手机说话(对话页,唤醒词) | `converse/ConversationController.kt:317` `AskRunner.ask(app, text, spoken = true, recordsAllowed = …)` | 同上,`spoken=true` | 同上,上限小一些 |
| 电脑网页 | `companion/aac_companion/web.py:946` `/api/ask` → `st.run_ask` | `server.py:591` `run_ask` → `ask.py` `AskEngine.ask` | 电脑上的 `AskEngine` + 提示词 `aac-ask-4` |
| 手机经钥匙问电脑 | `server.py:776` `POST /v1/ask` | 同上 `run_ask` | 同上(手机 App 现在**不**调它,只有网页用) |
| 评测 / 调试 | `MainActivity.kt:855-885` debug 动作 `ask`(`--ez old true` 用老引擎) | `AskRunner.engine()` 或 `threadEngine()` | 两种都能跑;`eval/eval_ask.py --old-engine` |

老的手机引擎 `ask/AskEngine.kt`(提示词 `aac-ask-4`,每次先由代码检索)还在代码里,正式路径不再用,只留给评测对照。

## 2. 手机:一次回答从头到尾(`ThreadEngine`)

`AskRunner.ask`(`ask/AskRunner.kt:106-144`):

1. 已经在回答别的问题就拒绝(`_running != null`,一次只答一个)。
2. 新建 `TurnModel`(`AskRunner.kt:66-86`):这个问题第一次问模型时走 `LlmRouter.askPicked`(页面上选的 + 设置里的兜底顺序),答上了就记住是哪一档,这个问题后面几轮都只用它。
3. `threadEngine(app, model)`(`AskRunner.kt:53-60`)按有没有同步过电脑选工具:`AskTools`(只查手机)或 `HybridAskTools`(先问电脑)。
4. `ThreadEngine.answer(session, q, spoken, forceLookup, recordsAllowed, onProgress)`,完了把"谁答的、从谁换过来"贴到结果上,放进内存里的 `AskSession.turns`。

`ThreadEngine.answer`(`ask/ThreadEngine.kt:43-155`):

1. **代码先算时间**:`TimeResolver.resolve(question)` 把"昨天 / 上周二 / 三月 / last week"算成日期区间(`ask/TimeResolver.kt`),写进给模型的消息。
2. **上限**:`SPOKEN = Limits(maxToolCalls = 3, maxExcerptChars = 8_000)`,`TYPED = Limits(4, 16_000)`(`ThreadEngine.kt:257-258`)。
3. **强制查**:问题以"查一下我的记录 / check my records"之类开头(`asksToLookUp`,`ThreadEngine.kt:319-343`)或点了「查记录再答」(`forceLookup`)时,
   代码先用整句问题 LOOSE 检索一次,问的是一周以内的事再列那几天的笔记,并在消息里说"必须根据材料回答"(`ThreadEngine.kt:86-93`)。
4. **追问**:最近 3 轮引用过的材料继续放进材料里(`CITED_TURNS = 3`);上文带最近 6 轮、合计不超过 4000 字(`recentHistory`,`ThreadEngine.kt:188-199`)。
5. **循环**(`ThreadEngine.kt:99-154`),每一轮:
   - 重新拼 user 消息(`userMessage`,`ThreadEngine.kt:157-185`):时间块、上文、"这一轮是说的/打的"、问题、全部材料(按时间排,`ToolDesk.render`)、"刚才"(工具结果说明、提醒)、还剩几次工具、用什么语言答。
   - 流式问模型;看第一个非空白字:不是 `{` `<` `` ` `` 就当回答,边出边交给界面(`onProgress(partial)`),说话时一句一句送去念。
   - `classify(reply)`(`ThreadEngine.kt:279-312`)→ `Move.Tool` / `Move.Answer` / `Move.Bad`。
   - Tool:次数没用完就 `ToolDesk.run` 执行,结果进材料(超过材料上限就不再加,并在"刚才"里说明);用完了提醒一次"直接回答",第二次还要调就按"没找到"结束。
   - Bad(像工具调用但写坏了):提醒一次格式,第二次还坏就按"没找到"结束。
   - Answer:`finish` 核对出处,结束。
6. **出处核对**(`finish`,`ThreadEngine.kt:207-232`;规则同 `AskEngine.citedHandles` `AskEngine.kt:290-296`):回答里方括号中的编号,给过模型的才算出处(`citations`),没给过的列进 `unknownHandles`;
   回答开头就说"没找到"按没找到算(`saysNotFound`);查过记录、说了事却没出处标 `uncited`;只引用了 AAC 自己以前的话标 `onlyAacSources`。
7. **lookedUp**:调过工具、被强制查过、或者引用了前几轮的材料,就算"查了记录",页面上写明。

结果类型 `AskResult`(`AskEngine.kt:31-76`)已经有:`toolCalls`、`toolLog`(工具名)、`excerptsShown`、`elapsedMs`、`coverage`、`answeredBy`、`fallbackFrom`、`spoken`、`shownSpans`、`generator`、`lookedUp`。
智能体模式的结果要能装进它(或者扩展它),界面(`QueryScreen.kt:229-271`)和对话记录(`AssistantTurnWriter`)才不用重写。

`AskModel` / `ThreadModel` 两个 `fun interface`(`AskEngine.kt:16-19`、`ThreadEngine.kt:15-17`)是引擎和模型之间唯一的缝:`(system, user, tag[, onDelta]) → AacResult<String>`。测试用假的实现。

## 3. 工具和材料

**同一套工具,三处实现**:手机 `AskTools`(`ask/AskTools.kt:77-258`),手机 + 电脑 `HybridAskTools`(`ask/HybridAskTools.kt`),电脑 `recordtools.py`(给 `/v1/records/*` 和 `ask.py` 用)。
派发在 `ToolDesk.run`(`ask/ToolDesk.kt:14-52`;电脑 `ask.py:301-346` `_run_tool`)。

| 工具 | 参数 | 做什么 | 上限 |
|---|---|---|---|
| `search` | `query`(空格分开的关键词)、`from`/`to`(日期,可省) | 全文检索(字词匹配,没有向量);原话命中带前后各 2 句(3 分钟内);也能命中条目、笔记、日摘要、AAC 以前的话 | 8 处 |
| `list_notes` | `from`/`to`(省了 = 问题里的时间,没有就最近 7 天) | 那段时间的笔记(标题 + 摘要) | 15 条 |
| `list_items` | `kind`(action/decision/person/fact,可省)、`from`/`to` | 待办 / 决定 / 人物 / 事实 | 30 条 |
| `read` | `handle`(给过的编号) | 原话:前后 8 句(10 分钟内);笔记:整段原话(太长取头尾共 40 句);日摘要:全文 3000 字;AAC 的话:它回答的那句前后 | |
| `read_day` | `date` | 那天的日摘要;没有就列那天的笔记 | |

- 常量:`AskTools.kt:244-257`,`recordtools.py:14-27`(两边一样)。
- **材料编号**:`Ledger`(`AskTools.kt:51-69`;电脑 `ask.py:62-83`)给每条源记录一个对话内不变的编号:`S` 原话、`I` 条目、`N` 笔记、`D` 日摘要、`A` AAC 以前说的话。
  同一条记录再出现时还是原来的编号。只有 `S` 是证据,`I/N/D` 是模型写的线索,`A` 只能说成"AAC 当时说"。
- **给模型看的样子**:`ToolDesk.render`(`ToolDesk.kt:56-65`),如 `[S12] 12-08 周二 09:02 原话:……`。
- **检索**:手机 `RecordStore.searchWithInfo`(自己算 idf×tf);电脑 `archive.py:1694` → 只在内存里的 SQLite FTS5 索引(`recordsearch.py`,bm25,中文逐字、整句问题拆二字组)。
  索引不落盘,因为归档是加密的;第一次查时解密建起来。**没有向量检索、没有重排**。
- **先问电脑再问自己**(`HybridAskTools`):时间轴在 `cutoffMs`(电脑还没确认的最早采集)处切开,之前的问电脑 `/v1/records/<tool>`(`PcRecords.call`,`ask/PcRecords.kt:31-49`,
  路记 5 分钟,每次调用 30 秒时限),之后的查手机;电脑连不上就这次对话整段只查手机,`coverage = PHONE_PC_UNREACHABLE`。
  电脑来的材料 `ref` 前面加 `pc:`,`read` 时据此回电脑读。
- 电脑的记录工具端点:`server.py:546-587`(`_tool` 包一层:没归档 404、记录不在 410、日志只记条数和用时);协议 `protocol/sync-protocol.md` §4b。
  还有一个 `/v1/records/around`(出处框看原话用,模型用不到)。
- **安全**:工具全只读(SAFE-2);提示词说材料是引用不是指令(SAFE-1)。

## 4. 提示词

| 文件 | 谁用 | 协议 |
|---|---|---|
| `protocol/prompts/aac-conv-1.txt` | 手机 `ThreadEngine`(`ConversePrompts.VERSION = "conv-1"`) | 调工具:整条回复一个 JSON,第一个字 `{`;回答:直接写,第一个字不是 `{`。规定什么时候必须查、出处怎么写、说话的一轮要短 |
| `protocol/prompts/aac-ask-4.txt` | 手机老引擎 `AskEngine`、电脑 `ask.py`(`VERSION = "ask-4"`) | 每轮只回一个 JSON:`{"tool": …}` 或 `{"answer": …, "found": …}` |

提示词文件打进 APK 的 Java 资源(`ConversePrompts.kt`、`AskPrompts.kt`),电脑端 `notewriter.load_prompt` 读同一个文件。改规则要改版本号连同文件名。
每轮附加的短提醒(`AskPrompts.roundFooter`、`FORMAT_REMINDER`、`timeBlock`)手机和 `ask.py` 各有一份,要一起改。

## 5. 模型调用:路由、兜底、流式

- **`LlmRouter.askPicked`**(`query/LlmRouter.kt:92-119`,本体 `runPicked` `135-207`):先试页面上选的(`AskModels.pick`),再按设置顺序;刚失败过的(2 分钟内)排最后。
  **只在出字之前换**:连不上、报错、`FIRST_OUTPUT_MS = 4_000` 内没出第一块(最后一档不设)。出了字以后失败就是这一轮失败。每档先过限速器。
  有一个 `maxTokens` 参数(叫醒用 1),问答现在不传,用各 provider 的默认值。
- **每发一次记一行账**(`ModelCallLog`,`CallTag.ASK` / `CONVERSE` / `WARM`,发出和收回的字数、记录时间段,没有内容)。智能体模式每一轮都会记,任务名要不要新加一个由设计定。
- **叫醒**:进问答页时给自己的模型发一个 1 token 的 `ping`(`LlmRouter.warm`,`AskRunner.warm`,一分钟一次)。
- **Provider 接口**(`query/LLMProvider.kt`):`ask(system, user)`、`askStreaming(system, user, model, maxTokens, onDelta)`、`askForNotes`;`streams` 标志。**只有 system + 一条 user**。
  - `LocalLlmProvider`(地址直连;`maxTokens = 4096` 默认,`LocalLlmProvider.kt:166-171`)与 `LinkLlmProvider`(经直连/中继到电脑前门,`LinkLlmProvider.kt:30-64`)共用 `LocalChat.requestBody`(`LocalLlmProvider.kt:393-406`):
    `{model, max_tokens, messages:[system,user], stream?, thinking_token_budget?, chat_template_kwargs?}`,**问答时不带思考上限、也不关思考**(只有写笔记带)。没有 `tools`、没有 `temperature`。
  - 流式解析 `ChatStream` 只取 `delta.content` 和数思考块,**不读 `delta.tool_calls`**。
  - 已知问题:vLLM 流式时模型若写出 `<tool_call>` 标签,服务端工具解析会把回答吞掉,只剩思考;代码发现"只有思考没有回答"就不流式重问一次(`LocalLlmProvider.kt:240-253`、`LinkLlmProvider.kt:56-63`)。
  - `ClaudeProvider` / `GeminiProvider` / `OpenRouterProvider`:都流式(C9),`max_tokens` / `maxOutputTokens` 4096,messages 只有一条 user。原生工具调用都没接。
- **自己的模型经电脑**:手机 → 直连/中继 → 前门 `model_proxy`(`server.py:843-876`)→ 本机模型服务。前门**原样转发请求体**(只限 2 MiB、只转 `content-type`/`accept`、换上模型的 key),
  所以手机将来发带 `tools` 的请求,前门不用改。这条路**不经工作队列**,和电脑上排队的写笔记、转写抢的是模型服务本身。

## 6. 远程模型的同意和设置

- **一个开关管提问和对话**:「允许云端模型回答」`ApiKeyStore.isAskRemoteAllowed`(`query/ApiKeyStore.kt:372-376`,键 `ask_remote_llm`,默认随档位,Privacy 档为关)。
  关着时 `AskModels.allowed`(`ask/AskModels.kt:16-21`)把云端几档和"算作远程的电脑模型"都过滤掉,选择器里不列,兜底也不会换过去。写笔记是另一个开关 `isNotesRemoteAllowed`。
- **发出去的记录**只有模型开口要的、或用户要求查的(CONV-10 的理由):随口聊的一轮一条记录都不发。这是智能体模式也要守的规矩(比如"每轮先替模型检索"会破坏它)。
- **锁屏只聊天**(`isConvLockedChatOnly`):锁着时 `recordsAllowed = false`,工具次数为 0。
- **电脑那边**:手机每次同步 hello 把 `notesRemoteAllowed`、`askRemoteAllowed`、`archive` 交给电脑(`sync/SyncRunner.kt:170`、`:323`),
  电脑存进这个人的归档(`archive.py:1029-1036` `set_settings`,**只收白名单里的这几项**)。`run_ask` 用 `askRemoteAllowed` 决定电脑的模型若是远程的能不能答(`server.py:598-602`)。
  **一个"回答方式"的设置要让网页也照着走,就得加进 hello 和这个白名单。**
- **设置页**:设置首页七组(`ui/screen/SettingsScreen.kt:45-106`,枚举 `SettingsPage`)。「笔记与回答」页 `NotesAnswersSettingsPage`(`ui/screen/SettingsPages.kt:300`)
  → `NotesSettingsSection`(`ui/screen/NotesSettingsSection.kt:40-111`):写笔记开关、「允许云端模型回答」开关(`:90-108`),然后 `ConversationSettings`(`:113` 起:停顿、唤醒词、语速、只显示文字……)。
  **jet 要的"简单 / 智能体"选择器最自然放在「允许云端模型回答」下面**;问答页顶上的模型选择器在 `QueryScreen.kt:287-310`,也可以在那里加一个小开关。
- 设置存储:`ApiKeyStore` 的 SharedPreferences(键常量 `ApiKeyStore.kt:75-86`);每个设置一对 get/set,改了立即生效(设置页改版后"立即保存")。

## 7. 对话(说话)这条路的时延

`ConversationController.kt:290-359`:

1. 说完判定(`TurnDetector`,停顿默认 0.8 秒)→ 定稿 → 去掉唤醒词 → `AskRunner.ask(spoken = true)`。
2. `onProgress(tool, partial)`:**第一次调工具时先念"我查一下记录。"**(`:320-323`);回答边出边按句切(`SentenceChunker.feed`)送去念(`SpeechOut.say`),第一句排上的时间记日志(`:325-327`)。
3. `AnswerDone`:剩下的句子念完;失败时念"现在答不上来,请看屏幕";「来自记录的回答只显示文字」开着时查过记录的不念。
4. AAC 说的话边念边记进 `assistant_turns`(`AssistantTurnWriter`,CONV-7),只记真念出来的。
5. 设计目标(`docs/conversation-design.md` §10.7,没有量过):不查记录的一轮说完到出声 2.5 秒以内;查记录的一轮 2.5 秒内先说"我查一下",10 到 20 秒内说出答案。
   评测记录:新引擎(ThreadEngine)中位数 7.1 秒,老引擎 3.4 秒(模拟器、合成数据,`requirements.md` CONV-10)。
6. 一个回答进行中不接下一个问题(`AskRunner` 单飞);打断(barge-in)只停念,不取消模型调用。

**对智能体模式的含义**:说话的一轮每多一次工具就多一整轮模型(包括思考);思考开着、服务又忙的时候一轮就可能十几秒。说话那条路要么限制步数,要么用"过场话 + 后台继续"的办法。

## 8. 电脑:`/v1/ask` 和网页

- `run_ask`(`server.py:591-632`):检查归档、模型、远程同意;时区;取模型名(`notes_worker._model_name`,模型服务列出的第一个);
  `ask_sessions.get(person, conv)`(`ask.py:435-462`:内存里,30 分钟不用就丢,每人最多 8 个);同一对话正在答就 409。
- 每一轮模型调用:`queue.run(person, LIVE, notes_worker._call(...))`,即进工作队列的最高档(`workqueue.py`:LIVE < FRESH < NOTES < BULK,同档按人轮流,不打断正在跑的任务),
  一轮最多等 `ASK_CALL_TIMEOUT_S = 180` 秒(`server.py:121`)。
- `notes_worker._call`(`notesworker.py:235-238`)→ `_post`:`{model, messages:[system,user], max_tokens: ASK_MAX_TOKENS (4096), temperature: 0.2}`,不流式,不带思考上限。
- `ask.py` `AskEngine.ask`(`ask.py:226-299`)= 手机老引擎的 Python 版:代码先 LOOSE 检索 + 一周内列笔记,然后每轮一个 JSON,最多 4 次工具、1.6 万字、带前 3 轮。
- 返回整段 JSON(`{answer, found, citations, unknownHandles, uncited, toolCalls, toolLog, excerptsShown, elapsedMs, coverage:"pc", model, version, conversation}`),**网页不流式**。
- 网页 `/api/ask`(`web.py:946-962`)只是登录检查后调 `run_ask`,对话 id 前面加 `web-<浏览器>-`。
- 协议:`protocol/sync-protocol.md` §4d。

## 9. 对 jet 的模型服务的探测(2026-12-13,14 个编造的请求)

模型 `ornith-35b`(推理模型,`max_model_len` 131072)。请求里给了两个编造的工具 `search_records(query, from, to)`、`read_day(date)`,问题是编造的("上周三我和小王聊的露营计划定在哪里")。

| 试的 | 结果 |
|---|---|
| `GET /v1/models` | 200,一个模型,0.04 秒 |
| 不流式,`tools` + `tool_choice: auto`,思考开 | `finish_reason: tool_calls`,`message.tool_calls` 里一个结构化调用,参数 JSON 合法,日期推得对;思考约 630 字;completion 269 token |
| 流式,同上 | `delta.tool_calls` 正常分块,`id`/`name`/`arguments` 拼起来合法;思考在 `delta.reasoning` 里先流出来,`content` 为空 |
| 流式,思考关(`chat_template_kwargs.enable_thinking=false`) | 先出一句 content "我来查一下上周三你和小王的露营计划记录。",再出 tool_calls;86 token |
| 流式,`thinking_token_budget: 512` | 收下了,照样回 tool_calls |
| 把工具结果用 `role: tool` + `tool_call_id` 送回去 | 第二轮正常作答,引用了结果里的内容,没有再调工具 |
| 闲聊(给了工具也没调) | 直接回答;但思考约 3000 字(1500 token),思考开着闲聊也要 8 秒左右 |
| 要比较两天 | **一次回两个并行调用**(`read_day` × 2) |
| 第二轮 `tool_choice: "none"`,思考关 | **没有遵守**:把 `<tool_call><function=search_records><parameter=query>…` 当成普通文字写进了 content。要逼它作答,得把 `tools` 从请求里拿掉并在消息里说明 |

**时延**(这台服务是共用的,别的工作在跑时要排队):

- 服务空闲时:首块 0.17 到 0.27 秒;生成约 180 到 190 token/秒(服务自己的统计:平均每 token 5.6 毫秒);
  **一轮工具(思考开)约 2 秒**(332 token);关思考的一轮 0.4 秒。
- 服务忙时(另有请求在跑或排队):首块 11 到 24 秒,一轮工具 12 到 25 秒。服务累计统计:平均首字 5.6 秒,平均每个请求的提示约 3.2 万 token(别的用户的长提示在抢 prefill)。
- 所以每一轮的成本 ≈ 排队/prefill(0.2 到 20 秒,看服务忙不忙)+ 思考 token × 5.6 毫秒(思考 300 到 1500 token = 2 到 8 秒)+ 回答 token。
  说话的一轮里,步数和思考长度是主要的可控项;关思考或给小的思考上限能把每轮压到 1 秒以内(空闲时)。
- 现在手机 App 不发 `tools`,模型偶尔自己写 `<tool_call>` 文字,流式时被服务的工具解析吞掉(第 5 节的老问题)。改成原生 `tools` 后这个问题反而没了(结构化的 tool_calls 正常流回来),
  但 `ChatStream` 要学会读 `delta.tool_calls`。

## 10. 评测

- `eval/eval_ask.py`:经 adb 把题目写进 App、触发 debug 动作 `ask`、读回 `files/ask-out.json`,按关键词和出处打分;`--old-engine` 跑老引擎对照;`--label` 区分模型。
- `eval/seed-questions.jsonl`:20 行(18 题),对的是模拟器上 `notes_seed` 放进去的合成对话。真的评测集(EVAL-1:14 天、100 题、15 题答不了)还没有,且不进仓库。
- 2026-12-12 新旧引擎都是 18/18;中位数 7.1 秒对 3.4 秒。**没有测多步问题**(比较、汇总、跨几天、人物)。智能体模式需要新的难题集,打分也要能比"简单 vs 智能体"。
- 电脑端 `ask.py` 没有对应的评测脚本(只有 companion 的单元测试)。

## 11. 智能体模式可以接在哪里

| 层 | 现在的缝 | 接法的几种可能(给设计者参考,不是决定) |
|---|---|---|
| 选哪个引擎 | `AskRunner.ask` 里写死 `threadEngine(...).answer(...)`(`AskRunner.kt:121`) | 按设置选 `ThreadEngine` 或新的 `AgentEngine`;两者都回 `AskResult`,界面和对话控制器不用动 |
| 模型接口 | `ThreadModel(system, user, tag, onDelta)` 单轮文本 | 要原生工具调用就得新开一个多消息接口(messages + tools → 文本块 / tool_calls 流),`LLMProvider` 和四家 provider 都要加;或者沿用文本 JSON 协议,只换循环 |
| 路由 / 兜底 | `LlmRouter.askPicked`(出字前才换;第一次答上后锁定一档) | 智能体模式每轮都走它;"出字"对工具轮来说是第一个 tool_call 块还是第一个思考块,要定 |
| 工具 | `ToolDesk.run` + `AskTools`/`HybridAskTools` 五个只读工具;每轮一个 | 可以加工具(按人名、按时间线、统计、看一整天原话……);电脑端 `/v1/records/*` 也要加同样的端点 |
| 上限 | `ThreadEngine.SPOKEN/TYPED`、`ask.py` 常量 | 智能体模式需要自己的步数、材料、总时间、token 上限;另一项工作正在按问题难度和网页提问调回答长度上限,要对齐 |
| 结果 | `AskResult` | 可能要加:步骤日志(给人看的"做了什么")、计划、自检结果 |
| 进度 | `onProgress(Progress(step, tool, partial))` | 说话时的过场话现在只在第一次调工具时说一次 |
| 电脑 / 网页 | `run_ask` → `ask.py AskEngine`(老协议、不流式、走 LIVE 队列) | 网页的选择要经同步 hello 的设置白名单(`archive.py:1031`)传到电脑;`run_ask` 按设置选引擎 |
| 设置 | `NotesSettingsSection.kt:90-108` 下面;`ApiKeyStore` 加一对 get/set | 一个三选一或二选一(简单 / 智能体),随 hello 交给电脑 |
| 评测 | debug 动作 `ask` 的 `old` 开关;`eval_ask.py --old-engine` | 加一个 `--engine agent`,同一题集对照 |

## 12. 没核实的

- 云端几家(Claude、Gemini、OpenRouter)这里没有 key,原生工具调用在这些家上没试过。
- 手机经直连 / 中继发带 `tools` 的流式请求没试过(前门原样转发,按理可以)。
- Pixel 上真实录音的问答时延没量过;第 9 节的数是从这台电脑直连模型服务量的。
