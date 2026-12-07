package com.local.motioncam

import android.content.Context
import android.util.Range
import androidx.camera.video.Quality
import java.util.Locale

/** 所有用户设置，存于 SharedPreferences */
class Settings(context: Context) {

    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var sensitivity: Int
        get() = prefs.getInt(KEY_SENSITIVITY, 60)
        set(v) = prefs.edit().putInt(KEY_SENSITIVITY, v.coerceIn(1, 100)).apply()

    var limitMb: Long
        get() = prefs.getLong(KEY_LIMIT_MB, 2048L)
        set(v) = prefs.edit().putLong(KEY_LIMIT_MB, v.coerceIn(MIN_LIMIT_MB, MAX_LIMIT_MB)).apply()

    val limitBytes: Long get() = limitMb * MB

    var resolution: Resolution
        get() = Resolution.fromKey(prefs.getString(KEY_RESOLUTION, null))
        set(v) = prefs.edit().putString(KEY_RESOLUTION, v.key).apply()

    var fps: Int
        get() = prefs.getInt(KEY_FPS, 30)
        set(v) = prefs.edit().putInt(KEY_FPS, v).apply()

    var frontCamera: Boolean
        get() = prefs.getBoolean(KEY_FRONT, false)
        set(v) = prefs.edit().putBoolean(KEY_FRONT, v).apply()

    /** 用户期望的监控状态，用于崩溃/重启后恢复 */
    var armed: Boolean
        get() = prefs.getBoolean("armed", false)
        set(v) = prefs.edit().putBoolean("armed", v).apply()

    /** 预录秒数，0 为关闭 */
    var preRollSec: Int
        get() = prefs.getInt("pre_roll", 2)
        set(v) = prefs.edit().putInt("pre_roll", v).apply()

    var watermark: Boolean
        get() = prefs.getBoolean("watermark", true)
        set(v) = prefs.edit().putBoolean("watermark", v).apply()

    /** 回放时是否用红框标出移动区域（默认不显示） */
    var showBox: Boolean
        get() = prefs.getBoolean("show_box", false)
        set(v) = prefs.edit().putBoolean("show_box", v).apply()

    /**
     * 使用哪颗镜头。有些机型把超广角、长焦作为独立相机开放给应用，
     * 直接绑定这颗就等价于光学变焦，不用裁切放大。
     */
    var lensMode: LensMode
        get() = LensMode.fromKey(prefs.getString("lens_mode", LensMode.MAIN.key))
        set(v) = prefs.edit().putString("lens_mode", v.key).apply()

    enum class LensMode(val key: String) {
        MAIN("main"), WIDE("wide"), TELE("tele");

        companion object {
            /** 旧版本存过 wide（超广角），已不再提供，回落到主摄 */
            fun fromKey(key: String?) = values().firstOrNull { it.key == key && it != WIDE } ?: MAIN
        }
    }


    var alertVibrate: Boolean
        get() = prefs.getBoolean("alert_vibrate", false)
        set(v) = prefs.edit().putBoolean("alert_vibrate", v).apply()

    var alertSound: Boolean
        get() = prefs.getBoolean("alert_sound", false)
        set(v) = prefs.edit().putBoolean("alert_sound", v).apply()

    var alertNotify: Boolean
        get() = prefs.getBoolean("alert_notify", true)
        set(v) = prefs.edit().putBoolean("alert_notify", v).apply()

    var scheduleEnabled: Boolean
        get() = prefs.getBoolean("schedule", false)
        set(v) = prefs.edit().putBoolean("schedule", v).apply()

    /** 定时布防的开始/结束时间，单位：当天第几分钟。开始晚于结束表示跨夜 */
    var scheduleStart: Int
        get() = prefs.getInt("schedule_start", 22 * 60)
        set(v) = prefs.edit().putInt("schedule_start", v).apply()

    var scheduleEnd: Int
        get() = prefs.getInt("schedule_end", 7 * 60)
        set(v) = prefs.edit().putInt("schedule_end", v).apply()

    var thermalProtect: Boolean
        get() = prefs.getBoolean("thermal", true)
        set(v) = prefs.edit().putBoolean("thermal", v).apply()

    var autoStartOnBoot: Boolean
        get() = prefs.getBoolean("boot_start", false)
        set(v) = prefs.edit().putBoolean("boot_start", v).apply()

    var autoRecover: Boolean
        get() = prefs.getBoolean("auto_recover", true)
        set(v) = prefs.edit().putBoolean("auto_recover", v).apply()

    var lanEnabled: Boolean
        get() = prefs.getBoolean("lan", false)
        set(v) = prefs.edit().putBoolean("lan", v).apply()

    /** 局域网访问码，首次读取时随机生成 */
    var lanKey: String
        get() = prefs.getString("lan_key", null) ?: newLanKey().also { lanKey = it }
        set(v) = prefs.edit().putString("lan_key", v).apply()

    /** 应用锁：PIN 的加盐 SHA-256，为空表示未开启 */
    var pinHash: String?
        get() = prefs.getString("pin_hash", null)
        set(v) = prefs.edit().putString("pin_hash", v).apply()

    /** 连续输错 PIN 的次数，解锁成功后清零 */
    var pinFailures: Int
        get() = prefs.getInt("pin_failures", 0)
        set(v) = prefs.edit().putInt("pin_failures", v).apply()

    /** PIN 锁定截止时间（System.currentTimeMillis），0 表示未锁定 */
    var pinLockedUntil: Long
        get() = prefs.getLong("pin_locked_until", 0L)
        set(v) = prefs.edit().putLong("pin_locked_until", v).apply()

    /** 电量低于 15% 且未充电时降画质并提醒 */
    var lowBatteryProtect: Boolean
        get() = prefs.getBoolean("low_battery", true)
        set(v) = prefs.edit().putBoolean("low_battery", v).apply()

    /** 只识别人和宠物：移动成立后再用本地模型确认画面里有人/猫/狗才录像 */
    var smartFilter: Boolean
        get() = prefs.getBoolean("smart_filter", false)
        set(v) = prefs.edit().putBoolean("smart_filter", v).apply()

    /** 识别置信度阈值（百分数），低于该值不算识别到 */
    var detectThreshold: Int
        get() = prefs.getInt("detect_threshold", 50)
        set(v) = prefs.edit().putInt("detect_threshold", v.coerceIn(20, 90)).apply()

    /** 开了智能过滤时要识别的目标：人和宠物可以分开选 */
    var detectPerson: Boolean
        get() = prefs.getBoolean("detect_person", true)
        set(v) = prefs.edit().putBoolean("detect_person", v).apply()

    var detectPet: Boolean
        get() = prefs.getBoolean("detect_pet", true)
        set(v) = prefs.edit().putBoolean("detect_pet", v).apply()

    /** 某个识别类别是否在要识别的范围内 */
    fun detectWanted(label: String): Boolean = when (label) {
        "person" -> detectPerson
        "cat", "dog" -> detectPet
        else -> false
    }

    /** 屏蔽区域：ZONE_COLS x ZONE_ROWS 个字符，'1' 为不检测（竖屏画面坐标） */
    var zoneMask: String
        get() = prefs.getString("zone_mask", null)?.takeIf { it.length == ZONE_COLS * ZONE_ROWS }
            ?: "0".repeat(ZONE_COLS * ZONE_ROWS)
        set(v) = prefs.edit().putString("zone_mask", v).apply()

    fun inSchedule(minuteOfDay: Int): Boolean {
        val s = scheduleStart
        val e = scheduleEnd
        return if (s <= e) minuteOfDay in s until e else minuteOfDay >= s || minuteOfDay < e
    }

    /** 目标视频码率（bit/s）：按每像素 0.1 bit 估算，H.264 下画质与体积较均衡 */
    val videoBitRate: Int get() = bitRateFor(resolution, fps)

    /** 相机配置签名，变化时需要重新绑定相机 */
    val cameraSignature: String get() = "${resolution.key}/$fps/$frontCamera/$watermark/${lensMode.key}"

    enum class Resolution(val key: String, val label: String, val width: Int, val height: Int, val quality: Quality) {
        SD("sd", "480P", 720, 480, Quality.SD),
        HD("hd", "720P", 1280, 720, Quality.HD),
        FHD("fhd", "1080P", 1920, 1080, Quality.FHD),
        UHD("uhd", "4K", 3840, 2160, Quality.UHD);

        companion object {
            fun fromKey(key: String?) = values().firstOrNull { it.key == key } ?: HD
        }
    }

    companion object {
        private const val KEY_SENSITIVITY = "sensitivity"
        private const val KEY_LIMIT_MB = "limit_mb"
        private const val KEY_RESOLUTION = "resolution"
        private const val KEY_FPS = "fps"
        private const val KEY_FRONT = "front_camera"

        const val MB = 1024L * 1024L
        const val MIN_LIMIT_MB = 256L
        const val MAX_LIMIT_MB = 1024L * 1024L // 1 TB，实际仍受手机剩余空间约束
        const val AUDIO_BIT_RATE = 128_000

        val FPS_OPTIONS = listOf(10, 15, 24, 30, 60)
        /** 识别严格程度：置信度阈值（百分数） */
        val DETECT_OPTIONS = listOf(20, 30, 50, 70)
        val LIMIT_OPTIONS_GB = listOf(1, 2, 5, 10, 20, 50, 100)
        val PRE_ROLL_OPTIONS = listOf(0, 2, 3, 5)
        const val ZONE_COLS = 12
        const val ZONE_ROWS = 16

        fun newLanKey(): String {
            val r = java.security.SecureRandom()
            return (1..8).map { "abcdefghjkmnpqrstuvwxyz23456789"[r.nextInt(31)] }.joinToString("")
        }

        /** 连续输错 PIN 的锁定时长：前 4 次不锁，第 5 次起 30 秒，之后每次翻倍，最长 1 小时 */
        fun pinLockoutMs(failures: Int): Long {
            if (failures < PIN_FREE_ATTEMPTS) return 0L
            val steps = (failures - PIN_FREE_ATTEMPTS).coerceAtMost(7)
            return (30_000L shl steps).coerceAtMost(3_600_000L)
        }

        const val PIN_FREE_ATTEMPTS = 5

        fun hashPin(pin: String): String {
            val salt = ByteArray(8).also { java.security.SecureRandom().nextBytes(it) }
            return salt.toHex() + ":" + sha256(salt, pin)
        }

        fun checkPin(pin: String, stored: String): Boolean {
            val parts = stored.split(":")
            if (parts.size != 2) return false
            // 存储里的哈希损坏时按不匹配处理，不能让解锁页面反复崩溃
            return try {
                val salt = parts[0].chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                java.security.MessageDigest.isEqual(sha256(salt, pin).toByteArray(), parts[1].toByteArray())
            } catch (_: Exception) {
                false
            }
        }

        private fun sha256(salt: ByteArray, pin: String): String {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            md.update(salt)
            return md.digest(pin.toByteArray()).toHex()
        }

        private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

        fun bitRateFor(r: Resolution, fps: Int): Int =
            (r.width.toLong() * r.height * fps / 10).coerceIn(500_000L, 60_000_000L).toInt()

        /** 每小时录像的预估字节数（含音频） */
        fun bytesPerHour(r: Resolution, fps: Int): Long =
            (bitRateFor(r, fps).toLong() + AUDIO_BIT_RATE) * 3600 / 8

        fun formatGb(mb: Long): String =
            if (mb % 1024 == 0L) "${mb / 1024} GB"
            else String.format(Locale.US, "%.1f GB", mb / 1024.0)

        /** 从相机支持的帧率区间中挑一个上限等于 fps 的，优先固定帧率；没有则返回 null */
        fun pickFrameRange(ranges: Set<Range<Int>>, fps: Int): Range<Int>? =
            ranges.filter { it.upper == fps }.maxByOrNull { it.lower }
    }
}
