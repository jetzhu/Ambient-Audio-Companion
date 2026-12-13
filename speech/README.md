# aac-speech:语音服务(本机节点,第一版)

设计在 [`../docs/speech-service-design.md`](../docs/speech-service-design.md)。这一版是第 16 节的 S2 加 S3 的一部分(第 20 节复 2、复 3):
**只听回环、只收不封的请求**。引擎:**一个模型一个本机服务**(一类工作进程一个进程),这台电脑配的是
SenseVoice-Small(手机当场要字,live)和 FireRedASR2-AED(电脑重转归档,只有 main)。别的模型(X-ASR、Qwen3-ASR、
Paraformer、Fun-ASR-Nano、Whisper,以及要显卡的)在引擎目录里,换一台硬件的人按自己的机器挑(见下面"引擎")。
握手和封(S1)、电脑那一头(S4)、归档重转(S5)、远程节点、合成都还没有。

| 目录 | 是什么 |
|---|---|
| `aac_speech/` | 管事的进程:HTTP 接口(aiohttp)、认人、内存里的队列和三档、派活、看着工作进程、自测、量速度、命令;`installer.py` 是 install.sh 的帮手 |
| `aac_speech_worker/` | 工作进程(一类一个进程):`engines/stub.py`(测试用,不是转写)、`engines/sherpa_onnx.py`(SenseVoice、FireRed、X-ASR、Qwen3-ASR、Paraformer、Fun-ASR-Nano)、`engines/faster_whisper.py`(Whisper);`engines/split.py`(太长的一段在静处切开)、`engines/textfix.py`(出字以后的整理,比如 FireRed 的大小写) |
| `aac_speech_proto/` | 两头共用、不用密码学库的那几样:帧(含不封的那种)、HKDF、引擎键、调度头、管道消息;`catalog.json` + `catalog.py` 是引擎目录 |
| `requirements/` | 一个文件一个虚拟环境:`supervisor.txt`、`onnx-cpu.txt`、`onnx-cuda.txt`(显卡,没在这台电脑上装过)、`ct2-cpu.txt`(faster-whisper)(`dev.txt` 跑测试用) |
| `models.lock` | 模型文件的大小和 SHA-256;引擎键里的模型版本取自这里 |
| `speech.toml.example` | 设置的样子(这台电脑的写法);install.sh 从它生成装好以后的 `speech.toml` |
| `install.sh`、`aac-speech.service` | 装成用户服务:版本目录、自测过了才换、退回、卸掉(12.2、12.5) |

## 装(本机节点,用户服务,不要 sudo)

```
bash speech/install.sh install --user --local \
     --model-src /home/eavision/Projects/AAC/asr-bench/models/sensevoice \
     --model-src fireredasr2-aed-int8=/home/eavision/Projects/AAC/asr-bench/models/fire-red-asr2-int8/sherpa-onnx-fire-red-asr2-zh_en-int8-2026-02-26
# 光写目录的给别的所有项(这里是 SenseVoice);名字=目录 的只给那一项
~/srv/aac-speech/bin/aac-speech enrol --local                                  # 本机登记;只印钥匙文件的路径
systemctl --user daemon-reload && systemctl --user enable --now aac-speech     # 要常驻时;或者 install 时加 --start
```

- 默认装到 `~/srv/aac-speech/`(`--prefix` 换地方),监听 `127.0.0.1:8790`(`--listen 127.0.0.1:端口` 换端口;只许回环)。
- **模型不下载**:从 `--model-src` 拷进 `models/<清单里的名字>/<清单里这一项的散列前 12 位>/`,每个文件按 `models.lock` 核 SHA-256,
  对不上就不装。已经在、对得上的不再拷。按散列分开放,升级换模型不碰现用那一版的文件。
  `--model-src` 可以给好几次:`名字=目录`(名字是 models.lock 里的那一项或者引擎名)只给那一项,光写目录的给别的所有项(只许一个)。
  只拷 `speech.toml` 里真配了的引擎用的那几项;清单里文件名带 `/` 的(Qwen 的 `tokenizer/vocab.json`)拷进子目录。
  清单里还没有散列的那几项(`provenance = "unverified"`,没下载过的:Paraformer、Fun-ASR-Nano、Qwen 0.6B)不装,先补散列。
- 虚拟环境只建用得着的:`supervisor`(管事的进程),加上 `speech.toml` 里真配了的**每套依赖一个**(工作进程的 `runtime` 加设备:
  `onnx`、`ct2`、`onnx-cuda`);`onnx` 和 `onnx-fire` 两类都是 runtime onnx,共用 `venvs/onnx`。只装轮子(`--only-binary`),
  有 `uv` 用 `uv`,没有用 `python -m venv` + `pip`。依赖文件开头的 `# aac: require-hashes` 让它们加 `--require-hashes`:
  `onnx-cuda.txt` 里 sherpa-onnx 的 CUDA 轮子(不在 PyPI 上)按 Hugging Face 上的直接地址 + SHA-256 装,别的包也钉死版本和散列
  (不再把 k2-fsa 的页当成整个安装的包源)。
  Python 要 3.12 以上(`--python` 指一个)。
- 装完、换过去之前,在新版本里跑一遍金丝雀自测(`selftest --canary`:在临时目录里起一个一次性的节点,含 kill -9,搜盘上有没有内容)。
  **没过就不换**;配了的引擎没装上也算没过。要显卡的引擎因为没有那块卡(`no_gpu`)或者显存不够(`vram_short`:升级时常驻的节点
  还占着同一个模型的显存)没装上的,记成**没查**(报告里 `notChecked`,`diskClean: not_checked`),不挡安装和升级,它在
  `data/selftest.json` 里原来的记录不动;服务停着时跑一遍 `aac-speech selftest --canary` 补上。要它也算数:`selftest --require-gpu`。
- 自测过了,把那一刻的 `speech.toml` 存成 `releases/<版本>/speech.toml.used`(0600),退回时用。
- `--no-systemd`:不写、不碰任何 systemd 单元(测试装法)。不带它时只**写** `~/.config/systemd/user/aac-speech.service`,
  加 `--start` 才 `enable --now`。用户服务在没登录时也跑要 `loginctl enable-linger`(前门开过就不用再开);脚本不替你开。

装好的目录:

```
~/srv/aac-speech/
  releases/<版本>/        code/、venvs/supervisor、venvs/onnx、bin/aac-speech、RELEASE(自测过了才有)、selftest.json、
                          speech.toml.used(这一版自测过的设置)
  current  -> releases/…  现用的;previous -> 上一版
  bin/aac-speech          命令的入口(转到 current)
  data/                   clients.json(是钥匙)、instance.json、selftest.json、bench/      0700
  models/                 sensevoice-small-int8/c71f0ce00bec/、fireredasr2-aed-int8/…/(每一版按自己的清单找)   0700
  samples/jfk.wav         公开样本(量速度、自测)
  speech.toml             设置,第一次装时生成,以后不动                                    0600
```

版本号是 `__version__` 加代码的散列(`0.1.0+a2bcd781d1`);同一份代码再装是同一个目录,改了一行就是新版本。

## 升级、退回、看、卸掉

```
bash speech/install.sh upgrade   [--model-src DIR]    # 新版本装进新目录,自测过了才把 current 指过去;单元在跑就 restart
bash speech/install.sh rollback [--restore-config]    # 上一版读得懂 speech.toml、模型对得上清单,才把 current 和 previous 对换;
                                                      # 再 rollback 一次就回来
bash speech/install.sh status                         # 现用、上一版、各版本、权限、模型核对、单元、在不在跑
bash speech/install.sh uninstall                      # 删代码和虚拟环境;留 data/、models/、speech.toml
bash speech/install.sh uninstall --purge              # 整个目录都删
```

- 都可以加 `--prefix DIR`、`--no-systemd`。同一个目录同时只许一个 install.sh 在改(`flock`)。
- 升级时模型清单变了、或者新配了引擎,要再给 `--model-src`。旧版本留 3 个(现用的、上一版、再一个),多的删掉;留下的版本都不用的模型子目录一起删。
- 不用 systemd、自己起的服务,升级和退回以后要自己重起才用上新的那一版(脚本会提示 pid,不会去杀它)。
- **`speech.toml` 所有版本共用**,旧版本不认新版本的设置(比如 `[workers.onnx-fire]` 的 `runtime`、`live`、`recycle_rss_mb`,
  引擎的 `files`、`vram_estimate_mb`),读到就不启动。所以:
  - 给新版本加设置(比如照样例开 FireRed)再 `upgrade` 而自测**没过**时,current 不动,可现用的那一版读不懂改过的设置:
    脚本用现用那一版的代码读一遍,读不懂就说是哪几块,并给出换回去的命令(`cp …/releases/<现用>/speech.toml.used …/speech.toml`,
    改过的那份先留一份)。不换回去,服务下次重起(或开机)就起不来。
  - `rollback` 先用**上一版自己的代码**读一遍 `speech.toml`:读不懂就不退,说清楚是哪几块(`[workers.onnx-fire]`、
    `[engines.asr.fireredasr2-aed-int8]` 这种)。加 `--restore-config` 换回上一版自测过的那份(`speech.toml.used`;现在这份留成
    `speech.toml.before-rollback`),或者手动去掉那几块。这次改动以前装的版本没有 `speech.toml.used`,只能手动改。
  - 上一版的清单里没有的引擎(新版本才有的模型)只提一句:退回以后它不装,别的照常;不再拒绝退回。
- 服务还在跑时 `uninstall` 拒绝,先停掉。

## 节点上的命令

```
~/srv/aac-speech/bin/aac-speech serve                           # 跑服务(单元里就是这一条)
~/srv/aac-speech/bin/aac-speech status                          # 排着多少、引擎、工作进程(只有数字)
~/srv/aac-speech/bin/aac-speech enrol --local                   # 只印 data/local-enrol.code 的路径;15 分钟作废
~/srv/aac-speech/bin/aac-speech selftest --canary               # 金丝雀:临时目录里的一次性节点,结果进 data/selftest.json
                                                                # 要显卡的没卡、显存不够时记成没查;--require-gpu 才算没过
~/srv/aac-speech/bin/aac-speech bench --expect "ask not what your country can do"   # 连在跑的节点量速度;连不上就起一个一次性的
~/srv/aac-speech/bin/aac-speech bench --engine fireredasr2-aed-int8 --seconds 120   # 长段默认用公开样本拼(--long-sample synthetic 是合成的)
~/srv/aac-speech/bin/aac-speech models verify                   # 按 models.lock 把每个文件的散列算一遍
journalctl --user -u aac-speech                                 # 日志:只有编号、数量、用时,没有字和声音
```

## 引擎

**一个模型一个本机服务**:`speech.toml` 里每一类工作进程(`[workers.<类>]`)是一个进程,装一个(或几个同一套依赖的小)模型。

```
[workers.onnx-fire]
runtime = "onnx"          # 用哪套依赖(requirements/<runtime>-cpu.txt 或 -cuda.txt);不写 = 类名
live = false              # 不起只做 live 的常驻进程(大模型只装一份);它的 live 作业由 main 做
recycle_rss_mb = 3500     # 常驻内存涨过这个数,做完手上那一批就换一个新进程(状态里是 recycles,不算出错)
```

- **引擎目录** `aac_speech_proto/catalog.json`:每个引擎的编号(= speech.toml 里的名字 = 归档里的 `pc/<编号>`)、适配器、设备、
  精度、会改变输出的设置(和 speech.toml 里写的一样,所以引擎键一样)、发表过的对话错误率(一个出处)、在哪台机器上量过多快。
  `GET /v1/engines`(要钥匙)列出目录里每一个在这台节点上的样子:配了没有、`state`(ok、not_configured、needs_gpu、vram_short、
  model_missing、runtime_missing、not_in_models_lock)、为什么、模型和依赖在不在、`rtf`(排序用的实时率和出处:这台干活时量的 `work`、
  这台 bench 的 `bench`、目录里同型号 CPU 的 `catalog-same-cpu`、别的机器的 `catalog-other`)。只有编号和数,没有路径。
  `bench` 只认公开样本上量的(记录里 `sample: public`);合成的声音上量的只对 SenseVoice、X-ASR(transducer)、Paraformer 这种
  每一帧算一样多的算数,FireRed、Qwen、Whisper 在合成的声音上几乎不出字、量出来偏快,不拿来排序。
- **这台电脑**(i7-6600U,没有显卡,2 线程):SenseVoice(live,RTF 约 0.08)+ FireRedASR2-AED int8(重转,经过节点 RTF 约 0.75–0.85,
  常驻约 1.8 GB)。FireRed 的英文全是大写、不加标点,`decode.postprocess = "en-case-1"` 改成小写(进引擎键);以汉字为主的句子
  (按词比:一个汉字、一个英文词各算一个)里五个字母以内的照原样("用GPU跑" 不变);语言按字算。
- **别的 CPU 引擎**(sherpa-onnx):X-ASR 中英(`model_type = "transducer"`,很快)、Qwen3-ASR-1.7B 权重 q8(`qwen3_asr`,这台电脑上比实时慢)、
  Paraformer、Fun-ASR-Nano、Qwen3-ASR-0.6B(这三个只用假的 sherpa 测过,清单里还没有散列)。模型种类写在 `decode.model_type`;文件名
  跟默认的不一样就写 `files = { encoder = "…" }`(写了就进引擎键;名字要是清单里这一项的文件或子目录,不然不装、`file_not_in_lock`)。
  Whisper 用 `adapter = "faster_whisper"`、`runtime = "ct2"`。
- **要显卡的**:`device = "cuda:0"` 的引擎放进单独的一类(一类只用一种设备)。没有那块卡:那个引擎不起、`needs_gpu`,别的照常,
  **不悄悄退回 CPU**;显存不够(按 `vram_estimate_mb` 或目录里的估计 × 1.1):`vram_short`。要显卡的那几类一类一类地起。
  装的 sherpa-onnx 不是显卡版(版本不带 `+cuda`、旁边另装了 CPU 版的 sherpa-onnx-core、包里没有 onnxruntime 的 CUDA provider 库):
  `runtime_no_cuda`(state `runtime_missing`),也不退回 CPU。
  sherpa 的显卡版依赖是 `requirements/onnx-cuda.txt`(Linux x86_64、Python 3.12–3.14;没在这台电脑上装过);faster-whisper 的显卡依赖、PyTorch 的那几个(FireRed 原版、
  Qwen 原版)、用远处的语音接口(`openai_audio`)是下一轮的:目录里有、标 `built: false`,设置里写了读设置时就报"下一轮的"。

## 跑测试

```
python3.12 -m venv /tmp/…/venv-dev && /tmp/…/venv-dev/bin/pip install -r speech/requirements/dev.txt
cd speech && /tmp/…/venv-dev/bin/python -m pytest -q tests
```

SenseVoice 的集成测试要 `/home/eavision/Projects/AAC/asr-bench/models/sensevoice/`(`model.int8.onnx`、`tokens.txt`),没有就跳过。
重的真模型测试(FireRed 经过节点和 60 秒切段、X-ASR、Qwen3-ASR-1.7B q8、faster-whisper small)默认跳过,要跑:

```
cd speech && AAC_SPEECH_REAL_MODELS=1 /tmp/…/venv-dev/bin/python -m pytest -q -s tests/test_real_models.py tests/test_faster_whisper.py
```

模型在 `/home/eavision/Projects/AAC/asr-bench/models/` 下面;一次只装一个大模型(Qwen 1.7B 要 4 GB 多内存),大约两分钟。
测试只用公开的 `app/src/main/assets/test/jfk.wav` 和合成的声音;起的服务都听 127.0.0.1 上系统给的端口。
真的跑一遍 install.sh(建虚拟环境要下包)不在测试里,试装时用 `--prefix` 指一个临时目录、加 `--no-systemd`。
