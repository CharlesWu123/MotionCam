package com.local.motioncam

import android.content.Context
import androidx.camera.core.ImageProxy
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * 本地目标检测：EfficientDet-Lite0（COCO 90 类），模型和标签都在 APK 的 assets 里，
 * 完全离线运行，不联网、不上报任何数据。
 *
 * 只关心"人 / 猫 / 狗"三类，用来判断这次移动该不该录像。
 */
class ObjectDetector private constructor(
    private val interpreter: Interpreter,
    private val labels: List<String>,
    private val size: Int,
    private val uint8Input: Boolean,
    private val maxDetections: Int,
    private val outputs: Outputs,
    /** 模型输入输出的类型和形状，写进运行日志，出问题时一眼能看出模型有没有按预期加载 */
    val info: String,
) : Closeable {

    /** 一次识别结果：label 为 coco 标签名，score 为置信度 */
    class Hit(val label: String, val score: Float)

    private class Outputs(val boxes: Int, val classes: Int, val scores: Int, val count: Int)

    private val input: ByteBuffer =
        if (uint8Input) ByteBuffer.allocateDirect(size * size * 3).order(ByteOrder.nativeOrder())
        else ByteBuffer.allocateDirect(size * size * 3 * 4).order(ByteOrder.nativeOrder())

    private val boxes = Array(1) { Array(maxDetections) { FloatArray(4) } }
    private val classes = Array(1) { FloatArray(maxDetections) }
    private val scores = Array(1) { FloatArray(maxDetections) }
    private val count = FloatArray(1)

    /** 类别和得分两个输出张量是否与导出顺序相反（见 [resolveByValue]） */
    private var swapped = false
    private var resolved = false

    /**
     * 用真实输出校正"类别/得分"两个张量的顺序：类别是整数（0~89），得分是 0~1 的小数。
     * 画面里没有目标时两者都是 0，分不出来，就保持导出顺序，等有目标再判断。
     */
    private fun resolveByValue(classTensor: FloatArray, scoreTensor: FloatArray) {
        val maxClass = classTensor.maxOrNull() ?: 0f
        val maxScore = scoreTensor.maxOrNull() ?: 0f
        when {
            maxClass > 1f && maxScore <= 1f -> { swapped = false; resolved = true }
            maxScore > 1f && maxClass <= 1f -> { swapped = true; resolved = true }
        }
    }

    /**
     * 对一帧做检测，返回得分不低于 [threshold] 的人/猫/狗，按得分从高到低。
     * [crop] 非空时只识别正向画面里这个归一化范围（u0, v0, u1, v1）；平时都传运动区域，目标在模型输入里才够大。
     * 只在分析线程调用（解释器非线程安全）。
     */
    @Synchronized
    fun detect(image: ImageProxy, threshold: Float, crop: FloatArray? = null): List<Hit> {
        fillInput(image, crop)
        val map = HashMap<Int, Any>()
        map[outputs.boxes] = boxes
        map[outputs.classes] = classes
        map[outputs.scores] = scores
        if (outputs.count >= 0) map[outputs.count] = count
        interpreter.runForMultipleInputsOutputs(arrayOf(input), map)

        if (!resolved) resolveByValue(classes[0], scores[0])
        val classValues = if (swapped) scores[0] else classes[0]
        val scoreValues = if (swapped) classes[0] else scores[0]

        val found = ArrayList<Hit>()
        val total = if (outputs.count >= 0) count[0].toInt().coerceIn(0, maxDetections) else maxDetections
        for (i in 0 until total) {
            val score = scoreValues[i]
            if (score < threshold) continue
            val name = labels.getOrNull(classValues[i].toInt()) ?: continue
            if (name !in TARGETS) continue
            found.add(Hit(name, score))
        }
        return found.sortedByDescending { it.score }
    }

    /** YUV_420_888 → 等比缩放 + 灰边 + RGB，直接写进模型输入缓冲，不经过 Bitmap */
    private fun fillInput(image: ImageProxy, crop: FloatArray?) {
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val sw = image.width
        val sh = image.height
        val rotation = image.imageInfo.rotationDegrees
        // 转 90/270 度后宽高互换
        val uprightW = if (rotation == 90 || rotation == 270) sh else sw
        val uprightH = if (rotation == 90 || rotation == 270) sw else sh
        val u0 = crop?.getOrNull(0) ?: 0f
        val v0 = crop?.getOrNull(1) ?: 0f
        val u1 = crop?.getOrNull(2) ?: 1f
        val v1 = crop?.getOrNull(3) ?: 1f
        val fit = Letterbox.fit(
            ((u1 - u0) * uprightW).toInt().coerceIn(1, uprightW),
            ((v1 - v0) * uprightH).toInt().coerceIn(1, uprightH),
            size,
        )
        val pad = Letterbox.PAD

        input.rewind()
        for (oy in 0 until size) {
            val cy = oy - fit.top
            val insideRow = cy in 0 until fit.height
            val uy = if (insideRow) v0 + (cy + 0.5f) / fit.height * (v1 - v0) else 0f
            for (ox in 0 until size) {
                val cx = ox - fit.left
                var r = pad
                var g = pad
                var b = pad
                if (insideRow && cx in 0 until fit.width) {
                    val ux = u0 + (cx + 0.5f) / fit.width * (u1 - u0)
                    // 正向坐标 → 传感器图像坐标（和 BoxMapper.toUpright 相反）
                    val bx: Float
                    val by: Float
                    when (rotation) {
                        90 -> { bx = uy; by = 1 - ux }
                        180 -> { bx = 1 - ux; by = 1 - uy }
                        270 -> { bx = 1 - uy; by = ux }
                        else -> { bx = ux; by = uy }
                    }
                    val sx = (bx * sw).toInt().coerceIn(0, sw - 1)
                    val sy = (by * sh).toInt().coerceIn(0, sh - 1)
                    val yVal = sample(yBuf, yPlane.rowStride, yPlane.pixelStride, sx, sy)
                    val uVal = sample(uBuf, uPlane.rowStride, uPlane.pixelStride, sx / 2, sy / 2) - 128
                    val vVal = sample(vBuf, vPlane.rowStride, vPlane.pixelStride, sx / 2, sy / 2) - 128
                    val yScaled = (yVal - 16).coerceAtLeast(0) * 1.164f
                    r = (yScaled + 1.596f * vVal).toInt()
                    g = (yScaled - 0.392f * uVal - 0.813f * vVal).toInt()
                    b = (yScaled + 2.017f * uVal).toInt()
                }
                put(r)
                put(g)
                put(b)
            }
        }
        input.rewind()
    }

    private fun put(value: Int) {
        val v = value.coerceIn(0, 255).toFloat()
        if (uint8Input) input.put(v.toInt().toByte()) else input.putFloat((v - 127.5f) / 127.5f)
    }

    private fun sample(buf: ByteBuffer, rowStride: Int, pixelStride: Int, x: Int, y: Int): Int {
        val i = y * rowStride + x * pixelStride
        return if (i in 0 until buf.capacity()) buf.get(i).toInt() and 0xFF else 0
    }

    // 和 detect 用同一把锁：识别跑一半时释放解释器会直接崩溃
    @Synchronized
    override fun close() {
        try { interpreter.close() } catch (_: Exception) {}
    }

    companion object {
        const val MODEL = "efficientdet_lite0.tflite"
        const val LABELS = "coco_labels.txt"
        /** 只关心这几类：人、猫、狗 */
        val TARGETS = listOf("person", "cat", "dog")

        /** 裁剪区域边长：运动框长边的倍数 */
        private const val CROP_MARGIN = 2.2f
        /** 裁剪区域最小边长：整幅画面短边的比例，太小只剩一块纹理，模型反而认不出 */
        private const val MIN_CROP = 0.35f

        /**
         * 把运动框（传感器坐标 0~1 的 left, top, right, bottom）扩成一个正方形区域，
         * 返回正向画面的归一化范围 (u0, v0, u1, v1)。整幅画面送进 320 像素的模型时，
         * 远处的宠物只有一二十像素；只送这块区域，目标能放大好几倍。
         */
        fun cropRect(image: ImageProxy, box: FloatArray): FloatArray =
            cropRect(image.width, image.height, image.imageInfo.rotationDegrees, box)

        /** 同上，参数拆开方便单元测试 */
        internal fun cropRect(width: Int, height: Int, rotation: Int, box: FloatArray): FloatArray {
            val sw = width.toFloat()
            val sh = height.toFloat()
            val short = minOf(sw, sh)
            val bw = (box[2] - box[0]) * sw
            val bh = (box[3] - box[1]) * sh
            val side = (maxOf(bw, bh) * CROP_MARGIN).coerceIn(short * MIN_CROP, short)
            val x0 = ((box[0] + box[2]) / 2 * sw - side / 2).coerceIn(0f, sw - side)
            val y0 = ((box[1] + box[3]) / 2 * sh - side / 2).coerceIn(0f, sh - side)
            val a = BoxMapper.toUpright(x0 / sw, y0 / sh, rotation)
            val b = BoxMapper.toUpright((x0 + side) / sw, (y0 + side) / sh, rotation)
            return floatArrayOf(minOf(a.first, b.first), minOf(a.second, b.second), maxOf(a.first, b.first), maxOf(a.second, b.second))
        }

        /** 创建失败（模型损坏、设备不支持等）时抛异常，由调用方退回纯移动检测 */
        fun open(context: Context): ObjectDetector {
            val labels = context.assets.open(LABELS).bufferedReader().use { r ->
                r.readLines().map { it.trim() }.filter { it.isNotEmpty() }
            }
            val model = loadModel(context)
            val options = Interpreter.Options().apply {
                setNumThreads(2)
                try { setUseXNNPACK(true) } catch (_: Throwable) {}
            }
            val interpreter = Interpreter(model, options)

            var size = 320
            var maxDet = 25
            var boxIdx = -1
            var countIdx = -1
            val flat = ArrayList<Int>()
            for (i in 0 until interpreter.outputTensorCount) {
                val shape = interpreter.getOutputTensor(i).shape()
                val elements = shape.fold(1) { a, b -> a * b }
                when {
                    shape.size == 3 && shape[2] == 4 -> { boxIdx = i; maxDet = shape[1] }
                    elements == 1 -> countIdx = i
                    else -> flat.add(i)
                }
            }
            interpreter.getInputTensor(0).shape().getOrNull(1)?.takeIf { it > 0 }?.let { size = it }
            require(boxIdx >= 0 && flat.size >= 2) { "模型输出格式不支持" }

            val inputTensor = interpreter.getInputTensor(0)
            val info = buildString {
                append("输入 ").append(inputTensor.dataType().name).append(' ')
                append(inputTensor.shape().joinToString("x")).append("；输出 ")
                for (i in 0 until interpreter.outputTensorCount) {
                    val t = interpreter.getOutputTensor(i)
                    if (i > 0) append("，")
                    append(i).append(':').append(t.dataType().name)
                    append(t.shape().joinToString(",", "[", "]"))
                }
            }

            return ObjectDetector(
                interpreter = interpreter,
                labels = labels,
                size = size,
                uint8Input = interpreter.getInputTensor(0).dataType() == DataType.UINT8,
                maxDetections = maxDet,
                // 导出顺序：位置 / 类别 / 得分 / 数量
                outputs = Outputs(boxIdx, flat[0], flat[1], countIdx),
                info = info,
            )
        }

        private fun loadModel(context: Context): MappedByteBuffer =
            try {
                context.assets.openFd(MODEL).use { fd ->
                    FileInputStream(fd.fileDescriptor).channel.use { ch ->
                        ch.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                    }
                }
            } catch (_: Exception) {
                // 个别机型把 assets 压缩过，复制到私有目录再映射
                val out = File(context.filesDir, MODEL)
                if (!out.exists() || out.length() == 0L) {
                    context.assets.open(MODEL).use { i -> out.outputStream().use { o -> i.copyTo(o) } }
                }
                FileInputStream(out).channel.use { ch ->
                    ch.map(FileChannel.MapMode.READ_ONLY, 0, out.length())
                }
            }
    }
}
