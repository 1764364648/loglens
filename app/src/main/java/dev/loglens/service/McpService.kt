package dev.loglens.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import dev.loglens.MainActivity
import dev.loglens.mcp.McpConfig
import dev.loglens.mcp.McpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * MCP 接入的前台服务。
 *
 * 为什么必须是个 Service：MCP 的连接是**外部发起的、随时可能来**的，不能等界面在前台。
 * 没有前台服务，App 一退到后台就是 Android 的「后台进程」，几秒后被杀，
 * 电脑那头从 `Connection refused` 一路排查到你会怀疑防火墙。
 *
 * 用 `specialUse` 而不是 `dataSync`：Android 15 起 dataSync 类前台服务有
 * 「每 24 小时累计 6 小时」的硬上限，超了系统直接掐；specialUse 没有这个计时器。
 * 采集服务已经是这么声明并跑稳的，这里沿用同一套。
 */
class McpService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var ticker: Job? = null
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                McpServer.stop()
                shutdown()
                return START_NOT_STICKY
            }

            else -> {
                val cfg = McpConfig(this)
                // 用户关掉了开关，但系统按 START_STICKY 又把它拉起来：此刻不该自作主张开服务
                if (!cfg.enabled) {
                    shutdown()
                    return START_NOT_STICKY
                }
                val err = runCatching { startServer(cfg) }.exceptionOrNull()
                if (err != null) {
                    // 一定要把原文留下来。之前这里只判 isSuccess，异常被整个吞掉，
                    // 界面只看到「开关是开的、端口没监听」，真实原因（端口占用 / 权限被拒 /
                    // ROM 拦前台服务）全丢了，只能猜。
                    val detail = err.message ?: err.javaClass.simpleName
                    cfg.lastError = "${err.javaClass.simpleName}: $detail"
                    notifyFailed(this, detail)
                    shutdown()
                    return START_NOT_STICKY
                }
                cfg.lastError = null
                startTicking(cfg)
            }
        }
        return START_STICKY
    }

    private fun startServer(cfg: McpConfig) {
        // 顺序重要：startForegroundService 之后系统只给 5 秒，超时直接抛
        // ForegroundServiceDidNotStartInTimeException 打死进程。原来是先 bind 再
        // startForeground，bind 一慢或被拒，前台身份迟迟登记不上，表现就是
        // 「开关打了、服务没起来」且没有任何原因。现在先占住前台身份，再开端口。
        startForegroundCompat(buildNotification(cfg.port, cfg.lanReachable, 0, starting = true))
        foregroundStarted = true
        val port = McpServer.start(this, cfg.port, cfg.lanReachable, cfg.token).getOrThrow()
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTI_ID, buildNotification(port, cfg.lanReachable, 0, starting = false))
        }
    }

    /** 连接数是唯一会变的数字：10 秒刷一次通知，让用户扫一眼就知道有没有人在看他的日志 */
    private fun startTicking(cfg: McpConfig) {
        if (ticker != null) return
        ticker = scope.launch {
            var last = -1
            while (isActive) {
                val n = McpServer.activeConnections
                if (n != last && foregroundStarted) {
                    last = n
                    runCatching {
                        val nm = getSystemService(NotificationManager::class.java)
                        nm?.notify(NOTI_ID, buildNotification(McpServer.port, cfg.lanReachable, n))
                    }
                }
                delay(10_000L)
            }
        }
    }

    private fun buildNotification(port: Int, lan: Boolean, conns: Int, starting: Boolean = false): Notification {
        val host = if (lan) {
            McpServer.localAddresses().firstOrNull() ?: "本机 IP"
        } else {
            "127.0.0.1"
        }
        val title = if (starting) "AI 接入正在启动 · :$port" else "AI 接入已开启 · :$port"
        val text = buildString {
            if (starting) {
                append("正在占住端口，若这条通知一直不变，说明端口没能开起来")
            } else {
                append(host).append(':').append(port).append("/mcp")
                if (conns > 0) append("  ·  当前 ").append(conns).append(" 个连接")
            }
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, McpService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "关闭接入", stop).build())
            .build()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTI_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTI_ID, notification)
        }
    }

    private fun notifyFailed(context: Context, detail: String) {
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val open = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            nm.notify(
                NOTI_ID_FAILED,
                Notification.Builder(context, CHANNEL_ID)
                    .setContentTitle("AI 接入没能启动")
                    .setContentText(detail.take(140))
                    .setStyle(Notification.BigTextStyle().bigText(detail))
                    .setSmallIcon(android.R.drawable.stat_sys_upload)
                    .setAutoCancel(true)
                    .setContentIntent(open)
                    .build()
            )
        }
    }

    private fun shutdown() {
        ticker?.cancel()
        ticker = null
        if (foregroundStarted) {
            foregroundStarted = false
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
            }
        }
        stopSelf()
    }

    override fun onDestroy() {
        ticker?.cancel()
        ticker = null
        // 服务被系统回收时也要真的把端口放掉，否则下次 start 会撞上「地址已在使用」
        McpServer.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "dev.loglens.MCP_START"
        const val ACTION_STOP = "dev.loglens.MCP_STOP"
        private const val CHANNEL_ID = "mcp"
        private const val NOTI_ID = 2001
        private const val NOTI_ID_FAILED = 2002

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "AI 接入（MCP）",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "让电脑上的 AI 通过局域网读取日志，关闭后端口立即释放"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }

        fun start(context: Context) {
            val intent = Intent(context, McpService::class.java).setAction(ACTION_START)
            // 启动请求本身也可能被系统直接拒掉（Android 12+ 的
            // ForegroundServiceStartNotAllowedException 就发生在这一步，进程都还没起来）。
            // 原来这里没有任何兜底，异常会甩到调用方的工作线程上，界面上什么都不会变。
            val err = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.exceptionOrNull()
            if (err != null) {
                McpConfig(context).lastError =
                    "${err.javaClass.simpleName}: ${err.message ?: "系统拒绝启动前台服务"}"
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.startService(Intent(context, McpService::class.java).setAction(ACTION_STOP))
            }
            // 服务没起来过（例如开关是关的）时上面的 startService 会静默失败，兜底直接停
            runCatching { context.stopService(Intent(context, McpService::class.java)) }
        }
    }
}
