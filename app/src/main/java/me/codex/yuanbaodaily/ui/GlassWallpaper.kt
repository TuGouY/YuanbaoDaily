package me.codex.yuanbaodaily.ui

import android.graphics.Bitmap
import android.view.View

/** 模块页的壁纸（整页固定背景），玻璃卡片按自己在屏幕上的位置从这里取"底图"。 */
object GlassWallpaper {
    var bitmap: Bitmap? = null
    var refView: View? = null
}
