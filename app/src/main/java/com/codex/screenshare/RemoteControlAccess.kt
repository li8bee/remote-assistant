package com.codex.screenshare

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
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
import com.codex.screenshare.RemoteControlProtocol.Outcome
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal object RemoteControlAccess {
    data class Frame(val width: Int, val height: Int, val rotation: Int)

    @Suppress("DEPRECATION")
    fun frame(context: Context): Frame? {
        val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val size = Point()
        display.getRealSize(size)
        return if (size.x > 0 && size.y > 0) Frame(size.x, size.y, display.rotation) else null
    }

    fun protectedWindow(pkg: String): Boolean = pkg == "android" || pkg == "com.android.systemui" ||
        pkg == "com.android.settings" || pkg == "com.huawei.systemmanager" || pkg == "com.android.vending" ||
        pkg.endsWith(".permissioncontroller") || pkg.endsWith(".packageinstaller")
}

internal class RemoteControlGate(
    private val operator: String,
    val frame: RemoteControlAccess.Frame,
    private val service: RemoteControlService
) {
    private var lastSequence = 0
    private var blockedUntil = 0L
    private var lastLog = Long.MIN_VALUE

    fun available() = RemoteControlService.connected === service &&
        RemoteControlAccess.frame(service) == frame &&
        service.getSystemService(PowerManager::class.java).isInteractive &&
        !service.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    fun receive(sender: String?, topic: String?, data: ByteArray, reply: (Int, Outcome) -> Unit) {
        if (topic != RemoteControlProtocol.TOPIC) return
        val now = SystemClock.elapsedRealtime()
        if (!RemoteControlProtocol.acceptsSender(operator, sender, topic)) return log(now, "sender rejected")
        val cmd = RemoteControlProtocol.parse(data) ?: return log(now, "invalid packet")
        if (cmd.sequence <= lastSequence) return log(now, "stale sequence")
        lastSequence = cmd.sequence
        fun finish(outcome: Outcome) {
            log(SystemClock.elapsedRealtime(), outcome.name)
            reply(cmd.sequence, outcome)
        }
        if (!available()) return finish(Outcome.UNAVAILABLE)
        if (now < blockedUntil) return finish(Outcome.BUSY)
        // Never guess a crop: the browser coordinates must refer to the full display.
        val expectedRatio = frame.width.toDouble() / frame.height
        if (abs((cmd.frameWidth.toDouble() / cmd.frameHeight) / expectedRatio - 1) > 0.03) {
            return finish(Outcome.FRAME_MISMATCH)
        }
        val result = runCatching { service.applyCommand(frame, cmd, ::finish) }.getOrDefault(Outcome.REJECTED)
        if (result == null || result == Outcome.COMPLETED) blockedUntil = now + cmd.durationMs + 50
        if (result != null) finish(result)
    }

    private fun log(now: Long, result: String) {
        if (lastLog != Long.MIN_VALUE && now - lastLog < 1500) return
        lastLog = now
        DebugLog.i(service, "[Control] " + result)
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
    override fun onInterrupt() = Unit
    override fun onUnbind(intent: Intent?): Boolean {
        if (connected === this) connected = null
        return super.onUnbind(intent)
    }
    override fun onDestroy() {
        if (connected === this) connected = null
        super.onDestroy()
    }

    // A null return means Android accepted the gesture and will report its outcome asynchronously.
    internal fun applyCommand(frame: RemoteControlAccess.Frame, cmd: RemoteControlProtocol.Command,
                              complete: (Outcome) -> Unit): Outcome? {
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked ||
            !getSystemService(PowerManager::class.java).isInteractive) return Outcome.UNAVAILABLE
        val visible = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            windowsOnAllDisplays.get(Display.DEFAULT_DISPLAY) ?: return Outcome.NO_WINDOW else windows
        val root = rootInActiveWindow ?: return Outcome.NO_WINDOW
        val pkg = root.packageName?.toString() ?: return Outcome.NO_WINDOW
        if (RemoteControlAccess.protectedWindow(pkg)) return Outcome.PROTECTED
        val app = visible.firstOrNull { it.id == root.windowId && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            ?: return Outcome.NO_WINDOW
        // Avoid typing into an active editable or password field, and don't operate consent overlays.
        val input = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (input?.isPassword == true) return Outcome.PROTECTED
        if (visible.any { it.layer > app.layer && it.isFocused &&
                it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD }) return Outcome.OVERLAY
        if (cmd.navigation != null) {
            val action = when (cmd.navigation) {
                RemoteControlProtocol.Navigation.BACK -> GLOBAL_ACTION_BACK
                RemoteControlProtocol.Navigation.HOME -> GLOBAL_ACTION_HOME
            }
            return if (performGlobalAction(action)) Outcome.COMPLETED else Outcome.REJECTED
        }
        if (input?.isEditable == true) return Outcome.TEXT_INPUT

        fun px(n: Int, dimension: Int) = n * (dimension - 1f) / RemoteControlProtocol.SCALE
        val x1 = px(cmd.from.x, frame.width)
        val y1 = px(cmd.from.y, frame.height)
        val x2 = px(cmd.to.x, frame.width)
        val y2 = px(cmd.to.y, frame.height)
        val strokeBounds = Rect(min(x1, x2).toInt(), min(y1, y2).toInt(),
            max(x1, x2).toInt() + 1, max(y1, y2).toInt() + 1)
        val appBounds = Rect().also(app::getBoundsInScreen)
        val margin = (12 * resources.displayMetrics.density).toInt()
        val interior = Rect(margin, margin, frame.width - margin, frame.height - margin)
        if (!appBounds.contains(strokeBounds) || !interior.contains(strokeBounds)) return Outcome.OUTSIDE
        if (visible.any { it.layer > app.layer &&
                Rect.intersects(Rect().also(it::getBoundsInScreen), strokeBounds) }) return Outcome.OVERLAY

        val path = Path().apply {
            moveTo(x1, y1)
            if (x1 != x2 || y1 != y2) lineTo(x2, y2)
        }
        val accepted = dispatchGesture(GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, cmd.durationMs.toLong()))
            .build(), object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription) = complete(Outcome.COMPLETED)
                override fun onCancelled(gestureDescription: GestureDescription) = complete(Outcome.CANCELLED)
            }, null)
        return if (accepted) null else Outcome.REJECTED
    }
}
