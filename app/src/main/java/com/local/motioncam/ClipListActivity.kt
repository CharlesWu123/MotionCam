package com.local.motioncam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.ActionMode
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipDrawable
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 录像回放：按日期切换，顶部时间轴显示当天所有片段；
 * 点击播放；长按或点右上角进入多选，可全选、锁定、导出到相册、批量删除。
 */
class ClipListActivity : AppCompatActivity() {

    private lateinit var adapter: ClipAdapter
    private lateinit var emptyView: View
    private lateinit var summaryText: TextView
    private lateinit var dateGroup: ChipGroup
    private lateinit var timeline: TimelineView
    private lateinit var list: RecyclerView
    private var actionMode: ActionMode? = null

    private var allClips: List<File> = emptyList()
    private var selectedDay: String? = null
    private var locked: Set<String> = emptySet()

    private val loader = Executors.newFixedThreadPool(2)
    private val thumbs = LruCache<String, Bitmap>(60)
    /** 片段时长（毫秒），读取后缓存 */
    private val durations = HashMap<String, Long>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_clip_list)
        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)
        toolbar.setNavigationOnClickListener { finish() }

        emptyView = findViewById(R.id.emptyView)
        summaryText = findViewById(R.id.summaryText)
        dateGroup = findViewById(R.id.dateGroup)
        timeline = findViewById(R.id.timeline)
        list = findViewById(R.id.clipList)
        adapter = ClipAdapter()
        list.layoutManager = GridLayoutManager(this, 2)
        list.adapter = adapter
        timeline.onItemClick = { key ->
            val pos = adapter.indexOf(key as File)
            if (pos >= 0) list.smoothScrollToPosition(pos)
            adapter.flash(pos)
        }
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    override fun onDestroy() {
        super.onDestroy()
        loader.shutdownNow()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.clip_list, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.action_select) {
            startSelection(null)
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun reload() {
        allClips = ClipStore.list(this)
        locked = ClipStore.lockedNames(this)
        val days = allClips.map { ClipStore.dayKey(it) }.distinct()
        if (selectedDay !in days) selectedDay = days.firstOrNull()

        dateGroup.removeAllViews()
        days.forEach { day ->
            val count = allClips.count { ClipStore.dayKey(it) == day }
            dateGroup.addView(Chip(this).apply {
                setChipDrawable(ChipDrawable.createFromAttributes(
                    this@ClipListActivity, null, 0, com.google.android.material.R.style.Widget_Material3_Chip_Filter
                ))
                text = getString(R.string.day_chip_fmt, formatDay(day), count)
                isCheckable = true
                isChecked = day == selectedDay
                setOnCheckedChangeListener { _, checked ->
                    if (checked && selectedDay != day) {
                        selectedDay = day
                        actionMode?.finish()
                        showDay()
                    }
                }
            })
        }
        summaryText.text = getString(
            R.string.clips_summary_fmt, allClips.size, ClipStore.formatSize(allClips.sumOf { it.length() }),
            locked.size
        )
        showDay()
        if (allClips.isEmpty()) actionMode?.finish()
    }

    private fun dayClips() = allClips.filter { ClipStore.dayKey(it) == selectedDay }

    private fun showDay() {
        val clips = dayClips()
        adapter.submit(clips)
        emptyView.visibility = if (clips.isEmpty()) View.VISIBLE else View.GONE
        refreshTimeline()
    }

    private fun refreshTimeline() {
        timeline.items = dayClips().mapNotNull { f ->
            val start = ClipStore.startDate(f) ?: return@mapNotNull null
            val dur = (durations[f.absolutePath] ?: 30_000L) / 60_000f
            TimelineView.Item(TimelineView.minuteOfDay(start.time), dur, f.name in locked, f)
        }
    }

    private fun formatDay(key: String): String =
        if (key.length == 8) "${key.substring(4, 6).toInt()}月${key.substring(6, 8).toInt()}日" else key

    // ---------------- 多选 ----------------

    private fun startSelection(first: File?) {
        if (actionMode == null) actionMode = startSupportActionMode(selectionCallback)
        first?.let { adapter.toggle(it) }
        updateSelectionTitle()
    }

    private fun updateSelectionTitle() {
        actionMode?.title = getString(R.string.selected_fmt, adapter.selected.size)
    }

    private val selectionCallback = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            mode.menuInflater.inflate(R.menu.clip_selection, menu)
            adapter.selecting = true
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            val files = adapter.selected.toList()
            when (item.itemId) {
                R.id.action_select_all -> {
                    adapter.toggleAll()
                    updateSelectionTitle()
                }
                R.id.action_lock -> if (files.isNotEmpty()) {
                    // 选中的全部已锁定则解锁，否则全部锁定
                    val lock = !files.all { it.name in locked }
                    ClipStore.setLocked(this@ClipListActivity, files, lock)
                    Toast.makeText(this@ClipListActivity,
                        getString(if (lock) R.string.locked_fmt else R.string.unlocked_fmt, files.size),
                        Toast.LENGTH_SHORT).show()
                    mode.finish()
                    reload()
                }
                R.id.action_export -> if (files.isNotEmpty()) export(files)
                R.id.action_delete -> confirmDelete(files)
            }
            return true
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            adapter.selecting = false
            actionMode = null
        }
    }

    private fun confirmDelete(files: List<File>) {
        if (files.isEmpty()) return
        val lockedCount = files.count { it.name in locked }
        var msg = getString(R.string.delete_confirm_fmt, files.size, ClipStore.formatSize(files.sumOf { it.length() }))
        if (lockedCount > 0) msg += getString(R.string.delete_locked_warn_fmt, lockedCount)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete)
            .setMessage(msg)
            .setPositiveButton(R.string.delete) { _, _ ->
                val n = ClipStore.delete(this, files)
                Toast.makeText(this, getString(R.string.deleted_fmt, n), Toast.LENGTH_SHORT).show()
                actionMode?.finish()
                reload()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun export(files: List<File>) {
        if (Build.VERSION.SDK_INT < 29 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
            return
        }
        Toast.makeText(this, getString(R.string.exporting_fmt, files.size), Toast.LENGTH_SHORT).show()
        actionMode?.finish()
        val app = applicationContext
        loader.execute {
            val ok = files.count { ClipStore.exportToGallery(app, it) }
            runOnUiThread {
                Toast.makeText(app, getString(R.string.exported_fmt, ok), Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------------- 列表 ----------------

    private inner class ClipAdapter : RecyclerView.Adapter<ClipAdapter.Holder>() {

        private var items: List<File> = emptyList()
        val selected = LinkedHashSet<File>()
        private var flashPos = -1

        var selecting = false
            set(v) {
                field = v
                if (!v) selected.clear()
                notifyDataSetChanged()
            }

        fun submit(list: List<File>) {
            items = list
            selected.retainAll(list.toSet())
            notifyDataSetChanged()
        }

        fun indexOf(f: File) = items.indexOf(f)

        /** 从时间轴跳转时短暂高亮 */
        fun flash(pos: Int) {
            if (pos < 0) return
            flashPos = pos
            notifyItemChanged(pos)
            list.postDelayed({ flashPos = -1; notifyItemChanged(pos) }, 1200)
        }

        fun toggle(f: File) {
            if (!selected.remove(f)) selected.add(f)
            notifyItemChanged(items.indexOf(f))
        }

        /** 已全选时取消全选，否则全选 */
        fun toggleAll() {
            if (selected.size == items.size) selected.clear() else selected.addAll(items)
            notifyDataSetChanged()
        }

        inner class Holder(v: View) : RecyclerView.ViewHolder(v) {
            val card: MaterialCardView = v.findViewById(R.id.card)
            val thumb: ImageView = v.findViewById(R.id.thumb)
            val overlay: View = v.findViewById(R.id.selectedOverlay)
            val check: ImageView = v.findViewById(R.id.checkIcon)
            val lock: ImageView = v.findViewById(R.id.lockBadge)
            val duration: TextView = v.findViewById(R.id.durationBadge)
            val time: TextView = v.findViewById(R.id.clipTime)
            val info: TextView = v.findViewById(R.id.clipInfo)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
            LayoutInflater.from(parent.context).inflate(R.layout.item_clip, parent, false)
        )

        override fun getItemCount() = items.size

        override fun onBindViewHolder(h: Holder, position: Int) {
            val f = items[position]
            val isSelected = f in selected
            h.time.text = ClipStore.displayTime(f).substringAfter(' ')
            h.info.text = ClipStore.formatSize(f.length())
            h.lock.visibility = if (f.name in locked) View.VISIBLE else View.GONE
            h.overlay.visibility = if (isSelected) View.VISIBLE else View.GONE
            h.check.visibility = if (isSelected) View.VISIBLE else View.GONE
            h.card.strokeWidth = if (isSelected || position == flashPos) (2 * resources.displayMetrics.density).toInt() else 0
            h.card.alpha = if (selecting && !isSelected) 0.75f else 1f
            bindMedia(h, f)

            h.itemView.setOnClickListener {
                if (selecting) {
                    toggle(f)
                    updateSelectionTitle()
                } else {
                    val day = items.map { it.absolutePath }.toTypedArray()
                    startActivity(Intent(this@ClipListActivity, PlayerActivity::class.java)
                        .putExtra(PlayerActivity.EXTRA_PLAYLIST, day)
                        .putExtra(PlayerActivity.EXTRA_INDEX, position))
                }
            }
            h.itemView.setOnLongClickListener { startSelection(f); true }
        }

        /** 缩略图和时长在后台线程读取，读完缓存 */
        private fun bindMedia(h: Holder, f: File) {
            val key = f.absolutePath
            h.thumb.tag = key
            val bmp = thumbs.get(key)
            h.thumb.setImageBitmap(bmp)
            h.duration.text = durations[key]?.let { formatDuration(it) } ?: "--:--"
            if (bmp != null && durations.containsKey(key)) return
            loader.execute {
                val (b, d) = readMedia(f)
                runOnUiThread {
                    if (b != null) thumbs.put(key, b)
                    val first = !durations.containsKey(key)
                    durations[key] = d
                    if (h.thumb.tag == key) {
                        h.thumb.setImageBitmap(b)
                        h.duration.text = formatDuration(d)
                    }
                    if (first) refreshTimeline()
                }
            }
        }
    }

    private fun formatDuration(ms: Long): String {
        val s = ms / 1000
        return String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
    }

    private fun readMedia(f: File): Pair<Bitmap?, Long> {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(f.absolutePath)
            val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
            val frameAt = minOf(1_000_000L, ms * 1000 / 2)
            val bmp = if (Build.VERSION.SDK_INT >= 27) {
                r.getScaledFrameAtTime(frameAt, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 270)
            } else {
                r.getFrameAtTime(frameAt)?.let { Bitmap.createScaledBitmap(it, 480, it.height * 480 / it.width, true) }
            }
            bmp to ms
        } catch (e: Exception) {
            null to 0L
        } finally {
            r.release()
        }
    }
}
