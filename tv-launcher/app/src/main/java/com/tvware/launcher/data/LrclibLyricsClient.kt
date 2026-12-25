package com.tvware.launcher.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Searches LRCLIB by the current MediaSession metadata, without an API key.
 * A synced LRC result wins over plain lyrics; both share the launcher's lyrics UI.
 */
class LrclibLyricsClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val userAgent: String = CLIENT_USER_AGENT,
) {
    private data class CacheEntry(
        val state: LyricsState,
        val expiresAtMs: Long,
    )

    private sealed interface HttpResult {
        data class Ok(val body: String) : HttpResult
        data object NotFound : HttpResult
        data class RateLimited(val retryAfterMs: Long?) : HttpResult
        data object Failed : HttpResult
    }

    private data class TimedLine(
        val startMs: Long,
        val text: String,
        val order: Int,
        val enhanced: List<EnhancedPiece>? = null,
    )

    private data class EnhancedSegment(
        val text: String,
        val startMs: Long,
        val leadingSpace: Boolean,
        val trailingSpace: Boolean,
    )

    private data class EnhancedPiece(
        val text: String,
        val startMs: Long,
        val joinsNext: Boolean,
    )

    private data class ScoredCandidate(
        val index: Int,
        val score: Int,
        val hasSynced: Boolean,
        val durationDiffMs: Long?,
        val data: LyricsData,
    )

    private data class LrclibRecord(
        val id: Long,
        val trackName: String,
        val artistName: String,
        val albumName: String,
        val durationMs: Long,
        val instrumental: Boolean,
        val syncedLyrics: String?,
        val plainLyrics: String?,
    )

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, CacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    @Volatile
    private var rateLimitedUntilMs: Long = 0L

    suspend fun fetchLyrics(
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
    ): LyricsState = withContext(Dispatchers.IO) {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return@withContext LyricsState.NotFound
        val cleanArtist = artist.trim()
        val cleanAlbum = album.trim()
        val duration = durationMs.coerceAtLeast(0L)

        val cacheKey = listOf(
            normalizeMetadata(cleanTitle),
            normalizeMetadata(cleanArtist),
            normalizeMetadata(cleanAlbum),
            (duration / 1000L).toString(),
        ).joinToString("|")
        val now = nowMs()
        synchronized(cacheLock) {
            val cached = cache[cacheKey]
            if (cached != null && cached.expiresAtMs > now) {
                return@withContext cached.state
            }
        }
        if (now < rateLimitedUntilMs) return@withContext RateLimitError

        val url = buildSearchUrl(cleanTitle, cleanArtist, cleanAlbum)
        return@withContext when (val result = executeGet(url)) {
            is HttpResult.Ok -> {
                val array = runCatching { org.json.JSONArray(result.body) }.getOrNull()
                    ?: return@withContext LyricsState.Error("Некорректный ответ LRCLIB")
                val parsed = parseLrclibRecords(array, cleanTitle, cleanArtist, cleanAlbum, duration)
                if (parsed != null) {
                    cacheAndReturn(cacheKey, LyricsState.Ready(parsed), POSITIVE_TTL_MS)
                } else {
                    cacheAndReturn(cacheKey, LyricsState.NotFound, NEGATIVE_TTL_MS)
                }
            }
            HttpResult.NotFound ->
                cacheAndReturn(cacheKey, LyricsState.NotFound, NEGATIVE_TTL_MS)
            is HttpResult.RateLimited -> {
                val cooldown = result.retryAfterMs?.takeIf { it > 0L } ?: DEFAULT_RATE_LIMIT_COOLDOWN_MS
                rateLimitedUntilMs = nowMs() + cooldown
                RateLimitError
            }
            HttpResult.Failed -> LyricsState.Error("Не удалось загрузить текст")
        }
    }

    private fun cacheAndReturn(cacheKey: String, state: LyricsState, ttlMs: Long): LyricsState {
        synchronized(cacheLock) {
            cache[cacheKey] = CacheEntry(state, nowMs() + ttlMs)
        }
        return state
    }

    private fun buildSearchUrl(title: String, artist: String, album: String): String {
        val params = buildList {
            add("track_name=${encodeQuery(title)}")
            if (artist.isNotEmpty()) add("artist_name=${encodeQuery(artist)}")
            if (album.isNotEmpty()) add("album_name=${encodeQuery(album)}")
        }.joinToString("&")
        return "${baseUrl.trimEnd('/')}/api/search?$params"
    }

    private fun executeGet(rawUrl: String): HttpResult {
        val conn = runCatching { URL(rawUrl).openConnection() as HttpURLConnection }.getOrNull()
            ?: return HttpResult.Failed
        return try {
            conn.requestMethod = "GET"
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.useCaches = false
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", userAgent)

            when (val code = conn.responseCode) {
                in 200..299 -> {
                    val body = conn.inputStream.use(::readBoundedUtf8) ?: return HttpResult.Failed
                    HttpResult.Ok(body)
                }
                400, 404 -> HttpResult.NotFound
                429 -> HttpResult.RateLimited(parseRetryAfterMs(conn.getHeaderField("Retry-After")))
                else -> HttpResult.Failed
            }
        } catch (_: Exception) {
            HttpResult.Failed
        } finally {
            conn.disconnect()
        }
    }

    private fun readBoundedUtf8(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            total += read
            if (total > MAX_RESPONSE_BYTES) return null
            out.write(buf, 0, read)
        }
        return out.toString(StandardCharsets.UTF_8.name())
    }

    private fun encodeQuery(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

    companion object {
        const val DEFAULT_BASE_URL = "https://lrclib.net"
        const val CLIENT_USER_AGENT =
            "TVWare-LRCLIB/1.0.85 (+https://github.com/rslnmzhn/tv-ware)"
        const val LRCLIB_ATTRIBUTION = "Текст: LRCLIB"

        private const val TIMEOUT_MS = 6_000
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
        private const val MAX_CACHE_ENTRIES = 64
        private const val POSITIVE_TTL_MS = 30 * 60_000L
        private const val NEGATIVE_TTL_MS = 5 * 60_000L
        private const val DEFAULT_RATE_LIMIT_COOLDOWN_MS = 60_000L
        private const val MAX_DURATION_TOLERANCE_MS = 15_000L
        private const val MIN_DURATION_TOLERANCE_MS = 3_000L
        private const val LAST_LINE_MIN_MS = 8_000L

        private val RateLimitError = LyricsState.Error("Лимит запросов LRCLIB, повторите позже")

        private val NON_WORD_REGEX = Regex("""[^\p{L}\p{N}]+""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val OFFSET_TAG_REGEX = Regex("""\[offset:\s*([+-]?\d+)\s*]""", RegexOption.IGNORE_CASE)
        private val LEADING_TIME_TAG_REGEX =
            Regex("""^\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]""")
        private val ENHANCED_WORD_TAG_REGEX =
            Regex("""<(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?>""")

        private fun parseRetryAfterMs(value: String?): Long? =
            value?.trim()?.toLongOrNull()?.takeIf { it > 0L }?.let { it * 1_000L }

        internal fun normalizeMetadata(value: String): String =
            value.lowercase(Locale.ROOT).replace(NON_WORD_REGEX, " ").replace(WHITESPACE_REGEX, " ").trim()

        private fun metadataMatches(wanted: String, candidate: String): Boolean {
            if (wanted.isEmpty() || candidate.isEmpty()) return false
            if (wanted == candidate) return true
            return minOf(wanted.length, candidate.length) >= 3 &&
                (candidate.contains(wanted) || wanted.contains(candidate))
        }

        internal fun parseLrclibSearch(
            json: String,
            title: String,
            artist: String,
            album: String,
            durationMs: Long,
        ): LyricsData? {
            val array = runCatching { org.json.JSONArray(json) }.getOrNull() ?: return null
            return parseLrclibRecords(array, title, artist, album, durationMs)
        }

        private fun parseLrclibRecords(
            array: org.json.JSONArray,
            title: String,
            artist: String,
            album: String,
            durationMs: Long,
        ): LyricsData? {
            val wantedTitle = normalizeMetadata(title)
            val wantedArtist = normalizeMetadata(artist)
            val wantedAlbum = normalizeMetadata(album)
            if (wantedTitle.isEmpty()) return null
            val duration = durationMs.coerceAtLeast(0L)
            val toleranceMs = (duration / 10L).coerceIn(MIN_DURATION_TOLERANCE_MS, MAX_DURATION_TOLERANCE_MS)

            val scored = buildList {
                for (index in 0 until array.length()) {
                    val record = parseRecord(array.optJSONObject(index)) ?: continue
                    if (record.instrumental) continue
                    val recordTitle = normalizeMetadata(record.trackName)
                    if (!metadataMatches(wantedTitle, recordTitle)) continue
                    val recordArtist = normalizeMetadata(record.artistName)
                    if (wantedArtist.isNotEmpty() && !metadataMatches(wantedArtist, recordArtist)) continue
                    val hasSynced = record.syncedLyrics != null
                    if (!hasSynced && record.plainLyrics == null) continue

                    val diffMs = if (duration > 0L && record.durationMs > 0L) {
                        abs(record.durationMs - duration)
                    } else {
                        null
                    }
                    if (diffMs != null && diffMs > toleranceMs) continue

                    var score = if (recordTitle == wantedTitle) 20 else 10
                    if (wantedArtist.isNotEmpty()) {
                        score += if (recordArtist == wantedArtist) 10 else 5
                    }
                    if (wantedAlbum.isNotEmpty() && metadataMatches(wantedAlbum, normalizeMetadata(record.albumName))) {
                        score += 4
                    }
                    if (hasSynced) score += 8
                    if (diffMs != null) {
                        score += (10L - (diffMs / 1_000L).coerceAtMost(10L)).toInt()
                    }

                    val data = buildLyricsData(record, durationMs) ?: continue
                    add(ScoredCandidate(index, score, hasSynced, diffMs, data))
                }
            }
            return scored.maxWithOrNull(
                compareBy<ScoredCandidate> { it.score }
                    .thenBy { it.hasSynced }
                    .thenBy { -(it.durationDiffMs ?: 0L) }
                    .thenBy { -it.index },
            )?.data
        }

        private fun parseRecord(item: org.json.JSONObject?): LrclibRecord? {
            if (item == null) return null
            val trackName = item.optText("trackName") ?: item.optText("name") ?: return null
            val rawDuration = item.optDouble("duration", 0.0)
            val durationMs = if (rawDuration.isFinite() && rawDuration > 0.0) {
                (rawDuration * 1_000.0).roundToLong()
            } else {
                0L
            }
            return LrclibRecord(
                id = item.optLong("id", 0L),
                trackName = trackName,
                artistName = item.optText("artistName").orEmpty(),
                albumName = item.optText("albumName").orEmpty(),
                durationMs = durationMs,
                instrumental = item.optBoolean("instrumental", false),
                syncedLyrics = item.optText("syncedLyrics"),
                plainLyrics = item.optText("plainLyrics"),
            )
        }

        private fun buildLyricsData(record: LrclibRecord, durationMs: Long): LyricsData? {
            // Prefer the live MediaSession duration; fall back to LRCLIB's record
            // duration so a missing metadata duration does not truncate timing.
            val trackDurationMs = durationMs.takeIf { it > 0L } ?: record.durationMs
            val syncedLines = record.syncedLyrics?.let { parseLrcLyrics(it, trackDurationMs) }.orEmpty()
            if (syncedLines.isNotEmpty()) {
                return LyricsData(
                    trackId = trackId(record),
                    syncType = if (syncedLines.any { it.syllables.isNotEmpty() }) {
                        LyricsSyncType.SYLLABLE
                    } else {
                        LyricsSyncType.LINE
                    },
                    lines = syncedLines,
                    source = "lrclib",
                    attribution = LRCLIB_ATTRIBUTION,
                )
            }
            val plainLines = record.plainLyrics
                ?.lineSequence()
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.map { LyricLine(text = it, startMs = 0L, endMs = 0L) }
                ?.toList()
                .orEmpty()
            if (plainLines.isEmpty()) return null
            return LyricsData(
                trackId = trackId(record),
                syncType = LyricsSyncType.STATIC,
                lines = plainLines,
                source = "lrclib",
                attribution = LRCLIB_ATTRIBUTION,
            )
        }

        private fun trackId(record: LrclibRecord): String =
            if (record.id > 0L) "lrclib:${record.id}" else "lrclib:${record.trackName}|${record.artistName}"

        /**
         * Parses LRC timestamps (multiple tags per line are supported), enhanced
         * `<mm:ss.xx>` word/syllable tags when every timed chunk is a single token,
         * and the `[offset:]` tag (positive offset plays lyrics earlier).
         * Standard LRC lines get estimated syllable timings for karaoke display;
         * enhanced lines keep their exact tag times. STATIC lyrics are built separately.
         */
        internal fun parseLrcLyrics(lrc: String, durationMs: Long = 0L): List<LyricLine> {
            val offsetMs = OFFSET_TAG_REGEX.find(lrc)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            val timed = mutableListOf<TimedLine>()
            var order = 0
            for (rawLine in lrc.lineSequence()) {
                var rest = rawLine.trim()
                if (rest.isEmpty()) continue
                val starts = mutableListOf<Long>()
                while (true) {
                    val match = LEADING_TIME_TAG_REGEX.find(rest) ?: break
                    starts += parseLrcTimestampMs(match) - offsetMs
                    rest = rest.substring(match.range.last + 1).trimStart()
                }
                if (starts.isEmpty()) continue
                val text = rest
                    .replace(ENHANCED_WORD_TAG_REGEX, "")
                    .replace(WHITESPACE_REGEX, " ")
                    .trim()
                if (text.isEmpty()) continue
                val enhanced = if (starts.size == 1) parseEnhancedPieces(rest, text, offsetMs) else null
                starts.forEach { start ->
                    timed += TimedLine(start.coerceAtLeast(0L), text, order++, enhanced)
                }
            }
            if (timed.isEmpty()) return emptyList()
            timed.sortWith(compareBy<TimedLine> { it.startMs }.thenBy { it.order })
            return timed.mapIndexed { index, line ->
                val nextStart = (index + 1 until timed.size)
                    .firstOrNull { timed[it].startMs > line.startMs }
                    ?.let { timed[it].startMs }
                val endMs = (nextStart ?: lastLineEndMs(line.startMs, durationMs)).coerceAtLeast(line.startMs)
                val syllables = line.enhanced?.let { buildExactSyllables(line.text, line.startMs, endMs, it) }
                    ?: LyricsSyllableTiming.estimate(line.text, line.startMs, endMs)
                LyricLine(
                    text = line.text,
                    startMs = line.startMs,
                    endMs = endMs,
                    syllables = syllables,
                )
            }
        }

        private fun lastLineEndMs(startMs: Long, durationMs: Long): Long =
            if (durationMs > startMs) durationMs else startMs + LAST_LINE_MIN_MS

        private fun parseEnhancedPieces(
            rest: String,
            normalizedText: String,
            offsetMs: Long,
        ): List<EnhancedPiece>? {
            val matches = ENHANCED_WORD_TAG_REGEX.findAll(rest).toList()
            if (matches.isEmpty()) return null
            if (rest.substring(0, matches.first().range.first).isNotBlank()) return null
            val segments = ArrayList<EnhancedSegment>(matches.size)
            for ((index, match) in matches.withIndex()) {
                val segmentEnd = matches.getOrNull(index + 1)?.range?.first ?: rest.length
                val raw = rest.substring(match.range.last + 1, segmentEnd)
                val trimmed = raw.trim()
                if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
                segments += EnhancedSegment(
                    text = trimmed,
                    startMs = parseLrcTimestampMs(match) - offsetMs,
                    leadingSpace = raw.isNotEmpty() && raw.first().isWhitespace(),
                    trailingSpace = raw.isNotEmpty() && raw.last().isWhitespace(),
                )
            }
            val pieces = segments.mapIndexed { index, segment ->
                EnhancedPiece(
                    text = segment.text,
                    startMs = segment.startMs,
                    joinsNext = index < segments.lastIndex &&
                        !segment.trailingSpace &&
                        !segments[index + 1].leadingSpace,
                )
            }
            val rebuilt = buildString {
                pieces.forEachIndexed { index, piece ->
                    append(piece.text)
                    if (!piece.joinsNext && index < pieces.lastIndex) append(' ')
                }
            }
            return pieces.takeIf { rebuilt == normalizedText }
        }

        private fun buildExactSyllables(
            text: String,
            lineStartMs: Long,
            lineEndMs: Long,
            pieces: List<EnhancedPiece>,
        ): List<LyricSyllable>? {
            if (pieces.isEmpty() || lineEndMs < lineStartMs) return null
            if (pieces.any { it.startMs < lineStartMs || it.startMs > lineEndMs }) return null
            if (pieces.zipWithNext().any { (a, b) -> b.startMs < a.startMs }) return null
            val rebuilt = buildString {
                pieces.forEachIndexed { index, piece ->
                    append(piece.text)
                    if (!piece.joinsNext && index < pieces.lastIndex) append(' ')
                }
            }
            if (rebuilt != text) return null
            return pieces.mapIndexed { index, piece ->
                val endMs = if (index < pieces.lastIndex) pieces[index + 1].startMs else lineEndMs
                LyricSyllable(
                    text = piece.text,
                    isPartOfWord = piece.joinsNext,
                    startMs = piece.startMs,
                    endMs = endMs.coerceAtLeast(piece.startMs),
                )
            }
        }

        private fun parseLrcTimestampMs(match: MatchResult): Long {
            val minutes = match.groupValues[1].toLongOrNull() ?: 0L
            val seconds = match.groupValues[2].toLongOrNull() ?: 0L
            val fraction = match.groupValues[3]
            val fractionMs = when (fraction.length) {
                0 -> 0L
                1 -> (fraction.toLongOrNull() ?: 0L) * 100L
                2 -> (fraction.toLongOrNull() ?: 0L) * 10L
                else -> fraction.take(3).toLongOrNull() ?: 0L
            }
            return (minutes * 60L + seconds) * 1_000L + fractionMs
        }

        private fun org.json.JSONObject.optText(key: String): String? =
            if (isNull(key)) null else optString(key).trim().takeIf { it.isNotEmpty() }
    }
}
