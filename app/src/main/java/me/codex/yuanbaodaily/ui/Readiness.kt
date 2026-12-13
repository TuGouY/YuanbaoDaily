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

    fun items(context: Context): List<Item> {
        val accessibilityOn = runCatching { AutomationAccessibilityService.isConnected() }
            .getOrDefault(false)
        return if (BuildConfig.ROOT_MODE) {
            val injected = runCatching { AutomationBridge.ping(context) }.getOrDefault(false)
            listOf(
                Item(
                    title = "LSPosed 已激活",
                    ok = injected,
                    hint = "未检测到注入。请确认 LSPosed 中已启用本模块，并勾选「元宝」作用域，然后重启元宝。",
                ),
                Item(
                    title = "无障碍服务",
                    ok = accessibilityOn,
                    hint = "未连接。请到 系统设置 → 无障碍 → 已下载的应用 中打开「元宝助手」。",
                ),
            )
        } else {
            val status = runCatching { PrivilegedAccess.status(context) }
                .getOrNull()
            val shizukuOk = status != null && status.channel != PrivilegedPolicy.Channel.NONE
            listOf(
                Item(
                    title = "Shizuku 已激活",
                    ok = shizukuOk,
                    hint = "未激活。请先打开 Shizuku 并保持运行，再在本模块里授权。",
                ),
                Item(
                    title = "无障碍服务",
                    ok = accessibilityOn,
                    hint = "未连接。请到 系统设置 → 无障碍 → 已下载的应用 中打开本模块的无障碍服务。",
                ),
            )
        }
    }

    /** 返回第一个不满足项；都满足返回 null。 */
    fun blocker(context: Context): Blocker? {
        val item = items(context).firstOrNull { !it.ok } ?: return null
        return Blocker(item.title, item.hint)
    }
}
