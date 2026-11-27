package com.local.motioncam

import android.graphics.Rect
import android.media.Image
import androidx.camera.core.ImageInfo
import androidx.camera.core.ImageProxy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.random.Random

class MotionAnalyzerTest {

    private val w = 640
    private val h = 480
    private val rnd = Random(1)

    /** 带纹理的场景：左半边是有纹理的背景，右半边是平坦的白墙（带少量噪声） */
    private val sceneY = IntArray(w * h) { i ->
        val x = i % w
        val y = i / w
        if (x < w / 2) 90 + ((x / 8 + y / 8) % 2) * 60 + (x * 7 + y * 13) % 30 else 170
    }

    private fun frame(
        brightness: Float = 1f,
        shadow: Box? = null,
        shadowFactor: Float = 0.5f,
        obj: Box? = null,
        objY: Int = 40,
        objU: Int = 128,
        objV: Int = 128,
        shift: Int = 0,
    ): ImageProxy {
        val y = ByteArray(w * h)
        val u = ByteArray(w * h / 4) { 140.toByte() }
        val v = ByteArray(w * h / 4) { 120.toByte() }
        for (yy in 0 until h) for (xx in 0 until w) {
            var value = sceneY[((yy + shift) % h) * w + ((xx + shift) % w)] * brightness
            if (shadow != null && shadow.containsPt(xx, yy)) value *= shadowFactor
            if (obj != null && obj.containsPt(xx, yy)) value = objY.toFloat()
            value += rnd.nextInt(-3, 4)
            y[yy * w + xx] = value.toInt().coerceIn(0, 255).toByte()
        }
        // 光照按比例改变色度幅度
        for (yy in 0 until h / 2) for (xx in 0 until w / 2) {
            val i = yy * (w / 2) + xx
            var k = brightness
            if (shadow != null && shadow.containsPt(xx * 2, yy * 2)) k *= shadowFactor
            u[i] = (128 + (140 - 128) * k).toInt().toByte()
            v[i] = (128 + (120 - 128) * k).toInt().toByte()
            if (obj != null && obj.containsPt(xx * 2, yy * 2)) {
                u[i] = objU.toByte(); v[i] = objV.toByte()
            }
        }
        return FakeImage(w, h, listOf(Plane(y, w), Plane(u, w / 2), Plane(v, w / 2)))
    }

    /** android.graphics.Rect 在 JVM 单测里是空实现，自己定义一个矩形 */
    private data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        fun containsPt(x: Int, y: Int) = x >= left && x < right && y >= top && y < bottom
    }

    /** 先喂静止画面让背景稳定，再喂 frames，返回是否出现过移动 */
    private fun run(sensitivity: Int, frames: List<() -> ImageProxy>, mask: String = ""): Boolean {
        var detected = false
        val a = MotionAnalyzer { motion, _ -> if (motion) detected = true }
        a.areaThreshold = MotionAnalyzer.thresholdForSensitivity(sensitivity)
        a.zoneMask = mask
        repeat(20) { a.analyzeNow(frame()) }
        detected = false
        frames.forEach { a.analyzeNow(it()) }
        return detected
    }

    private fun MotionAnalyzer.analyzeNow(img: ImageProxy) {
        Thread.sleep(205) // 分析器每 200ms 处理一帧
        analyze(img)
    }

    @Test fun staticSceneNoMotion() = assertFalse(run(100, List(5) { { frame() } }))

    @Test fun globalLightChangeIgnored() =
        assertFalse(run(100, List(5) { { frame(brightness = 1.6f) } }))

    @Test fun lightsDimmedIgnored() =
        assertFalse(run(100, List(5) { { frame(brightness = 0.5f) } }))

    @Test fun shadowOnTextureAndWallIgnored() =
        assertFalse(run(100, List(5) { { frame(shadow = Box(200, 100, 440, 400), shadowFactor = 0.55f) } }))

    @Test fun lightSpotIgnored() =
        assertFalse(run(100, List(5) { { frame(shadow = Box(100, 50, 300, 250), shadowFactor = 1.4f) } }))

    @Test fun smallDarkObjectOnTextureDetected() {
        // 20x20 像素，约占画面 0.13%
        val frames = (0 until 5).map { k -> { frame(obj = Box(60 + k * 8, 200, 80 + k * 8, 220)) } }
        assertTrue(run(60, frames))
    }

    @Test fun smallColoredObjectOnWallDetected() {
        // 16x16 像素（约 0.08%）的红色物体出现在平坦白墙上
        val frames = (0 until 5).map { k ->
            { frame(obj = Box(400 + k * 8, 200, 416 + k * 8, 216), objY = 120, objU = 100, objV = 200) }
        }
        assertTrue(run(80, frames))
    }

    @Test fun objectInsideExcludedZoneIgnored() {
        // 图像顺时针旋转 90 度显示：图像左半边（x < 320）对应竖屏画面的上半部分，屏蔽竖屏上半部分
        val cols = Settings.ZONE_COLS
        val rows = Settings.ZONE_ROWS
        val mask = (0 until rows).joinToString("") { r -> (if (r < rows / 2) "1" else "0").repeat(cols) }
        val frames = (0 until 5).map { k -> { frame(obj = Box(60 + k * 8, 200, 100 + k * 8, 240)) } }
        assertFalse(run(60, frames, mask))
        assertTrue(run(60, frames, "0".repeat(cols * rows)))
    }

    @Test fun cameraShakeIgnored() {
        // 整幅画面平移 4~24 像素（相当于手机轻微晃动），不应判定为物体移动
        var detected = false
        val a = MotionAnalyzer { motion, _ -> if (motion) detected = true }
        a.areaThreshold = MotionAnalyzer.thresholdForSensitivity(100)
        repeat(20) { a.analyzeNow(frame()) }
        detected = false
        listOf(4, 8, 12, 16, 20, 24, 16, 8, 4, 0, 0, 0).forEach {
            detected = false
            a.analyzeNow(frame(shift = it))
            assertFalse("shift=$it", detected)
        }
    }

    @Test fun lowLightNoiseIgnored() {
        // 暗光（平均亮度约 25）下噪点更大，静止画面不应误触发
        var detected = false
        val a = MotionAnalyzer { motion, _ -> if (motion) detected = true }
        a.areaThreshold = MotionAnalyzer.thresholdForSensitivity(100)
        val dark = { noisyDark() }
        repeat(20) { a.analyzeNow(dark()) }
        detected = false
        repeat(8) { a.analyzeNow(dark()) }
        assertTrue(a.lowLight)
        assertFalse(detected)
    }

    /** 暗场景：亮度缩到 0.2 倍，叠加 ±10 的噪点 */
    private fun noisyDark(): ImageProxy {
        val y = ByteArray(w * h)
        for (i in 0 until w * h) y[i] = (sceneY[i] * 0.2f + rnd.nextInt(-10, 11)).toInt().coerceIn(0, 255).toByte()
        val u = ByteArray(w * h / 4) { 128.toByte() }
        val v = ByteArray(w * h / 4) { 128.toByte() }
        return FakeImage(w, h, listOf(Plane(y, w), Plane(u, w / 2), Plane(v, w / 2)))
    }

    @Test fun motionBoxCoversObject() {
        var box: FloatArray? = null
        val a = MotionAnalyzer { motion, _ -> }
        a.areaThreshold = MotionAnalyzer.thresholdForSensitivity(80)
        repeat(20) { a.analyzeNow(frame()) }
        for (k in 0 until 4) {
            a.analyzeNow(frame(obj = Box(60 + k * 8, 200, 100 + k * 8, 240)))
            a.lastBox?.let { box = it }
        }
        val b = box!!
        // 物体在 x 84~124、y 200~240（640x480），框应大致覆盖这块区域
        assertTrue("left=${b[0]}", b[0] in 0.08f..0.15f)
        assertTrue("right=${b[2]}", b[2] in 0.16f..0.22f)
        assertTrue("top=${b[1]}", b[1] in 0.38f..0.43f)
        assertTrue("bottom=${b[3]}", b[3] in 0.49f..0.53f)
    }

    @Test fun stoppedObjectStopsTriggering() {
        var lastMotion = false
        val a = MotionAnalyzer { motion, _ -> lastMotion = motion }
        a.areaThreshold = MotionAnalyzer.thresholdForSensitivity(80)
        repeat(20) { a.analyzeNow(frame()) }
        // 物体先移动 4 帧 → 触发
        for (k in 0 until 4) a.analyzeNow(frame(obj = Box(60 + k * 8, 200, 100 + k * 8, 240)))
        assertTrue(lastMotion)
        // 物体停在原地不动 3 帧 → 立即停止触发
        val stopped = Box(84, 200, 124, 240)
        repeat(3) { a.analyzeNow(frame(obj = stopped)) }
        assertFalse(lastMotion)
    }

    private class Plane(val data: ByteArray, val stride: Int) : ImageProxy.PlaneProxy {
        override fun getRowStride() = stride
        override fun getPixelStride() = 1
        override fun getBuffer(): ByteBuffer = ByteBuffer.wrap(data)
    }

    private class FakeImage(val w: Int, val h: Int, val planes: List<Plane>) : ImageProxy {
        override fun close() {}
        override fun getCropRect(): Rect = throw UnsupportedOperationException()
        override fun setCropRect(rect: Rect?) {}
        override fun getFormat() = 35
        override fun getHeight() = h
        override fun getWidth() = w
        override fun getPlanes(): Array<ImageProxy.PlaneProxy> = planes.toTypedArray()
        override fun getImageInfo(): ImageInfo = object : ImageInfo {
            override fun getTagBundle() = throw UnsupportedOperationException()
            override fun getTimestamp() = 0L
            override fun getRotationDegrees() = 90
            override fun getSensorToBufferTransformMatrix() = throw UnsupportedOperationException()
            override fun populateExifData(exifBuilder: androidx.camera.core.impl.utils.ExifData.Builder) {}
        }
        override fun getImage(): Image? = null
    }
}
