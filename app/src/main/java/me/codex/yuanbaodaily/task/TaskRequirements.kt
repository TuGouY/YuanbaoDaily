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
    /**
     * 固定每项 3 次。
     *
     * 2026-12 反馈：绝大多数账号每项要 3 次，只有少数是 2 次。
     * 之前"按页面 y 值动态判定"在部分账号上读不到或读错（页面滚动后 y 不在当前屏），
     * 结果做到 2 次就停。与其猜，不如按多数账号的规则做满 3 次：
     * 2 次的账号第 3 次会被服务端判为已完成后自然结束，代价只是一次空跑。
     */
    const val REQUIRED_PER_TASK = 3

    private val cache = mutableMapOf<DailyTaskKind, Int>()

    /** 当前账号这一项要做几次（固定 3）。 */
    fun of(kind: DailyTaskKind): Int = REQUIRED_PER_TASK

    /** 五项合计，界面用来显示 x / 总数。 */
    fun total(): Int = DailyTaskKind.entries.sumOf { of(it) }

    /**
     * 从页面读到一个 `x/y` 时调用。值有变化返回 true（便于打日志）。
     */
    fun observe(context: Context, kind: DailyTaskKind, required: Int): Boolean {
        // 仍记录页面读数，只用于日志排查（真正判定统一用 REQUIRED_PER_TASK）。
        if (required <= 0) return false
        if (cache[kind] == required) return false
        cache[kind] = required
        return true
    }

    /** 进程启动时把上次记下的页面读数读回来（仅供日志对照）。 */
    fun load(context: Context) {
        DailyTaskKind.entries.forEach { kind ->
            val saved = runCatching {
                YuanbaoSharedStore.getInt(context, PREFS, kind.id, 0)
            }.getOrDefault(0)
            if (saved > 0) cache[kind] = saved
        }
    }
}
