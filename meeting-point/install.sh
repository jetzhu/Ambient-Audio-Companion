#!/usr/bin/env bash
# AAC 碰头点:装成开机自启的常驻服务(systemd 用户服务,不需要 root)。
#
#   bash meeting-point/install.sh install     装或更新:拷一份到 $AAC_MEETING_DEST,建虚拟环境,启用并(重新)启动
#   bash meeting-point/install.sh status      在不在跑、开机会不会自己起来、本机能不能问到
#   bash meeting-point/install.sh restart | stop | logs
#   bash meeting-point/install.sh uninstall   停掉并去掉服务(装的那份拷贝留着,自己删)
#   bash meeting-point/install.sh invite add <名字> | list | revoke <编号或名字>
#                                             邀请码:谁可以用这个碰头点。没有邀请码的请求一律被拒,
#                                             所以装好以后至少给自己发一个。发、作废都不用重启服务。
#
# 服务跑的是装过去的那份拷贝,不是这个仓库里的文件:改了仓库里的代码,要再跑一次 install 才生效。
# 只在本机 127.0.0.1 上监听;对外的 HTTPS 由反向代理来做(见 README.md)。
#
#   AAC_MEETING_DEST   装到哪里,默认 ~/srv/aac-meeting-point
#   AAC_MEETING_PORT   本机端口,默认 8787
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEST="${AAC_MEETING_DEST:-$HOME/srv/aac-meeting-point}"
PORT="${AAC_MEETING_PORT:-8787}"
UNIT="aac-meeting-point.service"
UNIT_DIR="$HOME/.config/systemd/user"
# systemctl --user 要找到"这个用户自己的"会话。用 su / sudo -u 切过来的 shell 里,这两个变量常常还指着原来那个用户,
# 那样会报 "Failed to connect to bus: Permission denied"。所以一律指回自己的。
if [ -d "/run/user/$(id -u)" ]; then
  export XDG_RUNTIME_DIR="/run/user/$(id -u)"
  export DBUS_SESSION_BUS_ADDRESS="unix:path=$XDG_RUNTIME_DIR/bus"
fi

say() { printf '%s\n' "$*"; }
die() { printf '%s\n' "$*" >&2; exit 1; }
sc()  { systemctl --user "$@"; }

health() { curl -sS -m 5 -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PORT/healthz" 2>/dev/null || true; }

cmd_install() {
  case "$PORT" in ''|*[!0-9]*) die "AAC_MEETING_PORT 要是数字" ;; esac
  command -v systemctl >/dev/null || die "这台机器没有 systemd,请用别的办法常驻运行 meetingpoint.py"
  mkdir -p "$DEST" "$UNIT_DIR"
  install -m 644 "$HERE/meetingpoint.py" "$HERE/requirements.txt" "$DEST/"
  if [ ! -x "$DEST/.venv/bin/python" ]; then
    say "==> 建虚拟环境 $DEST/.venv"
    if command -v uv >/dev/null; then uv venv -q "$DEST/.venv"; else python3 -m venv "$DEST/.venv"; fi
  fi
  say "==> 装依赖"
  if command -v uv >/dev/null; then
    uv pip install -q --python "$DEST/.venv/bin/python" -r "$DEST/requirements.txt"
  else
    "$DEST/.venv/bin/python" -m pip install -q -r "$DEST/requirements.txt"
  fi
  sed -e "s|@DEST@|$DEST|g" -e "s|@PORT@|$PORT|g" "$HERE/$UNIT" > "$UNIT_DIR/$UNIT"
  sc daemon-reload
  sc enable "$UNIT" >/dev/null 2>&1
  sc restart "$UNIT"
  for _ in 1 2 3 4 5 6 7 8 9 10; do [ "$(health)" = 200 ] && break; sleep 0.5; done
  cmd_status
  [ "$(health)" = 200 ] || die "服务没起来,看日志: bash meeting-point/install.sh logs"
}

cmd_status() {
  say "服务:        $(sc is-active "$UNIT" 2>/dev/null || true)"
  say "开机自启:    $(sc is-enabled "$UNIT" 2>/dev/null || true)"
  local linger; linger="$(loginctl show-user "$USER" -p Linger --value 2>/dev/null || true)"
  if [ "$linger" = yes ]; then
    say "不登录也启动: 是(linger 已开)"
  else
    say "不登录也启动: 否 —— 要开机就自己起来,跑一次: loginctl enable-linger \"$USER\""
  fi
  say "本机问得到:  $(health)  (http://127.0.0.1:$PORT/healthz,200 是好的)"
  local n=0
  [ -x "$DEST/.venv/bin/python" ] && [ -f "$DEST/invites.json" ] && n="$(cmd_invite list 2>/dev/null | grep -c '有效' || true)"
  if [ "${n:-0}" -gt 0 ]; then
    say "有效的邀请码: $n 个"
  else
    say "有效的邀请码: 0 个 —— 现在谁都用不了。给自己发一个: bash meeting-point/install.sh invite add <名字>"
  fi
}

cmd_invite() {
  [ -x "$DEST/.venv/bin/python" ] || die "还没装:先跑 bash meeting-point/install.sh install"
  "$DEST/.venv/bin/python" "$DEST/meetingpoint.py" invite --file "$DEST/invites.json" "$@"
}

case "${1:-status}" in
  install)   cmd_install ;;
  status)    cmd_status ;;
  restart)   sc restart "$UNIT"; sleep 1; cmd_status ;;
  stop)      sc stop "$UNIT"; cmd_status ;;
  logs)      journalctl --user -u "$UNIT" -n "${2:-50}" --no-pager ;;
  invite)    shift; cmd_invite "$@" ;;
  uninstall) sc disable --now "$UNIT" 2>/dev/null || true; rm -f "$UNIT_DIR/$UNIT"; sc daemon-reload
             say "服务已去掉。装的那份拷贝还在 $DEST,不要了可以自己删。" ;;
  *) die "用法: install.sh install|status|restart|stop|logs|uninstall|invite" ;;
esac
