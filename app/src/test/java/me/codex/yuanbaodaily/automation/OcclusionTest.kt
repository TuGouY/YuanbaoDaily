package me.codex.yuanbaodaily.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 遮挡判定的回归测试。
 *
 * 用例来自真机踩过的坑：
 * - 领奖弹窗盖在任务卡上（两层文字重叠）
 * - 正常页面里，按钮文字与父容器重叠（只有一层，不能误判）
 * - 整页根容器（面积接近全屏）不应算作"第二层"
 */
class OcclusionTest {

    private val screenArea = 1272L * 2800L

    private fun label(text: String, l: Int, t: Int, r: Int, b: Int) =
        Occlusion.Label(text, Occlusion.Box(l, t, r, b))

    private fun container(l: Int, t: Int, r: Int, b: Int) =
        Occlusion.Container(Occlusion.Box(l, t, r, b))

    @Test
    fun `两层文字加两个可点容器 判定被遮挡`() {
        val labels = listOf(
            label("做同款", 100, 880, 300, 960),
            label("恭喜获得 5 积分", 80, 860, 1180, 980),
        )
        val containers = listOf(
            container(60, 840, 1210, 1000),   // 弹窗卡片
            container(90, 860, 320, 970),     // 底下那一行的按钮
        )
        val covered = Occlusion.coveringOverlay(labels, containers, 200, 920, screenArea)
        assertEquals("恭喜获得 5 积分", covered)
    }

    @Test
    fun `只有一层文字时不动手`() {
        val labels = listOf(label("做同款", 100, 880, 300, 960))
        val containers = listOf(
            container(60, 860, 340, 980),
            container(90, 870, 320, 970),
        )
        assertNull(Occlusion.coveringOverlay(labels, containers, 200, 920, screenArea))
    }

    @Test
    fun `根容器面积过大时不算作遮挡层`() {
        val labels = listOf(
            label("做同款", 100, 880, 300, 960),
            label("福利中心", 100, 300, 400, 380),
        )
        val containers = listOf(
            container(0, 0, 1272, 2800),      // 整页根容器，应被剔除
            container(90, 870, 320, 970),
        )
        assertNull(Occlusion.coveringOverlay(labels, containers, 200, 920, screenArea))
    }

    @Test
    fun `落点不在任何文字上时不判定遮挡`() {
        val labels = listOf(
            label("做同款", 100, 100, 300, 180),
            label("去邀请", 100, 900, 300, 980),
        )
        val containers = listOf(
            container(60, 60, 340, 200),
            container(60, 860, 340, 1000),
        )
        assertNull(Occlusion.coveringOverlay(labels, containers, 200, 600, screenArea))
    }
}
