package com.local.motioncam

import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton

/** 应用锁：输入 PIN 解锁，返回键只能退到桌面 */
class LockActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_lock)
        val input = findViewById<EditText>(R.id.pinInput)
        val error = findViewById<TextView>(R.id.pinError)
        val stored = Settings(this).pinHash
        if (stored == null) {
            unlock()
            return
        }
        val submit = {
            if (Settings.checkPin(input.text.toString(), stored)) unlock()
            else {
                error.setText(R.string.pin_wrong)
                input.text.clear()
            }
        }
        findViewById<MaterialButton>(R.id.unlockButton).setOnClickListener { submit() }
        input.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_DONE) { submit(); true } else false
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { moveTaskToBack(true) }
        })
    }

    private fun unlock() {
        (application as App).unlocked = true
        finish()
    }
}
