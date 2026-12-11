"""测试用的发信服务:只在本机听,收下的信放在内存里,什么都不往外发。

    with SmtpSink() as sink:
        ... 发信到 127.0.0.1:sink.port(security=none)...
        sink.messages  # [(收件人列表, 信的原文)]
"""
from __future__ import annotations

import socketserver
import threading


class _Handler(socketserver.StreamRequestHandler):
    def handle(self):
        sink: SmtpSink = self.server.sink  # type: ignore[attr-defined]
        rcpt: list[str] = []

        def say(line: str) -> None:
            self.wfile.write((line + "\r\n").encode())

        say("220 sink ESMTP")
        while True:
            raw = self.rfile.readline()
            if not raw:
                return
            line = raw.decode("utf-8", "replace").rstrip("\r\n")
            cmd = line[:4].upper()
            if cmd in ("EHLO", "HELO"):
                say("250-sink")
                say("250 8BITMIME")
            elif cmd == "MAIL":
                rcpt = []
                say("250 OK")
            elif cmd == "RCPT":
                addr = line.partition(":")[2].strip().strip("<>").split(">")[0]
                if addr in sink.refuse:
                    say("550 no such user")
                else:
                    rcpt.append(addr)
                    say("250 OK")
            elif cmd == "DATA":
                say("354 go ahead")
                buf = []
                while True:
                    l2 = self.rfile.readline()
                    if not l2 or l2 in (b".\r\n", b".\n"):
                        break
                    buf.append(l2[1:] if l2.startswith(b"..") else l2)
                sink.messages.append((rcpt, b"".join(buf).decode("utf-8", "replace")))
                say("250 queued")
            elif cmd == "QUIT":
                say("221 bye")
                return
            else:
                say("250 OK")


class SmtpSink:
    def __init__(self):
        self.messages: list[tuple[list[str], str]] = []
        self.refuse: set[str] = set()
        self.server = socketserver.ThreadingTCPServer(("127.0.0.1", 0), _Handler)
        self.server.daemon_threads = True
        self.server.sink = self  # type: ignore[attr-defined]
        self.port = self.server.server_address[1]

    def __enter__(self) -> "SmtpSink":
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        return self

    def __exit__(self, *exc) -> None:
        self.server.shutdown()
        self.server.server_close()

    def body(self, i: int = -1) -> str:
        """第 i 封信的正文(解开 MIME)。"""
        from email import message_from_string, policy
        return message_from_string(self.messages[i][1], policy=policy.default).get_content()
