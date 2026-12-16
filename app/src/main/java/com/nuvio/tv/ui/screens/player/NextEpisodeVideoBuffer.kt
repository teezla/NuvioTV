package com.nuvio.tv.ui.screens.player

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.EOFException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** One transient, bounded prefix. Never stores URLs or video to disk. ExoPlayer only. */
@UnstableApi
internal class NextEpisodeVideoBuffer(private val context: Context) {
    internal data class Prefix(
        val videoId: String,
        val url: String,
        val headers: Map<String, String>,
        val data: ByteArray,
        val total: Long,
        val createdMs: Long
    ) {
        fun matches(url: String, headers: Map<String, String>): Boolean =
            this.url == url && this.headers == headers &&
                SystemClock.elapsedRealtime() - createdMs < 120_000
    }

    private val pending = AtomicReference<Prefix?>()
    private val armed = AtomicReference<Prefix?>()
    private val downloadMutex = Mutex()

    fun clear() {
        pending.set(null)
        armed.set(null)
    }

    // Never serve speculative bytes on a rebuild of the CURRENT episode. The real episode
    // switch must explicitly authorize the exact predicted episode, URL and headers.
    fun armForPlayback(videoId: String?, url: String, headers: Map<String, String>) {
        armed.set(pending.getAndSet(null)?.takeIf {
            it.videoId == videoId && it.matches(url, headers)
        })
    }

    fun expire() {
        for (ref in listOf(pending, armed)) {
            val cached = ref.get() ?: continue
            if (SystemClock.elapsedRealtime() - cached.createdMs >= 120_000) ref.compareAndSet(cached, null)
        }
    }

    private fun memoryAvailable(bytes: Int): Boolean {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        val runtime = Runtime.getRuntime()
        val heapFree = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        return !info.lowMemory && info.availMem - info.threshold > bytes.toLong() * 2 &&
            heapFree > bytes.toLong() + 32L * 1024L * 1024L
    }

    /** Caller runs on player/main scope. Poll player state there while IO runs off-thread. */
    suspend fun warm(videoId: String, url: String, headers: Map<String, String>, capMb: Int, canWarm: () -> Boolean) {
        downloadMutex.withLock { warmLocked(videoId, url, headers, capMb, canWarm) }
    }

    private suspend fun warmLocked(videoId: String, url: String, headers: Map<String, String>,
                                   capMb: Int, canWarm: () -> Boolean) {
        val cap = capMb.coerceIn(8, 64) * 1024 * 1024
        if (pending.get()?.let { it.videoId == videoId && it.matches(url, headers) && it.data.size <= cap } == true) return
        clear()
        val httpUrl = url.toHttpUrlOrNull() ?: return
        if (PlayerMediaSourceFactory.isLoopbackUrl(url) || httpUrl.username.isNotEmpty() ||
            httpUrl.password.isNotEmpty() || !canWarm() || !memoryAvailable(cap)) return
        // Avoid proxy-specific cookies, conditional requests, compressed and mutable responses.
        if (headers.keys.any { it.equals("Accept-Encoding", true) || it.startsWith("If-", true) ||
                    it.equals("Cookie", true) }) return
        try {
            val req = Request.Builder().url(httpUrl)
            for ((key, value) in headers) req.header(key, value)
            req.header("Range", "bytes=0-${cap - 1}")
                .header("Accept-Encoding", "identity")
                .header("User-Agent", PlayerPlaybackNetworking.effectiveUserAgent(headers))
            // Use a separate single call; never start a second decoder or parallel chunk session.
            val client = PlayerPlaybackNetworking.playbackHttpClient.newBuilder()
                .callTimeout(10, TimeUnit.SECONDS)
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .build()
            val call = client.newCall(req.build())
            coroutineScope {
                val download = async(Dispatchers.IO) {
                    call.execute().use { response ->
                        if (response.code != 206 ||
                            response.header("Content-Encoding")?.let { !it.equals("identity", true) } == true) {
                            return@async null
                        }
                        val contentType = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
                        if (contentType != null && contentType !in
                            setOf("video/x-matroska", "video/mp4", "video/webm", "application/octet-stream",
                                "application/x-matroska", "binary/octet-stream")) return@async null
                        val range = NextEpisodePrefixRange.parse(response.header("Content-Range"), cap) ?: return@async null
                        // Never grow/copy the allocation: one exact-size prefix array.
                        val bytes = ByteArray(range.length)
                        val body = response.body ?: return@async null
                        val input = body.byteStream()
                        var offset = 0
                        while (offset < bytes.size) {
                            val n = input.read(bytes, offset, minOf(64 * 1024, bytes.size - offset))
                            if (n <= 0) return@async null
                            offset += n
                        }
                        Prefix(videoId, url, headers.toMap(), bytes, range.total, SystemClock.elapsedRealtime())
                    }
                }
                try {
                    while (!download.isCompleted) {
                        if (!canWarm()) {
                            call.cancel()
                            break
                        }
                        delay(150)
                    }
                    val prefix = download.await()
                    if (prefix != null && canWarm()) {
                        pending.set(prefix)
                        Log.d(TAG, "Warmed ${prefix.data.size} bytes")
                    }
                } finally {
                    // Cancels blocked HTTP IO on seek, buffering, source change or player exit.
                    call.cancel()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Speculation is never a playback failure. No URLs or headers in logs.
            Log.d(TAG, "Pre-buffer skipped or interrupted")
        }
    }

    fun wrapIfMatching(url: String, headers: Map<String, String>, upstream: DataSource.Factory): DataSource.Factory {
        val prefix = armed.getAndSet(null)?.takeIf { it.matches(url, headers) } ?: return upstream
        Log.d(TAG, "Matched pre-buffer: ${prefix.data.size} bytes available to playback")
        // Single consumer; any later open/seek falls back to the normal source.
        val once = AtomicReference<Prefix?>(prefix)
        return DataSource.Factory { PrefixDataSource(upstream.createDataSource(), once) }
    }

    internal class PrefixDataSource(
        private val upstream: DataSource,
        private val once: AtomicReference<Prefix?>
    ) : DataSource {
        private var spec: DataSpec? = null
        private var prefix: Prefix? = null
        private var position = 0L
        private var remaining = 0L
        private var openedUpstream = false

        override fun addTransferListener(transferListener: TransferListener) =
            upstream.addTransferListener(transferListener)

        override fun open(dataSpec: DataSpec): Long {
            spec = dataSpec
            position = dataSpec.position
            val candidate = once.getAndSet(null)
            if (candidate == null || dataSpec.uri.toString() != candidate.url ||
                dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET || dataSpec.httpRequestHeaders.isNotEmpty() ||
                dataSpec.uriPositionOffset != 0L || position < 0 || position >= candidate.data.size) {
                openedUpstream = true
                return upstream.open(dataSpec)
            }
            val cached = candidate
            prefix = cached
            remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) cached.total - position
                else minOf(dataSpec.length, cached.total - position)
            return remaining
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (openedUpstream) return upstream.read(buffer, offset, length)
            if (remaining == 0L) { prefix = null; return C.RESULT_END_OF_INPUT }
            val cached = prefix ?: throw EOFException("Pre-buffer closed")
            val available = cached.data.size.toLong() - position
            if (available > 0) {
                val n = minOf(length.toLong(), available, remaining).toInt()
                cached.data.copyInto(buffer, offset, position.toInt(), position.toInt() + n)
                position += n
                remaining -= n
                return n
            }
            // Resume the ordinary playback chain exactly at the first uncached byte.
            val initial = checkNotNull(spec)
            prefix = null
            openedUpstream = true
            upstream.open(initial.subrange(position - initial.position, remaining))
            return upstream.read(buffer, offset, length)
        }

        override fun getUri(): Uri? = if (openedUpstream) upstream.uri else spec?.uri
        override fun getResponseHeaders(): Map<String, List<String>> =
            if (openedUpstream) upstream.responseHeaders else emptyMap()

        override fun close() {
            prefix = null
            spec = null
            if (openedUpstream) {
                openedUpstream = false
                upstream.close()
            }
        }
    }

    private companion object { const val TAG = "NextEpisodeVideoBuffer" }
}
