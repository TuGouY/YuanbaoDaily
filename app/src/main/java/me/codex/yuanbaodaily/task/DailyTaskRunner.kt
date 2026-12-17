package me.codex.yuanbaodaily.task

import me.codex.yuanbaodaily.BuildConfig
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import me.codex.yuanbaodaily.automation.AutomationBridge
import me.codex.yuanbaodaily.automation.AutomationGate
import me.codex.yuanbaodaily.automation.PrivilegedAccess
import me.codex.yuanbaodaily.automation.EmergencyStop
import me.codex.yuanbaodaily.automation.VolumeStopWatcher
import me.codex.yuanbaodaily.config.RunRequest
import me.codex.yuanbaodaily.config.YuanbaoSharedStore
import me.codex.yuanbaodaily.hook.Log
import java.util.Calendar
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Serial scheduler for the host process.
 *
 * There are deliberately several ways to wake this runner up.  The module UI
 * sends an explicit request id through an Intent and a broadcast, while the
 * old SharedPreferences/Provider flag remains as a compatibility fallback.
 * Entering 福利中心 manually is also treated as a wake-up signal.  All of
 * those signals end up on this one executor, so a task pass never overlaps
 * another pass.
 */
internal class DailyTaskRunner(
    private val context: Context,
    private val adapter: YuanbaoTaskAdapter,
) {
    /** 本轮只跑这一项（模块界面"单独执行"）；空表示按日常流程跑全部。 */
    private var pendingOnlyTask: DailyTaskKind? = null

    /** 本轮中止原因；非空则不再执行后续任务。 */
    private var passAbortReason: TaskFailReason? = null

    private companion object {
        const val CONFIG_PREFS = "yuanbao_daily_config"
        const val STATE_LAST_REQUEST_ID = "last_consumed_request_id"
        const val STATE_SUCCESSFUL_DAY = "last_run_day"
        const val STATE_ATTEMPT_DAY = "schedule_attempt_day"
        const val STATE_ATTEMPT_COUNT = "schedule_attempt_count"
        const val STATE_NEXT_RETRY_SECONDS = "schedule_next_retry_epoch_seconds"
        const val POLL_INITIAL_DELAY_SECONDS = 6L
        const val POLL_PERIOD_SECONDS = 10L
        const val MANUAL_CHECK_DELAY_MS = 650L
        /** 收到模块运行请求后，允许多久内自动执行（够跑完一轮 + 复核）。 */
        const val AUTO_ARM_WINDOW_MS = 10 * 60 * 1000L
        const val WELFARE_COOLDOWN_MS = 90_000L
        const val MAX_SCHEDULE_ATTEMPTS_PER_DAY = 3
        const val SCHEDULE_RETRY_DELAY_MS = 30L * 60L * 1000L

        /** 每做完一项后等待多久，再回“我们→福利中心”复核（用户要求约 10 秒）。 */
        const val VERIFY_DELAY_MS = 3_500L
        const val ASK_MAX_ATTEMPTS = 2
    }

    private val store = TaskStore(context)
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "YuanbaoDaily").apply { isDaemon = true }
    }

    private val lock = Any()
    @Volatile
    private var started = false
    @Volatile
    private var passRunning = false
    private var passQueued = false
    private var pendingForcedPass = false
    private var pendingSource = "unknown"
    private var lastRequestId = 0L
    private var lastWelfareTriggerAt = 0L
    @Volatile
    private var welfareSuppressedUntil = 0L
    /**
     * 模块自己拉起元宝的窗口（进程内）。
     *
     * 只用 prefs 跨进程不可靠（UI 进程写的 key 宿主有时读不到），
     * 而"模块启动元宝"这件事一定会以 RUN 请求的形式到达宿主，
     * 所以这里记在内存里最稳：收到请求就开窗，10 分钟内允许自动执行。
     */
    @Volatile
    private var armedUntilUptime = 0L

    fun start() {
        synchronized(lock) {
            if (started) return
            started = true
        }
        // **不做定时轮询**：本工具只响应"用户点执行"的请求（2026-12-10 用户要求）。
        // 之前这里起了一个固定间隔的轮询线程，到点自动拉起任务；
        // 实际使用中没人依赖它，反而在后台反复读页面。已整体删除。
        Log.d("runner started (manual only)")
    }

    fun onActivityResumed(activity: Activity) {
        if (!isEnabled()) return
        // Let Compose/WebView finish its first layout before inspecting the
        // semantic tree. The check itself runs off the main thread and uses
        // the adapter's main-thread bridge for UI reads.
        executor.schedule({
            if (!isEnabled()) return@schedule
            val visible = runCatching { adapter.isWelfareCenterVisible() }.getOrDefault(false)
            if (!visible) return@schedule
            syncVisibleProgress("activity_resumed", allowScroll = false)
            // 用户自己打开福利中心：读进度可以，执行不行。
            if (!autoRunAllowed()) {
                Log.d("welfare: 非模块启动 → 只读进度，不执行")
                return@schedule
            }
            if (passRunning || SystemClock.uptimeMillis() < welfareSuppressedUntil) return@schedule
            val now = SystemClock.uptimeMillis()
            synchronized(lock) {
                if (now - lastWelfareTriggerAt < WELFARE_COOLDOWN_MS || passQueued || passRunning) return@synchronized
                lastWelfareTriggerAt = now
            }
            Log.d("welfare page detected after resume activity=${activity.javaClass.name}")
            requestPass(force = true, source = "welfare_resumed")
        }, MANUAL_CHECK_DELAY_MS, TimeUnit.MILLISECONDS)
    }

    fun onActivityPaused(activity: Activity) {
        // Kept as a lifecycle seam for future host versions. No state is
        // cleared here because a WebView transition can pause/resume quickly.
    }

    /** 自检转发（typing/media/problem/template），供 adb 诊断使用。 */
    fun selfTest(mode: String): String = runCatching { adapter.selfTest(mode) }
        .onFailure { Log.e("self test $mode failed", it) }
        .getOrDefault("selfTest exception")

    /** Accept a module launch Intent or the explicit RUN_NOW broadcast. */
    fun acceptIntent(intent: Intent?, source: String) {
        if (intent == null) return
        val requestId = intent.getLongExtra(RunRequest.EXTRA_REQUEST_ID, 0L)
        val isRunAction = intent.action == RunRequest.ACTION_RUN_NOW
        if (requestId <= 0L && !isRunAction) return

        val enabled = intent.getBooleanExtra(RunRequest.EXTRA_ENABLED, true)
        if (enabled) YuanbaoSharedStore.putBoolean(context, CONFIG_PREFS, "enabled", true)
        if (intent.hasExtra(RunRequest.EXTRA_RUN_AT_MINUTES)) {
            YuanbaoSharedStore.putInt(
                context,
                CONFIG_PREFS,
                "run_at_minutes",
                intent.getIntExtra(RunRequest.EXTRA_RUN_AT_MINUTES, 180).coerceIn(0, 1439),
            )
        }
        val taggedSource = intent.getStringExtra(RunRequest.EXTRA_SOURCE)?.takeIf { it.isNotBlank() }
            ?: source
        // 收到模块的运行请求 = 这次是"模块启动的元宝"，开一个 10 分钟窗口。
        armedUntilUptime = SystemClock.uptimeMillis() + AUTO_ARM_WINDOW_MS
        Log.d("run request received id=$requestId source=$taggedSource action=${intent.action}")

        if (requestId > 0L) {
            synchronized(lock) {
                if (requestId <= lastRequestId) {
                    Log.d("run request duplicate ignored id=$requestId last=$lastRequestId")
                    return
                }
                lastRequestId = requestId
            }
            // The Provider currently stores primitive values for compatibility;
            // keep a bounded integer marker in addition to the in-memory guard.
            YuanbaoSharedStore.putInt(
                context,
                CONFIG_PREFS,
                STATE_LAST_REQUEST_ID,
                (requestId xor (requestId ushr 32)).toInt(),
            )
        }
        // "单独执行"要跟着这次请求走，不能留到下一轮。
        pendingOnlyTask = intent.getStringExtra(RunRequest.EXTRA_ONLY_TASK)
            ?.let { id -> DailyTaskKind.entries.firstOrNull { it.id == id } }
        if (pendingOnlyTask != null) {
            Log.d("run request: 只执行 ${pendingOnlyTask?.id}")
        }
        welfareSuppressedUntil = SystemClock.uptimeMillis() + WELFARE_COOLDOWN_MS
        // 用户主动点"去执行" = 解除急停的唯一入口（哪怕上一轮还没退干净）。
        EmergencyStop.bind(context)
        if (EmergencyStop.isRequested) {
            EmergencyStop.reset()
            passAbortReason = null
            Log.d("急停状态由用户重新点击执行解除（source=$taggedSource）")
        }
        requestPass(force = true, source = taggedSource)
    }

    /** 本轮是否允许"自动执行"：只认模块自己拉起元宝的那次（10 分钟窗口）。 */
    private fun autoRunAllowed(): Boolean =
        SystemClock.uptimeMillis() < armedUntilUptime ||
            YuanbaoSharedStore.isAutoPassArmed(context)

    private fun requestPass(force: Boolean, source: String) {
        synchronized(lock) {
            if (force) pendingForcedPass = true
            pendingSource = source
            if (passQueued || passRunning) return
            passQueued = true
        }
        executor.execute { executeQueuedPass() }
    }

    /**
     * 急停之后，只有**用户在模块里点了"去执行"**才允许恢复。
     *
     * 定时任务、页面恢复、未知来源一律不清除急停 —— 否则用户按完三下，
     * 十分钟后定时器又把任务跑起来，等于没停。
     */
    private fun userInitiatedRun(source: String): Boolean =
        source.isNotBlank() &&
            source != "daily_schedule" &&
            source != "welfare_resumed" &&
            source != "unknown"

    private fun executeQueuedPass() {
        val source: String
        synchronized(lock) {
            passQueued = false
            passRunning = true
            source = pendingSource
            pendingSource = "unknown"
            pendingForcedPass = false
        }
        EmergencyStop.bind(context)
        if (EmergencyStop.isRequested) {
            if (userInitiatedRun(source)) {
                Log.d("急停状态由用户重新点击执行解除（source=$source）")
                EmergencyStop.reset()
            } else {
                Log.w("急停中（source=$source）：本轮不执行，等待用户在模块里点\"去执行\"")
                synchronized(lock) { passRunning = false }
                return
            }
        }
        var passSucceeded = false
        try {
            Log.d("starting daily pass source=$source force=true")
            // **整轮任务独占**：自检线程（`YuanbaoDailySelfTest`）与任务线程（`YuanbaoDaily`）
            // 都会写元宝那颗 Compose 输入框。没有这道闸门时实测两路会重叠约 1.5s，
            // `ACTION_SET_TEXT`（替换）与 `ACTION_PASTE`（插入）交错 →
            // 两段提示词被拼成一条、另一条白跑（`evidence/trace_d7_ask` 实证）。
            passSucceeded = AutomationGate.exclusive("daily-pass") { runAll() }
        } catch (t: Throwable) {
            Log.e("daily pass failed", t)
        } finally {
            val rerun: Boolean
            synchronized(lock) {
                passRunning = false
                rerun = pendingForcedPass && !passQueued
                if (rerun) passQueued = true
            }
            if (rerun) executor.execute { executeQueuedPass() }
        }
    }

    private fun isEnabled(): Boolean =
        YuanbaoSharedStore.getBoolean(context, CONFIG_PREFS, "enabled", true)

    private fun runAll(): Boolean {
        try {
            // 第二道闸：即使某个入口漏了判断，这里也绝不真的去操作元宝。
            // 放在 try 里面，是为了让"校验本身出错"也走既有异常处理，不至于把调度器打死。
            if (me.codex.yuanbaodaily.security.IntegrityGuard.blocksAutomation(context)) {
                return false
            }
            passAbortReason = null
            // 执行期间监听"音量减三连击"（轮询音量值，不依赖按键过滤）。
            VolumeStopWatcher.start(context)
            // 新一轮开始：模板任务回到"怎么简单怎么来"的默认策略。
            runCatching { adapter.resetTemplatePolicy() }
            // 1) 先看今天的完成度：我们 → 福利中心
            openWelfareAndSync("pass_start")
            logPlan()
            val only = pendingOnlyTask
            val pending = if (only != null) {
                DEFAULT_TASKS.filter { it.kind == only }
            } else {
                DEFAULT_TASKS.filter { !store.progress(it).done }
            }
            if (pending.isEmpty() && only == null) {
                Log.d("daily pass: 今日五项均已完成，无需执行")
                // **五项做完不等于签到分领到了**（2026-12-14 反馈）：
                // 「每日问元宝得积分」那张卡要单独点「去提问」问一句才算签到，
                // 第 N 天的 6000 分一直保持绿色。这里补一次。
                // 模块界面在前台时，读到的根本不是福利中心（底部没有「我们」），
                // 会误判成"签到已领"。先把元宝拉回前台再导航。
                adapter.bringHostForeground("streak-check")
                openWelfareAndSync("streak-check")
                if (adapter.hasUnclaimedAskStreak()) {
                    Log.d("daily pass: 问元宝签到未领 -> 补跑一次 ASK")
                    adapter.perform(DailyTaskKind.ASK, 1)
                    adapter.settleAfterAttempt()
                    openWelfareAndSync("streak-claimed")
                    Log.d("daily pass: 补领后仍显示未领=" + adapter.hasUnclaimedAskStreak())
                } else {
                    Log.d("daily pass: 问元宝签到已领，无需补")
                }
                closeAppsAfterAllDone()
                return true
            }
            // 2) 逐项执行：执行一项 → 等 10s → 回到“我们→福利中心”复核 → 未完成就补做
            for (task in pending) {
                if (EmergencyStop.isRequested) {
                    Log.w("daily pass: 已急停，剩余任务不再执行")
                    break
                }
                runTaskUntilDone(task)
                if (passAbortReason != null) {
                    Log.w("daily pass: ${passAbortReason} → 中止本轮剩余任务")
                    break
                }
            }
            // 3) 收尾复核
            //    单独执行时**不再回头复核整页**，也不做后续任务：
            //    用户点某项就是"只做这一件"，做完立刻结束。
            if (only == null) openWelfareAndSync("pass_finished")
            // **「没读到」不等于「没做完」。**
            //
            // 任务卡片滚出可视区时，WebView 不会把它的虚拟节点放进无障碍树，
            // 进度自然读不到。若把读不到的项一律算作未完成，整轮就永远判失败，
            // 调度器按 WAIT_RETRY 再来一整轮 —— 真机实测 2026-10-21 因此在一轮里
            // 把 P图/拍题/模板 各重复提交 3 次，服务端只认 1 次。
            //
            // 判据改成「读到的项都完成」；一项都没读到（页面没打开/没渲染）才判失败，
            // 那种情况确实需要重试。
            if (only == null && DEFAULT_TASKS.all { store.progress(it).done }) {
                closeAppsAfterAllDone()
                return true
            }
            if (only != null) {
                val done = store.progress(DEFAULT_TASKS.first { it.kind == only })
                Log.d("single task finished ${only.id}: ${done.completed}/${done.required} done=${done.done}")
                return done.done
            }
            val observed = adapter.observedKinds()
            val judged = DEFAULT_TASKS.filter { it.kind in observed }
            val missing = DEFAULT_TASKS.map { it.kind }.filter { it !in observed }.map { it.id }
            val successful = judged.isNotEmpty() && judged.all { store.progress(it).done }
            Log.d(
                "daily pass finished successful=$successful " +
                    "judged=${judged.map { "${it.kind.id}=${store.progress(it).completed}/${it.required}" }} " +
                    "未读到=$missing",
            )
            return successful
        } finally {
            pendingOnlyTask = null
            val removed = runCatching { adapter.cleanupExpiredMedia() }
                .onFailure { Log.e("generated media cleanup failed", it) }
                .getOrDefault(0)
            Log.d("daily pass media cleanup removed=$removed")
        }
    }

    /** 打印五项当前完成度，便于在日志里一眼看到"今日任务完成度"。 */
    private fun logPlan() {
        val summary = DEFAULT_TASKS.joinToString(" ") { task ->
            val progress = store.progress(task)
            "${task.kind.title}=${progress.completed}/${progress.required}"
        }
        Log.d("daily plan $summary")
    }

    /**
     * 全部任务做完了：回桌面并把元宝、模块的**后台进程**收掉。
     *
     * 用户明确要求："任务全部做完后，自动关掉元宝+模块两个后台"。
     * 不 force-stop（那是 root 行为），只做：
     * 1. 回桌面 —— 让元宝退到后台，用户也不会停在任务页上；
     * 2. killBackgroundProcesses —— 只清后台进程，前台/用户正在用的不受影响。
     *
     * 模块自身只在免 root 版清：它的调度器就在这个进程里，清掉后
     * 要等用户下次打开模块才会有定时任务（这正是"做完就收工"的语义）。
     */
    /**
     * 结束一个包：先走 Shizuku/adb shell，再退到 `su -c`（root 版靠它）。
     *
     * 两条本质一样，都是让 `am force-stop` 以特权身份执行；
     * 拿不到任何特权时才由调用方退回 killBackgroundProcesses。
     */
    private fun forceStopPackage(packageName: String): Boolean {
        val command = "am force-stop $packageName"
        if (PrivilegedAccess.runShell(context, command)) return true
        val bySu = runCatching {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", command))
            val exit = process.waitFor()
            exit == 0
        }.getOrDefault(false)
        if (bySu) Log.d("close: su 结束 $packageName 成功")
        return bySu
    }

    private fun closeAppsAfterAllDone() {
        runCatching { AutomationBridge.goHome(context) }
            .onFailure { Log.w("close: 回桌面失败 ${it.message}") }
        SystemClock.sleep(1_500L)

        // **优先用 am force-stop**：它是真正的"结束进程"。
        // killBackgroundProcesses 只回收可回收的后台，元宝的常驻进程往往还活着，
        // 用户看到的就是"任务做完了，元宝还挂在那儿反复滑"。
        // shell（Shizuku / adb 授权）有 FORCE_STOP_PACKAGES，一条命令即可。
        val hostStopped = forceStopPackage("com.tencent.hunyuan.app.chat")
        if (!hostStopped) {
            val am = runCatching { context.getSystemService(android.app.ActivityManager::class.java) }
                .getOrNull()
            runCatching { am?.killBackgroundProcesses("com.tencent.hunyuan.app.chat") }
                .onFailure { Log.w("close: 清元宝后台失败 ${it.message}") }
            Log.d("close: force-stop 不可用 → 退回 killBackgroundProcesses")
        }

        // 模块自己放在最后：免 root 版的调度器就在这个进程里，停掉即收工。
        val standalone = !me.codex.yuanbaodaily.config.ModeStore.isLsposed(context)
        if (standalone) {
            SystemClock.sleep(600L)
            val selfStopped = forceStopPackage(context.packageName)
            if (!selfStopped) {
                val am = runCatching { context.getSystemService(android.app.ActivityManager::class.java) }
                    .getOrNull()
                runCatching { am?.killBackgroundProcesses(context.packageName) }
                    .onFailure { Log.w("close: 清模块后台失败 ${it.message}") }
            }
        }
        Log.d(
            "close: 今日全部完成 → 已回桌面并结束后台（元宝 force-stop=$hostStopped" +
                "${if (standalone) "，模块已收" else ""}）",
        )
    }

    /**
     * 走一次"我们 → 福利中心"并同步服务端计数。
     *
     * force = true 保证是真的重新进入页面（WebView 重新拉数据），复核才有意义。
     */
    private fun openWelfareAndSync(source: String): Int {
        val opened = runCatching { adapter.openWelfareFromMineTab(force = true) }
            .onFailure { Log.e("welfare route failed source=$source", it) }
            .getOrDefault(false)
        Log.d("welfare route source=$source opened=$opened")
        return syncVisibleProgress(source)
    }

    /**
     * 单个任务：执行 → 等待 → 复核 → 未完成就继续补做，直到 3/3 或次数用尽。
     */
    private fun runTaskUntilDone(task: DailyTask) {
        val maxAttempts = if (task.kind == DailyTaskKind.ASK) ASK_MAX_ATTEMPTS else task.executionRounds
        for (attempt in 1..maxAttempts) {
            val before = store.progress(task).completed
            Log.d("${task.kind.title}: 待完成 ${before}/${TaskRequirements.of(task.kind)}，第 $attempt/$maxAttempts 次执行")
            val result = runCatching { adapter.perform(task.kind, attempt) }
                .onFailure { Log.e("${task.kind.title}: adapter exception", it) }
                .getOrDefault(TaskActionResult(false, null, TaskFailReason.TECHNICAL))
            if (result.reason == TaskFailReason.EMERGENCY_STOP) {
                passAbortReason = TaskFailReason.EMERGENCY_STOP
                Log.w("${task.kind.title}: 用户急停，立即结束本轮")
                return
            }
            if (result.reason == TaskFailReason.MANUAL_BLOCK) {
                passAbortReason = TaskFailReason.MANUAL_BLOCK
                Log.w("${task.kind.title}: 人工阻塞（登录/验证/扫码），本轮到此为止，不再重试")
                return
            }
            // **批量模式**（2026-12-13）：每项直接连着做满次数，**中间不再回福利中心复核**。
            //
            // 旧流程每做一次就"回福利中心 → 滚 6 屏读进度"，一次复核 20~30 秒；
            // 同行模块的做法是每项做满 3 次、最后统一查一次，一轮能省 1~2 分钟。
            // 这里改成：发送后只等"页面有反应"（而不是固定 3.5 秒），再回福利中心点下一次。
            if (result.confirmedProgress != null &&
                result.confirmedProgress >= TaskRequirements.of(task.kind)
            ) {
                Log.d("${task.kind.title}: 本项执行时已确认满额 → 提前结束补做")
                store.setConfirmed(task, result.confirmedProgress)
                return
            }
            adapter.settleAfterAttempt()
            val back = adapter.returnToWelfare()
            Log.d("${task.kind.title}: 回到福利中心=$back（批量模式，暂不读进度）")
            if (!back) {
                Log.w("${task.kind.title}: 回不到福利中心 → 停止本项补做")
                return
            }
            val after = store.progress(task)
            if (after.done) {
                Log.d("${task.kind.title}: 已确认完成 ${after.completed}/${after.required}")
                return
            }
            if (after.completed > before) {
                Log.d("${task.kind.title}: 计数从 $before 涨到 ${after.completed}，继续补做")
            } else {
                Log.d("${task.kind.title}: 计数未变化（仍 ${after.completed}/${after.required}），重试")
                // 做同款：如果"重复用同一个模板"不涨进度，下一轮自动改成换模板。
                if (task.kind == DailyTaskKind.TEMPLATE) {
                    adapter.requireTemplateVariety(
                        "复核未涨进度 ${after.completed}/${after.required}",
                    )
                }
            }
            if (attempt < maxAttempts) SystemClock.sleep(task.delayMs)
        }
        Log.d("${task.kind.title}: 本次未达到 ${TaskRequirements.of(task.kind)}/${TaskRequirements.of(task.kind)}，保留给下一次重试")
    }

    private fun syncVisibleProgress(source: String, allowScroll: Boolean = true): Int {
        // **都做完了就别再滚动扫描**：用户看到的是"任务完成了还在反复上下滑"。
        val effectivelyDone = DEFAULT_TASKS.all { store.progress(it).done }
        val visible = runCatching { adapter.readVisibleProgress(allowScroll && !effectivelyDone) }
            .onFailure { Log.e("progress sync failed source=$source", it) }
            .getOrDefault(emptyMap())
        if (visible.isEmpty()) return 0
        var updated = 0
        for (task in DEFAULT_TASKS) {
            val completed = visible[task.kind] ?: continue
            store.setConfirmed(task, completed)
            updated++
            Log.d("progress synced source=$source ${task.kind.title}: $completed/${TaskRequirements.of(task.kind)}")
        }
        return updated
    }
}
