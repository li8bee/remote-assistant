package com.codex.screenshare

import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.VpnService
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

    private val vpnConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) launchCapture()
        else cancelRequest("VPN не разрешён. Показ не начат")
    }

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
            text = "Специалист увидит содержимое экрана без звука. " +
                "На время показа включится VPN для связи с сервером. Другой VPN отключится. " +
                "Провайдер получит идентификатор приложения на этом устройстве."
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
        if (BuildConfig.DEBUG) {
            root.addView(events)
            root.addView(TextView(this).apply {
                text = "Диагностика VPN"
                textSize = 19f
                setPadding(0, margin, 0, margin / 2)
            })
            val report = TextView(this).apply { textSize = 14f; setTextIsSelectable(true) }
            root.addView(report)
            lifecycleScope.launch {
                VpnDiagnostics.report.collect { report.text = it }
            }
        }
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
        if (BuildConfig.VPN_SUBSCRIPTION.isBlank() || BuildConfig.ACCESS_CODE.isBlank()) {
            cancelRequest("В этой сборке не настроены VPN или доступ к серверу")
            return
        }
        requesting = true
        action.isEnabled = false
        status.text = "Ожидаем подтверждения Android…"
        try {
            val intent = VpnService.prepare(this)
            if (intent != null) vpnConsent.launch(intent) else launchCapture()
        } catch (error: Exception) {
            DebugLog.e(this, "Запрос VPN", error)
            cancelRequest("Не удалось запросить VPN")
        }
    }

    private fun cancelRequest(message: String) {
        requesting = false
        action.isEnabled = true
        status.text = message
        ScreenShareService.idle(this, message)
    }

    private fun launchCapture() {
        DebugLog.i(this, "Запрос MediaProjection")
        try {
            capture.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
        } catch (error: Exception) {
            DebugLog.e(this, "Запрос MediaProjection", error)
            cancelRequest("Не удалось запросить показ экрана")
        }
    }
}
