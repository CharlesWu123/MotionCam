package com.local.motioncam

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HelpersTest {

    @Test fun letterboxKeepsAspectAndCenters() {
        // 横图 4:3 → 宽 320、高 240，上下各留 40 像素灰边
        val landscape = Letterbox.fit(640, 480, 320)
        assertEquals(320, landscape.width)
        assertEquals(240, landscape.height)
        assertEquals(0, landscape.left)
        assertEquals(40, landscape.top)

        // 竖图 3:4 → 宽 240、高 320，左右各留 40 像素灰边
        val portrait = Letterbox.fit(480, 640, 320)
        assertEquals(240, portrait.width)
        assertEquals(320, portrait.height)
        assertEquals(40, portrait.left)
        assertEquals(0, portrait.top)
    }

    @Test fun keepWholeSegmentWhenNoEnd() {
        // 停止监控时 endAt 曾为 0，旧算法 (Long.MAX_VALUE - from) * 1000 溢出成负数，合成出空白录像
        assertEquals(Long.MAX_VALUE, EventRecorder.keepUs(0L, 0L, 1_000L))
        assertEquals(Long.MAX_VALUE, EventRecorder.keepUs(3_000L, 0L, 1_000L))
    }

    @Test fun keepTrimsTailAndKeepsMinimum() {
        // 段从 10_000 开始，事件从段内 2_000 ms 起，结束于 15_000 → 保留 3 秒
        assertEquals(3_000_000L, EventRecorder.keepUs(2_000L, 15_000L, 10_000L))
        // 结束点早于起点时至少保留 1 秒
        assertEquals(1_000_000L, EventRecorder.keepUs(2_000L, 10_500L, 10_000L))
    }

    @Test fun cropRectCentersOnMotionBox() {
        // 640x480 不旋转：运动框在画面中间，裁剪区是包住它的正方形，中心不变
        val c = ObjectDetector.cropRect(640, 480, 0, floatArrayOf(0.4f, 0.4f, 0.5f, 0.5f))
        assertEquals((0.45f).toDouble(), ((c[0] + c[2]) / 2).toDouble(), 1e-4)
        assertEquals((0.45f).toDouble(), ((c[1] + c[3]) / 2).toDouble(), 1e-4)
        // 正方形（按像素算）：宽高比例等于 640/480
        assertEquals(((c[2] - c[0]) * 640).toDouble(), ((c[3] - c[1]) * 480).toDouble(), 1e-3)
        // 运动框完全落在裁剪区里
        org.junit.Assert.assertTrue(c[0] <= 0.4f && c[1] <= 0.4f && c[2] >= 0.5f && c[3] >= 0.5f)
    }

    @Test fun cropRectFollowsRotation() {
        // 传感器 480x640 转 90 度后是横向 640x480；传感器坐标 (0.5, 0.2) 的正向坐标是 (0.8, 0.5)
        val c = ObjectDetector.cropRect(480, 640, 90, floatArrayOf(0.45f, 0.15f, 0.55f, 0.25f))
        assertEquals((0.8f).toDouble(), ((c[0] + c[2]) / 2).toDouble(), 1e-4)
        assertEquals((0.5f).toDouble(), ((c[1] + c[3]) / 2).toDouble(), 1e-4)
    }

    @Test fun cropRectStaysInsideFrame() {
        val c = ObjectDetector.cropRect(640, 480, 0, floatArrayOf(0f, 0f, 0.05f, 0.05f))
        org.junit.Assert.assertTrue(c[0] >= 0f && c[1] >= 0f)
        org.junit.Assert.assertTrue(c[2] <= 1f && c[3] <= 1f)
        // 贴边时裁剪区仍是最小尺寸，不会被压小
        // 边长 = 短边 480 × 0.35 = 168 像素
        assertEquals(0.35, (c[3] - c[1]).toDouble(), 1e-4)
        assertEquals((168.0 / 640), (c[2] - c[0]).toDouble(), 1e-4)
    }

    @Test fun pinLockoutGrowsAndCaps() {
        assertEquals(0L, Settings.pinLockoutMs(0))
        assertEquals(0L, Settings.pinLockoutMs(4))
        assertEquals(30_000L, Settings.pinLockoutMs(5))
        assertEquals(60_000L, Settings.pinLockoutMs(6))
        assertEquals(120_000L, Settings.pinLockoutMs(7))
        assertEquals(3_600_000L, Settings.pinLockoutMs(50))
    }

    @Test fun uprightRotation90() {
        // 传感器图像左上角，顺时针转 90 度后在右上角
        val (x, y) = BoxMapper.toUpright(0f, 0f, 90)
        assertEquals(1f, x, 1e-6f)
        assertEquals(0f, y, 1e-6f)
    }

    @Test fun boxSameAspectOnlyRotates() {
        val box = floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f)
        // 分析 4:3（传感器方向），录像正向 3:4，宽高比一致，只需旋转
        val v = BoxMapper.toVideo(box, 90, 4f / 3f, 3f / 4f)!!
        assertArrayEquals(floatArrayOf(0.6f, 0.1f, 0.8f, 0.3f), v, 1e-5f)
    }

    @Test fun boxCroppedToNarrowerVideo() {
        // 正向分析画面 3:4，录像正向 9:16（更窄），左右被裁，中间 0.75 宽度可见
        val box = floatArrayOf(0.4f, 0.4f, 0.6f, 0.6f)
        val v = BoxMapper.toVideo(box, 0, 3f / 4f, 9f / 16f)!!
        assertEquals(0.5f - 0.1f / 0.75f, v[0], 1e-5f)
        assertEquals(0.4f, v[1], 1e-5f)
        assertEquals(0.5f + 0.1f / 0.75f, v[2], 1e-5f)
        assertEquals(0.6f, v[3], 1e-5f)
    }

    @Test fun boxOutsideVideoIsNull() {
        // 目标在被裁掉的最左侧
        assertNull(BoxMapper.toVideo(floatArrayOf(0f, 0.4f, 0.05f, 0.6f), 0, 3f / 4f, 9f / 16f))
    }
}
