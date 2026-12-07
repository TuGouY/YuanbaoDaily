package me.codex.yuanbaodaily.automation

import android.os.SystemClock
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

    val isRequested: Boolean get() = requested

    fun trigger(reason: String) {
        if (requested) return
        requested = true
        requestedAt = SystemClock.uptimeMillis()
        source = reason
        Log.w("EmergencyStop: 已触发（$reason）→ 中止当前所有任务动作")
    }

    fun reset() {
        if (!requested) return
        requested = false
        source = ""
        Log.d("EmergencyStop: 已复位，允许下一次执行")
    }

    fun describe(): String =
        if (requested) "急停中(${source}，${SystemClock.uptimeMillis() - requestedAt}ms 前)" else "正常"
}
