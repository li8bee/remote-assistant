package com.codex.screenshare

import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

internal class VpnDiagnostics(private val write: (String) -> Unit) {
    companion object {
        fun failure(error: Throwable): String = when (error) {
            is SocketTimeoutException -> "истекло время ожидания"
            is UnknownHostException -> "ошибка DNS"
            is ConnectException -> "не удалось подключиться"
            is SSLException -> "ошибка TLS"
            is ShareProblem -> error.description
            else -> error.javaClass.simpleName
        }
    }

    private var labels = emptyList<String>()
    private var finished = false

    fun status(message: String) = log(message)

    fun catalog(list: VpnProfiles.Catalog) {
        labels = list.nodes.map { it.label }
        log("Совместимых профилей: ${if (list.truncated) "более " else ""}${labels.size}. " +
            "Пропущено: ${list.skipped}, повторов: ${list.duplicates}. " +
            "Лимит для сравнения через VPN: ${VpnReachability.SHORTLIST}.")
        labels.forEachIndexed { index, label -> log("№${index + 1} $label") }
    }

    fun tcp(index: Int, result: String) = log("№${index + 1} TCP — $result")

    fun shortlist(indices: List<Int>) = log("По времени TCP — " + indices.joinToString { "№${it + 1}" })

    fun delay(index: Int, result: String) = log("№${index + 1} отклик через VPN — $result")

    fun order(indices: List<Int>, measured: Boolean) {
        val basis = if (measured) "по отклику через VPN" else "по TCP, нет замеров через VPN"
        log("Порядок подключения ($basis) — " + indices.joinToString { "№${it + 1}" })
    }

    fun tunnel(index: Int, result: String, success: Boolean = false) {
        log("№${index + 1} VPN — $result")
        if (success) log("Выбран №${index + 1} · ${labels[index]}")
    }

    @Synchronized fun finish() {
        log("Проверки завершены, VPN остановлен")
        finished = true
    }

    @Synchronized private fun log(message: String) {
        if (!finished) write("[VPN] $message")
    }
}
