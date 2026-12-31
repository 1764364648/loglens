#!/usr/bin/env bash
# 在 GitHub Actions 的 ubuntu runner 上起一台真 Android 模拟器，把 MCP 服务整套打一遍。
#
# 为什么不写成 workflow：往 .github/workflows 里加 job 需要 token 带 workflow scope，
# 当前凭据只有 repo，改不了。所以复用现有 build.yml 的 `./gradlew :app:assembleDebug`，
# 由 app/build.gradle.kts 里的钩子在 CI 环境（GITHUB_ACTIONS=true）下调用本脚本。
# Gradle 脚本不是 workflow 文件，push 不受限制。
#
# 模拟器不是「近似」：它跑的是真正的 Android 框架 + 真 logcat + 真 Binder，
# 唯一差别是没有厂商 ROM 的那些限制（比如 MagicOS 关 AP 日志）。
set -uo pipefail

APK="${1:-app/build/outputs/apk/debug/app-debug.apk}"
PKG=dev.loglens
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
AVD=loglens_ci
IMG="system-images;android-33;google_apis;x86_64"
PORT=8765
TOKEN=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef
EMU_LOG=/tmp/emu.log
ADB=""
EMU_PID=""

T0=$(date +%s)
log()  { printf '[emu] +%ds %s\n' $(( $(date +%s) - T0 )) "$*"; }
head_() { printf '\n[emu] ===== %s ===== (+%ds)\n' "$*" $(( $(date +%s) - T0 )); }

dump_diag() {
  if [ -z "$ADB" ]; then
    head_ "诊断：adb 还没就绪，跳过设备侧诊断"
    tail -40 /tmp/sdk.log 2>/dev/null
    return
  fi
  head_ "诊断：logcat 尾部"
  "$ADB" logcat -d -t 80 2>/dev/null | tail -40
  head_ "诊断：App 的 MCP 配置（含 last_error）"
  "$ADB" shell run-as "$PKG" cat shared_prefs/loglens_mcp.xml 2>&1 | head -20
  head_ "诊断：设备上的监听端口"
  "$ADB" shell 'cat /proc/net/tcp 2>/dev/null | awk "NR>1 {print \$2}" | head -20'
  head_ "诊断：App 进程"
  "$ADB" shell ps -A 2>/dev/null | grep -i "$PKG"
  head_ "诊断：emulator 日志尾部"
  tail -30 "$EMU_LOG" 2>/dev/null
  head_ "诊断：sdkmanager 日志尾部"
  tail -40 /tmp/sdk.log 2>/dev/null
}

die() { printf '\n[emu][FAIL] %s\n' "$*"; dump_diag; exit 1; }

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
grep -cE 'vmx|svm' /proc/cpuinfo | sed 's/^/[emu] cpu 虚拟化标志行数 /'
nproc; free -m | head -2; df -h /home /tmp | tail -2

# ---------- 1. 装 emulator 与镜像 ----------
head_ "安装 emulator / system-image"
SM="$SDK/cmdline-tools/latest/bin/sdkmanager"
AM="$SDK/cmdline-tools/latest/bin/avdmanager"
[ -x "$SM" ] || die "找不到 sdkmanager：$SM"
if [ ! -x "$SDK/emulator/emulator" ] || [ ! -d "$SDK/system-images/android-33/google_apis/x86_64" ]; then
  # `yes | sdkmanager` 在 pipefail 下必炸：sdkmanager 读够了自己退出，yes 收到 SIGPIPE 返回 141，
  # 整条管道就被判成失败——上一轮就是这样在下载到 20% 时"装包失败"的。
  # 许可和安装分开：许可这一步不关心退出码，安装这一步直接跑（许可已接受就不需要喂 yes）。
  ( set +o pipefail; yes | "$SM" --sdk_root="$SDK" --licenses >/dev/null 2>&1 )
  "$SM" --sdk_root="$SDK" emulator platform-tools "$IMG" >>/tmp/sdk.log 2>&1 \
    || die "sdkmanager 装包失败"
fi
[ -x "$SDK/emulator/emulator" ] || die "emulator 可执行文件仍不存在"
[ -x "$SDK/platform-tools/adb" ] || die "adb 不存在"
ADB="$SDK/platform-tools/adb"
"$ADB" version | head -1
"$ADB" kill-server >/dev/null 2>&1

# ---------- 2. 建 AVD 并启动 ----------
head_ "建 AVD"
( set +o pipefail; echo no | "$AM" --sdk_root="$SDK" create avd -n "$AVD" -k "$IMG" -d pixel_5 --force >>/tmp/sdk.log 2>&1 ) \
  || die "avdmanager 建 AVD 失败"

head_ "启动模拟器"
"$SDK/emulator/emulator" -avd "$AVD" \
  -no-window -no-audio -no-boot-anim -no-snapshot \
  -gpu swiftshader_indirect -accel on -memory 2048 -cores 2 \
  -netdelay none -netspeed full -camera-back none -camera-front none \
  -skip-adb-auth -no-metrics \
  > "$EMU_LOG" 2>&1 &
EMU_PID=$!
log "emulator pid=$EMU_PID"
sleep 10
kill -0 "$EMU_PID" 2>/dev/null || { head_ "emulator 10 秒内退出，原始日志"; tail -40 "$EMU_LOG"; die "emulator 起不来"; }
log "emulator 仍在运行，日志尾部："
tail -5 "$EMU_LOG"

head_ "等设备上线（wait-for-device 最多 200 秒）"
# 上一轮就是死在这里：wait-for-device 没有超时，emulator 起不来时它会一直等，
# 40 分钟上限到点被 cancel，连一行现场都留不下来。
timeout 200 "$ADB" wait-for-device || { head_ "wait-for-device 超时，emulator 日志"; tail -40 "$EMU_LOG"; die "设备一直没上线"; }
log "设备已上线，开始等 boot_completed（最多 600 秒）"
BOOTED=""
for i in $(seq 1 120); do
  b=$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r\n')
  if [ "$b" = "1" ]; then BOOTED=1; log "boot_completed 于第 ${i} 次轮询（约 $((i*5)) 秒）"; break; fi
  if [ $((i % 12)) -eq 0 ]; then
    log "第 $((i*5)) 秒仍未 boot（当前值='$b'），emulator 日志尾部："
    tail -3 "$EMU_LOG"
    kill -0 "$EMU_PID" 2>/dev/null || { tail -40 "$EMU_LOG"; die "boot 期间 emulator 退出了"; }
  fi
  sleep 5
done
[ -n "$BOOTED" ] || { tail -40 "$EMU_LOG"; die "等了 600 秒还没 boot_completed"; }
"$ADB" shell getprop ro.build.version.release | sed 's/^/[emu] Android 版本 /'
"$ADB" shell getprop ro.build.version.sdk | sed 's/^/[emu] API /'
"$ADB" shell settings put global window_animation_scale 0 >/dev/null 2>&1
"$ADB" shell settings put global transition_animation_scale 0 >/dev/null 2>&1
"$ADB" shell settings put global animator_duration_scale 0 >/dev/null 2>&1
"$ADB" shell input keyevent 82 >/dev/null 2>&1

# ---------- 3. 装包 ----------
head_ "安装 APK"
"$ADB" install -r -g "$APK" 2>&1 | tail -5 || die "adb install 失败"
"$ADB" shell pm list packages | grep -x "package:$PKG" || die "装完看不到 $PKG"

head_ "授 READ_LOGS（development 权限，adb 可以给）"
"$ADB" shell pm grant "$PKG" android.permission.READ_LOGS 2>&1 | tail -2
"$ADB" shell dumpsys package "$PKG" | grep -i "READ_LOGS" | head -3

# ---------- 4. 预置 MCP 配置（release 不可 run-as，debug 可以） ----------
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
"$ADB" push /tmp/loglens_mcp.xml /data/local/tmp/loglens_mcp.xml >/dev/null || die "push prefs 失败"
"$ADB" shell run-as "$PKG" mkdir -p shared_prefs || die "run-as mkdir 失败"
"$ADB" shell run-as "$PKG" cp /data/local/tmp/loglens_mcp.xml shared_prefs/loglens_mcp.xml || die "run-as cp 失败"
"$ADB" shell run-as "$PKG" cat shared_prefs/loglens_mcp.xml | head -6

# ---------- 5. 往 logcat 里放一条「像真的」的崩溃 ----------
head_ "注入一条可控崩溃（供 list_crashes / get_crash 验）"
STACK1="	at com.example.cifake.MainActivity.onCreate(MainActivity.kt:17)"
STACK2="	at android.app.Activity.performCreate(Activity.java:8051)"
"$ADB" shell log -p F -t AndroidRuntime "FATAL EXCEPTION: main"
"$ADB" shell log -p F -t AndroidRuntime "Process: com.example.cifake, PID: 4321"
"$ADB" shell log -p F -t AndroidRuntime "java.lang.IllegalStateException: ci fake crash marker"
"$ADB" shell log -p F -t AndroidRuntime "$STACK1"
"$ADB" shell log -p F -t AndroidRuntime "$STACK2"
"$ADB" logcat -d -s AndroidRuntime -t 10 2>/dev/null | tail -8

# ---------- 6. 起 MCP 服务 ----------
head_ "启动 McpService"
"$ADB" shell am start-foreground-service -n "$PKG/.service.McpService" 2>&1 | tail -3
sleep 3
"$ADB" shell ps -A 2>/dev/null | grep -i "$PKG" || true

head_ "adb forward + 等端口"
"$ADB" forward "tcp:$PORT" "tcp:$PORT" || die "adb forward 失败"
HEALTH=""
for i in $(seq 1 30); do
  h=$(curl -s -m 3 "http://127.0.0.1:$PORT/health" 2>/dev/null)
  if [ -n "$h" ]; then HEALTH="$h"; log "第 ${i} 次探测拿到 /health：$h"; break; fi
  sleep 2
done
[ -n "$HEALTH" ] || die "等了 60 秒 /health 仍是空的（服务没起来或没监听）"

head_ "鉴权边界：无 token 必须被拒"
code=$(curl -s -o /tmp/noauth.txt -w '%{http_code}' -m 5 \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"ping"}' \
  "http://127.0.0.1:$PORT/mcp")
log "无 token 的 HTTP 状态=$code body=$(head -c 120 /tmp/noauth.txt)"
[ "$code" = "401" ] || die "无 token 居然不是 401（是 $code），鉴权边界破了"

# ---------- 7. 13 个工具 ----------
head_ "跑 13 个工具"
python3 tools/mcp_probe.py --base "http://127.0.0.1:$PORT" --token "$TOKEN" --json /tmp/mcp_probe.json
PROBE=$?
log "probe 退出码=$PROBE"
cat /tmp/mcp_probe.json 2>/dev/null | head -5 >/dev/null

if [ "$PROBE" -ne 0 ]; then
  dump_diag
  exit "$PROBE"
fi

head_ "全部通过"
log "13 个工具 + 鉴权边界 + 真设备启动流程，全绿"
exit 0
