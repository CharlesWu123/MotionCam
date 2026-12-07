package com.local.motioncam

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import kotlin.math.abs
import kotlin.math.pow

/**
 * 抗光照变化的移动检测（背景建模 + 帧间运动过滤 + 纹理/色度比对 + 连通区域）：
 *
 * 1. 亮度图按块平均缩到 160x120，降噪；
 * 2. 与缓慢更新的背景模型比较，先按全局亮度比例做补偿（开关灯、自动曝光、云遮日）；
 * 3. 对相对背景变化的格子检查 3x3 邻域的明暗变化比例是否一致：
 *    一致说明背景纹理还在、只是变亮/变暗（阴影、光斑）→ 视为光照，忽略；不一致 → 候选前景；
 *    墙面等没有纹理的区域改用色度判断：阴影/光斑只改变明暗、不改变颜色；
 * 4. 结合上一帧做帧间差分（同样做全局亮度补偿）：
 *    只有"既不同于背景、又相对上一帧在动"的格子，或与正在动的格子连通的区域，才算真正移动的物体。
 *    已经停下的物体（如放下的东西、停住的人）不会一直触发录像，并会更快融入背景。
 * 5. 前景格子做 8 连通聚类，最大目标面积超过阈值、且连续 2 帧成立才判定为移动。
 *    按"单个目标面积"而不是"总变化面积"判断，所以画面里很小的物体也能触发。
 * 6. 用户在画面上框出的屏蔽区域不参与检测。
 */
private const val GRID_W = 160
private const val GRID_H = 120
private const val n = GRID_W * GRID_H

class MotionAnalyzer(
    private val listener: (motion: Boolean, objectRatio: Float) -> Unit
) : ImageAnalysis.Analyzer {

    /** 最小目标面积（占画面比例），由灵敏度换算，可在运行中修改 */
    @Volatile
    var areaThreshold: Float = thresholdForSensitivity(60)

    /** 屏蔽区域（竖屏显示坐标下的 ZONE_COLS x ZONE_ROWS 网格，'1' 为不检测） */
    @Volatile
    var zoneMask: String = ""

    /** 预览是否镜像（前置镜头），屏蔽区域按镜像后的画面换算 */
    @Volatile
    var mirror: Boolean = false

    /** 事件录像中提高分析频率（100ms 一帧），结束判断和尾部裁剪更准 */
    @Volatile
    var fastMode: Boolean = false

    /** 弱光模式：画面平均亮度低时提高差分阈值，避免传感器噪点误触发 */
    @Volatile
    var lowLight: Boolean = false
        private set

    /** 最近一帧检测画面的平均亮度（0~255） */
    @Volatile
    var meanLuma: Float = 0f
        private set

    /** 判定为移动时的回调（分析线程调用，帧仍然有效，可以继续用这一帧做目标识别） */
    var onMotionFrame: ((ImageProxy) -> Unit)? = null

    /**
     * 请求重新校准背景。变焦或切换镜头后画面整体改变，不重建背景会被当成"整个画面剧烈变化"。
     * 在分析线程上处理，避免和帧处理并发。
     */
    fun recalibrate() {
        recalibrateRequested = true
    }

    @Volatile
    private var recalibrateRequested = false

    /**
     * 最近一次移动目标的外接框，分析图像（传感器方向、未旋转）坐标 0~1：left, top, right, bottom；
     * 没有移动时为 null。换算到录像画面用 [BoxMapper]。
     */
    @Volatile
    var lastBox: FloatArray? = null
        private set

    /** 最近一帧的旋转角度和宽高比（宽/高，传感器方向），换算运动框用 */
    @Volatile
    var frameRotation: Int = 0
        private set
    @Volatile
    var frameAspect: Float = 4f / 3f
        private set

    private var baseDiff = BASE_DIFF
    private var frameDiffBase = FRAME_DIFF_BASE
    private val blobBox = IntArray(4)

    private val excluded = BooleanArray(n)
    private var maskKey = ""

    private val cur = FloatArray(n)
    private val curU = FloatArray(n)
    private val curV = FloatArray(n)
    private var prev: FloatArray? = null
    private var bg: FloatArray? = null
    private val bgU = FloatArray(n)
    private val bgV = FloatArray(n)
    private val fg = BooleanArray(n)
    /** 相对上一帧实际发生位移/变化的格子 */
    private val moving = BooleanArray(n)
    private val lightOnly = BooleanArray(n)
    private val visited = BooleanArray(n)
    private val queue = IntArray(n)
    private var rowBuf = ByteArray(0)

    private var lastAnalyzedAt = 0L
    private var warmupFrames = WARMUP_FRAMES
    private var hitStreak = 0

    override fun analyze(image: ImageProxy) {
        try {
            process(image)
        } finally {
            image.close()
        }
    }

    /** 分析一帧但不关闭 image，方便调用方继续使用同一帧（如局域网实时画面） */
    fun process(image: ImageProxy) {
        if (recalibrateRequested) {
            recalibrateRequested = false
            bg = null
            prev = null
            hitStreak = 0
            lastBox = null
            // 只用很短的热身，否则自动追焦频繁变焦时移动检测会被长期压住
            warmupFrames = RECALIBRATE_WARMUP_FRAMES
        }
        val now = System.currentTimeMillis()
        val interval = if (fastMode) FAST_INTERVAL_MS else FRAME_INTERVAL_MS
        if (now - lastAnalyzedAt < interval) return
        lastAnalyzedAt = now
        val rotation = image.imageInfo.rotationDegrees
        frameRotation = rotation
        if (image.height > 0) frameAspect = image.width.toFloat() / image.height
        updateMask(rotation)

        val w = image.width
        val h = image.height
        downsample(image.planes[0], w, h, cur)
        downsample(image.planes[1], w / 2, h / 2, curU)
        downsample(image.planes[2], w / 2, h / 2, curV)
        val model = bg
        if (model == null) {
            bg = cur.copyOf()
            prev = cur.copyOf()
            curU.copyInto(bgU)
            curV.copyInto(bgV)
            return
        }
        val largest = detect(model, prev!!)
        updateBackground(model)
        cur.copyInto(prev!!)

        if (warmupFrames > 0) {
            warmupFrames--
            lastBox = null
            listener(false, 0f)
            return
        }
        val ratio = largest.toFloat() / n
        hitStreak = if (ratio >= areaThreshold) hitStreak + 1 else 0
        val motion = hitStreak >= CONFIRM_FRAMES
        lastBox = if (motion) floatArrayOf(
            blobBox[0].toFloat() / GRID_W, blobBox[1].toFloat() / GRID_H,
            (blobBox[2] + 1).toFloat() / GRID_W, (blobBox[3] + 1).toFloat() / GRID_H
        ) else null
        // 先按当前帧记录触发和运动框（时间戳取自这一帧），再交给识别，避免识别耗时把框的时间往后推
        listener(motion, ratio)
        if (motion) onMotionFrame?.invoke(image)
    }

    /** 把竖屏坐标下的屏蔽网格换算到分析图像（传感器方向）的格子上 */
    private fun updateMask(rotation: Int) {
        val mask = zoneMask
        val key = "$rotation/$mirror/$mask"
        if (key == maskKey) return
        maskKey = key
        val cols = Settings.ZONE_COLS
        val rows = Settings.ZONE_ROWS
        val valid = mask.length == cols * rows
        for (gy in 0 until GRID_H) for (gx in 0 until GRID_W) {
            var (ux, uy) = BoxMapper.toUpright((gx + 0.5f) / GRID_W, (gy + 0.5f) / GRID_H, rotation)
            if (mirror) ux = 1 - ux
            val c = (ux * cols).toInt().coerceIn(0, cols - 1)
            val r = (uy * rows).toInt().coerceIn(0, rows - 1)
            excluded[gy * GRID_W + gx] = valid && mask[r * cols + c] == '1'
        }
    }

    /** 标记前景格子与帧间运动格子，返回包含真实运动的连通目标的最大格子数 */
    private fun detect(model: FloatArray, prevFrame: FloatArray): Int {
        // 画面整体平移（手持抖动）：先估计整体位移，位移明显时本帧按抖动处理，不判定为移动
        val shift = estimateShift(prevFrame)
        if (shift != null) {
            // 轻微抖动：跳过本帧检测，避免把边缘错位当成物体
            cur.copyInto(prevFrame)
            return 0
        }

        // 全局亮度补偿：分别计算相对背景、相对上一帧的亮度比例
        var sumCur = 0.0
        var sumBg = 0.0
        var sumPrev = 0.0
        for (i in 0 until n) {
            sumCur += cur[i]
            sumBg += model[i]
            sumPrev += prevFrame[i]
        }
        // 弱光：平均亮度低于 LOW_LIGHT_ON 进入，高于 LOW_LIGHT_OFF 退出（带回差，避免来回切换）
        val mean = (sumCur / n).toFloat()
        meanLuma = mean
        if (!lowLight && mean < LOW_LIGHT_ON) lowLight = true
        else if (lowLight && mean > LOW_LIGHT_OFF) lowLight = false
        val noise = if (lowLight) LOW_LIGHT_NOISE_SCALE else 1f
        baseDiff = BASE_DIFF * noise
        frameDiffBase = FRAME_DIFF_BASE * noise
        val gainBg = if (sumBg > 0) (sumCur / sumBg).toFloat().coerceIn(0.3f, 3f) else 1f
        val gainPrev = if (sumPrev > 0) (sumCur / sumPrev).toFloat().coerceIn(0.3f, 3f) else 1f

        var fgCount = 0
        for (y in 0 until GRID_H) for (x in 0 until GRID_W) {
            val i = y * GRID_W + x
            fg[i] = false
            moving[i] = false
            lightOnly[i] = false
            if (excluded[i]) continue

            val expectedBg = model[i] * gainBg
            val diffBg = abs(cur[i] - expectedBg)
            val thresholdBg = baseDiff + REL_DIFF * expectedBg
            if (diffBg <= thresholdBg) continue
            if (x == 0 || y == 0 || x == GRID_W - 1 || y == GRID_H - 1) continue

            if (isObject(model, i, x, y, gainBg)) {
                fg[i] = true
                fgCount++
                // 相对上一帧也发生明显变化，才算"正在动"（而非停留在画面里的静止残留物体）
                val expectedPrev = prevFrame[i] * gainPrev
                val diffPrev = abs(cur[i] - expectedPrev)
                val thresholdPrev = frameDiffBase + FRAME_DIFF_REL * expectedPrev
                if (diffPrev > thresholdPrev) {
                    moving[i] = true
                }
            } else {
                lightOnly[i] = true
            }
        }

        // 大半个画面同时变化：一般是镜头被晃动或光线剧变，直接重建背景
        if (fgCount > n * GLOBAL_CHANGE_RATIO) {
            cur.copyInto(model)
            curU.copyInto(bgU)
            curV.copyInto(bgV)
            fg.fill(false)
            moving.fill(false)
            warmupFrames = maxOf(warmupFrames, 3)
            hitStreak = 0
            return 0
        }
        return largestMovingBlob()
    }

    /**
     * 估计整帧平移：在 ±MAX_SHIFT 格范围内搜索和上一帧相关性最高的位移。
     * 找到明显非零的位移、且相关性比不位移时高很多，说明是镜头抖动（整幅画面一起平移），
     * 而不是画面里某个物体在动。用归一化互相关，不受整体明暗变化和噪点幅度影响。
     */
    private fun estimateShift(prevFrame: FloatArray): Pair<Int, Int>? {
        // 以每格与全帧均值的偏差计算，抵消整体明暗变化
        var sumCur = 0f
        var sumPrev = 0f
        for (i in 0 until n) { sumCur += cur[i]; sumPrev += prevFrame[i] }
        val meanCur = sumCur / n
        val meanPrev = sumPrev / n

        /** 当前帧与平移后的上一帧的相关系数，-1~1 */
        fun ncc(dx: Int, dy: Int, step: Int): Float {
            var sc = 0.0
            var sp = 0.0
            var scc = 0.0
            var spp = 0.0
            var scp = 0.0
            var count = 0
            var y = MAX_SHIFT
            while (y < GRID_H - MAX_SHIFT) {
                var x = MAX_SHIFT
                while (x < GRID_W - MAX_SHIFT) {
                    val c = (cur[y * GRID_W + x] - meanCur).toDouble()
                    val p = (prevFrame[(y + dy) * GRID_W + (x + dx)] - meanPrev).toDouble()
                    sc += c; sp += p
                    scc += c * c; spp += p * p; scp += c * p
                    count++
                    x += step
                }
                y += step
            }
            if (count == 0) return 0f
            val varC = scc - sc * sc / count
            val varP = spp - sp * sp / count
            if (varC <= 0.0 || varP <= 0.0) return 0f
            return (scp - sc * sp / count).div(kotlin.math.sqrt(varC * varP)).toFloat()
        }

        val samePos = ncc(0, 0, 2)
        var bestDx = 0
        var bestDy = 0
        var coarse = samePos
        for (dy in -MAX_SHIFT..MAX_SHIFT step 2) for (dx in -MAX_SHIFT..MAX_SHIFT step 2) {
            if (dx == 0 && dy == 0) continue
            val v = ncc(dx, dy, 2)
            if (v > coarse) {
                coarse = v
                bestDx = dx
                bestDy = dy
            }
        }
        if (bestDx == 0 && bestDy == 0) return null
        // 粗搜结果附近逐格细化
        var best = coarse
        for (dy in (bestDy - 2)..(bestDy + 2)) for (dx in (bestDx - 2)..(bestDx + 2)) {
            if (dx !in -MAX_SHIFT..MAX_SHIFT || dy !in -MAX_SHIFT..MAX_SHIFT) continue
            if (dx == 0 && dy == 0) continue
            val v = ncc(dx, dy, 1)
            if (v > best) {
                best = v
                bestDx = dx
                bestDy = dy
            }
        }
        // 相关性判定用"残差改善倍数"：抖动时对齐后的残差比不对齐小一个数量级，
        // 而画面里只是有物体在动时，整体相关性主要由没动的背景决定，对齐改善有限。
        val residualSame = 1f - samePos
        val residualBest = 1f - best
        val improved = residualSame / maxOf(1e-4f, residualBest)
        return if (best >= SHAKE_NCC && improved >= SHAKE_IMPROVE) bestDx to bestDy else null
    }

    /**
     * 判断一个亮度变化的格子是物体还是光照。
     * 光照（阴影、光斑、灯光）是乘性的：同一片区域里所有格子的亮度按同一比例变化，背景纹理保留；
     * 物体则把背景遮住，各格子的变化比例随背景纹理起伏，彼此不一致。
     */
    private fun isObject(model: FloatArray, i: Int, x: Int, y: Int, gain: Float): Boolean {
        val ratio = (cur[i] + 1f) / (model[i] * gain + 1f)
        // 明暗变化超出阴影/补光的合理范围，直接认为是物体
        if (ratio < MIN_LIGHT_RATIO || ratio > MAX_LIGHT_RATIO) return true

        var rMin = ratio
        var rMax = ratio
        var mb = 0f
        for (dy in -1..1) for (dx in -1..1) {
            val j = (y + dy) * GRID_W + (x + dx)
            mb += model[j]
            val expected = model[j] * gain
            // 只看同样发生了变化的邻居；没变的邻居在阴影边缘外侧，不参与比较
            if (abs(cur[j] - expected) <= baseDiff + REL_DIFF * expected) continue
            val r = (cur[j] + 1f) / (expected + 1f)
            if (r < rMin) rMin = r
            if (r > rMax) rMax = r
        }
        if (rMax / rMin > GAIN_SPREAD) return true

        mb /= 9f
        var vb = 0f
        for (dy in -1..1) for (dx in -1..1) {
            val b = model[(y + dy) * GRID_W + (x + dx)] - mb
            vb += b * b
        }
        // 背景有纹理且整体按同一比例变化：纹理还在，是光照
        if (vb >= FLAT_VAR) return false
        // 平坦区域（墙面、地面）分不出纹理，改用色度：光照按比例改变色度幅度，颜色不变
        val du = abs((curU[i] - 128f) - (bgU[i] - 128f) * ratio)
        val dv = abs((curV[i] - 128f) - (bgV[i] - 128f) * ratio)
        return du > CHROMA_DIFF || dv > CHROMA_DIFF
    }

    /**
     * 8 连通聚类：只统计真正包含帧间运动（moving 格子数足够）的目标。
     * 已经停下来的物体没有帧间变化（movingCount == 0），会被直接忽略。
     */
    private fun largestMovingBlob(): Int {
        visited.fill(false)
        var best = 0
        for (start in 0 until n) {
            if (!fg[start] || visited[start]) continue
            var head = 0
            var tail = 0
            var movingCount = 0
            var bx0 = GRID_W; var by0 = GRID_H; var bx1 = -1; var by1 = -1
            queue[tail++] = start
            visited[start] = true
            while (head < tail) {
                val i = queue[head++]
                if (moving[i]) movingCount++
                val x = i % GRID_W
                val y = i / GRID_W
                if (x < bx0) bx0 = x
                if (x > bx1) bx1 = x
                if (y < by0) by0 = y
                if (y > by1) by1 = y
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx < 0 || ny < 0 || nx >= GRID_W || ny >= GRID_H) continue
                    val j = ny * GRID_W + nx
                    if (fg[j] && !visited[j]) {
                        visited[j] = true
                        queue[tail++] = j
                    }
                }
            }
            // 目标必须有一定比例的边缘/像素正在动，才算移动物体
            val minMoving = maxOf(MIN_MOVING_CELLS, (tail * MIN_MOVING_RATIO).toInt())
            if (movingCount >= minMoving && tail > best) {
                best = tail
                blobBox[0] = bx0; blobBox[1] = by0; blobBox[2] = bx1; blobBox[3] = by1
            }
        }
        return best
    }

    /**
     * 背景更新：
     * - 静止区域正常跟随；
     * - 光照变化区域快速跟随；
     * - 正在移动的前景极慢跟随（避免把慢速移动的人吃进背景）；
     * - 已经停下的前景（fg=true 但 moving=false）中速跟随，几秒内自然融入背景，不长期残留。
     */
    private fun updateBackground(model: FloatArray) {
        for (i in 0 until n) {
            val a = when {
                fg[i] && moving[i] -> ALPHA_MOVING_FG
                fg[i] -> ALPHA_STATIC_FG
                lightOnly[i] -> ALPHA_LIGHT
                else -> ALPHA_STATIC
            }
            model[i] += (cur[i] - model[i]) * a
            bgU[i] += (curU[i] - bgU[i]) * a
            bgV[i] += (curV[i] - bgV[i]) * a
        }
    }

    /** 把一个 YUV 平面按块求平均，缩到 GRID_W x GRID_H */
    private fun downsample(plane: ImageProxy.PlaneProxy, w: Int, h: Int, out: FloatArray) {
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val bw = maxOf(1, w / GRID_W)
        val bh = maxOf(1, h / GRID_H)
        if (rowBuf.size < rowStride) rowBuf = ByteArray(rowStride)
        out.fill(0f)
        for (gy in 0 until GRID_H) {
            for (row in 0 until bh) {
                val y = minOf(gy * bh + row, h - 1)
                buffer.position(y * rowStride)
                val len = minOf(rowStride, buffer.remaining())
                buffer.get(rowBuf, 0, len)
                for (gx in 0 until GRID_W) {
                    var sum = 0
                    val x0 = gx * bw
                    for (col in 0 until bw) {
                        val idx = minOf(minOf(x0 + col, w - 1) * pixelStride, len - 1)
                        sum += rowBuf[idx].toInt() and 0xFF
                    }
                    out[gy * GRID_W + gx] += sum.toFloat()
                }
            }
        }
        buffer.rewind()
        val counts = (bw * bh).toFloat()
        for (i in 0 until n) out[i] /= counts
    }

    companion object {
        private const val FRAME_INTERVAL_MS = 200L
        private const val FAST_INTERVAL_MS = 100L

        private const val BASE_DIFF = 10f
        private const val REL_DIFF = 0.10f
        private const val FRAME_DIFF_BASE = 8f
        private const val FRAME_DIFF_REL = 0.08f
        /** 弱光判定（平均亮度 0~255）与噪点阈值放大倍数 */
        private const val LOW_LIGHT_ON = 40f
        private const val LOW_LIGHT_OFF = 50f
        private const val LOW_LIGHT_NOISE_SCALE = 1.8f
        private const val MIN_MOVING_CELLS = 2
        private const val MIN_MOVING_RATIO = 0.05f

        private const val FLAT_VAR = 9f * 16f          // 3x3 邻域标准差 < 4 视为平坦
        private const val CHROMA_DIFF = 6f
        private const val MIN_LIGHT_RATIO = 0.3f
        private const val MAX_LIGHT_RATIO = 2.5f
        private const val GAIN_SPREAD = 1.35f
        /** 抖动搜索范围（格），1 格约等于原图 4 像素 */
        private const val MAX_SHIFT = 8
        /** 位移后两帧相关性达到该值才可能是抖动 */
        private const val SHAKE_NCC = 0.85f
        /** 且对齐后残差至少缩小到原来的 1/4 才认为是抖动 */
        private const val SHAKE_IMPROVE = 4f
        private const val GLOBAL_CHANGE_RATIO = 0.5f

        private const val ALPHA_STATIC = 0.05f
        private const val ALPHA_LIGHT = 0.25f
        private const val ALPHA_STATIC_FG = 0.04f
        private const val ALPHA_MOVING_FG = 0.003f

        private const val WARMUP_FRAMES = 10
        /** 变焦/换镜头后重建背景时只热身几帧，太长会压住移动检测 */
        private const val RECALIBRATE_WARMUP_FRAMES = 2
        private const val CONFIRM_FRAMES = 2

        /** 灵敏度 1~100 → 最小目标面积：1% ~ 0.02%（160x120 网格中约 192 ~ 4 格），按指数插值 */
        fun thresholdForSensitivity(sensitivity: Int): Float {
            val s = sensitivity.coerceIn(1, 100)
            return 0.01f * 0.02f.pow((s - 1) / 99f)
        }
    }
}
