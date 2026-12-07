package me.codex.yuanbaodaily.automation

/**
 * 纯几何/语义的"落点是否被前景层盖住"判定。
 *
 * 为什么需要：Android 的无障碍树会把**底下的页面**和**盖在上面的浮层**
 * 同时留在树里（领奖弹窗、系统提示、通知横幅、Compose 弹层）。
 * 这时按坐标点下去，命中的是浮层而不是你以为的控件 ——
 * 表现就是"点了个按钮，结果跳到了别的地方"。
 *
 * 判据（和参考实现一致，宁可少点一次）：
 * 1. 落点范围内存在**两个以上不同的文字** → 说明上下两层的文字叠在一起；
 * 2. 同时存在**两个以上可点容器**覆盖该点，且都不超过屏幕 55% 面积 → 确实是两层交互层；
 * 两条同时成立才判"被遮挡"，单独一条不动手。
 *
 * 这里刻意不碰 AccessibilityNodeInfo，只吃纯数据，方便单测覆盖真实样本。
 */
internal object Occlusion {

    /** 与点重叠的一个文字节点。 */
    data class Label(val text: String, val box: Box)

    /** 与点重叠的一个可点容器。 */
    data class Container(val box: Box)

    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
        val area: Long get() = width.toLong() * height.toLong()
        fun contains(x: Int, y: Int): Boolean = x in left..right && y in top..bottom
    }

    /**
     * 返回"盖住落点的那一层文字"，没有被遮挡时返回 null。
     *
     * @param screenArea 整屏面积，用于剔除"整页根容器"这种假容器。
     */
    fun coveringOverlay(
        labels: List<Label>,
        containers: List<Container>,
        x: Int,
        y: Int,
        screenArea: Long,
    ): String? {
        val distinct = labels
            .filter { it.box.contains(x, y) }
            .map { it.text.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (distinct.size < 2) return null

        val maxContainerArea = (screenArea * 0.55).toLong()
        val covering = containers.count { c ->
            c.box.contains(x, y) && c.box.area > 0 && c.box.area <= maxContainerArea
        }
        if (covering < 2) return null

        // 返回"较晚出现"的那条文字：无障碍树按层级顺序枚举，后者通常是浮层。
        return labels.asReversed()
            .firstOrNull { it.box.contains(x, y) && it.text.trim() != distinct.first() }
            ?.text
            ?.trim()
            ?.take(80)
    }
}
