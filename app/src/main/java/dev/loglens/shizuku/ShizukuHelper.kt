package dev.loglens.shizuku

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import dev.loglens.diag.SelfLog
import rikka.shizuku.Shizuku

/**
 * Shizuku 权限与生命周期封装。
 *
 * 说明：Shizuku 13.1.5 的 `Shizuku.newProcess` 能以 shell(uid 2000) 身份拉起子进程，
 * 这正是读取第三方应用日志的唯一非 root 通道。
 */
object ShizukuHelper {

    const val PERMISSION_REQUEST_CODE = 4220

    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"

    /**
     * Shizuku+ 主包：与官方并存，Android 17 / 联发科 / 重启后自启这些修复都在它上面。
     * 注意它自己的 authority 与官方不同，只认官方包名的 Shizuku API 直连不到；
     * 能连有两种前置——装它的 Drop-In 版（包名就是官方包名），或装 Compat-Hub。
     * 这里把它算进「已安装」，是为了不在用户已经装好的情况下还催他去下载。
     */
    private const val SHIZUKU_PLUS_PKG = "af.shizuku.plus.api"
    private const val SUI_PKG = "com.rikka.sui"

    private val MANAGER_PKGS = listOf(SHIZUKU_PKG, SHIZUKU_PLUS_PKG, SUI_PKG)

    private const val SP_NAME = "shizuku_state"
    private const val KEY_ASKED = "asked_once"

    private var pendingListener: Shizuku.OnRequestPermissionResultListener? = null
    private var lastResult: ((Boolean) -> Unit)? = null

    /**
     * 订阅 Shizuku binder 的出现/消失，返回注销函数。
     *
     * 官方就是给事件用的：`Shizuku` 里有一对 `OnBinderReceivedListener` / `OnBinderDeadListener`，
     * 用来 track binder 的生死（RikkaW 在 issue #73 里也是这么答的）。有了它就不该再拿
     * `pingBinder()` 当心跳轮询——那每问一次就是一次跨进程调用。
     *
     * 用 sticky 版注册：注册的瞬间如果 binder 已经活着，会立刻回调一次，
     * 免得「页面打开时 Shizuku 早就起来了，却要等下一次事件才更新」。
     */
    fun observeBinder(onChange: () -> Unit): () -> Unit {
        val received = Shizuku.OnBinderReceivedListener { runCatching { onChange() } }
        val dead = Shizuku.OnBinderDeadListener { runCatching { onChange() } }
        val okReceived = runCatching {
            Shizuku.addBinderReceivedListenerSticky(received)
            true
        }.getOrDefault(false)
        val okDead = runCatching {
            Shizuku.addBinderDeadListener(dead)
            true
        }.getOrDefault(false)
        return {
            if (okReceived) runCatching { Shizuku.removeBinderReceivedListener(received) }
            if (okDead) runCatching { Shizuku.removeBinderDeadListener(dead) }
        }
    }

    fun isBinderAlive(): Boolean = try {
        Shizuku.pingBinder()
    } catch (t: Throwable) {
        false
    }

    fun isPermissionGranted(): Boolean = try {
        isBinderAlive() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (t: Throwable) {
        false
    }

    fun shouldShowRationale(): Boolean = try {
        isBinderAlive() && Shizuku.shouldShowRequestPermissionRationale()
    } catch (t: Throwable) {
        false
    }

    /**
     * 用户已勾选「拒绝且不再询问」：此时 requestPermission 不会再弹窗，必须去 Shizuku 应用里
     * 手动勾选本应用，否则界面会一直停在「未授权」。
     *
     * 注意：首次使用、从未请求过时 shouldShowRationale 同样是 false，所以要用本地记录区分。
     */
    fun needManualGrant(context: Context): Boolean {
        if (!isBinderAlive() || isPermissionGranted()) return false
        val asked = context.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ASKED, false)
        return asked && !shouldShowRationale()
    }

    private fun markAsked(context: Context) {
        runCatching {
            context.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ASKED, true).apply()
        }
    }

    fun requestPermission(context: Context? = null, onResult: (Boolean) -> Unit) {
        if (!isBinderAlive()) {
            SelfLog.w("shizuku", "请求授权：binder 不可用，直接返回 false")
            onResult(false)
            return
        }
        if (isPermissionGranted()) {
            SelfLog.i("shizuku", "请求授权：已有权限")
            onResult(true)
            return
        }
        releaseListener()
        val listener = Shizuku.OnRequestPermissionResultListener { code, grantResult ->
            if (code == PERMISSION_REQUEST_CODE) {
                val granted = grantResult == PackageManager.PERMISSION_GRANTED
                SelfLog.i("shizuku", "授权结果：granted=$granted (code=$code, result=$grantResult)")
                // 只有真正被拒绝才记「问过了」。请求还在弹窗中时 shouldShowRationale 也是 false，
                // 如果在发起前就记，会把「弹窗等待中」误判成「拒绝且不再询问」。
                if (!granted) context?.let { markAsked(it) }
                val cb = lastResult
                releaseListener()
                cb?.invoke(granted)
            }
        }
        pendingListener = listener
        lastResult = onResult
        try {
            Shizuku.addRequestPermissionResultListener(listener)
            Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
        } catch (t: Throwable) {
            SelfLog.e("shizuku", "请求授权抛出异常", t)
            val cb = lastResult
            releaseListener()
            cb?.invoke(false)
        }
    }

    /**
     * 注销监听并把待回调一起清掉。页面销毁时必须调用：`lastResult` 捕获的是 Activity context，
     * 不清会把已销毁的页面一直挂在静态字段上。
     *
     * 注意：需要回调的调用方要先自己取走 `lastResult`，这里会清空。
     */
    fun releaseListener() {
        pendingListener?.let {
            runCatching { Shizuku.removeRequestPermissionResultListener(it) }
        }
        pendingListener = null
        lastResult = null
    }

    /** 尝试拉起 Shizuku / Shizuku+ / Sui 管理器 */
    fun openShizukuManager(context: Context): Boolean {
        for (pkg in MANAGER_PKGS) {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: continue
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }.onSuccess { return true }
        }
        return false
    }

    /** 任一管理器装着就算装了：决定首页是「去下载」还是「去启动」，不再催已经装好的人 */
    fun isShizukuInstalled(context: Context): Boolean {
        return MANAGER_PKGS.any { pkg ->
            runCatching {
                context.packageManager.getPackageInfo(pkg, 0)
                true
            }.getOrDefault(false)
        }
    }
}
