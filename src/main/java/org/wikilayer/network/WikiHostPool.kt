package org.wikilayer.network

import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** The host and typed reason recorded for one failed attempt. */
data class WikiHostFailure(
    val host: String,
    val reason: Reason,
) {
    sealed interface Reason {
        data class Network(
            val kind: NetworkKind,
        ) : Reason

        data class Http(
            val status: Int,
        ) : Reason

        data class Browser(
            val description: String,
        ) : Reason
    }
}

/** The network condition that prevented a host from answering. */
enum class NetworkKind {
    TIMEOUT,
    DNS,
    TLS,
    CONNECTION,
    IO,
}

/** An ordered set of hosts that remembers the last successful selection. */
class WikiHostPool(
    primary: String,
    mirrors: List<String> = emptyList(),
    preferred: String? = null,
    private val failoverHttpStatuses: Set<Int> = setOf(UNAVAILABLE_FOR_LEGAL_REASONS),
    private val didSelect: (String) -> Unit = {},
) {
    private val hosts = (listOf(primary) + mirrors).distinct()
    private var selected = preferred?.takeIf(hosts::contains) ?: primary

    @Synchronized
    fun candidates(): List<String> = listOf(selected) + hosts.filterNot { it == selected }

    @Synchronized
    fun select(host: String) {
        if (selected == host) return
        selected = host
        didSelect(host)
    }

    @Synchronized
    internal fun selectedHost(): String = selected

    fun shouldFailover(afterHttpStatus: Int): Boolean = afterHttpStatus in failoverHttpStatuses

    private companion object {
        const val UNAVAILABLE_FOR_LEGAL_REASONS = 451
    }
}

internal suspend fun <T> onAvailableHost(
    pool: WikiHostPool,
    operation: suspend (String) -> T,
): T {
    val failures = mutableListOf<WikiHostFailure>()
    for (host in pool.candidates()) {
        try {
            return operation(host).also { pool.select(host) }
        } catch (error: IOException) {
            failures += pool.failoverFailure(host, error) ?: throw error
        }
    }
    throw WikiApiError.Unreachable(failures)
}

internal suspend fun <T> onSelectedHost(
    pool: WikiHostPool,
    operation: suspend (String) -> T,
): T {
    val host = pool.selectedHost()
    return try {
        operation(host)
    } catch (error: IOException) {
        val failure = error.networkFailureOf(host) ?: throw error
        throw WikiApiError.Unreachable(listOf(failure), error)
    }
}

private fun WikiHostPool.failoverFailure(
    host: String,
    error: IOException,
): WikiHostFailure? =
    if (error is WikiApiError.Status) {
        WikiHostFailure(host, WikiHostFailure.Reason.Http(error.code)).takeIf { shouldFailover(error.code) }
    } else {
        error.networkFailureOf(host)
    }

private fun IOException.networkFailureOf(host: String): WikiHostFailure? =
    if (this is WikiApiError || saysTheCallerStopped()) {
        null
    } else {
        WikiHostFailure(host, WikiHostFailure.Reason.Network(kind()))
    }

internal fun IOException.saysTheCallerStopped(): Boolean = message == "Canceled"

internal fun IOException.kind(): NetworkKind =
    when (this) {
        is SocketTimeoutException -> NetworkKind.TIMEOUT
        is UnknownHostException -> NetworkKind.DNS
        is SSLException -> NetworkKind.TLS
        is ConnectException -> NetworkKind.CONNECTION
        else -> NetworkKind.IO
    }
