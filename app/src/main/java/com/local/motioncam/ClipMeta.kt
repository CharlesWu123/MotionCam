package com.local.motioncam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 每段录像旁边的附属文件：
 * - motion_xxx.json：时长、运动框（分析图像坐标）、画面旋转和分析画面宽高比；
 * - motion_xxx.jpg：缩略图，回放列表直接读，不用每次现场抽帧。
 * 和录像同名，删除录像时一并删除。
 */
object ClipMeta {

    /** 运动框：t 为距片段开头的毫秒数，box 为分析图像（传感器方向）坐标 0~1 */
    class Mark(val t: Long, val box: FloatArray)

    class Meta(val durationMs: Long, val rotation: Int, val analysisAspect: Float, val marks: List<Mark>)

    fun metaFile(clip: File) = File(clip.parentFile, clip.nameWithoutExtension + ".json")
    fun thumbFile(clip: File) = File(clip.parentFile, clip.nameWithoutExtension + ".jpg")

    fun deleteFor(clip: File) {
        metaFile(clip).delete()
        thumbFile(clip).delete()
    }

    fun write(clip: File, meta: Meta) {
        try {
            val marks = JSONArray()
            meta.marks.forEach { m ->
                marks.put(JSONArray().put(m.t).put(r(m.box[0])).put(r(m.box[1])).put(r(m.box[2])).put(r(m.box[3])))
            }
            val o = JSONObject()
                .put("v", 1)
                .put("duration", meta.durationMs)
                .put("rotation", meta.rotation)
                .put("aspect", meta.analysisAspect.toDouble())
                .put("marks", marks)
            metaFile(clip).writeText(o.toString())
        } catch (_: Exception) {
        }
    }

    fun read(clip: File): Meta? = try {
        val f = metaFile(clip)
        if (!f.isFile) null else {
            val o = JSONObject(f.readText())
            val arr = o.optJSONArray("marks") ?: JSONArray()
            val marks = (0 until arr.length()).mapNotNull { i ->
                val a = arr.optJSONArray(i) ?: return@mapNotNull null
                if (a.length() < 5) null
                else Mark(a.getLong(0), FloatArray(4) { k -> a.getDouble(k + 1).toFloat() })
            }
            Meta(o.optLong("duration"), o.optInt("rotation"), o.optDouble("aspect", 4.0 / 3).toFloat(), marks)
        }
    } catch (_: Exception) {
        null
    }

    /** 读缩略图；没有就从录像里抽一帧生成并缓存。返回缩略图和时长（毫秒） */
    fun thumbnail(clip: File): Pair<Bitmap?, Long> {
        val meta = read(clip)
        val thumb = thumbFile(clip)
        if (thumb.isFile && meta != null) {
            BitmapFactory.decodeFile(thumb.absolutePath)?.let { return it to meta.durationMs }
        }
        val (bmp, dur) = extract(clip, meta?.marks?.firstOrNull()?.t)
        if (bmp != null) saveThumb(clip, bmp)
        if (meta == null && dur > 0) write(clip, Meta(dur, 0, 4f / 3f, emptyList()))
        return bmp to (meta?.durationMs?.takeIf { it > 0 } ?: dur)
    }

    /** 保存录像后调用：生成缩略图（优先取第一次检测到移动的画面） */
    fun makeThumbnail(clip: File, atMs: Long?) {
        val (bmp, _) = extract(clip, atMs)
        bmp?.let { saveThumb(clip, it); it.recycle() }
    }

    /** 缩略图的平均亮度（0~255），没有缩略图时返回 null；用来发现画面全黑的录像 */
    fun thumbLuma(clip: File): Float? {
        val bmp = BitmapFactory.decodeFile(thumbFile(clip).absolutePath) ?: return null
        return try {
            val step = maxOf(1, minOf(bmp.width, bmp.height) / 40)
            var sum = 0.0
            var count = 0
            var y = 0
            while (y < bmp.height) {
                var x = 0
                while (x < bmp.width) {
                    val c = bmp.getPixel(x, y)
                    sum += 0.299 * ((c shr 16) and 0xFF) + 0.587 * ((c shr 8) and 0xFF) + 0.114 * (c and 0xFF)
                    count++
                    x += step
                }
                y += step
            }
            if (count == 0) null else (sum / count).toFloat()
        } finally {
            bmp.recycle()
        }
    }

    fun durationMs(clip: File): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(clip.absolutePath)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            r.release()
        }
    }

    private fun extract(clip: File, atMs: Long?): Pair<Bitmap?, Long> {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(clip.absolutePath)
            val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
            val at = (atMs ?: minOf(1_000L, ms / 2)).coerceIn(0L, maxOf(0L, ms - 1)) * 1000
            val bmp = if (Build.VERSION.SDK_INT >= 27) {
                r.getScaledFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, THUMB_W, THUMB_W)
            } else {
                r.getFrameAtTime(at)?.let { Bitmap.createScaledBitmap(it, THUMB_W, it.height * THUMB_W / it.width, true) }
            }
            bmp to ms
        } catch (_: Exception) {
            null to 0L
        } finally {
            r.release()
        }
    }

    private fun saveThumb(clip: File, bmp: Bitmap) {
        try {
            thumbFile(clip).outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 80, it) }
        } catch (_: Exception) {
        }
    }

    private fun r(v: Float) = Math.round(v * 1000) / 1000.0

    private const val THUMB_W = 480
}
