package com.local.motioncam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.camera.video.ExperimentalPersistentRecording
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
 * - 检测到移动时，当前分段直接转为事件录像，移动结束 POST_MOTION_MS 后立刻停止并保存到回放；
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
    }

    private inner class Segment(val file: File, val event: Boolean) {
        val startedAt = SystemClock.elapsedRealtime()
        val wallStart = System.currentTimeMillis()
        var recording: Recording? = null
        var isEvent = event
        var eventAt = if (event) startedAt else 0L
        /** 事件开始时刻距本段开头的毫秒数 */
        var motionOffsetMs = 0L
        /** 事件可用的上一段（预录素材） */
        var previous: File? = null
        /** 事件结束时刻（移动停止 + 保留时长），用于把片段尾部精确裁掉 */
        var endAt = 0L
        /** 运动框记录：t 为距本段开头的毫秒数 */
        val marks = ArrayList<ClipMeta.Mark>()
        var rotation = 0
        var aspect = 4f / 3f
    }

    var capture: VideoCapture<Recorder>? = null
    var videoBitRate: Int = settings.videoBitRate

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var current: Segment? = null
    private var previousFile: File? = null
    private var lastMotionAt = 0L
    private var active = false
    /** 正在等待上一段 Finalize 完成后自动开启的新段类型（避免 CameraX Recorder 报"已有录制未结束"） */
    private var pendingStartEvent: Boolean? = null

    val recording get() = current != null
    val inEvent get() = current?.isEvent == true

    private val preRollMs get() = settings.preRollSec * 1000L

    /** 有移动的帧到来 */
    fun onMotion() {
        if (!active) return
        lastMotionAt = SystemClock.elapsedRealtime()
        val c = current
        if (c == null) {
            if (pendingStartEvent != null) {
                // 上一段正在收尾，马上要开的新段直接升级为事件段
                pendingStartEvent = true
            } else {
                start(event = true)?.let { it.previous = takePrevious() }
                callback.onEventStarted()
            }
        } else if (!c.isEvent) {
            c.isEvent = true
            c.eventAt = lastMotionAt
            c.motionOffsetMs = lastMotionAt - c.startedAt
            c.previous = takePrevious()
            callback.onEventStarted()
            callback.onRecordingChanged()
        }
    }

    /** 记录当前事件段的运动框（分析图像坐标），最多每 MARK_INTERVAL_MS 记一次 */
    fun onMotionBox(box: FloatArray, rotation: Int, aspect: Float) {
        val c = current ?: return
        if (!c.isEvent) return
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
        if (pendingStartEvent != null) return
        val now = SystemClock.elapsedRealtime()
        val c = current
        when {
            c == null -> if (preRollMs > 0) start(event = false)
            !c.isEvent -> if (now - c.startedAt >= SEGMENT_MS) {
                rollover(c, nextIsEvent = false)
            }
            now - lastMotionAt > POST_MOTION_MS && now - c.eventAt > MIN_EVENT_MS -> {
                c.endAt = lastMotionAt + POST_MOTION_MS
                // 移动已结束：立刻结束本段并落盘保存；若开了预录，收尾后继续录预录段
                if (preRollMs > 0) rollover(c, nextIsEvent = false) else stop(c)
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

    /** 停止监控：事件段照常保存，预录段丢弃 */
    fun disarm() {
        active = false
        pendingStartEvent = null
        current?.let { stop(it) }
        previousFile?.delete()
        previousFile = null
    }

    /** 先停止旧段，等 CameraX 回调 Finalize 释放 Recorder 后再开新段 */
    private fun rollover(seg: Segment, nextIsEvent: Boolean) {
        pendingStartEvent = nextIsEvent
        stop(seg)
    }

    private fun takePrevious(): File? {
        val p = previousFile
        previousFile = null
        return if (preRollMs > 0) p else p?.let { it.delete(); null }
    }

    private fun reserveBytes(): Long = (videoBitRate.toLong() + Settings.AUDIO_BIT_RATE) * (MAX_CLIP_MS / 1000) / 8

    @SuppressLint("MissingPermission")
    @androidx.annotation.OptIn(ExperimentalPersistentRecording::class)
    private fun start(event: Boolean): Segment? {
        val cap = capture ?: return null
        ClipStore.enforceLimit(context, settings.limitBytes, reserveBytes())
        val seg = Segment(ClipStore.newSegmentFile(context), event)
        var pending = cap.output.prepareRecording(context, FileOutputOptions.Builder(seg.file).build())
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pending = pending.withAudioEnabled()
        }
        // 持久录制：预览界面接入/断开导致相机重新绑定时，录像不中断
        pending = pending.asPersistentRecording()
        seg.recording = pending.start(ContextCompat.getMainExecutor(context)) { e ->
            if (e is VideoRecordEvent.Finalize) onFinalized(seg, e)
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

        if (!ok) {
            seg.file.delete()
            seg.previous?.delete()
        } else if (!seg.isEvent) {
            if (active && preRollMs > 0) {
                previousFile?.delete()
                previousFile = seg.file
            } else {
                seg.file.delete()
            }
        } else {
            val pre = preRollMs
            worker.execute {
                val out = buildClip(seg, pre)
                main.post {
                    ClipStore.enforceLimit(context, settings.limitBytes, 0, current?.file)
                    out?.let { callback.onClipSaved(it) }
                }
            }
        }

        // 旧段已经完全释放 Recorder，安全启动下一段
        val next = pendingStartEvent
        pendingStartEvent = null
        if (active && next != null && current == null) {
            val started = start(event = next)
            if (next && started != null) {
                started.previous = takePrevious()
                callback.onEventStarted()
            }
        }
    }

    /** 后台线程：把预录素材和事件段拼成最终片段，并写入运动框记录和缩略图 */
    private fun buildClip(seg: Segment, pre: Long): File? {
        val parts = ArrayList<ClipMerger.Part>()
        var wallStart = seg.wallStart
        val prev = seg.previous
        // 事件开始时本段已录的时长不足预录时长，就从上一段末尾补
        if (pre > 0 && seg.motionOffsetMs < pre && prev != null) {
            val need = pre - seg.motionOffsetMs
            val prevDurMs = ClipMerger.durationUs(prev) / 1000
            if (prevDurMs > 0) {
                val from = maxOf(0L, prevDurMs - need)
                parts.add(ClipMerger.Part(prev, from * 1000))
                wallStart -= (prevDurMs - from)
            }
        }
        val fromInSeg = if (pre > 0) maxOf(0L, seg.motionOffsetMs - pre) else seg.motionOffsetMs
        // 末尾只保留到"移动停止 + POST_MOTION_MS"，切段时有 1 秒巡检误差也能裁齐
        val endInSeg = if (seg.endAt > 0)
            (seg.endAt - seg.startedAt).coerceIn(fromInSeg + MIN_TAIL_MS, Long.MAX_VALUE)
        else Long.MAX_VALUE
        parts.add(ClipMerger.Part(seg.file, fromInSeg * 1000, (endInSeg - fromInSeg) * 1000))
        if (parts.size == 1) wallStart += fromInSeg

        val out = ClipStore.newClipFile(context, wallStart)
        val noTrim = parts.size == 1 && fromInSeg == 0L && parts[0].toUs == Long.MAX_VALUE
        val ok = if (noTrim) seg.file.renameTo(out) else ClipMerger.merge(parts, out)
        // 合并失败时至少保住事件段本身
        val result = if (ok) out else if (seg.file.renameTo(out)) out else null
        seg.file.delete()
        prev?.delete()
        if (result != null) {
            // 事件段在输出文件里的位置：合并时以实际对齐到的关键帧为准；直接改名或合并失败时就是原文件
            val segPart = parts.last()
            val shift = if (ok && !noTrim) (segPart.outStartUs - segPart.srcStartUs) / 1000 else 0L
            val duration = ClipMeta.durationMs(result)
            val marks = seg.marks.mapNotNull { m ->
                val t = m.t + shift
                if (t < 0 || (duration > 0 && t > duration)) null else ClipMeta.Mark(t, m.box)
            }
            ClipMeta.write(result, ClipMeta.Meta(duration, seg.rotation, seg.aspect, marks))
            ClipMeta.makeThumbnail(result, marks.firstOrNull()?.t)
        }
        return result
    }

    companion object {
        /** 预录分段长度 */
        private const val SEGMENT_MS = 30_000L
        /** 移动停止后继续录制的时长 */
        private const val POST_MOTION_MS = 1_500L
        private const val MIN_EVENT_MS = 1_200L
        /** 裁剪时至少保留的时长，避免片段过短 */
        private const val MIN_TAIL_MS = 1_000L
        /** 单个事件片段最长时长（持续移动时每 60 秒自动切段保存，回放里立刻可见） */
        const val MAX_CLIP_MS = 60_000L
        /** 运动框记录间隔与单段上限 */
        private const val MARK_INTERVAL_MS = 400L
        private const val MAX_MARKS = 300
    }
}
