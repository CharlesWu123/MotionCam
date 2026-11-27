package com.local.motioncam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * 屏蔽区域编辑：在预览画面（竖屏 3:4，居中显示）上叠加网格，手指点按或拖动涂抹不检测的格子。
 */
class ZoneEditorView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val cols = Settings.ZONE_COLS
    private val rows = Settings.ZONE_ROWS
    private val cells = BooleanArray(cols * rows)
    private val content = RectF()
    private var paintValue = true

    var onChanged: ((String) -> Unit)? = null

    private val gridPaint = Paint().apply {
        color = Color.argb(90, 255, 255, 255)
        strokeWidth = 1f
    }
    private val maskPaint = Paint().apply { color = Color.argb(120, 255, 82, 82) }
    private val borderPaint = Paint().apply {
        color = Color.argb(200, 79, 195, 247)
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    var mask: String
        get() = cells.joinToString("") { if (it) "1" else "0" }
        set(v) {
            for (i in cells.indices) cells[i] = v.getOrNull(i) == '1'
            invalidate()
        }

    fun clear() {
        cells.fill(false)
        invalidate()
        onChanged?.invoke(mask)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        // 与 PreviewView 的 fitCenter 一致：在视图中居中放一个 3:4 的矩形
        val aspect = 3f / 4f
        var cw = w.toFloat()
        var ch = cw / aspect
        if (ch > h) {
            ch = h.toFloat()
            cw = ch * aspect
        }
        content.set((w - cw) / 2, (h - ch) / 2, (w + cw) / 2, (h + ch) / 2)
    }

    override fun onDraw(canvas: Canvas) {
        val cw = content.width() / cols
        val ch = content.height() / rows
        for (r in 0 until rows) for (c in 0 until cols) {
            if (cells[r * cols + c]) {
                canvas.drawRect(content.left + c * cw, content.top + r * ch,
                    content.left + (c + 1) * cw, content.top + (r + 1) * ch, maskPaint)
            }
        }
        for (c in 1 until cols) canvas.drawLine(content.left + c * cw, content.top, content.left + c * cw, content.bottom, gridPaint)
        for (r in 1 until rows) canvas.drawLine(content.left, content.top + r * ch, content.right, content.top + r * ch, gridPaint)
        canvas.drawRect(content, borderPaint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val idx = cellAt(e.x, e.y)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (idx < 0) return false
                paintValue = !cells[idx]
                set(idx)
            }
            MotionEvent.ACTION_MOVE -> if (idx >= 0) set(idx)
            MotionEvent.ACTION_UP -> {
                performClick()
                onChanged?.invoke(mask)
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    private fun set(idx: Int) {
        if (cells[idx] != paintValue) {
            cells[idx] = paintValue
            invalidate()
        }
    }

    private fun cellAt(x: Float, y: Float): Int {
        if (!content.contains(x, y)) return -1
        val c = ((x - content.left) / content.width() * cols).toInt().coerceIn(0, cols - 1)
        val r = ((y - content.top) / content.height() * rows).toInt().coerceIn(0, rows - 1)
        return r * cols + c
    }
}
