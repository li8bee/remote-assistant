package com.codex.screenshare

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.util.Base64
import java.util.UUID

/** Accept only supported share links. Provider-supplied core configs are never executed. */
internal object VpnProfiles {
    const val MTU = 1400

    private const val MAX_PROFILES = 64
    const val MAX_ATTEMPTS = 3

    // Keep the credential-bearing JSON out of generated toString() methods.
    class Profile(val host: String, val port: Int, val label: String, val config: String)
    class Catalog(val nodes: List<Profile>, val skipped: Int, val duplicates: Int, val truncated: Boolean) {
        val candidates get() = nodes.take(MAX_ATTEMPTS)
    }

    fun read(body: String): Catalog {
        val text = body.trim().removePrefix("\uFEFF")
        val links = if ("://" in text) text else {
            val base64 = text.filterNot(Char::isWhitespace).replace('-', '+').replace('_', '/')
            runCatching { String(Base64.getDecoder().decode(base64), Charsets.UTF_8) }.getOrNull()
                ?: return Catalog(emptyList(), 0, 0, false)
        }
        val nodes = mutableListOf<Profile>()
        val seen = mutableSetOf<String>()
        var skipped = 0
        var duplicates = 0
        for (line in links.lineSequence().map { it.trim() }) {
            if (line.isBlank() || line.startsWith('#')) continue
            val raw = line.substringBefore('#')
            if (raw.length >= 8192 || !(raw.startsWith("vless://") || raw.startsWith("trojan://"))) {
                skipped++
                continue
            }
            if (!seen.add(raw)) {
                duplicates++
                continue
            }
            val profile = runCatching { config(URI(raw), line.substringAfter('#', "")) }.getOrNull()
            if (profile == null) skipped++
            else if (nodes.size == MAX_PROFILES) return Catalog(nodes, skipped, duplicates, true)
            else nodes.add(profile)
        }
        return Catalog(nodes, skipped, duplicates, false)
    }

    private fun decode(s: String) = URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")

    private val safeName = Regex("""[\p{L}\p{M}\p{N}\p{So} .()|,–—_-]{1,48}""")
    private val identifier = Regex("""[a-zA-Z0-9_-]{16,}|\d{7,}""")

    private fun displayName(fragment: String, secret: String): String {
        if (fragment.length !in 1..512) return ""
        val name = runCatching { decode(fragment).trim() }.getOrNull() ?: return ""
        if (!safeName.matches(name) || identifier.containsMatchIn(name) || name.contains(secret, true)) return ""
        return "$name · "
    }

    private fun config(link: URI, fragment: String): Profile {
        val address = requireNotNull(link.host).removeSurrounding("[", "]")
        require(address !in listOf(SessionApi.SERVER_IP, "0.0.0.0", "localhost", "::1", "::"))
        require(!address.startsWith("127.") && link.port in 2..65535)
        val secret = requireNotNull(link.userInfo)
        require(secret.isNotBlank() && secret.length <= 512)
        val params = link.rawQuery.orEmpty().split('&').associate {
            it.substringBefore('=') to decode(it.substringAfter('=', ""))
        }
        fun param(key: String, fallback: String = "") = params[key]?.takeIf(String::isNotBlank) ?: fallback
        val protocol = link.scheme
        val node = JSONObject().put("address", address).put("port", link.port)
        val settings = JSONObject()
        if (protocol == "vless") {
            require(UUID.fromString(secret) != UUID(0, 0))
            val user = JSONObject().put("id", secret).put("encryption", param("encryption", "none"))
                .put("flow", param("flow"))
            node.put("users", JSONArray().put(user))
            settings.put("vnext", JSONArray().put(node))
        } else {
            settings.put("servers", JSONArray().put(node.put("password", secret)))
        }
        val security = param("security", if (protocol == "trojan") "tls" else "none")
        val network = param("type", "tcp")
        val stream = JSONObject().put("network", network).put("security", security)
        val secure = JSONObject().put("serverName", param("sni", address))
            .put("fingerprint", param("fp", "chrome"))
        when (security) {
            "reality" -> {
                require(param("pbk").isNotEmpty() && param("sni").isNotEmpty())
                secure.put("publicKey", param("pbk")).put("shortId", param("sid"))
                    .put("spiderX", param("spx"))
                stream.put("realitySettings", secure)
            }
            "tls" -> {
                if (param("alpn").isNotEmpty()) secure.put("alpn", JSONArray(param("alpn").split(',')))
                stream.put("tlsSettings", secure)
            }
            else -> error("Unsupported transport security")
        }
        val path = param("path", "/")
        val host = param("host", param("sni", address))
        when (network) {
            "tcp", "raw" -> require(param("headerType", "none") == "none")
            "ws" -> stream.put("wsSettings", JSONObject().put("path", path).put("host", host))
            "grpc" -> stream.put("grpcSettings", JSONObject().put("serviceName", param("serviceName"))
                .put("authority", param("authority")).put("multiMode", param("mode") == "multi"))
            "xhttp" -> stream.put("xhttpSettings", JSONObject().put("path", path)
                .put("host", host).put("mode", param("mode", "auto")))
            "httpupgrade" -> stream.put("httpupgradeSettings", JSONObject().put("host", host).put("path", path))
            else -> error("Unsupported network")
        }
        val inbound = JSONObject().put("protocol", "tun").put("tag", "screen")
            .put("settings", JSONObject().put("name", "screen").put("mtu", MTU))
        val outbound = JSONObject().put("protocol", protocol).put("tag", "vpn")
            .put("settings", settings).put("streamSettings", stream)
        val json = JSONObject().put("log", JSONObject().put("loglevel", "none"))
            .put("inbounds", JSONArray().put(inbound))
            .put("outbounds", JSONArray().put(outbound)).toString()
        val label = displayName(fragment, secret) + "${protocol.uppercase()} · $network/$security · порт ${link.port}"
        return Profile(address, link.port, label, json)
    }
}
