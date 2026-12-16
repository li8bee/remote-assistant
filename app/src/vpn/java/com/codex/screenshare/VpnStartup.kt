package com.codex.screenshare

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** One refresh per launch. A successful broadcast never has a subscription timer running. */
internal class VpnStartup(private val windowMs: Long = 30_000L) {
    suspend fun start(
        cached: suspend () -> VpnProfiles.Catalog?,
        download: suspend (refresh: Boolean) -> VpnProfiles.Catalog,
        connect: suspend (VpnProfiles.Catalog) -> Unit,
        failed: suspend (Exception?) -> Unit,
        fallback: (IOException) -> Unit,
        captureUsed: () -> Boolean
    ) = coroutineScope {
        // Run the timer independently of blocking HTTP calls and cleanup of the old tunnel.
        val update = async(start = CoroutineStart.UNDISPATCHED) {
            delay(windowMs)
            try {
                Result.success(download(true))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Result.failure(error)
            }
        }
        var previous: VpnProfiles.Catalog? = null
        try {
            var failure: Exception? = null
            val ready = withTimeoutOrNull(windowMs) {
                try {
                    val profiles = cached() ?: download(false)
                    previous = profiles
                    connect(profiles)
                    true
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    failure = error
                    false
                }
            }
            if (ready == true) return@coroutineScope
            currentCoroutineContext().ensureActive()
            failed(failure)
            val refreshed = update.await()
            currentCoroutineContext().ensureActive()
            if (captureUsed()) {
                refreshed.getOrThrow()
                throw ShareProblem("Подписка обновлена. Для повторного показа подтвердите захват экрана заново", ShareStatus.NEW_CONSENT)
            }
            val profiles = refreshed.getOrElse { error ->
                val saved = previous
                if (error !is IOException || saved == null) throw error
                fallback(error)
                saved
            }
            withTimeout(windowMs) { connect(profiles) }
        } finally {
            update.cancel()
        }
    }
}
