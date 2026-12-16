package com.codex.screenshare

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.net.VpnService
import android.net.ConnectivityManager
import android.net.Network
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.core.content.IntentCompat
import io.livekit.android.AudioOptions
import io.livekit.android.ConnectOptions
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.audio.NoAudioHandler
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import io.livekit.android.room.track.ScreenSharePresets
import io.livekit.android.room.track.screencapture.ScreenCaptureParams
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.net.ssl.SSLException

class ScreenShareService : VpnService() {
    data class Status(val message: String, val active: Boolean = false, val stopping: Boolean = false)

    companion object {
        private const val CHANNEL = "screen_share"
        private const val NOTIFICATION_ID = 1
        private const val STOP = "com.codex.screenshare.STOP"
        private const val DATA = "projection"
        private val current = MutableStateFlow(Status("Готово к запуску"))
        val state = current.asStateFlow()

        fun idle(context: Context, message: String) {
            DebugLog.i(context, message)
            current.value = Status(message)
        }

        fun start(activity: Activity, data: Intent) {
            if (current.value.active) return
            current.value = Status("Запуск службы…", active = true)
            activity.startForegroundService(Intent(activity, ScreenShareService::class.java).putExtra(DATA, data))
        }

        fun stopIntent(context: Context) = Intent(context, ScreenShareService::class.java).setAction(STOP)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var reason = "Трансляция остановлена"
    private var destroyed = false
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) stop("Экран выключен. Показ завершён")
        }
    }

    override fun onCreate() {
        super.onCreate()
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
    }

    private fun notification(message: String): Notification {
        val open = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val stop = PendingIntent.getService(this, 1, stopIntent(this), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_screen)
            .setContentTitle("Трансляция экрана · VPN")
            .setContentText(message)
            .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
            .addAction(Notification.Action.Builder(null, "Остановить", stop).build())
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            if (job == null) stopSelf() else stop("Показ остановлен пользователем")
            return START_NOT_STICKY
        }
        if (job != null) return START_NOT_STICKY
        val data = intent?.let { IntentCompat.getParcelableExtra(it, DATA, Intent::class.java) }
        if (data == null || BuildConfig.ACCESS_CODE.isBlank() || BuildConfig.VPN_SUBSCRIPTION.isBlank()) {
            idle(this, if (data == null) "Нет согласия Android" else "Не настроен код подключения")
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Трансляция экрана", NotificationManager.IMPORTANCE_LOW)
            )
            startForeground(NOTIFICATION_ID, notification("Подключение к VPN…"))
            job = scope.launch(start = CoroutineStart.LAZY) { broadcast(data) }
            job?.start()
        } catch (error: Exception) {
            DebugLog.e(this, "Запуск службы", error)
            idle(this, "Не удалось запустить службу трансляции")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun progress(message: String) {
        if (destroyed || state.value.stopping) return
        DebugLog.i(this, message)
        current.value = Status(message, active = true)
    }

    private fun stop(message: String) {
        if (job?.isActive != true || state.value.stopping) return
        reason = message
        current.value = Status("Остановка…", active = true, stopping = true)
        job?.cancel()
    }

    private suspend fun broadcast(data: Intent) {
        val diagnostics = VpnDiagnostics { DebugLog.i(this, it) }
        val tunnel = ScreenTunnel(this, diagnostics)
        var checks: Job? = null
        var vpn: Network? = null
        var session: SessionApi.Session? = null
        var room: Room? = null
        var observer: Job? = null
        var published = false
        try {
            if (prepare(this) != null) throw VpnProblem("Требуется разрешение на VPN")
            progress("Получение VPN-подписки…")
            diagnostics.status("Загрузка подписки…")
            val profiles = withContext(Dispatchers.IO) { VpnSubscription.load(this@ScreenShareService, diagnostics) }
            val upstream = getSystemService(ConnectivityManager::class.java).activeNetwork
            checks = scope.launch { VpnReachability.check(upstream, profiles.nodes, diagnostics) }
            diagnostics.status("Проверка подключения через VPN…")
            progress("Подключение к VPN и проверка сервера…")
            val network = withContext(Dispatchers.IO) { tunnel.start(profiles) }
            vpn = network
            diagnostics.status("Сервер трансляции доступен через VPN")
            progress("VPN подключён")
            progress("Создание сессии…")
            // Remember a successful POST even if the user stops while the response is in flight.
            withContext(Dispatchers.IO) { session = SessionApi.create(network) }
            currentCoroutineContext().ensureActive()
            val credentials = checkNotNull(session)
            if (credentials.url.removeSuffix("/") != SessionApi.SIGNAL_URL || credentials.token.isBlank()) {
                reason = "Сервер вернул неожиданный адрес LiveKit или пустой токен"
                return
            }
            progress("Сессия создана (201). Подключение к LiveKit…")
            val live = LiveKit.create(applicationContext, overrides = LiveKitOverrides(
                audioOptions = AudioOptions(audioHandler = NoAudioHandler(),
                    disableAudioPrewarming = true, disableCommunicationModeWorkaround = true)
            ))
            room = live
            val preset = ScreenSharePresets.H720_FPS15
            live.screenShareTrackCaptureDefaults = live.screenShareTrackCaptureDefaults.copy(
                isScreencast = true, captureParams = preset.capture)
            live.screenShareTrackPublishDefaults = live.screenShareTrackPublishDefaults.copy(
                simulcast = false, videoEncoding = preset.encoding)
            observer = scope.launch {
                live.events.collect { event ->
                    when (event) {
                        is RoomEvent.Disconnected -> stop("Соединение с LiveKit завершено")
                        is RoomEvent.Reconnecting -> progress("Восстановление связи…")
                        is RoomEvent.Reconnected -> if (published) progress("Трансляция активна")
                        else -> Unit
                    }
                }
            }
            withTimeout(25000) {
                live.connect(SessionApi.SIGNAL_URL, credentials.token, ConnectOptions(autoSubscribe = false))
            }
            currentCoroutineContext().ensureActive()
            check(getSystemService(PowerManager::class.java).isInteractive)
            progress("LiveKit подключён. Публикация экрана…")
            // LiveKit starts a second foreground service. Its default notification lacks a small icon.
            val params = ScreenCaptureParams(
                mediaProjectionPermissionResultData = data,
                notificationId = NOTIFICATION_ID,
                notification = notification("Идёт показ экрана без звука"),
                onStop = { scope.launch { stop("Захват экрана завершён") } }
            )
            published = withTimeout(20000) { live.localParticipant.setScreenShareEnabled(true, params) }
            check(published)
            progress("Трансляция активна")
            awaitCancellation()
        } catch (error: TimeoutCancellationException) {
            reason = "Время подключения истекло"
        } catch (error: CancellationException) {
            throw error
        } catch (error: LinkageError) {
            DebugLog.e(this, "Загрузка библиотеки", error)
            reason = "Библиотека несовместима с устройством"
            if (vpn == null) diagnostics.status(reason)
        } catch (error: Exception) {
            DebugLog.e(this, state.value.message, error)
            if (vpn == null) diagnostics.status(VpnDiagnostics.failure(error))
            reason = when (error) {
                is VpnProblem -> error.description
                is SessionApi.Failure -> "Сервер отклонил запрос (HTTP ${error.status})"
                is SSLException -> "Не удалось проверить защищённое соединение"
                is java.io.IOException -> "Ошибка сети. Проверьте подключение"
                else -> "Ошибка на этапе «${state.value.message}» (${error.javaClass.simpleName})"
            }
        } finally {
            checks?.cancel()
            observer?.cancel()
            current.value = Status("Остановка…", active = true, stopping = true)
            withContext(NonCancellable) {
                room?.let { live ->
                    runCatching { live.disconnect() }.onFailure { DebugLog.e(this@ScreenShareService, "Отключение", it) }
                    runCatching { live.release() }.onFailure { DebugLog.e(this@ScreenShareService, "Освобождение", it) }
                }
                session?.let { created ->
                    withContext(Dispatchers.IO) {
                        runCatching { SessionApi.delete(checkNotNull(vpn), created) }
                            .onSuccess { DebugLog.i(this@ScreenShareService, "DELETE HTTP $it") }
                            .onFailure { DebugLog.e(this@ScreenShareService, "DELETE", it) }
                    }
                }
                withContext(Dispatchers.IO) {
                    tunnel.close()
                    diagnostics.finish()
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                job = null
                idle(this@ScreenShareService, reason)
                if (!destroyed) stopSelf()
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) = stop("Приложение закрыто")

    override fun onDestroy() {
        destroyed = true
        unregisterReceiver(screenOff)
        scope.cancel()
        super.onDestroy()
    }

    internal fun openTunnel(): ParcelFileDescriptor? = Builder()
        .setSession("Трансляция экрана")
        .setMtu(VpnProfiles.MTU)
        .addAddress(ScreenTunnel.ADDRESS, 32)
        .addAllowedApplication(packageName)
        // Only the API, signalling and media IP. Upstream VPN sockets stay off this route.
        .addRoute(SessionApi.SERVER_IP, 32)
        .establish()

    override fun onRevoke() {
        scope.launch { stop("VPN отключён. Показ завершён") }
    }
}
