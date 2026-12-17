package me.codex.yuanbaodaily.config

import android.content.Context
import me.codex.yuanbaodaily.BuildConfig
import me.codex.yuanbaodaily.automation.AutomationBridge

/**
 * 运行方式：一个 APK 同时支持两种跑法，由用户在这里二选一。
 *
 * - [LSPOSED]：LSPosed 把代码注入元宝进程，能读宿主 View 树 / WebView，也能借 su。
 * - [SHIZUKU]：独立无障碍形态，不注入任何进程，靠 Shizuku 拿 shell 权限。
 *
 * 取代了原来编译期的 `BuildConfig.ROOT_MODE` / `BuildConfig.STANDALONE`：
 * 两个味道合并成一个包后，这些判断必须变成运行期可切换的。
 */
object ModeStore {
    const val LSPOSED = "lsposed"
    const val SHIZUKU = "shizuku"

    private const val PREFS = "yb_runtime_mode"
    private const val KEY = "mode"

    @Volatile
    private var cached: String = LSPOSED

    /** 进程级预加载（YbApp.onCreate 调用）：宿主进程固定 LSPosed，模块进程读用户选择。 */
    fun init(context: Context) {
        val app = context.applicationContext
        cached = if (app.packageName != BuildConfig.APPLICATION_ID) {
            LSPOSED
        } else {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
                ?: detectDefault(app)
        }
    }

    /** 宿主进程里一定是 LSPosed；模块进程里按用户选的那项。 */
    fun mode(context: Context): String {
        if (context.packageName != BuildConfig.APPLICATION_ID) return LSPOSED
        return cached
    }

    fun isLsposed(context: Context): Boolean = mode(context) == LSPOSED

    /**
     * 给拿不到 Context 的调用点用（RootInputController）。
     * 依赖 YbApp.onCreate 里做过的 init；默认 LSPosed（保持旧 root 版行为）。
     */
    fun isLsposedCached(): Boolean = cached == LSPOSED

    fun setMode(context: Context, mode: String) {
        val app = context.applicationContext
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, mode).apply()
        cached = mode
    }

    /** 首次启动没存过：宿主能 ping 通就默认 LSPosed，否则 Shizuku。 */
    private fun detectDefault(context: Context): String {
        val ping = runCatching { AutomationBridge.ping(context) }.getOrDefault(false)
        return if (ping) LSPOSED else SHIZUKU
    }
}
