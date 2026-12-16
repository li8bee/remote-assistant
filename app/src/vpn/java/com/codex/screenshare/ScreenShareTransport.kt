package com.codex.screenshare

import android.content.Context
import android.net.Network
import android.net.VpnService
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

abstract class TransportService : VpnService() {
    protected open fun onTransportRevoked() = Unit

    final override fun onRevoke() = onTransportRevoked()

    internal fun openTunnel(): ParcelFileDescriptor? = Builder()
        .setSession(getString(R.string.app_name))
        .setMtu(VpnProfiles.MTU)
        .addAddress(ScreenTunnel.ADDRESS, 32)
        .addAllowedApplication(packageName)
        // Only the API, signalling and media IP. Upstream VPN sockets stay off this route.
        .addRoute(SessionApi.SERVER_IP, 32)
        .establish()
}

internal object ScreenShareMode {
    fun missingSubscription() = BuildConfig.VPN_SUBSCRIPTION.isBlank()
    fun prepare(context: Context) = VpnService.prepare(context)
}

internal class ScreenShareTransport(
    private val service: ScreenShareService,
    private val scope: CoroutineScope,
    private val progress: (String, ShareStatus) -> Unit,
    private val failureStage: (ShareStatus) -> Unit,
    private val logStepError: (Throwable) -> Unit
) {
    private val diagnostics = VpnDiagnostics { DebugLog.i(service, it) }
    private var tunnel: ScreenTunnel? = null

    suspend fun start(
        connect: suspend (Network?) -> Unit,
        closeAttempt: suspend () -> Unit,
        captureUsed: () -> Boolean
    ) {
        var refreshing = false
        if (VpnService.prepare(service) != null) throw ShareProblem("Требуется разрешение на VPN", ShareStatus.VPN_DENIED)
        VpnStartup().start(
            cached = {
                progress("Проверка сохранённой подписки…", ShareStatus.CONNECTING)
                diagnostics.status("Поиск сохранённых профилей…")
                withContext(Dispatchers.IO) { VpnSubscription.cached(service) }
                    ?.also { diagnostics.status("Используем сохранённую подписку") }
            },
            download = { refresh ->
                refreshing = refresh
                val message = if (refresh) "Прошло 30 секунд. Обновляем VPN-подписку…"
                    else "Нет сохранённых профилей. Загружаем подписку…"
                failureStage(ShareStatus.SUBSCRIPTION_UNAVAILABLE)
                progress(message, if (refresh) ShareStatus.REFRESHING else ShareStatus.CONNECTING)
                diagnostics.status(message)
                withContext(Dispatchers.IO) { VpnSubscription.download(service, diagnostics) }
            },
            connect = { profiles ->
                currentCoroutineContext().ensureActive()
                failureStage(ShareStatus.VPN_UNAVAILABLE)
                diagnostics.catalog(profiles)
                progress("Выбор VPN по времени отклика…", ShareStatus.CONNECTING)
                val next = ScreenTunnel(service, diagnostics)
                tunnel = next
                val network = withContext(Dispatchers.IO) { next.start(profiles, scope) }
                diagnostics.status("Сервер трансляции доступен через VPN")
                progress("VPN подключён", ShareStatus.CONNECTING)
                connect(network)
            },
            failed = { error ->
                val detail = error?.let { VpnDiagnostics.failure(it) } ?: "истекли 30 секунд"
                if (error != null) logStepError(error)
                if (!refreshing) progress("Показ не начат ($detail). Повторим запрос через 30 секунд от запуска", ShareStatus.RETRYING)
                try { closeAttempt() } finally { closeTunnel() }
            },
            fallback = { error ->
                DebugLog.e(service, "[VPN] Обновление не удалось", error)
                diagnostics.status("Нет связи с провайдером. Повторяем с сохранёнными профилями")
            },
            captureUsed = captureUsed
        )
    }

    fun logFailure(error: Exception) = diagnostics.status(VpnDiagnostics.failure(error))

    private suspend fun closeTunnel() = withContext(Dispatchers.IO) {
        tunnel?.close()
        tunnel = null
    }

    suspend fun close() {
        closeTunnel()
        diagnostics.finish()
    }
}
