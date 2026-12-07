package com.local.motioncam

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.View
import android.widget.LinearLayout
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.QualitySelector
import androidx.core.content.ContextCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import java.util.Locale
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipDrawable
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider

class SettingsActivity : AppCompatActivity() {

    private lateinit var settings: Settings
    private lateinit var resolutionGroup: ChipGroup
    private lateinit var fpsGroup: ChipGroup
    private lateinit var limitGroup: ChipGroup
    private lateinit var estimateText: TextView
    private lateinit var estimateDetail: TextView
    private lateinit var storageInfo: TextView

    /** 当前镜头的能力，相机信息拿到之前为 null（此时所有选项都可选） */
    private var cameraInfo: CameraInfo? = null
    private var customChip: Chip? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        settings = Settings(this)

        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        resolutionGroup = findViewById(R.id.resolutionGroup)
        fpsGroup = findViewById(R.id.fpsGroup)
        limitGroup = findViewById(R.id.limitGroup)
        estimateText = findViewById(R.id.estimateText)
        estimateDetail = findViewById(R.id.estimateDetail)
        storageInfo = findViewById(R.id.storageInfo)

        buildQualityChips()
        buildLimitChips()
        setupSensitivity()
        setupSmartFilter()
        refreshEstimate()
        loadCameraCapabilities()
        setupRecording()
        setupAlerts()
        setupSchedule()
        setupRunning()
        setupLan()
        setupLock()
        setupAbout()
    }

    override fun onResume() {
        super.onResume()
        refreshRunningButtons()
    }

    // ---------------- 画质 ----------------

    private fun buildQualityChips() {
        resolutionGroup.removeAllViews()
        val supported = cameraInfo?.let { QualitySelector.getSupportedQualities(it) }
        Settings.Resolution.values().forEach { r ->
            val ok = supported == null || r.quality in supported
            resolutionGroup.addView(choiceChip(
                if (ok) r.label else r.label + getString(R.string.unsupported_suffix),
                checked = r == settings.resolution, enabled = ok
            ) {
                settings.resolution = r
                refreshEstimate()
            })
        }

        fpsGroup.removeAllViews()
        val ranges = cameraInfo?.supportedFrameRateRanges
        Settings.FPS_OPTIONS.forEach { fps ->
            val ok = ranges.isNullOrEmpty() || Settings.pickFrameRange(ranges, fps) != null
            fpsGroup.addView(choiceChip(
                getString(R.string.fps_fmt, fps) + if (ok) "" else getString(R.string.unsupported_suffix),
                checked = fps == settings.fps, enabled = ok
            ) {
                settings.fps = fps
                refreshEstimate()
            })
        }
    }

    /** 读取当前镜头支持的分辨率和帧率，把不支持的选项置灰 */
    private fun loadCameraCapabilities() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val selector = if (settings.frontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            cameraInfo = provider.availableCameraInfos.firstOrNull {
                try { selector.filter(listOf(it)).isNotEmpty() } catch (e: Exception) { false }
            }
            if (cameraInfo != null) buildQualityChips()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun refreshEstimate() {
        val r = settings.resolution
        val perHour = Settings.bytesPerHour(r, settings.fps)
        val mbps = (Settings.bitRateFor(r, settings.fps) + Settings.AUDIO_BIT_RATE) / 1_000_000.0
        estimateText.text = getString(R.string.estimate_fmt, ClipStore.formatSize(perHour))
        estimateDetail.text = getString(R.string.estimate_detail_fmt, mbps, ClipStore.formatSize(perHour * 24))
        refreshStorageInfo()
    }

    // ---------------- 存储上限 ----------------

    private fun buildLimitChips() {
        limitGroup.removeAllViews()
        val current = settings.limitMb
        val presetMb = Settings.LIMIT_OPTIONS_GB.map { it * 1024L }
        presetMb.forEach { mb ->
            limitGroup.addView(choiceChip(Settings.formatGb(mb), checked = mb == current) {
                applyLimit(mb)
            })
        }
        val isCustom = current !in presetMb
        val chip = choiceChip(
            if (isCustom) getString(R.string.custom_fmt, Settings.formatGb(current)) else getString(R.string.custom),
            checked = isCustom
        ) {}
        // 自定义需要先输入数值，点击时弹窗而不是直接切换选中状态
        chip.setOnCheckedChangeListener(null)
        chip.setOnClickListener { showCustomLimitDialog() }
        customChip = chip
        limitGroup.addView(chip)
    }

    private fun applyLimit(mb: Long) {
        settings.limitMb = mb
        refreshStorageInfo()
    }

    private fun showCustomLimitDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            hint = getString(R.string.custom_limit_hint)
            setText(Settings.formatGb(settings.limitMb).removeSuffix(" GB"))
            setSelection(text.length)
        }
        val box = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.custom_limit_title)
            .setView(box)
            .setPositiveButton(R.string.ok) { _, _ ->
                val gb = input.text.toString().trim().toDoubleOrNull()
                if (gb == null || gb <= 0) {
                    Toast.makeText(this, R.string.custom_limit_invalid, Toast.LENGTH_SHORT).show()
                } else {
                    applyLimit((gb * 1024).toLong())
                }
                buildLimitChips()
            }
            .setNegativeButton(R.string.cancel) { _, _ -> buildLimitChips() }
            .setOnCancelListener { buildLimitChips() }
            .show()
    }

    private fun refreshStorageInfo() {
        val limit = settings.limitBytes
        val free = ClipStore.freeBytes(this)
        val used = ClipStore.totalBytes(this)
        val hours = limit.toDouble() / Settings.bytesPerHour(settings.resolution, settings.fps)
        var text = getString(
            R.string.storage_info_fmt,
            ClipStore.formatSize(limit),
            getString(R.string.hours_fmt, hours),
            ClipStore.formatSize(used),
            ClipStore.formatSize(free)
        )
        if (limit > used + free) text += getString(R.string.storage_warn_fmt)
        storageInfo.text = text
    }

    // ---------------- 灵敏度 ----------------

    private fun setupSensitivity() {
        val label = findViewById<TextView>(R.id.sensitivityLabel)
        val slider = findViewById<Slider>(R.id.sensitivitySlider)
        slider.value = settings.sensitivity.toFloat()
        label.text = getString(R.string.sensitivity_fmt, settings.sensitivity)
        slider.addOnChangeListener { _, value, _ ->
            settings.sensitivity = value.toInt()
            label.text = getString(R.string.sensitivity_fmt, value.toInt())
        }
    }

    private fun switch(id: Int, value: Boolean, onChange: (Boolean) -> Unit): MaterialSwitch =
        findViewById<MaterialSwitch>(id).apply {
            isChecked = value
            setOnCheckedChangeListener { _, v -> onChange(v) }
        }

    // ---------------- 识别人和宠物 ----------------

    private fun setupSmartFilter() {
        val group = findViewById<ChipGroup>(R.id.detectThresholdGroup)
        fun buildChips() {
            group.removeAllViews()
            val names = listOf(R.string.detect_very_loose, R.string.detect_loose, R.string.detect_normal, R.string.detect_strict)
            Settings.DETECT_OPTIONS.forEachIndexed { i, percent ->
                group.addView(choiceChip(getString(names[i]), checked = percent == settings.detectThreshold) {
                    settings.detectThreshold = percent
                })
            }
            // 关掉识别时，严格程度和目标不可选
            group.isEnabled = settings.smartFilter
            group.alpha = if (settings.smartFilter) 1f else 0.45f
        }
        val targets = findViewById<ChipGroup>(R.id.detectTargetsGroup)
        // 注意：MaterialSwitch 的监听是"替换"而不是"追加"，这个开关只能在一处设置监听
        switch(R.id.smartFilterSwitch, settings.smartFilter) {
            settings.smartFilter = it
            buildChips()
            targets.isEnabled = it
            targets.alpha = if (it) 1f else 0.45f
        }
        buildChips()
        setupDetectTargets()
    }

    /** 识别目标：人 和 宠物 分别勾选，至少留一个 */
    private fun setupDetectTargets() {
        val group = findViewById<ChipGroup>(R.id.detectTargetsGroup)
        group.addView(toggleChip(getString(R.string.detect_target_person), settings.detectPerson) { on ->
            if (!on && !settings.detectPet) return@toggleChip false
            settings.detectPerson = on
            true
        })
        group.addView(toggleChip(getString(R.string.detect_target_pet), settings.detectPet) { on ->
            if (!on && !settings.detectPerson) return@toggleChip false
            settings.detectPet = on
            true
        })
        // 关掉识别时，目标不可选（开关变化由 setupSmartFilter 里的监听同步）
        group.isEnabled = settings.smartFilter
        group.alpha = if (settings.smartFilter) 1f else 0.45f
    }

    /** 可单独勾选和取消的标签；onToggle 返回 false 表示不接受这次切换，改回去 */
    private fun toggleChip(text: String, checked: Boolean, onToggle: (Boolean) -> Boolean): Chip =
        Chip(this).apply {
            setChipDrawable(ChipDrawable.createFromAttributes(
                this@SettingsActivity, null, 0, com.google.android.material.R.style.Widget_Material3_Chip_Filter
            ))
            this.text = text
            isCheckable = true
            isCheckedIconVisible = true
            isChecked = checked
            var guard = false
            setOnCheckedChangeListener { _, v ->
                if (guard) return@setOnCheckedChangeListener
                if (!onToggle(v)) {
                    guard = true
                    isChecked = !v
                    guard = false
                }
            }
        }

    // ---------------- 关于 ----------------

    private fun setupAbout() {
        val pkg = packageManager.getPackageInfo(packageName, 0)
        @Suppress("DEPRECATION")
        val code = if (Build.VERSION.SDK_INT >= 28) pkg.longVersionCode else pkg.versionCode.toLong()
        val version = getString(R.string.about_version_fmt, pkg.versionName, code)
        val text = findViewById<TextView>(R.id.versionText)
        text.text = listOf(
            version,
            getString(R.string.about_build_fmt, BuildConfig.BUILD_TIME),
            getString(R.string.about_model),
        ).joinToString("\n")
        // 点一下复制版本号，反馈问题时方便说明
        text.setOnClickListener {
            val clipboard = getSystemService(android.content.ClipboardManager::class.java)
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("version", version))
            Toast.makeText(this, R.string.about_copied, Toast.LENGTH_SHORT).show()
        }
        findViewById<MaterialButton>(R.id.githubButton).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/CharlesWu123/MotionCam")))
            } catch (_: Exception) {
                Toast.makeText(this, R.string.about_github, Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ---------------- 录像 ----------------

    private fun setupRecording() {
        val group = findViewById<ChipGroup>(R.id.preRollGroup)
        Settings.PRE_ROLL_OPTIONS.forEach { sec ->
            val label = if (sec == 0) getString(R.string.off) else getString(R.string.seconds_fmt, sec)
            group.addView(choiceChip(label, checked = sec == settings.preRollSec) { settings.preRollSec = sec })
        }
        switch(R.id.watermarkSwitch, settings.watermark) { settings.watermark = it }
        switch(R.id.showBoxSwitch, settings.showBox) { settings.showBox = it }
    }

    // ---------------- 提醒 ----------------

    private fun setupAlerts() {
        switch(R.id.notifySwitch, settings.alertNotify) { settings.alertNotify = it }
        switch(R.id.vibrateSwitch, settings.alertVibrate) { settings.alertVibrate = it }
        switch(R.id.soundSwitch, settings.alertSound) { settings.alertSound = it }
    }

    // ---------------- 定时布防 ----------------

    private fun setupSchedule() {
        val start = findViewById<MaterialButton>(R.id.scheduleStartButton)
        val end = findViewById<MaterialButton>(R.id.scheduleEndButton)
        val hint = findViewById<TextView>(R.id.scheduleHint)
        fun refresh() {
            start.text = getString(R.string.schedule_start_fmt, hm(settings.scheduleStart))
            end.text = getString(R.string.schedule_end_fmt, hm(settings.scheduleEnd))
            hint.text = getString(
                if (settings.scheduleStart > settings.scheduleEnd) R.string.schedule_hint_overnight else R.string.schedule_hint
            )
            start.isEnabled = settings.scheduleEnabled
            end.isEnabled = settings.scheduleEnabled
        }
        fun pick(current: Int, apply: (Int) -> Unit) {
            val picker = MaterialTimePicker.Builder()
                .setTimeFormat(TimeFormat.CLOCK_24H)
                .setHour(current / 60)
                .setMinute(current % 60)
                .build()
            picker.addOnPositiveButtonClickListener {
                apply(picker.hour * 60 + picker.minute)
                refresh()
            }
            picker.show(supportFragmentManager, "time")
        }
        switch(R.id.scheduleSwitch, settings.scheduleEnabled) {
            settings.scheduleEnabled = it
            refresh()
        }
        start.setOnClickListener { pick(settings.scheduleStart) { settings.scheduleStart = it } }
        end.setOnClickListener { pick(settings.scheduleEnd) { settings.scheduleEnd = it } }
        refresh()
    }

    private fun hm(minute: Int) = String.format(Locale.US, "%02d:%02d", minute / 60, minute % 60)

    // ---------------- 长时间运行 ----------------

    private fun setupRunning() {
        switch(R.id.thermalSwitch, settings.thermalProtect) { settings.thermalProtect = it }
        switch(R.id.lowBatterySwitch, settings.lowBatteryProtect) { settings.lowBatteryProtect = it }
        findViewById<MaterialButton>(R.id.runLogButton).setOnClickListener { showRunLog() }
        switch(R.id.recoverSwitch, settings.autoRecover) { settings.autoRecover = it }
        switch(R.id.bootSwitch, settings.autoStartOnBoot) { settings.autoStartOnBoot = it }
        findViewById<MaterialButton>(R.id.overlayButton).setOnClickListener {
            if (Build.VERSION.SDK_INT >= 23) {
                startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        }
        findViewById<MaterialButton>(R.id.batteryButton).setOnClickListener {
            if (Build.VERSION.SDK_INT >= 23) {
                @SuppressLint("BatteryLife")
                val i = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                try { startActivity(i) } catch (_: Exception) {
                    startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }
        }
    }

    private fun showRunLog() {
        val entries = RunLog.read(this)
        val text = if (entries.isEmpty()) getString(R.string.run_log_empty)
        else entries.joinToString("\n") { RunLog.format(it) }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val view = TextView(this).apply {
            this.text = text
            textSize = 12f
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(pad, pad / 2, pad, 0)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.run_log_title)
            .setView(android.widget.ScrollView(this).apply { addView(view) })
            .setPositiveButton(R.string.ok, null)
            .setNeutralButton(R.string.run_log_clear) { _, _ -> RunLog.clear(this) }
            .show()
    }

    private fun refreshRunningButtons() {
        if (Build.VERSION.SDK_INT < 23) return
        val overlay = findViewById<MaterialButton>(R.id.overlayButton)
        val granted = android.provider.Settings.canDrawOverlays(this)
        overlay.text = getString(if (granted) R.string.overlay_granted else R.string.grant_overlay)
        overlay.isEnabled = !granted
        val battery = findViewById<MaterialButton>(R.id.batteryButton)
        val ignoring = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        battery.text = getString(if (ignoring) R.string.battery_opt_ignored else R.string.ignore_battery_opt)
        battery.isEnabled = !ignoring
    }

    // ---------------- 局域网查看 ----------------

    private fun setupLan() {
        val info = findViewById<TextView>(R.id.lanInfo)
        fun refresh() {
            val ip = LanServer.localIp()
            info.visibility = if (settings.lanEnabled) View.VISIBLE else View.GONE
            info.text = if (ip == null) getString(R.string.lan_no_wifi)
            else getString(R.string.lan_info_fmt, "http://$ip:${LanServer.PORT}", settings.lanKey)
        }
        switch(R.id.lanSwitch, settings.lanEnabled) {
            settings.lanEnabled = it
            refresh()
        }
        findViewById<MaterialButton>(R.id.lanKeyButton).setOnClickListener {
            settings.lanKey = Settings.newLanKey()
            refresh()
            Toast.makeText(this, R.string.lan_key_changed, Toast.LENGTH_SHORT).show()
        }
        refresh()
    }

    // ---------------- 应用锁 ----------------

    private fun setupLock() {
        val sw = findViewById<MaterialSwitch>(R.id.pinSwitch)
        val change = findViewById<MaterialButton>(R.id.pinChangeButton)
        sw.isChecked = settings.pinHash != null
        change.isEnabled = sw.isChecked
        sw.setOnCheckedChangeListener { _, on ->
            if (on && settings.pinHash == null) {
                askNewPin { ok ->
                    sw.isChecked = ok
                    change.isEnabled = ok
                }
            } else if (!on) {
                settings.pinHash = null
                change.isEnabled = false
            }
        }
        change.setOnClickListener { askNewPin {} }
    }

    private fun askNewPin(done: (Boolean) -> Unit) {
        val pad = (20 * resources.displayMetrics.density).toInt()
        fun field(hint: Int) = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            setHint(hint)
            filters = arrayOf(android.text.InputFilter.LengthFilter(8))
        }
        val first = field(R.string.pin_new)
        val second = field(R.string.pin_repeat)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(first)
            addView(second)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.pin_set_title)
            .setView(box)
            .setPositiveButton(R.string.ok) { _, _ ->
                val a = first.text.toString()
                if (a.length < 4 || a != second.text.toString()) {
                    Toast.makeText(this, R.string.pin_invalid, Toast.LENGTH_LONG).show()
                    done(settings.pinHash != null)
                } else {
                    settings.pinHash = Settings.hashPin(a)
                    (application as App).unlocked = true
                    Toast.makeText(this, R.string.pin_saved, Toast.LENGTH_SHORT).show()
                    done(true)
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ -> done(settings.pinHash != null) }
            .setOnCancelListener { done(settings.pinHash != null) }
            .show()
    }

    private fun choiceChip(text: String, checked: Boolean, enabled: Boolean = true, onChecked: () -> Unit): Chip =
        Chip(this).apply {
            setChipDrawable(ChipDrawable.createFromAttributes(
                this@SettingsActivity, null, 0, com.google.android.material.R.style.Widget_Material3_Chip_Filter
            ))
            this.text = text
            isCheckable = true
            isCheckedIconVisible = true
            isChecked = checked
            isEnabled = enabled
            setOnCheckedChangeListener { _, isChecked -> if (isChecked) onChecked() }
        }
}
