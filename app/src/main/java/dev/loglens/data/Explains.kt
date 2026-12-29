package dev.loglens.data

/**
 * 单行解释：把「这一行到底什么意思」讲清楚，不需要联网、不花 token。
 *
 * 定位是**本地的第一反应**，和 AI 分析分工：
 * AI 负责把整段崩溃串起来给结论（要 Key、要把日志发出去）；
 * 这里负责你在设备上瞄到一行时立刻有答案（异常名 → 这是什么 / 为什么常见 / 先查哪里）。
 */
data class Explain(
    val title: String,
    val what: String,
    val why: List<String>,
    val fix: List<String>
)

object Explains {

    private fun msg(e: LogEntry?): String = e?.message.orEmpty()

    private fun has(vararg keys: String): (LogEntry?) -> Boolean =
        { e -> keys.any { k -> msg(e).contains(k, ignoreCase = true) } }

    private val RULES: List<Pair<(LogEntry?) -> Boolean, Explain>> = listOf(
        has("FATAL EXCEPTION") to Explain(
            title = "Java 未捕获异常（真的崩了）",
            what = "应用主线程或某个线程抛出的异常没人接住，进程被系统终止。后面紧跟的 at 行就是崩溃现场。",
            why = listOf(
                "堆栈最上面那几帧是「崩在哪」，往下看第一条属于自己包的帧才是「谁触发的」",
                "有 Caused by 链时，最里层那个才是根因，外层往往只是包装"
            ),
            fix = listOf(
                "先看 Caused by 最内层异常类型（NPE / IllegalState / SQLite 等），回到对应代码行",
                "release 包名字被 R8 混淆过的话，导入 mapping.txt 还原后再看"
            )
        ),
        has("Fatal signal", "signal 11 (SIGSEGV)", "signal 6 (SIGABRT)", "signal 7 (SIGBUS)") to Explain(
            title = "Native 崩溃（.so 里出的问题）",
            what = "C/C++ 层收到了致命信号，进程直接被内核杀掉。Java 层捕不到，也不会有 Java 堆栈。",
            why = listOf(
                "SIGSEGV + fault addr 接近 0x0：空指针解引用",
                "SIGSEGV + 地址看着正常：访问已释放/越界内存（use-after-free）",
                "SIGABRT：native 代码自己 abort（断言失败、C++ 异常没接住）",
                "SIGBUS：对齐错误或 mmap 的文件被截断"
            ),
            fix = listOf(
                "看 backtrace 里属于自己 .so 的那几帧，导入未剥离的 .so 可还原函数名",
                "只出现在某个机型：先怀疑该机型的 ABI（arm64 / armeabi-v7a）与厂商 .so 冲突"
            )
        ),
        has("ANR in ") to Explain(
            title = "ANR（应用无响应）",
            what = "主线程被卡住超过 5 秒（输入事件）或广播/服务超时，系统判定无响应。",
            why = listOf(
                "主线程做 IO、等锁、等网络（StrictMode 会直接点名）",
                "跨进程 binder 调用对端卡住，主线程在等它返回",
                "GC 抖动、内存吃紧导致线程调度不上"
            ),
            fix = listOf(
                "进崩溃归集 → ANR 卡 → 抓 ANR 原文，看主线程栈卡在哪个方法",
                "如果栈里是 monitor 等待，去看谁持有那把锁"
            )
        ),
        has("NullPointerException") to Explain(
            title = "NullPointerException",
            what = "对一个 null 引用调用了方法或读了字段。",
            why = listOf(
                "接口/回调返回 null 没判空",
                "View 还没 inflate 或已被回收（Activity 销毁后仍持有）",
                "Kotlin 的 lateinit 未初始化就被使用"
            ),
            fix = listOf(
                "按堆栈定位到具体那行，往前找这个变量的赋值点",
                "Kotlin 项目优先查 lateinit 与 !! 的位置"
            )
        ),
        has("OutOfMemoryError", "Failed to allocate") to Explain(
            title = "OutOfMemoryError",
            what = "堆内存申请不到，通常不是「内存真不够」，而是某处一直不释放。",
            why = listOf(
                "Bitmap 未压缩/未复用，图片列表越滚越大",
                "静态集合/单例持有 Activity、Context",
                "大数组一次性分配（读整个文件进内存）"
            ),
            fix = listOf(
                "用资源分析看当前 PSS 与 Java Heap 走势",
                "抓一次 heap dump 看占比最高的类（需 debuggable 或 root）"
            )
        ),
        has("UnsatisfiedLinkError", "dlopen failed") to Explain(
            title = "UnsatisfiedLinkError / dlopen failed",
            what = "native 库加载失败，类里的 native 方法一调就崩。",
            why = listOf(
                "APK 里没有对应 ABI 的 .so（只打了 arm64，设备却是 32 位）",
                "依赖的其它 .so 缺失（比如 libc++_shared.so）",
                "系统版本太老，.so 用了新符号"
            ),
            fix = listOf(
                "解包 APK 看 lib/ 下有没有设备对应的 ABI 目录",
                "把 abiFilters 与 ndk abiFilters 对齐，别只保留一个"
            )
        ),
        has("ClassNotFoundException", "NoClassDefFoundError", "ClassNotFound") to Explain(
            title = "ClassNotFoundException / NoClassDefFoundError",
            what = "运行时找不到某个类，多半是打包或混淆配置的问题。",
            why = listOf(
                "R8 把反射/序列化要用的类删掉了（缺 keep 规则）",
                "多 dex 拆分后该类没进主 dex，冷启动早期被引用",
                "插件化/动态加载的类没在宿主里"
            ),
            fix = listOf(
                "给反射用到的类补 -keep 规则后重新出包",
                "看是不是在 Application 初始化阶段就引用了它"
            )
        ),
        has("NetworkOnMainThreadException") to Explain(
            title = "NetworkOnMainThreadException",
            what = "在主线程做了网络请求，Android 3.0 起直接抛异常拦住。",
            why = listOf("直接在 onClick / onResume 里发请求", "老代码里用了 HttpURLConnection 没切线程"),
            fix = listOf("挪到协程 IO / 线程池，主线程只处理结果", "顺手检查同一条链路上的数据库与文件读写")
        ),
        has("SQLiteException", "SQLiteConstraintException", "database is locked") to Explain(
            title = "SQLite 异常",
            what = "数据库操作失败：约束冲突、库被锁、表结构不对。",
            why = listOf(
                "并发写同一个库没加事务/没串行化",
                "升级时 schema 变了但没写迁移",
                "磁盘满或库文件损坏"
            ),
            fix = listOf("写操作串行进单线程或加事务", "检查 onUpgrade 的迁移路径与磁盘剩余空间")
        ),
        has("TransactionTooLargeException") to Explain(
            title = "TransactionTooLargeException",
            what = "跨进程（binder）一次传的数据超过约 1MB 上限。",
            why = listOf("Intent 里塞了大 Bitmap/大 List", "onSaveInstanceState 里存了大数据"),
            fix = listOf("大数据走文件/URI 传递，Intent 只放标识", "Bundle 只存轻量状态")
        ),
        has("Permission Denial", "SecurityException") to Explain(
            title = "权限被拒 / SecurityException",
            what = "调用了没有权限的接口，或跨应用访问了别人的私有资源。",
            why = listOf(
                "清单里没声明，或运行时权限没申请/被用户拒绝",
                "Android 11+ 的包可见性（queries）没配，查不到目标应用",
                "访问了 /data 下别的应用目录"
            ),
            fix = listOf("核对清单声明与运行时申请时机", "查 queries / exported 配置是否与调用方匹配")
        ),
        has("FileNotFoundException", "ENOENT", "No such file or directory") to Explain(
            title = "文件不存在",
            what = "按路径打开文件失败，路径不存在或不可读。",
            why = listOf("拼接路径时用了错的分区（外部存储 vs 内部 files）", "分区存储后仍按旧路径访问", "文件被清理/未创建"),
            fix = listOf("打印绝对路径核对，改用 context.filesDir / getExternalFilesDir", "Android 10+ 走 MediaStore 或 SAF")
        ),
        has("binder died", "DeadObjectException", "DEAD_OBJECT") to Explain(
            title = "对端进程死了（binder died）",
            what = "正在通信的另一个进程挂了，binder 调用直接失败。",
            why = listOf("对端被杀（后台限制、崩溃、被系统回收）", "自己持有已失效的 binder 引用"),
            fix = listOf("重连并做重试/降级", "查对端是不是同时有崩溃或 137 退出记录")
        ),
        has("137", "Killed", "SIGKILL") to Explain(
            title = "被系统杀掉（137 / SIGKILL）",
            what = "通常是内存压力或后台策略把进程杀了，不是代码崩的。",
            why = listOf("前台服务没保活/被厂商省电策略清掉", "内存峰值过高被 LMK 选中", "用户手动强停"),
            fix = listOf("深度诊断里看 137 退出分区与 events 的 am_kill 记录", "前台服务按规范挂常驻通知")
        )
    )

    /** 一行 → 解释。认不出来返回 null（界面就不显示这个入口的结果） */
    fun explain(entry: LogEntry?): Explain? {
        if (entry == null) return null
        if (entry.message.isBlank()) return null
        for ((match, ex) in RULES) {
            if (match(entry)) return ex
        }
        return null
    }

    /** 认不出时的兜底：告诉他这行只是错误日志，不是崩溃 */
    fun fallback(entry: LogEntry?): Explain? {
        if (entry == null) return null
        if (entry.isCrash) return null
        val level = entry.level
        return when {
            level.priority >= LogLevel.ERROR.priority -> Explain(
                title = "普通错误日志（不是崩溃）",
                what = "级别 E 只表示「这个组件报了错」，进程还活着，所以它不构成崩溃。",
                why = listOf(
                    "很多系统组件与应用的基础库都会常态打 E 行（AppOps、传感器算法、音频 HAL 等）",
                    "第三方 SDK 自己 catch 了异常也会打印 E + 堆栈，那是它自己记的账"
                ),
                fix = listOf(
                    "先看 tag 是不是你关心的那个组件，再决定要不要继续查",
                    "真的崩了的话，会有 FATAL EXCEPTION / Fatal signal / ANR in 这类固定开头的行"
                )
            )
            else -> null
        }
    }
}
