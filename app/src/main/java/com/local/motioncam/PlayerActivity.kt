package com.local.motioncam

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/** 播放器：倍速、逐帧、上一段/下一段，以及锁定、导出、删除当前片段 */
class PlayerActivity : AppCompatActivity() {

    private lateinit var video: VideoView
    private lateinit var seekBar: SeekBar
    private lateinit var posText: TextView
    private lateinit var durText: TextView
    private lateinit var playButton: MaterialButton
    private lateinit var speedButton: MaterialButton
    private lateinit var lockButton: MaterialButton
    private lateinit var titleText: TextView
    private lateinit var sub: TextView

    private var playlist: MutableList<String> = mutableListOf()
    private var index = 0
    private var player: MediaPlayer? = null
    private lateinit var settings: Settings
    private var speedIdx = 1
    private var frameMs = 33
    private var userSeeking = false
    private val handler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    private val progress = object : Runnable {
        override fun run() {
            if (!userSeeking && player != null) {
                seekBar.progress = video.currentPosition
                posText.text = fmt(video.currentPosition)
            }
            handler.postDelayed(this, 200)
        }
    }

    /** 运动框每 33 ms 刷新一次（跟着视频帧走），比进度条刷新频繁得多，框才不会一跳一跳 */
    private val boxTick = object : Runnable {
        override fun run() {
            if (player != null) boxView.show(boxAt(video.currentPosition.toLong()))
            handler.postDelayed(this, BOX_INTERVAL_MS)
        }
    }

    /** 当前片段的运动框（已换算到录像画面坐标），按时间排序 */
    private var marks: List<Pair<Long, FloatArray>> = emptyList()
    private lateinit var boxView: MotionBoxView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        settings = Settings(this)
        playlist = (intent.getStringArrayExtra(EXTRA_PLAYLIST)?.toMutableList()
            ?: listOfNotNull(intent.getStringExtra(EXTRA_PATH)).toMutableList())
        index = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, maxOf(0, playlist.size - 1))
        if (playlist.isEmpty()) {
            finish()
            return
        }

        video = findViewById(R.id.videoView)
        seekBar = findViewById(R.id.seekBar)
        posText = findViewById(R.id.posText)
        durText = findViewById(R.id.durText)
        playButton = findViewById(R.id.playButton)
        speedButton = findViewById(R.id.speedButton)
        lockButton = findViewById(R.id.lockButton)
        titleText = findViewById(R.id.playerTitle)
        sub = findViewById(R.id.playerSub)
        boxView = findViewById(R.id.motionBox)
        // 没开「回放时显示检测框」就完全不画框，也不启动刷新，省电省事
        if (settings.showBox) handler.post(boxTick) else boxView.visibility = View.GONE
        // 运动框覆盖层跟随视频画面的实际大小（两者都居中）
        video.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val lp = boxView.layoutParams
            if (lp.width != v.width || lp.height != v.height) {
                lp.width = v.width
                lp.height = v.height
                boxView.layoutParams = lp
            }
        }

        findViewById<MaterialButton>(R.id.backButton).setOnClickListener { finish() }
        playButton.setOnClickListener { if (video.isPlaying) pause() else play() }
        speedButton.setOnClickListener {
            speedIdx = (speedIdx + 1) % SPEEDS.size
            applySpeed()
        }
        findViewById<MaterialButton>(R.id.framePrevButton).setOnClickListener { stepFrame(-1) }
        findViewById<MaterialButton>(R.id.frameNextButton).setOnClickListener { stepFrame(1) }
        findViewById<MaterialButton>(R.id.prevClipButton).setOnClickListener { open(index - 1) }
        findViewById<MaterialButton>(R.id.nextClipButton).setOnClickListener { open(index + 1) }
        lockButton.setOnClickListener { toggleLock() }
        findViewById<MaterialButton>(R.id.exportButton).setOnClickListener { export() }
        findViewById<MaterialButton>(R.id.deleteButton).setOnClickListener { confirmDelete() }

        // 点画面显示/隐藏控制栏
        val bars = listOf(findViewById<View>(R.id.topBar), findViewById(R.id.bottomBar))
        video.setOnClickListener {
            val show = bars[0].visibility != View.VISIBLE
            bars.forEach { it.visibility = if (show) View.VISIBLE else View.GONE }
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser) posText.text = fmt(p)
            }
            override fun onStartTrackingTouch(s: SeekBar) { userSeeking = true }
            override fun onStopTrackingTouch(s: SeekBar) {
                userSeeking = false
                seekTo(s.progress)
            }
        })
        video.setOnPreparedListener { mp ->
            player = mp
            seekBar.max = video.duration
            durText.text = fmt(video.duration)
            applySpeed()
            play()
        }
        video.setOnCompletionListener { playButton.setIconResource(R.drawable.ic_play) }
        video.setOnErrorListener { _, _, _ ->
            sub.setText(R.string.play_error)
            true
        }
        open(index)
        handler.post(progress)
    }

    override fun onPause() {
        super.onPause()
        if (::video.isInitialized && video.isPlaying) pause()
        // 退到后台就不用再算框的位置了
        handler.removeCallbacks(boxTick)
    }

    override fun onResume() {
        super.onResume()
        if (settings.showBox && ::boxView.isInitialized) {
            handler.removeCallbacks(boxTick)
            handler.post(boxTick)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        io.shutdown()
    }

    private fun current() = File(playlist[index])

    private fun open(i: Int) {
        if (i !in playlist.indices) {
            Toast.makeText(this, if (i < 0) R.string.no_prev_clip else R.string.no_next_clip, Toast.LENGTH_SHORT).show()
            return
        }
        index = i
        player = null
        val f = current()
        titleText.text = ClipStore.displayTime(f)
        sub.text = getString(R.string.player_sub_fmt, index + 1, playlist.size, ClipStore.formatSize(f.length()))
        updateLockIcon()
        frameMs = readFrameMs(f)
        marks = emptyList()
        boxView.show(null)
        io.execute {
            val m = loadMarks(f)
            runOnUiThread { if (index in playlist.indices && current() == f) marks = m }
        }
        video.setVideoURI(Uri.fromFile(f))
    }

    /** 读取保存时记录的运动框，换算到录像画面坐标 */
    private fun loadMarks(f: File): List<Pair<Long, FloatArray>> {
        val meta = ClipMeta.read(f) ?: return emptyList()
        if (meta.marks.isEmpty()) return emptyList()
        val r = MediaMetadataRetriever()
        val aspect = try {
            r.setDataSource(f.absolutePath)
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toFloat() ?: 0f
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toFloat() ?: 0f
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0
            if (w <= 0f || h <= 0f) return emptyList()
            if (rot == 90 || rot == 270) h / w else w / h
        } catch (e: Exception) {
            return emptyList()
        } finally {
            r.release()
        }
        return meta.marks.mapNotNull { m ->
            BoxMapper.toVideo(m.box, meta.rotation, meta.analysisAspect, aspect)?.let { m.t to it }
        }.sortedBy { it.first }
    }

    /**
     * 当前播放位置对应的运动框。相邻两条记录之间做线性插值，框是连续移动的；
     * 记录只在有移动时存在，超出范围就隐藏。
     */
    private fun boxAt(posMs: Long): FloatArray? {
        val list = marks
        if (list.isEmpty()) return null
        if (posMs < list.first().first - BOX_LEAD_MS) return null
        if (posMs > list.last().first + BOX_TAIL_MS) return null
        if (posMs <= list.first().first) return list.first().second
        if (posMs >= list.last().first) return list.last().second

        var lo = 0
        var hi = list.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (list[mid].first <= posMs) lo = mid else hi = mid
        }
        val (t0, b0) = list[lo]
        val (t1, b1) = list[hi]
        val span = (t1 - t0).toFloat()
        if (span <= 0f) return b1
        // 两条记录之间隔太久说明中间没动（片段合并了），不画框
        if (span > BOX_MAX_GAP_MS) return null
        val k = ((posMs - t0) / span).coerceIn(0f, 1f)
        return FloatArray(4) { b0[it] + (b1[it] - b0[it]) * k }
    }

    private fun play() {
        video.start()
        playButton.setIconResource(R.drawable.ic_pause)
    }

    private fun pause() {
        video.pause()
        playButton.setIconResource(R.drawable.ic_play)
    }

    private fun applySpeed() {
        val speed = SPEEDS[speedIdx]
        speedButton.text = if (speed % 1f == 0f) "${speed.toInt()}x" else "${speed}x"
        val mp = player ?: return
        val wasPlaying = video.isPlaying
        try {
            mp.playbackParams = mp.playbackParams.setSpeed(speed)
            // 设置倍速会让暂停中的播放器开始播放，保持原状态
            if (!wasPlaying) pause() else playButton.setIconResource(R.drawable.ic_pause)
        } catch (_: Exception) {
        }
    }

    /** 逐帧：先暂停，再精确跳到前/后一帧 */
    private fun stepFrame(dir: Int) {
        if (player == null) return
        pause()
        seekTo((video.currentPosition + dir * frameMs).coerceIn(0, video.duration))
    }

    private fun seekTo(ms: Int) {
        val mp = player
        try {
            if (mp != null && Build.VERSION.SDK_INT >= 26) mp.seekTo(ms.toLong(), MediaPlayer.SEEK_CLOSEST)
            else video.seekTo(ms)
        } catch (_: IllegalStateException) {
            // VideoView 在页面不可见时会释放播放器，回来后新的还没准备好：忽略这次拖动
            player = null
        }
        seekBar.progress = ms
        posText.text = fmt(ms)
    }

    private fun readFrameMs(f: File): Int {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(f.absolutePath)
            (0 until ex.trackCount).map { ex.getTrackFormat(it) }
                .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                ?.takeIf { it.containsKey(MediaFormat.KEY_FRAME_RATE) }
                ?.getInteger(MediaFormat.KEY_FRAME_RATE)?.takeIf { it > 0 }
                ?.let { 1000 / it } ?: 33
        } catch (e: Exception) {
            33
        } finally {
            ex.release()
        }
    }

    private fun updateLockIcon() {
        val locked = ClipStore.isLocked(this, current())
        lockButton.setIconResource(if (locked) R.drawable.ic_lock else R.drawable.ic_lock_open)
        lockButton.iconTint = android.content.res.ColorStateList.valueOf(
            if (locked) 0xFFFFB74D.toInt() else 0xFFFFFFFF.toInt()
        )
    }

    private fun toggleLock() {
        val f = current()
        val lock = !ClipStore.isLocked(this, f)
        ClipStore.setLocked(this, listOf(f), lock)
        updateLockIcon()
        Toast.makeText(this, if (lock) R.string.lock_on else R.string.lock_off, Toast.LENGTH_SHORT).show()
    }

    private fun export() {
        val f = current()
        val app = applicationContext
        Toast.makeText(this, getString(R.string.exporting_fmt, 1), Toast.LENGTH_SHORT).show()
        io.execute {
            val ok = ClipStore.exportToGallery(app, f)
            runOnUiThread {
                Toast.makeText(app, if (ok) getString(R.string.exported_fmt, 1) else getString(R.string.export_failed),
                    Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun confirmDelete() {
        val f = current()
        var msg = getString(R.string.delete_confirm_fmt, 1, ClipStore.formatSize(f.length()))
        if (ClipStore.isLocked(this, f)) msg += getString(R.string.delete_locked_warn_fmt, 1)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete)
            .setMessage(msg)
            .setPositiveButton(R.string.delete) { _, _ ->
                video.stopPlayback()
                ClipStore.delete(this, listOf(f))
                playlist.removeAt(index)
                if (playlist.isEmpty()) finish() else open(index.coerceAtMost(playlist.size - 1))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun fmt(ms: Int): String {
        val s = ms / 1000
        return String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
    }

    companion object {
        const val EXTRA_PATH = "path"
        const val EXTRA_PLAYLIST = "playlist"
        const val EXTRA_INDEX = "index"
        private val SPEEDS = floatArrayOf(0.5f, 1f, 2f, 4f, 8f)
        /** 运动框刷新间隔，约 30 帧/秒 */
        private const val BOX_INTERVAL_MS = 33L
        /** 第一条记录之前、最后一条记录之后仍然显示框的宽限时间 */
        private const val BOX_LEAD_MS = 150L
        /** 相邻两条运动记录超过这个间隔就不插值 */
        private const val BOX_MAX_GAP_MS = 500L
        private const val BOX_TAIL_MS = 300L
    }
}
