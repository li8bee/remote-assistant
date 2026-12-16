package com.codex.screenshare

import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private lateinit var action: Button
    private lateinit var status: TextView
    private lateinit var events: TextView
    private var requesting = false

    private val capture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        requesting = false
        action.isEnabled = true
        if (ScreenShareService.state.value.active) return@registerForActivityResult
        val data = result.data
        if (result.resultCode != RESULT_OK || data == null) {
            status.text = "Показ экрана отменён"
            ScreenShareService.idle(this, status.text.toString())
            return@registerForActivityResult
        }
        try {
            ScreenShareService.start(this, data)
        } catch (error: Exception) {
            DebugLog.e(this, "Запуск сервиса", error)
            ScreenShareService.idle(this, "Android не разрешил запустить службу")
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        DebugLog.init(this)
        DebugLog.i(this, "Версия " + BuildConfig.VERSION_NAME)
        requesting = state?.getBoolean("requesting") == true
        val margin = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(margin, margin * 2, margin, margin)
        }
        root.addView(TextView(this).apply { text = "Трансляция экрана"; textSize = 26f })
        root.addView(TextView(this).apply {
            text = "Специалист увидит содержимое экрана. Звук не передаётся."
            setPadding(0, margin, 0, margin)
        })
        status = TextView(this).apply { textSize = 17f }
        action = Button(this).apply {
            isAllCaps = false
            setOnClickListener {
                if (ScreenShareService.state.value.active) {
                    startService(ScreenShareService.stopIntent(this@MainActivity))
                } else if (!requesting) requestCapture()
            }
        }
        events = TextView(this).apply { textSize = 13f; setTextIsSelectable(true) }
        root.addView(status)
        root.addView(action)
        if (BuildConfig.DEBUG) root.addView(events)
        setContentView(ScrollView(this).apply { addView(root) })
        lifecycleScope.launch {
            ScreenShareService.state.collect { current ->
                status.text = if (requesting) "Ожидаем подтверждения Android…" else current.message
                action.text = if (current.active) "Остановить" else "Поделиться экраном"
                action.isEnabled = !requesting && !current.stopping
                if (BuildConfig.DEBUG) events.text = ("• " + current.message + "\n" + events.text)
                    .lineSequence().take(8).joinToString("\n")
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("requesting", requesting)
        super.onSaveInstanceState(outState)
    }

    private fun requestCapture() {
        requesting = true
        action.isEnabled = false
        status.text = "Ожидаем подтверждения Android…"
        DebugLog.i(this, "Запрос MediaProjection")
        try {
            capture.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
        } catch (error: Exception) {
            DebugLog.e(this, "Запрос MediaProjection", error)
            requesting = false
            action.isEnabled = true
            ScreenShareService.idle(this, "Не удалось запросить показ экрана")
        }
    }
}
