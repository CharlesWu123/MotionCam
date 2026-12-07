package com.local.motioncam

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 运行日志：记录崩溃恢复、相机重绑、过热降画质、低电量、循环覆盖等事件，
 * 方便手机放着跑几天后确认中途有没有停过。只存在本机，最多保留 MAX_LINES 条。
 */
object RunLog {

    enum class Kind(val label: String) {
        START("启动"), ARM("布防"), DISARM("撤防"), CRASH("崩溃"), RECOVER("恢复"),
        CAMERA("相机"), RECORD("录像"), AI("识别"), THERMAL("温度"), BATTERY("电量"), OVERWRITE("覆盖"),
    }

    class Entry(val time: Long, val kind: String, val text: String)

    /** 事件多的日子一小时能记几百条，留 2000 条才够回看一整天 */
    private const val MAX_LINES = 2000
    private val lock = Any()

    private fun file(context: Context) = File(context.filesDir, "run_log.txt")

    /** 任意线程可调用；崩溃处理里也会调用，所以内部吞掉所有异常 */
    fun add(context: Context, kind: Kind, text: String) {
        val flat = text.replace('\n', ' ').replace('\t', ' ')
        // 同时输出到 logcat，接上电脑用 adb logcat -s MotionCam 就能看到，方便排查
        try { android.util.Log.i("MotionCam", "[${kind.label}] $flat") } catch (_: Throwable) {}
        try {
            val line = "${System.currentTimeMillis()}\t${kind.label}\t$flat\n"
            synchronized(lock) {
                val f = file(context)
                f.appendText(line)
                // 超出上限时截掉最旧的一半，避免每次都重写
                if (f.length() > MAX_LINES * 120L) {
                    val lines = f.readLines()
                    if (lines.size > MAX_LINES) f.writeText(lines.takeLast(MAX_LINES / 2).joinToString("\n", postfix = "\n"))
                }
            }
        } catch (_: Throwable) {
        }
    }

    /** 从新到旧 */
    fun read(context: Context): List<Entry> = try {
        synchronized(lock) { file(context).takeIf { it.isFile }?.readLines() ?: emptyList() }
            .mapNotNull { line ->
                val p = line.split('\t', limit = 3)
                if (p.size < 3) null else p[0].toLongOrNull()?.let { Entry(it, p[1], p[2]) }
            }
            .reversed()
    } catch (_: Exception) {
        emptyList()
    }

    fun clear(context: Context) {
        synchronized(lock) { file(context).delete() }
    }

    fun format(e: Entry): String =
        SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(e.time)) + "  [" + e.kind + "]  " + e.text
}
