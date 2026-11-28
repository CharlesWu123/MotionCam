package com.local.motioncam

import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 把画面等比缩放后居中放进方形模型输入，多出来的部分填灰（letterbox）。
 * 这样既不会把画面拉伸变形，识别框换算回画面坐标也简单。
 */
object Letterbox {

    /** 内容区在输入图中的位置和大小（像素） */
    class Fit(val width: Int, val height: Int, val left: Int, val top: Int)

    fun fit(srcWidth: Int, srcHeight: Int, size: Int): Fit {
        if (srcWidth <= 0 || srcHeight <= 0) return Fit(size, size, 0, 0)
        val scale = min(size.toFloat() / srcWidth, size.toFloat() / srcHeight)
        val w = (srcWidth * scale).roundToInt().coerceIn(1, size)
        val h = (srcHeight * scale).roundToInt().coerceIn(1, size)
        return Fit(w, h, (size - w) / 2, (size - h) / 2)
    }

    /** 填充用的灰色（与训练时的 padding 一致） */
    const val PAD = 114
}
