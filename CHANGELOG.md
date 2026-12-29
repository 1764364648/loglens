# 更新记录

按版本倒序。App 里「设置 → 关于」的版本号对应这里的段落；Releases 页面每个 tag 的说明也从这里取。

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
