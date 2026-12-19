package com.codex.screenshare

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.net.Network
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import io.livekit.android.room.participant.Participant
import io.livekit.android.room.track.DataPublishReliability
import io.livekit.android.room.track.ScreenSharePresets
import io.livekit.android.room.track.screencapture.ScreenCaptureParams
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class ScreenShareService : TransportService() {
    companion object {
        private const val CHANNEL = "screen_share"
        private const val NOTIFICATION_ID = 1
        private const val STOP = "com.codex.screenshare.STOP"
        private const val DATA = "projection"
        private const val CONTROL_REQUESTED = "control_requested"
        private const val CONTROL_LIMIT_MS = 15 * 60 * 1000L
        private val current = MutableStateFlow(ShareStatus.READY)
        internal val state = current.asStateFlow()

        internal fun idle(context: Context, status: ShareStatus) {
            DebugLog.i(context, context.getString(status.label))
            current.value = status
        }

        fun start(activity: Activity, data: Intent, controlRequested: Boolean) {
            if (current.value.active) return
            current.value = ShareStatus.CONNECTING
            activity.startForegroundService(Intent(activity, ScreenShareService::class.java)
                .putExtra(DATA, data).putExtra(CONTROL_REQUESTED, controlRequested))
        }

        fun stopIntent(context: Context) = Intent(context, ScreenShareService::class.java).setAction(STOP)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var reason = ShareStatus.STOPPED
    private var failureStatus = ShareStatus.START_FAILED
    private var step = "Запуск службы"
    private var destroyed = false
    private var controlRequested = false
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
            .setContentTitle(getString(if (!controlRequested) R.string.notification_title
                else R.string.control_notification_title, getString(R.string.app_name)))
            .setContentText(message)
            .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
            .addAction(Notification.Action.Builder(null, "Остановить", stop).build())
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            if (job == null) stopSelf() else stop("Показ остановлен пользователем",
                if (state.value.sharing) ShareStatus.STOPPED else ShareStatus.CANCELLED)
            return START_NOT_STICKY
        }
        if (job != null) return START_NOT_STICKY
        val data = intent?.let { IntentCompat.getParcelableExtra(it, DATA, Intent::class.java) }
        if (data == null || BuildConfig.ACCESS_CODE.isBlank() || ScreenShareMode.missingSubscription()) {
            idle(this, when {
                data == null -> ShareStatus.CANCELLED
                ScreenShareMode.missingSubscription() -> ShareStatus.NO_SUBSCRIPTION
                else -> ShareStatus.SERVER_DENIED
            })
            stopSelf()
            return START_NOT_STICKY
        }
        controlRequested = intent?.getBooleanExtra(CONTROL_REQUESTED, false) == true
        if (controlRequested && RemoteControlService.connected == null) {
            idle(this, ShareStatus.CONTROL_UNAVAILABLE)
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.screen_share_channel), NotificationManager.IMPORTANCE_LOW)
            )
            startForeground(NOTIFICATION_ID, notification(getString(R.string.connecting)))
            job = scope.launch(start = CoroutineStart.LAZY) { broadcast(data) }
            job?.start()
        } catch (error: Exception) {
            DebugLog.e(this, "Запуск службы", error)
            idle(this, ShareStatus.START_FAILED)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun progress(message: String, status: ShareStatus = ShareStatus.CONNECTING) {
        if (destroyed || state.value == ShareStatus.STOPPING) return
        step = message
        DebugLog.i(this, message)
        current.value = status
    }

    private fun stop(message: String, result: ShareStatus = ShareStatus.STOPPED) {
        if (job?.isActive != true || state.value == ShareStatus.STOPPING) return
        DebugLog.i(this, message)
        reason = result
        current.value = ShareStatus.STOPPING
        job?.cancel()
    }

    private inner class Attempt {
        private var network: Network? = null
        private var session: SessionApi.Session? = null
        private var room: Room? = null
        private var observer: Job? = null
        private val replies = Channel<Pair<String, ByteArray>>(capacity = 8)
        private var replyJob: Job? = null
        private var controlGate: RemoteControlGate? = null
        private var published = false
        private var closing = false
        var captureUsed = false
            private set

        fun controlAvailable() = controlGate?.available() == true

        suspend fun connect(network: Network?, data: Intent) {
            currentCoroutineContext().ensureActive()
            this.network = network
            failureStatus = ShareStatus.NO_SERVER
            progress("Создание сессии…")
            // Remember a successful POST even if the user stops while the response is in flight.
            withContext(Dispatchers.IO) { session = SessionApi.create(network, controlRequested) }
            currentCoroutineContext().ensureActive()
            val credentials = checkNotNull(session)
            val controller = credentials.controllerIdentity
            controlGate = if (controlRequested) {
                val access = RemoteControlService.connected
                val frame = RemoteControlAccess.frame(this@ScreenShareService)
                if (controller == null || access == null || frame == null)
                    throw ShareProblem("Control is not authorized by the server or device", ShareStatus.CONTROL_UNAVAILABLE)
                RemoteControlGate(controller, frame, access)
            } else null
            if (credentials.url.removeSuffix("/") != SessionApi.SIGNAL_URL || credentials.token.isBlank()) {
                throw ShareProblem("Сервер вернул неожиданный адрес LiveKit или пустой токен")
            }
            progress("Сессия создана (201). Подключение к LiveKit…")
            val live = LiveKit.create(applicationContext, overrides = LiveKitOverrides(
                audioOptions = AudioOptions(audioHandler = NoAudioHandler(),
                    disableAudioPrewarming = true, disableCommunicationModeWorkaround = true)
            ))
            room = live
            if (controller != null && credentials.feedback) {
                replyJob = scope.launch {
                    for ((topic, packet) in replies) {
                        if (closing || state.value != ShareStatus.CONTROLLING) break
                        try {
                            live.localParticipant.publishData(packet, DataPublishReliability.RELIABLE,
                                topic, listOf(Participant.Identity(controller))).getOrThrow()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            DebugLog.e(this@ScreenShareService, "[Control] reply failed", e)
                        }
                    }
                }
            }
            val preset = ScreenSharePresets.H720_FPS15
            val actual = controlGate?.frame
            val capture = if (actual == null) preset.capture else {
                val (longSide, shortSide) = controlCaptureSize(actual.width, actual.height)
                preset.capture.copy(width = longSide, height = shortSide, adaptOutputToDimensions = false)
            }
            live.screenShareTrackCaptureDefaults = live.screenShareTrackCaptureDefaults.copy(
                isScreencast = true, captureParams = capture)
            live.screenShareTrackPublishDefaults = live.screenShareTrackPublishDefaults.copy(
                simulcast = false, videoEncoding = preset.encoding)
            observer = scope.launch {
                live.events.collect { event ->
                    when (event) {
                        is RoomEvent.Disconnected -> if (published && !closing) stop("Соединение с LiveKit завершено", ShareStatus.NO_SERVER)
                        is RoomEvent.Reconnecting -> if (controlRequested) stop("Control connection interrupted", ShareStatus.NO_SERVER)
                            else if (published) progress("Восстановление связи…", ShareStatus.RECONNECTING)
                        is RoomEvent.Reconnected -> if (published && !controlRequested)
                            progress("Трансляция активна", ShareStatus.SHARING)
                        is RoomEvent.ParticipantDisconnected -> if (controller != null &&
                            event.participant.identity?.value == controller) stop("Control operator disconnected")
                        is RoomEvent.DataReceived -> if (published && !closing && state.value == ShareStatus.CONTROLLING) {
                            val sender = event.participantIdentity.ifBlank { event.participant?.identity?.value.orEmpty() }
                            if (credentials.feedback && controller != null && controlAvailable() &&
                                RemoteControlProtocol.readyProbe(controller, sender, event.topic, event.data)) {
                                replies.trySend(RemoteControlProtocol.READY_TOPIC to byteArrayOf(1))
                            } else controlGate?.receive(sender, event.topic, event.data) { seq, outcome ->
                                if (credentials.feedback && !closing && state.value == ShareStatus.CONTROLLING) {
                                    replies.trySend(RemoteControlProtocol.RESULT_TOPIC to RemoteControlProtocol.result(seq, outcome))
                                }
                            }
                        }
                        else -> Unit
                    }
                }
            }
            live.connect(SessionApi.SIGNAL_URL, credentials.token, ConnectOptions(autoSubscribe = false))
            currentCoroutineContext().ensureActive()
            check(getSystemService(PowerManager::class.java).isInteractive)
            failureStatus = ShareStatus.CAPTURE_FAILED
            progress("LiveKit подключён. Публикация экрана…")
            // LiveKit starts a second foreground service. Its default notification lacks a small icon.
            val params = ScreenCaptureParams(
                mediaProjectionPermissionResultData = data,
                notificationId = NOTIFICATION_ID,
                notification = notification(if (controlRequested) getString(R.string.control_sharing)
                    else "Идёт показ экрана без звука"),
                onStop = { scope.launch { if (!closing) stop("Захват экрана завершён") } }
            )
            captureUsed = true
            published = live.localParticipant.setScreenShareEnabled(true, params)
            check(published)
        }

        suspend fun close() {
            if (closing) return
            closing = true
            observer?.cancel()
            replies.cancel()
            replyJob?.cancel()
            withContext(NonCancellable) {
                room?.let { live ->
                    runCatching { live.disconnect() }.onFailure { DebugLog.e(this@ScreenShareService, "Отключение", it) }
                    runCatching { live.release() }.onFailure { DebugLog.e(this@ScreenShareService, "Освобождение", it) }
                }
                session?.let { created ->
                    withContext(Dispatchers.IO) {
                        runCatching { SessionApi.delete(network, created) }
                            .onSuccess { DebugLog.i(this@ScreenShareService, "DELETE HTTP $it") }
                            .onFailure { DebugLog.e(this@ScreenShareService, "DELETE", it) }
                    }
                }
            }
        }
    }

    private suspend fun broadcast(data: Intent) {
        val transport = ScreenShareTransport(this, scope, ::progress, { failureStatus = it },
            { DebugLog.e(this, step, it) })
        var attempt: Attempt? = null
        try {
            transport.start(
                connect = { network ->
                    currentCoroutineContext().ensureActive()
                    val next = Attempt()
                    attempt = next
                    next.connect(network, data)
                },
                closeAttempt = { attempt?.close() },
                captureUsed = { attempt?.captureUsed == true }
            )
            if (!controlRequested) {
                progress("Трансляция активна", ShareStatus.SHARING)
                awaitCancellation()
            } else {
                if (attempt?.controlAvailable() != true)
                    throw ShareProblem("Remote control is no longer available", ShareStatus.CONTROL_UNAVAILABLE)
                progress("Remote control enabled for this session", ShareStatus.CONTROLLING)
                withTimeoutOrNull(CONTROL_LIMIT_MS) {
                    while (attempt?.controlAvailable() == true) delay(500)
                }
                reason = ShareStatus.STOPPED
            }
        } catch (error: TimeoutCancellationException) {
            DebugLog.e(this, "После обновления за 30 секунд не завершён этап «$step»", error)
            reason = failureStatus
        } catch (error: CancellationException) {
            throw error
        } catch (error: LinkageError) {
            DebugLog.e(this, "Загрузка библиотеки", error)
            reason = ShareStatus.START_FAILED
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            DebugLog.e(this, step, error)
            transport.logFailure(error)
            if (error is SessionApi.Failure) DebugLog.i(this, "Создание сессии HTTP ${error.status}")
            reason = ShareStatus.failure(error, failureStatus)
        } finally {
            current.value = ShareStatus.STOPPING
            withContext(NonCancellable) {
                try { attempt?.close() } finally { transport.close() }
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

    override fun onTransportRevoked() {
        scope.launch { stop("VPN отключён. Показ завершён", ShareStatus.VPN_UNAVAILABLE) }
    }
}
