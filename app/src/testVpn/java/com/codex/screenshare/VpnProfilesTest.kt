package com.codex.screenshare

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64
import kotlinx.coroutines.runBlocking
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

class VpnProfilesTest {
    private val id = "12345678-1234-4321-80ab-0123456789ab"
    private val link = "vless://$id@node.example.org:443?security=reality&type=tcp&sni=example.org&pbk=mockKey&sid=ab&flow=xtls-rprx-vision#Test"
    private val dummy = "vless://00000000-0000-0000-0000-000000000000@127.0.0.1:1?security=none&type=tcp"

    @Test fun readsSubscriptionAndBuildsOneTunWithNoDirectFallback() {
        val input = Base64.getEncoder().encodeToString("$dummy\n$link\r\n$link".toByteArray())
        val catalog = VpnProfiles.read(input)
        assertEquals(1, catalog.skipped)
        assertEquals(1, catalog.duplicates)
        val config = JSONObject(catalog.nodes.single().config)
        assertEquals("tun", config.getJSONArray("inbounds").getJSONObject(0).getString("protocol"))
        assertEquals(1, config.getJSONArray("outbounds").length())
        val proxy = config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("vless", proxy.getString("protocol"))
        assertEquals("mockKey", proxy.getJSONObject("streamSettings").getJSONObject("realitySettings").getString("publicKey"))
        val user = proxy.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            .getJSONArray("users").getJSONObject(0)
        assertEquals(id, user.getString("id"))
        assertEquals("xtls-rprx-vision", user.getString("flow"))
    }

    @Test fun parsesTrojanAndEncodedPath() {
        val config = JSONObject(VpnProfiles.read("trojan://fake@node.example.org:443?type=ws&security=tls&path=%2Ftest%3Fa%3D1").nodes.single().config)
        val proxy = config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("/test?a=1", proxy.getJSONObject("streamSettings").getJSONObject("wsSettings").getString("path"))
    }

    @Test fun rejectsInvalidResponses() {
        for (input in listOf(dummy, "<html>error</html>", "{}", "not base64", link.replace("mockKey", ""),
            link.replace("node.example.org", SessionApi.SERVER_IP), link.replace("reality", "none"))) {
            assertTrue(VpnProfiles.read(input).nodes.isEmpty())
        }
    }

    private fun catalog(count: Int) = VpnProfiles.read((1..count).joinToString("\n") {
        link.replace("node.", "node$it.").replace("#Test", "#Test$it")
    })

    @Test fun comparesRealRouteDelayAmongFastestTcpProfiles() = runBlocking {
        val catalog = catalog(10)
        val logs = mutableListOf<String>()
        val diagnostics = VpnDiagnostics { logs.add(it) }
        diagnostics.catalog(catalog)
        val times = listOf(50L, 60L, 70L, 80L, 90L, 40L, 30L, 20L, 10L, 8L)
        val order = VpnReachability.rank(this, catalog.nodes, diagnostics, { host, _ ->
            times[catalog.nodes.indexOfFirst { it.host == host }]
        }, { profile ->
            when (catalog.nodes.indexOf(profile)) {
                9 -> throw SocketTimeoutException()
                8 -> 200L
                7 -> 75L
                6 -> 75L
                5 -> 35L
                else -> error("outside shortlist")
            }
        })
        assertEquals(listOf(5, 7, 6, 8, 9), order)
        diagnostics.tunnel(order.first(), "HTTP 503")
        diagnostics.tunnel(order[1], "HTTP 200", success = true)
        val report = logs.joinToString("\n")
        assertTrue(report.contains("Выбран №8 · Test8"))
        assertTrue(report.contains("№8 отклик через VPN — 75 мс"))
    }

    @Test fun fallsBackToStableTcpOrderAndSkipsFailedPorts() = runBlocking {
        val catalog = catalog(4)
        val diagnostics = VpnDiagnostics {}
        diagnostics.catalog(catalog)
        val order = VpnReachability.rank(this, catalog.nodes, diagnostics, { host, _ ->
            when (host) {
                "node1.example.org" -> throw SocketTimeoutException()
                "node2.example.org" -> 60L
                else -> 15L
            }
        }, { -1L })
        assertEquals(listOf(2, 3, 1), order)
    }

    @Test fun measuresSharedEndpointsOnceButComparesDifferentTransports() = runBlocking {
        val catalog = VpnProfiles.read(link + "\n" + link.replace("type=tcp", "type=ws"))
        val diagnostics = VpnDiagnostics {}
        diagnostics.catalog(catalog)
        val probes = AtomicInteger()
        val order = VpnReachability.rank(this, catalog.nodes, diagnostics, { _, _ ->
            probes.incrementAndGet()
            10L
        }, { if (it.label.contains("ws/")) 20L else 100L })
        assertEquals(1, probes.get())
        assertEquals(listOf(1, 0), order)
    }

    @Test fun noOpenPortStopsBeforeVpn() = runBlocking {
        val catalog = catalog(3)
        val diagnostics = VpnDiagnostics {}
        diagnostics.catalog(catalog)
        val failure = runCatching {
            VpnReachability.rank(this, catalog.nodes, diagnostics, { _, _ -> throw SocketTimeoutException() },
                { error("unexpected vpn") })
        }.exceptionOrNull()
        assertTrue(failure is ShareProblem)
    }

    @Test fun timeoutUsesOnlyMeasurementsAlreadyReceived() = runBlocking {
        val values = VpnReachability.measure(this, listOf(1, 2), 2, 200) {
            if (it == 1) Thread.sleep(450)
            25L
        }
        assertEquals(setOf(2), values.keys)
    }

    @Test fun labelsAreDecodedAndDoNotExposeCredentials() {
        fun label(name: String) = VpnProfiles.read(link.substringBefore('#') + "#" + name).nodes.single().label
        assertEquals("🇩🇪 Berlin 1 · VLESS · tcp/reality · порт 443", label("🇩🇪%20Berlin%201"))
        for (name in listOf(id, "https%3A%2F%2Fprivate", "a%0Ab", "phone%40mail.com", "x%3Dy", "bad%")) {
            assertEquals("VLESS · tcp/reality · порт 443", label(name))
        }
        val node = VpnProfiles.read("trojan://password@host.example:443#password").nodes.single()
        assertFalse(node.label.contains("password"))
        assertFalse(node.toString().contains("password"))
    }

    @Test fun boundsTheDiagnosticList() {
        val lines = (1..65).joinToString("\n") { link.replace("node.", "node$it.") }
        val catalog = VpnProfiles.read(lines)
        assertTrue(catalog.truncated)
        assertEquals(64, catalog.nodes.size)
    }

    @Test fun reportDistinguishesPortAccessFromVpnSuccessAndSurvivesStop() {
        val logs = mutableListOf<String>()
        val diagnostics = VpnDiagnostics { logs.add(it) }
        diagnostics.catalog(VpnProfiles.read((1..4).joinToString("\n") {
            link.replace("node.", "node$it.").replace("#Test", "#Test$it")
        }))
        diagnostics.tcp(0, "порт доступен")
        diagnostics.shortlist(listOf(0, 1, 2))
        diagnostics.tunnel(0, "HTTP 503")
        diagnostics.tunnel(1, "HTTP 200", success = true)
        diagnostics.finish()
        diagnostics.tcp(2, "запоздалый результат")
        val report = logs.joinToString("\n")
        assertTrue(report.contains("Выбран №2 · Test2"))
        assertTrue(report.contains("№1 TCP — порт доступен"))
        assertTrue(report.contains("№1 VPN — HTTP 503"))
        assertTrue(report.contains("По времени TCP — №1, №2, №3"))
        assertTrue(report.contains("Проверки завершены, VPN остановлен"))
        assertFalse(report.contains("запоздалый"))
        assertTrue(logs.any { it.contains("Выбран №2") })
        for (secret in listOf(id, "mockKey", "vless://", "example.org")) {
            assertFalse(report.contains(secret))
            assertFalse(logs.any { it.contains(secret) })
        }
    }

    @Test fun excludesNonPublicAddressesFromPortChecks() {
        for (ip in listOf("127.0.0.1", "10.0.0.1", "192.168.1.2", "100.64.1.2", "169.254.1.1", "::1",
            "fd00::1", "fe80::1", "224.0.0.1", SessionApi.SERVER_IP)) {
            assertFalse(ip, VpnReachability.publicAddress(java.net.InetAddress.getByName(ip)))
        }
        assertTrue(VpnReachability.publicAddress(java.net.InetAddress.getByName("8.8.8.8")))
    }
}
