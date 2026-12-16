package com.codex.screenshare

import android.net.Network
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit

/** Probe each configured public endpoint once. Never use these times to rank profiles. */
internal object VpnReachability {
    suspend fun check(network: Network?, nodes: List<VpnProfiles.Profile>, report: VpnDiagnostics) = coroutineScope {
        val slots = Semaphore(4)
        val groups = nodes.indices.groupBy { nodes[it].host.lowercase() to nodes[it].port }
        for ((endpoint, indices) in groups) launch(Dispatchers.IO) {
            slots.withPermit {
                ensureActive()
                val result = try {
                    if (network == null) "нет исходной сети"
                    else probe(network, endpoint.first, endpoint.second)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    VpnDiagnostics.failure(error)
                }
                ensureActive()
                indices.forEach { report.tcp(it, result) }
            }
        }
    }

    private fun probe(network: Network, host: String, port: Int): String {
        val address = network.getAllByName(host).firstOrNull(::publicAddress)
            ?: return "нет публичного адреса, пропущено"
        network.socketFactory.createSocket().use { socket ->
            val start = System.nanoTime()
            socket.connect(InetSocketAddress(address, port), 2500)
            val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            return "порт доступен, $ms мс"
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
