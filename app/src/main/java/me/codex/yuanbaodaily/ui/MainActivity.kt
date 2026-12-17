package me.codex.yuanbaodaily.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import me.codex.yuanbaodaily.BuildConfig
import me.codex.yuanbaodaily.R
import me.codex.yuanbaodaily.config.ModeStore
import me.codex.yuanbaodaily.automation.AccessibilityRepair
import me.codex.yuanbaodaily.automation.AutomationAccessibilityService
import me.codex.yuanbaodaily.automation.AutomationHostLink
import me.codex.yuanbaodaily.automation.DeviceVendorPolicy
import me.codex.yuanbaodaily.automation.PrivilegedAccess
import me.codex.yuanbaodaily.config.RunRequest
import me.codex.yuanbaodaily.hook.Log
import me.codex.yuanbaodaily.security.IntegrityGuard
import me.codex.yuanbaodaily.task.DEFAULT_TASKS
import me.codex.yuanbaodaily.task.TaskRequirements
import me.codex.yuanbaodaily.task.DailyTask
import me.codex.yuanbaodaily.task.DailyTaskKind
import me.codex.yuanbaodaily.task.TaskStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import rikka.shizuku.Shizuku

/** A small, dependency-free dashboard so the module can be opened directly. */
class MainActivity : Activity() {
    private val uiHandler = Handler(Looper.getMainLooper())
    private lateinit var progressLabel: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var summaryLabel: TextView
    private lateinit var accessibilityStatusLabel: TextView
    private lateinit var taskList: LinearLayout
    private lateinit var enabledSwitch: Switch
    private lateinit var store: TaskStore

    /** 免 root 版专属：特权通道（Shizuku / adb 授权）状态行。 */

    /** 免 root 版专属：「授权 Shizuku」按钮（只在 Shizuku 在跑、还没授权时显示）。 */
    private var shizukuButton: TextView? = null

    /** 特权状态探测的节流（Shizuku binder 调用没必要每 3 秒一次）。 */

    /**
     * Shizuku 授权结果回调。
     *
     * 必须注册在 Activity 上并用**同一个 requestCode** —— Shizuku 是进程级绑定，
     * 回调不绑定 Activity 就会在旋转/重建后丢失，用户点了「允许」界面却没有任何变化。
     */
    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == PrivilegedAccess.REQUEST_CODE) {
                Log.w("ui: Shizuku 授权结果 requestCode=$requestCode grantResult=$grantResult")
                // 授权回来必须重建体检卡片：只切回前台不会重新走 onCreate，
                // 用户会看到"刚点了允许，这里还是 ✘"。
                if (grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    runOnUiThread { recreate() }
                }
            }
        }

    private val refreshRunnable = object : Runnable {
        override fun run() {
            refresh()
            uiHandler.postDelayed(this, 3_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(247, 248, 252)
        window.navigationBarColor = Color.rgb(247, 248, 252)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        ModeStore.init(this)
        TaskRequirements.load(this)
        store = TaskStore(this)
        setContentView(buildScreen())
        // 界面照常打开（用户有权知道发生了什么），只有自动化被拦。
        // 这里不弹对话框：改包的包本来就不是给用户看的，提示一次即可。
        if (IntegrityGuard.verdict(this) == IntegrityGuard.Verdict.TAMPERED) {
            Toast.makeText(this, "签名校验失败：当前安装包不是官方版本，自动化已停止", Toast.LENGTH_LONG).show()
        }
        if (!ModeStore.isLsposed(this)) {
            // LSPosed 形态用不到 Shizuku（它本来就有 su），所以只在免 root 版注册。
            runCatching { Shizuku.addRequestPermissionResultListener(shizukuPermissionListener) }
                .onFailure { Log.w("ui: 注册 Shizuku 回调失败：${it.message}") }
            // binder 可能比本进程晚到（重启后先开了本应用再开 Shizuku）；
            // 监听到/断开时重建一次界面，免得一直停在"未运行"。
            runCatching {
                Shizuku.addBinderReceivedListener { uiHandler.postDelayed(binderRefreshRunnable, 300L) }
                Shizuku.addBinderDeadListener { uiHandler.postDelayed(binderRefreshRunnable, 300L) }
            }
        }
        refresh()
        // 打开模块界面 = 用户手动把模块"叫醒"了一次，这是最自然的一次修复机会：
        // 顺手确认无障碍服务还绑着（ColorOS 重启后会把本模块从无障碍列表里摘掉）。
        // 后台线程跑，别卡住界面 —— ensureBound 最坏要几秒。
        Thread({
            val report = runCatching { AccessibilityRepair.ensureBound(this) }
                .onFailure { Log.e("ui a11y ensure failed", it) }
                .getOrDefault("failed 异常")
            Log.w("ui a11y ensure report=$report")
        }, "YuanbaoDailyA11yEnsure").apply { isDaemon = true }.start()
    }

    override fun onDestroy() {
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener) }
        uiHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        // Re-establish the command link every time the UI comes up: the host
        // cannot look the module up on its own (package visibility).
        AutomationHostLink.publishBurst(this, "ui resumed")
        uiHandler.removeCallbacks(refreshRunnable)
        uiHandler.post(refreshRunnable)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(refreshRunnable)
        super.onPause()
    }

    private fun buildScreen(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(247, 248, 252))
            isFillViewport = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(22), dp(20), dp(28))
        }
        scroll.addView(content, ViewGroup.LayoutParams(-1, -2))

        val titleRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleBlock = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleBlock.addView(text(getString(R.string.app_name), 27, Color.rgb(30, 32, 48), true))
        titleBlock.addView(text(todayText(), 13, Color.rgb(120, 124, 145), false).apply {
            setPadding(0, dp(4), 0, 0)
        })
        titleRow.addView(titleBlock, LinearLayout.LayoutParams(0, -2, 1f))
        enabledSwitch = Switch(this).apply {
            text = "启用自动化"
            textSize = 13f
            setTextColor(Color.rgb(82, 86, 108))
            isChecked = config().getBoolean("enabled", true)
            setOnCheckedChangeListener { _: CompoundButton, checked: Boolean ->
                config().edit().putBoolean("enabled", checked).apply()
                Toast.makeText(
                    this@MainActivity,
                    if (checked) "已启用（只在你点执行时运行）" else "已暂停",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
        titleRow.addView(enabledSwitch, LinearLayout.LayoutParams(-2, -2))
        content.addView(titleRow)
        content.addView(space(18))

        val progressCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(17), dp(18), dp(17))
            background = rounded(Color.rgb(101, 88, 245), 18)
        }
        val progressTop = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val progressTitle = text("今日任务进度", 14, Color.WHITE, true)
        progressTop.addView(progressTitle, LinearLayout.LayoutParams(0, -2, 1f))
        progressLabel = text("0 / 15", 22, Color.WHITE, true)
        progressTop.addView(progressLabel)
        progressCard.addView(progressTop)
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressDrawable = rounded(Color.WHITE, 99)
        }
        progressCard.addView(progressBar, LinearLayout.LayoutParams(-1, dp(7)).apply { topMargin = dp(15) })
        summaryLabel = text("完成后会自动保留当天进度", 12, Color.argb(220, 255, 255, 255), false)
        progressCard.addView(summaryLabel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        content.addView(progressCard, LinearLayout.LayoutParams(-1, -2))
        content.addView(space(22))

        val sectionRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        sectionRow.addView(text("今日任务", 18, Color.rgb(30, 32, 48), true), LinearLayout.LayoutParams(0, -2, 1f))
        sectionRow.addView(text("每项 ${TaskRequirements.of(DailyTaskKind.ASK)} 次", 12, Color.rgb(137, 140, 158), false))
        content.addView(sectionRow)
        content.addView(space(10))

        taskList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(taskList)
        content.addView(space(14))

        val permissionCard = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(15), dp(13), dp(15), dp(13))
            background = rounded(Color.WHITE, 14)
        }
        val permissionText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        permissionText.addView(text("自动化权限", 13, Color.rgb(55, 58, 80), true))
        accessibilityStatusLabel = text("正在检查无障碍服务", 12, Color.rgb(137, 140, 158), false).apply {
            setPadding(0, dp(3), 0, 0)
        }
        permissionText.addView(accessibilityStatusLabel)
        permissionCard.addView(permissionText, LinearLayout.LayoutParams(0, -2, 1f))
        val permissionButton = TextView(this).apply {
            text = "无障碍设置"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(101, 88, 245))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rounded(Color.rgb(241, 239, 255), 10)
            setOnClickListener {
                runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    .onFailure {
                        Toast.makeText(this@MainActivity, "系统未提供无障碍设置入口", Toast.LENGTH_SHORT).show()
                    }
            }
        }
        permissionCard.addView(permissionButton)
        content.addView(permissionCard, LinearLayout.LayoutParams(-1, -2))
        content.addView(space(12))

        content.addView(buildModeCard(), LinearLayout.LayoutParams(-1, -2))
        content.addView(space(12))

        content.addView(buildReadinessCard(), LinearLayout.LayoutParams(-1, -2))
        content.addView(space(12))

        // 只保留「立即执行一次」整行按钮：原「执行时间」框与并排的「重置今日」都被判定为无用入口，已删除。
        val runNow = TextView(this).apply {
            text = "立即执行一次"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(Color.rgb(101, 88, 245), 12)
            setOnClickListener {
                if (blockIfNotReady()) return@setOnClickListener
                val previous = config().getLong("run_request_id", 0L)
                val requestId = maxOf(System.currentTimeMillis(), previous + 1L)
                val written = config().edit()
                    .putBoolean("enabled", true)
                    .putLong("run_request_id", requestId)
                    .putBoolean("run_now", true)
                    .commit()
                if (!written) {
                    Toast.makeText(this@MainActivity, "执行请求写入失败，请重试", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                openYuanbao(requestId)
            }
        }
        content.addView(runNow, LinearLayout.LayoutParams(-1, dp(46)))
        content.addView(space(18))
        content.addView(buildChannelCard(), LinearLayout.LayoutParams(-1, -2))
        // 页面最底部的说明：版本约束提示，放在频道卡下方作为收尾。
        content.addView(text("模块仅在腾讯元宝主进程和指定版本中运行", 11, Color.rgb(156, 159, 174), false).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        })
        return scroll
    }

    /**
     * 页面最底部的频道入口。
     *
     * 只干一件事：把用户导到 Telegram 频道看更新与反馈。点击优先交给系统打开
     * （有 Telegram 就直接进 App，没有就进浏览器），两者都不可用时**退回复制链接**
     * —— 不给用户一个点了没反应的按钮。长按同样是复制，方便没装 Telegram 的人。
     *
     * 注意：这里不能用 `resolveActivity` 预判 —— Android 11 起查询 https 的 VIEW
     * 需要 `<queries>` 声明，查不到会误判成"打不开"；直接 startActivity 再兜底更可靠。
     */
    private fun buildChannelCard(): View {
        val card = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(Color.WHITE, 14)
            isClickable = true
            isFocusable = true
            setOnClickListener { openChannel() }
            setOnLongClickListener {
                copyChannelLink()
                true
            }
        }
        // 图标用 Telegram 官方纸飞机（矢量），底色取 Telegram 蓝，尺寸与上面 36dp 的任务图标对齐。
        val icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_telegram)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(9), dp(9), dp(9), dp(9))
            background = rounded(Color.rgb(41, 161, 218), 10)
            contentDescription = "Telegram"
        }
        card.addView(icon, LinearLayout.LayoutParams(dp(36), dp(36)))
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(text("Telegram 频道", 13, Color.rgb(55, 58, 80), true))
        body.addView(text("@YuanbaoDaily · 版本更新 / 使用反馈", 12, Color.rgb(137, 140, 158), false).apply {
            setPadding(0, dp(3), 0, 0)
        })
        card.addView(body, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) })
        card.addView(text("›", 20, Color.rgb(170, 173, 188), false))
        return card
    }

    private fun openChannel() {
        val opened = runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(CHANNEL_URL)))
            true
        }.getOrDefault(false)
        if (!opened) copyChannelLink()
    }

    private fun copyChannelLink() {
        runCatching {
            getSystemService(ClipboardManager::class.java)
                ?.setPrimaryClip(ClipData.newPlainText("Telegram", CHANNEL_URL))
        }
        Toast.makeText(this, "已复制频道链接：$CHANNEL_URL", Toast.LENGTH_SHORT).show()
    }

    private fun refresh() {
        if (!::taskList.isInitialized) return
        val completed = DEFAULT_TASKS.sumOf { store.progress(it).completed }
        val required = TaskRequirements.total()
        progressLabel.text = String.format(Locale.ROOT, "%d / %d", completed, required)
        progressBar.progress = if (required == 0) 0 else completed * 100 / required
        summaryLabel.text = if (completed >= required) "今日任务已全部完成" else "还剩 ${required - completed} 次，模块会自动继续执行"
        if (::enabledSwitch.isInitialized) enabledSwitch.isChecked = config().getBoolean("enabled", true)
        taskList.removeAllViews()
        DEFAULT_TASKS.forEachIndexed { index, task ->
            taskList.addView(taskCard(task), LinearLayout.LayoutParams(-1, -2).apply {
                if (index > 0) topMargin = dp(9)
            })
        }
        if (::accessibilityStatusLabel.isInitialized) {
            val connected = AutomationAccessibilityService.isConnected()
            val enabledInSettings = accessibilityEnabledInSettings()
            // App uids are userId * 100000 + appId, so this yields the Android
            // user the module runs in without touching hidden APIs.
            val userId = Process.myUid() / 100_000
            accessibilityStatusLabel.text = when {
                connected -> "无障碍已连接"
                // A cloned ("双开") module lives in another Android user. That
                // user's system normally never binds accessibility services, and
                // the switch may not even show there, so say what to do instead.
                userId != 0 -> if (ModeStore.isLsposed(this)) {
                    "分身空间(user=$userId)不绑定无障碍 · 请用 Root 通道"
                } else {
                    "分身空间(user=$userId)不绑定无障碍 · 请在主空间使用"
                }
                enabledInSettings -> "无障碍开关已开启 · 等待系统连接"
                else -> "无障碍未开启 · 建议开启后执行"
            }
            accessibilityStatusLabel.setTextColor(
                when {
                    connected -> Color.rgb(42, 148, 101)
                    userId != 0 -> Color.rgb(190, 130, 57)
                    enabledInSettings -> Color.rgb(190, 130, 57)
                    else -> Color.rgb(190, 94, 57)
                },
            )
        }
    }

    /**
     * 界面上不再显示 root 通道状态行（用户要求删掉那一行）。
     *
     * root 是否可用仍由 `AutomationBridge.rootAvailable` 在执行链路内部自行判断，
     * 只是不再把这个技术细节摊到界面上 —— 无障碍能用的时候它本来也不参与。
     */


    private fun accessibilityEnabledInSettings(): Boolean {
        val component = ComponentName(this, AutomationAccessibilityService::class.java)
            .flattenToString()
        val enabled = runCatching {
            Settings.Secure.getString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty()
        }.getOrDefault("")
        return enabled.split(':').any { it.equals(component, ignoreCase = true) }
    }

    private fun openYuanbao(requestId: Long) {
        val launchIntent = packageManager.getLaunchIntentForPackage(TARGET_PACKAGE)
        if (launchIntent == null) {
            Toast.makeText(this, "未找到元宝 App，请先安装或确认包名", Toast.LENGTH_LONG).show()
            return
        }
        val runAtMinutes = config().getInt("run_at_minutes", 180)
        // 打上"这次是模块拉起的"标记：宿主里的调度器只在这个窗口内自动执行。
        // 用户自己点开元宝时没有这个标记，模块就不会抢跑。
        runCatching {
            me.codex.yuanbaodaily.config.YuanbaoSharedStore.armAutoPass(this)
        }.onFailure { android.util.Log.e("arm auto pass failed", it.toString()) }
        launchIntent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        launchIntent.putExtra(RunRequest.EXTRA_REQUEST_ID, requestId)
        launchIntent.putExtra(RunRequest.EXTRA_ENABLED, true)
        launchIntent.putExtra(RunRequest.EXTRA_RUN_AT_MINUTES, runAtMinutes)
        runCatching {
            sendRunRequest(requestId, runAtMinutes, "ui_before_launch")
            startActivity(launchIntent)
            // Delivery can race host process creation. Repeat after startup and
            // once after a singleTop activity receives a new intent.
            uiHandler.postDelayed({ sendRunRequest(requestId, runAtMinutes, "ui_after_launch") }, 1_000L)
            uiHandler.postDelayed({ sendRunRequest(requestId, runAtMinutes, "ui_retry") }, 4_000L)
            Toast.makeText(this, "已发送执行请求，正在打开元宝", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(this, "打开元宝失败：${it.message ?: "未知错误"}", Toast.LENGTH_LONG).show()
        }
    }

    private fun sendRunRequest(requestId: Long, runAtMinutes: Int, source: String) {
        // Hand the module's command binder to the host first: package visibility
        // blocks every host-initiated lookup, so this is the channel that makes
        // the accessibility bridge reachable again.
        AutomationHostLink.publishBurst(this, "run request $source")
        sendBroadcast(
            Intent(RunRequest.ACTION_RUN_NOW)
                .setPackage(TARGET_PACKAGE)
                .putExtra(RunRequest.EXTRA_REQUEST_ID, requestId)
                .putExtra(RunRequest.EXTRA_ENABLED, true)
                .putExtra(RunRequest.EXTRA_RUN_AT_MINUTES, runAtMinutes)
                .putExtra(RunRequest.EXTRA_SOURCE, source),
        )
    }
    /**
     * 开工前体检卡片：LSPosed/Shizuku + 无障碍。
     *
     * 不满足时**不允许跳元宝** —— 进去也只会乱滑，用户还以为是 bug。
     * 检测放在后台线程，ping 宿主可能要一两秒，别卡住界面。
     */
    /** 运行方式：LSPosed / Shizuku 二选一的分段开关（方案 A）。 */
    private fun buildModeCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = rounded(Color.rgb(241, 241, 247), 12)
        }
        val seg = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val current = ModeStore.mode(this)
        fun cell(label: String, value: String) = TextView(this).apply {
            text = label
            textSize = 12.5f
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(10))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            val on = current == value
            setTextColor(if (on) Color.rgb(101, 88, 245) else Color.rgb(137, 140, 158))
            background = if (on) rounded(Color.WHITE, 9) else null
            setOnClickListener {
                if (ModeStore.mode(this@MainActivity) == value) return@setOnClickListener
                ModeStore.setMode(this@MainActivity, value)
                Toast.makeText(
                    this@MainActivity,
                    "已切换为「$label」，正在重新检测…",
                    Toast.LENGTH_SHORT,
                ).show()
                recreate()
            }
        }
        seg.addView(cell("LSPosed · root", ModeStore.LSPOSED))
        seg.addView(cell("Shizuku · 免 root", ModeStore.SHIZUKU))
        card.addView(seg)
        return card
    }

    private fun buildReadinessCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(Color.WHITE, 14)
        }
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(rows)
        val status = text("检测中…", 12, Color.rgb(137, 140, 150), false)
        card.addView(status)
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        card.addView(actionRow)
        Thread {
            // 冷启动时无障碍往往还没绑上（服务连上来要 1~3 秒），
            // 一次判死会把"已开启"显示成 ✘。这里重试几次，最多等 4 秒。
            var items = runCatching { Readiness.items(this) }.getOrDefault(emptyList())
            repeat(4) {
                if (items.all { it.ok }) return@repeat
                if (items.none { !it.ok }) return@repeat
                Thread.sleep(1_000L)
                items = runCatching { Readiness.items(this) }.getOrDefault(items)
            }
            val blocker = items.firstOrNull { !it.ok }
            runOnUiThread {
                rows.removeAllViews()
                items.forEach { item ->
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(4), 0, dp(4))
                    }
                    row.addView(text(if (item.ok) "✔" else "✘", 13, if (item.ok) Color.rgb(42, 148, 101) else Color.rgb(214, 69, 69), true))
                    row.addView(
                        text("  ${item.title}", 13, Color.rgb(45, 48, 68), false),
                        LinearLayout.LayoutParams(0, -2, 1f),
                    )
                    rows.addView(row)
                }
                status.text = blocker?.hint ?: "条件齐备，可以开始"
                status.setTextColor(
                    if (blocker == null) Color.rgb(42, 148, 101) else Color.rgb(214, 69, 69),
                )
                // Shizuku 模式下：Shizuku 在跑但没授权时，必须由本应用主动 requestPermission，
                // 否则不会出现在 Shizuku 的已授权列表里（用户以为"列表里没有这个软件"）。
                if (!ModeStore.isLsposed(this)) {
                    val st = runCatching { PrivilegedAccess.status(this) }.getOrNull()
                    when {
                        st == null -> Unit
                        st.shizukuAlive && !st.shizukuGranted -> {
                            actionRow.removeAllViews()
                            actionRow.addView(
                                text("请求 Shizuku 授权", 13, Color.WHITE, false).apply {
                                    gravity = Gravity.CENTER
                                    setPadding(dp(14), dp(9), dp(14), dp(9))
                                    background = rounded(Color.rgb(101, 88, 245), 10)
                                    setOnClickListener {
                                        val ok = PrivilegedAccess.requestShizukuPermission()
                                        Toast.makeText(
                                            this@MainActivity,
                                            if (ok) "已发出请求，请在弹窗里点「允许」" else "Shizuku 服务未连接，请先打开管理器",
                                            Toast.LENGTH_LONG,
                                        ).show()
                                        if (ok) {
                                            // 有些系统/衍生版不会弹授权框，或弹了被拦。
                                            // 2.5 秒后仍没授权 → 给一个不依赖系统弹窗的手动指引。
                                            uiHandler.postDelayed({
                                                val st = runCatching { PrivilegedAccess.status(this@MainActivity) }.getOrNull()
                                                if (st == null || st.shizukuGranted) return@postDelayed
                                                AlertDialog.Builder(this@MainActivity)
                                                    .setTitle("没看到授权弹窗？")
                                                    .setMessage(
                                                        "可能是系统拦截了\"打开其他应用\"，或者当前用的 Shizuku 衍生版需要手动允许。\n\n" +
                                                            "① 打开 Shizuku / Stellar 等管理器\n" +
                                                            "② 在「已授权应用」里找到「元宝每日任务」并允许\n" +
                                                            "③ 回到本页会自动刷新\n\n" +
                                                            "若列表里没有本应用：到 设置 → 应用管理 → 元宝每日任务 里打开「关联启动 / 后台弹出界面」，再回来点一次「请求 Shizuku 授权」。",
                                                    )
                                                    .setPositiveButton("打开管理器") { _, _ ->
                                                        openShizukuManager()
                                                    }
                                                    .setNegativeButton("知道了", null)
                                                    .show()
                                            }, 2_500L)
                                        }
                                    }
                                },
                            )
                            actionRow.addView(space(8))
                        }
                        st.shizukuInstalled && !st.shizukuAlive -> {
                            actionRow.removeAllViews()
                            actionRow.addView(
                                text("打开管理器", 13, Color.WHITE, false).apply {
                                    gravity = Gravity.CENTER
                                    setPadding(dp(14), dp(9), dp(14), dp(9))
                                    background = rounded(Color.rgb(101, 88, 245), 10)
                                    setOnClickListener { openShizukuManager() }
                                },
                            )
                            actionRow.addView(space(8))
                        }
                    }
                }
            }
        }.start()
        return card
    }

    /** 打开本机安装的 Shizuku 系管理器（官方 / Stellar / 其它同协议衍生版）。 */
    private fun openShizukuManager() {
        runCatching {
            val manager = PrivilegedAccess.shizukuManagerPackage(this)
            val i = manager?.let { packageManager.getLaunchIntentForPackage(it) }
            if (i != null) {
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
            } else {
                Toast.makeText(this, "没找到 Shizuku 系管理器，请先安装", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val binderRefreshRunnable = Runnable { runCatching { if (!isFinishing) recreate() } }

    /** 条件不满足就拦下来，并告诉用户缺什么。 */
    private fun readinessBlocker(): Readiness.Blocker? =
        runCatching { Readiness.blocker(this, allowLaunch = true) }.getOrNull()

    private fun blockIfNotReady(): Boolean {
        val blocker = readinessBlocker() ?: return false
        Toast.makeText(this, "${blocker.title} 未就绪\n${blocker.message}", Toast.LENGTH_LONG).show()
        return true
    }

    private fun taskCard(task: DailyTask): View {
        val progress = store.progress(task)
        val card = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(13), dp(14), dp(13))
            background = rounded(Color.WHITE, 14)
        }
        val icon = TextView(this).apply {
            text = iconFor(task.kind)
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(101, 88, 245))
            background = rounded(Color.rgb(241, 239, 255), 12)
        }
        card.addView(icon, LinearLayout.LayoutParams(dp(42), dp(42)))
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        body.addView(text(task.kind.title, 15, Color.rgb(45, 48, 68), true))
        body.addView(text("今日 ${progress.completed}/${TaskRequirements.of(task.kind)} 次", 12, Color.rgb(137, 140, 158), false).apply {
            setPadding(0, dp(4), 0, 0)
        })
        card.addView(body, LinearLayout.LayoutParams(0, -2, 1f))
        val status = TextView(this).apply {
            text = if (progress.done) "已完成" else "进行中"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(if (progress.done) Color.rgb(42, 148, 101) else Color.rgb(101, 88, 245))
            setPadding(dp(9), dp(6), dp(9), dp(6))
            background = rounded(if (progress.done) Color.rgb(230, 248, 239) else Color.rgb(241, 239, 255), 9)
        }
        val single = TextView(this).apply {
            text = "单独执行"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(101, 88, 245))
            setPadding(dp(9), dp(6), dp(9), dp(6))
            background = rounded(Color.rgb(241, 239, 255), 9)
            setOnClickListener { requestSingleTask(task) }
        }
        card.addView(status)
        card.addView(single, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(6) })
        return card
    }

    /**
     * 只执行这一项：把任务 id 一起发出去，宿主跑完就停。
     *
     * 和"立即执行一次"的区别是明确的：后者按当日缺项跑全部，
     * 这个只做用户点的这一项，做完不再做任何操作。
     */
    private fun requestSingleTask(task: DailyTask) {
        if (blockIfNotReady()) return
        if (store.progress(task).done) {
            Toast.makeText(this, "「${task.kind.title}」今日已完成", Toast.LENGTH_SHORT).show()
            return
        }
        val requestId = System.currentTimeMillis()
        Toast.makeText(this, "只执行：${task.kind.title}", Toast.LENGTH_SHORT).show()
        AutomationHostLink.publishBurst(this, "single ${task.kind.id}")
        sendBroadcast(
            Intent(RunRequest.ACTION_RUN_NOW)
                .setPackage(TARGET_PACKAGE)
                .putExtra(RunRequest.EXTRA_REQUEST_ID, requestId)
                .putExtra(RunRequest.EXTRA_ENABLED, true)
                .putExtra(RunRequest.EXTRA_RUN_AT_MINUTES, 180)
                .putExtra(RunRequest.EXTRA_SOURCE, "ui_single_${task.kind.id}")
                .putExtra(RunRequest.EXTRA_ONLY_TASK, task.kind.id),
        )
        refresh()
    }

    private fun config() = getSharedPreferences("yuanbao_daily_config", MODE_PRIVATE)

    private fun text(value: String, size: Int, color: Int, bold: Boolean): TextView = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private fun rounded(color: Int, radius: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun space(height: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(height))
    }

    private fun iconFor(kind: DailyTaskKind): String = when (kind) {
        DailyTaskKind.ASK -> "问"
        DailyTaskKind.WRITING -> "写"
        DailyTaskKind.PIC -> "图"
        DailyTaskKind.PROBLEM -> "题"
        DailyTaskKind.TEMPLATE -> "同"
    }

    private fun todayText(): String = SimpleDateFormat("yyyy年M月d日 · 每日任务", Locale.CHINA).format(Date())

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val TARGET_PACKAGE = "com.tencent.hunyuan.app.chat"

        /** 官方 Telegram 频道：放页面最底部做更新发布与反馈入口。 */
        const val CHANNEL_URL = "https://t.me/YuanbaoDaily"
    }
}
