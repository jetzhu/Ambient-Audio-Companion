# 语音服务协议(前门 ↔ 语音节点;S4 做出来的不封这一半)

> 单一真相源:电脑上的前门(`companion/aac_companion/speech/`)和语音节点(`speech/aac_speech/`)照这一份实现。
> 两头共用的小包是 `speech/aac_speech_proto/`(帧、调度头、引擎键,只用标准库);装好的前门里它拷在 `aac_companion` 旁边。
> 设计和理由见 [`../docs/speech-service-design.md`](../docs/speech-service-design.md)(第 4–6 节;前门那头是 9.7)。
> 状态(2026-12-12):**只有本机节点、不封**(6.7)。封着的那一半(握手、作业钥匙、别的电脑上的节点)是 S1,未做,见末节。
> 手机不直接跟语音节点说话:手机 → 前门(`sync-protocol.md` `/v1/transcribe`)→ 节点。

## 1. 传输

- `http://127.0.0.1:<端口>`(默认 8790)。节点**只听回环**(字面上的 `127.0.0.1` / `::1`;`localhost` 也不认),启动时查,不对不启动。
- 前门只往字面回环地址、`http://`、写了端口的节点发不封的请求,每次发之前再核一遍(`nodes.py` `may_send_unsealed`)。
- 不封的请求三条都满足节点才收:这台电脑是**本机登记**的(`local`)、节点只听回环、节点设置里 `allow_unsealed = true`。
  少一条答 `403 unsealed_not_allowed`;请求没带 `X-AAC-Seal: none` 答 `501 sealing_unavailable`。

## 2. 登记(本机节点码)和认领

- 节点上 `aac-speech enrol --local` 写一个本机节点码到 `data/local-enrol.code`(0600,15 分钟内有效),只印文件的路径:
  `aacspeech1.` + base64url(JSON),JSON 是
  `{ "u": ["http://127.0.0.1:8790"], "k": "<32 字节 base64url 的钥匙>", "f": null, "c": "<节点实例 id>", "n": "<名字>", "local": true, "claimBy": <毫秒> }`。
  - `n` 是节点给**这台电脑**起的名字(登记记录的名字),不是节点自己的名字;节点自己的名字从 `/v1/capabilities` 的 `service.name` 读。
  - `f` 是证书指纹,不封时没有(`null`)。**节点码就是钥匙**,不进日志、不印。
- 电脑上 `aac speech nodes add-local [--code-file <路径>]`:读码(文件必须是普通文件、只有自己能读),
  用钥匙推出的 token 请求一次 `GET /v1/capabilities` —— **节点把第一次认得出的请求当成认领**(不封的这一版没有握手);
  核对 `service.id` 等于码里的 `c`、`seal.unsealed` 为真,才把记录写进 `data/speech-nodes.sealed`(用归档主钥匙封,0600),再删掉码文件。
  过了 `claimBy` 还没认领的记录,节点不认。
- 钥匙推出(HKDF-SHA256,salt `p2plink-proto/v1`,和同步协议同一套):
  - token = `base64url(HKDF(钥匙, "speech/http-token"))`,不带填充。**和手机的设备 token 标签不同**(那个是 `http/token`)。
  - 这台电脑在节点上的编号(`client_id`)也从钥匙推出;日志里只写它的前 8 位。
- 去掉:电脑上 `aac speech nodes remove <名字>` 只删电脑这边的记录。节点上还没有"作废某台电脑"的命令,要作废就在节点上重新登记。

## 3. 帧

请求体和结果都是帧(`Content-Type: application/aac-frames`):

```
帧 = kind(1) | flags(1) | len(4,大端) | 负载(len 字节)
kind:0x01 调度头(JSON)  0x02 音频(PCM)  0x04 内容(JSON)  0x05 管理指令(JSON)  0x11 结果(JSON)
flags:第 0 位 = 这个方向的最后一帧;第 1 位 = 明文(FLAG_PLAIN)
```

- 不封的请求里每一帧都必须标明文;封着的请求里出现明文帧、不封的请求里出现没标明文的帧,都是 `400 bad_frame`。
- 一帧最多 1 MiB;**先看 len 再分配**;少了"最后一帧"标记 = 被截断,整个不收。
- 转写作业的顺序:调度头 → (内容)→ 音频(可以多帧)。调度头里**没有内容**,只有档、引擎、几段各多长:
  ```json
  { "task": "asr", "priority": "live", "engine": "<引擎键>", "timestamps": "none",
    "audio": { "codec": "pcm_s16le", "rate": 16000, "channels": 1 },
    "items": [ { "n": 0, "ms": 30000, "bytes": 960000 }, … ], "drop": [] }
  ```
  内容帧:`{ "lang": "auto" | "zh" | … }`(以后放热词)。音频是各段 PCM 首尾相接。
- 每段最长 `maxItemSec`(30 秒);一个作业的音频最多 `maxJobBytes`(8 MiB)。前门按引擎的 `maxItemSec` 和 `limits.maxItemSec` 里小的那个(最多 30 秒)
  在声音最小的地方切开。

## 4. 端点(除 `/health` 外都要 `Authorization: Bearer <token>`)

### `GET /health`
`200 → { "ok": true, "proto": 1 }`

### `GET /v1/capabilities`
```json
{ "proto": 1, "features": ["asr.batch", "asr.now", "bench"],
  "service": { "id": "<实例 id>", "name": "<节点名>", "version": "0.1.0", "os": "linux" },
  "limits": { "maxInflight": …, "maxLive": 4, "maxItemSec": 30, "maxJobBytes": 8388608, … },
  "seal": { "required": false, "available": false, "unsealed": true, "spool": false },
  "asr": [ { "id": "sensevoice-small", "key": "sensevoice-small@c71f0ce00bec+int8+cc08", "family": "onnx",
             "langs": ["zh", "en", "yue", "ja", "ko"], "selfTest": "ok", "diskClean": "verified" | "unverified",
             "test": false, "loaded": true, "available": true, "speed": { "rtf": …, "workRtf": … } | null } ],
  "tts": [] }
```
- `asr` 只列自测过的引擎。`diskClean` 从节点**启动时**读的 `selftest.json` 来:跑过 `selftest --canary` 要重启节点才算数。
- 前门只用:`selfTest` 是 `ok`、`diskClean` 是 `verified`、`test` 为假(`AAC_COMPANION_SPEECH_TEST=1` 时才许占位引擎)的引擎。
- `available` 只说主工作进程闲不闲;前门不拿它排除引擎(`live` 有自己的工作进程)。

### `GET /v1/status`
队列、在跑的、`paused`(比如 `bulk` 因为用电池停了)、每个引擎和工作进程的情况。没有内容。

### `POST /v1/asr/jobs?wait=<秒>`  头:`X-AAC-Seal: none`、`X-AAC-Job: <32 位 hex>`
- `X-AAC-Job` 是电脑随机出的作业编号,也是幂等键:同一个编号原样重发 = 同一个作业;同一个编号、不一样的请求体 = `409 job_conflict`。
- `wait` 最多 60 秒:等到有结局就直接回结果帧(`200`,`application/aac-frames`);没等到回 `202 { "job", "state": "queued" | "running", … }`。
- 前门的请求一律 `priority: "live"`(有人在等;节点用电池时会停 `fresh` / `bulk`)。

### `GET /v1/asr/jobs/<编号>?wait=<秒>`
长轮询,回法同上。作业失败、被取消、过期:`200 { "job", "state": "failed" | "cancelled" | "expired", "error": "<代码>" }`(JSON,不是帧)。

### 结果帧(kind 0x11,带"最后"标记)
```json
{ "engine": "<引擎键>", "device": "cpu",
  "items": [ { "n": 0, "text": "…", "lang": "en", "segments": [], "nbest": null, "speaker": null, "error": null } ],
  "timing": { "queuedMs": 0, "inferMs": 994, "audioMs": 11000, "cryptoMs": 0 } }
```
- 占位引擎的每段带 `"stub": true`,整个结果带 `"test": true`;前门没开测试时把这样的结果当错误。
- 前门核对:引擎键对得上、每个 `n` 都在且只出现一次、字数不超过"每秒 60 字 + 200"、`lang` 像样;任何一段有 `error` → 整个当 `engine_error`。
- 读完结果前门马上发 `cancel` 这个编号:节点**立刻丢掉存着的结果**(否则要等 `resultTtlS`)。

### `POST /v1/control`  头同上,请求体是一帧管理指令
- `{ "op": "cancel", "jobs": ["<编号>", …] }` / `{ "op": "cancel", "all": true }` → `{ "ok": true, "cancelled": <n> }`。
  前门每次启动后第一次看到节点时发一次 `cancel all`(上一次前门留下的作业作废)。
- `{ "op": "warm", "engine": "<引擎键>", "holdS": 600 }`:先载入引擎。
- `{ "op": "bench", "engine": "<引擎键>", "seconds": 20, "sample": "public" }` → `{ "bench": "<id>" }`;同时只量一个(`429 busy`)。

### `GET /v1/bench/<id>`
`{ "state": "running" | "done" | "failed", "result": { "rtf", "xRealtime", "audioSec", "loadS", "peakRssMb", … } }`

## 5. 引擎键

`<引擎 id>@<模型版本>+<精度>+<解码设置散列>`,比如 `sensevoice-small@c71f0ce00bec+int8+cc08`:
模型版本 = 主模型文件 sha256 的前 12 位(或 `none`),散列是 4 位 hex。正则 `^[A-Za-z0-9_.\-]+@([0-9a-f]{12}|none)\+[a-z0-9]+\+[0-9a-f]{4}$`。
前门把它原样放进 `/v1/transcribe` 应答的 `engineKey`。

## 6. 错误

错误体 `{ "error": "<代码>", "detail": "<可选>" }`:

| 状态 | 代码 | 意思 |
|---|---|---|
| 400 | `bad_frame` / `bad_request` | 帧不对、被截断;调度头或参数不对 |
| 401 | `unauthorized` | token 认不出(没登记、过了 `claimBy` 没认领、被重新登记) |
| 403 | `unsealed_not_allowed` | 不满足不封的三条 |
| 404 | `unknown_job` / `not_found` | 没有这个作业 / 路径 |
| 409 | `job_conflict` | 同一个编号来了不一样的请求体 |
| 410 | `job_gone` | 这个编号已经用过(取消了、指令编号) |
| 413 | `too_large` | 超过 `maxJobBytes` 或一段超过 `maxItemSec` |
| 422 | `unknown_engine` / `unsupported` | 没有这个引擎键 / 不支持的任务或选项 |
| 429 | `busy` | 满了(带 `Retry-After`) |
| 501 | `sealing_unavailable` | 封着的请求(S1 之前) |
| 503 | `engine_unavailable` | 引擎在、但现在用不了 |

作业本身的失败在状态里:`engine_error`、`timeout`、`cancelled`、`expired`、`decode`。
前门把这些翻成手机看到的 `503 engine_unavailable` 的 `reason`(`sync-protocol.md` `/v1/transcribe`)。

## 7. 封着的那一半(S1,未做)

别的电脑上的节点、局域网上的节点都要封:握手(`/v1/session`、`/v1/session/confirm`,现在答 `501 sealing_unavailable`)、
每个作业一把钥匙(帧 kind 0x00)、AES-256-GCM 的帧、节点码里的证书指纹 `f`。前门的 `aac speech nodes set <名字> --seal on` 在 S1 之前不收。
见设计第 4–5 节。
