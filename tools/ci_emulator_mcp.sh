#!/usr/bin/env bash
# 在 GitHub Actions 的 ubuntu runner 上起一台真 Android 模拟器，把 MCP 服务整套打一遍。
#
# 模拟器不是「近似」：它跑的是真正的 Android 框架 + 真 logcat + 真 Binder，
# 唯一差别是没有厂商 ROM 的那些限制（比如 MagicOS 关 AP 日志）。
#
# 这个脚本最核心的一条纪律：**任何可能阻塞的外部命令都必须有超时**。
# 前几轮踩过的坑：
#   - wait-for-device 不带 timeout，设备不上线就永远等，job 撞 40 分钟上限被 cancel；
#   - `yes | sdkmanager` 在 pipefail 下必炸（yes 收到 SIGPIPE 返回 141）；
#   - sdkmanager 下载写进文件后完全不回显，卡住时 job 看起来「一片安静」，
#     结果一个 job 挂了 8 小时才被人发现（进度心跳因此加到下面 install_pkgs 里）。
set -uo pipefail

APK="${1:-app/build/outputs/apk/debug/app-debug.apk}"
PKG=dev.loglens
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
AVD=loglens_ci
PORT=8765
TOKEN=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef
EMU_LOG=/tmp/emu.log
SDK_LOG=/tmp/sdk.log
ADB=""
EMU_PID=""

T0=$(date +%s)
log()   { printf '[emu] +%ds %s\n' $(( $(date +%s) - T0 )) "$*"; }
head_() { printf '\n[emu] ===== %s ===== (+%ds)\n' "$*" $(( $(date +%s) - T0 )); }
el()    { echo $(( $(date +%s) - T0 )); }

# 所有 adb 调用都走这里：传秒数 + 参数。半死的 adb server 会让裸 adb 无限期挂着。
adbt() { local t=$1; shift; timeout "$t" "$ADB" "$@"; }

dump_diag() {
  head_ "诊断：logcat 尾部"
  [ -n "$ADB" ] && adbt 20 logcat -d -t 120 2>/dev/null | tail -40
  head_ "诊断：MCP 配置（含 last_error）"
  [ -n "$ADB" ] && adbt 15 shell run-as "$PKG" cat shared_prefs/loglens_mcp.xml 2>&1 | head -20
  head_ "诊断：设备监听端口"
  [ -n "$ADB" ] && adbt 15 shell 'cat /proc/net/tcp /proc/net/tcp6 2>/dev/null | awk "NR>1 {print \$2}" | head -20'
  head_ "诊断：App 进程"
  [ -n "$ADB" ] && adbt 15 shell ps -A 2>/dev/null | grep -i "$PKG"
  [ -n "$ADB" ] && adbt 15 shell ps -A 2>/dev/null | grep -i mcp
  head_ "诊断：emulator 日志尾部"
  tail -30 "$EMU_LOG" 2>/dev/null
  head_ "诊断：avdmanager 日志尾部"
  tail -30 /tmp/avd.log 2>/dev/null
  head_ "诊断：sdkmanager 日志尾部"
  tail -15 "$SDK_LOG" 2>/dev/null
  head_ "诊断：磁盘"
  df -h /home /tmp 2>/dev/null | tail -3
}

die() { printf '\n[emu][FAIL] %s\n' "$*"; dump_diag; exit 1; }
trap 'rc=$?; printf "\n[emu] 脚本在第 %ds 退出，退出码 %s\n" "$(el)" "$rc"' EXIT

# ---------- 0. 环境 ----------
head_ "环境"
log "APK=$APK"
log "SDK=$SDK"
[ -n "$SDK" ] || die "ANDROID_SDK_ROOT / ANDROID_HOME 都没设"
[ -f "$APK" ] || die "APK 不存在：$APK"
log "APK 大小 $(stat -c%s "$APK") 字节"
if [ -e /dev/kvm ]; then
  log "/dev/kvm 存在"
  ls -l /dev/kvm
  sudo chmod 666 /dev/kvm 2>/dev/null || true
  ls -l /dev/kvm
else
  die "没有 /dev/kvm：这台 runner 不支持硬件加速，软件模拟跑 40 分钟也起不来"
fi
log "cpu 虚拟化标志行数 $(grep -cE 'vmx|svm' /proc/cpuinfo)"
log "nproc=$(nproc)"
free -m | head -2
df -h /home /tmp | tail -2

# ---------- 1. 装 emulator / platform-tools / 系统镜像 ----------
head_ "准备 emulator 与系统镜像"
SM="$SDK/cmdline-tools/latest/bin/sdkmanager"
AM="$SDK/cmdline-tools/latest/bin/avdmanager"
[ -x "$SM" ] || die "找不到 sdkmanager：$SM"
[ -x "$AM" ] || die "找不到 avdmanager：$AM"

# 镜像优先挑已有；没有就装 ATD（专为 CI 的小镜像，体积约 1/3、启动快很多，不带 GMS——
# 本 App 不依赖 GMS）。ATD 装不上再退回常规 google_apis 镜像。
pick_image() {
  local d
  for d in "$SDK/system-images"/*/*/*; do
    [ -d "$d" ] || continue
    local rel="${d#"$SDK/system-images/"}"
    local api="${rel%%/*}"; local rest="${rel#*/}"; local tag="${rest%%/*}"
    case "$api$tag" in
      *aosp_atd*|*google_atd*) echo "system-images;$rel"; return 0;;
    esac
  done
  for d in "$SDK/system-images"/*/*/*; do
    [ -d "$d" ] || continue
    echo "system-images;${d#"$SDK/system-images/"}"
    return 0
  done
  return 1
}

# 装包时每 20 秒打一次心跳，保证 job 日志里永远有进展；超过 1200 秒直接判失败，
# 不允许再出现「静默挂 8 小时」。
install_pkgs() {
  local -a pkgs=("$@")
  local start; start=$(date +%s)
  ( "$SM" --sdk_root="$SDK" "${pkgs[@]}" >> "$SDK_LOG" 2>&1 ) &
  local pid=$!
  while kill -0 "$pid" 2>/dev/null; do
    sleep 20
    local spent=$(( $(date +%s) - start ))
    log "sdkmanager 仍在装 [${pkgs[*]}]：已 ${spent}s，日志 $(stat -c%s "$SDK_LOG" 2>/dev/null || echo 0) 字节，SDK 体积 $(du -sm "$SDK" 2>/dev/null | cut -f1) MB"
    if [ "$spent" -ge 1200 ]; then
      log "装包已超过 1200 秒，判定卡死，放弃"
      kill -9 "$pid" 2>/dev/null
      return 1
    fi
  done
  wait "$pid"
}

# 接受许可（不关心退出码；pipefail 已脱）
( set +o pipefail; yes | timeout 240 "$SM" --sdk_root="$SDK" --licenses >/dev/null 2>&1 )

[ -x "$SDK/emulator/emulator" ] || install_pkgs emulator || die "emulator 装不上"
[ -x "$SDK/platform-tools/adb" ] || install_pkgs platform-tools || die "platform-tools 装不上"

IMG=$(pick_image) || IMG=""
if [ -z "$IMG" ]; then
  log "runner 上没有任何系统镜像，先装 ATD（小镜像）"
  if install_pkgs "system-images;android-33;aosp_atd;x86_64"; then
    IMG="system-images;android-33;aosp_atd;x86_64"
  else
    log "ATD 装不上，退回 google_apis"
    install_pkgs "system-images;android-33;google_apis;x86_64" || die "系统镜像装不上"
    IMG="system-images;android-33;google_apis;x86_64"
  fi
fi
log "使用镜像：$IMG"
[ -x "$SDK/emulator/emulator" ] || die "emulator 可执行文件仍不存在"
ADB="$SDK/platform-tools/adb"
[ -x "$ADB" ] || die "adb 不存在"
timeout 30 "$ADB" version | head -1
timeout 30 "$ADB" kill-server >/dev/null 2>&1

# ---------- 2. 建 AVD 并启动 ----------
head_ "建 AVD"
# avdmanager 的输出必须自己单独落盘：上一版它和 sdkmanager 的下载进度挤在同一个
# $SDK_LOG 里，失败时 tail 出来的全是 "[===  ] 34% Unzipping..."，真正的原因一个字看不见。
# 参数组合做三次尝试：不同镜像/不同 cmdline-tools 版本对 --abi、-d 的接受度不一样，
# 与其一轮一轮试，不如一次把三种都试完，一次 run 就能定位。
AVD_LOG=/tmp/avd.log
: > "$AVD_LOG"
AVD_DIR="$HOME/.android/avd"
clean_avd() { rm -rf "$AVD_DIR/$AVD.avd" "$AVD_DIR/$AVD.ini"; }
# avdmanager 根本没有 --sdk_root 这个参数（那是 sdkmanager 的），
# 传了它会直接 Error: Flag '--sdk_root=...' is not a valid global flag 然后退出 1 ——
# 这就是前 4 轮一直死在这里的真正原因。它只认 ANDROID_SDK_ROOT / ANDROID_HOME 环境变量。
export ANDROID_SDK_ROOT="$SDK"
export ANDROID_HOME="$SDK"
try_avd() {
  printf '\n--- 尝试: create avd %s\n' "$*" >> "$AVD_LOG"
  ( set +o pipefail
    echo no | timeout 180 "$AM" create avd -n "$AVD" "$@" --force ) >> "$AVD_LOG" 2>&1
}
AVD_RC=1
try_avd -k "$IMG" --abi x86_64 && AVD_RC=0
if [ "$AVD_RC" -ne 0 ]; then
  clean_avd; try_avd -k "$IMG" && AVD_RC=0
fi
if [ "$AVD_RC" -ne 0 ]; then
  clean_avd; try_avd -k "$IMG" -d pixel_5 && AVD_RC=0
fi
log "avdmanager 退出码=$AVD_RC"
tail -30 "$AVD_LOG"
[ "$AVD_RC" -eq 0 ] || die "avdmanager 三种参数组合都没建成 AVD（原文见上）"
[ -f "$AVD_DIR/$AVD.avd/config.ini" ] || die "AVD 目录没建出来：$AVD_DIR/$AVD.avd"
log "AVD 已建：$(grep -E 'image.sysdir|abi.type|hw.cpu.arch' "$AVD_DIR/$AVD.avd/config.ini" | tr '\n' ' ')"

head_ "启动模拟器"
nohup "$SDK/emulator/emulator" -avd "$AVD" \
  -no-window -no-audio -no-boot-anim -no-snapshot \
  -gpu swiftshader_indirect -accel on -memory 2048 -cores 2 \
  -netdelay none -netspeed full -camera-back none -camera-front none \
  -skip-adb-auth -no-metrics \
  > "$EMU_LOG" 2>&1 &
EMU_PID=$!
log "emulator pid=$EMU_PID"
sleep 12
kill -0 "$EMU_PID" 2>/dev/null || { head_ "emulator 12 秒内退出，原始日志"; tail -40 "$EMU_LOG"; die "emulator 起不来"; }
log "emulator 仍在运行，日志尾部："
tail -5 "$EMU_LOG"

head_ "等设备上线（wait-for-device 最多 180 秒）"
timeout 180 "$ADB" wait-for-device \
  || { head_ "wait-for-device 超时，emulator 日志"; tail -40 "$EMU_LOG"; die "设备一直没上线"; }
log "设备已上线，开始等 boot_completed（最多 480 秒）"

BOOTED=""
for i in $(seq 1 96); do
  b=$(adbt 15 shell getprop sys.boot_completed 2>/dev/null | tr -d '\r\n')
  if [ "$b" = "1" ]; then BOOTED=1; log "boot_completed 于第 ${i} 次轮询（约 $((i*5)) 秒）"; break; fi
  if [ $((i % 6)) -eq 0 ]; then
    log "第 $((i*5)) 秒仍未 boot（getprop='$b'），emulator 日志尾："
    tail -3 "$EMU_LOG"
    kill -0 "$EMU_PID" 2>/dev/null || { tail -40 "$EMU_LOG"; die "boot 期间 emulator 退出了"; }
  fi
  sleep 5
done
[ -n "$BOOTED" ] || { tail -40 "$EMU_LOG"; die "等了 480 秒还没 boot_completed"; }

adbt 20 shell getprop ro.build.version.release | sed 's/^/[emu] Android 版本 /'
adbt 20 shell getprop ro.build.version.sdk | sed 's/^/[emu] API /'
adbt 20 shell settings put global window_animation_scale 0 >/dev/null 2>&1
adbt 20 shell settings put global transition_animation_scale 0 >/dev/null 2>&1
adbt 20 shell settings put global animator_duration_scale 0 >/dev/null 2>&1
adbt 20 shell input keyevent 82 >/dev/null 2>&1
log "boot 完成，总耗时 $(el) 秒"

# ---------- 3. 装包 ----------
head_ "安装 APK"
timeout 300 "$ADB" install -r -g "$APK" 2>&1 | tail -5
adbt 30 shell pm list packages 2>/dev/null | grep -qx "package:$PKG" || die "装完看不到 $PKG"

head_ "授 READ_LOGS（development 权限，adb 可以给）"
adbt 30 shell pm grant "$PKG" android.permission.READ_LOGS 2>&1 | tail -2
adbt 40 shell dumpsys package "$PKG" 2>/dev/null | grep -i "READ_LOGS" | head -3

# ---------- 4. 预置 MCP 配置（debug 包可 run-as） ----------
head_ "写 MCP 配置（enabled / port / lan / token）"
cat > /tmp/loglens_mcp.xml <<XML
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="enabled" value="true" />
    <boolean name="lan" value="true" />
    <int name="port" value="$PORT" />
    <string name="token">$TOKEN</string>
</map>
XML
timeout 60 "$ADB" push /tmp/loglens_mcp.xml /data/local/tmp/loglens_mcp.xml >/dev/null || die "push prefs 失败"
adbt 30 shell run-as "$PKG" mkdir -p shared_prefs || die "run-as mkdir 失败"
adbt 30 shell run-as "$PKG" cp /data/local/tmp/loglens_mcp.xml shared_prefs/loglens_mcp.xml || die "run-as cp 失败"
adbt 30 shell run-as "$PKG" cat shared_prefs/loglens_mcp.xml | head -8

# ---------- 5. 往 logcat 里放一条「像真的」的崩溃 ----------
head_ "注入一条可控崩溃（供 list_crashes / get_crash 验）"
STACK1="	at com.example.cifake.MainActivity.onCreate(MainActivity.kt:17)"
STACK2="	at android.app.Activity.performCreate(Activity.java:8051)"
adbt 20 shell log -p F -t AndroidRuntime "FATAL EXCEPTION: main"
adbt 20 shell log -p F -t AndroidRuntime "Process: com.example.cifake, PID: 4321"
adbt 20 shell log -p F -t AndroidRuntime "java.lang.IllegalStateException: ci fake crash marker"
adbt 20 shell log -p F -t AndroidRuntime "$STACK1"
adbt 20 shell log -p F -t AndroidRuntime "$STACK2"
adbt 20 logcat -d -s AndroidRuntime -t 10 2>/dev/null | tail -8

# ---------- 6. 起 MCP 服务 ----------
head_ "启动 McpService"
adbt 40 shell am start-foreground-service -n "$PKG/.service.McpService" 2>&1 | tail -3
sleep 4
adbt 20 shell ps -A 2>/dev/null | grep -i "$PKG" || log "ps 里没找到 $PKG 进程（继续看端口）"

head_ "adb forward + 等端口"
timeout 30 "$ADB" forward "tcp:$PORT" "tcp:$PORT" || die "adb forward 失败"
HEALTH=""
for i in $(seq 1 30); do
  h=$(curl -s -m 3 "http://127.0.0.1:$PORT/health" 2>/dev/null)
  if [ -n "$h" ]; then HEALTH="$h"; log "第 ${i} 次探测拿到 /health：$h"; break; fi
  if [ $((i % 5)) -eq 0 ]; then
    log "第 $((i*2)) 秒还没响应，端口快照："
    adbt 15 shell 'cat /proc/net/tcp6 2>/dev/null | head -5'
  fi
  sleep 2
done
[ -n "$HEALTH" ] || die "等了 60 秒 /health 仍是空的（服务没起来或没监听）"

head_ "鉴权边界：无 token 必须被拒"
code=$(curl -s -o /tmp/noauth.txt -w '%{http_code}' -m 5 \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"ping"}' \
  "http://127.0.0.1:$PORT/mcp")
log "无 token 的 HTTP 状态=$code body=$(head -c 160 /tmp/noauth.txt)"
[ "$code" = "401" ] || die "无 token 居然不是 401（是 $code），鉴权边界破了"

# ---------- 7. 13 个工具 ----------
head_ "跑 13 个工具"
timeout 300 python3 tools/mcp_probe.py --base "http://127.0.0.1:$PORT" --token "$TOKEN" --json /tmp/mcp_probe.json
PROBE=$?
log "probe 退出码=$PROBE"

if [ "$PROBE" -ne 0 ]; then
  dump_diag
  exit "$PROBE"
fi

head_ "全部通过"
log "13 个工具 + 鉴权边界 + 真设备启动流程，全绿，总耗时 $(el) 秒"
exit 0
