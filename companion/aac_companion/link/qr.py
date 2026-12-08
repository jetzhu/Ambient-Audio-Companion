"""把直连码画成二维码:在终端里显示,或者存成图片。手机 App 的设置 →「直连码」→「扫码」。

二维码里就是直连码那一串字,一个字都不多。**所以它同样是钥匙**:别让别人拍到,图片用完就删。

编码用 segno(纯 Python,不联网)。纠错等级用最低的 L:从屏幕上扫,不会缺角污损,码小一点更好扫。
"""
from __future__ import annotations

import os
import shutil
import sys

QUIET = 4          # 四周留白的格数(二维码标准要求 4 格)

# 终端里固定用白底黑字来画,不管终端自己是深色还是浅色主题:深色主题下"照字画"出来是反色的码,很多扫码器不认
_ON = "\x1b[48;5;231m\x1b[38;5;16m"
_OFF = "\x1b[0m"


def matrix(code: str) -> list[list[bool]]:
    """二维码的点阵(True = 黑),不带四周的留白。"""
    import segno

    qr = segno.make(code, error="l", boost_error=False, micro=False)
    return [[bool(cell) for cell in row] for row in qr.matrix]


def half_block_lines(code: str, colour: bool = True) -> list[str]:
    """每个字符画上下两格(▀ ▄ █),带留白。colour=False 时不加颜色控制符(测试和不认颜色的终端用)。"""
    m = matrix(code)
    size = len(m) + 2 * QUIET
    blank = [False] * size
    rows = [blank] * QUIET + [[False] * QUIET + row + [False] * QUIET for row in m] + [blank] * QUIET
    if len(rows) % 2:
        rows.append(blank)
    glyph = {(False, False): " ", (True, False): "▀", (False, True): "▄", (True, True): "█"}
    lines = []
    for top, bottom in zip(rows[0::2], rows[1::2]):
        text = "".join(glyph[(a, b)] for a, b in zip(top, bottom))
        lines.append(f"{_ON}{text}{_OFF}" if colour else text)
    return lines


def needed_size(code: str) -> tuple[int, int]:
    """终端至少要多少 列 × 行 才放得下(含上下各一行说明)。"""
    lines = half_block_lines(code, colour=False)
    return len(lines[0]), len(lines) + 3


def show(code: str, stream=None, stdin=None) -> int:
    """在终端里显示二维码。是真的终端时用"另一块屏幕"显示(和 less、vim 一样),按回车后原样退回去,
    二维码不留在终端的滚动历史里。返回 0;终端太小返回 3(什么都不画)。"""
    stream = stream or sys.stdout
    stdin = stdin or sys.stdin
    lines = half_block_lines(code)
    interactive = stream.isatty() and stdin.isatty()
    if interactive:
        need_cols, need_rows = needed_size(code)
        cols, rows = shutil.get_terminal_size()
        if cols < need_cols or rows < need_rows:
            print(f"终端窗口太小:二维码要 {need_cols} 列 × {need_rows} 行,现在是 {cols} × {rows}。"
                  f"把窗口拉大(或把字号调小)再来;或者存成图片:code --qr-png <文件>", file=sys.stderr)
            return 3
        stream.write("\x1b[?1049h\x1b[H\x1b[2J")          # 换到另一块屏幕,清空
    try:
        stream.write("直连码的二维码 —— 手机 App:设置 → 自己的模型 → 直连码 →「扫码」。它就是钥匙,别让别人拍到。\n")
        stream.write("\n".join(lines) + "\n")
        if interactive:
            stream.write("扫完按回车(二维码会从屏幕上消失,不留在终端的历史里)…")
            stream.flush()
            try:
                stdin.readline()
            except KeyboardInterrupt:
                pass
    finally:
        if interactive:
            stream.write("\x1b[?1049l")                    # 回到原来的屏幕
        stream.flush()
    return 0


def save_png(code: str, path: str, scale: int = 8) -> None:
    """存成 PNG,只有自己能读。"""
    import segno

    qr = segno.make(code, error="l", boost_error=False, micro=False)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "wb") as f:
        qr.save(f, kind="png", scale=scale, border=QUIET)
    os.chmod(path, 0o600)
