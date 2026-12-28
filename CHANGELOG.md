# 更新记录

按版本倒序。App 里「设置 → 关于」的版本号对应这里的段落；Releases 页面每个 tag 的说明也从这里取。

## 未发布（main）

### 用户能感知

- 首页把「Shizuku 没装 / 装了没启动 / 连上没授权 / 就绪」分四种情况说清楚：没装直接给下载页，装了没启动引导去无线调试里启动。以前这几种都只弹同一句「没找到 Shizuku，请先装好并用无线调试启动」，装了但没启动的人会以为装错了。
- 日志页多选后多一个「AI」：把选中的行（按时间正序、带 `L12 | ` 行号、可加前后文）发给你自己填的 OpenAI 兼容接口，让它指出报的什么错、证据在哪一行、怎么修。默认脱敏（key / token / 邮箱 / 手机号 / 长 hex），发送前有原文预览；Key 用 Keystore 加密存，功能默认关闭，首次要单独同意。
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
