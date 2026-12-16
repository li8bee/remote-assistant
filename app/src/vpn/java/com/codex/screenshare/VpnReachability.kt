package com.codex.screenshare

import android.net.Network
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit

internal object VpnReachability {
    const val SHORTLIST = 5

    suspend fun rank(
        serviceScope: CoroutineScope,
        nodes: List<VpnProfiles.Profile>,
        report: VpnDiagnostics,
        tcp: (String, Int) -> Long,
        viaVpn: (VpnProfiles.Profile) -> Long
    ): List<Int> {
        report.status("Измеряем время TCP-подключения…")
        val groups = nodes.indices.groupBy { nodes[it].host.lowercase() to nodes[it].port }
        val times = mutableMapOf<Int, Long>()
        val results = measure(serviceScope, groups.keys, 12, 3000) { (host, port) -> tcp(host, port) }
        for ((endpoint, indices) in groups) {
            val result = results[endpoint]
            val ms = result?.getOrNull()
            val text = if (ms != null) "порт доступен, $ms мс" else failure(result)
            for (index in indices) {
                if (ms != null) times[index] = ms
                report.tcp(index, text)
            }
        }
        if (times.isEmpty()) throw ShareProblem("Нет доступных VPN-узлов. Проверьте подключение и повторите запуск")
        val shortlist = times.keys.sortedWith(compareBy<Int> { times[it] }.thenBy { it }).take(SHORTLIST)
        report.shortlist(shortlist)
        if (shortlist.size == 1) return shortlist

        report.status("Сравниваем отклик сервера трансляции через VPN…")
        val delays = measure(serviceScope, shortlist, SHORTLIST, 2500) { viaVpn(nodes[it]) }
        for (index in shortlist) {
            val result = delays[index]
            val ms = result?.getOrNull()
            report.delay(index, if (ms == null) failure(result) else "$ms мс")
        }
        // Stable sort preserves TCP order on ties. The real tunnel must still pass HTTPS health.
        val order = shortlist.sortedBy { delays[it]?.getOrNull() ?: Long.MAX_VALUE }
        report.order(order, delays.values.any { it.isSuccess })
        return order
    }

    private fun failure(result: Result<Long>?): String =
        result?.exceptionOrNull()?.let(VpnDiagnostics::failure) ?: "истекло время замера"

    // DNS and native Xray calls can outlive cancellation. Keep a bounded wait in the broadcast
    // job and let workers only deliver to this round's channel, never directly to the UI.
    internal suspend fun <K> measure(
        serviceScope: CoroutineScope, keys: Collection<K>, parallelism: Int, timeoutMs: Long,
        probe: (K) -> Long
    ): Map<K, Result<Long>> {
        val events = Channel<Pair<K, Result<Long>>>(keys.size)
        val slots = Semaphore(parallelism)
        val workers = serviceScope.launch(Dispatchers.IO) {
            for (key in keys) launch {
                slots.withPermit {
                    ensureActive()
                    val value = try {
                        val ms = probe(key)
                        if (ms < 0) throw ShareProblem("нет отклика")
                        Result.success(ms)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Result.failure(error)
                    } catch (error: UnsatisfiedLinkError) {
                        Result.failure(error)
                    }
                    ensureActive()
                    events.trySend(key to value)
                }
            }
        }
        val values = mutableMapOf<K, Result<Long>>()
        try {
            withTimeoutOrNull(timeoutMs) {
                repeat(keys.size) {
                    val (key, result) = events.receive()
                    values[key] = result
                }
            }
            currentCoroutineContext().ensureActive()
            return values
        } finally {
            workers.cancel()
            events.cancel()
        }
    }

    internal fun probe(network: Network, host: String, port: Int): Long {
        val address = network.getAllByName(host).firstOrNull(::publicAddress)
            ?: throw ShareProblem("нет публичного адреса, пропущено")
        network.socketFactory.createSocket().use { socket ->
            val start = System.nanoTime()
            socket.connect(InetSocketAddress(address, port), 1500)
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        }
    }

    internal fun publicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLinkLocalAddress || address.isLoopbackAddress ||
            address.isMulticastAddress || address.isSiteLocalAddress ||
            address.hostAddress == SessionApi.SERVER_IP) return false
        val bytes = address.address.map { it.toInt() and 255 }
        if (bytes.size == 16) return bytes[0] in 0x20..0x3f &&
            bytes.take(4) != listOf(0x20, 1, 0x0d, 0xb8) && bytes.take(2) != listOf(0x20, 2)
        val (a, b, c) = bytes
        return a in 1..223 && !(a == 100 && b in 64..127) &&
            !(a == 192 && b == 0 && c in listOf(0, 2)) &&
            !(a == 198 && (b in 18..19 || (b == 51 && c == 100))) &&
            !(a == 203 && b == 0 && c == 113)
    }
}
