package com.local.motioncam

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * 不重新编码，把多个同格式的 MP4 片段首尾拼接成一个文件（用于把预录段和事件段合并）。
 * 每段可以从 fromUs 开始截取，会对齐到它之前最近的关键帧。
 */
object ClipMerger {

    class Part(val file: File, val fromUs: Long = 0, val toUs: Long = Long.MAX_VALUE) {
        /** 合并后填入：本段实际从源文件哪个时间开始（对齐到关键帧），以及在输出文件里的起始时间 */
        var srcStartUs = 0L
        var outStartUs = 0L
    }

    fun durationUs(file: File): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(file.absolutePath)
            (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L) * 1000
        } catch (e: Exception) {
            0L
        } finally {
            r.release()
        }
    }

    private fun rotation(file: File): Int {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(file.absolutePath)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0
        } catch (e: Exception) {
            0
        } finally {
            r.release()
        }
    }

    /** 成功返回 true；失败时会删除不完整的 out */
    fun merge(parts: List<Part>, out: File): Boolean {
        var muxer: MediaMuxer? = null
        try {
            muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(rotation(parts.first().file))

            // 以第一段的轨道为准建立输出轨道
            val first = MediaExtractor().apply { setDataSource(parts.first().file.absolutePath) }
            val outTrack = HashMap<String, Int>()
            for (i in 0 until first.trackCount) {
                val f = first.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                val kind = mime.substringBefore('/')
                if ((kind == "video" || kind == "audio") && kind !in outTrack) outTrack[kind] = muxer.addTrack(f)
            }
            first.release()
            muxer.start()

            val buffer = ByteBuffer.allocate(4 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var offsetUs = 0L
            for (part in parts) {
                val ex = MediaExtractor().apply { setDataSource(part.file.absolutePath) }
                val trackKind = HashMap<Int, String>()
                for (i in 0 until ex.trackCount) {
                    val kind = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.substringBefore('/') ?: continue
                    if (kind in outTrack && kind !in trackKind.values) {
                        ex.selectTrack(i)
                        trackKind[i] = kind
                    }
                }
                ex.seekTo(part.fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                var startUs = -1L
                var lastUs = 0L
                while (true) {
                    val size = ex.readSampleData(buffer, 0)
                    if (size < 0) break
                    val kind = trackKind[ex.sampleTrackIndex]
                    val t = ex.sampleTime
                    // 以第一帧视频的时间为本段起点，起点之前的音频丢掉
                    if (startUs < 0 && kind == "video") startUs = t
                    if (startUs >= 0 && kind != null && t >= startUs && (t - startUs) <= part.toUs) {
                        info.set(0, size, offsetUs + (t - startUs), ex.sampleFlags.toCodecFlags())
                        muxer.writeSampleData(outTrack[kind]!!, buffer, info)
                        lastUs = maxOf(lastUs, t - startUs)
                    }
                    ex.advance()
                }
                ex.release()
                part.srcStartUs = maxOf(0L, startUs)
                part.outStartUs = offsetUs
                offsetUs += lastUs + FRAME_GAP_US
            }
            muxer.stop()
            return true
        } catch (e: Exception) {
            out.delete()
            return false
        } finally {
            try { muxer?.release() } catch (_: Exception) {}
        }
    }

    private fun Int.toCodecFlags(): Int =
        if (this and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0

    private const val FRAME_GAP_US = 33_000L
}
