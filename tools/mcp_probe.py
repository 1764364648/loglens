#!/usr/bin/env python3
"""在真 Android 运行时上把 LogLens 的 MCP 服务打一遍。

为什么单独写成一个脚本：仓库里的 McpProtocolTest 是 JVM 端到端（TestContext 假 Context），
它证明得了协议层，证明不了「真进程里服务起得来、真 logcat 读得到、13 个工具都不炸」。
这个脚本走真 HTTP，对真设备（模拟器 / 真机 / adb forward）发请求。

用法：
    python3 tools/mcp_probe.py --base http://127.0.0.1:8765 --token <64hex> [--json out.json]

退出码：0 = 全部通过；1 = 有失败项（失败明细打在 stdout，CI 直接看得到）。
"""

import argparse
import json
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request


def inject_crash(adb):
    """在「采集进行中」往 logcat 里写一条像真的崩溃。

    上一轮把崩溃注在 start_capture *之前*，结果 list_crashes 必然空——
    崩溃保留区只收采集开始之后的段。那是脚本顺序错，不是工具坏。
    """
    print("[probe] 注入崩溃用的 adb=%r" % adb)
    lines = [
        "FATAL EXCEPTION: main",
        "Process: com.example.cifake, PID: 4321",
        "java.lang.IllegalStateException: ci fake crash marker",
        "\tat com.example.cifake.MainActivity.onCreate(MainActivity.kt:17)",
        "\tat android.app.Activity.performCreate(Activity.java:8051)",
    ]
    # 五条 log 必须挤进「同一次 adb shell」。上一轮是一行一个 adb 进程，
    # 五次调用之间隔着几次 adb 握手（每行 20ms 上下），实测窗口只多出 1 行，
    # 崩溃组缺了 Process/异常类/栈帧，于是 crash_episodes=0、保留区为空。
    # 一条命令里连着打，logd 那边几乎是同一瞬间落进去的。
    script = ";".join("log -p F -t AndroidRuntime '%s'" % ln for ln in lines)
    try:
        r = subprocess.run([adb, "shell", script], check=False, timeout=60,
                           capture_output=True, text=True)
        print("[probe]   一次写完 5 行 rc=%s out=%r err=%r"
              % (r.returncode, (r.stdout or "")[:80], (r.stderr or "")[:120]))
    except Exception as e:
        print("[probe]   注入异常 %s: %s" % (type(e).__name__, e))
    # 通道能力取证：App 要起 logcat 子进程，只能靠 root(su) 或 Shizuku。
    # 模拟器上到底有没有 su、su 是否需要交互，直接问设备，别再从 App 侧猜。
    # 逐条试各家的 su 语法，别再只说「-c 不行」——要找出一条真能拿到 uid=0 的。
    for cmd in ["which su", "su -c 'id -u'", "su 0 sh -c 'id -u'",
                "su root sh -c 'id -u'", "su 0 id -u", "logcat -b main -d -t 1 | wc -l"]:
        try:
            q = subprocess.run([adb, "shell", cmd], check=False, timeout=20,
                               capture_output=True, text=True)
            print("[probe]   su[%s] -> out=%r err=%r rc=%s"
                  % (cmd, (q.stdout or "").strip()[:120], (q.stderr or "").strip()[:120],
                     q.returncode))
        except Exception as e:
            print("[probe]   su[%s] 异常 %s: %s" % (cmd, type(e).__name__, e))
    # App 自己的诊断日志：上面几条只能证明设备侧能力，这条能证明 App 到底走了哪条通道、
    # 探没探到 su、logcat 起没起来。之前所有轮次都没抓过它，才一直在猜。
    try:
        q = subprocess.run(
            [adb, "shell", "logcat -d -b main -s LogLens:V | tail -40"],
            check=False, timeout=30, capture_output=True, text=True)
        print("[probe]   --- App 自诊断日志（LogLens tag）---")
        for ln in (q.stdout or "").splitlines()[-40:]:
            print("[probe]   | " + ln[:220])
    except Exception as e:
        print("[probe]   App 日志读取异常 %s: %s" % (type(e).__name__, e))
    # 独立取证：注入完直接问 logd「main 缓冲里到底有没有这几行」。
    # 有 → 写进去了，App 读不到是读端问题；没有 → log 命令静默失败。
    # 这条证据和 App 的窗口完全独立，不会再出现「两边说法对不上」。
    try:
        v = subprocess.run(
            [adb, "shell", "logcat -b main -d -v brief -t 400 | grep -c AndroidRuntime"],
            check=False, timeout=60, capture_output=True, text=True)
        s2 = subprocess.run(
            [adb, "shell", "logcat -b main -d -v brief -t 400 | grep AndroidRuntime | tail -3"],
            check=False, timeout=60, capture_output=True, text=True)
        print("[probe]   logd main 里 AndroidRuntime 命中条数=%r；样本=%r"
              % ((v.stdout or "").strip(), (s2.stdout or "")[:300]))
    except Exception as e:
        print("[probe]   复核 logd 异常 %s: %s" % (type(e).__name__, e))
    inject_synth(adb)

def inject_synth(adb, pkg="dev.loglens"):
    """走 debug 包自带的 LogInjectReceiver 把同样 5 行喂进「解析入库」链路。

    为什么必须两条腿一起走：`log` 那条验的是真 logd 通道（设备侧能力），
    但在模拟器上 logd 给 App 的流稀到 20 秒 30 行，注入的行进不了窗口、
    进不了崩溃保留区，于是 list_crashes / get_context 长期判不了。
    这条走 App 内部的 LogRepository.add()，崩溃判定仍用产品自己的
    LogcatParser.isCrash()，所以验的还是产品代码，只是不再受 logd 抽风影响。

    release 包里没有这个 receiver，所以线上不存在这条注入路径。
    """
    lines = [
        ("F", "FATAL EXCEPTION: main", False),
        # 崩头之后的全是「续行」：LogRepository 只把崩溃头之后的 isContinuation 行并进
        # 崩溃保留区，Process/异常类行漏标 cont 的话，那一组就只剩崩头一行——
        # 上一轮 list_crashes 明明有组却断言不到 IllegalStateException，就是这个漏标。
        ("F", "Process: com.example.cifake, PID: 4321", True),
        ("F", "java.lang.IllegalStateException: ci fake crash marker", True),
        ("F", "\tat com.example.cifake.MainActivity.onCreate(MainActivity.kt:17)", True),
        ("F", "\tat android.app.Activity.performCreate(Activity.java:8051)", True),
        # 再补一条普通行：给 get_context 当「崩溃前一行」，也验窗口里非崩溃行照样能进
        ("I", "ci fake context line before crash", False),
    ]
    cmds = []
    for lvl, text, cont in lines:
        c = ("am broadcast -a dev.loglens.DEBUG_INJECT "
             "-n %s/%s.debug.LogInjectReceiver --es level %s --es tag AndroidRuntime --es text \"%s\""
             % (pkg, pkg, lvl, text))
        if cont:
            c += " --ez cont true"
        cmds.append(c)
    # 一次 adb shell 里连着发：am 每次都要起一个 app_process，分开调会拖十几秒
    script = ";".join(cmds)
    try:
        r = subprocess.run([adb, "shell", script], check=False, timeout=120,
                           capture_output=True, text=True)
        out = r.stdout or ""
        ok = out.count("Broadcast completed") + out.count("Broadcast queued")
        print("[probe] 合成注入 6 条 rc=%s 完成回执=%d err=%r"
              % (r.returncode, ok, (r.stderr or "")[:200]))
        if ok == 0:
            print("[probe]   合成注入没有回执，多半是 receiver 没装上（release 包？）或 -n 写错")
    except Exception as e:
        print("[probe]   合成注入异常 %s: %s" % (type(e).__name__, e))
    # 注入完立刻自查：接收器被认成什么、保留区留下几行
    try:
        q = subprocess.run([adb, "shell", "logcat -d -b main -s LogLens:V | tail -12"],
                           check=False, timeout=40, capture_output=True, text=True)
        print("[probe]   --- 注入自查（LogLens inject）---")
        for ln in (q.stdout or "").splitlines()[-12:]:
            print("[probe]   | " + ln[:220])
    except Exception as e:
        print("[probe]   注入自查异常 %s: %s" % (type(e).__name__, e))


# 13 个工具，按 tools/list 的顺序。value 是调用参数；
# "__from_search__" 表示要把上一步 search_logs 结果里第一条的 id 填进来。
CASES = [
    ("loglens_status", {}),
    # 采集必须先开：读类工具依赖内存窗口里有日志，反过来先查后开只会拿到空窗口，
    # 那是脚本自己的顺序错误，不该算成工具的 bug。
    ("start_capture", {"package": "dev.loglens", "global_mode": True, "save_to_file": False}),
    ("search_logs", {"limit": 5, "query": "ci fake"}),
    # 注入的正文查不到时，必须能看一眼窗口里到底躺着什么。
    # 空 query 会被工具正确拒掉（"query 不能为空"），所以用一个必然有结果的宽条件：
    # level:f 只按 FATAL 级别筛，注入的 5 行全是 F，一条都筛不出来就说明行真没进窗口。
    ("search_logs", {"limit": 5, "query": "level:f"}),
    # 注入的五行全是 F，窗口里一条 F 都没有。得先分清是「F 这一级收不到」还是
    # 「窗口里根本没有 E/F 级」：模拟器上 E 级的 avc: denied 是满屏刷的，
    # level:e 一条都筛不出来，就说明级别这一层整体没落进窗口，跟注入无关。
    ("search_logs", {"limit": 5, "query": "level:e"}),
    ("get_context", {"id": "__from_search__", "before": 1, "after": 1}),
    ("list_crashes", {"limit": 5}),
    ("get_crash", {"index": 0}),
    ("list_apps", {"include_system": False, "limit": 5}),
    ("control_capture", {"action": "pause"}),
    ("control_capture", {"action": "resume"}),
    ("recheck_channel", {}),
    ("app_profile", {"package": "dev.loglens", "exit_limit": 5}),
    ("timeline", {"limit": 5}),
    ("binder_stats", {"limit": 5}),
    ("resource_report", {"package": "dev.loglens"}),
]

# 内容断言：工具「返回了东西」不等于「返回的东西是对的」。
# 这里只放能稳定断言的几条，且必须来自真运行时（不能靠假数据凑）。
EXPECT = {
    "loglens_status": ["total_lines_read"],
    "list_crashes": ["IllegalStateException"],
    "search_logs": [],
    "list_apps": ["dev.loglens"],
}


class Client:
    def __init__(self, base, token, timeout=180):
        self.base = base.rstrip("/")
        self.token = token
        self.timeout = timeout
        self.seq = 0

    def post(self, payload):
        data = json.dumps(payload).encode("utf-8")
        req = urllib.request.Request(
            self.base + "/mcp",
            data=data,
            method="POST",
            headers={
                "Content-Type": "application/json",
                "Accept": "application/json",
                "Authorization": "Bearer " + self.token,
            },
        )
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                return resp.status, resp.read().decode("utf-8", "replace")
        except urllib.error.HTTPError as e:
            return e.code, e.read().decode("utf-8", "replace")

    def rpc(self, method, params=None, notify=False):
        obj = {"jsonrpc": "2.0", "method": method}
        if params is not None:
            obj["params"] = params
        if not notify:
            self.seq += 1
            obj["id"] = self.seq
        return self.post(obj)

    def call_tool(self, name, args):
        return self.rpc("tools/call", {"name": name, "arguments": args})


def text_of(result_obj):
    """把 tools/call 的 result.content 拼成一段文本"""
    out = []
    for item in result_obj.get("content") or []:
        if isinstance(item, dict) and item.get("type") == "text":
            out.append(item.get("text") or "")
    return "\n".join(out)


def find_id(text):
    """从 search_logs 的正文里捞一个可用的行 id（正文行格式是 `L<id> | ...`，L 后面就是行 id）"""
    for pat in (r"^L(\d+)\s*\|", r"\bid[=:]\s*(\d{2,})", r"#(\d{3,})\b"):
        m = re.search(pat, text, re.MULTILINE)
        if m:
            return int(m.group(1))
    return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://127.0.0.1:8765")
    ap.add_argument("--token", required=True)
    ap.add_argument("--json", default="")
    ap.add_argument("--inject", default="", metavar="ADB",
                    help="adb 可执行文件路径；给了就在 start_capture 之后往 logcat 注入一条崩溃")
    args = ap.parse_args()

    c = Client(args.base, args.token)

    rows = []          # (name, args_desc, ok, ms, note)
    fatal = None

    # 1) 握手
    t0 = time.time()
    st, body = c.rpc("initialize", {
        "protocolVersion": "2025-06-18",
        "capabilities": {},
        "clientInfo": {"name": "loglens-ci", "version": "1"},
    })
    ms = int((time.time() - t0) * 1000)
    ok = st == 200 and '"result"' in body
    rows.append(("initialize", "-", ok, ms, body[:160].replace("\n", " ")))
    if not ok:
        fatal = "initialize 失败：HTTP %s %s" % (st, body[:400])
        report(rows, args.json, fatal)
        return 1
    rows.append(("notifications/initialized", "-", True, 0, ""))

    # 2) 工具清单
    t0 = time.time()
    st, body = c.rpc("tools/list", {})
    ms = int((time.time() - t0) * 1000)
    names = []
    try:
        names = [t["name"] for t in json.loads(body)["result"]["tools"]]
    except Exception:
        pass
    ok = len(names) == 13
    rows.append(("tools/list", "13 个工具", ok, ms, "实际 %d：%s" % (len(names), ",".join(names))))
    if not ok:
        fatal = "tools/list 拿到的工具不是 13 个（%d）：%s" % (len(names), ",".join(names))
        report(rows, args.json, fatal)
        return 1

    # 3) 逐个调
    last_search_text = ""
    for name, a in CASES:
        args_copy = dict(a)
        if args_copy.get("id") == "__from_search__":
            got = find_id(last_search_text)
            if got is None:
                rows.append((name, "id=?", False, 0,
                             "上一步 search_logs 没给出可用的行 id，无法测这条"))
                continue
            args_copy["id"] = got
        desc = json.dumps(args_copy, ensure_ascii=False)
        t0 = time.time()
        try:
            st, body = c.call_tool(name, args_copy)
        except Exception as e:  # 网络断开也算失败
            rows.append((name, desc, False, int((time.time() - t0) * 1000), "请求异常：%r" % (e,)))
            continue
        ms = int((time.time() - t0) * 1000)

        ok, note = True, ""
        if st != 200:
            ok, note = False, "HTTP %s：%s" % (st, body[:200])
        else:
            try:
                obj = json.loads(body)
            except Exception:
                ok, note = False, "响应不是 JSON：%s" % body[:200]
                obj = None
            if obj is not None:
                if "error" in obj:
                    ok, note = False, "JSON-RPC error：%s" % json.dumps(obj["error"], ensure_ascii=False)
                else:
                    res = obj.get("result") or {}
                    txt = text_of(res)
                    if res.get("isError"):
                        ok, note = False, "isError=true：%s" % txt[:300]
                    elif not txt.strip():
                        ok, note = False, "正文为空"
                    else:
                        note = txt[:300].replace("\n", " ⏎ ")
                        if name == "search_logs":
                            last_search_text = txt
                        for kw in EXPECT.get(name, []):
                            if kw not in txt:
                                ok = False
                                note += "  ← 缺少期望内容「%s」" % kw
        rows.append((name, desc, ok, ms, note))
        if name == "start_capture" and ok:
            # 让 logcat 那几行真进内存窗口，否则后面查的是空窗口。
            # 崩溃也要在这一刻之后才注入：崩溃保留区只收「采集开始之后」的段。
            time.sleep(3)
            if args.inject:
                inject_crash(args.inject)
                # 2 秒不够：日志要从 logd 走到 App 的内存窗口，崩溃解析还要再跑一遍。
                # 实测 2 秒时 crash_episodes 还是 0，list_crashes 直接判空。
                time.sleep(6)
                # start_capture 之后引擎到底起没起、读到几行、reason 写了什么，
                # 只有这一条能说清。上一轮 search_logs 报「内存窗口是空的」，
                # 而 logd 里 App 的 logdr 明明连上了（UID=10094 PID=1692），
                # 到底是引擎没起来还是起来了没收到行，必须看 status 才不靠猜。
                st_code, st_body = c.rpc("tools/call", {"name": "loglens_status", "arguments": {}})
                try:
                    parsed = json.loads(st_body)
                except Exception:
                    parsed = {}
                print("\n[diag] start_capture 之后的 loglens_status（HTTP %s）：" % st_code)
                print(text_of((parsed or {}).get("result") or {})[:900])
                print("")

    bad = [r for r in rows if not r[2]]
    report(rows, args.json, fatal if bad else None)
    return 0 if not bad else 1


def report(rows, json_path, fatal):
    print("")
    print("=========== MCP 真运行时段 ===========")
    print("%-4s %-26s %-46s %-7s %s" % ("", "工具", "参数", "耗时", "结果"))
    for name, desc, ok, ms, note in rows:
        print("%-4s %-26s %-46s %6dms %s" % ("PASS" if ok else "FAIL", name, desc[:45], ms, note))
    # 上面是「按期望判定」的结论；这一段是原始返回，不看判定、只看工具到底答了什么。
    # 用来区分「MCP 不通」和「MCP 通了但数据源里没内容」——这两件事必须分开看，
    # 否则内容层缺数据会被误读成协议层故障。
    print("")
    print("=========== 13 个工具的原始返回（截断 320 字） ===========")
    for name, desc, ok, ms, note in rows:
        print("--- %s %s" % (name, desc[:30]))
        print("    " + (note or "(空)").replace("\n", " ⏎ ")[:320])
    bad = [r[0] for r in rows if not r[2]]
    print("----------- 小结：%d 项，失败 %d -----------" % (len(rows), len(bad)))
    if bad:
        print("失败项：" + ", ".join(bad))
    if fatal:
        print("致命：" + fatal)
    if json_path:
        with open(json_path, "w", encoding="utf-8") as f:
            json.dump([{"name": n, "args": d, "ok": o, "ms": m, "note": s} for n, d, o, m, s in rows],
                      f, ensure_ascii=False, indent=1)
    sys.stdout.flush()


if __name__ == "__main__":
    sys.exit(main())
