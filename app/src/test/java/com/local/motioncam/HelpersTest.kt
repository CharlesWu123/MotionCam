package com.local.motioncam

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HelpersTest {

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
