package com.local.motioncam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.Executors

/**
 * 录像调度（全部在主线程调用）：
 * - 开启预录时，布防期间一直在缓存目录循环录 SEGMENT_MS 长的分段，只保留上一段；
 * - 检测到移动时，当前分段直接转为事件录像，移动停止后等几秒（期间再动就接着录同一段），
 *   确认结束了才停止并保存到回放，片段尾部裁到移动停止后 POST_MOTION_MS；
 * - 即使持续有移动，每满 MAX_EVENT_CLIP_MS 也会自动切段并把已录好的部分立刻保存到回放，
 *   无需等到手动停止监控就能在回放里看到；
 * - 事件结束后把"上一段的末尾 + 当前段"无损拼接成一个片段，开头正好包含移动前 N 秒。
 */
class EventRecorder(
    private val context: Context,
    private val settings: Settings,
    private val callback: Callback,
) {
    interface Callback {
        fun onRecordingChanged()
        fun onEventStarted()
        fun onClipSaved(file: File)
        /** 录像好几秒没有写入任何画面（相机到编码器的画面断了），需要重新连接相机 */
        fun onRecorderStalled()
        /** 保存的录像画面几乎全黑，而检测画面是亮的：录像画面通路有问题 */
        fun onBlackClip(file: File)
    }

    /**
     * 预录素材：上一段的文件，连同它自己的运动框和启动延迟。
     * 放在 Segment 上而不是全局字段，避免后台合成时被下一次事件改动（原来的写法有竞态，
     * 会导致片段开头的运动框丢失或错位）。
     */
    private class Preroll(
        val file: File,
        val marks: List<ClipMeta.Mark> = emptyList(),
        val latencyMs: Long = 0L,
    )

    private inner class Segment(val file: File, val event: Boolean) {
        val startedAt = SystemClock.elapsedRealtime()
        val wallStart = System.currentTimeMillis()
        var recording: Recording? = null
        var isEvent = event
        var eventAt = if (event) startedAt else 0L
        /** 事件开始时刻距本段开头的毫秒数 */
        var motionOffsetMs = 0L
        /** 事件可用的上一段（预录素材） */
        var previous: Preroll? = null
        /** 事件结束时刻（移动停止 + 保留时长），用于把片段尾部精确裁掉 */
        var endAt = 0L
        /** 运动框记录：t 为距本段开头的毫秒数 */
        val marks = ArrayList<ClipMeta.Mark>()
        var rotation = 0
        var aspect = 4f / 3f
        /** 最近一次录像时长有增长的时刻，用来发现"在录但没有画面写入" */
        var lastProgressAt = startedAt
        var recordedNs = 0L
        /**
         * 从调用 start() 到真正写入第一帧的延迟（毫秒）。运动框按墙钟记录，
         * 换算到录像时间轴时必须减掉，否则整段框都会比画面偏晚。
         */
        var startLatencyMs = -1L
        /** 事件期间检测画面的最高平均亮度，用来判断录像是否异常全黑 */
        var sceneLuma = 0f
        /** 本段内最后一次确认移动的时刻（距段开头的毫秒数），用于日志判断片段是不是被提前截断 */
        var lastMotionMs = 0L
    }

    var capture: VideoCapture<Recorder>? = null
    var videoBitRate: Int = settings.videoBitRate
    /** 当前检测画面的平均亮度（0~255） */
    var sceneLuma: () -> Float = { 0f }
    private var lastStallAt = 0L

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var current: Segment? = null
    private var previousPreroll: Preroll? = null
    private var lastMotionAt = 0L
    private var active = false
    /** 正在等待上一段 Finalize 完成后自动开启的新段类型（避免 CameraX Recorder 报"已有录制未结束"） */
    private var pendingStartEvent: Boolean? = null
    /**
     * 有一段录像正在收尾（已调用 stop，还没收到 Finalize）。
     * 这期间绝对不能再 start，否则 CameraX 的 Recorder 还在忙，新录制会失败甚至抛异常。
     */
    private var awaitingFinalize = false
    /** 正在等收尾的那一段：晚到的其他段 Finalize 不能当作它 */
    private var awaitingSeg: Segment? = null
    /** 进入等待收尾的时刻，超过 FINALIZE_TIMEOUT_MS 还没收到 Finalize 就放弃等待，否则会一直卡住不再录像 */
    private var awaitingSince = 0L

    val recording get() = current != null
    val inEvent get() = current?.isEvent == true

    private val preRollMs get() = settings.preRollSec * 1000L

    /** 有移动的帧到来 */
    fun onMotion() {
        if (!active) return
        lastMotionAt = SystemClock.elapsedRealtime()
        current?.let {
            it.sceneLuma = maxOf(it.sceneLuma, sceneLuma())
            it.lastMotionMs = maxOf(it.lastMotionMs, lastMotionAt - it.startedAt)
        }
        val c = current
        if (c == null) {
            if (awaitingFinalize) {
                // 上一段正在收尾：等它释放 Recorder 后直接开一个事件段
                pendingStartEvent = true
            } else {
                val started = start(event = true)
                if (started != null) {
                    started.previous = takePreroll()
                    callback.onEventStarted()
                }
            }
        } else if (!c.isEvent) {
            c.isEvent = true
            c.eventAt = lastMotionAt
            c.motionOffsetMs = lastMotionAt - c.startedAt
            c.previous = takePreroll()
            callback.onEventStarted()
            callback.onRecordingChanged()
        }
    }

    /** 记录当前段的运动框（分析图像坐标），最多每 MARK_INTERVAL_MS 记一次；预录段也记，拼接后整段都有框 */
    fun onMotionBox(box: FloatArray, rotation: Int, aspect: Float) {
        val c = current ?: return
        val t = SystemClock.elapsedRealtime() - c.startedAt
        val last = c.marks.lastOrNull()
        if (last != null && t - last.t < MARK_INTERVAL_MS) return
        if (c.marks.size >= MAX_MARKS) return
        c.rotation = rotation
        c.aspect = aspect
        c.marks.add(ClipMeta.Mark(t, box.copyOf()))
    }

    /** 每秒调用一次 */
    fun tick() {
        if (!active) return
        val now = SystemClock.elapsedRealtime()
        if (awaitingFinalize) {
            if (now - awaitingSince <= FINALIZE_TIMEOUT_MS) return
            // Finalize 丢了（相机异常等）：放弃等待，否则之后永远不再开新段
            awaitingFinalize = false
            awaitingSeg = null
            pendingStartEvent = null
            RunLog.add(context, RunLog.Kind.RECORD, "等待录像收尾超过 ${FINALIZE_TIMEOUT_MS / 1000} 秒，重新开始")
        }
        val c = current
        if (c != null && now - c.lastProgressAt > STALL_MS && now - lastStallAt > STALL_RETRY_MS) {
            lastStallAt = now
            RunLog.add(context, RunLog.Kind.RECORD,
                "录像 ${STALL_MS / 1000} 秒没有写入画面（已录 ${c.recordedNs / 1_000_000} ms），重新连接相机")
            callback.onRecorderStalled()
            return
        }
        when {
            c == null -> if (preRollMs > 0) start(event = false)
            !c.isEvent -> if (now - c.startedAt >= SEGMENT_MS) {
                rollover(c, nextIsEvent = false)
            }
            // 移动停止后多等 MERGE_GAP_MS：这期间又动起来就接着录进同一段，回放里不会碎成很多段；
            // 保存时尾部仍裁到"移动停止 + POST_MOTION_MS"，不会多出一段静止画面
            now - lastMotionAt > POST_MOTION_MS + MERGE_GAP_MS && now - c.eventAt > MIN_EVENT_MS -> {
                // 续录段（60 秒切段后接着录的那段）里一次移动都没有：不留一段静止画面
                c.endAt = if (lastMotionAt <= c.startedAt) -1L else lastMotionAt + POST_MOTION_MS
                // 移动已结束：立刻结束本段并落盘保存；若开了预录，收尾后继续录预录段
                if (preRollMs > 0) {
                    rollover(c, nextIsEvent = false)
                } else {
                    // 没开预录：等 Finalize 释放 Recorder 后再按需开新段，不能直接 stop 后就 start
                    pendingStartEvent = null
                    awaitingFinalize = true
                    awaitingSeg = c
                    awaitingSince = SystemClock.elapsedRealtime()
                    stop(c)
                }
            }
            now - c.eventAt >= MAX_CLIP_MS -> {
                // 持续移动：每满 MAX_CLIP_MS 切段保存，监控中也能立刻在回放看到
                rollover(c, nextIsEvent = true)
            }
        }
    }

    fun arm() {
        active = true
        tick()
    }

    /** 停止监控：事件段照常保存（尾部同样裁到移动停止后 POST_MOTION_MS），预录段丢弃 */
    fun disarm() {
        active = false
        pendingStartEvent = null
        current?.let {
            if (it.isEvent && it.endAt == 0L) {
                it.endAt = minOf(SystemClock.elapsedRealtime(), lastMotionAt + POST_MOTION_MS)
            }
            // stop 之后 Recorder 还没释放，等 Finalize 再开新段；否则紧接着 arm() 会撞上"正在录制"
            awaitingFinalize = true
            awaitingSeg = it
            awaitingSince = SystemClock.elapsedRealtime()
            stop(it)
        }
        previousPreroll?.file?.delete()
        previousPreroll = null
    }

    /**
     * 相机重新绑定后调用：VideoCapture 和它内部的 Recorder 已经换成新的实例，
     * 旧录像的 Finalize 是否到达都不影响新实例，可以立即开始录制。
     */
    fun onCaptureReplaced() {
        awaitingFinalize = false
        awaitingSeg = null
        pendingStartEvent = null
    }

    /** 先停止旧段，等 CameraX 回调 Finalize 释放 Recorder 后再开新段 */
    private fun rollover(seg: Segment, nextIsEvent: Boolean) {
        pendingStartEvent = nextIsEvent
        awaitingFinalize = true
        awaitingSeg = seg
        awaitingSince = SystemClock.elapsedRealtime()
        stop(seg)
    }

    /** 取走预录素材（文件 + 它自己的运动框和延迟）；没开预录时直接删掉 */
    private fun takePreroll(): Preroll? {
        val p = previousPreroll
        previousPreroll = null
        if (p == null) return null
        return if (preRollMs > 0) p else p.file.delete().let { null }
    }

    private fun reserveBytes(): Long = (videoBitRate.toLong() + Settings.AUDIO_BIT_RATE) * (MAX_CLIP_MS / 1000) / 8

    @SuppressLint("MissingPermission")
    private fun start(event: Boolean): Segment? {
        val cap = capture ?: return null
        ClipStore.enforceLimit(context, settings.limitBytes, reserveBytes())
        val seg = Segment(ClipStore.newSegmentFile(context), event)
        var pending = cap.output.prepareRecording(context, FileOutputOptions.Builder(seg.file).build())
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pending = pending.withAudioEnabled()
        }
        // 不用持久录制（实验接口）：重新绑定相机前都会先结束当前段，用不到它
        seg.recording = try {
            pending.start(ContextCompat.getMainExecutor(context)) { e ->
                when (e) {
                    is VideoRecordEvent.Status -> {
                        val ns = e.recordingStats.recordedDurationNanos
                        if (seg.startLatencyMs < 0L) {
                            // 第一次拿到录制时长：墙钟过了 E，文件里只有 D，差值就是启动延迟
                            val recordedMs = ns / 1_000_000
                            seg.startLatencyMs =
                                (SystemClock.elapsedRealtime() - seg.startedAt - recordedMs).coerceIn(0L, MAX_START_LATENCY_MS)
                        }
                        if (ns > seg.recordedNs) {
                            seg.recordedNs = ns
                            seg.lastProgressAt = SystemClock.elapsedRealtime()
                        }
                    }
                    is VideoRecordEvent.Finalize -> onFinalized(seg, e)
                    else -> {}
                }
            }
        } catch (e: Exception) {
            // 上一段还没释放 Recorder 时可能抛异常：删掉空文件，下一次巡检再重试
            RunLog.add(context, RunLog.Kind.RECORD, "开始录制失败：${e.javaClass.simpleName} ${e.message}")
            seg.file.delete()
            return null
        }
        current = seg
        callback.onRecordingChanged()
        return seg
    }

    private fun stop(seg: Segment) {
        seg.recording?.stop()
        seg.recording = null
        if (current === seg) current = null
        callback.onRecordingChanged()
    }

    private fun onFinalized(seg: Segment, e: VideoRecordEvent.Finalize) {
        if (current === seg) {
            // 录制被系统中断（相机断开等）
            current = null
            callback.onRecordingChanged()
        }
        val ok = seg.file.length() > 0 &&
            (!e.hasError() || e.error == VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE ||
                e.error == VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED)
        if (e.hasError() || (seg.isEvent && !ok)) {
            RunLog.add(context, RunLog.Kind.RECORD,
                "${if (seg.isEvent) "事件段" else "预录段"}结束：${errorName(e.error)}，" +
                    "${seg.file.length() / 1024} KB，${seg.recordedNs / 1_000_000} ms" +
                    (e.cause?.let { "，${it.javaClass.simpleName}: ${it.message}" } ?: "") +
                    if (ok) "" else "，已丢弃")
        }

        if (!ok) {
            seg.file.delete()
            seg.previous?.file?.delete()
            if (previousPreroll === seg.previous) previousPreroll = null
        } else if (!seg.isEvent) {
            if (active && preRollMs > 0) {
                previousPreroll?.file?.delete()
                // 预录段自己的运动框和启动延迟，拼接进片段开头时按它的时间轴换算
                previousPreroll = Preroll(
                    file = seg.file,
                    marks = seg.marks.toList(),
                    latencyMs = if (seg.startLatencyMs > 0) seg.startLatencyMs else 0L,
                )
            } else {
                seg.file.delete()
                previousPreroll = null
            }
        } else {
            val pre = preRollMs
            worker.execute {
                val out = buildClip(seg, pre)
                val luma = out?.let { ClipMeta.thumbLuma(it) }
                if (out == null) {
                    RunLog.add(context, RunLog.Kind.RECORD, "事件录像合成失败，${seg.recordedNs / 1_000_000} ms")
                } else {
                    RunLog.add(context, RunLog.Kind.RECORD,
                        "保存 ${out.name}，${ClipMeta.read(out)?.durationMs?.div(1000) ?: 0} 秒，" +
                            "移动持续到 ${seg.lastMotionMs / 1000} 秒，" +
                            "画面亮度 ${luma?.toInt() ?: -1}，检测画面亮度 ${seg.sceneLuma.toInt()}")
                }
                val black = out != null && luma != null && luma < BLACK_LUMA && seg.sceneLuma > BRIGHT_SCENE_LUMA
                main.post {
                    ClipStore.enforceLimit(context, settings.limitBytes, 0, out)
                    out?.let { callback.onClipSaved(it) }
                    if (black) callback.onBlackClip(out!!)
                }
            }
        }

        // 只有正在等的那一段收尾了，才能启动下一段；更早的段晚到的 Finalize 不算
        if (awaitingSeg !== seg) return
        awaitingSeg = null
        awaitingFinalize = false
        val next = pendingStartEvent
        pendingStartEvent = null
        if (active && next != null && current == null) {
            val started = start(event = next)
            if (next && started != null) {
                started.previous = takePreroll()
                callback.onEventStarted()
            }
        }
    }

    /** 后台线程：把预录素材和事件段拼成最终片段，并写入运动框记录和缩略图 */
    private fun buildClip(seg: Segment, pre: Long): File? {
        val parts = ArrayList<ClipMerger.Part>()
        var wallStart = seg.wallStart
        val prev = seg.previous
        /** 预录段被用到的起点（预录段自身的时间轴，毫秒），没用到时为 -1 */
        var prevFromMs = -1L
        // 事件开始时本段已录的时长不足预录时长，就从上一段末尾补
        if (pre > 0 && seg.motionOffsetMs < pre && prev != null) {
            val need = pre - seg.motionOffsetMs
            val prevDurMs = ClipMerger.durationUs(prev.file) / 1000
            if (prevDurMs > 0) {
                val from = maxOf(0L, prevDurMs - need)
                parts.add(ClipMerger.Part(prev.file, from * 1000))
                wallStart -= (prevDurMs - from)
                prevFromMs = from
            }
        }
        val fromInSeg = if (pre > 0) maxOf(0L, seg.motionOffsetMs - pre) else seg.motionOffsetMs
        // 末尾只保留到"移动停止 + POST_MOTION_MS"，切段时有 1 秒巡检误差也能裁齐
        parts.add(ClipMerger.Part(seg.file, fromInSeg * 1000, keepUs(fromInSeg, seg.endAt, seg.startedAt)))
        if (parts.size == 1) wallStart += fromInSeg

        // 续录段里没有任何移动：整段丢弃
        if (seg.endAt < 0L) {
            seg.file.delete()
            prev?.file?.delete()
            RunLog.add(context, RunLog.Kind.RECORD, "续录段里没有移动，已丢弃")
            return null
        }
        // 先在临时目录里合成，确认是有效视频后再挪进回放目录：
        // 直接写进回放目录的话，中途被杀会留下打不开的半截文件，循环覆盖也可能把正在写的文件删掉
        val tmp = File(ClipStore.cacheDir(context), "clip_${System.nanoTime()}.mp4")
        val noTrim = parts.size == 1 && fromInSeg == 0L && parts[0].toUs == Long.MAX_VALUE
        val ok = if (noTrim) seg.file.renameTo(tmp) else ClipMerger.merge(parts, tmp)
        // 合并失败时至少保住事件段本身
        var result = if (ok) tmp else if (seg.file.renameTo(tmp)) tmp else null
        // 没有任何视频帧的文件（录制刚开始就停止等）直接丢弃，不在回放里留下空白录像
        if (result != null && !ClipMerger.hasVideo(result)) {
            RunLog.add(context, RunLog.Kind.RECORD, "录像没有画面，已丢弃（${seg.recordedNs / 1_000_000} ms）")
            result.delete()
            result = null
        }
        // 合成和改名都没成功：保留事件段原文件，不能把素材删光
        if (result == null) {
            RunLog.add(context, RunLog.Kind.RECORD, "录像合成失败，保留原始分段 ${seg.file.name}")
            return null
        }
        val out = ClipStore.newClipFile(context, wallStart)
        if (!result.renameTo(out)) {
            RunLog.add(context, RunLog.Kind.RECORD, "录像无法写入回放目录，保留原始分段 ${seg.file.name}")
            if (result != seg.file) result.delete()
            return null
        }
        seg.file.delete()
        prev?.file?.delete()
        run {
            // 事件段在输出文件里的位置：合并时以实际对齐到的关键帧为准；直接改名或合并失败时就是原文件
            val segPart = parts.last()
            val shift = if (ok && !noTrim) (segPart.outStartUs - segPart.srcStartUs) / 1000 else 0L
            // 再减掉录像启动延迟：运动框按墙钟记录，画面从第一帧才真正开始
            val latency = if (seg.startLatencyMs > 0L) seg.startLatencyMs else 0L
            val duration = ClipMeta.durationMs(out)
            // 预录段（拼在片段开头）的框：换算成"片段内时间"= 预录段文件时间 - 被用到的起点
            val preMarks = if (prevFromMs >= 0 && prev != null) prev.marks.mapNotNull { m ->
                val t = m.t - prev.latencyMs - prevFromMs
                if (t < 0) null else ClipMeta.Mark(t, m.box)
            } else emptyList()
            val marks = (preMarks + seg.marks.mapNotNull { m ->
                val t = m.t - latency + shift
                if (t < 0 || (duration > 0 && t > duration)) null else ClipMeta.Mark(t, m.box)
            }).sortedBy { it.t }
            ClipMeta.write(out, ClipMeta.Meta(duration, seg.rotation, seg.aspect, marks))
            ClipMeta.makeThumbnail(out, marks.firstOrNull()?.t)
        }
        return out
    }

    companion object {
        /** 预录分段长度 */
        private const val SEGMENT_MS = 30_000L
        /** 移动停止后继续录制的时长 */
        private const val POST_MOTION_MS = 1_500L
        /** 移动停止后再等这么久，期间又动就并进同一段 */
        private const val MERGE_GAP_MS = 3_000L
        private const val MIN_EVENT_MS = 1_200L
        /** 裁剪时至少保留的时长，避免片段过短 */
        private const val MIN_TAIL_MS = 1_000L
        /** 单个事件片段最长时长（持续移动时每 60 秒自动切段保存，回放里立刻可见） */
        const val MAX_CLIP_MS = 60_000L
        /** 运动框记录间隔与单段上限：录像期间每 100 ms 分析一次，这里按 120 ms 落一条，回放时再插值 */
        private const val MARK_INTERVAL_MS = 120L
        private const val MAX_MARKS = 600
        /** 录像启动延迟的上限，防止异常值把时间轴拉飞 */
        private const val MAX_START_LATENCY_MS = 2_000L
        /** 等 Finalize 的最长时间，超时后放弃等待继续录像 */
        private const val FINALIZE_TIMEOUT_MS = 5_000L
        /** 录像超过这么久没有写入新画面，就认为相机到编码器的画面断了 */
        private const val STALL_MS = 5_000L
        /** 两次自动重连相机的最短间隔，避免反复重连 */
        private const val STALL_RETRY_MS = 30_000L
        /** 录像缩略图平均亮度低于该值算全黑；检测画面亮度高于该值才判断（夜里本来就黑的不算） */
        private const val BLACK_LUMA = 12f
        private const val BRIGHT_SCENE_LUMA = 40f

        /**
         * 事件段从 fromInSegMs 起需要保留的时长（微秒）。endAt 为 0 表示不裁尾，返回 Long.MAX_VALUE。
         * 之前直接用 (Long.MAX_VALUE - from) * 1000 计算，会溢出成负数，导致合成出没有画面的空白录像。
         */
        internal fun keepUs(fromInSegMs: Long, endAt: Long, startedAt: Long): Long {
            if (endAt <= 0L) return Long.MAX_VALUE
            val endInSeg = maxOf(endAt - startedAt, fromInSegMs + MIN_TAIL_MS)
            return (endInSeg - fromInSegMs) * 1000
        }

        private fun errorName(code: Int): String = when (code) {
            VideoRecordEvent.Finalize.ERROR_NONE -> "正常"
            VideoRecordEvent.Finalize.ERROR_UNKNOWN -> "未知错误"
            VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED -> "文件大小超限"
            VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE -> "存储空间不足"
            VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE -> "相机画面中断"
            VideoRecordEvent.Finalize.ERROR_INVALID_OUTPUT_OPTIONS -> "输出参数无效"
            VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED -> "编码失败"
            VideoRecordEvent.Finalize.ERROR_RECORDER_ERROR -> "录像器出错"
            VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA -> "没有录到画面"
            VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED -> "时长超限"
            VideoRecordEvent.Finalize.ERROR_RECORDING_GARBAGE_COLLECTED -> "录像对象被回收"
            else -> "错误 $code"
        }
    }
}
