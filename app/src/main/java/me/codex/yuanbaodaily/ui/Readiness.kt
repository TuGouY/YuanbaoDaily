package me.codex.yuanbaodaily.ui

import android.content.Context
import me.codex.yuanbaodaily.BuildConfig
import me.codex.yuanbaodaily.automation.AutomationAccessibilityService
import me.codex.yuanbaodaily.automation.AutomationBridge
import me.codex.yuanbaodaily.automation.PrivilegedAccess
import me.codex.yuanbaodaily.automation.PrivilegedPolicy

/**
 * 开工前的三项体检。
 *
 * 目的：**条件不满足就别往元宝里跳**。
 * 以前是无障碍没开、Shizuku 没授权也照跳，进去以后什么都点不动，
 * 表现成"卡在页面里乱滑"，用户根本不知道是权限问题。
 */
object Readiness {

    data class Item(
        val title: String,
        val ok: Boolean,
        val hint: String,
    )

    /** 某一项不满足时给用户看的一句话。 */
    data class Blocker(val title: String, val message: String)

    fun items(context: Context, allowLaunch: Boolean = false): List<Item> {
        val lsposed = me.codex.yuanbaodaily.config.ModeStore.isLsposed(context)
        return if (lsposed) {
            var injected = runCatching { AutomationBridge.ping(context) }.getOrDefault(false)
            if (!injected && allowLaunch) {
                runCatching {
                    val intent = context.packageManager
                        .getLaunchIntentForPackage("com.tencent.hunyuan.app.chat")
                    intent?.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent!!)
                }
                Thread.sleep(2_000L)
                injected = runCatching { AutomationBridge.ping(context) }.getOrDefault(false)
            }
            listOf(
                Item(
                    title = "LSPosed",
                    ok = injected,
                    hint = "未检测到注入。请确认 LSPosed 中已启用本模块，并勾选「元宝」作用域，然后重启元宝。",
                ),
            )
        } else {
            val status = runCatching { PrivilegedAccess.status(context) }
                .getOrNull()
            val shizukuOk = status != null && status.channel != PrivilegedPolicy.Channel.NONE
            val hint = when {
                shizukuOk -> "已就绪"
                status == null || !status.shizukuInstalled ->
                    "未检测到 Shizuku 系管理器。请安装并启动 Shizuku 或同协议衍生版（Stellar、Shizuku+ 等）。"
                !status.shizukuAlive ->
                    "Shizuku 未运行（或服务刚启动还没连上）。点下方「打开管理器」启动它；已启动的话稍等几秒会自动刷新。"
                else ->
                    "Shizuku 已运行，但还没授权本应用。点下方「请求 Shizuku 授权」并在弹窗里点允许；没弹窗就在管理器里手动允许本应用。"
            }
            listOf(
                Item(
                    title = "Shizuku",
                    ok = shizukuOk,
                    hint = hint,
                ),
            )
        }
    }

    /** 返回第一个不满足项；都满足返回 null。 */
    fun blocker(context: Context, allowLaunch: Boolean = false): Blocker? {
        val item = items(context, allowLaunch).firstOrNull { !it.ok } ?: return null
        return Blocker(item.title, item.hint)
    }
}
