"""aac-speech 的工作进程(docs/speech-service-design.md 7.1)。

一类运行库一个工作进程,各有各的虚拟环境;只管算,不管接口、钥匙、队列。
和管事的进程之间是一对匿名管道(aac_speech_proto.pipe);崩了只崩它自己,管事的进程把它重新起来。
"""
