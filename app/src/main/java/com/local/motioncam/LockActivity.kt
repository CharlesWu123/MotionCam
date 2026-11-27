package com.local.motioncam

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton

/**
 * 应用锁：输入 PIN 解锁，返回键只能退到桌面。
 * 连续输错 5 次后锁定 30 秒，之后每错一次锁定时间翻倍（最长 1 小时），计数存在设置里，杀进程也不会清零。
 */
class LockActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var settings: Settings
    private lateinit var input: EditText
    private lateinit var error: TextView
    private lateinit var button: MaterialButton

    private val countdown = object : Runnable {
        override fun run() {
            if (refreshLockout()) handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_lock)
        settings = Settings(this)
        input = findViewById(R.id.pinInput)
        error = findViewById(R.id.pinError)
        button = findViewById(R.id.unlockButton)
        val stored = settings.pinHash
        if (stored == null) {
            unlock()
            return
        }
        button.setOnClickListener { submit(stored) }
        input.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_DONE) { submit(stored); true } else false
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { moveTaskToBack(true) }
        })
        handler.post(countdown)
    }

    private fun submit(stored: String) {
        if (refreshLockout()) return
        if (Settings.checkPin(input.text.toString(), stored)) {
            settings.pinFailures = 0
            settings.pinLockedUntil = 0L
            unlock()
            return
        }
        val failures = settings.pinFailures + 1
        settings.pinFailures = failures
        val lockMs = Settings.pinLockoutMs(failures)
        input.text.clear()
        if (lockMs > 0) {
            settings.pinLockedUntil = System.currentTimeMillis() + lockMs
            handler.removeCallbacks(countdown)
            handler.post(countdown)
        } else {
            error.text = getString(R.string.pin_wrong_left_fmt, Settings.PIN_FREE_ATTEMPTS - failures)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(countdown)
        super.onDestroy()
    }

    /** 更新锁定状态的界面，返回是否仍在锁定中 */
    private fun refreshLockout(): Boolean {
        val left = settings.pinLockedUntil - System.currentTimeMillis()
        val locked = left > 0
        input.isEnabled = !locked
        button.isEnabled = !locked
        if (locked) {
            error.text = getString(R.string.pin_locked_fmt, formatWait(left))
        } else if (settings.pinLockedUntil != 0L) {
            settings.pinLockedUntil = 0L
            error.text = ""
        }
        return locked
    }

    private fun formatWait(ms: Long): String {
        val s = (ms + 999) / 1000
        return if (s >= 60) getString(R.string.wait_min_sec_fmt, s / 60, s % 60)
        else getString(R.string.seconds_fmt, s.toInt())
    }

    private fun unlock() {
        (application as App).unlocked = true
        finish()
    }
}
