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
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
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
    private lateinit var accessibilityStatusLabel: TextView
    private lateinit var taskList: LinearLayout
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
        // 让壁纸铺到状态栏/导航栏后面（edge-to-edge），状态栏图标保持深色
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        ModeStore.init(this)
        // 开关删掉后没有地方再关它；把历史遗留的 enabled=false 抬回 true，
        // 否则 runner 那道的 enabled 闸门会一直挡着。
        config().edit().putBoolean("enabled", true).apply()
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
        val wallpaper = runCatching { BitmapFactory.decodeResource(resources, R.drawable.bg_soft) }.getOrNull()
        GlassWallpaper.bitmap = wallpaper
        val scroll = ScrollView(this).apply {
            if (wallpaper != null) {
                background = BitmapDrawable(resources, wallpaper).apply { gravity = Gravity.FILL }
            } else {
                setBackgroundColor(Color.rgb(247, 248, 252))
            }
            isFillViewport = true
        }
        GlassWallpaper.refView = scroll
        val statusBarH = runCatching {
            val id = resources.getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) resources.getDimensionPixelSize(id) else 0
        }.getOrDefault(0)
        val navBarH = runCatching {
            val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
            if (id > 0) resources.getDimensionPixelSize(id) else 0
        }.getOrDefault(0)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12) + statusBarH, dp(16), dp(14) + navBarH)
        }
        scroll.addView(content, ViewGroup.LayoutParams(-1, -2))

        val titleRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleBlock = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleBlock.addView(text(getString(R.string.app_name), 24, Color.rgb(30, 32, 48), true))
        titleBlock.addView(text(todayText(), 13, Color.rgb(120, 124, 145), false).apply {
            setPadding(0, dp(2), 0, 0)
        })
        titleRow.addView(titleBlock, LinearLayout.LayoutParams(0, -2, 1f))
        content.addView(titleRow)
        content.addView(space(10))


        taskList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(taskList)
        content.addView(space(8))

        val permissionCard = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(13), dp(9), dp(13), dp(9))
            background = null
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
        content.addView(glassFrame(permissionCard, 14), LinearLayout.LayoutParams(-1, -2))
        content.addView(space(8))

        content.addView(buildModeCard(), LinearLayout.LayoutParams(-1, -2))
        content.addView(space(8))

        content.addView(buildReadinessCard(), LinearLayout.LayoutParams(-1, -2))
        content.addView(space(8))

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
        content.addView(runNow, LinearLayout.LayoutParams(-1, dp(44)))
        content.addView(space(10))
        content.addView(buildChannelCard(), LinearLayout.LayoutParams(-1, -2))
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
            setPadding(dp(13), dp(9), dp(13), dp(9))
            background = null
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
        return glassFrame(card, 14)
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

    private var taskSig: String? = null

    private fun refresh() {
        if (!::taskList.isInitialized) return
        // 每 3 秒的轮询只在进度真的变了才重建任务卡：
        // 卡片带 AGSL 玻璃，频繁 removeAllViews/addView 会反复编译着色器、卡顿。
        val sig = DEFAULT_TASKS.joinToString("|") { t ->
            val pr = store.progress(t)
            "${pr.done}:${pr.completed}"
        }
        if (sig != taskSig || taskList.childCount != DEFAULT_TASKS.size) {
            taskSig = sig
            taskList.removeAllViews()
            DEFAULT_TASKS.forEachIndexed { index, task ->
                taskList.addView(taskCard(task), LinearLayout.LayoutParams(-1, -2).apply {
                    if (index > 0) topMargin = dp(6)
                })
            }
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

    /**
     * 拉起元宝并发送运行请求。
     *
     * [onlyTask] 非空 = 只执行这一项（模块界面「单独执行」）；空 = 日常全流程。
     * **两条入口必须走同一套流程**：写偏好、arm 标记、拉起宿主、延时重发。
     * 之前「单独执行」只发了一条广播、不拉起元宝 —— 宿主已经被收工时请求直接落空。
     */
    private fun openYuanbao(
        requestId: Long,
        onlyTask: DailyTaskKind? = null,
        sourceTag: String = "ui",
        toastText: String = "已发送执行请求，正在打开元宝",
    ) {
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
        if (onlyTask != null) {
            launchIntent.putExtra(RunRequest.EXTRA_ONLY_TASK, onlyTask.id)
        }
        runCatching {
            sendRunRequest(requestId, runAtMinutes, "${sourceTag}_before_launch", onlyTask)
            startActivity(launchIntent)
            // Delivery can race host process creation. Repeat after startup and
            // once after a singleTop activity receives a new intent.
            uiHandler.postDelayed(
                { sendRunRequest(requestId, runAtMinutes, "${sourceTag}_after_launch", onlyTask) },
                1_000L,
            )
            uiHandler.postDelayed(
                { sendRunRequest(requestId, runAtMinutes, "${sourceTag}_retry", onlyTask) },
                4_000L,
            )
            Toast.makeText(this, toastText, Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(this, "打开元宝失败：${it.message ?: "未知错误"}", Toast.LENGTH_LONG).show()
        }
    }

    private fun sendRunRequest(
        requestId: Long,
        runAtMinutes: Int,
        source: String,
        onlyTask: DailyTaskKind? = null,
    ) {
        // Hand the module's command binder to the host first: package visibility
        // blocks every host-initiated lookup, so this is the channel that makes
        // the accessibility bridge reachable again.
        AutomationHostLink.publishBurst(this, "run request $source")
        val intent = Intent(RunRequest.ACTION_RUN_NOW)
            .setPackage(TARGET_PACKAGE)
            .putExtra(RunRequest.EXTRA_REQUEST_ID, requestId)
            .putExtra(RunRequest.EXTRA_ENABLED, true)
            .putExtra(RunRequest.EXTRA_RUN_AT_MINUTES, runAtMinutes)
            .putExtra(RunRequest.EXTRA_SOURCE, source)
        if (onlyTask != null) {
            intent.putExtra(RunRequest.EXTRA_ONLY_TASK, onlyTask.id)
        }
        sendBroadcast(intent)
    }
    /**
     * 开工前体检卡片：LSPosed/Shizuku + 无障碍。
     *
     * 不满足时**不允许跳元宝** —— 进去也只会乱滑，用户还以为是 bug。
     * 检测放在后台线程，ping 宿主可能要一两秒，别卡住界面。
     */
    /** 运行方式：LSPosed / Shizuku 二选一的分段开关（方案 A）。 */
    /** 运行方式：LSPosed / Shizuku 二选一的液态玻璃分段开关（滑块用强高光玻璃，点击时滑动过渡）。 */
    private fun buildModeCard(): View {
        val outer = GlassFrame(this)
        outer.attachBackdrop(14)

        val pad = dp(4)
        val seg = FrameLayout(this)
        val pill = GlassBackdropView(this).apply {
            cornerRadiusDp = 11
            strength = 1f
        }
        seg.addView(pill, FrameLayout.LayoutParams(0, 0))

        val labels = listOf(
            ModeStore.LSPOSED to "LSPosed · root",
            ModeStore.SHIZUKU to "Shizuku · 免 root",
        )
        val cells = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val textViews = ArrayList<TextView>()
        var select: (String, String, Boolean) -> Unit = { _, _, _ -> }
        labels.forEach { (value, label) ->
            val tv = TextView(this).apply {
                text = label
                textSize = 12.5f
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, dp(8))
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                setOnClickListener { select(value, label, true) }
            }
            textViews.add(tv)
            cells.addView(tv)
        }
        seg.addView(cells, FrameLayout.LayoutParams(-1, -2))

        fun paint(selected: String, animate: Boolean) {
            textViews.forEachIndexed { i, tv ->
                val on = labels[i].first == selected
                tv.setTextColor(if (on) Color.rgb(70, 54, 214) else Color.rgb(110, 114, 134))
                tv.setTypeface(null, if (on) Typeface.BOLD else Typeface.NORMAL)
            }
            val w = (seg.width - pad * 2) / 2
            val h = seg.height - pad * 2
            if (w <= 0 || h <= 0) return
            val lp = pill.layoutParams as FrameLayout.LayoutParams
            lp.width = w
            lp.height = h
            lp.topMargin = pad
            lp.leftMargin = pad
            pill.layoutParams = lp
            val target = if (selected == ModeStore.SHIZUKU) w.toFloat() else 0f
            if (animate) {
                pill.animate().translationX(target).setDuration(220L)
                    .setInterpolator(DecelerateInterpolator()).start()
            } else {
                pill.translationX = target
            }
        }

        select = { value, label, animate ->
            if (ModeStore.mode(this@MainActivity) != value) {
                ModeStore.setMode(this@MainActivity, value)
                paint(value, animate)
                Toast.makeText(this@MainActivity, "已切换为「$label」，正在重新检测…", Toast.LENGTH_SHORT).show()
                // 先让滑块滑完，再重建界面做体检
                uiHandler.postDelayed({ recreate() }, 240L)
            }
        }

        seg.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            paint(ModeStore.mode(this@MainActivity), false)
        }
        outer.addView(seg, FrameLayout.LayoutParams(-1, -2))
        return outer
    }

    private fun buildReadinessCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = null
        }
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(rows)
        val status = text("检测中…", 12, Color.rgb(137, 140, 150), false)
        card.addView(status)
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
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
                        setPadding(0, dp(1), 0, dp(1))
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
        return glassFrame(card, 14)
    }

    /** 给内容套一层液态玻璃底板（Android 13+ 走 AGSL，低版本退半透明白）。 */
    private fun glassFrame(content: View, radiusDp: Int, strength: Float = 0f): FrameLayout {
        val frame = GlassFrame(this)
        frame.attachBackdrop(radiusDp, strength)
        frame.addView(content, FrameLayout.LayoutParams(-1, -2))
        return frame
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
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = null
        }
        val icon = TextView(this).apply {
            text = iconFor(task.kind)
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(101, 88, 245))
            background = rounded(Color.rgb(241, 239, 255), 12)
        }
        card.addView(icon, LinearLayout.LayoutParams(dp(36), dp(36)))
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        body.addView(text(task.kind.title, 15, Color.rgb(45, 48, 68), true))
        card.addView(body, LinearLayout.LayoutParams(0, -2, 1f))
        val single = TextView(this).apply {
            text = "单独执行"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(101, 88, 245))
            setPadding(dp(9), dp(6), dp(9), dp(6))
            background = rounded(Color.rgb(241, 239, 255), 9)
            setOnClickListener { requestSingleTask(task) }
        }
        card.addView(single, LinearLayout.LayoutParams(-2, -2))
        return glassFrame(card, 16)
    }

    /**
     * 只执行这一项：把任务 id 一起发出去，宿主跑完就停。
     *
     * 和"立即执行一次"的区别是明确的：后者按当日缺项跑全部，
     * 这个只做用户点的这一项，做完不再做任何操作。
     */
    private fun requestSingleTask(task: DailyTask) {
        if (blockIfNotReady()) return
        // **不要用本地缓存进度拦「单独执行」**（2026-12-18 反馈）：
        // 页面读取/同步偶发把未完成的任务写成满额（尤其成长中心改版后），
        // 用户点单独执行就只弹「今日已完成」，实际一次没做。
        // 单独执行是用户明确点名要做这一项，一律发请求，由宿主按真实现场执行。
        //
        // 2026-12-18 二次反馈：之前这里只发广播、**不拉起元宝**。
        // 元宝已被收工杀进程时广播无人接收，提示"只执行"却什么都没发生。
        // 改为和「立即执行一次」同一条完整流程（写偏好 + 拉起宿主 + 延时重发）。
        val previous = config().getLong("run_request_id", 0L)
        val requestId = maxOf(System.currentTimeMillis(), previous + 1L)
        val written = config().edit()
            .putBoolean("enabled", true)
            .putLong("run_request_id", requestId)
            .putBoolean("run_now", true)
            .commit()
        if (!written) {
            Toast.makeText(this, "执行请求写入失败，请重试", Toast.LENGTH_SHORT).show()
            return
        }
        openYuanbao(
            requestId = requestId,
            onlyTask = task.kind,
            sourceTag = "ui_single_${task.kind.id}",
            toastText = "只执行：${task.kind.title}，正在打开元宝",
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

    private fun todayText(): String = SimpleDateFormat("yyyy年M月d日", Locale.CHINA).format(Date())

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val TARGET_PACKAGE = "com.tencent.hunyuan.app.chat"

        /** 官方 Telegram 频道：放页面最底部做更新发布与反馈入口。 */
        const val CHANNEL_URL = "https://t.me/YuanbaoDaily"
    }
}
