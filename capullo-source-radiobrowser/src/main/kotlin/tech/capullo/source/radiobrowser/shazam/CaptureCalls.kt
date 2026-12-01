package tech.capullo.source.radiobrowser.shazam

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * How much of a body is read before it must have shown `#EXTM3U`. The tag is the first line of
 * every playlist (RFC 8216, 4.3.1.1) and takes 7 bytes; the rest is room for a byte order mark and
 * blank lines, which the check let through before this bound existed. In 66 playlists of the most
 * clicked HLS stations of radio-browser (2026-12-01) the tag started at byte 0 in 65 and at byte
 * 1 in one. A body that is not a playlist is a live audio stream as a rule, so this is what the
 * question "is it a playlist" may cost; without a bound the answer never came.
 */
private const val PLAYLIST_PROBE_BYTES = 64L

/**
 * The largest playlist that is read. In the same 66 playlists the largest was 425 703 B (4575
 * segments, a station that keeps hours of its past) and the next 50 783 B; this is about five
 * times the largest. Lower, and a station with a long window gets no song detection from its
 * segments. Higher only costs more when a server sends `#EXTM3U` and then never ends.
 */
private const val PLAYLIST_MAX_BYTES = 2L * 1024 * 1024

/**
 * The HTTP calls of one [AudioCapturer.capture] round, one at a time. A step of a round blocks its
 * thread in a read, so a cancelled coroutine alone does not end it: [cancel] closes the call that
 * is open and refuses the ones that would follow.
 */
internal class CaptureCalls(private val client: OkHttpClient) {
    @Volatile private var open: Call? = null

    @Volatile private var cancelled = false

    fun execute(request: Request): Response {
        val call = client.newCall(request)
        open = call
        // Read after the write above: either this sees `cancelled`, or `cancel` sees the call.
        if (cancelled) call.cancel()
        return call.execute()
    }

    fun cancel() {
        cancelled = true
        open?.cancel()
    }
}

/**
 * Runs the blocking [steps] of one capture round. When the caller is cancelled, the HTTP call a
 * step waits in is closed, so the step returns at once and not at its read timeout. The watcher
 * needs a thread of its own while a step blocks: call this on [kotlinx.coroutines.Dispatchers.IO].
 */
internal suspend fun <T> captureRound(
    client: OkHttpClient,
    steps: CoroutineScope.(CaptureCalls) -> T,
): T = coroutineScope {
    val calls = CaptureCalls(client)
    // Undispatched: a watcher that is cancelled before its first run would never reach `finally`.
    val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            calls.cancel()
        }
    }
    try {
        steps(calls)
    } finally {
        watcher.cancel()
    }
}

/**
 * A playlist's text and the address that answered with it. The lines of the text are relative to
 * that address (RFC 8216, 4.1), which after a redirect is not the address that was asked (RFC
 * 3986, 5.1.3).
 */
internal class Playlist(val address: HttpUrl, val text: String)

/**
 * What [url] answers when that is a playlist (it starts with `#EXTM3U`), else null. Reads
 * [PLAYLIST_PROBE_BYTES] before it decides and never more than [PLAYLIST_MAX_BYTES]: [url] is a
 * station's address, and what answers there may be the live stream itself, which has no end.
 */
internal fun CaptureCalls.playlist(url: String): Playlist? {
    val request = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build()
    return execute(request).use { response ->
        val source = response.body?.source() ?: return null
        source.request(PLAYLIST_PROBE_BYTES)
        val head = source.buffer.snapshot().utf8()
        if (!head.trimStart('\uFEFF').trimStart().startsWith("#EXTM3U")) return null
        if (source.request(PLAYLIST_MAX_BYTES + 1)) return null
        Playlist(response.request.url, source.readUtf8().trimStart('\uFEFF'))
    }
}

/**
 * The content segments of the HLS stream at [url], oldest first, without the ad segments. Null
 * when [url] does not answer with an HLS playlist.
 *
 * Each line is resolved as an address against [Playlist.address]. Put behind the folder of [url]
 * as text, a line with a path from the root gave `…/fip//accs3/…` (4 of 74 playlists of the most
 * clicked HLS stations of radio-browser, 2026-12-01), and a relative line of a playlist that
 * answered through a redirect was asked for at the address that only redirects (11 of 74 answer
 * through one; for one of them that address gives 404).
 */
internal fun CaptureCalls.hlsSegments(url: String): List<String>? {
    val playlist = runCatching { playlist(url) }.getOrNull() ?: return null
    val text = playlist.text

    // Master playlist - recurse into first variant stream
    if (text.contains("#EXT-X-STREAM-INF")) {
        val variant = text.lines().firstOrNull { !it.startsWith("#") && it.isNotBlank() }
            ?: return null
        return hlsSegments(playlist.address.resolve(variant)?.toString() ?: return null)
    }

    // A plain .m3u starts with #EXTM3U too, and what it lists are the station's live streams, not
    // segments: downloading one of them whole never ends. Only HLS has #EXT-X- tags (a media
    // playlist must carry #EXT-X-TARGETDURATION, RFC 8216, 4.3.3.1).
    if (!text.contains("#EXT-X-")) return null

    // Media playlist - collect content segments, skip ad segments
    val segments = mutableListOf<String>()
    var isAd = false
    for (line in text.lines()) {
        when {
            line.startsWith("#EXT-X-DISCONTINUITY") -> isAd = false

            line.startsWith("#EXTINF:") -> isAd = line.contains("VAST", ignoreCase = true)

            !line.startsWith("#") && line.isNotBlank() -> {
                if (!isAd) playlist.address.resolve(line)?.let { segments.add(it.toString()) }
            }
        }
    }
    return segments
}
