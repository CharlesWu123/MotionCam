package com.local.motioncam

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.camera.effects.OverlayEffect
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.io.File
import java.util.Calendar
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 监控前台服务：持有相机、移动检测、录像、提醒、局域网服务。
 * 界面只是可选的"预览窗口"，退到后台或熄屏后监控照常进行。
 */
class MonitorService : LifecycleService() {

    interface Listener {
        fun onStateChanged()
        fun onMotion(motion: Boolean, ratio: Float, threshold: Float)
    }

    inner class LocalBinder : Binder() {
        val service get() = this@MonitorService
    }

    lateinit var settings: Settings
        private set
    private val main = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<Listener>()
    private lateinit var analysisExecutor: ExecutorService
    private lateinit var recorder: EventRecorder
    private lateinit var alerts: Alerts
    private var wakeLock: PowerManager.WakeLock? = null

    private var cameraProvider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var previewSurface: Preview.SurfaceProvider? = null
    private var watermarkEffect: OverlayEffect? = null
    private var boundSignature: String? = null
    @Volatile private var lastFrameAt = 0L
    private var lan: LanServer? = null
    private var lastSchedule: Boolean? = null
    private var uiAttached = false
    private var lastUnpluggedWarnAt = 0L

    /** 本地识别（人/猫/狗） */
    private var detector: ObjectDetector? = null
    private var detectorFailed = false
    @Volatile private var lastDetectAt = 0L
    private var lastDetectErrorAt = 0L
    private var lastHitLogAt = 0L
    /** 最近一次识别结果，显示在主界面，方便确认识别有没有在工作 */
    @Volatile
    var detectionText: String? = null
        private set
    /** 本次运行中水印叠加导致录像异常，已自动关闭（重启 App 后会再试） */
    var watermarkBroken = false
        private set

    private fun disableWatermark(reason: String) {
        if (watermarkBroken) return
        watermarkBroken = true
        RunLog.add(this, RunLog.Kind.RECORD, "$reason，自动关闭时间水印后重新连接相机")
    }

    var armed = false
        private set
    var cameraError: String? = null
        private set
    /** 过热或低电量导致的降级中 */
    var degraded = false
        private set
    /** 降级原因 */
    var hot = false
        private set
    var lowBattery = false
        private set
    var charging = true
        private set
    var batteryTempC = 0f
        private set
    var batteryPct = -1
        private set
    private var thermalStatus = 0

    val recording get() = recorder.recording
    val inEvent get() = recorder.inEvent
    val lanUrl get() = if (lan?.running == true) LanServer.localIp()?.let { "http://$it:${LanServer.PORT}" } else null

    private val analyzer = MotionAnalyzer { motion, ratio ->
        main.post { onAnalyzed(motion, ratio) }
    }

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            main.postDelayed(this, 1000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        analysisExecutor = Executors.newSingleThreadExecutor()
        alerts = Alerts(this, settings)
        recorder = EventRecorder(this, settings, object : EventRecorder.Callback {
            override fun onRecordingChanged() = notifyState()
            override fun onEventStarted() = alerts.onEvent()
            override fun onClipSaved(file: File) = notifyState()
            override fun onRecorderStalled() {
                // 录像连续几秒没有画面写入：先关掉水印叠加（最常见的画面通路故障点），再重新连接相机
                if (watermarkEffect != null) disableWatermark("录像没有写入画面")
                if (cameraProvider != null) bindCamera()
            }
            override fun onBlackClip(file: File) {
                if (watermarkEffect != null) {
                    disableWatermark("录像画面全黑")
                    if (cameraProvider != null && !recorder.inEvent) bindCamera()
                } else {
                    RunLog.add(this@MonitorService, RunLog.Kind.RECORD, "录像画面全黑，且未使用水印叠加")
                }
            }
        })
        recorder.sceneLuma = { analyzer.meanLuma }
        analyzer.onMotionFrame = { image -> detectOnFrame(image) }
        startInForeground()
        ClipStore.clearCache(this)
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (Build.VERSION.SDK_INT >= 29) {
            getSystemService(PowerManager::class.java).addThermalStatusListener(ContextCompat.getMainExecutor(this)) {
                thermalStatus = it
                checkThermal()
            }
        }
        applySettings()
        startCamera()
        // 恢复上次的监控状态（崩溃恢复、开机自启）
        val version = "${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）"
        if (settings.armed) {
            RunLog.add(this, RunLog.Kind.RECOVER, "监控服务重新启动 v$version，恢复上次的监控状态")
            setArmed(true)
        } else {
            RunLog.add(this, RunLog.Kind.START, "监控服务启动 v$version")
        }
        main.post(ticker)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_TOGGLE -> setArmed(!armed)
            ACTION_EXIT -> exit()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return LocalBinder()
    }

    override fun onDestroy() {
        main.removeCallbacks(ticker)
        recorder.disarm()
        detector?.close()
        detector = null
        lan?.stop()
        try { unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
        releaseWakeLock()
        analysisExecutor.shutdown()
        super.onDestroy()
    }

    // ---------------- 给界面用的接口 ----------------

    fun addListener(l: Listener) {
        listeners.add(l)
        uiAttached = true
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
        uiAttached = listeners.isNotEmpty()
        if (!uiAttached && !shouldKeepRunning()) stopSelf()
    }

    fun attachPreview(provider: Preview.SurfaceProvider) {
        previewSurface = provider
        preview?.setSurfaceProvider(provider)
    }

    fun detachPreview() {
        previewSurface = null
        preview?.setSurfaceProvider(null)
    }

    fun setArmed(value: Boolean) {
        if (value != armed) RunLog.add(this, if (value) RunLog.Kind.ARM else RunLog.Kind.DISARM,
            if (value) "开始监控" else "停止监控")
        armed = value
        settings.armed = value
        if (value) {
            acquireWakeLock()
            recorder.arm()
        } else {
            recorder.disarm()
            if (!settings.lanEnabled) releaseWakeLock()
        }
        notifyState()
    }

    /** 设置页修改后调用：应用灵敏度、屏蔽区域、局域网开关，必要时重新绑定相机 */
    fun applySettings() {
        analyzer.areaThreshold = MotionAnalyzer.thresholdForSensitivity(settings.sensitivity)
        analyzer.zoneMask = settings.zoneMask
        analyzer.mirror = settings.frontCamera
        if (settings.lanEnabled && lan == null) {
            lan = LanServer(this, { settings.lanKey }) {
                "{\"armed\":$armed,\"recording\":${recorder.inEvent}}"
            }.also {
                try { it.start() } catch (e: Exception) { lan = null }
            }
            acquireWakeLock()
        } else if (!settings.lanEnabled && lan != null) {
            lan?.stop()
            lan = null
            if (!armed) releaseWakeLock()
        }
        if (cameraProvider != null && boundSignature != cameraSignature()) bindCamera()
        notifyState()
    }

    fun exit() {
        setArmed(false)
        sendBroadcast(Intent(ACTION_EXIT).setPackage(packageName))
        stopSelf()
    }

    private fun shouldKeepRunning() = armed || settings.scheduleEnabled || settings.lanEnabled

    /** 实际使用的画质：过热时降到 480P / 15 帧 */
    fun effectiveResolution(): Settings.Resolution =
        if (degraded) Settings.Resolution.SD else settings.resolution

    fun effectiveFps(): Int = if (degraded) minOf(settings.fps, 15) else settings.fps

    private fun cameraSignature() = settings.cameraSignature + "/$degraded"

    // ---------------- 相机 ----------------

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            bindCamera()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val provider = cameraProvider ?: return
        // 换了录像配置要新建 Recorder，先把当前录像收尾
        val wasArmed = armed
        if (wasArmed) recorder.disarm()

        var front = settings.frontCamera
        if (!provider.hasCamera(selectorFor(front))) front = !front
        val selector = selectorFor(front)
        val cameraInfo = provider.availableCameraInfos.firstOrNull { selector.filter(listOf(it)).isNotEmpty() }
        analyzer.mirror = front

        // 预览和分析都用 4:3，屏蔽区域编辑框与分析画面一一对应
        val ratio43 = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .build()
        val pv = Preview.Builder().setResolutionSelector(ratio43).build()
        previewSurface?.let { pv.setSurfaceProvider(it) }
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(ratio43)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(analysisExecutor) { img ->
            try {
                lastFrameAt = SystemClock.elapsedRealtime()
                analyzer.process(img)
                lan?.takeIf { it.wantsFrame() }?.offer(img)
            } finally {
                img.close()
            }
        }
        val res = effectiveResolution()
        val fps = effectiveFps()
        val rec = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(res.quality, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)))
            .setTargetVideoEncodingBitRate(Settings.bitRateFor(res, fps))
            .build()
        val captureBuilder = VideoCapture.Builder(rec)
        cameraInfo?.let { Settings.pickFrameRange(it.supportedFrameRateRanges, fps) }
            ?.let { captureBuilder.setTargetFrameRate(it) }
        val capture = captureBuilder.build()

        watermarkEffect?.close()
        watermarkEffect = if (settings.watermark && !watermarkBroken) Watermark.create() else null
        fun group(withEffect: Boolean): UseCaseGroup {
            val g = UseCaseGroup.Builder().addUseCase(pv).addUseCase(analysis).addUseCase(capture)
            if (withEffect) watermarkEffect?.let { g.addEffect(it) }
            return g.build()
        }

        try {
            provider.unbindAll()
            var effectUsed = watermarkEffect != null
            try {
                provider.bindToLifecycle(this, selector, group(true))
            } catch (e: Exception) {
                // 个别设备不支持叠加效果，退回无水印
                if (watermarkEffect == null) throw e
                RunLog.add(this, RunLog.Kind.CAMERA, "水印叠加绑定失败，改为无水印：${e.message}")
                provider.unbindAll()
                provider.bindToLifecycle(this, selector, group(false))
                effectUsed = false
            }
            if (!effectUsed) {
                watermarkEffect?.close()
                watermarkEffect = null
            }
            RunLog.add(this, RunLog.Kind.CAMERA, "相机已连接：${res.label} ${fps} 帧" +
                if (effectUsed) "，时间水印" else "")
            preview = pv
            recorder.capture = capture
            recorder.videoBitRate = Settings.bitRateFor(res, fps)
            // 换了新的 VideoCapture/Recorder 实例，不必再等旧录像收尾
            recorder.onCaptureReplaced()
            boundSignature = cameraSignature()
            cameraError = null
            lastFrameAt = SystemClock.elapsedRealtime()
        } catch (e: Exception) {
            cameraError = e.message ?: e.javaClass.simpleName
            RunLog.add(this, RunLog.Kind.CAMERA, "相机启动失败：$cameraError")
            recorder.capture = null
            lastFrameAt = SystemClock.elapsedRealtime()
        }
        if (wasArmed) recorder.arm()
        notifyState()
    }

    private fun selectorFor(front: Boolean) =
        if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA

    // ---------------- 每秒巡检 ----------------

    private fun onAnalyzed(motion: Boolean, ratio: Float) {
        listeners.forEach { it.onMotion(motion, ratio, analyzer.areaThreshold) }
        if (motion && armed) {
            // 运动框只要是画面里的移动就记录，和是否开启识别无关（回放时靠它标出移动位置）
            analyzer.lastBox?.let { recorder.onMotionBox(it, analyzer.frameRotation, analyzer.frameAspect) }
            // 识别只决定"要不要开始录"。已经开始录之后，只要画面还有移动就继续录：
            // 否则识别偶尔没命中（侧身、背对、被挡住、走近或走远变小）会让片段在物体还在动时被提前截断
            if (!smartFilterActive() || recorder.inEvent) recorder.onMotion()
        }
        // 事件录像中提高检测频率，结束判断和尾部裁剪更准
        analyzer.fastMode = recorder.inEvent
    }

    // ---------------- 本地识别人和宠物 ----------------

    /** 设置里开了"只识别人和宠物"，并且模型能用 */
    private fun smartFilterActive() = settings.smartFilter && !detectorFailed

    /** 分析线程：移动成立后按间隔跑一次识别，识别到人和宠物才触发录像 */
    private fun detectOnFrame(image: ImageProxy) {
        if (!smartFilterActive() || !armed) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastDetectAt < DETECT_INTERVAL_MS) return
        lastDetectAt = now
        val d = ensureDetector() ?: return
        val hits = try {
            d.detect(image, settings.detectThreshold / 100f)
        } catch (e: Exception) {
            // 识别出错时不要把日志刷满：30 秒最多记一条
            if (now - lastDetectErrorAt > DETECT_ERROR_LOG_MS) {
                lastDetectErrorAt = now
                RunLog.add(this, RunLog.Kind.AI, "识别出错：${e.javaClass.simpleName} ${e.message}")
            }
            return
        }
        val best = hits.firstOrNull()
        detectionText = if (best == null) getString(R.string.detect_none)
        else getString(R.string.detect_hit_fmt, labelName(best.label), (best.score * 100).toInt())
        main.post {
            if (best != null && armed) {
                recorder.onMotion()
                if (SystemClock.elapsedRealtime() - lastHitLogAt > HIT_LOG_MS) {
                    lastHitLogAt = SystemClock.elapsedRealtime()
                    RunLog.add(this, RunLog.Kind.AI, detectionText ?: "")
                }
            }
        }
    }

    /** 首次识别时才加载模型（约 100 ms），加载失败后不再重试，记录一次原因 */
    private fun ensureDetector(): ObjectDetector? {
        detector?.let { return it }
        if (detectorFailed) return null
        synchronized(this) {
            detector?.let { return it }
            if (detectorFailed) return null
            return try {
                ObjectDetector.open(this).also {
                    detector = it
                    RunLog.add(this, RunLog.Kind.AI, "识别模型已加载：${it.info}")
                }
            } catch (e: Exception) {
                detectorFailed = true
                RunLog.add(this, RunLog.Kind.AI, "识别模型加载失败，改为纯移动检测：${e.message}")
                null
            }
        }
    }

    private fun labelName(label: String) = when (label) {
        "person" -> getString(R.string.label_person)
        "cat" -> getString(R.string.label_cat)
        "dog" -> getString(R.string.label_dog)
        else -> label
    }

    private fun tick() {
        checkSchedule()
        recorder.tick()
        // 录像中推迟的降级/恢复，录完后补上
        applyDegrade()
        // 看门狗：10 秒没有画面（相机被占用、出错）就重新绑定
        if (cameraProvider != null && SystemClock.elapsedRealtime() - lastFrameAt > WATCHDOG_MS && !recorder.inEvent) {
            RunLog.add(this, RunLog.Kind.CAMERA, "10 秒没有画面，重新连接相机")
            bindCamera()
        }
        if (listeners.isNotEmpty()) listeners.forEach { it.onStateChanged() }
    }

    private fun checkSchedule() {
        if (!settings.scheduleEnabled) {
            lastSchedule = null
            return
        }
        val c = Calendar.getInstance()
        val inWindow = settings.inSchedule(c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE))
        // 只在进入/离开时间段时切换，期间允许手动开关
        if (lastSchedule != inWindow) {
            lastSchedule = inWindow
            if (armed != inWindow) setArmed(inWindow)
        }
    }

    // ---------------- 电池与温度 ----------------

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            batteryTempC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (level >= 0 && scale > 0) batteryPct = level * 100 / scale
            if (charging && !plugged && armed) warnUnplugged()
            charging = plugged
            checkLowBattery()
            checkThermal()
            notifyState()
        }
    }

    /** 电量低于 LOW_PCT 且未充电时降画质并提醒；充上电或回到 LOW_PCT_OFF 以上恢复 */
    private fun checkLowBattery() {
        val low = settings.lowBatteryProtect && !charging && batteryPct in 0 until LOW_PCT
        val ok = !settings.lowBatteryProtect || charging || batteryPct >= LOW_PCT_OFF
        if (!lowBattery && low) {
            lowBattery = true
            RunLog.add(this, RunLog.Kind.BATTERY, "电量 $batteryPct%，未充电，降到 480P / 15 帧")
            val n = NotificationCompat.Builder(this, App.CH_WARN)
                .setSmallIcon(R.drawable.ic_videocam)
                .setContentTitle(getString(R.string.warn_low_battery_title))
                .setContentText(getString(R.string.warn_low_battery_text_fmt, batteryPct))
                .setAutoCancel(true)
                .build()
            try { NotificationManagerCompat.from(this).notify(NOTIFY_BATTERY, n) } catch (_: SecurityException) {}
            applyDegrade()
        } else if (lowBattery && ok) {
            lowBattery = false
            RunLog.add(this, RunLog.Kind.BATTERY, if (charging) "已接上充电器，恢复画质" else "电量回到 $batteryPct%，恢复画质")
            NotificationManagerCompat.from(this).cancel(NOTIFY_BATTERY)
            applyDegrade()
        }
    }

    private fun warnUnplugged() {
        val now = SystemClock.elapsedRealtime()
        if (lastUnpluggedWarnAt != 0L && now - lastUnpluggedWarnAt < 10 * 60_000L) return
        lastUnpluggedWarnAt = now
        val n = NotificationCompat.Builder(this, App.CH_WARN)
            .setSmallIcon(R.drawable.ic_videocam)
            .setContentTitle(getString(R.string.warn_unplugged_title))
            .setContentText(getString(R.string.warn_unplugged_text))
            .setAutoCancel(true)
            .build()
        try { NotificationManagerCompat.from(this).notify(NOTIFY_WARN, n) } catch (_: SecurityException) {}
    }

    /** 电池温度 ≥ 43℃ 或系统报告严重发热时降画质，降到 ≤ 38℃ 后恢复 */
    private fun checkThermal() {
        if (!settings.thermalProtect) {
            if (hot) { hot = false; applyDegrade() }
            return
        }
        val isHot = batteryTempC >= HOT_C || thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        val cool = batteryTempC <= COOL_C && thermalStatus < PowerManager.THERMAL_STATUS_MODERATE
        if (!hot && isHot) {
            hot = true
            RunLog.add(this, RunLog.Kind.THERMAL, "电池 %.1f℃，降到 480P / 15 帧".format(batteryTempC))
            applyDegrade()
        } else if (hot && cool) {
            hot = false
            RunLog.add(this, RunLog.Kind.THERMAL, "电池 %.1f℃，恢复画质".format(batteryTempC))
            applyDegrade()
        }
    }

    /** 过热或低电量任一成立就降画质；有事件在录时等录完（tick 里会再检查）再切换 */
    private fun applyDegrade() {
        val want = hot || lowBattery
        if (want == degraded || recorder.inEvent) return
        degraded = want
        if (cameraProvider != null) bindCamera()
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MotionCam:monitor").apply { acquire() }
    }

    private fun releaseWakeLock() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
    }

    // ---------------- 通知 ----------------

    private fun startInForeground() {
        var type = 0
        if (Build.VERSION.SDK_INT >= 30) {
            type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
        }
        ServiceCompat.startForeground(this, NOTIFY_SERVICE, buildNotification(), type)
    }

    private fun buildNotification(): Notification {
        val text = when {
            cameraError != null -> getString(R.string.camera_error, cameraError)
            recorder.inEvent -> getString(R.string.status_recording)
            armed -> getString(R.string.status_armed)
            settings.scheduleEnabled -> getString(R.string.status_scheduled)
            else -> getString(R.string.status_idle)
        } + if (degraded) " · " + getString(if (hot) R.string.degraded_short else R.string.degraded_battery_short) else ""
        fun action(action: String, req: Int) = PendingIntent.getService(
            this, req, Intent(this, MonitorService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, App.CH_SERVICE)
            .setSmallIcon(R.drawable.ic_videocam)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
            ))
            .addAction(0, getString(if (armed) R.string.disarm else R.string.arm), action(ACTION_TOGGLE, 10))
            .addAction(0, getString(R.string.exit), action(ACTION_EXIT, 11))
            .build()
    }

    private var lastNotificationText = ""

    private fun notifyState() {
        val n = buildNotification()
        val key = "${n.extras.getCharSequence(Notification.EXTRA_TEXT)}/$armed"
        if (key != lastNotificationText) {
            lastNotificationText = key
            try { NotificationManagerCompat.from(this).notify(NOTIFY_SERVICE, n) } catch (_: SecurityException) {}
        }
        listeners.forEach { it.onStateChanged() }
    }

    companion object {
        const val ACTION_TOGGLE = "com.local.motioncam.TOGGLE"
        const val ACTION_EXIT = "com.local.motioncam.EXIT"
        private const val NOTIFY_SERVICE = 1
        private const val NOTIFY_WARN = 4
        private const val NOTIFY_BATTERY = 5
        private const val WATCHDOG_MS = 10_000L
        /** 识别间隔：移动期间最多每 400 ms 识别一次，控制耗电 */
        private const val DETECT_INTERVAL_MS = 400L
        /** 识别结果的日志间隔 */
        private const val HIT_LOG_MS = 5_000L
        /** 识别出错时记录日志的间隔 */
        private const val DETECT_ERROR_LOG_MS = 30_000L
        private const val HOT_C = 43f
        private const val COOL_C = 38f
        private const val LOW_PCT = 15
        private const val LOW_PCT_OFF = 20
    }
}
