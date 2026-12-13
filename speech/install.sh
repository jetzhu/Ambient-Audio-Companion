#!/usr/bin/env bash
# aac-speech 的安装、升级、退回(docs/speech-service-design.md 12.2、12.5)。这一版只有本机节点(用户服务,不要管理员权限)。
#
#   bash speech/install.sh install --user --local [--prefix DIR] [--model-src [名字=]DIR …] [--listen 127.0.0.1:8790]
#                                  [--name this-pc] [--sample x.wav] [--no-systemd] [--start] [--python PY]
#   bash speech/install.sh upgrade   [--prefix DIR] [--model-src [名字=]DIR …] [--no-systemd] [--python PY]
#   bash speech/install.sh rollback  [--prefix DIR] [--no-systemd] [--restore-config]
#   bash speech/install.sh status    [--prefix DIR] [--no-systemd]
#   bash speech/install.sh uninstall [--prefix DIR] [--purge] [--no-systemd]
#
# 目录(--prefix,默认 ~/srv/aac-speech;整个 0700):
#   releases/<版本>/code/          这一版的代码(aac_speech、aac_speech_proto(含引擎目录 catalog.json)、aac_speech_worker、
#                                  models.lock、requirements/)
#   releases/<版本>/venvs/         这一版自己的虚拟环境:supervisor(管事的进程),加上 speech.toml 里真配了的每套依赖一个
#                                  (runtime:onnx、ct2…;要显卡的是 <runtime>-cuda)。几类工作进程用同一套依赖就共用一个
#   releases/<版本>/bin/aac-speech 用这一版的代码和虚拟环境跑命令
#   releases/<版本>/RELEASE        装完、自测过了才写;没有它的目录是没装完的,下次装时删掉
#   releases/<版本>/speech.toml.used  自测过了的那一刻 speech.toml 的样子(0600)。speech.toml 所有版本共用,新版本的设置
#                                  旧版本可能读不懂:rollback 先用上一版自己的代码读一遍,读不懂就不退,--restore-config 换回这一份
#   current  -> releases/<版本>    现用的那一版;previous -> 上一版(rollback 用)
#   bin/aac-speech                 命令的入口(转到 current)
#   data/                          clients.json(是钥匙)、instance.json、selftest.json、bench/。0700。uninstall 不删
#   models/<清单里的名字>/<散列>/   模型文件,从 --model-src 拷进来、按 models.lock 核过。**不下载**(12.5)。uninstall 不删
#                                  --model-src 可以给好几次:名字=DIR(名字是 models.lock 里的那一项或引擎名)给那一项,
#                                  光写 DIR 的给别的所有项。只拷 speech.toml 里配了的引擎用的;文件名带 / 的拷进子目录
#                                  按清单里这一项(每个文件的名字和散列)的散列前 12 位分开放:每一版按自己的清单找自己的那份,升级拷新模型不碰现用的;
#                                  哪一版都不用了的,删旧版本时一起删(models-prune)
#   samples/jfk.wav                量速度、自测用的公开样本(肯尼迪 1961 年就职演说,公有领域)
#   speech.toml                    设置。第一次装时从 speech.toml.example 生成,以后不动。0600。uninstall 不删
#
# 版本 = __version__ + 代码的散列;同一份代码再装是同一个目录。升级不在原地覆盖:新版本装进新目录,在那里跑金丝雀自测
# (selftest --canary,6.3),过了才把 current 指过去;没过就不动 current。模型也一样(见上面的 models/)。
# rollback 之前先用上一版自己的代码读一遍 speech.toml(读不懂就不退,说清楚是哪几块;--restore-config 换回上一版自测过的那份,
# 现在的那份留成 speech.toml.before-rollback),再按上一版自己的清单核一遍模型(models verify),对不上就不退
# (上一版的清单里没有的引擎只提一句:退回以后它不装,别的照常)。
# upgrade 自测没过时也用现用那一版的代码读一遍 speech.toml:读不懂就大声说(服务下次重起就起不来)和怎么换回去。
#
# --no-systemd:不写、不碰任何 systemd 单元(测试装法用)。不带它时 install 写 ~/.config/systemd/user/aac-speech.service,
# 要 --start 才 daemon-reload 并 enable --now;upgrade、rollback 只在单元是这个目录的、而且在跑时才 restart。
# 常驻还要 loginctl enable-linger(前门已经开过的话就不用再开);这个脚本不替你开。
set -euo pipefail
shopt -s inherit_errexit

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CMD="${1:-}"; shift || true
PREFIX="$HOME/srv/aac-speech"
MODEL_SRC=()
LISTEN=""
NAME=""
SAMPLE="$HERE/../app/src/main/assets/test/jfk.wav"
SYSTEMD=1
START=0
PURGE=0
RESTORE_CFG=0
USER_MODE=0
LOCAL_MODE=0
KEEP_RELEASES=3
PY="${PYTHON:-$(command -v python3.12 || command -v python3 || true)}"
UNIT_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
UNIT="$UNIT_DIR/aac-speech.service"

die() { echo "$*" >&2; exit 1; }
usage() { sed -n '2,9p' "$0" | sed 's/^# \{0,1\}//'; exit 2; }

while [ $# -gt 0 ]; do
  case "$1" in
    --prefix) PREFIX="$2"; shift 2 ;;
    --model-src) MODEL_SRC+=("$2"); shift 2 ;;
    --listen) LISTEN="$2"; shift 2 ;;
    --name) NAME="$2"; shift 2 ;;
    --sample) SAMPLE="$2"; shift 2 ;;
    --no-systemd) SYSTEMD=0; shift ;;
    --start) START=1; shift ;;
    --purge) PURGE=1; shift ;;
    --restore-config) RESTORE_CFG=1; shift ;;
    --user) USER_MODE=1; shift ;;
    --local) LOCAL_MODE=1; shift ;;
    --python) PY="$2"; shift 2 ;;
    -h|--help) usage ;;
    *) echo "不认识的参数:$1" >&2; usage ;;
  esac
done
[ -n "$CMD" ] || usage
umask 077

abspath() { (cd "$1" && pwd -P); }

abs_model_srcs() {   # --model-src 里的目录都换成绝对路径(名字=目录 的只换目录那一半)
  local i v name dir
  for i in "${!MODEL_SRC[@]}"; do
    v="${MODEL_SRC[$i]}"
    if [[ "$v" =~ ^([A-Za-z0-9][A-Za-z0-9_.-]*)=(.+)$ ]] && [ ! -d "$v" ]; then
      name="${BASH_REMATCH[1]}"; dir="${BASH_REMATCH[2]}"
      [ -d "$dir" ] || die "--model-src $name=$dir:没有这个目录"
      MODEL_SRC[$i]="$name=$(abspath "$dir")"
    else
      [ -d "$v" ] || die "--model-src $v:没有这个目录"
      MODEL_SRC[$i]="$(abspath "$v")"
    fi
  done
}

need_python() {
  [ -n "$PY" ] && [ -x "$(command -v "$PY")" ] || die "没有找到 python3.12(用 --python 指一个)"
  "$PY" -c 'import sys; sys.exit(0 if sys.version_info >= (3, 12) else 1)' || die "要 Python 3.12 以上:$PY"
}

helper() {   # 装的时候的帮手,只用标准库;-P:不把当前目录放进 sys.path
  PYTHONPATH="$HERE" PYTHONDONTWRITEBYTECODE=1 "$PY" -P -m aac_speech.installer "$@"
}

take_lock() {   # 同一个目录同时只许一个 install/upgrade/rollback/uninstall
  exec 9>"$PREFIX/.install.lock"
  flock -n 9 || die "另一个 install.sh 正在改 $PREFIX"
}

running_pids() {   # 用这个目录的设置跑着的服务(手起的和 systemd 起的都算)。只看,不动
  local pat
  pat="$(printf '%s' "--config $PREFIX/speech.toml serve" | sed 's/[][\.*^$]/\\&/g')"
  pgrep -f -- "$pat" 2>/dev/null || true
}

unit_is_ours() {   # 单元文件在,而且起的是这个目录的服务
  [ -f "$UNIT" ] && grep -qxF "ExecStart=$PREFIX/bin/aac-speech serve" "$UNIT"
}

point() {   # 原子地把 $PREFIX/$1 指到 $2
  ln -sfn "$2" "$PREFIX/.$1.new"
  mv -T "$PREFIX/.$1.new" "$PREFIX/$1"
}

make_venv() {   # make_venv <目录> <requirements 文件>;只装轮子,不在这台机器上编译
  local dir="$1" req="$2" extra=() flags
  # 依赖文件开头的 "# aac: require-hashes"(onnx-cuda.txt:不在 PyPI 上的轮子按地址 + 散列装)、"# aac: find-links https://…"
  # 交给 uv/pip。先收进变量:帮手出错(比如不是 https)就停,不带着半截参数往下装(复审:mapfile < <(…) 不看退出码)
  flags="$(helper req-flags --req "$req")" || die "$req 开头的 aac: 行不对(上面说了)"
  [ -z "$flags" ] || mapfile -t extra <<< "$flags"
  if command -v uv >/dev/null 2>&1; then
    UV_PYTHON_DOWNLOADS=never uv venv --quiet --python "$PY" "$dir"
    UV_PYTHON_DOWNLOADS=never uv pip install --quiet --only-binary :all: --python "$dir/bin/python" "${extra[@]}" -r "$req"
  else
    "$PY" -m venv "$dir"
    "$dir/bin/pip" install --quiet --disable-pip-version-check --only-binary=:all: "${extra[@]}" -r "$req"
  fi
}

write_release_bin() {   # 每一版自己的入口:用这一版的代码和虚拟环境;目录按真实路径算,current 中途改了也不串
  local rel="$1"
  mkdir -p "$rel/bin"
  cat > "$rel/bin/aac-speech" <<'EOF'
#!/usr/bin/env bash
# aac-speech:用这一版(releases/<版本>/)的代码和虚拟环境;设置是装的目录下的 speech.toml
R="$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd -P)"
P="$(cd "$R/../.." && pwd -P)"
umask 077
export PYTHONPATH="$R/code"
export PYTHONDONTWRITEBYTECODE=1
export HF_HUB_OFFLINE=1
exec "$R/venvs/supervisor/bin/python" -P -m aac_speech --config "$P/speech.toml" "$@"
EOF
  chmod 700 "$rel/bin/aac-speech"
}

write_prefix_bin() {
  mkdir -p "$PREFIX/bin"
  cat > "$PREFIX/bin/aac-speech" <<EOF
#!/usr/bin/env bash
# aac-speech 的入口:转到现用的那一版(current)
exec "$PREFIX/current/bin/aac-speech" "\$@"
EOF
  chmod 700 "$PREFIX/bin/aac-speech"
}

check_models() {   # 按 $1(这一版的清单)核 models/;不对而给了 --model-src 就从那里拷
  local lock="$1"
  local args=(models --config "$PREFIX/speech.toml" --lock "$lock") v
  for v in "${MODEL_SRC[@]}"; do args+=(--src "$v"); done
  echo "核模型(models.lock,每个文件算 SHA-256)…"
  helper "${args[@]}"
}

build_release() {   # 装一版到 releases/<版本>/,印出目录;已经装好的那一版不重装
  local ver rel fam req
  ver="$(helper version --src "$HERE")"
  rel="$PREFIX/releases/$ver"
  if [ -f "$rel/RELEASE" ]; then
    echo "版本目录已经有了:$rel" >&2
    echo "$rel"; return
  fi
  rm -rf "$rel"                                   # 上次没装完的
  mkdir -p "$rel/code" "$rel/venvs"
  local d
  for d in aac_speech aac_speech_proto aac_speech_worker; do
    (cd "$HERE" && find "$d" -name '*.py' -not -path '*/__pycache__/*' -print0 \
      | xargs -0 -I{} install -D -m 0644 {} "$rel/code/{}")
  done
  install -m 0644 "$HERE/aac_speech_proto/catalog.json" "$rel/code/aac_speech_proto/catalog.json"   # 引擎目录
  install -m 0644 "$HERE/models.lock" "$rel/code/models.lock"
  mkdir -p "$rel/code/requirements"
  install -m 0644 "$HERE"/requirements/*.txt "$rel/code/requirements/"
  echo "建虚拟环境 supervisor …" >&2
  make_venv "$rel/venvs/supervisor" "$HERE/requirements/supervisor.txt" >&2
  local venvs
  venvs="$(helper families --config "$PREFIX/speech.toml" --src "$HERE")" || die "speech.toml 里的工作进程配不出虚拟环境(上面说了哪个)"
  while IFS=$'\t' read -r fam req; do      # 一套依赖(runtime)加一种设备一个虚拟环境
    [ -n "$fam" ] || continue
    echo "建虚拟环境 $fam($(basename "$req"))…" >&2
    make_venv "$rel/venvs/$fam" "$req" >&2
  done <<< "$venvs"
  write_release_bin "$rel"
  echo "$rel"
}

selftest_release() {   # 在这一版里跑金丝雀(在临时目录里起一个一次性的节点,含 kill -9;不碰在跑的那个)
  local rel="$1"
  echo "自测:selftest --canary(这一版的代码和虚拟环境)…"
  if "$rel/bin/aac-speech" selftest --canary > "$rel/selftest.json" 2> "$rel/selftest.err"; then
    "$PY" - "$rel/selftest.json" <<'EOF'
import json, sys
r = json.load(open(sys.argv[1]))
for n in r.get("missingEngines") or []:
    print(f"  {n}: 没装上")
for n, e in (r.get("notChecked") or {}).items():
    print(f"  {n}: 没查({e.get('reason')}:没有那块卡或者显存不够;服务停着时跑 aac-speech selftest --canary 补上)")
for k, e in r["engines"].items():
    print(f"  {k}: selfTest {e['selfTest']}  diskClean {e.get('diskClean')}")
c = r["checks"]
ok = sum(1 for k, v in c.items() if (v == 0 if k == "orphanWorkers" else v is True))
print(f"  金丝雀命中 {r.get('canaryHits')}  检查 {ok}/{len(c)} 过(孤儿工作进程 {c.get('orphanWorkers')})")
EOF
    install -m 0600 "$PREFIX/speech.toml" "$rel/speech.toml.used"   # 这一版自测过的设置:rollback --restore-config 换回它
    printf 'version=%s\nselftest=ok\nat=%s\n' "$(basename "$rel")" "$(date -Is)" > "$rel/RELEASE"
    chmod 600 "$rel/RELEASE"
    return 0
  fi
  rm -f "$rel/RELEASE"                            # 以前过过、这次没过的,也不再算好的(rollback 不会指过来)
  echo "自测没过(只有数字的报告:$rel/selftest.json,出错信息:$rel/selftest.err);current 没动" >&2
  "$PY" -c 'import json,sys; r=json.load(open(sys.argv[1])); print("  没装上的引擎:", r.get("missingEngines"), " 检查:", r.get("checks"))' \
    "$rel/selftest.json" >&2 2>/dev/null || true
  return 1
}

warn_config_for_current() {   # upgrade 没过、current 没动:现用的那一版还读得懂现在的 speech.toml 吗
  local cur rc=0
  cur="$(readlink -f "$PREFIX/current" 2>/dev/null || true)"
  [ -n "$cur" ] && [ -d "$cur" ] || return 0
  helper config-check --release "$cur" --config "$PREFIX/speech.toml" || rc=$?
  [ "$rc" = 1 ] || return 0
  echo "注意:现用的那一版($(basename "$cur"))读不懂现在的 speech.toml(上面列了是哪几块)。" >&2
  echo "  在跑的服务还用着它起来时读的设置,可下次重起(或者开机)就起不来。要么修好新版再 upgrade,要么把设置换回去:" >&2
  if [ -f "$cur/speech.toml.used" ]; then
    echo "    cp -p $PREFIX/speech.toml $PREFIX/speech.toml.new && cp -p $cur/speech.toml.used $PREFIX/speech.toml" >&2
  else
    echo "    手动去掉上面那几块(这一版装的时候还没有留设置的底 speech.toml.used)" >&2
  fi
}

config_for_prev() {   # rollback 之前:上一版($1)读得懂 speech.toml 吗。CFG_PREV = 退回以后用的那份设置
  local prev="$1" rc=0
  CFG_PREV="$PREFIX/speech.toml"
  helper config-check --release "$prev" --config "$PREFIX/speech.toml" || rc=$?
  [ "$rc" = 0 ] && return 0
  [ "$rc" = 1 ] || die "查不了上一版读不读得懂 speech.toml(上面说了为什么);没有退回"
  if [ ! -f "$prev/speech.toml.used" ]; then
    die "上一版读不懂现在的 speech.toml(上面列了是哪几块);没有退回。它装的时候还没有留设置的底,手动去掉那几块再 rollback"
  fi
  [ "$RESTORE_CFG" = 1 ] || die "上一版读不懂现在的 speech.toml(上面列了是哪几块);没有退回。
加 --restore-config 换回上一版自测过的那份($prev/speech.toml.used;现在这份留成 speech.toml.before-rollback),或者手动去掉那几块"
  # 放在 speech.toml 旁边(里面的相对路径 data/、models/ 按设置文件所在的目录解开);模型核过了才真的换(swap_config_for_prev)
  CFG_PREV="$PREFIX/.speech.toml.rollback"
  install -m 0600 "$prev/speech.toml.used" "$CFG_PREV"
  helper config-check --release "$prev" --config "$CFG_PREV" || { rm -f "$CFG_PREV"; die "上一版自测过的那份它也读不懂了;没有退回"; }
}

swap_config_for_prev() {
  [ "$CFG_PREV" != "$PREFIX/speech.toml" ] || return 0
  install -m 0600 "$PREFIX/speech.toml" "$PREFIX/speech.toml.before-rollback"
  mv -f "$CFG_PREV" "$PREFIX/speech.toml"
  echo "speech.toml 换回了上一版自测过的那份;现在这份留在 $PREFIX/speech.toml.before-rollback"
}

switch_to() {   # current -> $1,原来的 current 记成 previous
  local rel="$1" cur
  cur="$(readlink "$PREFIX/current" 2>/dev/null || true)"
  if [ -n "$cur" ] && [ "$cur" != "$rel" ]; then point previous "$cur"; fi
  point current "$rel"
  echo "current -> $rel"
}

prune_releases() {   # 留 current、previous 和最新的几版,别的删掉
  local cur prev keep=0 r
  cur="$(readlink -f "$PREFIX/current" 2>/dev/null || true)"
  prev="$(readlink -f "$PREFIX/previous" 2>/dev/null || true)"
  while read -r r; do
    [ -n "$r" ] || continue
    r="$(dirname "$r")"
    if [ "$r" = "$cur" ] || [ "$r" = "$prev" ]; then continue; fi
    keep=$((keep + 1))
    if [ "$keep" -gt $((KEEP_RELEASES - 2)) ]; then rm -rf "$r"; echo "删了旧版本:$(basename "$r")"; fi
  done < <(ls -1t "$PREFIX"/releases/*/RELEASE 2>/dev/null || true)
  for r in "$PREFIX"/releases/*/; do              # 自测没过、没装完的
    r="${r%/}"
    [ -d "$r" ] && [ ! -f "$r/RELEASE" ] && [ "$r" != "$cur" ] && [ "$r" != "$prev" ] || continue
    rm -rf "$r"; echo "删了没过自测的版本:$(basename "$r")"
  done
  local locks=()                                  # 留下的版本还用着的模型留着,别的删
  for r in "$PREFIX"/releases/*/code/models.lock; do
    [ -f "$r" ] && locks+=(--lock "$r")
  done
  [ "${#locks[@]}" -eq 0 ] || helper models-prune --config "$PREFIX/speech.toml" "${locks[@]}"
}

copy_sample() {
  mkdir -p "$PREFIX/samples"
  if [ -f "$PREFIX/samples/jfk.wav" ]; then return; fi
  if [ -f "$SAMPLE" ]; then
    install -m 0644 "$SAMPLE" "$PREFIX/samples/jfk.wav"
  else
    echo "没有公开样本 $SAMPLE:自测和量速度改用合成的声音" >&2
  fi
}

write_unit() {
  if [ -f "$UNIT" ] && ! unit_is_ours; then
    die "$UNIT 已经有了,起的是别的目录;不覆盖。要换目录先在原来的目录 uninstall"
  fi
  mkdir -p "$UNIT_DIR"
  sed -e "s#@PREFIX@#$PREFIX#g" "$HERE/aac-speech.service" > "$UNIT.new"
  chmod 644 "$UNIT.new"
  mv -f "$UNIT.new" "$UNIT"
  echo "写了单元文件:$UNIT"
  if [ "$START" = 1 ]; then
    systemctl --user daemon-reload
    systemctl --user enable --now aac-speech.service
  else
    echo "要常驻:systemctl --user daemon-reload && systemctl --user enable --now aac-speech.service"
  fi
}

restart_if_running() {
  if [ "$SYSTEMD" = 1 ] && unit_is_ours && systemctl --user is-active --quiet aac-speech.service; then
    systemctl --user restart aac-speech.service
    echo "重起了 aac-speech.service"
    return
  fi
  local pids
  pids="$(running_pids)"
  [ -z "$pids" ] || echo "这个目录的服务在跑(pid $(echo $pids)),要重起它才用上 current 指的那一版" >&2
}

case "$CMD" in
  install)
    [ "$USER_MODE" = 1 ] && [ "$LOCAL_MODE" = 1 ] || \
      die "这一版只做本机节点的用户服务:install --user --local(远程节点、系统用户、/opt 是 S1 以后的)"
    need_python
    abs_model_srcs
    mkdir -p "$PREFIX"; PREFIX="$(abspath "$PREFIX")"; chmod 700 "$PREFIX"
    take_lock
    [ ! -e "$PREFIX/current" ] || die "已经装过了($PREFIX/current);换代码用 upgrade"
    mkdir -p "$PREFIX/data" "$PREFIX/models" "$PREFIX/releases"
    chmod 700 "$PREFIX/data" "$PREFIX/models"
    cfgargs=(write-config --example "$HERE/speech.toml.example" --out "$PREFIX/speech.toml")
    [ -z "$LISTEN" ] || cfgargs+=(--listen "$LISTEN")
    [ -z "$NAME" ] || cfgargs+=(--name "$NAME")
    helper "${cfgargs[@]}"
    copy_sample
    check_models "$HERE/models.lock"
    REL="$(build_release)"
    write_prefix_bin
    selftest_release "$REL" || exit 1
    switch_to "$REL"
    if [ "$SYSTEMD" = 1 ]; then write_unit; else echo "--no-systemd:没有写单元文件"; fi
    [ -e "$PREFIX/data/clients.json" ] || echo "还没有本机登记:$PREFIX/bin/aac-speech enrol --local"
    echo "装好了:$REL"
    ;;
  upgrade)
    need_python
    abs_model_srcs
    [ -d "$PREFIX" ] || die "没有装过:$PREFIX"
    PREFIX="$(abspath "$PREFIX")"
    take_lock
    [ -e "$PREFIX/current" ] || die "没有装过(没有 $PREFIX/current);先 install"
    copy_sample
    check_models "$HERE/models.lock"              # 新版的清单;模型变了要给 --model-src(拷进新的散列子目录,现用的不动)
    REL="$(build_release)"
    if [ "$(readlink -f "$PREFIX/current")" = "$REL" ]; then echo "已经是这一版了:$(basename "$REL")"; exit 0; fi
    selftest_release "$REL" || { warn_config_for_current; exit 1; }
    write_prefix_bin
    switch_to "$REL"
    if [ "$SYSTEMD" = 1 ] && unit_is_ours; then sed -e "s#@PREFIX@#$PREFIX#g" "$HERE/aac-speech.service" > "$UNIT"; \
      systemctl --user daemon-reload; fi
    restart_if_running
    prune_releases
    echo "升级好了:$(basename "$REL")(退回:install.sh rollback)"
    ;;
  rollback)
    [ -d "$PREFIX" ] || die "没有装过:$PREFIX"
    PREFIX="$(abspath "$PREFIX")"
    take_lock
    PREV="$(readlink "$PREFIX/previous" 2>/dev/null || true)"
    [ -n "$PREV" ] && [ -f "$PREV/RELEASE" ] || die "没有可以退回的上一版"
    need_python
    echo "用上一版自己的代码读 speech.toml…"
    config_for_prev "$PREV"
    echo "按上一版自己的清单核模型…"
    helper models --config "$CFG_PREV" --lock "$PREV/code/models.lock" --lock-missing-ok || \
      { [ "$CFG_PREV" = "$PREFIX/speech.toml" ] || rm -f "$CFG_PREV"
        die "上一版要的模型对不上(上面印了哪个文件);没有退回。用 upgrade --model-src 补上再试"; }
    swap_config_for_prev
    switch_to "$PREV"                               # 现在这版成了 previous,再 rollback 一次就回来
    restart_if_running
    ;;
  status)
    [ -d "$PREFIX" ] || die "没有装过:$PREFIX"
    PREFIX="$(abspath "$PREFIX")"
    echo "装在:$PREFIX"
    echo "current  -> $(basename "$(readlink "$PREFIX/current" 2>/dev/null || echo 没有)")"
    echo "previous -> $(basename "$(readlink "$PREFIX/previous" 2>/dev/null || echo 没有)")"
    echo "版本目录:"
    for r in "$PREFIX"/releases/*/; do
      [ -d "$r" ] || continue
      if [ -f "$r/RELEASE" ]; then st="自测过了 $(sed -n 's/^at=//p' "$r/RELEASE")"
      elif [ -f "$r/selftest.json" ]; then st="自测没过(不会换过去;下次升级时删掉)"
      else st="没装完"; fi
      echo "  $(basename "$r")  $st  venvs: $(ls -1 "$r/venvs" 2>/dev/null | tr '\n' ' ')"
    done
    echo "speech.toml:$(stat -c '%a' "$PREFIX/speech.toml" 2>/dev/null || echo 没有)  data/:$(stat -c '%a' "$PREFIX/data" 2>/dev/null || echo 没有)"
    if [ -x "$PREFIX/bin/aac-speech" ] && [ -e "$PREFIX/current" ]; then
      echo "模型(models verify):"
      "$PREFIX/bin/aac-speech" models verify | sed 's/^/  /' || true
    fi
    if [ "$SYSTEMD" = 1 ] && unit_is_ours; then
      echo "单元文件:$UNIT($(systemctl --user is-active aac-speech.service 2>/dev/null || true))"
    elif [ -f "$UNIT" ]; then
      echo "单元文件:$UNIT(不是这个目录的)"
    else
      echo "单元文件:没有"
    fi
    PIDS="$(running_pids)"
    if [ -n "$PIDS" ]; then
      echo "在跑:pid $(echo $PIDS)"
      "$PREFIX/bin/aac-speech" status 2>&1 | sed 's/^/  /' || true
    else
      echo "在跑:没有"
    fi
    ;;
  uninstall)
    [ -d "$PREFIX" ] || die "没有装过:$PREFIX"
    PREFIX="$(abspath "$PREFIX")"
    [ -d "$PREFIX/releases" ] || [ -f "$PREFIX/speech.toml" ] || die "$PREFIX 不像是 aac-speech 装的目录,不动"
    take_lock
    if [ "$SYSTEMD" = 1 ] && unit_is_ours; then
      systemctl --user disable --now aac-speech.service || true
      rm -f "$UNIT"
      systemctl --user daemon-reload || true
      echo "停了并删了单元文件:$UNIT"
    fi
    PIDS="$(running_pids)"
    [ -z "$PIDS" ] || die "这个目录的服务还在跑(pid $(echo $PIDS));先停掉它再 uninstall"
    rm -rf "$PREFIX/releases" "$PREFIX/bin" "$PREFIX/samples"
    rm -f "$PREFIX/current" "$PREFIX/previous" "$PREFIX/.current.new" "$PREFIX/.previous.new"
    if [ "$PURGE" = 1 ]; then
      rm -rf "$PREFIX/data" "$PREFIX/models" "$PREFIX/speech.toml" "$PREFIX/speech.toml.before-rollback" \
        "$PREFIX/speech.toml.new" "$PREFIX/.speech.toml.rollback"
      rm -f "$PREFIX/.install.lock"
      rmdir "$PREFIX" 2>/dev/null || true
      echo "全删了(--purge):$PREFIX"
    else
      rm -f "$PREFIX/.install.lock"
      echo "删了代码和虚拟环境;留着 data/(钥匙、自测结果)、models/、speech.toml。全删加 --purge"
    fi
    ;;
  *)
    usage ;;
esac
