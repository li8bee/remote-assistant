package com.codex.screenshare

import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionConfig
import android.os.Build
import android.provider.Settings
import android.media.projection.MediaProjectionManager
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
    private lateinit var controlAction: Button
    private var controlTarget: String? = null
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
            ScreenShareService.start(this, data, controlTarget)
            controlTarget = null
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
        controlTarget = state?.getString("controlTarget")
        setContentView(R.layout.activity_main)
        findViewById<ImageView>(R.id.portrait).apply {
            clipToOutline = true
            if (resources.configuration.screenHeightDp < 500) visibility = View.GONE
        }
        status = findViewById(R.id.status)
        action = findViewById(R.id.action)
        controlAction = findViewById(R.id.control_action)
        controlAction.setOnClickListener {
            if (!requesting && !ScreenShareService.state.value.active) chooseControlTarget()
        }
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
            current.sharing -> R.color.primary
            else -> R.color.secondary
        }))
        action.setText(current.action)
        action.isEnabled = current.enabled
        controlAction.isEnabled = !requesting && !current.active && current.enabled
        controlAction.alpha = if (controlAction.isEnabled) 1f else 0.5f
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
        outState.putString("controlTarget", controlTarget)
        super.onSaveInstanceState(outState)
    }

    private fun chooseControlTarget() {
        if (RemoteControlService.connected == null) {
            AlertDialog.Builder(this).setTitle(R.string.control_settings_title)
                .setMessage(R.string.control_settings_notice)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.control_open_settings) { _, _ ->
                    try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    catch (_: Exception) { cancelRequest(ShareStatus.CONTROL_UNAVAILABLE) }
                }.show()
            return
        }
        val targets = RemoteControlAccess.targets(this)
        if (targets.isEmpty()) {
            AlertDialog.Builder(this).setMessage(R.string.control_no_apps)
                .setPositiveButton(android.R.string.ok, null).show()
            return
        }
        AlertDialog.Builder(this).setTitle(R.string.control_pick_app)
            .setItems(targets.map { it.label + " (" + it.packageName + ")" }.toTypedArray()) { _, index ->
                val target = targets[index]
                AlertDialog.Builder(this).setTitle(R.string.control_confirm_title)
                    .setMessage(getString(R.string.control_confirm_message, target.label))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.control_allow) { _, _ -> requestCapture(target.packageName) }
                    .show()
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun requestCapture(target: String? = null) {
        if (target != null && RemoteControlService.connected == null) return cancelRequest(ShareStatus.CONTROL_UNAVAILABLE)
        controlTarget = target
        if (ScreenShareMode.missingSubscription()) return cancelRequest(ShareStatus.NO_SUBSCRIPTION)
        if (BuildConfig.ACCESS_CODE.isBlank()) return cancelRequest(ShareStatus.SERVER_DENIED)
        requesting = true
        render(ShareStatus.CONSENT)
        try {
            val intent = ScreenShareMode.prepare(this)
            if (intent != null) vpnConsent.launch(intent) else launchCapture()
        } catch (error: Exception) {
            DebugLog.e(this, "Запрос VPN", error)
            cancelRequest(ShareStatus.VPN_DENIED)
        }
    }

    private fun cancelRequest(result: ShareStatus) {
        requesting = false
        controlTarget = null
        ScreenShareService.idle(this, result)
        // StateFlow does not emit when the user cancels the same prompt twice.
        render(result)
    }

    private fun launchCapture() {
        DebugLog.i(this, "Запрос MediaProjection")
        try {
            val projection = getSystemService(MediaProjectionManager::class.java)
            val intent = if (controlTarget != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                projection.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else projection.createScreenCaptureIntent()
            capture.launch(intent)
        } catch (error: Exception) {
            DebugLog.e(this, "Запрос MediaProjection", error)
            cancelRequest(ShareStatus.CAPTURE_FAILED)
        }
    }
}
