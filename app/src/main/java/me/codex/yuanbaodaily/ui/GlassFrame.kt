package me.codex.yuanbaodaily.ui

import android.content.Context
import android.view.View
import android.view.View.MeasureSpec
import android.widget.FrameLayout

/**
 * 带液态玻璃底板的 FrameLayout。
 *
 * 不直接用 FrameLayout + match_parent 的玻璃子 View：在 ScrollView 的
 * UNSPECIFIED 高度下，match_parent 子项会把首张卡片量成整屏高、后面的卡片量成 0。
 * 这里把玻璃层当成"装饰层"：先按正常流程测内容，再用 EXACTLY 规格把玻璃层重测/重摆到父尺寸。
 */
class GlassFrame(context: Context) : FrameLayout(context) {

    private var backdrop: GlassBackdropView? = null

    fun attachBackdrop(radiusDp: Int, strength: Float = 0f) {
        if (backdrop != null) return
        val g = GlassBackdropView(context).apply {
            cornerRadiusDp = radiusDp
            this.strength = strength
        }
        addView(g, LayoutParams(0, 0))
        backdrop = g
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        backdrop?.let {
            it.measure(
                MeasureSpec.makeMeasureSpec(measuredWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(measuredHeight, MeasureSpec.EXACTLY),
            )
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        backdrop?.layout(0, 0, right - left, bottom - top)
    }
}
