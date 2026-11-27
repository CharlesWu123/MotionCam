package com.local.motioncam

import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.HandlerThread
import androidx.camera.core.CameraEffect
import androidx.camera.effects.OverlayEffect
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 在录像画面左上角叠加录制时间（只作用于录像，不影响预览） */
object Watermark {

    private val thread by lazy { HandlerThread("watermark").apply { start() } }

    fun create(): OverlayEffect {
        val effect = OverlayEffect(CameraEffect.VIDEO_CAPTURE, 0, Handler(thread.looper)) {}
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        val shadow = Paint(text).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
        }
        effect.setOnDrawListener { frame ->
            val canvas = frame.overlayCanvas
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

            // 缓冲区是传感器方向，按 rotationDegrees 换算成"播放时正着看"的坐标系再画字
            val size = frame.size
            val toDisplay = Matrix().apply { postRotate(frame.rotationDegrees.toFloat()) }
            val bounds = RectF(0f, 0f, size.width.toFloat(), size.height.toFloat())
            toDisplay.mapRect(bounds)
            toDisplay.postTranslate(-bounds.left, -bounds.top)
            val toBuffer = Matrix().also { toDisplay.invert(it) }
            canvas.save()
            canvas.concat(toBuffer)

            val shortSide = minOf(bounds.width(), bounds.height())
            text.textSize = shortSide / 22f
            shadow.textSize = text.textSize
            shadow.strokeWidth = text.textSize / 6f
            val s = format.format(Date())
            val x = text.textSize * 0.8f
            val y = text.textSize * 1.6f
            canvas.drawText(s, x, y, shadow)
            canvas.drawText(s, x, y, text)
            canvas.restore()
            true
        }
        return effect
    }
}
