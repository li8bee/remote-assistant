package com.codex.screenshare

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal object RemoteControlAccess {
    data class Target(val packageName: String, val label: String)
    data class Frame(val width: Int, val height: Int, val rotation: Int)

    fun targets(context: Context): List<Target> =
        context.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.applicationInfo }
            .filter { it.packageName != context.packageName &&
                it.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0 }
            .distinctBy { it.packageName }
            .map { Target(it.packageName, it.loadLabel(context.packageManager).toString()) }
            .sortedBy { it.label.lowercase() }

    @Suppress("DEPRECATION")
    fun frame(context: Context): Frame? {
        val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val size = Point()
        display.getRealSize(size)
        return if (size.x > 0 && size.y > 0) Frame(size.x, size.y, display.rotation) else null
    }
}

internal class RemoteControlGate(
    private val operator: String,
    private val targetPackage: String,
    private val frame: RemoteControlAccess.Frame,
    private val service: RemoteControlService
) {
    private var lastSequence = 0
    private var blockedUntil = 0L

    fun available() = RemoteControlService.connected === service &&
        RemoteControlAccess.frame(service) == frame &&
        service.getSystemService(PowerManager::class.java).isInteractive &&
        !service.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    fun receive(sender: String?, topic: String?, data: ByteArray) {
        if (!RemoteControlProtocol.acceptsSender(operator, sender, topic) || !available()) return
        val cmd = RemoteControlProtocol.parse(data) ?: return
        if (cmd.sequence <= lastSequence) return
        lastSequence = cmd.sequence
        val now = SystemClock.elapsedRealtime()
        if (now < blockedUntil) return
        // Reject cropped/rotated video instead of guessing its touch coordinates.
        val expectedRatio = frame.width.toDouble() / frame.height
        if (abs((cmd.frameWidth.toDouble() / cmd.frameHeight) / expectedRatio - 1) > 0.03) return
        blockedUntil = now + cmd.durationMs + 100
        runCatching { service.applyGesture(targetPackage, frame, cmd) }
    }
}

class RemoteControlService : AccessibilityService() {
    companion object {
        internal var connected: RemoteControlService? = null
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() { if (connected === this) connected = null }
    override fun onUnbind(intent: Intent?): Boolean {
        if (connected === this) connected = null
        return super.onUnbind(intent)
    }
    override fun onDestroy() {
        if (connected === this) connected = null
        super.onDestroy()
    }

    internal fun applyGesture(
        targetPackage: String, frame: RemoteControlAccess.Frame, cmd: RemoteControlProtocol.Command
    ) {
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked ||
            !getSystemService(PowerManager::class.java).isInteractive) return
        val visible = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            windowsOnAllDisplays.get(Display.DEFAULT_DISPLAY) ?: return else windows
        val active = visible.firstOrNull { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION } ?: return
        if (visible.any { it.isActive && it.id != active.id }) return
        val root = active.root ?: return
        if (root.packageName?.toString() != targetPackage) return
        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { if (it.isPassword || it.isEditable) return }

        fun px(n: Int, dimension: Int) = n * (dimension - 1f) / RemoteControlProtocol.SCALE
        val x1 = px(cmd.from.x, frame.width)
        val y1 = px(cmd.from.y, frame.height)
        val x2 = px(cmd.to.x, frame.width)
        val y2 = px(cmd.to.y, frame.height)
        val strokeBounds = Rect(min(x1, x2).toInt(), min(y1, y2).toInt(),
            max(x1, x2).toInt() + 1, max(y1, y2).toInt() + 1)
        val appBounds = Rect().also(active::getBoundsInScreen)
        // Do not trigger system edge gestures or hit any window above the approved app.
        val margin = (24 * resources.displayMetrics.density).toInt()
        val interior = Rect(margin, margin, frame.width - margin, frame.height - margin)
        if (!appBounds.contains(strokeBounds) || !interior.contains(strokeBounds)) return
        if (visible.any { it.layer > active.layer &&
                Rect.intersects(Rect().also(it::getBoundsInScreen), strokeBounds) }) return

        // Never send text, system actions or commands to other apps.
        val path = Path().apply {
            moveTo(x1, y1)
            if (x1 != x2 || y1 != y2) lineTo(x2, y2)
        }
        dispatchGesture(GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, cmd.durationMs.toLong()))
            .build(), null, null)
    }
}
