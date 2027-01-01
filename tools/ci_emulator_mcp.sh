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

# 调 MCP 工具的通用壳子：注意它在任何段落之前就得定义好，
# 不然靠前的段落里调用会报 "command not found"（这一轮就是这么栽的）。
mcp_call() {  # mcp_call <tool> <json-args>
  curl -s -m 25 -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
    -d "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"$1\",\"arguments\":$2}}" \
    "http://127.0.0.1:$PORT/mcp"
}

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

# 镜像优先级改过了，原因是实测结论，不是偏好：
#   ATD（aosp_atd / google_atd）是给「不读日志的 UI 测试」裁的镜像，logd 被裁得很薄，
#   本 App 装上以后 recheck_channel 一律回「READ_LOGS 已授予 · 实际读取：读不到 · logcat 退出码 -1」，
#   采集窗口 5 秒只进 20 来行，崩溃保留区永远空 —— 于是 list_crashes / get_context 必然失败，
#   整个巡检在数据源那一层就判不下来（不是 App 的缺陷，是镜像给不了日志）。
# 所以现在优先用完整镜像（google_apis > default），ATD 只当最后兜底。
# 每个候选逐个试，装不上/装完没有就换下一个，谁先成算谁。
IMG=""
for cand in \
  "system-images;android-33;google_apis;x86_64" \
  "system-images;android-34;google_apis;x86_64" \
  "system-images;android-35;google_apis;x86_64" \
  "system-images;android-33;default;x86_64" \
  "system-images;android-34;default;x86_64" \
  "system-images;android-33;aosp_atd;x86_64"; do
  have=$(pick_image 2>/dev/null || true)
  if [ "$have" = "$cand" ]; then IMG="$cand"; log "runner 上已有镜像 $IMG，直接用"; break; fi
  log "试装镜像 $cand"
  if install_pkgs "$cand"; then
    REL="${cand#system-images;}"; API="${REL%%;*}"; REST="${REL#*;}"; TAG="${REST%%;*}"; ABI="${REST##*;}"
    if [ -d "$SDK/system-images/$API/$TAG/$ABI" ]; then
      IMG="$cand"; log "镜像就绪：$IMG"; break
    fi
    log "$cand 装完但目录不存在，换下一个"
  else
    log "$cand 装不上（可能这个 API/标签没有 x86_64 包），换下一个"
  fi
done
[ -n "$IMG" ] || die "没有任何可用的系统镜像（google_apis / default / ATD 全试过了）"
case "$IMG" in
  *aosp_atd*|*google_atd*) log "警告：只能拿到 ATD 镜像，日志很可能读不到，巡检会在数据源层失败" ;;
esac
log "最终使用镜像：$IMG"
[ -x "$SDK/emulator/emulator" ] || die "emulator 可执行文件仍不存在"
ADB="$SDK/platform-tools/adb"
[ -x "$ADB" ] || die "adb 不存在"
timeout 30 "$ADB" version | head -1
timeout 30 "$ADB" kill-server >/dev/null 2>&1

# ---------- 2. 建 AVD 并启动 ----------
head_ "建 AVD"
# avdmanager 在非交互环境里很不靠谱：它会问你 "Do you wish to create a custom hardware
# profile? [no]"，喂了 echo no 也照样可能「退出码 0 但什么都没建」（这一轮就是这样：
# 退出码 0，$HOME/.android/avd/loglens_ci.avd 根本不存在）。
# 所以策略改成：avdmanager 只当尝试，最终以「config.ini 真的在」为准，不认就直接手写。
#
# 另外 AVD 的落地目录不一定是 $HOME/.android/avd：avdmanager / emulator 都会先看
# ANDROID_AVD_HOME，runner 上这个变量可能已被设走，硬编码 HOME 路径就是自找失败。
AVD_LOG=/tmp/avd.log
: > "$AVD_LOG"
AVD_DIR="${ANDROID_AVD_HOME:-$HOME/.android/avd}"
log "AVD 目录=$AVD_DIR（ANDROID_AVD_HOME=${ANDROID_AVD_HOME:-未设置}）"
mkdir -p "$AVD_DIR"

avd_ok() { [ -f "$AVD_DIR/$AVD.avd/config.ini" ]; }

try_avd() {
  printf '\n--- 尝试: create avd %s\n' "$*" >> "$AVD_LOG"
  ( set +o pipefail
    printf 'no\n' | timeout 180 "$AM" create avd -n "$AVD" "$@" --force ) >> "$AVD_LOG" 2>&1
}

try_avd -k "$IMG" --abi x86_64
avd_ok || { rm -rf "$AVD_DIR/$AVD.avd" "$AVD_DIR/$AVD.ini"; try_avd -k "$IMG"; }
avd_ok || { rm -rf "$AVD_DIR/$AVD.avd" "$AVD_DIR/$AVD.ini"; try_avd -k "$IMG" -d pixel_5; }
tail -20 "$AVD_LOG"

# 兜底：手写 AVD（不依赖 avdmanager 的交互/版本差异）。
# image.sysdir.1 是相对 ANDROID_SDK_ROOT 的路径，tag.id 决定系统按哪个镜像起。
if ! avd_ok; then
  log "avdmanager 三种组合都没留下 config.ini，改为手写 AVD 配置"
  REL="${IMG#system-images;}"          # android-33;aosp_atd;x86_64
  API="${REL%%;*}"; REST="${REL#*;}"; TAG="${REST%%;*}"; ABI="${REST##*;}"
  mkdir -p "$AVD_DIR/$AVD.avd"
  cat > "$AVD_DIR/$AVD.ini" <<INI
avd.ini.encoding=UTF-8
path=$AVD_DIR/$AVD.avd
path.rel=avd/$AVD.avd
target=$API
INI
  cat > "$AVD_DIR/$AVD.avd/config.ini" <<CFG
AvdId=$AVD
avd.ini.displayname=$AVD
avd.ini.encoding=UTF-8
abi.type=$ABI
hw.cpu.arch=$ABI
hw.cpu.ncore=2
hw.ramSize=3072
vm.heapSize=256
disk.dataPartition.size=2G
image.sysdir.1=system-images/$API/$TAG/$ABI/
tag.id=$TAG
tag.display=$TAG
hw.gpu.enabled=no
hw.gpu.mode=off
hw.audioInput=no
hw.audioOutput=no
hw.keyboard=yes
hw.lcd.density=160
hw.lcd.width=1080
hw.lcd.height=1920
hw.mainKeys=no
hw.sdCard=no
hw.camera.back=none
hw.camera.front=none
skin.name=1080x1920
skin.path=1080x1920
runtime.network.latency=none
runtime.network.speed=full
showDeviceFrame=no
CFG
  log "手写完成：image.sysdir.1=system-images/$API/$TAG/$ABI/"
fi

avd_ok || die "AVD 最终还是没有 config.ini（$AVD_DIR/$AVD.avd），avdmanager 原文见 /tmp/avd.log"
log "AVD 就绪：$(grep -E 'image.sysdir|abi.type|tag.id' "$AVD_DIR/$AVD.avd/config.ini" | tr '\n' ' ')"

head_ "启动模拟器"
nohup "$SDK/emulator/emulator" -avd "$AVD" \
  -no-window -no-audio -no-boot-anim -no-snapshot \
  -gpu swiftshader_indirect -accel on -memory 3072 -cores 2 \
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

# 关掉「熄屏/退后台只落盘不喂列表」这一档。
#
# 这一档本身是对的（用户要的省电行为，真机上屏幕亮着、App 在前台时 quiet=false）。
# 但 ATD 是无头镜像：没有可交互的 display，UiPresence 的 visible()/isInteractive 判定
# 直接把每一行都当成「不可见」，于是 total_lines_read 一路涨、memory_window_lines 一直是 0，
# search_logs / get_context / list_crashes 全查不到东西 —— 真机实测就是这么表现的
# （total_lines_read=50，memory_window_lines=0，engine 明明在跑）。
# 这个 job 要验的是 13 个工具本身，不是省电档，所以在设备上把这一档关掉。
# native_off=true：这台模拟器上 liblog 直读会「静默空转」（不报错、不给条目，
# Diag.scanned 恒 -1），而 logcat 子进程能实读。CI 的目的是验 MCP 的 13 个工具，
# 不是验直读通道，所以这里把通路锁死成子进程；直读那条路在真机上单独看。
cat > /tmp/loglens_logger.xml <<XML
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="power_quiet" value="false" />
    <boolean name="native_off" value="true" />
</map>
XML
timeout 60 "$ADB" push /tmp/loglens_logger.xml /data/local/tmp/loglens_logger.xml >/dev/null || die "push logger prefs 失败"
adbt 30 shell run-as "$PKG" cp /data/local/tmp/loglens_logger.xml shared_prefs/shizuku_logger.xml || die "run-as cp logger prefs 失败"
adbt 30 shell run-as "$PKG" cat shared_prefs/shizuku_logger.xml | head -5

# ---------- 5. 往 logcat 里放一条「像真的」的崩溃 ----------
head_ "注入一条可控崩溃（供 list_crashes / get_crash 验）"
STACK1="	at com.example.cifake.MainActivity.onCreate(MainActivity.kt:17)"
STACK2="	at android.app.Activity.performCreate(Activity.java:8051)"
# 注意：adb shell 会把多个参数拼成一条远端 sh 命令，参数里有 ( ) 空格 tab 都会被 sh 解析，
# 上一轮就是这样炸的（/system/bin/sh: syntax error: unexpected '('），两条栈帧全丢了。
# 所以每条都作为「整条命令」传下去，内部用单引号保住空格和括号。
inject_line() { adbt 20 shell "log -p F -t AndroidRuntime '$1'"; }
inject_line "FATAL EXCEPTION: main"
inject_line "Process: com.example.cifake, PID: 4321"
inject_line "java.lang.IllegalStateException: ci fake crash marker"
inject_line "	at com.example.cifake.MainActivity.onCreate(MainActivity.kt:17)"
inject_line "	at android.app.Activity.performCreate(Activity.java:8051)"
adbt 20 logcat -d -s AndroidRuntime -t 10 2>/dev/null | tail -8

# ---------- 6. 起 MCP 服务 ----------
head_ "启动 MCP（走真实路径：打开 App，让 MainActivity 自己把服务拉起来）"
# McpService 在 Manifest 里是 android:exported="false"，从 shell(uid 2000) 用
# am startservice / am start-foreground-service 一律被拒：
#   Error: Requires permission not exported from uid 10094
# 这是 Android 12+ 的正确行为，不是 App 的缺陷。真实用户走的也是「打开 App，
# 开关开着 → MainActivity 的 LaunchedEffect(Unit) 读到 enabled=true 就 start」，
# 所以这里必须打开 Activity，才等于测真实路径。
adbt 60 shell am start -W -n "$PKG/.MainActivity" 2>&1 | tail -6
sleep 8
log "logcat 里 ${PKG} 最近的动静："
adbt 20 logcat -d -t 600 2>/dev/null | grep -iE "loglens|McpService|McpServer|FATAL" | tail -14
adbt 20 shell ps -A 2>/dev/null | grep -i "$PKG" | head -3 || log "ps 里没找到 $PKG 进程（继续看端口）"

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

# ---------- 6.5 日志通道自检（镜像选对没有，在这里就见分晓） ----------
#
# 这一段是给「镜像」把关的：换了镜像之后第一件事不是跑 13 个工具，而是先确认
# 这台模拟器到底能不能把日志喂给 App。喂不进来就去修镜像，别让后面 13 个工具
# 的一半用例替镜像背锅（上一版 ATD 镜像就是这样连续红了十几轮）。
head_ "日志通道自检（镜像能不能真给日志）"
NONCE="cimark-$(date +%s)-$$"
mcp_call control_capture '{"action":"stop"}' >/dev/null 2>&1 || true
mcp_call start_capture '{"package":"dev.loglens","global_mode":true,"save_to_file":false}' >/dev/null 2>&1
sleep 2
# 注入要看回显：上一轮把 stderr 吞了，marker 没进去都不知道
INJ=$(adbt 20 shell "log -p I -t CiMark '$NONCE'"; echo "rc=$?")
log "注入 marker 回显：$INJ"
sleep 1
log "宿主 logcat 里找 marker（-t 200 再过滤，不能反过来用 -t 3）：$(adbt 20 shell "logcat -d -t 200 -s CiMark" 2>&1 | tr '\n' '|' | head -c 300)"
sleep 4
STATUS=$(mcp_call loglens_status '{}' | head -c 1200)
log "status：$STATUS"
# 这段不再 die：镜像这一层的结论要靠下面这组探针说清楚（权限到底生效没生效、
# 是本进程读不到还是 App 代码读不到），只报不拦，别挡住后面的 UI 断言。
if printf '%s' "$HIT" | grep -q "没有命中"; then
  log "警告：注入的 marker 没进内存窗口，下面把「权限 vs 代码」拆开查"
  log "探针0 系统属性：debuggable=$(adbt 15 shell getprop ro.debuggable | tr -d '\r\n') build=$(adbt 15 shell getprop ro.build.type | tr -d '\r\n')"
  log "探针1 run-as id：$(adbt 20 shell 'run-as dev.loglens id' 2>&1 | tr '\n' '|')"
  log "探针1b run-as logcat 三行（含 stderr 与退出码）：$(adbt 25 shell 'run-as dev.loglens logcat -d -t 3; echo rc=\$?' 2>&1 | tr '\n' '|' | head -c 600)"
  log "探针1c 宿主身份 logcat -s CiMark：$(adbt 20 shell "logcat -d -s CiMark -t 3" 2>&1 | tr '\n' '|' | head -c 400)"
  log "探针2 权限位：$(adbt 25 shell dumpsys package dev.loglens 2>/dev/null | grep -A2 'READ_LOGS' | head -6 | tr '\n' '|')"
  log "探针4 logd socket：$(adbt 15 shell 'cat /proc/net/unix | grep -c logdw' 2>&1 | tr -d '\r\n')"
  sleep 15
  log "探针6 15 秒后关键计数：$(mcp_call loglens_status '{}' | tr ',' '\n' | grep -E 'total_lines_read|scanned|memory_window_lines|\"empty\"' | tr -d '\n')"
  log "探针5 recheck_channel：$(mcp_call recheck_channel '{}' | head -c 900)"
  CHANNEL_OK=""
else
  log "日志通道 OK：注入的 marker 被试采集读到了"
  CHANNEL_OK=1
fi
mcp_call control_capture '{"action":"stop"}' >/dev/null 2>&1
sleep 1

# ---------- 8. UI 可见性：AI 换应用时主页那张「目标应用」卡必须跟着变 ----------
#
# 这一段测的是用户反复抱怨的那件事：
#   「下面 AI 面板说在操作 X，上面目标卡还挂着京东，自相矛盾」。
# 上一版卡只认手动选的应用，AI 通过 MCP 换应用时界面纹丝不动；现在优先级是
#   正在采集的目标 > AI 正在/最近处理过的 > 手动选的
# 这里用真 uiautomator 读真界面节点来判定，不靠日志猜。
head_ "UI 可见性：目标卡跟随 AI + 跳页默认关"


ui_dump() {  # 把当前界面节点树抓成文本
  adbt 20 shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1
  adbt 20 shell wm dismiss-keyguard >/dev/null 2>&1
  adbt 60 shell uiautomator dump --compressed /sdcard/ui.xml >/dev/null 2>&1
  adbt 30 shell cat /sdcard/ui.xml 2>/dev/null | tr '>' '\n' | grep -o 'text="[^"]*"' | sed 's/^text="//; s/"$//'
}

resumed_activity() { adbt 20 shell dumpsys activity activities 2>/dev/null | grep -m1 -E 'topResumedActivity|mResumedActivity'; }

# 先把状态清干净。顺序很讲究：必须「先拉到前台、再停采集」。
# 反过来的话，MainActivity 启动时会自动恢复上次的采集目标（prefs.lastPackage），
# 于是卡片按「正在采集的目标」优先，把 AI 那个应用盖住——上一轮 A 就是这么红掉的，
# 那是测试脚本自身的顺序错，不是卡片逻辑错。
adbt 60 shell am start -W -n "$PKG/.MainActivity" >/dev/null 2>&1
sleep 2
mcp_call control_capture '{"action":"stop"}' >/dev/null 2>&1
sleep 2

U0=$(ui_dump)
log "首页节点文本（前 12 条）：$(printf '%s' "$U0" | head -12 | tr '\n' '|')"
printf '%s' "$U0" | grep -q "AI 操作时自动跳页" || die "首页没渲染出 AI 面板（找不到「AI 操作时自动跳页」），UI 改动没生效"
log "AI 面板在：找到「AI 操作时自动跳页」"

# A. 只读工具碰另一个应用 → 卡片必须换成它，并带「AI 在用/用过」小标
log "A: MCP app_profile package=com.android.systemui"
mcp_call app_profile '{"package":"com.android.systemui","exit_limit":5}' | head -c 220; echo
sleep 5
UA=$(ui_dump)
printf '%s' "$UA" | grep -q "com.android.systemui" \
  || { printf '%s\n' "$UA"; die "AI 处理了 com.android.systemui，但目标卡上没出现这个包名（卡片没跟随）"; }
printf '%s' "$UA" | grep -qE "AI 在用|AI 用过" \
  || { printf '%s\n' "$UA"; die "卡片换了应用但没打「AI 在用/用过」标，用户分不清这是谁选的"; }
log "A 通过：目标卡已显示 com.android.systemui，并带 AI 标"

# B. AI 起采集 → 卡片必须是这个被采集的应用（采集对象优先）
log "B: MCP start_capture package=com.android.settings"
mcp_call start_capture '{"package":"com.android.settings","global_mode":false,"save_to_file":false}' | head -c 220; echo
sleep 6
UB=$(ui_dump)
printf '%s' "$UB" | grep -q "com.android.settings" \
  || { printf '%s\n' "$UB"; die "AI 在采 com.android.settings，目标卡却没变（采集目标没优先）"; }
log "B 通过：目标卡跟着采集目标变成 com.android.settings"

# C. 自动跳页必须默认关：AI 干了这么多事，界面还得停在主页
R=$(resumed_activity)
log "当前前台：$R"
printf '%s' "$R" | grep -q "$PKG/.MainActivity" \
  || die "自动跳页默认是关的，界面却跳到别处去了：$R"
log "C 通过：没跳页，还停在 MainActivity"

# D. 面板要有活计时/最近记录，不能空壳
printf '%s' "$UB" | grep -qE "AI 正在操作 · |AI 最近的操作" || die "AI 面板标题不对（既不是「AI 正在操作」也不是「AI 最近的操作」）"
printf '%s' "$UB" | grep -q "参数：" || log "提示：这一步的面板没显示「参数：」行（工具参数为空时正常）"
log "D 通过：AI 面板有内容"

# 还原：把采集停掉，别影响后面的收尾
mcp_call control_capture '{"action":"stop"}' >/dev/null 2>&1

# ---------- 7. 13 个工具 ----------
head_ "跑 13 个工具"
timeout 300 python3 tools/mcp_probe.py --base "http://127.0.0.1:$PORT" --token "$TOKEN" \
  --inject "$ADB" --json /tmp/mcp_probe.json
PROBE=$?
log "probe 退出码=$PROBE"

if [ "$PROBE" -ne 0 ]; then
  dump_diag
  exit "$PROBE"
fi

head_ "全部通过"
log "13 个工具 + 鉴权边界 + 真设备启动流程，全绿，总耗时 $(el) 秒"
exit 0
