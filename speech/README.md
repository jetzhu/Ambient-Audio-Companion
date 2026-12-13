# aac-speech:语音服务(本机节点,第一版)

设计在 [`../docs/speech-service-design.md`](../docs/speech-service-design.md)。这一版是第 16 节的 S2 加 S3 的一部分(第 20 节复 2、复 3):
**只听回环、只收不封的请求、只有 SenseVoice-Small(CPU,int8)**。握手和封(S1)、电脑那一头(S4)、归档重转(S5)、远程节点、合成都还没有。

| 目录 | 是什么 |
|---|---|
| `aac_speech/` | 管事的进程:HTTP 接口(aiohttp)、认人、内存里的队列和三档、派活、看着工作进程、自测、量速度、命令;`installer.py` 是 install.sh 的帮手 |
| `aac_speech_worker/` | 工作进程(一类运行库一个):`engines/stub.py`(测试用,不是转写)、`engines/sherpa_onnx.py`(SenseVoice) |
| `aac_speech_proto/` | 两头共用、不用密码学库的那几样:帧(含不封的那种)、HKDF、引擎键、调度头、管道消息 |
| `requirements/` | 一个文件一个虚拟环境:`supervisor.txt`、`onnx-cpu.txt`(`dev.txt` 跑测试用) |
| `models.lock` | 模型文件的大小和 SHA-256;引擎键里的模型版本取自这里 |
| `speech.toml.example` | 设置的样子(这台电脑的写法);install.sh 从它生成装好以后的 `speech.toml` |
| `install.sh`、`aac-speech.service` | 装成用户服务:版本目录、自测过了才换、退回、卸掉(12.2、12.5) |

## 装(本机节点,用户服务,不要 sudo)

```
bash speech/install.sh install --user --local \
     --model-src /home/eavision/Projects/AAC/asr-bench/models/sensevoice      # 里面有 model.int8.onnx、tokens.txt
~/srv/aac-speech/bin/aac-speech enrol --local                                  # 本机登记;只印钥匙文件的路径
systemctl --user daemon-reload && systemctl --user enable --now aac-speech     # 要常驻时;或者 install 时加 --start
```

- 默认装到 `~/srv/aac-speech/`(`--prefix` 换地方),监听 `127.0.0.1:8790`(`--listen 127.0.0.1:端口` 换端口;只许回环)。
- **模型不下载**:从 `--model-src` 拷进 `models/<清单里的名字>/<清单里这一项的散列前 12 位>/`,每个文件按 `models.lock` 核 SHA-256,
  对不上就不装。已经在、对得上的不再拷。按散列分开放,升级换模型不碰现用那一版的文件。
- 虚拟环境只建用得着的:`supervisor`(管事的进程),加上 `speech.toml` 里真配了的每类工作进程一个(现在是 `onnx`)。只装轮子(`--only-binary`),
  有 `uv` 用 `uv`,没有用 `python -m venv` + `pip`。Python 要 3.12 以上(`--python` 指一个)。
- 装完、换过去之前,在新版本里跑一遍金丝雀自测(`selftest --canary`:在临时目录里起一个一次性的节点,含 kill -9,搜盘上有没有内容)。
  **没过就不换**;配了的引擎没装上也算没过。
- `--no-systemd`:不写、不碰任何 systemd 单元(测试装法)。不带它时只**写** `~/.config/systemd/user/aac-speech.service`,
  加 `--start` 才 `enable --now`。用户服务在没登录时也跑要 `loginctl enable-linger`(前门开过就不用再开);脚本不替你开。

装好的目录:

```
~/srv/aac-speech/
  releases/<版本>/        code/、venvs/supervisor、venvs/onnx、bin/aac-speech、RELEASE(自测过了才有)、selftest.json
  current  -> releases/…  现用的;previous -> 上一版
  bin/aac-speech          命令的入口(转到 current)
  data/                   clients.json(是钥匙)、instance.json、selftest.json、bench/      0700
  models/                 sensevoice-small-int8/c71f0ce00bec/(每一版按自己的清单找)      0700
  samples/jfk.wav         公开样本(量速度、自测)
  speech.toml             设置,第一次装时生成,以后不动                                    0600
```

版本号是 `__version__` 加代码的散列(`0.1.0+a2bcd781d1`);同一份代码再装是同一个目录,改了一行就是新版本。

## 升级、退回、看、卸掉

```
bash speech/install.sh upgrade   [--model-src DIR]    # 新版本装进新目录,自测过了才把 current 指过去;单元在跑就 restart
bash speech/install.sh rollback                       # 先按上一版的清单核模型,再 current 和 previous 对换;再 rollback 一次就回来
bash speech/install.sh status                         # 现用、上一版、各版本、权限、模型核对、单元、在不在跑
bash speech/install.sh uninstall                      # 删代码和虚拟环境;留 data/、models/、speech.toml
bash speech/install.sh uninstall --purge              # 整个目录都删
```

- 都可以加 `--prefix DIR`、`--no-systemd`。同一个目录同时只许一个 install.sh 在改(`flock`)。
- 升级时模型清单变了要再给 `--model-src`。旧版本留 3 个(现用的、上一版、再一个),多的删掉;留下的版本都不用的模型子目录一起删。
- 不用 systemd、自己起的服务,升级和退回以后要自己重起才用上新的那一版(脚本会提示 pid,不会去杀它)。
- 服务还在跑时 `uninstall` 拒绝,先停掉。

## 节点上的命令

```
~/srv/aac-speech/bin/aac-speech serve                           # 跑服务(单元里就是这一条)
~/srv/aac-speech/bin/aac-speech status                          # 排着多少、引擎、工作进程(只有数字)
~/srv/aac-speech/bin/aac-speech enrol --local                   # 只印 data/local-enrol.code 的路径;15 分钟作废
~/srv/aac-speech/bin/aac-speech selftest --canary               # 金丝雀:临时目录里的一次性节点,结果进 data/selftest.json
~/srv/aac-speech/bin/aac-speech bench --expect "ask not what your country can do"   # 连在跑的节点量速度;连不上就起一个一次性的
~/srv/aac-speech/bin/aac-speech models verify                   # 按 models.lock 把每个文件的散列算一遍
journalctl --user -u aac-speech                                 # 日志:只有编号、数量、用时,没有字和声音
```

## 跑测试

```
python3.12 -m venv /tmp/…/venv-dev && /tmp/…/venv-dev/bin/pip install -r speech/requirements/dev.txt
cd speech && /tmp/…/venv-dev/bin/python -m pytest -q tests
```

SenseVoice 的集成测试要 `/home/eavision/Projects/AAC/asr-bench/models/sensevoice/`(`model.int8.onnx`、`tokens.txt`),没有就跳过。
测试只用公开的 `app/src/main/assets/test/jfk.wav` 和合成的声音;起的服务都听 127.0.0.1 上系统给的端口。
真的跑一遍 install.sh(建虚拟环境要下包)不在测试里,试装时用 `--prefix` 指一个临时目录、加 `--no-systemd`。
