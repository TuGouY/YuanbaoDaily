package me.codex.yuanbaodaily.automation

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import me.codex.yuanbaodaily.hook.Log

/**
 * 用"音量值连续下调三次"来识别急停手势。
 *
 * 为什么不用无障碍的按键过滤：`canRequestFilterKeyEvents` 在 ColorOS/OriginOS 上
 * 实测**根本不派发** `onKeyEvent`（日志里连回调都没有），换机型也不保证。
 * 而 `AudioManager.getStreamVolume` 不需要任何权限，读的是真实音量值，
 * 连续三次下调就是用户的明确意图。
 *
 * 代价：执行期间如果用户自己把媒体音量调小三次，也会触发急停 —— 可接受，
 * 因为那同样意味着"有人在动这台手机，先停下来"。
 */
internal object VolumeStopWatcher {

    private const val POLL_INTERVAL_MS = 120L
    private const val GESTURE_WINDOW_MS = 2_000L

    /**
     * 同时盯这几条流。
     *
     * 只盯媒体音量在真机上不够用：
     * - 静音/振动模式下，音量键调的是铃声流，媒体流纹丝不动；
     * - 通话音量、闹钟音量各自独立，某些 ROM 的"音量键默认控制"还会被用户改掉；
     * - 已经是 0 时再按不会有任何变化（这种情况只能靠按键事件兜底）。
     * 任何一条流**减少**都算一次，覆盖各家 ROM 的默认行为差异。
     */
    private val WATCHED_STREAMS = intArrayOf(
        AudioManager.STREAM_MUSIC,
        AudioManager.STREAM_RING,
        AudioManager.STREAM_NOTIFICATION,
        AudioManager.STREAM_ALARM,
        AudioManager.STREAM_SYSTEM,
        AudioManager.STREAM_VOICE_CALL,
    )

    @Volatile
    private var running = false

    private var thread: Thread? = null

    fun start(context: Context) {
        if (running) return
        val appContext = context.applicationContext
        running = true
        thread = Thread({
            // 先留一行"线程真的起来了"，后面任何异常都能对上号。
            Log.d("VolumeStopWatcher: 线程启动")
            val audio = runCatching { appContext.getSystemService(AudioManager::class.java) }
                .getOrNull()
            if (audio == null) {
                Log.w("VolumeStopWatcher: 拿不到 AudioManager，急停监听见效不了")
                return@Thread
            }
            fun snapshot(): IntArray = IntArray(WATCHED_STREAMS.size) { i ->
                runCatching { audio.getStreamVolume(WATCHED_STREAMS[i]) }.getOrDefault(-1)
            }
            var last = snapshot()
            var steps = 0
            var lastStepAt = 0L
            Log.d("VolumeStopWatcher: 启动（音量减×3 急停，监听 ${WATCHED_STREAMS.size} 条流）")
            while (running) {
                SystemClock.sleep(POLL_INTERVAL_MS)
                if (!running) break
                val current = snapshot()
                // 一次轮询里只要有任何一条流变小，就记一次 —— 一按多降的机型也只算一次。
                val decreased = current.indices.any { last[it] >= 0 && current[it] in 0 until last[it] }
                val increased = current.indices.any { last[it] >= 0 && current[it] > last[it] }
                if (decreased) {
                    val now = SystemClock.uptimeMillis()
                    steps = if (now - lastStepAt <= GESTURE_WINDOW_MS) steps + 1 else 1
                    lastStepAt = now
                    if (steps >= 3) {
                        steps = 0
                        EmergencyStop.trigger("volume-down x3")
                    }
                } else if (increased) {
                    // 用户把音量调大 → 手势中断，重新计时。
                    steps = 0
                }
                last = current
            }
            Log.d("VolumeStopWatcher: 停止")
        }, "volume-stop-watcher").apply { isDaemon = true }
        thread?.start()
    }

    fun stop() {
        running = false
        thread = null
    }
}
