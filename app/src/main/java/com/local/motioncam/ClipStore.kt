package com.local.motioncam

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 录像文件的本地存储与循环覆盖：总大小超过上限时删除最旧的未锁定片段。
 * 文件名即开始时间 motion_yyyyMMdd_HHmmss.mp4，列表按文件名排序。
 */
object ClipStore {

    private const val PREFIX = "motion_"
    private const val EXT = ".mp4"
    private const val MIN_FREE_BYTES = 500L * 1024 * 1024
    private val nameFormat get() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    private fun base(context: Context): File =
        context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir

    fun dir(context: Context): File = File(base(context), "clips").apply { mkdirs() }

    /** 预录用的临时分段，和正式片段在同一分区，合成后可直接改名移动 */
    fun cacheDir(context: Context): File = File(base(context), "segments").apply { mkdirs() }

    fun newClipFile(context: Context, startMillis: Long = System.currentTimeMillis()): File {
        val name = nameFormat.format(Date(startMillis))
        var f = File(dir(context), "$PREFIX$name$EXT")
        var i = 1
        while (f.exists()) f = File(dir(context), "$PREFIX${name}_${i++}$EXT")
        return f
    }

    fun newSegmentFile(context: Context): File =
        File(cacheDir(context), "seg_${System.nanoTime()}$EXT")

    fun clearCache(context: Context) {
        // 服务刚重建时，上一个实例的后台线程可能还在读这些分段来合成片段，刚写过的先不删
        val now = System.currentTimeMillis()
        cacheDir(context).listFiles()?.filter { now - it.lastModified() > 60_000L }?.forEach { it.delete() }
        // 清掉录像已被删除（如手动删文件）后残留的缩略图和运动记录
        val clips = list(context).map { it.nameWithoutExtension }.toSet()
        dir(context).listFiles { f -> f.name.endsWith(".json") || f.name.endsWith(".jpg") }
            ?.filter { it.nameWithoutExtension !in clips }
            ?.forEach { it.delete() }
    }

    /** 按时间从新到旧 */
    fun list(context: Context): List<File> =
        dir(context).listFiles { f -> f.isFile && f.name.endsWith(EXT) && f.length() > 0 }
            ?.sortedByDescending { it.name }
            ?: emptyList()

    fun totalBytes(context: Context): Long = list(context).sumOf { it.length() }

    /** 手机剩余可用空间 */
    fun freeBytes(context: Context): Long = dir(context).usableSpace

    // ---------------- 锁定 ----------------

    private fun lockPrefs(context: Context) = context.getSharedPreferences("locks", Context.MODE_PRIVATE)

    fun lockedNames(context: Context): Set<String> =
        lockPrefs(context).getStringSet("names", emptySet())!!.toSet()

    fun isLocked(context: Context, f: File) = f.name in lockedNames(context)

    fun setLocked(context: Context, files: Collection<File>, locked: Boolean) {
        val names = lockedNames(context).toMutableSet()
        files.forEach { if (locked) names.add(it.name) else names.remove(it.name) }
        // 顺便清掉已不存在的文件
        val existing = list(context).map { it.name }.toSet()
        lockPrefs(context).edit().putStringSet("names", names.intersect(existing)).apply()
    }

    /**
     * 循环覆盖：保证已有片段总大小 + reserveBytes 不超过 maxBytes，
     * 同时保证手机剩余空间不低于 reserveBytes + MIN_FREE_BYTES。
     * 锁定的片段和 exclude 不会被删除。返回删除的文件数。
     */
    fun enforceLimit(context: Context, maxBytes: Long, reserveBytes: Long, exclude: File? = null): Int {
        val all = list(context)
        val locked = lockedNames(context)
        val oldestFirst = all.filter { it != exclude && it.name !in locked }.sortedBy { it.name }
        var total = all.sumOf { it.length() }
        var free = freeBytes(context)
        var deleted = 0
        for (f in oldestFirst) {
            if (total + reserveBytes <= maxBytes && free >= reserveBytes + MIN_FREE_BYTES) break
            val size = f.length()
            if (f.delete()) {
                ClipMeta.deleteFor(f)
                total -= size
                free += size
                deleted++
            }
        }
        if (deleted > 0) RunLog.add(context, RunLog.Kind.OVERWRITE, "循环覆盖删除最旧的 $deleted 段录像")
        return deleted
    }

    fun delete(context: Context, files: Collection<File>): Int {
        val n = files.count { f -> f.delete().also { if (it) ClipMeta.deleteFor(f) } }
        setLocked(context, files, false)
        return n
    }

    // ---------------- 导出到相册 ----------------

    /** 复制到系统相册 Movies/本地监控，返回是否成功 */
    fun exportToGallery(context: Context, file: File): Boolean {
        var pending: android.net.Uri? = null
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/本地监控")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                pending = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)!!
                resolver.openOutputStream(pending!!)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(pending!!, values, null, null)
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "本地监控")
                dir.mkdirs()
                val out = File(dir, file.name)
                file.copyTo(out, overwrite = true)
                MediaScannerConnection.scanFile(context, arrayOf(out.absolutePath), null, null)
            }
            true
        } catch (e: Exception) {
            // 半截的相册记录要删掉，否则相册里会留下一个打不开的空白视频
            pending?.let { u -> try { context.contentResolver.delete(u, null, null) } catch (_: Exception) {} }
            false
        }
    }

    // ---------------- 显示 ----------------

    fun startDate(file: File): Date? = try {
        nameFormat.parse(file.name.removePrefix(PREFIX).take(15))
    } catch (e: Exception) {
        null
    }

    /** 如 2026-11-26 17:30:05 */
    fun displayTime(file: File): String =
        startDate(file)?.let { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(it) } ?: file.name

    /** 如 20261126，用于按天分组 */
    fun dayKey(file: File): String = file.name.removePrefix(PREFIX).take(8)

    fun formatSize(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(Locale.US, "%.2f GB", bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> String.format(Locale.US, "%.1f MB", bytes / (1L shl 20).toDouble())
        else -> String.format(Locale.US, "%d KB", bytes / 1024)
    }
}
