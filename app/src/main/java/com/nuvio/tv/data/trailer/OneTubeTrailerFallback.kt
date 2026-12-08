package com.nuvio.tv.data.trailer

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.nuvio.tv.youtube.AccountScope
import com.nuvio.tv.youtube.YouTubeAccountScopes

private const val FALLBACK_TAG = "OneTubeTrailerFallback"
private const val FALLBACK_MAX_CLIENT_SWITCHES = 4
private const val FALLBACK_LOOKUP_TIMEOUT_MS = 20_000L
private const val FALLBACK_BUDGET_MS = 45_000L

/**
 * Headers a trailer stream needs when it is played, keyed by its exact URL. The stream from the
 * OneTube fallback is tied to the client that asked for it, so the player presents that client's
 * user-agent. Only URLs registered here get headers.
 */
object TrailerStreamHeaders {
    private const val MAX_ENTRIES = 64
    private val headers = ConcurrentHashMap<String, Map<String, String>>()

    fun register(url: String, values: Map<String, String>) {
        if (headers.size >= MAX_ENTRIES) headers.clear()
        headers[url] = values
    }

    fun headersFor(url: String): Map<String, String>? = headers[url]
}

/**
 * The last trailer source before giving up: the same YouTube lookup OneTube uses, which can get
 * past the bot checks that stop the trailer extractor. It tries the clients in turn and returns the
 * first progressive or HLS stream it gets.
 */
@Singleton
class OneTubeTrailerFallback @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    suspend fun resolve(videoId: String): TrailerPlaybackSource? = withContext(Dispatchers.IO) {
        TrailerTrace.log("OneTube fallback resolve $videoId by ${TrailerTrace.caller()}")
        val engine = runCatching { YouTubeAccountScopes.engine(context, AccountScope.ONETUBE) }
            .getOrElse {
                Log.w(FALLBACK_TAG, "OneTube engine unavailable: ${it.javaClass.simpleName}")
                return@withContext null
            }
        runCatching { engine.resetPlaybackClient() }
        val startedAt = SystemClock.elapsedRealtime()
        var switches = 0
        while (true) {
            val remaining = FALLBACK_BUDGET_MS - (SystemClock.elapsedRealtime() - startedAt)
            if (remaining <= 0L) {
                Log.w(FALLBACK_TAG, "budget used up for $videoId")
                return@withContext null
            }
            val info = runCatching {
                engine.mediaItemService.getFormatInfoObserve(videoId)
                    .timeout(minOf(FALLBACK_LOOKUP_TIMEOUT_MS, remaining), TimeUnit.MILLISECONDS)
                    .blockingFirst()
            }.getOrNull()
            if (info != null && !info.isUnplayable) {
                val url = info.urlFormats?.firstOrNull()?.url?.takeIf { it.isNotBlank() }
                    ?: info.hlsManifestUrl?.takeIf { it.isNotBlank() }
                if (url != null) {
                    val userAgent = info.clientInfo?.userAgent?.takeIf { it.isNotBlank() }
                    if (userAgent != null) {
                        TrailerStreamHeaders.register(url, mapOf("User-Agent" to userAgent))
                    }
                    Log.d(FALLBACK_TAG, "stream for $videoId via ${info.clientInfo?.clientName}")
                    return@withContext TrailerPlaybackSource(videoUrl = url)
                }
            }
            if (switches++ >= FALLBACK_MAX_CLIENT_SWITCHES) {
                Log.w(FALLBACK_TAG, "no playable stream for $videoId after $switches clients")
                return@withContext null
            }
            runCatching { engine.switchNextClientNow() }
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }
}
