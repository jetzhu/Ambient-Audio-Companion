"""电脑这一头的语音服务(docs/speech-service-design.md 9.7、7.5、4.2;S4)。

    nodes.py    这台电脑登记过的语音节点(data/speech-nodes.sealed,用主密钥封着,只有主人能读)
    client.py   和一个节点说话(这一版只有本机节点、只有不封的路:6.7)
    router.py   挑节点和引擎(先只用先验表)、节点的几种状态、入口的把关、data/speech/state.json
    cli.py      aac speech nodes | status | bench

前门的 /v1/transcribe、/v1/transcribe-translate 不进工作线程(workqueue.py),在事件循环上等路由器和节点的应答;
没有能用的引擎就回 503,**绝不回一句占位的字**。日志里只有编号、数量、用时、引擎名、错误代码。

`aac_speech_proto`(帧、引擎键、推钥匙;只用标准库)是和语音服务共用的小包:装好的前门里 install.sh 把它拷在
aac_companion 旁边;在仓库里跑(开发、测试)时用 仓库根/speech 下的那一份。
"""
from __future__ import annotations

import sys
from pathlib import Path

try:
    import aac_speech_proto  # noqa: F401  装好的前门:install.sh 把它拷在 aac_companion 旁边
except ImportError:          # 仓库里跑(开发、测试):用 仓库根/speech 下的那一份
    _dev = Path(__file__).resolve().parents[3] / "speech"
    if (_dev / "aac_speech_proto" / "__init__.py").is_file():
        sys.path.append(str(_dev))     # 放在最后,不遮住别的包
    import aac_speech_proto  # noqa: F401,E402
