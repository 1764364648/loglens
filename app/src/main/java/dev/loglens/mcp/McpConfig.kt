package dev.loglens.mcp

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom

/**
 * MCP 接入配置。
 *
 * 单独一份 SharedPreferences 而不是塞进 [dev.loglens.data.Prefs]：这组配置只跟
 * 「外部 AI 能不能连进来」有关，用户点「重置」时不应该被一起清掉，
 * 而且 token 的读写路径越短越好核。
 *
 * 关于 token 的保管方式，这里如实说明：**明文存在 App 私有目录的 SharedPreferences 里**，
 * 没有做 Keystore 加密。理由是它防不住 root——能读 /data/data 的人本来也能读日志本身，
 * 加一层 AES 只会多出一个「密钥失效后 token 静默变成空」的失败模式。
 * 真正的边界是：只绑局域网、必须带 token、默认只读、日志默认脱敏。
 */
class McpConfig(context: Context) {

    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("loglens_mcp", Context.MODE_PRIVATE)

    /** 是否让 MCP 服务随采集一起常驻 */
    var enabled: Boolean
        get() = sp.getBoolean(KEY_ENABLED, false)
        set(v) = sp.edit().putBoolean(KEY_ENABLED, v).apply()

    /** 监听端口。8765 是 MCP 社区里 Android 侧常用的一个，避开 8080（一堆 App 抢） */
    var port: Int
        get() = sp.getInt(KEY_PORT, 8765).let { if (it in 1024..65535) it else 8765 }
        set(v) = sp.edit().putInt(KEY_PORT, v.coerceIn(1024, 65535)).apply()

    /**
     * 局域网可达。true = 绑 0.0.0.0（电脑同 Wi-Fi 直连）；
     * false = 只绑 127.0.0.1（只有 adb forward 能进）。
     */
    var lanReachable: Boolean
        get() = sp.getBoolean(KEY_LAN, true)
        set(v) = sp.edit().putBoolean(KEY_LAN, v).apply()

    /**
     * 访问 token。首次取时现场生成并写回。
     *
     * 不做「为空就放行」那种兼容口子——那等于给所有局域网设备开门，
     * 而且开关写反了根本看不出来。
     */
    var token: String
        get() {
            val cur = sp.getString(KEY_TOKEN, null)
            if (cur != null && cur.length >= 32) return cur
            val fresh = newToken()
            sp.edit().putString(KEY_TOKEN, fresh).apply()
            return fresh
        }
        set(v) = sp.edit().putString(KEY_TOKEN, v).apply()

    /** 换一个 token，旧的那份立刻失效 */
    fun rotateToken(): String {
        val fresh = newToken()
        token = fresh
        return fresh
    }

    /** 是否曾经生成过（只用于 UI 显示，不参与鉴权） */
    val hasToken: Boolean get() = (sp.getString(KEY_TOKEN, null)?.length ?: 0) >= 32

    /**
     * 上一次启动失败的原因（原文，含异常类名）。
     *
     * 之前这里没有这份记录：服务起不来时只在通知栏丢一句「端口可能被占用」，
     * 界面上的开关照样是绿的、标题写「未开启」，用户既不知道失败、也拿不到能查的东西。
     * 现在把真实异常留在这里，AI 接入页直接显示，端口占用、权限被拒、ROM 拦前台服务
     * 一眼能分开。
     */
    var lastError: String?
        get() = sp.getString(KEY_LAST_ERROR, null)
        set(v) {
            if (v == null) sp.edit().remove(KEY_LAST_ERROR).apply()
            else sp.edit().putString(KEY_LAST_ERROR, v).apply()
        }

    companion object {
        private const val KEY_ENABLED = "enabled"
        private const val KEY_PORT = "port"
        private const val KEY_LAN = "lan"
        private const val KEY_TOKEN = "token"
        private const val KEY_LAST_ERROR = "last_error"

        private fun newToken(): String {
            val bytes = ByteArray(24)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
