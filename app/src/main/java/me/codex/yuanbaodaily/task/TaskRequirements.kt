package me.codex.yuanbaodaily.task

import android.content.Context
import me.codex.yuanbaodaily.config.YuanbaoSharedStore

/**
 * 五项任务「每项要做几次」由服务端按账号下发，不同账号并不一样。
 *
 * 真机反馈（2026-12）：同一个版本的元宝，有的账号是 2 次/项，有的还是 3 次/项。
 * 之前这里写死 2，对需要 3 次的账号会做到 2 就收手，然后显示"已完成"。
 *
 * 这里的做法：**以页面上的 y 为准**。福利中心的 `x/y` 里，y 就是该账号的真实要求，
 * 读到一个合法值就记住（进程内 + 落盘），读不到才退回 [DailyTask.required]。
 *
 * 只接受 2..5：0/1 会让模块过早判定完成，大于 5 基本是解析串行（比如把旁边的
 * `2/2` 当成这一项的），两种情况都不采信。
 */
internal object TaskRequirements {
    private const val PREFS = "task_requirements"
    private const val MIN_PLAUSIBLE = 2
    private const val MAX_PLAUSIBLE = 5

    private val cache = mutableMapOf<DailyTaskKind, Int>()

    /** 当前账号这一项要做几次。 */
    fun of(kind: DailyTaskKind): Int =
        cache[kind] ?: DEFAULT_TASKS.firstOrNull { it.kind == kind }?.required ?: 2

    /** 五项合计，界面用来显示 x / 总数。 */
    fun total(): Int = DailyTaskKind.entries.sumOf { of(it) }

    /**
     * 从页面读到一个 `x/y` 时调用。值有变化返回 true（便于打日志）。
     */
    fun observe(context: Context, kind: DailyTaskKind, required: Int): Boolean {
        if (required !in MIN_PLAUSIBLE..MAX_PLAUSIBLE) return false
        if (cache[kind] == required) return false
        cache[kind] = required
        runCatching { YuanbaoSharedStore.putInt(context, PREFS, kind.id, required) }
        return true
    }

    /** 进程启动时把上次记下的值读回来。 */
    fun load(context: Context) {
        DailyTaskKind.entries.forEach { kind ->
            val saved = runCatching {
                YuanbaoSharedStore.getInt(context, PREFS, kind.id, 0)
            }.getOrDefault(0)
            if (saved in MIN_PLAUSIBLE..MAX_PLAUSIBLE) cache[kind] = saved
        }
    }
}
