package me.codex.yuanbaodaily.automation

import android.content.Context
import android.os.SystemClock
import me.codex.yuanbaodaily.config.YuanbaoSharedStore
import me.codex.yuanbaodaily.hook.Log

/**
 * 全局急停开关。
 *
 * 触发方式之一是**连续按三次音量减**：自动化跑起来之后，屏幕上全是它自己的操作，
 * 用户想立刻停住没有别的入口（拖状态栏、切后台都可能被后续手势打断）。
 * 音量键是唯一随时可及、又不会被自动化误触的物理按键。
 *
 * 语义：
 * - [trigger] 之后所有循环、等待、手势派发都应当尽快放弃当前动作；
 * - 急停**不复位**，直到下一次任务开始前由 [reset] 清掉 —— 否则用户按完三下，
 *   下一轮任务会在第一秒又自动跑起来。
 */
internal object EmergencyStop {

    @Volatile
    private var requested: Boolean = false

    @Volatile
    private var requestedAt: Long = 0L

    @Volatile
    private var source: String = ""

    private const val PREFS = "yuanbao_daily_config"
    private const val KEY_STOPPED = "emergency_stop"
    private const val KEY_STOPPED_AT = "emergency_stop_at_sec"

    @Volatile
    private var appContext: Context? = null

    val isRequested: Boolean get() = requested

    /**
     * 绑定上下文并恢复上次的急停状态。
     *
     * 急停要**跨进程重启保持**：进程被系统杀掉后重新起来，如果状态丢了，
     * 定时器会把任务又跑一遍 —— 用户按三下的意思就是"停住，等我再说"。
     */
    fun bind(context: Context) {
        if (appContext == null) appContext = context.applicationContext
        if (!requested) {
            requested = runCatching {
                YuanbaoSharedStore.getBoolean(appContext!!, PREFS, KEY_STOPPED, false)
            }.getOrDefault(false)
            if (requested) requestedAt = SystemClock.uptimeMillis()
        }
    }

    fun trigger(reason: String) {
        if (requested) return
        requested = true
        requestedAt = SystemClock.uptimeMillis()
        source = reason
        appContext?.let { ctx ->
            runCatching {
                YuanbaoSharedStore.putBoolean(ctx, PREFS, KEY_STOPPED, true)
                YuanbaoSharedStore.putInt(
                    ctx, PREFS, KEY_STOPPED_AT,
                    (System.currentTimeMillis() / 1000L).toInt(),
                )
            }
        }
        Log.w("EmergencyStop: 已触发（$reason）→ 中止当前所有任务动作")
    }

    fun reset() {
        if (!requested) return
        requested = false
        source = ""
        appContext?.let { ctx ->
            runCatching { YuanbaoSharedStore.putBoolean(ctx, PREFS, KEY_STOPPED, false) }
        }
        Log.d("EmergencyStop: 已复位，允许下一次执行")
    }

    fun describe(): String =
        if (requested) "急停中(${source}，${SystemClock.uptimeMillis() - requestedAt}ms 前)" else "正常"
}
