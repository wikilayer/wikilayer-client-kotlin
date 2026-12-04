package org.wikilayer.network

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.BufferedSource
import org.wikilayer.network.model.Credential
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.min

/** Supplies the credential to use for the next live-channel connection. */
fun interface Signing {
    fun credentialNow(): Credential?
}

internal class Redial(
    val firstMillis: Long,
    private val longestMillis: Long,
) {
    fun doubledUpToLongest(waitedMillis: Long): Long = min(waitedMillis * 2, longestMillis)
}

/** A reconnecting server-sent-event channel for wiki change signals. */
class WikiChannel internal constructor(
    private val hosts: WikiHostPool,
    client: OkHttpClient,
    private val reader: Signing = Signing { null },
    private val redial: Redial = Redial(FIRST_RETRY_MILLIS, LONGEST_RETRY_MILLIS),
    private val onFailure: (Long, Throwable) -> Unit = { _, _ -> },
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(
        hosts: WikiHostPool = WikiHostConfiguration.bundled.pool(),
        reader: Signing = Signing { null },
        firstRetryMillis: Long = FIRST_RETRY_MILLIS,
        longestRetryMillis: Long = LONGEST_RETRY_MILLIS,
        onFailure: (Long, Throwable) -> Unit = { _, _ -> },
    ) : this(hosts, ClientDefaults.http(), reader, Redial(firstRetryMillis, longestRetryMillis), onFailure)

    internal constructor(
        baseUrl: String,
        client: OkHttpClient,
        reader: Signing = Signing { null },
        firstRetryMillis: Long = FIRST_RETRY_MILLIS,
        longestRetryMillis: Long = LONGEST_RETRY_MILLIS,
        onFailure: (Long, Throwable) -> Unit = { _, _ -> },
    ) : this(WikiHostPool(baseUrl), client, reader, Redial(firstRetryMillis, longestRetryMillis), onFailure)

    private val listeningWithoutGivingUpOnAQuietConnection =
        client
            .newBuilder()
            .readTimeout(NO_READ_TIMEOUT, TimeUnit.MILLISECONDS)
            .build()

    /** Returns a flow that emits when the wiki may have new synchronized data. */
    fun changes(inWiki: Long): Flow<Unit> =
        flow {
            var retry = redial.firstMillis
            while (true) {
                try {
                    onAvailableHost(hosts) { host ->
                        listen(host, inWiki) { emit(Unit) }
                    }
                    retry = redial.firstMillis
                } catch (networkGone: IOException) {
                    dropped(inWiki, networkGone)
                } catch (clientAlreadyClosed: IllegalStateException) {
                    dropped(inWiki, clientAlreadyClosed)
                } catch (redirectThatIsNoAddress: IllegalArgumentException) {
                    dropped(inWiki, redirectThatIsNoAddress)
                }
                delay(retry)
                retry = redial.doubledUpToLongest(retry)
            }
        }.flowOn(io)

    private suspend fun dropped(
        wikiId: Long,
        cause: Exception,
    ) {
        currentCoroutineContext().ensureActive()
        onFailure(wikiId, cause)
    }

    private suspend fun listen(
        host: String,
        wikiId: Long,
        changed: suspend () -> Unit,
    ) {
        val signedAs = reader.credentialNow()
        val request =
            Request
                .Builder()
                .url("${host.trimEnd('/')}/api/wikis/$wikiId/events")
                .header("Accept", "text/event-stream")
                .apply { if (signedAs != null) header("Authorization", "Bearer ${signedAs.token}") }
                .build()

        val call = listeningWithoutGivingUpOnAQuietConnection.newCall(request)
        coroutineScope {
            val unparkTheBlockedReadOnCancel =
                launch {
                    try {
                        awaitCancellation()
                    } finally {
                        call.cancel()
                    }
                }
            try {
                call.execute().use { response ->
                    if (response.code != OPEN_AND_STREAMING) throw WikiApiError.Status(response.code)
                    hosts.select(host)
                    read(response.body.source(), changed)
                }
            } finally {
                unparkTheBlockedReadOnCancel.cancel()
            }
        }
    }

    private suspend fun read(
        source: BufferedSource,
        changed: suspend () -> Unit,
    ) {
        while (!source.exhausted()) {
            currentCoroutineContext().ensureActive()
            if (source.readUtf8LineStrict() == CHANGED) changed()
        }
    }

    private companion object {
        const val OPEN_AND_STREAMING = 200
        const val CHANGED = "event: changed"
        const val NO_READ_TIMEOUT = 0L
        const val FIRST_RETRY_MILLIS = 2_000L
        const val LONGEST_RETRY_MILLIS = 60_000L
    }
}
