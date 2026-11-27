package com.local.motioncam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import java.util.Calendar

/** 一天 24 小时的时间轴：每段录像画一个色块（锁定的为橙色），点击跳到对应片段 */
class TimelineView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    class Item(val startMinute: Float, val durationMinute: Float, val locked: Boolean, val key: Any)

    var items: List<Item> = emptyList()
        set(v) {
            field = v
            invalidate()
        }
    var onItemClick: ((Any) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#2A3442") }
    private val block = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#4FC3F7") }
    private val lockedBlock = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFB74D") }
    private val tick = Paint().apply { color = Color.parseColor("#55FFFFFF"); strokeWidth = density }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9AA3AF")
        textSize = 10 * density
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()

    private val left get() = 12 * density
    private val right get() = width - 12 * density
    private val barTop get() = 6 * density
    private val barBottom get() = 26 * density

    private fun xOf(minute: Float) = left + (right - left) * minute / (24 * 60)

    override fun onDraw(canvas: Canvas) {
        rect.set(left, barTop, right, barBottom)
        canvas.drawRoundRect(rect, 6 * density, 6 * density, track)
        for (h in 0..24 step 3) {
            val x = xOf(h * 60f)
            canvas.drawLine(x, barBottom, x, barBottom + 4 * density, tick)
            canvas.drawText("%02d".format(h % 24), x, barBottom + 15 * density, label)
        }
        // 很短的片段也至少画 3dp 宽，保证看得见
        val minW = 3 * density
        for (it in items) {
            val x0 = xOf(it.startMinute)
            val x1 = maxOf(xOf(it.startMinute + it.durationMinute), x0 + minW)
            rect.set(x0, barTop, minOf(x1, right), barBottom)
            canvas.drawRect(rect, if (it.locked) lockedBlock else block)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_UP) {
            val minute = (e.x - left) / (right - left) * 24 * 60
            items.minByOrNull { kotlin.math.abs(it.startMinute + it.durationMinute / 2 - minute) }
                ?.let { onItemClick?.invoke(it.key) }
            performClick()
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    companion object {
        fun minuteOfDay(millis: Long): Float {
            val c = Calendar.getInstance().apply { timeInMillis = millis }
            return c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE) + c.get(Calendar.SECOND) / 60f
        }
    }
}
