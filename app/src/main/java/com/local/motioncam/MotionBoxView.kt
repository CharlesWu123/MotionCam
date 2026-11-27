package com.local.motioncam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/** 播放时叠加在画面上的运动框，坐标为录像画面的 0~1 比例 */
class MotionBoxView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2 * density
        color = Color.parseColor("#FF5252")
    }
    private var box: FloatArray? = null

    fun show(b: FloatArray?) {
        if (b == null && box == null) return
        if (b != null && box != null && b.contentEquals(box)) return
        box = b
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val b = box ?: return
        val pad = 2 * density
        canvas.drawRect(
            b[0] * width - pad, b[1] * height - pad,
            b[2] * width + pad, b[3] * height + pad, stroke
        )
    }
}
