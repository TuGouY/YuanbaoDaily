package me.codex.yuanbaodaily.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin

/**
 * 「伪液态玻璃」底板：移植自 LiquidGlass_OP.h（小夜液态玻璃·性能max）的视觉配方。
 * 全部用 Canvas 几何叠加，不采样背景 → 任何 Android 版本都能跑、开销极低。
 *
 * 层次（自下而上）：
 * 1. 壁纸底图（对齐到本 View 所在位置，透过玻璃可见）
 * 2. 四角渐变玻璃底色（左上亮 → 右下暗）
 * 3. 7 条半透明光带（模拟"被模糊后的背景"）
 * 4. 9 条正弦摆动的贝塞尔折射线（越靠边越明显）
 * 5. 40~180 个 0.65dp 颗粒噪点
 * 6. 外框 1.6dp 亮边 + 内框 1.0dp 内高光
 *
 * strength = 1 用于分段开关的选中滑块（各层整体更强）。
 * 旧版 AGSL 真折射实现备份在 D:/codex/_tmp/GlassBackdropView_agsl.kt.bak。
 */
class GlassBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** 圆角，dp。 */
    var cornerRadiusDp: Int = 16

    /** 0 = 普通卡片；1 = 选中态，各层更强、更亮。 */
    var strength: Float = 0f
        set(value) {
            field = value
            invalidate()
        }

    /** 折射线相位（0 即静止；要做流动可定时改它 + invalidate）。 */
    var phase: Float = 0f
        set(value) {
            field = value
            invalidate()
        }

    private val den = resources.displayMetrics.density
    private val radiusPx get() = cornerRadiusDp * den

    private val bgPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val clipPath = Path()
    private val rect = RectF()
    private val linePath = Path()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = radiusPx
        rect.set(0f, 0f, w, h)
        clipPath.reset()
        clipPath.addRoundRect(rect, r, r, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(clipPath)

        // ---------- 1. 壁纸底图 ----------
        val bmp = GlassWallpaper.bitmap
        val ref = GlassWallpaper.refView
        if (bmp != null && ref != null && ref.width > 0 && ref.height > 0) {
            val self = IntArray(2)
            getLocationInWindow(self)
            val refLoc = IntArray(2)
            ref.getLocationInWindow(refLoc)
            val sx = ref.width.toFloat() / bmp.width
            val sy = ref.height.toFloat() / bmp.height
            canvas.save()
            canvas.translate((refLoc[0] - self[0]).toFloat(), (refLoc[1] - self[1]).toFloat())
            canvas.scale(sx, sy)
            canvas.drawBitmap(bmp, 0f, 0f, bgPaint)
            canvas.restore()
        }

        val s = strength

        // ---------- 2. 四角渐变玻璃底色（左上亮 → 右下暗）----------
        val baseAlpha = 0.28f + 0.16f * s
        val c1 = Color.argb((baseAlpha * 235).toInt().coerceIn(0, 255), 255, 255, 255)
        val c2 = Color.argb((baseAlpha * 145).toInt().coerceIn(0, 255), 248, 250, 255)
        fillPaint.shader = LinearGradient(0f, 0f, w, h, c1, c2, Shader.TileMode.CLAMP)
        canvas.drawRect(rect, fillPaint)
        fillPaint.shader = null

        // ---------- 3. 7 条伪模糊光带 ----------
        val blurAlpha = 0.12f + 0.06f * s
        for (i in 0 until 7) {
            val t = i / 6f
            val y = h * t
            val bh = h * (0.10f + 0.025f * sin(t * 8.0).toFloat())
            val a = blurAlpha * (0.32f + 0.22f * sin(t * 5.0 + 0.4).toFloat())
            bandPaint.color = Color.argb((a * 255).toInt().coerceIn(0, 255), 255, 255, 255)
            val br = r * 0.55f
            canvas.drawRoundRect(10f * den, y - bh * 0.5f, w - 10f * den, y + bh * 0.5f, br, br, bandPaint)
        }

        // ---------- 4. 流动折射线（9 条贝塞尔，越靠边越明显）----------
        val refractionAlpha = 0.12f + 0.06f * s
        val lines = 9
        for (i in 0 until lines) {
            val k = i / (lines - 1f)
            val y = h * (0.14f + 0.72f * k)
            val ph = phase * 1.2f + k * 5.1f
            val amp = (7f + 5f * sin(ph * 0.7f)) * den
            val edge = abs(k - 0.5f) * 2f
            val a = refractionAlpha * (0.25f + edge * 0.75f)
            linePaint.color = Color.argb((a * 255).toInt().coerceIn(0, 255), 255, 255, 255)
            linePaint.strokeWidth = (1.1f + edge * 1.2f) * den
            linePath.reset()
            linePath.moveTo(w * 0.08f, y)
            linePath.cubicTo(
                w * 0.35f, y + sin(ph).toFloat() * amp,
                w * 0.62f, y + cos(ph * 0.8f) * amp,
                w * 0.92f, y + sin(ph + 1.7f) * amp,
            )
            canvas.drawPath(linePath, linePaint)
        }

        // ---------- 5. 颗粒噪点 ----------
        val noiseAlpha = 0.05f
        val count = min(180, maxOf(40, (w * h / (9000f * den * den)).toInt()))
        for (i in 0 until count) {
            val hx = hash21(i.toFloat(), 13.7f)
            val hy = hash21(i.toFloat(), 91.3f)
            val ha = hash21(i.toFloat(), 51.9f)
            dotPaint.color = Color.argb((noiseAlpha * (0.25f + 0.75f * ha) * 255).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawCircle(hx * w, hy * h, 0.65f * den, dotPaint)
        }
        canvas.restore()

        // ---------- 6. 外框 + 内框高光 ----------
        val borderAlpha = 0.42f + 0.20f * s
        borderPaint.strokeWidth = 1.6f * den
        borderPaint.color = Color.argb((borderAlpha * 255).toInt().coerceIn(0, 255), 255, 255, 255)
        canvas.drawRoundRect(rect, r, r, borderPaint)
        val inset = 1.5f * den
        rect.set(inset, inset, w - inset, h - inset)
        borderPaint.strokeWidth = 1.0f * den
        borderPaint.color = Color.argb((borderAlpha * 0.55f * 255).toInt().coerceIn(0, 255), 255, 255, 255)
        canvas.drawRoundRect(rect, r - inset, r - inset, borderPaint)
    }

    private fun hash21(x: Float, y: Float): Float {
        val v = sin(x * 12.9898f + y * 78.233f) * 43758.5453f
        return v - floor(v)
    }
}
