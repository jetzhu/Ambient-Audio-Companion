#!/usr/bin/env bash
# AAC 直连服务:装成开机自启的常驻服务(systemd 用户服务,不需要 root)。
# 手机经直连(打洞或中继)连到这台电脑,这台电脑把 /v1/ 下的模型请求转给自己的模型服务(AAC_LINK_UPSTREAM)。
#
#   bash companion/link-service/install.sh install   装或更新:拷一份代码到 $AAC_LINK_DEST,建虚拟环境,启用并(重新)启动
#   bash companion/link-service/install.sh status    在不在跑、开机会不会自己起来、最近连上的手机
#   bash companion/link-service/install.sh restart | stop | logs [行数] | uninstall
#
# 第一次 install 之前,把设置写进 $AAC_LINK_DEST/link.env(install 会建一个只有自己能读的空模板):
#   AAC_LINK_MAILBOX=https://<你的域名>/aac-mailbox
#   AAC_LINK_UPSTREAM=http://127.0.0.1:11434          (请求转给谁;局域网里的模型服务也行)
#   AAC_LINK_STUN_OWN / AAC_LINK_PORT / AAC_LINK_PUBLIC_NAME …(含义见 python -m aac_companion.link 的说明)
# 这个文件不在仓库里:里面有自己的域名,不要提交。
#
# 配对密钥和邀请码不拷:$AAC_LINK_DEST/data 是指向仓库里 companion/data 的链接,
# 这样在仓库里换密钥(new-secret)以后服务用的也是新的,手机上的直连码只有一份对得上的。
# 服务跑的是装过去的那份代码:改了仓库里的代码,要再跑一次 install 才生效。
#
#   AAC_LINK_DEST   装到哪里,默认 ~/srv/aac-link
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
COMPANION="$(cd "$HERE/.." && pwd)"
DEST="${AAC_LINK_DEST:-$HOME/srv/aac-link}"
UNIT="aac-link.service"
UNIT_DIR="$HOME/.config/systemd/user"
# systemctl --user 要找到"这个用户自己的"会话(见 meeting-point/install.sh 同样的处理)
if [ -d "/run/user/$(id -u)" ]; then
  export XDG_RUNTIME_DIR="/run/user/$(id -u)"
  export DBUS_SESSION_BUS_ADDRESS="unix:path=$XDG_RUNTIME_DIR/bus"
fi
say() { printf '%s\n' "$*"; }
die() { printf '%s\n' "$*" >&2; exit 1; }
sc()  { systemctl --user "$@"; }

# 直连服务只用到这几个包(不装 faster-whisper 那些重的);版本跟仓库里 companion/.venv 的一致
DEPS="aiortc aioice aiohttp yarl cryptography pyOpenSSL segno"

cmd_install() {
  command -v systemctl >/dev/null || die "这台机器没有 systemd,请用别的办法常驻运行 python -m aac_companion.link run"
  [ -f "$COMPANION/data/link_secret.txt" ] || die "还没有配对密钥:先在仓库里跑一次 bash scripts/dev.sh companion-link code"
  mkdir -p "$DEST" "$UNIT_DIR"
  if [ ! -f "$DEST/link.env" ]; then
    umask 077
    printf '%s\n' "# AAC 直连服务的设置(见 companion/link-service/install.sh 开头)。只有自己能读。" \
      "AAC_LINK_MAILBOX=" "AAC_LINK_UPSTREAM=http://127.0.0.1:11434" > "$DEST/link.env"
    die "建好了 $DEST/link.env 模板:填好 AAC_LINK_MAILBOX 等设置后再跑一次 install"
  fi
  chmod 600 "$DEST/link.env"
  grep -qE '^AAC_LINK_MAILBOX=https://' "$DEST/link.env" || die "$DEST/link.env 里还没填 AAC_LINK_MAILBOX(要以 https:// 开头)"

  say "==> 拷代码"
  rm -rf "$DEST/aac_companion.new"
  mkdir -p "$DEST/aac_companion.new"
  install -m 644 "$COMPANION/aac_companion/__init__.py" "$COMPANION/aac_companion/config.py" "$DEST/aac_companion.new/"
  cp -r "$COMPANION/aac_companion/link" "$DEST/aac_companion.new/link"
  find "$DEST/aac_companion.new" -name __pycache__ -prune -exec rm -rf {} +
  rm -rf "$DEST/aac_companion"
  mv "$DEST/aac_companion.new" "$DEST/aac_companion"
  ln -sfn "$COMPANION/data" "$DEST/data"

  if [ ! -x "$DEST/.venv/bin/python" ]; then
    say "==> 建虚拟环境 $DEST/.venv"
    if command -v uv >/dev/null; then uv venv -q --python 3.12 "$DEST/.venv" || uv venv -q "$DEST/.venv"; else python3 -m venv "$DEST/.venv"; fi
  fi
  say "==> 装依赖"
  local pins="$DEST/requirements.lock"
  if [ -x "$COMPANION/.venv/bin/python" ] && command -v uv >/dev/null; then
    uv pip freeze --python "$COMPANION/.venv/bin/python" > "$DEST/constraints.txt"
    printf '%s\n' $DEPS > "$pins"
    uv pip install -q --python "$DEST/.venv/bin/python" -r "$pins" -c "$DEST/constraints.txt"
  else
    printf '%s\n' $DEPS > "$pins"
    "$DEST/.venv/bin/python" -m pip install -q -r "$pins"
  fi
  # config.py 把 data/ 放在包的上一级:aac_companion 在 $DEST 下,data 就是 $DEST/data(上面那个链接)
  ( cd "$DEST" && .venv/bin/python -c "import aac_companion.link.service, aac_companion.config as c; assert str(c.DATA_DIR) == '$DEST/data', c.DATA_DIR" ) \
    || die "装好的代码导入失败"

  sed -e "s|@DEST@|$DEST|g" "$HERE/$UNIT" > "$UNIT_DIR/$UNIT"
  # ProtectHome=read-only 下服务只读;配对密钥在仓库里,也只读就够了
  sc daemon-reload
  sc enable "$UNIT" >/dev/null 2>&1
  sc restart "$UNIT"
  for _ in $(seq 1 20); do
    journalctl --user -u "$UNIT" -n 30 --no-pager 2>/dev/null | grep -q "已经在碰头点上等着手机来连" && break
    sleep 0.5
  done
  cmd_status
}

cmd_status() {
  say "服务:        $(sc is-active "$UNIT" 2>/dev/null || true)"
  say "开机自启:    $(sc is-enabled "$UNIT" 2>/dev/null || true)"
  local linger; linger="$(loginctl show-user "$USER" -p Linger --value 2>/dev/null || true)"
  if [ "$linger" = yes ]; then say "不登录也启动: 是(linger 已开)"
  else say "不登录也启动: 否 —— 要开机就自己起来,跑一次: loginctl enable-linger \"$USER\""; fi
  # 只报"转给哪里"的协议和端口,不报域名
  local up; up="$(grep -E '^AAC_LINK_UPSTREAM=' "$DEST/link.env" 2>/dev/null | cut -d= -f2- || true)"
  say "请求转给:    ${up:-(默认 http://127.0.0.1:11434)}"
  say "等手机来连:  $(journalctl --user -u "$UNIT" -n 200 --no-pager 2>/dev/null | grep -c '已经在碰头点上等着手机来连' || true) 次(最近 200 行日志里)"
}

case "${1:-status}" in
  install)   cmd_install ;;
  status)    cmd_status ;;
  restart)   sc restart "$UNIT"; sleep 2; cmd_status ;;
  stop)      sc stop "$UNIT"; cmd_status ;;
  logs)      journalctl --user -u "$UNIT" -n "${2:-50}" --no-pager ;;
  uninstall) sc disable --now "$UNIT" 2>/dev/null || true; rm -f "$UNIT_DIR/$UNIT"; sc daemon-reload
             say "服务已去掉。装的那份在 $DEST(里面的 link.env 有自己的设置),不要了可以自己删。" ;;
  *) die "用法: install.sh install|status|restart|stop|logs|uninstall" ;;
esac
