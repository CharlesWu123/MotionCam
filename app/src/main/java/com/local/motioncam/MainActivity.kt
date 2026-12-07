package com.local.motioncam

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipDrawable
import com.google.android.material.progressindicator.LinearProgressIndicator

class MainActivity : AppCompatActivity(), MonitorService.Listener {

    private lateinit var previewView: PreviewView
    private lateinit var statusText: TextView
    private lateinit var configText: TextView
    private lateinit var motionText: TextView
    private lateinit var motionBar: LinearProgressIndicator
    private lateinit var recDot: View
    private lateinit var storageText: TextView
    private lateinit var bannerText: TextView
    private lateinit var armButton: MaterialButton
    private lateinit var armLabel: TextView
    private lateinit var zoneEditor: ZoneEditorView
    private lateinit var blackOverlay: View
    private lateinit var blackStatus: TextView
    private lateinit var lensScroll: View
    private lateinit var lensGroup: com.google.android.material.chip.ChipGroup
    /** 已经按这组镜头生成过按钮，避免每秒重建 */
    private var builtLensKey = ""
    private val normalViews by lazy {
        listOf(R.id.topPanel, R.id.sideTools, R.id.bottomBar).map { findViewById<View>(it) }
    }

    private lateinit var settings: Settings
    private var service: MonitorService? = null
    private var bound = false
    private var recBlink: ObjectAnimator? = null
    private var lastBlackTap = 0L

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val s = (binder as MonitorService.LocalBinder).service
            service = s
            s.addListener(this@MainActivity)
            s.attachPreview(previewView.surfaceProvider)
            // 从设置页回来时 onResume 里 service 还是空的（绑定回调总是晚于 onResume），在这里补一次
            s.applySettings()
            if (intent.getBooleanExtra(App.EXTRA_AUTO_START, false) && settings.armed && !s.armed) s.setArmed(true)
            onStateChanged()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }
    }

    private val exitReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = finish()
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result[Manifest.permission.CAMERA] == true) startMonitorService()
            else {
                Toast.makeText(this, R.string.need_camera_permission, Toast.LENGTH_LONG).show()
                statusText.setText(R.string.need_camera_permission)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        settings = Settings(this)

        previewView = findViewById(R.id.previewView)
        statusText = findViewById(R.id.statusText)
        configText = findViewById(R.id.configText)
        motionText = findViewById(R.id.motionText)
        motionBar = findViewById(R.id.motionBar)
        recDot = findViewById(R.id.recDot)
        storageText = findViewById(R.id.storageText)
        bannerText = findViewById(R.id.bannerText)
        armButton = findViewById(R.id.armButton)
        armLabel = findViewById(R.id.armLabel)
        zoneEditor = findViewById(R.id.zoneEditor)
        blackOverlay = findViewById(R.id.blackOverlay)
        blackStatus = findViewById(R.id.blackStatus)
        lensScroll = findViewById(R.id.lensScroll)
        lensGroup = findViewById(R.id.lensGroup)

        armButton.setOnClickListener { service?.let { it.setArmed(!it.armed) } }
        findViewById<MaterialButton>(R.id.clipsButton).setOnClickListener {
            startActivity(Intent(this, ClipListActivity::class.java))
        }
        findViewById<MaterialButton>(R.id.settingsButton).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<MaterialButton>(R.id.switchCameraButton).setOnClickListener {
            settings.frontCamera = !settings.frontCamera
            service?.applySettings()
        }
        setupZoneEditor()
        setupBlackScreen()

        ContextCompat.registerReceiver(
            this, exitReceiver, IntentFilter(MonitorService.ACTION_EXIT), ContextCompat.RECEIVER_NOT_EXPORTED
        )

        val wanted = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        val needed = wanted.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isEmpty()) startMonitorService() else permissionLauncher.launch(needed.toTypedArray())
    }

    private fun startMonitorService() {
        val i = Intent(this, MonitorService::class.java)
        ContextCompat.startForegroundService(this, i)
        if (!bound) bound = bindService(i, connection, Context.BIND_AUTO_CREATE)
    }

    override fun onStart() {
        super.onStart()
        if (!bound && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startMonitorService()
        }
    }

    override fun onResume() {
        super.onResume()
        // 从设置页返回时应用新配置
        service?.applySettings()
    }

    override fun onStop() {
        super.onStop()
        // 界面不可见时只断开预览，监控在服务里继续
        service?.let {
            it.detachPreview()
            it.removeListener(this)
        }
        service = null
        recBlink?.cancel()
        recBlink = null
        if (bound) {
            unbindService(connection)
            bound = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(exitReceiver)
    }

    // ---------------- 服务回调 ----------------

    override fun onStateChanged() {
        val s = service ?: return
        val rec = s.inEvent
        // 状态点常驻：录像红色闪烁，监控中品牌色，定时待命琥珀色，空闲半透明
        recDot.visibility = View.VISIBLE
        recDot.backgroundTintList = android.content.res.ColorStateList.valueOf(
            ContextCompat.getColor(
                this, when {
                    rec -> R.color.rec_red
                    s.armed -> R.color.brand
                    settings.scheduleEnabled -> R.color.state_scheduled
                    else -> R.color.state_idle
                }
            )
        )
        if (rec && recBlink == null) {
            recBlink = ObjectAnimator.ofFloat(recDot, View.ALPHA, 1f, 0.2f).apply {
                duration = 600
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                start()
            }
        } else if (!rec) {
            recBlink?.cancel()
            recBlink = null
        }
        val status = when {
            rec -> R.string.status_recording
            s.armed -> R.string.status_armed
            settings.scheduleEnabled -> R.string.status_scheduled
            else -> R.string.status_idle
        }
        statusText.setText(status)
        blackStatus.setText(status)
        armButton.setIconResource(if (s.armed) R.drawable.ic_stop else R.drawable.ic_play)
        armButton.backgroundTintList = ContextCompat.getColorStateList(this, if (s.armed) R.color.rec_red else R.color.brand)
        armLabel.setText(if (s.armed) R.string.disarm else R.string.arm)
        // 注意用列表拼接：直接写 a + if (x) b else "" + if (y) c else "" 时，后一个 if 会被并进前一个的 else
        val config = mutableListOf(
            s.effectiveResolution().label,
            getString(R.string.fps_fmt, s.effectiveFps()),
        )
        if (settings.preRollSec > 0) config.add(getString(R.string.pre_roll_short_fmt, settings.preRollSec))
        if (settings.smartFilter) config.add(s.detectionText ?: getString(R.string.detect_idle))
        configText.text = config.joinToString(" · ")
        refreshLensButtons(s)

        // 段数和占用由服务在后台定时统计，不在界面线程每秒扫一遍目录
        storageText.text = getString(
            R.string.storage_fmt, s.clipCount,
            ClipStore.formatSize(s.clipBytes),
            ClipStore.formatSize(settings.limitBytes)
        )

        val warnings = mutableListOf<String>()
        s.cameraError?.let { warnings.add(getString(R.string.camera_error, it)) }
        if (s.watermarkBroken) warnings.add(getString(R.string.warn_watermark_off))
        if (s.degraded && s.hot) warnings.add(getString(R.string.warn_degraded_fmt, s.batteryTempC))
        if (s.degraded && s.lowBattery) warnings.add(getString(R.string.warn_low_battery_text_fmt, s.batteryPct))
        if (!s.charging && s.armed) warnings.add(getString(R.string.warn_unplugged_short))
        bannerText.visibility = if (warnings.isEmpty()) View.GONE else View.VISIBLE
        bannerText.text = warnings.joinToString("\n")
    }

    /**
     * 镜头按钮：只列出设备开放给应用的物理镜头（0.5x / 1x / 3x…），
     * 切换就是换镜头，等价于相机 App 的光学变焦，不做数字裁切。
     * 只有一颗镜头时整行隐藏。
     */
    private fun refreshLensButtons(s: MonitorService) {
        val options = s.lensOptions
        if (options.size < 2) {
            lensScroll.visibility = View.GONE
            return
        }
        lensScroll.visibility = View.VISIBLE
        val key = options.joinToString("/") { "${it.mode.key}:${it.factor}" }
        if (key != builtLensKey) {
            builtLensKey = key
            lensGroup.removeAllViews()
            options.forEach { lens ->
                lensGroup.addView(lensChip(lens))
            }
        }
        val active = options.firstOrNull { it.mode == settings.lensMode } ?: options.first()
        markLensChecked(active.mode)
    }

    private fun lensChip(lens: CameraLenses.Lens): Chip = Chip(this).apply {
        setChipDrawable(ChipDrawable.createFromAttributes(
            this@MainActivity, null, 0,
            com.google.android.material.R.style.Widget_Material3_Chip_Filter
        ))
        text = formatFactor(lens.factor)
        isCheckable = true
        isCheckedIconVisible = false
        textSize = 14f
        chipMinHeight = 34 * resources.displayMetrics.density
        tag = lens.mode
        setOnClickListener {
            service?.setLens(lens.mode)
            markLensChecked(lens.mode)
        }
    }

    /** 0.6x / 1x / 2x：小于 1 保留一位小数；接近整数就取整，否则保留一位（如 2.1x） */
    private fun formatFactor(factor: Float): String = when {
        factor < 1f -> String.format(java.util.Locale.US, "%.1fx", factor)
        kotlin.math.abs(factor - Math.round(factor)) < 0.2f ->
            String.format(java.util.Locale.US, "%.0fx", factor)
        else -> String.format(java.util.Locale.US, "%.1fx", factor)
    }

    private fun markLensChecked(mode: Settings.LensMode) {
        for (i in 0 until lensGroup.childCount) {
            val chip = lensGroup.getChildAt(i) as? Chip ?: continue
            chip.isChecked = chip.tag == mode
        }
    }

    override fun onMotion(motion: Boolean, ratio: Float, threshold: Float) {
        motionText.text = getString(R.string.motion_fmt, ratio * 100, threshold * 100)
        // 进度条以 2 倍阈值为满格，过半即触发
        motionBar.setProgressCompat((ratio / (threshold * 2) * 100).toInt().coerceIn(0, 100), true)
        motionBar.setIndicatorColor(ContextCompat.getColor(this, if (motion) R.color.rec_red else R.color.brand))
    }

    // ---------------- 屏蔽区域 ----------------

    private fun setupZoneEditor() {
        val bar = findViewById<View>(R.id.zoneBar)
        val backInEditor = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = setZoneEditing(false, bar)
        }
        onBackPressedDispatcher.addCallback(this, backInEditor)
        zoneEditor.onChanged = { mask ->
            settings.zoneMask = mask
            service?.applySettings()
        }
        findViewById<MaterialButton>(R.id.zoneButton).setOnClickListener {
            zoneEditor.mask = settings.zoneMask
            setZoneEditing(true, bar)
            backInEditor.isEnabled = true
        }
        findViewById<MaterialButton>(R.id.zoneClearButton).setOnClickListener { zoneEditor.clear() }
        findViewById<MaterialButton>(R.id.zoneDoneButton).setOnClickListener {
            setZoneEditing(false, bar)
            backInEditor.isEnabled = false
        }
    }

    private fun setZoneEditing(editing: Boolean, bar: View) {
        zoneEditor.visibility = if (editing) View.VISIBLE else View.GONE
        bar.visibility = if (editing) View.VISIBLE else View.GONE
        normalViews.forEach { it.visibility = if (editing) View.GONE else View.VISIBLE }
    }

    // ---------------- 黑屏省电 ----------------

    private fun setupBlackScreen() {
        findViewById<MaterialButton>(R.id.blackScreenButton).setOnClickListener { setBlackScreen(true) }
        blackOverlay.setOnClickListener {
            val now = SystemClock.elapsedRealtime()
            if (now - lastBlackTap < 400) setBlackScreen(false)
            lastBlackTap = now
        }
    }

    private fun setBlackScreen(on: Boolean) {
        blackOverlay.visibility = if (on) View.VISIBLE else View.GONE
        // 黑屏时把屏幕亮度压到最低，并停掉预览渲染
        window.attributes = window.attributes.apply {
            screenBrightness = if (on) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        if (on) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            service?.detachPreview()
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            service?.attachPreview(previewView.surfaceProvider)
        }
    }
}