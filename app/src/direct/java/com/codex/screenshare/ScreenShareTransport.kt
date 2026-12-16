package com.codex.screenshare

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Network
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope

abstract class TransportService : Service() {
    final override fun onBind(intent: Intent?): IBinder? = null
    protected open fun onTransportRevoked() = Unit
}

internal object ScreenShareMode {
    fun missingSubscription() = false
    fun prepare(context: Context): Intent? = null
}

@Suppress("UNUSED_PARAMETER")
internal class ScreenShareTransport(
    service: ScreenShareService,
    scope: CoroutineScope,
    progress: (String, ShareStatus) -> Unit,
    failureStage: (ShareStatus) -> Unit,
    logStepError: (Throwable) -> Unit
) {
    suspend fun start(
        connect: suspend (Network?) -> Unit,
        closeAttempt: suspend () -> Unit,
        captureUsed: () -> Boolean
    ) = connect(null)

    fun logFailure(error: Exception) = Unit
    suspend fun close() = Unit
}
