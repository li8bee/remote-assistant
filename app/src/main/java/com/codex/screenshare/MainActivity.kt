package com.codex.screenshare

import android.content.res.ColorStateList
import android.media.projection.MediaProjectionManager
import android.net.VpnService
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private lateinit var action: Button
    private lateinit var status: TextView
    private var requesting = false

    private val vpnConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) launchCapture()
        else cancelRequest(ShareStatus.VPN_DENIED)
    }

    private val capture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        requesting = false
        if (ScreenShareService.state.value.active) {
            render(ScreenShareService.state.value)
            return@registerForActivityResult
        }
        val data = result.data
        if (result.resultCode != RESULT_OK || data == null) {
            cancelRequest(ShareStatus.CANCELLED)
            return@registerForActivityResult
        }
        try {
            ScreenShareService.start(this, data)
        } catch (error: Exception) {
            DebugLog.e(this, "Запуск сервиса", error)
            cancelRequest(ShareStatus.START_FAILED)
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        DebugLog.init(this)
        DebugLog.i(this, "Версия " + BuildConfig.VERSION_NAME)
        requesting = state?.getBoolean("requesting") == true
        setContentView(R.layout.activity_main)
        findViewById<ImageView>(R.id.portrait).apply {
            clipToOutline = true
            if (resources.configuration.screenHeightDp < 500) visibility = View.GONE
        }
        status = findViewById(R.id.status)
        action = findViewById(R.id.action)
        action.setOnClickListener {
            val current = ScreenShareService.state.value
            if (requesting || !current.enabled) return@setOnClickListener
            if (current.active) startService(ScreenShareService.stopIntent(this))
            else requestCapture()
        }
        lifecycleScope.launch {
            ScreenShareService.state.collect { render(if (requesting) ShareStatus.CONSENT else it) }
        }
    }

    private fun render(current: ShareStatus) {
        status.setText(current.label)
        status.setTextColor(getColor(when {
            current.error -> R.color.danger
            current == ShareStatus.SHARING -> R.color.primary
            else -> R.color.secondary
        }))
        action.setText(current.action)
        action.isEnabled = current.enabled
        val color = when {
            current.sharing -> R.color.danger
            current.active || !current.enabled -> R.color.pending
            else -> R.color.primary
        }
        action.backgroundTintList = ColorStateList.valueOf(getColor(color))
        val icon = getDrawable(if (current.active) R.drawable.ic_stop else R.drawable.ic_screen)
        val size = (36 * resources.displayMetrics.density).toInt()
        icon?.setBounds(0, 0, size, size)
        action.setCompoundDrawables(null, icon, null, null)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("requesting", requesting)
        super.onSaveInstanceState(outState)
    }

    private fun requestCapture() {
        if (BuildConfig.VPN_SUBSCRIPTION.isBlank()) return cancelRequest(ShareStatus.NO_SUBSCRIPTION)
        if (BuildConfig.ACCESS_CODE.isBlank()) return cancelRequest(ShareStatus.SERVER_DENIED)
        requesting = true
        render(ShareStatus.CONSENT)
        try {
            val intent = VpnService.prepare(this)
            if (intent != null) vpnConsent.launch(intent) else launchCapture()
        } catch (error: Exception) {
            DebugLog.e(this, "Запрос VPN", error)
            cancelRequest(ShareStatus.VPN_DENIED)
        }
    }

    private fun cancelRequest(result: ShareStatus) {
        requesting = false
        ScreenShareService.idle(this, result)
        // StateFlow does not emit when the user cancels the same prompt twice.
        render(result)
    }

    private fun launchCapture() {
        DebugLog.i(this, "Запрос MediaProjection")
        try {
            capture.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
        } catch (error: Exception) {
            DebugLog.e(this, "Запрос MediaProjection", error)
            cancelRequest(ShareStatus.CAPTURE_FAILED)
        }
    }
}
