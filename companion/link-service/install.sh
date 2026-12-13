#!/usr/bin/env bash
# AAC 直连服务和前门:装成开机自启的常驻服务(systemd 用户服务,不需要 root)。
# 手机经直连(打洞或中继)连到这台电脑;直连服务按钥匙认出是哪台设备,转给前门(aac-frontdoor.service,只听本机);
# 前门认出成员,再把模型请求转给本机的模型服务(AAC_COMPANION_MODEL_UPSTREAM)。
#
#   bash companion/link-service/install.sh install   装或更新:拷一份代码到 $AAC_LINK_DEST,建虚拟环境,启用并(重新)启动两个服务
#   bash companion/link-service/install.sh status    在不在跑、开机会不会自己起来、最近连上的手机
#   bash companion/link-service/install.sh admin people|devices|usage …   管理成员和设备(读 link.env 里的碰头点设置,好生成设备码)
#   bash companion/link-service/install.sh restart | stop | logs [行数] [frontdoor] | uninstall
#
# install 还装一个短命令 ~/.local/bin/aac(aac pair 加手机、aac status、aac devices list …,
# 就是这个脚本的 admin / status 等)和应用菜单里的「AAC · 添加手机」(开一个终端窗口跑 aac pair)。
#
# 第一次 install 之前,把设置写进 $AAC_LINK_DEST/link.env 和 frontdoor.env(install 会建只有自己能读的模板):
#   link.env:      AAC_LINK_MAILBOX=https://<你的域名>/aac-mailbox
#                  AAC_LINK_FRONTDOOR=https://127.0.0.1:8765      (转给前门;不设就照旧直接转给 AAC_LINK_UPSTREAM)
#   frontdoor.env: AAC_COMPANION_MODEL_UPSTREAM=http://127.0.0.1:11434   (模型服务;局域网里的也行)
#                  AAC_COMPANION_HOST=127.0.0.1                    (只听本机;设备从外面经直连服务进来)
#   AAC_LINK_STUN_OWN / AAC_LINK_PORT / AAC_LINK_PUBLIC_NAME …(含义见 python -m aac_companion.link 的说明)
# 这个文件不在仓库里:里面有自己的域名,不要提交。
#
# 成员和设备名单、钥匙、邀请码不拷:$AAC_LINK_DEST/data 是指向仓库里 companion/data 的链接,
# 两个服务和管理命令看的是同一份名单(作废一台设备几秒内两个服务都不认它)。
# 服务跑的是装过去的那份代码:改了仓库里的代码,要再跑一次 install 才生效。
#
#   AAC_LINK_DEST   装到哪里,默认 ~/srv/aac-link
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
COMPANION="$(cd "$HERE/.." && pwd)"
DEST="${AAC_LINK_DEST:-$HOME/srv/aac-link}"
UNIT="aac-link.service"
FRONT="aac-frontdoor.service"
UNIT_DIR="$HOME/.config/systemd/user"
# systemctl --user 要找到"这个用户自己的"会话(见 meeting-point/install.sh 同样的处理)
if [ -d "/run/user/$(id -u)" ]; then
  export XDG_RUNTIME_DIR="/run/user/$(id -u)"
  export DBUS_SESSION_BUS_ADDRESS="unix:path=$XDG_RUNTIME_DIR/bus"
fi
say() { printf '%s\n' "$*"; }
die() { printf '%s\n' "$*" >&2; exit 1; }
sc()  { systemctl --user "$@"; }

# 直连服务和前门用到的包;版本跟仓库里 companion/.venv 的一致。转写交给本机的语音服务(speech/,自己的虚拟环境),前门不装引擎
DEPS="aiortc aioice aiohttp yarl cryptography pyOpenSSL segno fastapi uvicorn zeroconf"

cmd_install() {
  command -v systemctl >/dev/null || die "这台机器没有 systemd,请用别的办法常驻运行 python -m aac_companion.link run"
  mkdir -p "$DEST" "$UNIT_DIR" "$COMPANION/data"
  if [ ! -f "$DEST/link.env" ]; then
    umask 077
    printf '%s\n' "# AAC 直连服务的设置(见 companion/link-service/install.sh 开头)。只有自己能读。" \
      "AAC_LINK_MAILBOX=" "AAC_LINK_UPSTREAM=http://127.0.0.1:11434" > "$DEST/link.env"
    die "建好了 $DEST/link.env 模板:填好 AAC_LINK_MAILBOX 等设置后再跑一次 install"
  fi
  chmod 600 "$DEST/link.env"
  if [ ! -f "$DEST/frontdoor.env" ]; then
    ( umask 077
      printf '%s\n' "# AAC 前门的设置(见 companion/link-service/install.sh 开头)。只有自己能读。" \
        "AAC_COMPANION_HOST=127.0.0.1" "AAC_COMPANION_PORT=8765" "AAC_COMPANION_MODEL_UPSTREAM=http://127.0.0.1:11434" \
        "AAC_COMPANION_SPEECH=1" > "$DEST/frontdoor.env" )
    say "建好了 $DEST/frontdoor.env(只听本机,模型服务默认 http://127.0.0.1:11434;要改就改它再 restart)"
  fi
  chmod 600 "$DEST/frontdoor.env"
  grep -qE '^AAC_LINK_MAILBOX=https://' "$DEST/link.env" || die "$DEST/link.env 里还没填 AAC_LINK_MAILBOX(要以 https:// 开头)"

  say "==> 拷代码"
  rm -rf "$DEST/aac_companion.new"
  mkdir -p "$DEST/aac_companion.new"
  cp -r "$COMPANION/aac_companion/." "$DEST/aac_companion.new/"
  # 写笔记的提示词:和手机共用 protocol/prompts/ 下的文件(notewriter.py 先在包里的 prompts/ 找)
  mkdir -p "$DEST/aac_companion.new/prompts"
  cp "$COMPANION/../protocol/prompts/"*.txt "$DEST/aac_companion.new/prompts/"
  find "$DEST/aac_companion.new" -name __pycache__ -prune -exec rm -rf {} +
  # 语音服务两头共用的小包(帧、引擎键;只用标准库):放在 aac_companion 旁边,前门 import aac_speech_proto 用它
  rm -rf "$DEST/aac_speech_proto.new"
  cp -r "$COMPANION/../speech/aac_speech_proto" "$DEST/aac_speech_proto.new"
  find "$DEST/aac_speech_proto.new" -name __pycache__ -prune -exec rm -rf {} +
  rm -rf "$DEST/aac_companion"
  mv "$DEST/aac_companion.new" "$DEST/aac_companion"
  rm -rf "$DEST/aac_speech_proto"
  mv "$DEST/aac_speech_proto.new" "$DEST/aac_speech_proto"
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
  # aac_speech_proto 必须是拷过来的那一份(不许悄悄用回仓库里的)
  ( cd "$DEST" && .venv/bin/python -c "import aac_companion.link.service, aac_companion.server, aac_companion.config as c; assert str(c.DATA_DIR) == '$DEST/data', c.DATA_DIR; import aac_companion.speech.router, aac_speech_proto; assert aac_speech_proto.__file__.startswith('$DEST/'), aac_speech_proto.__file__" ) \
    || die "装好的代码导入失败"

  # ProtectHome=read-only 下服务只读,只有名单所在的 data/(仓库里那个真目录)可写
  local data; data="$(readlink -f "$COMPANION/data")"
  for u in "$FRONT" "$UNIT"; do
    sed -e "s|@DEST@|$DEST|g" -e "s|@DATA@|$data|g" "$HERE/$u" > "$UNIT_DIR/$u"
  done
  sc daemon-reload
  sc enable "$FRONT" "$UNIT" >/dev/null 2>&1
  sc restart "$FRONT"
  local port; port="$(grep -E '^AAC_COMPANION_PORT=' "$DEST/frontdoor.env" | cut -d= -f2- || true)"
  for _ in $(seq 1 30); do
    ( exec 3<>"/dev/tcp/127.0.0.1/${port:-8765}" ) 2>/dev/null && break
    sleep 0.5
  done
  sc restart "$UNIT"
  for _ in $(seq 1 20); do
    journalctl --user -u "$UNIT" -n 30 --no-pager 2>/dev/null | grep -q "已经在碰头点上等着" && break
    sleep 0.5
  done
  install_shortcuts
  cmd_status
}

BIN="$HOME/.local/bin/aac"
DESKTOP="$HOME/.local/share/applications/aac-add-phone.desktop"

# 短命令 aac 和应用菜单里的「AAC · 添加手机」:加手机不用记长命令、不用翻手册
install_shortcuts() {
  mkdir -p "$(dirname "$BIN")" "$(dirname "$DESKTOP")"
  cat > "$BIN" <<WRAP
#!/usr/bin/env bash
# AAC 的短命令(由 companion/link-service/install.sh install 生成;仓库搬了家就再跑一次 install)
I="$HERE/install.sh"
case "\${1:-help}" in
  install|status|restart|stop|logs|uninstall) exec bash "\$I" "\$@" ;;
  pair-window)
    # 应用菜单里点开的那个窗口:加完等人看清楚再关
    shift; bash "\$I" admin pair "\$@"; echo; read -rp "按回车关掉这个窗口…" _ ;;
  help|-h|--help)
    echo "aac pair [成员] [--name 名字]   加一部手机:显示二维码,等手机扫完连上来"
    echo "aac status | restart | logs [行数] [frontdoor]"
    echo "aac devices list | revoke <名字或编号>    aac people list | add <名字>    aac usage    aac mail …"
    echo "aac speech status | nodes list | nodes add-local | bench    (本机的语音服务:转写交给它)"
    echo "(就是 bash $HERE/install.sh admin …;详见 docs/server-runbook.md)" ;;
  *) exec bash "\$I" admin "\$@" ;;
esac
WRAP
  chmod 755 "$BIN"
  # 二维码要大约 75 列 × 45 行:默认的 80×24 放不下,所以自己开一个够大的窗口
  local exec_line="$BIN pair-window"
  if command -v gnome-terminal >/dev/null; then exec_line="gnome-terminal --geometry=90x52 --title=AAC·添加手机 -- $BIN pair-window"
  elif command -v x-terminal-emulator >/dev/null; then exec_line="x-terminal-emulator -geometry 90x52 -e $BIN pair-window"; fi
  cat > "$DESKTOP" <<DESK
[Desktop Entry]
Type=Application
Name=AAC · 添加手机
Name[en]=AAC · Add a phone
Comment=给这台电脑加一部手机:显示二维码,手机扫完就连上
Comment[en]=Link a phone to this PC: shows a QR code for the phone to scan
Exec=$exec_line
Icon=phone
Terminal=false
Categories=Utility;
DESK
  command -v update-desktop-database >/dev/null && update-desktop-database -q "$(dirname "$DESKTOP")" 2>/dev/null || true
  case ":$PATH:" in *":$HOME/.local/bin:"*) ;; *) say "注意:$HOME/.local/bin 不在 PATH 里,aac 要写全路径 $BIN";; esac
}

cmd_status() {
  say "直连服务:    $(sc is-active "$UNIT" 2>/dev/null || true)(开机自启:$(sc is-enabled "$UNIT" 2>/dev/null || true))"
  say "前门:        $(sc is-active "$FRONT" 2>/dev/null || true)(开机自启:$(sc is-enabled "$FRONT" 2>/dev/null || true))"
  local linger; linger="$(loginctl show-user "$USER" -p Linger --value 2>/dev/null || true)"
  if [ "$linger" = yes ]; then say "不登录也启动: 是(linger 已开)"
  else say "不登录也启动: 否 —— 要开机就自己起来,跑一次: loginctl enable-linger \"$USER\""; fi
  # 只报"转给哪里",不报域名
  local fd up; fd="$(grep -E '^AAC_LINK_FRONTDOOR=' "$DEST/link.env" 2>/dev/null | cut -d= -f2- || true)"
  up="$(grep -E '^AAC_LINK_UPSTREAM=' "$DEST/link.env" 2>/dev/null | cut -d= -f2- || true)"
  if [ -n "$fd" ]; then say "直连转给:    前门 $fd"
  else say "直连转给:    ${up:-http://127.0.0.1:11434}(直接给模型,前面没有前门 —— 在 link.env 里设 AAC_LINK_FRONTDOOR)"; fi
  say "模型服务:    $(grep -E '^AAC_COMPANION_MODEL_UPSTREAM=' "$DEST/frontdoor.env" 2>/dev/null | cut -d= -f2- || echo '(没配)')"
  local sp; sp="$(grep -E '^AAC_COMPANION_SPEECH=' "$DEST/frontdoor.env" 2>/dev/null | cut -d= -f2- || true)"
  case "${sp:-1}" in 0|false|no|off) say "转写:        关(frontdoor.env 里 AAC_COMPANION_SPEECH=$sp;转写一律回 503)" ;;
    *) say "语音服务:    $(sc is-active aac-speech.service 2>/dev/null || true)(本机节点;aac speech status 看详情)" ;; esac
  local wp; wp="$(grep -E '^AAC_COMPANION_WEB_PORT=' "$DEST/frontdoor.env" 2>/dev/null | cut -d= -f2- || true)"
  if [ "${wp:-8770}" -le 0 ] 2>/dev/null; then say "网页访问:    关(frontdoor.env 里 AAC_COMPANION_WEB_PORT=$wp)"
  else say "网页访问:    http://localhost:${wp:-8770}(只在这台电脑上;每个人在手机上设口令、打开以后才能登录)"
    # 经 Tailscale 的名字(AAC_COMPANION_WEB_HOSTS)要有 tailscale serve 转过来才到得了
    local wh h; wh="$(grep -E '^AAC_COMPANION_WEB_HOSTS=' "$DEST/frontdoor.env" 2>/dev/null | cut -d= -f2- || true)"
    for h in ${wh//,/ }; do
      if command -v tailscale >/dev/null && tailscale serve status 2>/dev/null | grep -qF "https://${h%:*}:${h##*:}"; then
        say "             https://$h(经 Tailscale,只在你的 tailnet 里)"
      else say "             https://$h 写进了设置,但 tailscale serve 没在转 —— 见运维手册 §4.5"; fi
    done
  fi
  # 只数最近一次启动以来的(刚启动时日志可能还没写到,稍后再看一次 status)
  local waiting; waiting="$(journalctl --user -u "$UNIT" -n 500 --no-pager -o cat 2>/dev/null \
    | awk '/直连服务启动/ {n=0} /在碰头点上替设备/ {n++} END {print n+0}')"
  say "在碰头点上替设备等着: 最近一次启动以来 $waiting 台"
}

case "${1:-status}" in
  install)   cmd_install ;;
  status)    cmd_status ;;
  restart)   sc restart "$FRONT"; sleep 2; sc restart "$UNIT"; sleep 2; cmd_status ;;
  stop)      sc stop "$UNIT" "$FRONT"; cmd_status ;;
  logs)      if [ "${3:-}" = frontdoor ]; then journalctl --user -u "$FRONT" -n "${2:-50}" --no-pager
             else journalctl --user -u "$UNIT" -n "${2:-50}" --no-pager; fi ;;
  admin)     shift
             # 设备码要碰头点的设置:从 link.env 读(不显示)
             ( set -a; . "$DEST/link.env"; set +a; cd "$DEST" && .venv/bin/python -m aac_companion "$@" ) ;;
  uninstall) sc disable --now "$UNIT" "$FRONT" 2>/dev/null || true; rm -f "$UNIT_DIR/$UNIT" "$UNIT_DIR/$FRONT" "$BIN" "$DESKTOP"; sc daemon-reload
             say "服务已去掉。装的那份在 $DEST(里面的 link.env 有自己的设置),不要了可以自己删。" ;;
  *) die "用法: install.sh install|status|admin …|restart|stop|logs [行数] [frontdoor]|uninstall(装好以后有短命令 aac,aac help 看用法)" ;;
esac
