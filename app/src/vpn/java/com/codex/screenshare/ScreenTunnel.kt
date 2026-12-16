package com.codex.screenshare

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import go.Seq
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import org.json.JSONObject
import java.net.URL
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/** All calls run on IO, serially within the single broadcast job. */
internal class ScreenTunnel(private val service: ScreenShareService, private val diagnostics: VpnDiagnostics) {
    private val connectivity = service.getSystemService(ConnectivityManager::class.java)
    private var tun: ParcelFileDescriptor? = null
    private var core: CoreController? = null
    private val callbacks = object : CoreCallbackHandler {
        override fun startup() = 0L
        override fun shutdown() = 0L
        override fun onEmitStatus(code: Long, message: String?) = 0L
    }

    suspend fun start(profiles: VpnProfiles.Catalog, serviceScope: CoroutineScope): Network {
        Seq.setContext(service.applicationContext)
        Libv2ray.initCoreEnv(service.filesDir.absolutePath, "")
        val network = connectivity.activeNetwork ?: throw ShareProblem("Нет активного подключения к сети", ShareStatus.NO_INTERNET)
        val order = VpnReachability.rank(serviceScope, profiles.nodes, diagnostics,
            tcp = { host, port -> VpnReachability.probe(network, host, port) },
            viaVpn = { profile -> Libv2ray.measureOutboundDelay(profile.config, SessionApi.HEALTH_URL) })
        currentCoroutineContext().ensureActive()
        diagnostics.status("Проверка выбранного маршрута через VPN…")
        tun = service.openTunnel() ?: throw ShareProblem("Android не разрешил создать VPN")
        val vpn = awaitVpn()
        for (index in order) {
            val profile = profiles.nodes[index]
            currentCoroutineContext().ensureActive()
            diagnostics.tunnel(index, "проверка…")
            val client = Libv2ray.newCoreController(callbacks)
            core = client
            val start = System.nanoTime()
            var stage = "запуск Xray"
            fun elapsed() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            try {
                client.startLoop(profile.config, checkNotNull(tun).fd)
                check(client.isRunning)
                currentCoroutineContext().ensureActive()
                stage = "HTTPS /api/health"
                val error = healthError(vpn)
                currentCoroutineContext().ensureActive()
                if (error == null) {
                    diagnostics.tunnel(index, "$stage · HTTP 200, OK · ${elapsed()} мс", success = true)
                    return vpn
                }
                diagnostics.tunnel(index, "$stage · $error · ${elapsed()} мс")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                diagnostics.tunnel(index, "$stage · ${VpnDiagnostics.failure(error)} · ${elapsed()} мс")
            }
            client.stopLoop()
            core = null
        }
        throw ShareProblem("Сервер трансляции недоступен через VPN. Показ не начат", ShareStatus.NO_SERVER)
    }

    private suspend fun awaitVpn(): Network {
        repeat(50) {
            val network = connectivity.activeNetwork
            if (network != null && connectivity.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true &&
                connectivity.getLinkProperties(network)?.linkAddresses?.any {
                    it.address.hostAddress == ADDRESS
                } == true) return network
            delay(100)
        }
        throw ShareProblem("Android не активировал маршрут VPN")
    }

    private fun healthError(network: Network): String? {
        val http = network.openConnection(URL(SessionApi.HEALTH_URL)) as HttpsURLConnection
        try {
            http.instanceFollowRedirects = false
            http.connectTimeout = 5000
            http.readTimeout = 5000
            http.useCaches = false
            http.setRequestProperty("Connection", "close")
            val code = http.responseCode
            if (code != 200) return "HTTP $code"
            val ok = http.inputStream.bufferedReader().use {
                JSONObject(it.readText()).optBoolean("ok")
            }
            return if (ok) null else "HTTP 200 без подтверждения готовности"
        } finally {
            http.disconnect()
        }
    }

    fun close() {
        runCatching { core?.stopLoop() }.onFailure { DebugLog.e(service, "Завершение VPN", it) }
        core = null
        runCatching { tun?.close() }.onFailure { DebugLog.e(service, "Закрытие TUN", it) }
        tun = null
    }

    companion object {
        const val ADDRESS = "10.203.10.2"
    }
}
