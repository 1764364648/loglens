## 1.6.122 — MCP 协议层对齐官方规范 2025-06-18

对照规范修了 6 处：Origin 校验（403）、版本协商只回白名单（不回声未来版本）、
`MCP-Protocol-Version` 头校验（400）、`Mcp-Session-Id` 校验（404）、未知工具改
`-32602`、按 schema 必填校验参数（空白串算缺失）。401 补 `WWW-Authenticate`，
403 状态行文案修正。新增 7 项一致性单测，改写 3 项固化旧行为的用例，全量 315 项全绿。

## 1.6.121 — AI 弹窗正文被画了两遍；README 补上 AI 分析与 MCP 接入

1.6.118/119 两次改弹窗，长的都对，短的都错。1.6.119 的真机截图里，答案正文被画了**两遍**：
上半截各段文字压在同一位置成乱码，下半截才是正常排版，两个小标题也叠成一团。

原因是结构：每段一个小 `Column`、每段文字一个 `Text`，外面套 `verticalScroll` + `SelectionContainer`。
这种「一堆 Composable 拼长文」的排版结果不可控，滚动容器给了无界高度就更不可控。

改成**一个 `Text`**：`splitSections()` 的结果拼成 `AnnotatedString`，小标题用主色加粗 span，
栈帧 / `0x` 地址用等宽 + 淡底 span，置信度只加粗「高 / 中 / 低」三个字。
单个文本流不可能自己叠自己，长按选中也是一整段，复制不会乱序。

同一版还改了弹窗头部：标题独占一行、`✕` 留右上，`复制 / 重跑` 下移到副标题行——
之前三个操作按钮和标题挤一行，把「崩溃: signal 6 (SIGABRT)」压成「SIG…」。

顺手修一处**说的和做的不一致**：MCP 接入页写着「只读：不能启停采集」，
而工具表里明明有 `start_capture` / `control_capture` / `recheck_channel`。
现在文案按真实边界写：9 个只读随便问，4 个改状态的客户端会先要确认。

新增 3 项单测（每段只出现一次、小标题不重复、置信度按冒号拆开），全量 309/309 通过。
README 补「AI 分析与 MCP 接入」一节与功能表两行，带两张真机截图。

## 1.6.54 — 真机不可达时改在云主机跑 291 个 JVM 用例，撞出 3 个真 bug

手机不在同一 Wi-Fi（`192.168.21.78` 已不通，Tailscale 地址 `100.95.160.73`
需要同一 tailnet 才能连），真机复验这条路断了；云主机也没有 `/dev/kvm`，模拟器起不来。
于是把 `app/src/test` 里 36 个测试类、291 个用例真正跑起来（此前从 1.6.39 起一直没跑过），
拿它当「不需要手机的真机」用。第一次跑：**285 用例 17 失败**，逐条归因后
**13 条是测试停在旧语义、3 条是产品真 bug**（下面 1~3），第 4 条是顺手改掉的体验问题。

### 1. `EpochClock.format` 年份判据写错：1–2 月少一年，3–5 月多一年

`LiblogReader` 里的 `civil_from_days`（Hinnant 算法）把
「3 月之前属于上一个日历年」写成了 `mp <= 2`。原版判据是 `y += (m <= 2)`，
用的是**换算后**的月份 `m`（1..12）；而这里手里只有 `mp`（0..11：3–12 月是 0..9，1–2 月是 10–11）。
正确写法是 `mp >= 10`。

实测：`1800000000.123` 秒（本应 2027-01-15）输出成 `2026-01-15`；`1798732800`（2027-01-01）输出成 `2026-01-01`。
影响的是**直读/NATIVE 路径每一行的时间戳**，也就是整机模式下的全部日志时间；
12 月测不出来，跨年那一秒开始把 1 月的崩溃标成去年——正好是用户问「跨年不只是一处吧」指的那类问题。
现在 `mp >= 10` 判据 + 单测锁住 1 月/跨年两个边界。

### 2. `list_crashes` 的 `since` 仍然拒收 `2026-12-31 00:00:00`

1.6.53 给 `since` 补了绝对时间，但只补了「只给日期」一种写法：`LogTime.millisOf`
的正则要求毫秒必须存在，于是 `2026-12-31 00:00:00`、`2026-12-31 00:00` 依旧被拒，
而报错文案里又明明写着「绝对时间 2026-12-31 00:00:00」——说的和做的不一致。
现在 `absTimeOf()` 把缺秒/缺毫秒的写法补全再解析，三种写法都认。

### 3. `recheck_channel` 被标成非只读，客户端每次都弹确认框

它只丢探测缓存、不清日志、不改设置、不启停采集，按 MCP 的 `readOnlyHint` 语义属于只读。
标成非只读的结果是：用户每次让 AI「看一眼通道状态」都要在客户端点一次确认。
改成 `readOnly = true`，描述里写明「只清探测缓存」。

### 4. 暂停不再杀 logcat：那次授权框是被自己弹出来的

用户反馈「接了 MCP 之后不用 MCP 了，点暂停还要弹一个只能授一次的授权框」。
那是 Android 13+ 的 `LogcatManagerService` 护栏：普通 app 每建一个 logd 会话，
系统就弹一次「允许访问所有设备日志吗」，只有「仅本次」可选——这不是本应用能持久授予的。
但原来的暂停是 `engine.stop()` 杀进程、继续时重新 spawn，**等于每按一次暂停→继续就白弹一次**。
现在暂停只关闸门（`LogcatEngine.suspendReading`）：读线程继续消费管道（不消费 logcat 会堵死），
但不入库、不落盘、不计命中；继续是瞬时的，不新建会话、不弹框。
只有引擎真的退出过，才回退到重新 spawn。

### 5. 本应用每一代 pid 都认得出来

`ProcNames.bindSelf` 原来只存一个 `selfPid`。App 重启后内存窗口里还留着上一代进程写的行，
那些行的 pid 是老的，`package:dev.loglens` 依然查不出——假否定只是被缩小了范围。
现在 `bindSelf` 累积成一个 pid→包名小表（最多 64 代），`snapshot()` 合并全部，
`foreignCount()` 只统计「不是本应用」的进程。

### 测试侧：13 条旧断言对齐到当前行为

- 行号 `Lnn` 的语义早就是**全局行 id**（和手机列表、`get_context({id})` 同一坐标），
  `LogSegmentTest` 与 `AiDialogRefsTest` 还按「片段内第几行」断言 → 一并改。
- `EpochClock` 自 1.6.39 起输出带年份，`NativeBatchDecodeTest` 的期望还停在 `MM-dd`。
- `is:stacktrace` 自 1.6.51 起要求「续行必须有正文」（实测 638 行空白续行），测试造的是空 message。
- `tools/list` 从 5 个工具扩到 13 个；顺带新增断言：`start_capture` 的 `required` 必须含 `package`。
- 崩溃保留区的两个用例时间戳固定成同一毫秒，两次崩溃被内容指纹判重合并——
  真机上两次崩溃不可能同毫秒，数据改成相隔 500ms，并显式锁住「同内容不同时间不合并」。
- `CaptureControllerTest` 未注入 1.6.40 新增的 `canStart`，默认实现去摸真实 Shizuku，
  于是每个用例都停在「一条可用的读取通道都没有」。

结果：`291 tests completed, 0 failed`。
## 1.6.53 — 1.6.52 全路径巡检：把「别人查不到 ≠ 没发生」的三处补上

1.6.52 装机后按「空态 → 参数非法 → 有数据」重跑 13 个工具，
空态 12 项、崩溃去重、`search_logs` 全语义、`start/control` 边界、翻页与脱敏全部通过；
这一版只改巡检新撞到的四处。

### 1. `package:` / `process:` 在自授权通道下恒 0 命中（假否定）

实测同一时刻：`pid:20994` 命中 4 行，`package:dev.loglens` 命中 0 行，
`package:com.android.systemui`、`package:com.smile.gifmaker` 也都是 0。

根因是 `ProcNames` 的 pid→包名表只由 Shizuku shell 的 `ps` 生成；自授权通道下
`ps` 以本应用 uid 运行，Android 10+ 只列得出自己那一个进程，表直接是空的，
于是 `QuerySyntax` 里 `env.procNames[e.pid] ?: return false` 对每一行都返回 false。
输出只说「没有命中」，读起来就是「那个应用一条日志都没打」。

- `ProcNames` 增加 `bindSelf(pid, packageName)`：本应用的 pid 和包名不依赖任何权限，
  `snapshot()` 里始终带上这一条；`clear()` 不清它（它跟 ps 无关）。
- `McpTools.install()` 与每次 `search_logs` 取 env 前各钉一次。
- 0 命中且查询里用了 `package:` / `process:` 时补一句：表里只有本应用
  （`foreignCount()==0`）就说清「认不出别人是通道限制，不是目标没打日志，要 Shizuku/root」，
  并指向 `pid:`；表里有别人的进程就如实报条数并提醒十几秒刷新一次。

### 2. `list_crashes` 的 `since` 拒收绝对时间，和 `get_crash` 的 `time` 两套口径

实测 `since:"2026-12-31 00:00:00"` / `"2026-12-31"` / `"2026-12-31T00:00:00"` 全被拒，
而 `get_crash({time:"2026-12-31 00:00:00"})` 正常——同一份时间写法在两个工具里一个收一个不收。
`since` 原来只收 `30s / 10m / 2h / 1d`。

- 新增 `absTimeOf()`：绝对时间点（含只给日期、含 `T` 分隔）换算成「距今多久」，
  语义仍是「只看这段时间内发生」；两种写法都收。
- 空结果文案按写法区分：绝对时间说 `since=… 之后没有崩溃`，相对时长仍说 `最近 1h 内`。
- schema 描述同步成两种写法。

### 3. `get_crash` 同时给多个选择器时静默丢掉其余参数

实测 `get_crash({index:0, signature:"signal 11 (SIGSEGV)"})` 返回 SIGSEGV 那组，
`index=0`（FGS 崩溃）被悄悄丢掉，输出一个字都没提。

- 加 `selectorNote`：同时给了 `index` / `signature` / `time` 里两个以上时，
  说明实际按哪一个取、其余被忽略，并提示「要按序号取就只传 index」。
  四个返回分支与正文都前置这句。

### 4. 空正文的 RAW 行显示成一片空白

`is:raw` 命中 433 行，打开是 `·/android.hardware.thermal-service.qti: ` 后面什么都没有——
源数据（RAW 行）本来就没正文，但拼成「tag: 空格」看起来像解析失败或内容丢失。
`format()` 里正文为空时显式写 `(这一行没有正文，logcat 原样就是空)`。

### 本轮实测结论（1.6.52 上）

- 崩溃保留区指纹去重生效：pause → resume → pause → resume 两轮，
  `crash_rows_kept` 稳在 158、`crash_episodes` 稳在 10，不再翻倍。
- `tag~:` 正则是好的（`tag~:ActivityManager` 13 = `tag:ActivityManager` 13，`^(Act)` 612），
  之前的 0 命中是窗口里真的没有那个 tag。
- `is:` 全 20 个取值语义自洽（v 4725 / d 2670 / i 1395 / w 349 / e 213 单调递减，
  raw 433 = 5158 − 4725 正好是无 level 的那些行）。
- 翻页 `offset` 0→5→超界、`redact=false` 提示、`after/before` 夹限与负数、
  `limit` 上下限、`start/control` 全部非法值，均按要求报错或给提示。

## 1.6.46 — 1.6.45 真机复验后剩下的四处

1.6.45 装上机跑了一遍，确认前一轮全部生效，又撞出四处口径问题。

### 1. `get_context` 找不到 id 时的时间范围是倒的

实测输出「当前窗口 5000 行只覆盖 35.9 秒（2026-12-31 01:16:04.059 → 2026-12-31 01:15:28.182）」——
右边比左边更早。`all` 是 `snapshot().asReversed()`（旧→新升序），
代码却按「新→旧」取 `all.last()` 当 oldest、`all.first()` 当 newest，两个变量整个反了。
正常取片段那一路（`all[from].time → all[to].time`）本来就对，所以只有「被挤出」这条提示是错的。

### 2. `search_logs` 的 `limit` 被夹到上限时不吭声

`limit:999` 实际给 187 行（上限 200），header 只写「本次返回第 1–187 条」。
调用方会以为「一共就这么多」。现在多一行：`你要的 limit=999，单次最多给 200 行，已按上限截断`。

### 3. 空命中的尾巴对 `age:` / `package:` 也推 `is:crash`

1.6.45 只把「查询含 `is:`」这一种情况改了文案，实测 `age:30s & level:w`、
`package:dev.loglens` 后面照样挂「崩溃相关的可以直接用 is:crash」——完全不相干。
改成按「查询里有没有 `:`（即有没有写过滤条件）」判断，纯关键词查询才提 `is:crash`。

### 4. `diag` 和兜底行的时间戳只有 `HH:MM:SS`

单应用模式窗口里最老那行是 `02:03:24`，无日期无毫秒，和正牌日志行
`2026-12-31 02:03:24.814` 不是一个格式，`window_oldest_time` 读到它，
下游只能靠「按今天补」猜。

- `diag()` 用 `SimpleDateFormat("HH:mm:ss")` 写引擎自身状态，改成完整
  `yyyy-MM-dd HH:mm:ss.SSS`——在产生点给全，不靠下游补；
- 解析失败吐原始行那一路，原来 `time = line.take(18).trim()`（把整行前 18 字符当时间），
  改成继承流里上一行的时间 `lastTime`，没有上一行才退回截取。

## 1.6.45 — 全路径巡检第二轮：把「说得像有」的地方改成「确实有」

1.6.44 上把 13 个工具剩下的边界一次跑完，这一版只改实测撞到的七处。

### 1. `search_logs` 的 `limit` 上限 500 → 200，默认 100 → 50

实测 `limit:999` 时把整个崩溃保留区 166 行全文吐了出来。窗口只有 5000 行、崩溃区 200 行，
单次调用拿到 166 行既没有增量信息，还可能一次性吃掉调用方的上下文预算。
`list_crashes` 一直是夹 50，两边口径对齐。

### 2. `is:stacktrace` 把「空续行」算成了堆栈

`is:stacktrace` 判据是 `isContinuation`，而 logcat 里大量 RAW 行是 `·/tag:` 这种**空消息**
（thermal-service 一路刷下来都是）。实测命中 638 行，打开第一条是
`·/android.hardware.thermal-service.qti:` —— 空白。等于把「没有堆栈」答成「有 638 行堆栈」。
现在要求消息非空，且必须真的以 `at ` / `Caused by` / `... ` / 缩进续行开头。

### 3. `regex:abc.*def` 这类前缀不再静默降级成文本查询

这些前缀落到 `else` 分支被当普通文本查，回的是「没有命中」——和「本来就没有这条日志」
长得一模一样。现在 `regex:` / `pattern:` / `re:` 直接报错，并指路 `tag~:`（正则匹配 tag）
和 `message:`。同时 `QuerySyntax` 新增 `parseOrThrow`，MCP 侧改用它，把解析失败的真实原因带出去
（原来 `parse` 为界面容错一律吞成 null）。

### 4. 空命中的尾巴不再无条件推 `is:crash`

对 `regex:abc` 这种查询，追一句「崩溃相关的可以直接用 is:crash」是驴唇不对马嘴，
还会把事情说成「只是没找对写法」。查询本身含 `is:` 时改说「这个条件当前窗口里一条都不成立」。

### 5. `start_capture` 认不出的缓冲区当场报错

实测传 `buffers:"events,zzz"`：`LogBuffer.parse` 把 zzz 默默过滤，输出仍写「缓冲区：events」，
调用方以为要的缓冲都在采。新增 `LogBuffer.parseStrict`，返回认不出的词，MCP 侧抛
`认不出的缓冲区：zzz。可选 main/system/crash/events/kernel/radio`。

### 6. `list_crashes` 的 `since` 报错不再吐毫秒数

`since=10m` 没有命中时，提示写的是 `since=600000`——用户输入的是 10 分钟，读到一个毫秒数
只会以为算错了。改为回显原输入，并给可选的写法。

### 7. `loglens_status` 的 `phase` 字段补全

原来只有 idle/preparing/failed 才写 `phase`，采集态只写 `capturing=true`。
同一份 status 字段集随状态变，调用方每次都得猜这次该看哪个键。现在采集态写
`phase=capturing` / `phase=paused`，`capturing` 照旧。

### 附带的四处口径

- `search_logs` 的 `offset` 越界时给出**这一次**能用的范围（`0..N-1`）；
- 翻页（`offset>0`）时提示「窗口在滚，翻页之间会有重复或漏行」，并指路 `age:10m` 收窄；
- `CrashEpisodes.parseTime` 支持**没有日期**的纯时间（`01:47:33`）：按当天补，超前 10 分钟算昨天。
  单应用模式那些只带时分秒的行，之前让 `window_note` 报「时间戳解析不出」，其实窗口只覆盖两秒；
- `LogcatParser` 拼接时间戳时 `trim()`，不再出现前导空格。

## 1.6.41 — MCP 真机实测：pause 崩进程、行号错位、假计数

这一版全部来自真机实测（1.6.40 上通跑 13 个工具），不是静态审计。

### 1. `control_capture({action:"pause"})` 会把整个进程崩掉

**现象**：MCP 调 pause，客户端拿到 `The response ended prematurely`（服务器一个字都没回就断了），随后重新请求发现 `phase=idle`、`total_lines_read=0`、缓冲区全空——App 进程被系统重启了。`list_crashes` 里那 8 组 `signal 6 (SIGABRT)` 全是 LogLens 自己的 native 崩溃。

**根因**：`liblog` 直读的句柄是 `android_logger_list_alloc` 的裸指针，`close` 就是 `logger_list_free`。两条路径同时释放它：

1. `stop()` 在控制线程里拿到 `nativeHandle` 就立刻 `free`，而读线程此刻可能还在 `nativeReadBatch` 里 —— use-after-free；
2. 读线程退出循环时自己也会 `close(handle)` 一次 —— 同一个指针 double free。

scudo 检出堆损坏 → `abort()` → `SIGABRT, code -1 (SI_QUEUE)`。一次 pause 就够。

**修法**：native 句柄改成**固定槽表**（8 槽，槽号+1 当 handle），每个槽自带互斥锁：

- `nativeReadBatch` 整批持锁读，`nativeClose` 持同一把锁再 free，读关串行化，读到已关的槽直接返回 -1；
- 关两次幂等（第二次 `list` 已是 NULL）；
- Kotlin 侧 `stop()` 先 `join(600)` 等读线程退出再关句柄（排除自己，暂停可能就是从控制线程来的）。

### 2. `get_crash` / 界面片段行号与全局行 id 错位

**现象**：`get_crash({index:0})` 输出的 `L4` 是「12-31 00:03 的 HnTaskRepositoryHelper」，而 `get_context({id:"L4"})` 拿到的是「12-29 10:00 的 FATAL EXCEPTION」。同一个编号两个内容。

**根因**：片段渲染时行前缀是 `L${baseNo + idx - 1}`，即**片段内部重新从 1 编号**。模型引 `（L12）` 指的是片段第 12 行，用户在列表里按 L12 找到的却是另一条。

**修法**：`LogSegment.render` / `buildEpisodes` 一律用**真实行 id** 做前缀；`⟪…⟫` 说明行 id 置 -1、不占 L 号；折叠提示里的区间也换成真实 id。界面 `parseRefs` 从「L n → ids[n-1]」改成「按 id 校验是否在这段里」，`REF_RE` 位数放宽到 9 位。

### 3. 拿不到数据却报「命中 0 条」

`resource_report` 在自授权通道下五个段全是「拿不到 dumpsys 权限」，但标题照样打【唤醒锁 Wake Locks】**命中 0 条**——第一眼看到的是 0，等于把「不知道」说成「没有」。`Section` 加 `blocked` 位，被挡的段现在写「未取到（这条通道读不了 dumpsys）」。

`app_profile` 的退出记录同样：「没有记录」改成「拿不到——<系统原话>，这不代表它没有退出记录」。

### 4. `app_profile` 自己打自己

自授权通道下 `ps` 只能看到本应用自己，于是输出「活着的进程（0 个）：读不到」，紧接着又补一句「不过本应用自己不用查也知道：MCP 服务就跑在 pid 29717」。同一段里两个结论。

改成：查的就是本应用时，直接列出 `📱 dev.loglens · pid <myPid> · 这段代码就跑在这个进程里`，再说明「看不到的是别人」。

### 5. `search_logs` 给的是最旧的一批

`level:w limit 4` 返回的 4 条全是 12-29 的旧崩溃，因为候选集按 id 升序、`take(limit)` 取的是**最前**那几条。改成倒序遍历（近 → 远），header 标「按时间从近到远」。

### 6. 其他

- `get_context` 在空窗口时输出「比窗口最新的一行（L0）还新」——空窗口没有 L0。改成直接说「窗口和崩溃保留区都是空的」。
- `list_apps` 的「非系统 301 个」里混着 6 个 `*.overlay` 资源包（frameworkres / systemui / wifi.resources…）和系统 uid 段的应用。`isSystemApp` 补两条判据：`*.overlay` 结尾、uid < 10000。
- `loglens_status` 新增 `window_lag_sec` 与 `window_note`：刚开采集时窗口最新一行可能比现在早好几分钟（正在补启动前的历史），原来只给一个时间戳，读的人以为是数据丢了。

## 1.6.40 — 启动不再先花掉那次日志授权弹窗

**现象**：接入 MCP、又不用 MCP 了点暂停，却弹出「允许访问所有设备日志」的一次性授权框，感觉暂停也在要权限。

**根因**：跟暂停没关系。`LogApp.onCreate` 的后台自动授权条件里有一条 `|| ShellRunner.hasSelfReadLogs()`，而 `hasSelfReadLogs()` 会真跑一次 `logcat -d -b main -t 1`。Android 13+ 上「本进程第一次读 logd」必然弹一次系统框——于是 **App 进程每次重启，启动阶段就先把这次弹窗用掉**。MCP 一关，没有前台服务吊着进程，系统很快回收，下次一交互就是新进程，弹窗又来了，看起来就像是某个操作在要权限。而且没有 root / Shizuku 的机器上这条分支什么也做不了（`pm grant` 只能由 root 或 Shizuku 执行），只剩探针这一个副作用。

- 启动自动授权只在 `shizukuReady()` 时才走：真能授才去授，授不了不白跑探针。这台机器没有 Shizuku，所以启动路径不再产生任何日志授权请求。
- `hasSelfReadLogs()` / `hasSelfDump()` 跑探针前写一条自诊断 `I/probe: 自授权 logcat 探针（Android 13+ 会过一次系统弹窗）`。以后再遇到「莫名其妙又要授权」，对一下自诊断日志有没有这条，就能分清是探针弹的还是真采集弹的，不用猜。

## 1.6.39 — 时间戳的年份：不是 MCP 的事，是全局的事

1.6.38 改的两处（`CrashEpisode.parseTime` / `QuerySyntax.millisOf`）只是下游**猜**年份时的
兜底。真正的问题在上游：`EpochClock.format` 手里握着真实 epoch 纳秒，把年月日都算出来了
（Hinnant 的 civil_from_days），最后只往字符串里写 `MM-dd`，**年份是被主动丢掉的**。
这台机器走的是 liblog 直读（NATIVE 模式），所以窗口里每一行的时间戳都没有年份，
下游所有的「补当年」都是在替它补。

后果不止 MCP：

- **崩溃前因的磁盘兜底其实一直是空的。** `LogHistory.LINE` 要求 `yyyy-MM-dd HH:mm:ss.SSS`，
  而落盘写的是 `entry.time`（无年份），这些行一条都匹配不上正则。1.6.30 之前那些「前因是
  12-29 的旧堆栈」，来源一直是内存 `analysisPool`，不是磁盘。
- UI 列表用 `takeLast(17)` 取时间宽度，而 `MM-dd HH:mm:ss.SSS` 是 18 个字符——最前面那一位
  十位日一直在被吃掉（`12-31` 显示成 `2-31`）。
- 跨年那一刻，所有下游的补年份都会落到未来，`session_crashes`、`age:` 过滤、`dayStart`
  统计一起错。

改动：

1. `EpochClock.format` 输出完整 `yyyy-MM-dd HH:mm:ss.SSS`（`year = yoe + era*400`，`mp<=2` 时
   `+1`）。两条解析路径（logcat 文本的 `LogcatParser.Clock` 本来就带年份）终于同一个格式。
2. `LogHistory.LINE` 兼容无年份的旧分片，`normalizeTime` 统一补成 23 字符再参与
   `time >= beforeTime` 的字符串比较；`CrashArchive.load` 读旧存档时同样补。
3. `LogScreenList` 的 `takeLast(17)` → 18，`12-31` 不再显示成 `2-31`。
   `OverlayLogService` / `SnapshotImage` 用的 `takeLast(12)` 本来就是 `HH:mm:ss.SSS`，不受影响。

## 1.6.38 — 把没实测过的路径静态过了一遍，六处

## 1.6.38 — 把没实测过的路径静态过了一遍，六处

1.6.37 之后停下来读代码，重点看「还没在真机上跑过」的那几条路径。

**一、跨年那一刻 `parseTime` 会把昨天的崩溃算成本次会话。** logcat 的原生时间戳
`12-31 23:50:30.123` 没有年份，`parseTime` 补的是「当年」。1-1 00:0x 采集时读到
12-31 的行会补成下一年 12-31——未来一整年，于是 `session_crashes` 里的
`>= startedAt` 恒真，历史崩溃全被记成「本次会话崩了」。补完若比现在超前 10 分钟以上，
按去年算。同样的坑在 `QuerySyntax.millisOf` 的短格式分支里（只有 HH:mm:ss 的行
Calendar 取「今天」），超前就退回前一天——`window_oldest_time` 出现过的 `"23:24:39"`
就是这条。

**二、`resource_report` / `app_profile` 传错包名，会把「没有这个包」答成「通道没权限」。**
`resourceReport` 原来 `pkgInfo` 失败就 `getOrDefault(-1)` 继续跑五段 dumpsys，五段全部
落成「拿不到——当前通道没有 dumpsys 权限」。包名不存在和权限不足是两件事，现在先报
「找不到包 X，所以没有任何资源数据（不是权限问题）」。`pkgInfo` 本身也不再对
`NameNotFoundException` 重试 5 次白等 1.6 秒。

**三、`since` 传了但解析不出来，被静默忽略。** `since:"10"`（没单位）→ `parseAge` 返回
null → 等于没过滤，而调用方会以为筛过了。现在直接回「写成 30s / 10m / 2h / 1d」。

**四、`get_crash({index:99})` 越界会静默给最后一组。** `coerceIn` 把越界夹成lastIndex，
调用方以为「第 99 组」真的存在。越界就说越界，并给出当前组数。

**五、`list_apps` 在 query 为空且枚举为空时，文案是「没有匹配 `` 的应用」。** 看着像
查询条件的问题，实际是枚举没拿到东西。分成两种说法。

**六、MiniHttp 读不出请求时一声不吭关连接。** 请求头超 32KB / body 超 4MB / 半截断开，
原来直接 return，客户端只看到连接被关，像是服务挂了。现在回 400 并说明是哪种超限。

另外 `initialize` 的 instructions 里有两条已经和实现对不上：说 `search_logs`「查询语法与
Android Studio 一致」（实际只支持 tag/message/level/pid/package/is:crash/age 这个子集，
`is:stacktrace`、`regex:` 都没有），说「暴露的是内存窗口里的行」（现在还有崩溃保留区）。
模型是照这段话决定怎么调工具的，写错就是系统性误用，一并改准。

## 1.6.37 — 两处「假否定」：自己给的 id 自己不认、有崩溃却说没命中

## 1.6.37 — 两处「假否定」：自己给的 id 自己不认、有崩溃却说没命中

1.6.36 实测 11 个工具通过，撞到两处「数据在、结论说没有」：

**一、`get_context` 不认 `search_logs` 自己打印的 id。** `search_logs` 输出行首是
`L1418901`，而 `get_context` 里是 `a.optLong("id", 0L)`，`"L1418901"` 解析成 0，
直接掉进「id 必须是 Lnn 里的 nn」。调用方把工具自己生成的 id 原样贴回来，
得到的回答是「你格式写错了」——错的是输出口径和输入口径不一致。
改成先剥掉 `L` / `l` / `#` 再解析。另外窗口里找不到时会退到崩溃保留区再找一次：
崩溃本体单存一份，本来就不该跟着滑动窗口一起消失。

**二、`search_logs({query:"is:crash"})` 回「没有命中」，而 `list_crashes` 同时间
报 7 组、保留区 161 行。** 原来只搜 5000 行滑动窗口，崩溃保留下来的行不在窗口里，
于是「有崩溃」被答成「没崩溃」——这是假否定里最坏的一种。候选集改成
窗口 ∪ 崩溃保留区，输出头部改写「窗口 N 行 + 崩溃保留区 M 行」。

**三、`app_profile` 无条件追加 137 的解释。** 退出记录明明是 0 条，末尾照样写
「137 通常是 OOM 强杀，别往代码 bug 归因」。改成只有真出现 `exit=137` 条目时才追加。

## 1.6.36 — timeline 不再让噪声吞掉关键事件

## 1.6.36 — timeline 不再让噪声吞掉关键事件

1.6.35 实测 `timeline`：421 ms、300 条事件，看着都对。但把 limit 拉到 200 一看，
里面只有 5 条是启动/终止/异常，前八条全是 `input_focus`——同一秒里
`SurfaceComposerClient::setFocusedWindow`、`Focus request`、`updateInputFlinger`、
`Focus entering` 连着刷。原来取事件是 `marks.takeLast(limit)`，纯按时间截，
于是「什么时候启动、什么时候被杀」这两件最该看的事被噪声整段顶掉。

改成先保生命周期事件（`level > 0`）全列，剩余额度再按时间补最近的普通事件，
最后按时间排回去。头部直接写明「共 N 条，其中生命周期事件 M 条；另附最近 K 条其他事件」，
不再让人自己去数。生命周期事件一条都没有时也明说「不代表应用没启停过」，
而不是交一份看起来正常、实际全是噪声的清单。

## 1.6.35 — 探针名单 + dumpsys 权限识别

## 1.6.34 — 前因对上了，剩下的问题在噪声和假结论

1.6.33 装上实测：`get_crash({time:"12-30 15:10:33"})` 的 native 段落从 L3 到 L8 全是
同一毫秒、同一 pid 28040，`>>` 正好标在 `*** *** ***` 那一行；Java 崩溃的 `>>` 标在
`FATAL EXCEPTION: main`。时间、pid、崩溃头三者终于对齐。`session_crashes` 也从 12 变成 0，
和 `crash_episodes: 6` 不再打架（6 组都是采集启动前的历史，另有 note 说明）。

但这轮实测又暴露三处：

- **tombstone 的空行占一半篇幅**：native 崩溃「本体 6 行」里有 3 行是只剩时间戳的空行
  （tag 空、消息空），L 编号被撑开，前因被挤到后面。`render` 现在直接丢空行。
- **前因把上一场崩溃的堆栈挂了上来**：12-29 10:00:58 的 FATAL 前面挂了 10:00:35
  另一场崩溃的 15 行 at。60 秒窗太宽，且没排除别的崩溃。改成 12 秒，并在回溯时
  一撞到「不同 pid 的崩溃头」就停。
- **`app_profile` 给出假结论**：显示「活着的进程（0 个）—— 可能已经死了」，而那个包
  正在跑（MCP 就在它进程里）。根因是 `ps -A` 后面挂了 `2>/dev/null`，把系统的
  `Permission Denial: can't dump ActivityManager` 一起吞了，「这条通道读不到进程表」
  和「真的没有进程」于是变成同一个空列表。现在 `psRows` 保留原始错误，
  `processes()` 返回 `Procs(list, blocked)`，界面和 MCP 都分开表述；
  查的是本应用时还会补一句「MCP 就跑在 pid N，这个进程肯定是活的」。

## 1.6.33 — 坐标系错位：崩溃下标被套到了另一份池子上

1.6.32 改的「池子方向」没碰到真问题。`get_crash` 里 `lines` 传的是 `analysisPool()`
（793 行），而 `eps` 来自 `CrashEpisodes.scan(crashKept())`（154 行）——`CrashEpisode`
的 `from / to / headIdx` 全是 **crashKept 的下标**。因为 `pool === lines` 被判成「同一份」，
按 id 重定位整段被跳过，于是拿崩溃下标直接去切证据池：切到的是 12-29 那一片旧 r8 堆栈，
崩溃头落在区间外，`>>` 一个都不出现。所谓「前因跨天」从头到尾都是这个错位。

三处修：

1. `get_crash` 的 `lines` 改用 `crashKept()`（与 eps 同坐标系），`analysisPool()` 只当
   `contextPool` 补前因。
2. `>>` 改成按崩溃头 id 比对，不再只看 `LogEntry.isCrash`——崩溃头（`Abort message`、
   tombstone 的 `*** ***`）未必带这个位，之前等于整段没有入口标记。
3. 取本体也卡时间窗（`BODY_GAP_MS = 2s`）：稀疏池里崩溃头后面紧接的可能已是下一场崩溃，
   光按行数往后延会把两场缝在一起。

顺带两个口径/易用性修复：

- `session_crashes` 原来是行级计数，和 `crash_episodes` 的组级口径打架（实测 12 vs 6，
  调用方只会认为其中一个是假的）。改成只算本次采集启动后的组数，另附
  `crash_episodes_note` 说明两组数各含什么。
- `get_crash` 新增 `time` 参数。序号靠不住：实测 `list_crashes` 说 `[0]` 是 pid 28040，
  紧接着 `get_crash({index:0})` 拿到 pid 14216——两次调用之间缓冲区滚进了新行。

## 1.6.32 — 前因错配的真正原因是池子方向反了，不是时间窗

1.6.31 把时间戳解析修好了，`list_crashes` 立刻见效：16 组降到 6 组，native 崩溃从 1 行
变成 5~6 行，三个 Java 崩溃还带出了完整的 41 行堆栈。但 `get_crash` 的前因还是挂在
12-29 —— 说明错配跟时间窗无关。

真因：`widen()` 假定传入的 `pool` 是「旧→新」，于是「往前取前因、往后取本体」。
可 `analysisPool()` 和 `snapshot()` 都是「新→旧」，`crashKept()` 才是「旧→新」。
在倒序池里这套下标方向整个反了：所谓「本体尾巴」其实是在往更旧的方向取，
一口气取到前一天的 r8 堆栈，时间和 pid 当然对不上。

改法：按 id 判池子方向（id 单调递增 = 时间递增，`asReversed()` 是零拷贝视图），
统一转成旧→新再算 from/to。前因的 60 秒窗口也随之真正生效。

## 1.6.31 — 崩溃时间解析不出年份，1.6.30 的三处修复其实全都没生效

1.6.30 上线后在真机上重测，`list_apps` 好了（非系统从 0 个变 301 个），但另外两处照旧。
查下去发现根因只有一个：**logcat 原生时间戳是 `12-30 22:24:09.033`，根本没有年份**，
而 `CrashEpisodes.parseTime` 只认 `yyyy-MM-dd HH:mm:ss.SSS`，必然解析失败返回 -1。于是：

- `within()` 里“时间解析不出来就按近处理”的分支永远命中，**合并判据恒为真**——
  同一次 native 崩溃继续被拆成两三组（实测 pid 15516 在同一毫秒仍是三条）；
- `widen()` 的 60 秒前因窗口读到 `headMs <= 0`，**窗口直接失效**——
  12-30 22:24 的 SIGABRT 下面照样挂着 12-29 10:00 的 r8 堆栈。

改法：`parseTime` 补当前年份再解析（同时兼容不带毫秒的通道），并给 tombstone 块加一条
“时间差 ≤300ms 就不看 pid 也吸收”的判据——tombstone 头那几行 pid 常为 0 或与主进程对不上，
按 pid 卡会把同一块重新拆开。

## 1.6.30 — 非系统筛选、崩溃分组、前因错配

真机用 MCP 逐条打下来暴露的三个数据错误，都是「看着有结果、结果是错的」那一类。

**1. `list_apps` 一个非系统应用都筛不出来。** 实测 `include_system=false` 返回「已扫描 0 个非系统应用」，
`include_system=true` 却是 538 个，里面明摆着 AdGuard、AIDA64、123云盘。根因是系统应用判定只看
`ApplicationInfo.flags and FLAG_SYSTEM`——这台荣耀 ROM 上第三方应用的 flags 也带这一位。
改用 APK 所在分区判定：`/data/app` 是第三方，`/system`、`/system_ext`、`/vendor`、`/product`、
`/odm`、`/oem`、`/apex`、`/data/apex` 是系统。`sourceDir` 取不到时才退回 flags。

**2. 一次 native 崩溃被拆成两三组。** `CrashEpisodes.scan` 向下吸堆栈时遇到下一行 `isCrash` 就断组，
而 native 崩溃的 tombstone 头是连续多行崩溃标记（`*** *** ***`、`signal 6 (SIGABRT)`、
`Abort message: ...`），各自都被判成崩溃头。实测同一 pid、同一毫秒出现三条「不同崩溃」。
现在同 pid 且时间差 ≤2s 的相邻崩溃标记行并进同一组，签名取块内第一个异常名或 `signal N`。

**3. `get_crash` 给的前因张冠李戴。** 「12-30 14:33 的 SIGILL」下面挂的是「12-29 10:00 的 r8 堆栈」。
原因是补前因时按行数往前取 15 行，而分析池是筛选后的稀疏池，一取就跨到前一天的旧崩溃。
现在往前取前因卡 60 秒时间窗，宁可少给也不跨时段。

**4. 顺带把两处口径写清。** `loglens_status` 新增 `crash_episodes`（组数），原来只报
`distinct_crash_signatures`（签名数），12 组 5 种签名看着像自相矛盾。
`get_context` 找不到 id 时，直接说出「比窗口最老的 Lxxx 还早」还是「比最新的还新」，
并给出窗口的 id 区间，不再只丢一句「可能被挤掉了」。

## 1.6.29 — 采集引擎按通道启动，不再死认 Shizuku

**1. 引擎门槛没跟着首页改。** 1.6.26 只修了首页外层那道 `binderAlive` 判定，`CaptureSession.launchEngine`
里还留着两道 Shizuku 门槛。这台机器没 Shizuku、没 root、只有自授权 READ_LOGS，于是采集一进门就被判
Failed「Shizuku 服务未运行」，一行日志都不读。新增 `CaptureDeps.canStart`：先问 Shizuku 快速路，
不成立再问 `ShellRunner.backend()`，只有一条通道都没有才拒。

**2. `start_capture` 当场给结论。** 原来只回一句「已开始」就结束，实际失败还要用户自己再去查。
现在等 2 秒轮询到 Capturing 或 Failed，失败直接把原因写进返回值。

**3. `loglens_status` 的 Failed 带 reason。** 原来只有 `phase=failed`，原因让调用方瞎猜。

**4. `list_apps` 不再吞异常。** `getInstalledApplications` 抛错时记 `异常类名: message`，
空结果不写 6 小时缓存，`list_apps` 空时把它带出来。

**5. `app_profile` 剔除探针自身。** 自授权下 `ps` 以 App 自己的 uid 跑，被误认成目标应用进程。

**6. `resource_report` 的通道文案按实际后端写**，不再写死「shell 身份」。

## 1.6.28 — MCP 端口没起来就地兜底

装 1.6.27 后标题显示「已开启，但端口没起来」+「端口没在监听，正在重试…」。后一条是我自己写的状态文案，
排在失败原因前面把真相挡住了。这版：服务 3 秒没监听就在 App 进程内直接 bind 同一端口（标题写
「就地监听」），9 秒两条路都失败才回弹并留红字；冷启动时 `MainActivity` 读 `McpConfig.enabled` 自动拉起。

## 1.6.27 — MCP 起不来看得见原因

标题写「未开启」、开关却是蓝的 ON：开关只反映配置不反映服务。根因是 `McpService.onStartCommand`
先 `McpServer.start()` 再 `startForeground()`，且失败只判 `runCatching{}.isSuccess`，异常被整个吞掉。
改成先占前台身份再 bind（避开 `ForegroundServiceDidNotStartInTimeException`），
新增 `McpConfig.lastError` 存 `异常类名: message`，通知栏显示真实原因，开关 4 秒死线回弹，
标题分三态（运行中 / 已开启但端口没起来 / 未开启）。

## 1.6.22 — AI 接入：手机开一个 MCP 端点，让电脑上的 AI 读日志

## 1.6.26 — 通道判定全面体检

把 root / Shizuku / 自授权三条路的判定、探测、UI 口径逐一过了一遍，改掉七处。

**1. 设置页把探测摊在主线程上。** 「读取通道与符号化」里 `backend()`、`hasSelfDump()`、
`rootHint()`、`rootFlavor()`、`Symbolizer.status()` 全是在 composable 里现算的，而它们每一个都可能起进程：
`su -c id` 8 秒超时、`dumpsys activity lastanr` 8 秒、`su -v` 6 秒。首帧能冻好几秒。
现在收成一个 `ChannelSnapshot`，在 `LaunchedEffect` + IO 里算一次，UI 只读结果。

**2. 设置页拿「曾经授过」当「现在有」。** `selfGranted` 初始化写的是 `selfGrantEver()`——
那是落盘的「这台机器曾授成功过」。权限被系统收回后它仍是 true，页面照旧写「已自授权 READ_LOGS + DUMP」，
自动自授权那条也会被它挡住、永远不重授。改成读当前真实状态，并且把 READ_LOGS 与 DUMP 分开显示
（之前不管 DUMP 授没授都写「+ DUMP」）。

**3. 首页把「权限位在」当「真能读」。** `backend()` 判自授权用的是 `checkSelfPermission`，
部分 ROM 记成 granted 但 logcat 照旧被 logd 拒，页面却显示「已就绪」，采集静默收不到一行。
现在首页在走自授权时多跑一次 `deepCheck()`：DEGRADED 就把副标题写成「权限位记着 granted，
但真读一次被系统挡住了」，胶囊从「已就绪」改成「读不到」（红色）。
`deepCheck` 只在 `backend == SELF_GRANT` 时跑，有 root / Shizuku 的机器不会白起探针。

**4. 「开始捕获」不再把 DEGRADED 当就绪。** 卡片说读不到、按钮还让人点开始，是最难解释的组合。

**5. 设置入口被通道状态灰掉了。** 首页「更多设置」原来 `clickable(enabled = ready)`，
而 `ready = backend != NONE`。也就是说：读不到日志时，唯一能修通道的那一页正好点不动。
改成只在采集中不可点。整张卡的 `.alpha(if (ready)...)` 也去掉，免得看着就是灰的。

**6. 冷启动预录只认 Shizuku。** `MainActivity` 判断 `isBinderAlive() && isPermissionGranted()`，
只有自授权 / root 的机器上，预录开关亮着却永远不启动。改成问 `backend() != NONE`，
并挪进 IO（那次判定可能起 su 探针）。

**7. 日志页权限复查不管可见性。** `PermissionBanner` 每 20 秒 `healthCheck()` 一次，
熄屏、退后台照跑。有 root / Shizuku 时它会 pingBinder，纯属白耗。加 `UiPresence` 门控。

另外 MCP 的 `recheck_channel` 多回一行自授权健康度，别让电脑上的 AI 以为「权限位在」就等于「能读」。


## 1.6.25 — 修「明明能抓，首页却要你去开 Shizuku」

截图里的状态：卡片写着「当前通道 · 自授权 / READ_LOGS 已授给本包，本进程直接读，不需要 Shizuku 常驻」，
状态胶囊是「已就绪」——但吸底主按钮还是「打开 Shizuku，用无线调试启动服务」。

这是主按钮没读实际通道造成的。`HomeActionBar` 的 `when` 顺序是

    !installed → !alive → !granted → capturing → preparing → else

`!alive` 排在最前，而自授权通道下 Shizuku 本来就没在跑，所以它永远命中这一条，
把人拦在「去启动 Shizuku」上——通道明明已经就绪。更糟的是 `capturing` 排在 `!alive` 之后，
抓得好好的时候 Shizuku 一掉线，页面会变成催你开 Shizuku，连「停止捕获」都不给。

改法：
- `capturing` / `preparing` 提到最前，运行中的状态优先于任何通道门槛；
- 新增 `localReady`（root 或自授权 READ_LOGS 就绪），排在安装/启动门槛之前，命中就直接给「开始捕获」；
- 判定取 `backend == ROOT || backend == SELF_GRANT || selfGranted`——`backend` 是缓存值，
  刚授完权那一拍可能还没重算，探针直读的 `selfGranted` 兜住这个空窗。
- 「选应用 + 开始捕获」提成一个局部块，`localReady` 与 `else` 两处共用，避免两份代码各修一半。

**那句被误读的说明也重写了。** 原来是
「READ_LOGS 已授予本包：Shizuku 掉线、被系统杀掉，也还能继续抓」——
本意是「即使 Shizuku 死了也照样能抓」，但句子里先摆的是「掉线、被系统杀掉」，
接着底下又杵着一个叫你开 Shizuku 的按钮，读起来像在预告「等下就不让你抓了」。
改成：

    READ_LOGS 已授给本包，日志由本进程直接读。Shizuku 在不在跑都不影响这次采集

先说「能抓」，再补「条件无关」。「这次」是刻意加的：Android 13 起 READ_LOGS 每次会话
仍要过一次系统确认，不能说成永久。

顺带把 MCP 工具分组里 `list_apps` 归回「读日志」——它是纯查询，之前挂在「控制」组
被 UI 文案算进了「会改状态」，数字和事实对不上。分组标题的数字改成从工具注解现算，
不再写死。


## 1.6.24 — MCP 从「只看」扩到「能看能动手能深挖」

上一版的 MCP 只挂了 5 个只读工具，AI 连上来发现没在采集只能干看着。这版把工具铺到 13 个，分三组：

**读日志（5 个，只读）**：`loglens_status` / `list_crashes` / `get_crash` / `search_logs` / `get_context`。

**诊断（4 个，只读但慢）**：`app_profile`（版本、codePath、活着的进程、退出记录含 137 强杀）、
`timeline`（events 里的启动/终止/异常退出时间轴）、`binder_stats`（IPC tag 计数排行）、
`resource_report`（唤醒锁 / Alarm / 内存 / 电池 / Doze）。这四个直接复用 `DiagRepo` / `ResourceRepo`，
和「深度诊断」「资源分析」两个页面是同一份输出，不另造口径。

**控制（4 个，写）**：`list_apps`、`start_capture`、`control_capture`（pause/resume/stop）、`recheck_channel`。

几个必须说明的取舍：

*工具注解改成按工具各自的性质写。* 上一版 `definitionJson()` 把每个工具都标成
`readOnlyHint=true`，那是「全是只读」版本下才对。现在有写操作了，如果继续全标只读，
客户端不会对「停止采集」弹确认；全标可破坏又会让每次查日志都多一次无谓弹窗。
所以 `ToolDef` 加 `readOnly` / `destructive` / `idempotent` 三个字段，逐个标。

*诊断类做了全局单飞。* 四个诊断工具都跑 dumpsys，并发会把 shell 通道拖死、手机也会真卡。
用 `ReentrantLock.tryLock(0)`：拿不到锁立刻返回「另一个诊断正在跑，等几秒再调」，
而不是把连接线程挂在那儿等 —— 后者只会让客户端的 30 秒超时先到，看起来像服务挂了。

*`start_capture` 的三条自我保护。* ① 已经在采同一个包就不重复启动，返回「没有重复启动」；
② 正在采别的包时**不自动切换**，返回提示要求先 `control_capture({action:"stop"})` ——
自动换目标等于替用户把现场冲掉；③ 没显式传的可选项（`global_mode` / `save_to_file` / buffers）
沿用用户在 App 设置里的值，避免「AI 开的采集和他自己开的行为不一样」。

*仍然不给的四件*：清空缓冲、换 token、改端口、往任意路径导出。前一个不可逆、直接丢证据；
后几个会把 AI 自己的连接掐断，属于自己拆自己台。要做这些只能人在手机上点。

*给模型的说明书（`instructions`）重写。* 加了「动手」与「深入」两段，并把「开始采集会替换旧窗口」
写成第 4 条硬约束：调之前先确认手上的数据已经取走、并且用户确实要采这个包，
不要为了「多抓一点」擅自重开。原来的三条（不编造、不索要日志之外的材料、引用 Lnn）保留。

UI 同步改：McpScreen 的工具清单按「读日志 / 诊断 / 控制」三栏分组、控制组用主色标出；
边界说明从「只读：没有启停采集的工具」改成「控制类能启停，客户端会先征得同意，仍然不给的是哪几个」。
设置页那张 MCP 卡的文案也一起改了。


## 1.6.23 — 设置页补 MCP 入口 + 修坏掉的授权行

**设置页终于能看到 MCP 了。** 上一版只把入口放在「工具箱 → AI 接入」，设置页里翻遍了也找不到，这次在「AI 分析」和「读取通道与符号化」之间加了一整张「AI 接入（MCP）」卡片，写明它是干什么的、有什么限制，点「打开 AI 接入」就直接进那一页。

顺带把两个入口的返回路径分开：从设置点进去，返回回到设置；从工具箱点进去，返回回到工具箱。之前硬编码成回工具箱，从设置进去按返回会莫名其妙掉到工具箱。

**修掉那张写坏的卡。** 上一版「读取通道与符号化」里有块白底圆角，右边一串汉字被挤成一列竖排单字，看着像渲染崩了。根因是两个 `TextButton` 并在一个 `Row` 里、都没给 weight：第一个写着「已自授权 READ_LOGS + DUMP」，文案一长就把第二个「重新检测」的可用宽度压到接近 0，汉字只能逐字换行往下堆。

改法不是加省略号——那句话是要给人读的状态，不是按钮：
- 状态从 disabled 按钮改成一行普通文字，自己占满宽度、允许换行；
- 按钮单独一行，只有「重试授权」（还没授权时才出现）和「重新检测」两个，按内容宽度排，不再被文字挤。

按钮还是那两个功能，只是不再抢同一行的宽度。

**依赖校验。** 测试用的 `org.json:json:20240303` 之前被 `gradle/verification-metadata.xml` 拦着（工程开了严格校验），这次把 jar 与 pom 的 sha256 补进去了，以后跑单测不用再靠 `--dependency-verification=lenient`。


手机屏幕装不下一次排查：弹窗里三轮追问就到顶，长堆栈要反复上下滑，改完代码还得再抓一遍。
所以这一版把日志往回倒一个方向——**手机开端口，电脑上的 AI 客户端连进来自己取**。

**为什么不引现成的库**

把能抄的都查了一遍，结论是「能抄代码，不能抄依赖」：

| 项目 | 形态 | 为什么没用 |
|---|---|---|
| cyclops-top/android-mcp | 注解式工具注册 + Ktor CIO | minSdk 29，我们是 26；Ktor 让 2.5MB 的包多 1~2MB |
| kaeawc/android-mcp-sdk | 一个 debugImplementation 自动起服务 | 仓库已 **Public archive**，且 release 构建会故意抛异常 |
| axonixtools/PocketMCP | 完整产品 + 连接页 + mDNS | Ktor Netty 太重，UI 层借鉴了它的连接流程 |
| qazmko72/android-mcp-server | 安全策略做得最细 | 思路照抄（Bearer + 常量时间比较 + 仅绑局域网），代码没搬 |
| android-log-mcp | 电脑侧，读 logcat | 工具语义照抄（is:crash / 崩溃按签名分组 / age 时间窗） |

最后自己写了 `MiniHttp`：`ServerSocket` + 手写 HTTP/1.1 分帧，两百多行，**体积零增长**。
MCP 的 Streamable HTTP 明确允许「POST 一个 JSON-RPC、回一个 JSON」不开 SSE，
这条路兼容面最宽，Claude Code / Cursor / Codex / 自己写的脚本都能连。

**关于前台服务类型，一个容易踩的坑**

`dataSync` 从 Android 15 起有「每 24 小时累计 6 小时」的硬上限，超了系统直接掐；
`specialUse` 没有这个计时器。采集服务一直用的 specialUse，MCP 服务沿用同一套。

**五个工具，全部只读**

| 工具 | 作用 |
|---|---|
| `loglens_status` | 在不在采集、抓的哪个包、窗口多少行、崩溃几次——先看家底 |
| `list_crashes` | 按异常签名分组的崩溃清单，最近优先，带 `since:10m` 过滤 |
| `get_crash` | 完整堆栈 + 崩溃前 15 行前因 + 系统侧收尸记录，已编号已脱敏 |
| `search_logs` | 直接跑用户天天用的 `QuerySyntax`，`is:crash` / `tag:` / `age:` 一个字不改 |
| `get_context` | 给一个行 id，往前后看，命中行标 `>>` |

设计上守住一条：**不给 AI 新口径，只给它界面上已经有的那套**。
行编号沿用 `Lnn | ` 前缀，AI 说「L12」，用户在手机界面上能找到同一行；
崩溃按 `CrashEpisodes.signatureOf` 分组，和崩溃统计面板同源；脱敏走同一个 `Redact`。

**刻意没做的**

- 没有清缓冲、改设置、启停采集的工具——动状态会毁掉用户手上的现场
- 没有 resources / prompts / sampling，多声明一个能力客户端就多问一次
- 没有 TLS 和内网穿透，只绑局域网
- token **明文存在 App 私有目录**，没做 Keystore 加密：能读 /data/data 的人本来也能读日志，
  加一层 AES 只会多出「密钥失效后 token 静默变空」这个失败模式。这一点在界面上如实写了

**`initialize` 的 instructions 里写了三条硬约束**，和 App 内 AI 弹窗的提示词同源：
只能基于返回的行下结论、定位不了就直说、不要向用户要 tombstone / mapping 这类日志外的材料。

**验证**

- `MiniHttpTest` 新增 10 例 JVM 测试：分帧、Content-Length、256KB 大 body、
  中文与引号转义、header 大小写、404/405 带说明、handler 抛异常回 500、
  客户端发半个请求就断开、同端口立即重绑、连续 20 请求
- 全量 **266 例全绿**（原 256 + 10）
- 协议层没法在 JVM 测（`org.json` 在单测里 not mocked），靠真机握手验证

**怎么连**

手机上：工具箱 → AI 接入 → 打开开关，页面直接给出端点和 token，两步复制。
电脑上：`claude mcp add --transport http loglens http://<手机IP>:8765/mcp --header "Authorization: Bearer <token>"`
连不上先 `curl http://<手机IP>:8765/health`：能看到 ok 就是端口通，问题在 token 或客户端配置。

## 1.6.17 — 按官方的做法查 Shizuku 与 root

查了 Shizuku 官方 API、RikkaW 在 issue #73 的答复、OWASP MASTG 与 RootBeer，做法和"定时轮询 + 起 su 撞"不一样：

**Shizuku：官方给的是事件，不是让你轮询**
- `Shizuku` 提供 `OnBinderReceivedListener` / `OnBinderDeadListener`，官方文档原话是「tracks the life of the binder」；RikkaW 也答「If this binder is dead, Shizuku server is not running」。
- 新增 `ShizukuHelper.observeBinder()`，用 **sticky 版注册**（注册瞬间若 binder 已活会立刻回调一次），返回注销函数，页面 `DisposableEffect` 挂一次即可。
- 首页不再每 2 秒 `pingBinder()`：binder 生死由回调驱动，权限位（取消授权没有事件通知）留 30 秒低频兜底，且只在「前台 + 亮屏」时问。

**root：先查文件存不存在，再决定要不要起 su**
- 以前是拿 6 个候选路径逐个 `su -c id`，没 root 的机器每次白撞 6 个进程。
- RootBeer 与 OWASP MASTG 都用文件存在性检查（固定候选路径 + 逐段扫 `PATH`），微秒级、不起进程。
- 改成两段：`existingSuBinaries()` 先扫文件；一个都没有时只留一次裸 `su` 交给 PATH 解析（解析不到是毫秒级失败）。只有真找到 su 二进制，才会去跑 `su -c id` 验 uid=0——那一步才是会被面具弹框的慢操作。
- 失败缓存按情况分档：**连 su 二进制都没有 → 5 分钟**（装 root 要重启或重挂 system，中途不会冒出来）；**有二进制但被拒 → 60 秒**（用户可能刚在面具里点了允许）。
- 251 测试仍全绿。

## 1.6.16 — 通道探测不再当心跳刷

上一版把 `backend()`（含 su 探测）塞进了首页 1.2 秒的检测循环，等于每秒都在问一遍通道，白耗电。

现在分两档：

| 项 | 频率 | 条件 |
|---|---|---|
| `alive` / `granted`（Shizuku binder + 授权） | 2 秒 | 仅「前台且亮屏」 |
| `backend` / `READ_LOGS`（含 su 探测） | 状态变化时 + 回前台时 + 3 分钟兜底 | 同上 |

- 后台或**熄屏**时一次 IPC 都不发。熄屏时 Activity 仍是 resumed，只看 `UiPresence.visible()` 会漏，所以额外查 `PowerManager.isInteractive`；此时循环周期放宽到 4 秒空转。
- 回到前台时强制重算一次通道：用户可能就在外面装好了 Shizuku、给了 root、或授了权，不用等兜底。
- 兜底拉到 3 分钟（原来 60 秒）：无 root 的机器每次兜底都要跑一遍 su 才会失败，这个周期不该短。授权/装服务这类变化由「状态变化」和「回前台」两条路即时覆盖，不依赖兜底。
- 251 测试仍全绿。

## 1.6.15 — 首页状态卡改为「当前通道」

问题：授过自授权（READ_LOGS）之后，首页第一张卡仍写死「Shizuku 服务 / 就绪，shell 身份可用」，
让人以为通道识别错了。

根因：`ShellRunner.backend()`（root → Shizuku → 自授权 → 未授权）早就存在，
采集引擎也按它选路，但首页这张卡**完全没读它**，标题是硬编码字符串，
`ready` 也写成了 `alive && granted`（只认 Shizuku）。

改动：
- 卡片标题改成「当前通道 · root / Shizuku / 自授权 / 未就绪」，副标题按通道给不同说明。
- 卡片底部加一行自授权专属说明，讲清两条通道的关系：
  - 走自授权时：「READ_LOGS 已授予本包，Shizuku 掉线也还能继续抓」
  - Shizuku 在跑但自授权也授过时：「READ_LOGS 也已授予，但 Shizuku 在跑时优先走它——Android 13 起自授权每会话仍要过一次系统弹窗，shell 身份不弹」
  - 没授过时提示授一次就不用常开 Shizuku
- `ready`（决定「目标应用」「工具箱」等卡是否可用、是否灰掉）从 `alive && granted` 改成 `backend != NONE`：
  只认 Shizuku 会让自授权/root 的机器被误判为不可用。
- `backend()` 含 su 探测，放到 IO 线程并在已有的 1.2s 检测循环里刷新，不阻塞主线程。
- 251 测试仍全绿。

## 1.6.14 — 适配六家的前缀缓存规则

之前只按 DeepSeek 一家写死了缓存的读法，别家接上会读不到命中数。查实后按各家真实规则改：

| 家 | 命中字段 | 最小可缓存 token | TTL 可改 |
|---|---|---|---|
| DeepSeek | `usage.prompt_cache_hit_tokens` | 64 一档 | 否，自动 |
| OpenAI | `usage.prompt_tokens_details.cached_tokens` | 1024 | 否，自动 |
| Kimi | `prompt_tokens_details` 内 breakdown / `cache_read_input_tokens` | 数百量级 | **是**（5m / 1h） |
| Gemini | 兼容层 `prompt_tokens_details.cached_tokens`；原生 `usageMetadata.cachedContentTokenCount` | flash 1024 / pro 4096 | 否，隐式尽力而为 |
| 通义 / GLM | 多数不返回 | 各家不同 | 否 |

- `cacheHitTokens` 从 2 个字段扩到 4 类，另加 `promptTokens` 解析（`prompt_tokens` / `usageMetadata.promptTokenCount`）。
- 结果行不再只写「命中缓存 N」：`cacheNote` 分三种说法——真命中报数字；输入没到门槛时说明「未达 X 的缓存门槛 N，不会命中」（我们的片段常常只有几百 token，达不到 1024，这不是坏了）；够长没命中才说「前缀变了或已过期」。
- Kimi 系请求自动带 `prompt_cache_options: {mode: implicit, ttl: 1h}`。追问间隔经常超过默认 5 分钟，过期就要重写缓存（写入额外收费），标 1h 命两次就覆盖多付的钱。别家不加这个字段，避免被网关 400。
- 设置页加 **DeepSeek / OpenAI / Kimi / 通义 / 智谱 GLM / Gemini / 自定义** 七个预设，点一下填好端点与常用模型，不用背 URL。
- 新增 7 例测试（`AiProviderTest`）：六家识别、未知当自定义、只有 Kimi 带 TTL、命中报数字、太短说门槛、够长未命中说前缀、自定义不冒充别家门槛。251 全绿。

## 1.6.13 — 追问改成常驻输入 + 建议 chip

按别家实际做法重做追问的**窗口机制**（不是消息结构）：

- 追问输入框从「点一个『继续追问』折叠按钮再展开」改成**常驻在弹窗底部**，不随结论滚动。依据：Appetite UI 的 Prompt Composer 钉在 thread 下方、v0 iOS 的 composer 浮在滚动内容之上、Paseo 的 composer 常驻会话表面。折叠一层等于每次多两次点击才轮到打字。
- 结论下方加 **2–3 个建议 chip，点击只填进输入框、不直接发送**（insert 模式）。依据：Atomus Suggestions 的 `send` / `insert` 双模式；AI UX Playground 明确把「点一下就提交、不让改」列为反模式。我们的每一次发送都走用户自己的 key，不能一键替他花钱。
- chip 内容绑崩溃类型（Java / ANR / Native / 未知各一套），**不写「再详细一点」这类换了内容也成立的泛问**——AI UX Playground 把泛 chip 列为反模式。上限 3 条（ServiceTitan SuggestionList 设计上限 3、每条约 40 字符），一行横滚不换行（Atomus：边缘淡出的一行）。
- 生成中主按钮位变 **停止**，删掉状态行里另开的「停止」按钮。依据：Appetite UI「Generating 时把 Stop 放在同一个圆盘上」——主操作位就该是当前唯一能做的事。
- 新增 4 例测试（`SuggestFollowUpsTest`）：条数 1–3、无泛问词、不同类型不雷同、未知类型不空白。244 全绿。

## 1.6.12 · 2026-12-30

### 追问的取舍查到了实据，并修正了理由

1.6.11 的结构（片段只发一次、后面 append-only）**是对的**，但当时写的理由是
「省 token、防止模型被拽回日志」，这个理由不成立。查证后：

1. **DeepSeek 上下文缓存对所有用户默认开启**，但只在前缀**完整匹配**
   「已落盘的缓存前缀单元」时才命中。文档的「例二」明确说：第一轮 `A + B`、
   第二轮 `A + C`，第二轮**不命中**；要到第三轮 `A + D` 才可能命中公共前缀 `A`。
   → 所以每轮把「片段 + 新问题」重发一遍，恰好是**最不利于缓存**的结构。
2. **命中价是未命中的 1/50**（deepseek-flash 空闲时段：命中 0.02 元/百万 vs
   未命中 1 元/百万）。
3. 「更便宜 ≠ 更小」：缓存只是让重发变便宜，前缀**仍然留在上下文里、仍然被注意**。
   所以我们不重发片段，模型也照样看得见它——1.6.11 担心的「模型会忘掉具体行」
   并不存在。

因此这版只补可观测性，不改结构：

- `Outcome.Ok` 多带 `cacheHit`，从 `usage.prompt_cache_hit_tokens`
  （或 `prompt_tokens_details.cached_tokens`）读回来。
- 结果摘要行显示「命中缓存 N token」。**这就是自证**：追问时如果片段真没重发，
  这一轮输入的大部分应该都命中缓存；如果命中为 0，说明结构退化了。
- 3 轮上限的依据也改成了「上下文线性增长 + 缓存不保证持久」，而不是「省 token」。

# 更新记录

## 1.6.11 · 2026-12-30

### 分析完还能接着追问，但片段不重发

原来分析完就结束了：想问「哪一行该改」「第二处是不是同一个原因」，只能关掉弹窗重来一遍，
而且要把整段日志再发一次。

现在结论下面有「继续追问」，最多 3 轮。关键取舍**不是**做成自由聊天：

| 做法 | 为什么不用 |
|---|---|
| 每轮重发整段日志 + 新问题 | 见 1.6.12：会**破坏**服务端前缀缓存匹配，反而更贵更慢 |
| 维护完整多轮历史 | 片段本身几十行，再叠历史会越问越散 |

实际做法：片段和运行环境只在首条 user 消息里发一次，追问只追加
`上一轮结论 → 用户这句话 → 新结论`。所以第 2 轮请求体 ≈ 首轮 + 两条短消息。

配套：

- `AiAnalyzer.Turn(role, content)` 与 `buildMessages()` 抽成可测函数；
  首轮 2 条消息，追问轮 = system + 首轮 user + 历史 + 本次追问。
- 追问中不清空上一轮结论——结论留在屏幕上，等新的替换，不让人盯着空白等。
- 追问上限 3 轮，到顶明说「再往上挂上下文只会更贵更散，重开弹窗更省」。
- 「重跑」会清空对话历史，避免和上一轮的结论串味。

新增 5 例测试：首轮两条、首轮带片段、追问顺序正确、**追问时片段只出现一次**、
追问轮首条 user 不带原问题。

顺带踩了个坑记在这：`org.json.JSONObject` 在 JVM 单测里是 Android stub（调用即
`not mocked` 异常），所以 messages 先按纯 Kotlin 列表构造，再在调用点转 JSON——
测试也就不必为了一个 JSON 库去改 Gradle 测试配置。

## 1.6.10 · 2026-12-30

### AI 分析弹窗按「结果优先」重排，并补齐等待/失败/引用三条链路

对照 Sentry Seer、Perplexity 步骤折叠、PAIR/HAX 与几份 AI UX 状态清单逐条核过，改的是
**信息架构和状态**，不是配色：

| 原来 | 现在 | 依据 |
|---|---|---|
| 结论挂在开关和原文预览**最底下**，要滚一整屏才看到 | 结论置顶，发送配置在出结果后收起 | Seer 把根因作为主内容；Perplexity 答案落地后把过程折成一行 |
| 等待只有「已发出，等模型回答…」，读超时 90 秒无出口 | 分「正在连接 / 已回答 Ns」，并给**停止**；停止文案写明请求可能已在服务端跑完 | Nautilus、AI UX Playground：Stop 必须全程可见；进度无出口是最该避免的失败态 |
| 结论是一段不可选中的文本 | **可长按选中 + 一键复制**，并给「重跑」 | HAX 第 8/9 条：支持高效纠正与重来 |
| 结论里的「（L12）」只能自己找 | 抽出引用行做成 **chip，点一下关弹窗并滚到那一行**；H 前缀（磁盘回读）不显示，跳不过去就不假装能跳 | Seer「links back to the exact lines」；不确定就明说 |
| 失败只显示「没成功：HTTP 429 …」 | 按错误类型补一句**下一步怎么做**（换 Key / 等一两分钟 / Base URL 到 /v1 / 缩小片段） | compile7、figr：失败态必须有明确下一步，不能说「出了点问题」 |
| 结果出现后仍显示脱敏/折叠/自动发送三个开关（改了也不会重发） | 结果态收起，改成一行「本次发送 N 行 · 约 M token · 磁盘回读 K 行 · 用时 Ns」 | 配置属于「发之前要确认的事」，发完就该让位 |

新增 7 例测试：全角/半角括号的 L 行号映射、H 前缀不给跳、同行多次引用去重、
越界与 id 为负直接忽略、失败文案分类。

## 1.6.9 · 2026-12-30

### 崩溃相关的日志，采集时就留住

1.6.8 的思路是「被挤出缓冲后再去磁盘捞」——方向错了。既然分析需要哪几类行已经明确，
就应该在采集时按清单分层保留，而不是等丢了再找。这一版把保留区从「只有崩溃本体」
扩成三份：

| 保留区 | 容量 | 存什么 |
|---|---|---|
| `crashKeep` | 6000 | 崩溃本体（头 + 堆栈续行），供「只看崩溃」列表 |
| `contextKeep` | 3000 | 崩溃**前 40 行**前因 + 崩溃**后 30 行**（收尸、ANR 记录都在这段） |
| `sysKeep` | 1200 | 系统侧关键 tag：`ActivityManager`、`lowmemorykiller`、`am_anr`、`am_crash`、`Watchdog`、`libc` 等 |

配套改动：

- 新增滚动前因环 `preRing`（200 行，**与界面可见性无关**）：熄屏/后台时 `uiVisible=false`
  本来不进 buffer，而崩溃恰恰多发生在后台，靠 buffer 捞前因必然空。只存引用，代价可忽略。
- 新增 `LogRepository.analysisPool()`：三份保留区按 id 去重、升序合并，端给 AI。
  与 `crashKept()` 分开——后者是「只看崩溃」列表的口径，混进系统行会让过滤失去意义。
- `contextKeep` 用 `contextHigh` 水位去重：连续两次崩溃捞到的窗口会重叠，id 单调递增故水位判定成立。
- 系统侧判定**只按 tag、不扫 message**：这是每行的热路径，160 万行时多次 substring 搜索是实打实的开销。
- AI 分析的前因来源改为内存证据池，磁盘回读（1.6.8）降级为「连保留区都没覆盖到」时的兜底。

新增 7 例测试：前因被挤掉后仍拿得到最近 40 行、崩溃后 30 行固化、系统行不受刷屏影响、
熄屏后台也能固化、证据池去重升序、连续崩溃不重复、清空时一起清。

## 1.6.8 · 2026-12-30

### 崩溃前因被环形缓冲挤掉时，从磁盘日志回读

1.6.7 用全量内存列表补前因，但内存窗口本身只有几千行——崩溃早已滚出窗口时，
补出来的前因还是空的。这一版加了第三层兜底：**磁盘**。

三层来源，逐级退化：

| 层 | 容量 | 有什么 |
|---|---|---|
| 1. 内存全量 | `maxRows`（默认 2500） | 最近的行，最快 |
| 2. 崩溃保留区 | `crashKeep` 6000 行 | 只留崩溃本体（头 + 堆栈），**不含前因** |
| 3. 磁盘 `capture/*.log` | 32MB × 3 份 | **每一行都落了盘**（熄屏/后台照落） |

新增 `data/LogHistory.kt`：按「更早时刻 + 同 pid」从磁盘回读前因。

- 从最新分片开始，**只读尾部 1.5MB**（不把 32MB 整份读进内存），倒序扫；
- 落盘格式反解回 `LogEntry`：`time  pid  tid  level tag: message`；
- 续行（四个空格开头）并入它上面那条头行，不拆成独立行；
- 凑够 15 行就停，不必读更旧的分片；不够才继续往前翻；
- 返回「能追到的最早时刻」`earliest`，用来告诉用户到底补到哪一年哪一秒。

**编号用 `H` 前缀，与正文的 `L` 分开**：混在一套编号里，模型引「（L5）」时可能指到
插进来的历史行，用户对着看就对不上。这些行的 `id` 填 -1——它们在当前内存列表里不存在，
点结论也跳不过去（宁可跳不动，也不能跳错行）。SYSTEM 里也加了「H 前缀的行同样可以引用」。

**补不到就说补不到**：磁盘本身也是 3 份 × 32MB 滚动删除的，日志量极大时同样只覆盖最近
一段时间。弹窗里两种情况分开显示：

- 补到了：「崩溃前因已不在内存窗口，已从磁盘日志回读 15 行（H 前缀，最早到 2026-12-30 12:59:58.100）」
- 没补到：「崩溃前因已不在内存窗口，磁盘日志里也没找到更早的同进程记录（磁盘只保留最近几份，
  最早的可能已被滚动删除）」——用报错色，不假装成功。

新增 `LogHistoryTest` 5 例（用真实落盘格式的临时文件验证解析：只取更早的同 pid、续行并入头行、
无文件返回空、到上限就停、分片不够往更旧的找），`LogSegmentTest` 2 例（H 前缀与 id=-1、空历史不改片段），
`AiPromptTest` 2 例（H 前缀说明、SYSTEM 允许引用 H）。单测总数 212 → 221。

## 1.6.7 · 2026-12-30

### 崩溃分析：补上日志外的环境信息，并修「筛选把前因筛没了」

上一版把 prompt 写专业了，但没检查「实际发过去的东西够不够」。查出来 4 个缺口，补掉 4 个。

**缺口 1：筛选视图会把崩溃前因筛掉（真缺陷）**

`CrashEpisode.from` 本来会向上吸收 2 秒内同 pid 的行（`MAX_HEAD=15`），但它在**筛选后的
`visible`** 上扫。用户搜 `is:crash` 时视图里只剩崩溃行和堆栈，往前 15 行全是空的——
发出去的等于一个裸堆栈，而真正触发崩溃的那几条 W/I 早被筛走了。

修法：`buildEpisode` / `buildEpisodes` 新增 `contextPool`（未筛选的全量正序）。内部按崩溃头
`id` 在池里重定位，往前取 15 行前因，本体长度 `(to-headIdx)` 保持不变。池里找不到这个 id
就**沿用原列表原下标**，不做任何猜测。崩溃存档（`aiArchiveLines`）不传池——它是旧行副本，
不在当前窗口里，按 id 找不到就自动退回原样。

**缺口 2：没告诉模型栈是不是混淆的**

没导入 mapping 时帧名是 `at a.b.c(E:12)`。模型不知道这是 R8 混淆名，会照着 `a.b.c`
编出「a 包的 b 类在做什么」——规则里写了「不许编造」，但它不知道这里是假名。

现在 `userPrompt` 前置一段【运行环境】，明确写：

> 栈状态：未导入符号文件。若出现 a.b.c() 这类短包名的帧，那是 R8 混淆后的名字，
> 不要按字面推断真实类名或业务含义；需要确认真名就说明要 mapping。

导入过就换成「已导入符号文件，帧名多半已还原；仍看不清的帧不要猜」。

**缺口 3：机器与系统版本一条没发**

`Android 14（SDK 34）`、`Xiaomi 23127PN0CC` 现在都进 prompt。同一段日志在不同 Android 版本、
不同 ROM 上根因可能完全不同，以前模型只能靠猜。

**缺口 4：崩溃类型与重复次数没发**

`CrashEpisode.kind`（Java 异常 / ANR / Native）和 `repeats` 都已经算出来了，但没进 prompt——
SYSTEM 要求「按类型分流」，却没告诉它这次是哪种。现在写成
「崩溃类型：Java 异常（本次会话同签名已出现 6 次）」，只出现一次时不写次数。

实现细节：`AnalyzeEnv` 的字段全部由 UI 层填字符串，数据层不读 `Build`——单测不必起设备，
也能保证「发出去的环境描述」和「界面上看到的内容」是同一份。

新增 6 例测试：环境块内容与位置（必须在日志正文之前）、已符号化时换说法、单次崩溃不写次数、
无崩溃类型时仍给系统与设备、筛选视图补前因、池里找不到崩溃头时不瞎补。单测总数 206 → 212。

## 1.6.6 · 2026-12-30

### 崩溃头打上 `>>` 标记：让模型知道症状是从哪一行开始的

一段 60 行的片段里通常只有 1 行是崩溃头，其余是堆栈和噪声。以前不告诉模型入口在哪，
它得自己在几十行里找，容易抓错行；段里有多个崩溃时更容易串台。

现在 `LogSegment.render` 在生成 `Lnn | ` 前缀时，对 `isCrash` 的行加 `>> `：

```
L1 | >> 11-28 10:00:00.000 E/AndroidRuntime(100): FATAL EXCEPTION: main
L2 | 11-28 10:00:00.001 E/AndroidRuntime(100): java.lang.NullPointerException
L3 | 11-28 10:00:00.002 E/AndroidRuntime(100):     at a.b(C.kt:9)
```

只有崩溃头带标记，堆栈续行不带（续行 `isCrash=false`，不会被误标成第二个崩溃头）。
折叠生成的摘要行（`⟪…⟫`）同样不带。

配套三处：

- `PreparedSegment.crashHeads` 记录带标记的行数，`buildEpisodes` 多段拼接时累加。
- `SYSTEM` 第 3 条改写为「带 `>>` 的是崩溃头，也就是症状从这一行开始被记录；它通常不是根因点」，
  把标记含义和「报错帧≠bug 帧」绑在一起讲，不让模型把标记当答案。
- `userPrompt` 追加「行内带 >> 的是崩溃头，共 N 行」，没崩溃头时不出现这句。

依据：Sciencx 对 logcat 诊断 prompt 的实测——把目标行用 `>>` 前缀标出来，Gemini 的定位质量明显提升
（同一篇还验证了角色设定与长度约束，其余改动都是噪声）。

新增 4 例测试：崩溃头带标记 / 续行不带、普通片段无标记、SYSTEM 说明标记语义、userPrompt 报标记行数。
单测总数 201 → 206。

## 1.6.5 · 2026-12-30

### AI 提示词重写：从「讲清楚」变成「可核对」

旧版只有 4 条约束，实测三个坑：只禁「类名/方法名/堆栈帧」但没禁库行为与版本号，模型会写「这是
OkHttp 4.x 在 Android 12 上的已知问题」这类没法核实的断言；只要求标行号不要求引原文，模型写
「（L3）说明是空指针」而 L3 可能只有一行异常名；「能定位 / 不能定位」二分，逼模型把猜测写成结论。

新版按业界模板合并重写（QAPractices 移动崩溃分析模板、arXiv 2612.32895、arXiv 2312.10448、
it-tahir stack trace 模板），12 条硬约束：

- **事实与推断分开**：引用必须逐字照抄并标「（L12）原文」；片段里没有的类名、方法名、帧、
  **库行为、设备行为、版本号**一律不写，涉及版本细节标「需查证」。
- **置信度分级**：高（有直接证据行）/ 中 / 低，只有「高」能写成断言。
- **报错位置 ≠ 出错位置**（arXiv 2612 实测：61% 的案例里修复点在打印日志的方法之外）。
  禁止只看栈顶帧就给结论，必须往上追调用、回调来源、状态被提前清空的地方。
- **假设最多 3 个**，按可能性排序，每个都要「依据哪几行 + 一个能确认或排除它的具体检查」。
- **按崩溃类型分流**：Java 沿 `Caused by` 由内向外（最内层是直接原因、最外层是症状）；
  ANR 只看主线程卡在哪，不扯别的线程；native 看 signal、fault addr、第一个应用/第三方 `.so` 帧。
- 同一栈重复打印算**一次**崩溃；不同 pid/tid 行序≠时序，跨进程不串因果链。
- 证据不够就说「不足以定位」并点名缺什么（crash buffer / tombstone / ANR traces / 更早的 W 级前兆）。
- 「怎么修」分应用侧与系统侧（后者给绕过办法，不写「等厂商修」）。
- 输出纯文本，禁 Markdown 表格、代码围栏、emoji、加粗（要显示在手机小窗）。
- 五段固定结构 + 400 字上限（复杂崩溃 700），写完自检删掉无原文依据的话。

刻意**不写**「请一步步分析」这类思维链诱导语：arXiv 2312.10448 实测明文 CoT 把简洁性评分压到 0.2，
日志场景只需要结论和证据。

userPrompt 同步补上下文：告诉模型有多少重复行被折叠、片段里有几种不同崩溃签名（没有崩溃头也明说），
避免模型把去重后的视图当成原始规模、或把三次重复打印当成三次独立崩溃。

`MAX_TOKENS` 1200 → 1600，给 700 字中文留余量，避免长回答被截断在半句。

新增 `AiPromptTest` 13 例做契约测试：钉住上述关键约束存在、禁止 CoT 诱导语、限制 SYSTEM 长度。
单测总数 188 → 201。

## 1.6.4 · 2026-12-30

### 脱敏不再误伤：上下文词 + 白名单 + 熵 + 类型指纹

老实现只有一条 `[0-9a-fA-F]{16,}`，没有上下文判断，所以正经 hex 数据、指针、堆栈地址全被换成 `<长串>`；
另一头 UUID 因为 `-` 把每段切到 12 位以内，一条都不中——最典型的设备标识反而漏了。

现在按业界组合拳重写（`data/Redact.kt`）：

- **上下文词 + ±40 字符窗口**：附近没有 `id/token/session/trace/device/serial/hash/sign…` 的长串一律放过。
  词边界按「非字母数字」判定，`android_id=` 能命中，`android`、`provider` 里顺带的 id 不会。
- **形态白名单**：`0x…` 指针、堆栈帧里的地址（`at …` / `.kt:123` / `.so+0x`）、一行里三个以上长 hex（dump）都不动。
- **熵门槛**：`0000000000000000` 这种填充串（熵 0）不脱。
- **UUID 整体识别**：8-4-4-4-12 一次认全，不再被 `-` 切碎。
- **类型 + 短指纹替换**：`<hex:9f8a>`、`<uuid:550e>`、`<md5:3f1c>`、`<sha1:…>`、`<sha256:…>`。
  同一原值必然同一个码，AI 仍能判断「这两处是同一个 ID」——这是原来一律 `<长串>` 丢掉的信息。
- 长度对上 md5/sha1/sha256 也只算「更像」，真正动不动还是看上下文：
  无上下文的 32/64 位 hex 多半是校验和或表项，脱掉只会让排查更难。

`RedactTest` 新增 12 例钉住行为（不误伤、不漏 UUID、同值同码、dump/指针/堆栈不动）。单测总数 176 → 188。

## 1.6.3 · 2026-12-30

### AI 弹窗：按钮不再压内容；自动发送改成可选

- 布局：弹窗改成「外层限定整窗高度 + 内容区 weight 吃掉剩余空间」。
  内容再长也只在自己那块里滚，底部「设置 / 分析中…」永远在它下面——
  之前是「内容 420dp 滚动块 + 间距 + 按钮行」直接摞着，内容一撑满就把按钮顶上去压字。
- 自动发送变成可选项，两个地方都能改：
  - 弹窗里第三个开关「自动发送（关掉后要自己按「发送」）」；
  - 设置 → AI 日志分析里「打开就自动发送」，带两句话说明两种行为。
  - 默认仍然开（点一下就看到结论），关掉后外发必须用户亲手按。
  - 用 `sentOnce` 卡住：切开关不会把同一段日志重复发一遍，按钮文案在「发送 / 重试 / 关闭」之间正确切换。
- 顺带把设置弹窗套上同一套布局，避免以后加内容又把「保存」压住。

## 1.6.2 · 2026-12-30

### 熄屏 / 后台只落盘：不喂列表，也就没有重组

之前只要在采集，不管屏幕亮不亮、App 在不在前台，每条日志都照进 2500 行缓冲，
Compose 每 160ms 还要重算一遍过滤——熄屏时这些活全是白干。

- 新增 `UiPresence`：用 `ActivityLifecycleCallbacks` 记前台状态，用 `PowerManager.isInteractive` 记屏幕状态，
  热路径上每 2 秒才真查一次系统（查 PowerManager 比读一个布尔贵得多）。
- 熄屏或应用在后台时，条目**只进落盘文件，不进 UI 缓冲**：内存不涨、列表不重组。
  统计口径不变（总数、会话崩溃照算），崩溃段照留——崩了还是要第一时间能看到。
- `LogRepository.add(entry, uiVisible = false)` 就是这条通道：不 buffer、不 pending，但 total/crash/crashKeep 全走。
- 设置 →「存储与落盘」多一个「熄屏 / 后台只落盘」开关，默认开，可以关掉回到老行为。
- 醒过来不会「凭空冒出」熄屏期间的行——它们本来就没进内存，去「历史文件」里看，一条不少。

### 关于要不要做「无限回读」

查了同类实现（LogNote 的 scrollback、Logcat Reader 的 Unlimited with Memory Guard、Android Studio 自己的 Logcat），
结论一致：**都是有上限的窗口 + 落盘**，没人真的做内存无限。
所以窗口还是 2500 行（可调 500–20000），不把 20000 当默认——腾讯那篇实测「缓存越多 AS 越卡」。

## 1.6.1 · 2026-12-30

### 「会话崩溃 3」但点只看崩溃 0 条：这次是留存口径的问题，已改

不是崩溃判定又误报了——`SessionCrashes` 数的是**整个采集会话累计**，
而崩溃行跟普通行一样排在 `buffer`（默认 5000 行）里，160 万条下那 3 段早在几万行前就被挤出窗口，
于是顶部写 3、点下去 0。计数没错，列表看不见，这就是自相矛盾的全部来源。

三处改动：

- **崩溃段单独留一份**（`LogRepository.crashKeep`，最多 6000 行，只按崩溃量淘汰）：
  崩溃头开启一段，紧跟的堆栈续行一起留下，遇到普通行收尾。普通日志怎么滚都不影响它。
  「只看崩溃」/`is:crash` 时把这一段按 id 并回列表、去重、保持旧→新顺序。
- **续行不再被筛选条件掐掉**：续行是 RAW，本身永远匹配不上 `is:crash`、等级和关键词，
  原来先过条件再判续行，结果「只看崩溃」只剩一行 `FATAL EXCEPTION`，几十行堆栈全被自己的筛选吃掉。
  现在续行先按「跟随上一行」处理，上一行过筛才显示。
- **空态说清原因**：真的没有崩溃段可看时（旧版本留下的、或已超过 6000 行），
  不再只丢一句「当前筛选条件下没有匹配的日志」，而是写明「本会话崩过 N 次，那几段已不在内存里」，
  并给一个「打开崩溃存档」——崩溃一条一文件的落盘文件都在那儿。

## 1.6.0 · 2026-12-30

### 别人的 App 怎么读：不用导入，直接读它的 dex

结论先说：**别人的 App 没有 mapping.txt，永远拿不到，也不存在「通用对照表」**——
混淆名是每版构建随机分配的，`a.b.c` 在两家 App 里指的不是同一个类；
官方文档、腾讯云符号化文档都写明每版必须各自的表，有人扫过 7045 个 App 的 15183 个包体，一个都没找到。
R8 还顺手把 dex 里的 `SourceFile` 换成了 `r8-map-id-<构建hash>`（本项目的 release dex 实测就是），连文件名都不给。

所以换一条路走：**不还原名字，直接读那一段代码在干什么。**

- 崩溃归集面板每行多了个「读」：点它，LogLens 用 shell 通道 `pm path` 拿到对方安装包，
  复制到本应用外部目录（解析完立即删），逐个读 `classes*.dex`，把崩溃帧对应的方法体读出来。
- 展示的是两样「没有混淆、必须留着」的东西：
  - **它调用了哪些框架/库方法**：`String.length`、`Resources.getColor`、`JSONObject.get`……
    配上 `Caused by: NullPointerException` 就能判断是空串、资源缺失还是 JSON 越界；
  - **它引用了哪些字符串常量**：价格字段名、URL、错误模板。
- 类名/方法名仍是混淆的，这点改变不了——本来就没有对照表。
- 读不到时如实说原因：没有 shell 通道 / dex 被加固加密 / 帧不在安装包里（热修、插件化）。

### 实测

- 用本项目自己的 release dex 验证：`Symbolizer` 的混淆类 `t4.y1` 里，
  `g` 方法读出来是 `Context.getAssets`、`AssetManager.open`、`BufferedReader` + 字符串 `mapping.txt`，
  `b` 方法读出来是 `File.exists`、`File.getName`、`ArrayList.addAll`——和源码逐条对得上。
- `DexProbeTest` 用真 dex（javac + d8 现编）跑，5 个用例：命中调用、命中字符串、类不存在返回 null、
  截断/垃圾输入不崩、一句话概括。

## 1.5.3 · 2026-12-30

### 自授权改成自动，不再要用户点

- 启动时（`Application`）自动借 Shizuku 把 `READ_LOGS` + `DUMP` 授到本包；有 root 时跳过（root 通道更强），授过就不再重复。
- 设置页进入时也自动补一次，不再等人点按钮。
  - 原来两道门卡着它：启动线程写的是「有 Shizuku 就不自授权」，设置页又是个纯手动按钮——结果「以后不靠 Shizuku 活着」这件事永远不会发生。
  - 按钮保留为失败时的「重试自授权」，成功后变成不可点的「已自授权 READ_LOGS + DUMP」。
- 文案跟着改：Shizuku 在位时会说明「READ_LOGS 已授到本包，Shizuku 被杀掉后采集还能继续，只有诊断页要用它」。

## 1.5.2 · 2026-12-30

### 崩溃符号化改成「零导入」

- **本应用自己的 mapping 在构建时打进 APK**（`assets/mapping.txt`，只保留 `dev.loglens` 名下 374 个类的对照表）。LogLens 自己崩了，堆栈直接还原成真实类名/行号，用户不用导入任何东西。
  - 懒加载：只有堆栈里出现本应用包名时才解析，正常运行不付这份成本。
  - 外部导入的 mapping 仍然优先，内置的只做兜底。
- 这份内置表按构建产物现做，混淆名与本版 APK 一致；换版本时跟着重新生成。

### 修：新版 R8 的方法行认不出来

`mapping.txt` 里方法行现在把混淆行区间直接写在行尾（`18:24:void <init>(String):310:310 -> <init>`），
旧的解析只认老格式（行尾直接 `-> x`），结果导入任何新版 R8 的表，类名能还原、**方法名和行号还原不了**。
现在两种格式都认，混淆行区间当区间表用，行号按偏移换算。

### 设置页不再常驻「缺文件」

- 「崩溃符号化」收起成一行：`崩溃符号化 / 本应用已内置`，点开才展开说明与导入按钮。
- 文案讲清楚它只对「你自己构建的 release 包」有用，抓别人的 App 导入什么都不会变。

## 1.5.1 · 2026-12-30

### 修掉「明明没崩，却报会话崩溃 3」

两个来源，都修了：

1. **`Force finishing activity` 被当成崩溃头**。这是 ActivityManager 主动结束 Activity（切后台被杀、任务栈清理、划掉任务卡），每个应用退后台都可能来一行，和崩溃无关。已从崩溃头表里删掉——真正的崩溃仍由 `FATAL EXCEPTION` / `Fatal signal N (SIG…)` / `ANR in` / tombstone `*** *** ***` / `Abort message` 认。
2. **历史回放里的旧崩溃被算成本次会话的崩溃**。1.5.0 把「开始捕获之前」的历史解进内存窗口时，里面的旧 `FATAL EXCEPTION` 走了同一套计数、通知、快照、归档，于是刚点开始就凭空多出几次崩溃。
   - `LogEntry` 新增 `isHistorical` 与 `isLiveCrash`；
   - 会话崩溃数、崩溃通知、崩溃现场快照、崩溃归档全部只看 `isLiveCrash`；
   - 历史崩溃照样染色、照样能被 `is:crash` 筛出来，只是不计入本次会话。

### 顺带

- 旧版本按 `Force finishing` 写下的存档文件（`filesDir/crash/*.log`）在进日志页时清一次，「今日崩溃」不再带着假数据。
- 尾部回读窗口从 8000 收到 5000，与内存环形缓冲容量对齐，不再白解一部分马上被滚掉的行。

## 1.5.0 · 2026-12-30

### 用户能感知

- **历史整段直接落盘，进程内一条都不解码**：点「开始捕获」时先用 `logcat -d -B` 把整块环形缓冲原样写成文件（百万条约 150MB，纯字节搬运），再只把**尾部 8000 条**解进内存窗口。
- 「总计」仍然准：文件里属于目标进程的条目会被扫帧头数出来，计入总数，一条不少。

### 为什么这么做

- 之前卡的不是「读」，是「每一条都 new LogEntry + 两个 String」。百万条要 1~2 秒满载并产生上百 MB 临时分配，触发一轮轮 GC——这才是卡顿和耗电的来源。
- 整段直通之后，解码只发生在尾部和后续新增，成本从 O(百万) 变成 O(8000)。

### 实现

- `LogcatBinaryFrames.scan(file, keepTail, accept)`：只读帧头扫历史文件，不解 tag、不建 String，返回条数 / 尾部偏移 / 最后一条时间。
- `LogcatEngine.dumpHistory()`：`-d -B` 管道直通写文件（256KB 缓冲，上限 512MB），扫完回读尾部。
- 跟随进程用 `-T <历史最后一条的时间>` 接续，dump 与跟随之间不漏也不重。
- `LogRepository.primeBase(n)`：把「读过但没进内存」的条数加到总计上。
- 无 shell 通道 / 文件里没有目标进程条目时自动退回老的逐条解码路径，不会静默丢日志。

### 已知边界

- 往前翻超过 8000 条还看不到（全量在文件里，界面回读分段还没做，下一步）。
- 历史文件不自动清理，目前按会话一个文件；磁盘占用上限 512MB。

## 1.4.4 · 2026-12-30

### 用户能感知

- **撤掉 1.4.3 的「起始只回看 2 万条」**：那版会主动丢掉更早的历史，不接受。现在恢复成把整块环形缓冲从最老一条开始全读进来，一条都不少。
- 其余与 1.4.2 一致（root / Shizuku 走 `logcat -B` 二进制条目、顶栏显示「直读」）。

### 说明

- 撤回不等于问题解决：全量读进来那一下的卡顿还在，1.4.3 只是把它藏起来了。真正的做法在下一版：历史用 `-d` 直通写盘（JVM 不解码、不建对象），内存只物化尾部窗口，搜索走磁盘索引。

## 1.4.3 · 2026-12-29（已撤回）

- ~~起始只回看最近 2 万条~~（1.4.4 撤回：不接受丢历史）

## 1.4.2 · 2026-12-29

### 用户能感知

- **root / Shizuku 通道也吃上「不做文本格式化」这条收益了**：让 logcat 用 `-B` 吐二进制条目，我们自己拆帧。之前这两个通道只能读 `-v threadtime` 的格式化文本，等于白付一遍格式化和反解析。
- **顶栏的「直读」现在覆盖两种实现**：本进程直接读 logd（自授权通道）、logcat 吐二进制（root / Shizuku 通道），都显示「直读」；退回文本模式才显示「logcat」。
- **不认 `-B` 的机器自动降级**：一帧都没解出来、或帧头连续对不上，会自己切回 `-v threadtime` 并留一条说明，不会白屏。

### 已知限制

- 全局模式（抓整机镜像）仍用文本：那个模式要把 `events` 二进制协议并进同一条流，混进 `-B` 会让帧解析误判。跟随单个应用的日常场景已经全覆盖。


## 1.4.1 · 2026-12-29

### 用户能感知

- **顶栏常驻显示采集通道**：采集状态胶囊左边多一个「直读 / logcat」小标。之前的通道信息只写在日志列表里的一条诊断，被过滤条件（比如 `is:crash`）一筛就看不见了。
- **没走直读时会说清原因**：权限位还没授、本机有 root / Shizuku、或者这台机的 liblog 没导出读日志的符号，日志里会留一条明确的说明，不用再猜。


## 1.4.0 · 2026-12-29

### 用户能感知

- **采集改成直接读 logd 的二进制日志**（自授权通道）：以前是起一个 `logcat` 进程，让它把每条日志格式化成一行文本，我们再把这行文本拆回字段。现在直接从 logd 拿结构化条目，省掉「起进程 + 文本格式化 + 文本反解析」这三步。
- **同样的日志量，解析侧快了十几倍**：100 万条批量解码实测 142ms（约 704 万条/秒），原来走文本是 51.9 万行/秒。
- **时间戳不再逐行调 `SimpleDateFormat`**：秒+纳秒直接做整数民历换算，时区偏移缓存 5 分钟，并且时区变化会立刻跟上。
- **不会因此少功能**：直读只在「本机已给自己授过 READ_LOGS」时启用；有 root / Shizuku 时仍然走它们（那条路本来就不弹系统授权窗）。直读任何一步失败都会自动退回 logcat 子进程，界面上会留一条诊断说明原因。

### 已知限制

- 直读通道本轮只做了编译与解码单测验证，云端没有真机，**尚未在实机确认不同 ROM 的 `liblog` 都导出了 reader 符号**。没导出或权限被拦时会自动回退到 logcat，功能不受影响。


## 1.3.9 · 2026-12-29

### 用户能感知

- **折叠行和普通行不再互相顶掉槽位**：列表里「重复 N 条」的折叠头和普通日志行结构不同，以前滚动时 Compose 会拿一种去复用另一种，两边都白建一遍，快速滑动就容易掉帧。现在给这两类各自声明了类型，只在本类内部复用。


## 1.3.8 · 2026-12-29

### 用户能感知

- **日志刷到上百万条也不卡了**：原来每行都要跑一遍七组捕获的大正则，现在常用格式用位置扫描直接切，只有少见格式才回到正则。实测解析从 31.2 万行/秒提到 43.5 万行/秒。
- **熄屏、切到别的应用时不再空转**：以前不管在不在前台都每 160ms 捞一次列表改写界面状态；现在熄屏或后台只是让采集继续，界面侧完全停手，回来一次性补齐，屏幕关掉的时段基本不耗电。
- **一次涌进来太多行时不用插完再删**：单批超过列表容量时直接只取最近的那些，省掉“先插进界面再被裁掉”的两倍开销。


按版本倒序。App 里「设置 → 关于」的版本号对应这里的段落；Releases 页面每个 tag 的说明也从这里取。

## 1.3.7 · 2026-12-29

### 用户能感知

- **点搜索框的叉后，预设 chip 不再亮着**：以前叉只清搜索词，预设选中的高亮还在，看上去像还筛着。
- **叉现在是一次完整的“退出筛选”**：连预设带的级别、只看崩溃、书签、tag、pid 一起还原，避免出现“chip 灭了但列表还是被筛过的那几条”。
- **同一个预设再点一次就是取消**：像「原生 / DSP 报错」这种没有搜索词、压根没有叉可点的预设，现在也能点第二下退出。

## 1.3.6 · 2026-12-29

### 用户能感知

- **不再被系统授权弹窗反复骚扰**：之前掉权复查每 20 秒跑一次 logcat 探针，在没有 root / Shizuku 的机器上等于每半分钟弹一次「允许访问所有设备日志」。现在复查只读权限位，不弹窗。
- **执行路径也不再探针**：`exec` / 抓取进程分配改用权限位判断，不会再因为一次内部检测顺带弹窗。
- **深查留给手动**：设置页「重新检测」那条走 `deepCheck()`，只有你主动点才真读一次，用来区分「权限在但被挡」和「权限在且能读」。

## 1.3.5 · 2026-12-29

### 用户能感知

- **承认 Android 13 的「一次性日志访问」**：系统每次会话都会弹「允许访问所有设备日志吗」，只有「允许访问一次」可选——这是 LogcatManagerService 的护栏，第三方 app 没有持久放行的办法。设置页现在直说这件事，不再写「手机重启也还在」。
- **通道顺序改成 root > Shizuku > 自授权**：Shizuku 读 logcat 根本不弹那个窗，所以有 Shizuku 就先用它；自授权退为「没有前两者时的兜底」，代价是每次启动点一次允许。
- **有 root / Shizuku 时不再去探 READ_LOGS**：探一次就会弹一次系统窗，所以启动时和掉权复查都跳过，界面不为它弹窗。
- **自授权时顺手 `appops set READ_LOGS allow`**：部分 ROM 上能免掉那个弹窗；设不上也不影响 `pm grant` 的结果。
- **DUMP 与 READ_LOGS 解耦的好处**：诊断页和资源分析只吃 DUMP，不受「一次性日志访问」影响，这部分仍是真脱钩。

## 1.3.4 · 2026-12-29

### 用户能感知

- **点「重新授权」不再白点一次**：先查有没有可用通道（root / Shizuku），都没有就直接弹引导，告诉你这次该怎么补，而不是转几秒再丢一句「失败」。
- **按你手上有什么给最省事的那条**：装了面具但没给 su → 引导去管理器授权，并给「打开管理器」按钮；Shizuku 装着没运行 → 说明重启后要重开一次，并给「打开 Shizuku」；两样都没有 → 给两条 adb 命令 + 「复制命令」，接电脑跑一次就行。
- **命令直接可复制**：`pm grant` 两条（READ_LOGS + DUMP）已带好包名，粘进终端即可。

## 1.3.3 · 2026-12-29

### 用户能感知

- **权限被系统收回会有提醒**：日志页顶部会挂一条「日志权限被系统收回了」，说清为什么（重装、清数据、ROM 闲置重置、系统升级）并给一键「重新授权」，恢复后自动消失。
- **区分两种失效**：一种是权限位没了（被收回），一种是权限位还在但系统不让读（部分国产 ROM 的权限监控）。两种都提示，但文案不同，不再装作一切正常。
- **“先不管”可以关掉**：不想这次处理就点一下，本次进页面不再出现；下次启动还会再查一次。

## 1.3.2 · 2026-12-29

### 用户能感知

- **DUMP 也一起自授权**：以前只授 READ_LOGS，采集脱钩了但诊断页（最近 ANR、退出信息、dropbox）和资源分析还得靠 Shizuku。现在清单声明 DUMP，一次授权把两个权限都拿到，Shizuku 关掉后诊断类功能也能用。
- **授权结果分开说**：设置里会明确告诉你是「READ_LOGS + DUMP 都成」还是「READ_LOGS 成了、DUMP 没成（诊断页仍需 Shizuku）」，不再一句“成功”含糊过去。
- **包名查 uid 不再借 shell**：改用系统 PackageManager 本地取，少一次提权往返，没有 root/Shizuku 时也能正常按应用过滤。
- **清空缓冲先本地试**：有 READ_LOGS 就先在本进程清一次，被 ROM 挡下来才走 root / Shizuku，多数机器上不用再提权。

## 未发布（main）

### 用户能感知

- 修：**自授权 READ_LOGS 之前根本授不上**。上一版只在代码里调 `pm grant`，清单里却没声明 `READ_LOGS`，系统必然回一句 `Package ... has not requested permission android.permission.READ_LOGS`，等于这条通道一直是死的。现在清单里补上了声明（`tools:ignore="ProtectedPermissions"`，安装时不会授予，只为了让 `pm grant` 认得出这是本包 request 过的权限）；授权失败也不再只回一句「没成功」，而是把系统原文翻成人话：清单没声明 / 这台 ROM 不接受 pm grant / MIUI 缺「USB 调试（安全设置）」/ 找不到包名 / 命令成功但权限没生效。
- 修：**授权只校验「权限记成 granted」，不看真能不能读**。Flyme、部分 MIUI/ColorOS 会把权限记成 granted，但 logcat 照样被 logd 拒绝，于是界面显示「已自授权」，采集却一行也收不到。现在拿到权限后还会真跑一次 `logcat -d -b main -t 1`，退出码 0 且 stderr 里没有 denied/permission 才算这一级可用。
- 修：**面具（Magisk / KernelSU / APatch）适配**。原来只 `su -c id` 试一次 PATH 里的 `su`，失败就把结果永久缓存——用户在面具里点完「允许」还得重启 App 才认。现在：按 `su`、`/system/bin/su`、`/system/xbin/su`、`/sbin/su`、`/debug_ramdisk/su`、`/su/bin/su` 依次试；探测带 8 秒超时（Magisk v30.7 及更早会弹授权框，不点会一直等）；失败缓存 60 秒后自动重测，设置页另有「重新检测」按钮，清完缓存立刻重探。
- 新增：设置页直接写出**你装的是哪个面具、什么版本**（`su -v` 识别，Magisk 输出形如 `31.1:MAGISKSU`），并按实现给对应的下一步。**Magisk v31.1 起取消了 root 授权弹窗**——没预先授权就立即拒绝，所以提示改成「先去 Magisk 的超级用户里给 LogLens 授权」；v30.7 及更早才会弹框。KernelSU / APatch 默认拒绝，未授权时 execve 直接 ENOENT（表现为「没有 su」），提示改成「先去管理器里打开 root」。
- 修：**root 通道下采集会一行都收不到**。以前 root 后端只是把 `logcat` 直接在本进程 `ProcessBuilder` 起来，跑的仍是普通 app uid，除了自己的日志什么也读不到；现在 root 通道会把整条命令交给 `su -c` 执行。
- 修：`su -c` 的参数拼接。以前是把 `su -c "..."` 拼成一个字符串再由内部 `removePrefix` + `trim('"')` 拆回来，命令里一旦出现引号就会错；现在改成显式 `ProcessBuilder(su, "-c", 整条命令)`，不再自己加引号、也不再猜。

- 不用 Shizuku 也能抓日志了：新增「自授权 READ_LOGS」通道，一次性跑 `pm grant <包名> android.permission.READ_LOGS` 之后，抓日志走普通的 `ProcessBuilder` 直接读，Shizuku 挂着还是关掉都不影响采集。读取通道按四级自动选：root → 自授权 → Shizuku → 没有可用通道（设置页新卡片「读取通道与符号化」会把当前实际走的是哪一级写出来，SHIZUKU/NONE 时还带一个「自授权」按钮）。以前 Shizuku 一断（无线调试掉线、重启后服务没起来）采集就全停，现在只要自授权过一次，日志照样在跑。
- 崩溃堆栈能还原成源码了。设置页可导入 R8/ProGuard 的 `mapping.txt`（单文件）与 native 符号（单个 `.so` 或 Google Play 导出的 `symbols.zip`，zip 里的 `.so` 全部展开），之后 AI 分析、导出、分享出去的文本里，`at a.b.c.a(SourceFile:4)` 会变成 `at com.foo.Bar.run(Bar.kt:12)`，tombstone 的 `#00 pc 0000000000014560 libfoo.so` 会补上「→ Renderer::Run()」。行号按 R8 的区间子块换算（含内联），没有子块的普通方法用成员行自带的 `12:12` 直取；区间外的地址不硬认，宁可留 `libfoo.so+0x14560`。以前 release 包崩出来的堆栈全是 a/b/c，等于没法看。
- 点任意一行能问「这一行是什么意思」：行操作菜单里多了这一项，弹窗给三段——这是什么、常见原因、先查这里，底部附原文 240 字。内置 14 条规则（FATAL EXCEPTION / native 信号 / ANR / NPE / OOM / UnsatisfiedLinkError / ClassNotFound / 主线程网络 / SQLite / TransactionTooLarge / 权限被拒 / FileNotFound / binder died / 137 被杀）。认不出的 E 行会明确写「普通错误日志（不是崩溃）」——级别 E 只代表组件报了错，进程还活着，不构成崩溃。
- 首页能一键切到你正在用的应用：开启「使用情况访问」后，首页在读 4 秒一次前台应用，若它不是你当前选中的目标，就出一张小卡「你正在用 X / 切到它」。没开权限时显示引导「去开启」。只提示 + 一键切，不自动抢——正在看日志时被切走比不切更烦。
- 工具页新增「资源分析」：选中的应用按需要跑一次 `dumpsys`，把唤醒锁、Alarm、内存（TOTAL PSS / Java Heap / Native Heap）、电池（电量/温度/状态/健康）、Doze 白名单五段抓回来，卡片上先给结论再给正文。查「为什么后台耗电」「为什么被限制」不用再连电脑敲 adb。

- 修：「会话崩溃 3」「崩溃 今日 12」这类**假崩溃**。以前判定是拿整行做关键词包含（`FATAL EXCEPTION` / `ANR in ` / `Native crash` / `*** *** ***` …），于是应用自己把这些字打进日志就被算成崩溃——崩溃采集 SDK 的「Native crash handler installed」、业务日志里抄的「ANR in module is 3s」、第三方库的调试输出，全都会进账，顶部就冒出你根本没遇到的崩溃，点 AI 又切不出崩溃段（因为本来就没有崩溃行）。现在判定收紧成两条：正文必须**以崩溃头开头**（大小写不敏感），并且级别要到 ERROR 以上；级别未知的原始行剥掉时间戳后同样只看开头。整行 contains 的旧判定已删除。顺手补了单测：SDK/业务日志里提到崩溃字样、`AppOps: attributionTag not declared` 这类普通 E 行、I 级 ANR 文本都不再算崩溃，`FATAL EXCEPTION`、`Fatal signal 11 (SIGSEGV)`、E 级 `ANR in` 仍照常命中。
- 提醒：崩溃归集里**升级之前**记下的次数是旧判定留下的误报，升到这一版后进「崩溃 今日 N」点一次清空统计即可，之后只会有真崩溃。

- 崩溃现在会单独存下来。以前只有内存里最近几次（App 一重启就没了），现在每条崩溃落一个独立文件到 `crash-archive/` 下（最多留 50 个，超出删最旧的），文件里是「崩溃前上下文 + 完整堆栈」的纯文本，一条崩溃一个文件，能单独分享，也能在「崩溃归集」面板底部点「崩溃存档 N 条 · 可分析」直接交给 AI。AI 入口照样三级回落：当前视图有崩溃用实时的，没有就用内存存档，再没有就从磁盘存档里翻。

- 修：顶部写着「崩溃 3」、点 AI 却说「没检测到崩溃」，两句自相矛盾。原因不是数据丢了，是两套口径不同——顶部那个数是整个采集会话累计的崩溃行数（1.5M 行里崩过 3 次），而 AI 只在当前视图最近 600 行里找崩溃，那几次早就滚出环形缓冲了（缓冲只留最近几千行）。现在：崩溃行一进缓冲就抄一份整段（含前置上下文）到内存存档（最多留 20 次），AI 入口实时扫描落空时回落到存档分析，弹窗里会注明「这条崩溃已经滚出当前缓冲，取自会话存档」；存档也没有、但会话累计崩溃不为 0 时，提示改成「本会话崩溃 N 次都已滚出缓冲，没留下崩溃段」，不再谎报「没检测到崩溃」。顶部统计同时改口径为「会话崩溃 N」。

- 删掉「导入日志文件（不用 Shizuku）」这条离线通路。它只在 Shizuku 没跑或没授权时才露头，正常装了 Shizuku 根本看不到；库里为它留着 211 行解析器、一个离线视图单例、一条来源提示条和两个入口。现在一并清掉：首页那个按钮、工具条里的「打开日志文件」、离线来源条、`OfflineImport` / `OfflineLog`。记录落盘的历史文件面板还在，点文件名改用系统查看器打开。

- 修：1.2.10 里点「AI」或设置页的「AI 日志分析」直接闪退。原因是那一版直接用了 Miuix 0.9.2 自带的 `WindowDialog`，它内部（`DialogContentLayout.kt:184`）硬性要求 `LocalNavigationEventDispatcherOwner`——导航事件库分发返回手势用的 CompositionLocal。LogLens 是单 Activity、没接导航，这个 provider 是空的，弹窗刚组合出来就抛 `IllegalStateException: No NavigationEventDispatcher was provided via LocalNavigationEventDispatcherOwner`。现在由 `LogLensTheme` 用官方 helper `rememberNavigationEventDispatcherOwner(true, null)` 建一个根分发器并下发，WindowDialog 的返回手势有了依托；弹窗仍然是 Miuix 原生那套（大圆角浮层、标题 + 摘要 + 正文、底部按键行）。

- 日志页多选时那条底栏（复制 N / 分享 N / AI / 全选 / 退出）也换成 Miuix 的底栏，底色改用 Miuix 的 surface，不再是 M3 的 `BottomAppBar` + `surfaceVariant`。

- 其余所有弹窗一起统一成 Miuix 样式：高亮规则、崩溃归集、导出范围、日志文件、筛选预设、清空确认、取证页、设置页关于与隐私说明等十来处，以前是 Material 3 的 `AlertDialog`（tonal 底色、右下角双按钮），现在统一成大圆角 Miuix 卡片。做法是在 `ui/mx` 加了一个与 M3 同签名的 `AlertDialog` 封装（内部用 Miuix 卡片 + Compose 原生 Dialog），只替换 import，各处弹窗的文案、按钮、业务逻辑一行没动，避免逐个重写改坏逻辑。

- AI 的两个弹窗（设置 / 分析）改用 Miuix 自己画的弹窗，样式和 App 其余界面统一：大圆角浮层、标题下面带一行摘要（分析弹窗那行写「N 行 · 约 X token · 发往哪个 host」）、底部两个等宽按钮（取消描边、确认主色）。以前这两处用的是 Material 3 的 AlertDialog，弹出来跟整个 MIUI 风格界面不像一套。模型选择也从 M3 的下拉浮层改成弹窗里的卡片列表，选中项打勾。

- 点「AI」不再先弹一个空框等你按发送：工具自己挑好要发的行（有崩溃发崩溃事件，没崩溃按 ERROR→WARN→最近原文退档），弹窗一打开就直接把请求发出去，进来看到的是「分析中…」然后直接是结论。发出去的是哪几行仍然摆在弹窗里，默认折成一行「看看发了什么（N 行 · 约 X token）」，要核对点开就是原文；失败或想再问一次，底部按钮从「发送」变成「重试」。以前从多选进 AI、一条没勾时会弹「0 行 · 约 1 token · 没有选中任何日志」的空窗，纯属给人添堵。
- 日志页底栏加了常驻的「AI」按钮：以前要先进「多选」才冒出 AI，浏览日志时等于没有这个功能。现在点它——检测到崩溃就直接分析工具切好的那几段（不同签名最多 5 种）；没检测到崩溃也不让人手勾，自动带上最近的 ERROR / ASSERT 行（没有就退 WARN，再没有才退最近若干行原文）并说明带了多少条；没配 Key 就直接打开 AI 设置。
- AI 设置的模型不再靠手敲名字：填好 Key 后点「获取模型列表」，App 直接问端点 `GET {base}/models` 要回真实可用的模型，点选一个即可；存过 Key 的打开设置会自动拉一次。拉不到时说明是哪个环节失败（端点格式 / Key / 非 OpenAI 兼容接口）。
- 撤掉「我知道选中的日志会发到我填的服务」这个单独开关：启用开关本身就是同意，说明文字贴在开关下面，不再让用户勾两遍。
- 设置页新开一组「AI 分析」：端点、模型、API Key、启用开关都在这里，副标题直接写当前状态（未配置 / 填好了没开 / 已启用 + 模型名 + 端点）。以前这套配置只在日志页多选后的 AI 弹窗里，没抓到崩溃之前根本找不到入口。
- 首页把「Shizuku 没装 / 装了没启动 / 连上没授权 / 就绪」分四种情况说清楚：没装直接给下载页，装了没启动引导去无线调试里启动。以前这几种都只弹同一句「没找到 Shizuku，请先装好并用无线调试启动」，装了但没启动的人会以为装错了。
- 日志页多选后多一个「AI」：把选中的行（按时间正序、带 `L12 | ` 行号、可加前后文）发给你自己填的 OpenAI 兼容接口，让它指出报的什么错、证据在哪一行、怎么修。默认脱敏（key / token / 邮箱 / 手机号 / 长 hex），发送前有原文预览；Key 用 Keystore 加密存，功能默认关闭，首次要单独同意。
- AI 发送前自动折叠重复：连续刷屏（同一行反复出现）合并成一条并标注「又连续出现 N 次」；同一崩溃第二次出现只留一行指向首次展开的位置。不同异常各自完整保留（首行 `FATAL EXCEPTION: main` 里的异常名会往下扫到堆栈头再识别，不会把两种崩溃认成一种）。预览里会写「已折叠 N 行重复，识别出 K 种崩溃」，也可以关掉折叠看全量。
- 不用再自己挑哪几行是崩溃：日志页检测到崩溃时顶部会出横幅「检测到 N 种崩溃 · 最新：NullPointerException」，点「AI 分析」直接分析。发出去的是工具切好的完整事件——崩溃前 2 秒内同 pid 的上下文（往往就是触发点）+ 完整堆栈 + 收尾，并标出本体多少行、前置上下文多少行、同签名一共几次。一次能带上所有**不同签名**的崩溃（最多 5 种，按发生时间排列，段与段之间有标题行），同签名只保留最新一次并标注次数。手动点中堆栈中间一行，也会自动扩成整个事件。
- 修：离线导入的 txt 里崩溃行全被标成「非崩溃」——导入路径上有 5 处 `isCrash` 写死成 `false`，日志页「只看崩溃」对导入文件等于失效。
- 修：崩溃标记里的 `Process: `、`Force stopping `、`backtrace:` 会造成误报——任何打印进程信息的行、任何人手动停掉的应用、第三方库自己的调试输出都会被算成崩溃。换成 tombstone 头 `*** *** ***` 与 `Abort message`，并把被 `FATAL EXCEPTION` 覆盖的冗余 `*** FATAL EXCEPTION` 去掉。
- 日志解析认 `-v year`：行首多一个 `yyyy-` 也能正常解析。修前这种行整份文件会被并成一条巨型堆栈。
- 崩溃计数口径拆开：通知里是「崩溃行」（一条异常会占 `Process:`、`FATAL EXCEPTION`、`backtrace:` 好几行），按异常签名归集的**次数**在「崩溃统计」面板，两个数不再混着看。
- 「清空设备日志缓冲（`logcat -b all -c`）」改成两步确认：这一步会清掉整机所有 App 的缓冲，清完无法恢复，之前是一个按钮直接执行。
- release 包真的开 R8 了：自有类名与方法名会被重命名（只保留 Shizuku 反射要用的那个方法名），体积更小；崩溃堆栈用 `mapping.txt` 还原。
- 深度诊断补 dropbox 崩溃存档（logcat 滚掉之后仍能拿到 Java / native 崩溃与 ANR 文本），ANR 卡可抓 `bugreportz` 解出目标包线程栈原文。
- 首页加「导入日志文件（不用 Shizuku）」入口；离线导入改成按行流式读（上限 20 万行），几百 MB 的 txt 不再整份进内存。
- 采集失败即结束前台服务，失败原因改成可划掉的通知，不再常驻。

### 内部 / 安全

- 新增 `AiConfig`（Keystore AES/GCM 存 Key）、`LogSegment`（裁片段 + 五条脱敏正则）、`AiAnalyzer`（HttpURLConnection 直连，全程不打日志）、`AiDialogs`（设置与分析两个弹窗）。`LogSegment` 的裁剪与脱敏补了 6 条纯 JVM 单测。
- `AndroidManifest.xml` 申请 `INTERNET`：只在点「发送」时用到，不发送就不发请求。
- 依赖 SHA-256 全部钉在 `gradle/verification-metadata.xml`，镜像返回被替换的构件时构建直接中断。
- 新增 PR 安全审计闸门（14 类规则 + 逐提交复查）与 AI 评审机器人：只留评论、只发 Comment，不 Approve、不给 PR 打分。
- `LogScreen.kt` 2471 行拆成 6 个文件；`LogRepository` / `ProcNames` 改成可注入实例，补状态机单测。
- 修掉三处隐性问题：events 缓冲按子串筛包名会串包（`com.a` / `com.abc`）、`dumpsys activity exit-info` 的包名没加引号、`CaptureController` 的诊断日志先改状态再取 `fromState` 导致永远打印 `Idle`。
- 日志解析的年份推断状态按流拆开：主日志流与 events 流原来是两个线程共用一份，`lastMonth` 会互相顶，跨年判断整段错位。
- `ShellRunner` 的命令包装不再用 `{ cmd ; }` 分组（命令里出现 `}` 会被提前闭合），改成换行拼接。
- FileProvider 白名单收窄：不再用 `files-path path="."` / `cache-path path="."` 把整个私有目录挂到 `content://` 下，只放开实际会分享的目录。
- `CaptureController` 从进程级 `object` 单例拆成「`CaptureSession` 实例 + 门面」：会话状态归实例，五个静态测试开关（`CaptureHooks`）删除，单测直接注入假依赖。
- `CaptureSession` 跨线程读写的 `engine` / `writer` / `restarting` / `passive` / `lastArgs` 补 `@Volatile`：原来主线程写、logcat 读线程读，没有内存屏障时可能长期看到旧值。
- 崩溃现场快照的写盘从 logcat 读线程挪到 IO 作用域：原来写完那 200 行的瞬间，整条日志流是停的。

## 1.2.5（2026-11-26）

- 新增「问题反馈」页与自身运行日志：启动、授权结果、采集启停参数、日志流退出码、落盘失败、通道受限、自身崩溃现场，可一键复制或导出。
- 采集失败即退出前台并结束服务；失败原因改成可划掉的普通通知。
- 选择应用页提速：去掉 `GET_META_DATA`、label 4 路并发、结果与图标加内存缓存。
- 全仓库代码审查，修掉采集 / 落盘 / 诊断链路里能确认的问题（#2）。
- README：对比表只按类别讲、不点名第三方；删掉两处过度承诺（私有目录只看日志写出来的、Shizuku 被杀要重新激活）；构建一节给 Android Studio 与命令行两条路。

## 1.2.4（2026-11-26）

- 修掉「取证包」页面残留的旧叫法。
- 换成 1.2.4 的首页与工具箱实机截图。

## 1.2.3（2026-11-26）

- 「服务端日志取证」改名「取证包」，并在不确定文件叫什么时支持列目录直接选文件。

## 1.2.2（2026-11-26）

- 设置页新增「隐私说明」：逐条摊开实际申请的每一项敏感权限读什么、写到哪、不读什么。
- README 顶部加图标与三张实机截图。

## 1.2.1（2026-11-26）

- 首个打 tag 的版本：以 Shizuku 的 shell 身份按目标应用 uid 抓 logcat，崩溃 / ANR / 网络快照 / 工具箱 / 导出落地。

## 1.6.18 — root 探测改成「一次开机问一次」

用户质疑 1.6.17 的「无 su 二进制缓存 5 分钟」只是把 60 秒拉长到 5 分钟，
5 分钟过后照样再问，没 root 的机器永远在问，还是在费电。

查证：Magisk 官方安装流程是 patch image → flash → **重启**，
模块也是刷入后重启才在 post-fs-data 挂载。root 的有无只可能在重启后变。

- root 结论落盘 `loglens_probe`，并绑 `bootKey`（`currentTimeMillis - elapsedRealtime`）：
  同一次开机内命中就直接给答案，**零探测**；重启后 `bootKey` 变了才再探一次。
- 落盘分情况：连 su 二进制都没有 → 落盘 false（确定性）；拿到 uid=0 → 落盘 true；
  **有 su 但没拿到 uid=0 不落盘**（面具授权框可能还没点，落盘会把它钉死到下次重启），
  这种情况保留 60 秒后重试。
- 首页去掉 60 秒定时重算通道：改为 binder 事件 / 授权结果变化 / 回前台时才算。
- 权限位兜底 30 秒 → 60 秒。这是唯一还在定时问的东西，因为「取消授权」系统没给任何事件。
- 手动「重新检测」（`resetProbes()`）会清掉落盘，用户装完 Magisk 不想等重启可以自己点。
- 新增 `RootProbePolicyTest` 5 例，合计 256 全绿。

## 1.6.19 — 权限位也不再定时问

上一版还剩一个 60 秒兜底在问权限位。用户不接受，追问「这个不能解决掉吗」。

查证：
- Shizuku 官方 API 只有两种监听——`addBinderReceivedListener`/`addBinderDeadListener`（binder 生死）
  和 `addRequestPermissionResultListener`（**只报告你自己发起的那次请求**）。
  没有「授权被第三方撤销」的通知。
- Android 官方权限指南的要求是「**每次执行需要该权限的操作时，检查自己是否具有该权限**」
  —— 官方口径本身就用前校验，不是后台定时盯状态。
- AppOpsNext 一类成熟工具的做法写明：「打开时比、回前台时比，**关闭时不比**」。

落地：
- 首页删掉 60 秒定时。现在只在两个时机问权限：binder 生死事件、用户刚回到页面。
  页面一直开着不动时，一次 IPC 都不发。
- 真正要用权限的地方本来就在校验：`LogcatEngine.spawn()` 每次都调 `readLogsGranted()`，
  被撤销会在启动采集的那一刻立刻暴露（比 60 秒轮询准，轮询本身还有最长 60 秒的「说谎窗口」）。
- `permissionGranted()` 无缓存，直接 `checkSelfPermission`，不存在缓存污染。

## 1.6.20 — 追问到上限给一个就地出口

用户问「别家的 AI 追问也是像我们这样有次数限制吗，不是自由聊天吗」。

查证：
- 通用对话产品（ChatGPT / Claude / Gemini）**不限轮次**：OpenAI 帮助中心明确写免费版「可以**不限次数**地发送日常文本消息」，
  限制在用量额度和上下文窗口（ChatGPT 会提示「聊天已满」，那本质是体积上限，不是轮次上限）。
- 但「挂在某个任务结果下面的追问」普遍有预算：AWS 那篇对话式分析的设计笔记把多轮成本写成
  「调用数 × 每调用 token 成本」，用 prompt cache 把第 2 轮起 ~90% 的输入按缓存价算；
  客服 agent 的 re-ask limit 做法是「**到上限不是把对话停掉，而是把提问停掉**，然后必须给出两个出口：
  带着假设作答，或带着完整上下文转交」。
- arXiv 的 interruption budget 研究：把提问预算压到 1–3 个，成本降 36–73%，任务奖励仍保留 86–94%。

落地：
- 3 轮上限保留（这是给单次分析划边界，不是省钱硬墙——片段只发一次且吃前缀缓存，每轮其实很便宜）。
- 到上限不再只留一句「重开弹窗」的死路：直接给「重开一轮（同一段日志）」按钮，
  点了就地跑一次独立分析，不用关弹窗再回去找同一行。
- 文案改成说清真实原因（上下文够长了，再挂每轮都要重算）。

## 1.6.21 — 真正把 Material 3 拆掉

用户：「看看 UI 里面还有哪些是没有替换成 Miuix、还没有真正把 M3 给去掉的」。

扫出来的实际情况：
- **M3 组件**：0 个。Button/Card/TextField/Switch/Dialog/TopAppBar 全是 `ui/mx` 里的 Miuix 封装，早就替换干净了。
- **真正残留的是三样**：①`MaterialTheme.typography.*` 295 处（字号体系）②`val colors = MaterialTheme.colorScheme` 17 个文件（配色来源）③material3 依赖本身。

改法：
- 新建 `object AppType`（Theme.kt 内），9 个层级 TextStyle 自持，295 处 `MaterialTheme.typography.X` → `AppType.X`。
- 新建 `@Immutable data class AppColors`（22 个角色），替代 M3 的 ColorScheme。
- 17 个文件的 `MaterialTheme.colorScheme` → `MiuixTheme.colorScheme`。三个 Miuix 没有的角色做语义映射：
  `onSurfaceVariant → onSurfaceSecondary`、`outlineVariant → dividerLine`、`tertiary → tertiaryContainer`。
- **统一色板**：以前 `MiuixTheme` 用默认色、自己写的 UI 用 M3 色，页面上两套配色并存（mx 组件一个蓝、手写文字另一个蓝）。
  现在同一组色值同时喂给 `miuixDarkColorScheme/lightColorScheme` 和 `AppColors`，全 app 一份配色。
- 删掉 `implementation("androidx.compose.material3:material3")` 依赖，编译通过。
- `mx/MiuixCompat.kt` 的 `androidx.compose.material3.LocalContentColor` 一并去掉，只留 Miuix 的。
- **包体积 2,857,850 → 2,005,259 B（R8 前）→ 交付包 2,525,763 B，少了 ~330KB。**

没换的：图标仍是 `androidx.compose.material.icons`（Rounded）。那是 Material 2 的图标库，不是 M3；
Miuix 自带的 ~160 个图标对不上我们用的 Terminal / BugReport / Timeline / Memory / Save 等，
混两套图标风格只会更乱，所以留着。

