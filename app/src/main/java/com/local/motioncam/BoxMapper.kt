package com.local.motioncam

/** 分析图像（传感器方向）坐标与竖屏正向画面坐标之间的换算，坐标都是 0~1 */
object BoxMapper {

    /** 传感器图像坐标 → 顺时针旋转 rotation 度后的正向坐标 */
    fun toUpright(bx: Float, by: Float, rotation: Int): Pair<Float, Float> = when (rotation) {
        90 -> (1 - by) to bx
        180 -> (1 - bx) to (1 - by)
        270 -> by to (1 - bx)
        else -> bx to by
    }

    /** 把传感器坐标下的框（left, top, right, bottom）换算成正向画面坐标下的框 */
    fun uprightBox(box: FloatArray, rotation: Int): FloatArray {
        val a = toUpright(box[0], box[1], rotation)
        val b = toUpright(box[2], box[3], rotation)
        return floatArrayOf(
            minOf(a.first, b.first), minOf(a.second, b.second),
            maxOf(a.first, b.first), maxOf(a.second, b.second)
        )
    }

    /**
     * 分析图像中的运动框 → 录像画面（正向显示）中的框。
     * 分析画面和录像取自同一镜头、居中裁剪，只是宽高比可能不同（如分析 4:3、录像 16:9）。
     * 先把框旋转到正向，再按两者正向宽高比的居中裁剪关系换算，这样不依赖录像帧本身是否已被旋转。
     * 超出录像画面的部分会被截掉，完全在外面时返回 null。
     *
     * @param analysisAspect 分析图像宽/高（传感器方向，未旋转）
     * @param videoUprightAspect 录像正向显示时的宽/高
     */
    fun toVideo(box: FloatArray, rotation: Int, analysisAspect: Float, videoUprightAspect: Float): FloatArray? {
        val up = uprightBox(box, rotation)
        val a = if (rotation == 90 || rotation == 270) 1f / analysisAspect else analysisAspect
        var x0 = up[0]; var y0 = up[1]; var x1 = up[2]; var y1 = up[3]
        if (videoUprightAspect > a) {
            // 录像更宽：录像只覆盖分析画面中间 k 的高度
            val k = a / videoUprightAspect
            val off = (1 - k) / 2
            y0 = (y0 - off) / k; y1 = (y1 - off) / k
        } else if (videoUprightAspect < a) {
            val k = videoUprightAspect / a
            val off = (1 - k) / 2
            x0 = (x0 - off) / k; x1 = (x1 - off) / k
        }
        x0 = x0.coerceIn(0f, 1f); x1 = x1.coerceIn(0f, 1f)
        y0 = y0.coerceIn(0f, 1f); y1 = y1.coerceIn(0f, 1f)
        if (x1 - x0 <= 0f || y1 - y0 <= 0f) return null
        return floatArrayOf(x0, y0, x1, y1)
    }
}
