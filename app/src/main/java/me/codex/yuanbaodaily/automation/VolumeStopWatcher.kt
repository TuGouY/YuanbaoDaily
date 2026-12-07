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
    private const val GESTURE_WINDOW_MS = 1_500L

    @Volatile
    private var running = false

    private var thread: Thread? = null

    fun start(context: Context) {
        if (running) return
        val appContext = context.applicationContext
        running = true
        thread = Thread({
            val audio = appContext.getSystemService(AudioManager::class.java) ?: return@Thread
            var last = runCatching { audio.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
            var steps = 0
            var lastStepAt = 0L
            Log.d("VolumeStopWatcher: 启动（音量减×3 急停）")
            while (running) {
                SystemClock.sleep(POLL_INTERVAL_MS)
                if (!running) break
                val current = runCatching { audio.getStreamVolume(AudioManager.STREAM_MUSIC) }
                    .getOrDefault(last)
                if (current < last) {
                    val now = SystemClock.uptimeMillis()
                    steps = if (now - lastStepAt <= GESTURE_WINDOW_MS) steps + 1 else 1
                    lastStepAt = now
                    if (steps >= 3) {
                        steps = 0
                        EmergencyStop.trigger("volume-down x3")
                    }
                } else if (current != last) {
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
