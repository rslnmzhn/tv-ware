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
        val strictSynced: Boolean,
        val hasUsableSynced: Boolean,
        val durationDiffMs: Long?,
        val data: LyricsData,
    )

    private data class Selection(
        val data: LyricsData,
        val strictSynced: Boolean,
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

        val first = executeGet(buildSearchUrl(cleanTitle, cleanArtist, cleanAlbum))
        val arrays = ArrayList<org.json.JSONArray>(2)
        var firstSelection: Selection? = null
        when (first) {
            is HttpResult.Ok -> {
                val array = parseSearchArray(first.body)
                    ?: return@withContext LyricsState.Error("Некорректный ответ LRCLIB")
                arrays += array
                firstSelection = selectLrclibRecords(
                    records = array.toRecordList(),
                    title = cleanTitle,
                    artist = cleanArtist,
                    album = cleanAlbum,
                    durationMs = duration,
                )
            }
            HttpResult.NotFound -> Unit
            is HttpResult.RateLimited -> {
                val cooldown = first.retryAfterMs?.takeIf { it > 0L } ?: DEFAULT_RATE_LIMIT_COOLDOWN_MS
                rateLimitedUntilMs = nowMs() + cooldown
                return@withContext RateLimitError
            }
            HttpResult.Failed -> return@withContext LyricsState.Error("Не удалось загрузить текст")
        }
        firstSelection?.takeIf { it.strictSynced }?.let { selection ->
            return@withContext cacheAndReturn(cacheKey, LyricsState.Ready(selection.data), POSITIVE_TTL_MS)
        }

        // The structured search can return only a plain record (for example when
        // album metadata differs) while a correctly matching synced version is
        // indexed under a free-text query. Try that once before settling for plain.
        val fallback = executeGet(buildFallbackSearchUrl(cleanTitle, cleanArtist))
        when (fallback) {
            is HttpResult.Ok -> {
                val array = parseSearchArray(fallback.body)
                if (array != null) {
                    arrays += array
                } else if (firstSelection == null) {
                    return@withContext LyricsState.Error("Некорректный ответ LRCLIB")
                }
            }
            is HttpResult.RateLimited -> {
                val cooldown = fallback.retryAfterMs?.takeIf { it > 0L } ?: DEFAULT_RATE_LIMIT_COOLDOWN_MS
                rateLimitedUntilMs = nowMs() + cooldown
                val prior = firstSelection ?: return@withContext RateLimitError
                return@withContext cacheAndReturn(cacheKey, LyricsState.Ready(prior.data), POSITIVE_TTL_MS)
            }
            HttpResult.Failed -> {
                val prior = firstSelection ?: return@withContext LyricsState.Error("Не удалось загрузить текст")
                return@withContext cacheAndReturn(cacheKey, LyricsState.Ready(prior.data), POSITIVE_TTL_MS)
            }
            HttpResult.NotFound -> Unit
        }

        val selectionAfterSearch = selectLrclibRecords(
            records = mergeResultArrays(arrays),
            title = cleanTitle,
            artist = cleanArtist,
            album = cleanAlbum,
            durationMs = duration,
        )
        var selection = selectionAfterSearch ?: firstSelection
        if (selection?.strictSynced != true) {
            // Last resort for records hidden beyond search's 20-result window:
            // LRCLIB's signature lookup checks the duration as well.
            val exactUrl = buildExactGetUrl(cleanTitle, cleanArtist, cleanAlbum, duration)
            if (exactUrl != null) {
                when (val exact = executeGet(exactUrl)) {
                    is HttpResult.Ok -> {
                        val item = parseJsonObject(exact.body)
                        if (item != null) {
                            arrays += org.json.JSONArray().put(item)
                        } else if (selection == null) {
                            return@withContext LyricsState.Error("Некорректный ответ LRCLIB")
                        }
                    }
                    is HttpResult.RateLimited -> {
                        val cooldown = exact.retryAfterMs?.takeIf { it > 0L } ?: DEFAULT_RATE_LIMIT_COOLDOWN_MS
                        rateLimitedUntilMs = nowMs() + cooldown
                        if (selection == null) return@withContext RateLimitError
                    }
                    HttpResult.Failed -> {
                        if (selection == null) return@withContext LyricsState.Error("Не удалось загрузить текст")
                    }
                    HttpResult.NotFound -> Unit
                }
                selection = selectLrclibRecords(
                    records = mergeResultArrays(arrays),
                    title = cleanTitle,
                    artist = cleanArtist,
                    album = cleanAlbum,
                    durationMs = duration,
                ) ?: selection
            }
        }
        if (selection != null) {
            cacheAndReturn(cacheKey, LyricsState.Ready(selection.data), POSITIVE_TTL_MS)
        } else {
            cacheAndReturn(cacheKey, LyricsState.NotFound, NEGATIVE_TTL_MS)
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

    private fun buildFallbackSearchUrl(title: String, artist: String): String {
        val query = listOf(title, artist).filter { it.isNotEmpty() }.joinToString(" ")
        return "${baseUrl.trimEnd('/')}/api/search?q=${encodeQuery(query)}"
    }

    private fun buildExactGetUrl(title: String, artist: String, album: String, durationMs: Long): String? {
        if (durationMs <= 0L) return null
        val params = buildList {
            add("track_name=${encodeQuery(title)}")
            if (artist.isNotEmpty()) add("artist_name=${encodeQuery(artist)}")
            if (album.isNotEmpty()) add("album_name=${encodeQuery(album)}")
            add("duration=${((durationMs + 500L) / 1_000L).coerceAtLeast(1L)}")
        }.joinToString("&")
        return "${baseUrl.trimEnd('/')}/api/get?$params"
    }

    private fun parseSearchArray(body: String): org.json.JSONArray? =
        runCatching { org.json.JSONArray(body) }.getOrNull()

    private fun parseJsonObject(body: String): org.json.JSONObject? =
        runCatching { org.json.JSONObject(body) }.getOrNull()

    private fun org.json.JSONArray.toRecordList(): List<org.json.JSONObject> = buildList {
        for (index in 0 until length()) {
            optJSONObject(index)?.let(::add)
        }
    }

    private fun mergeResultArrays(arrays: List<org.json.JSONArray>): List<org.json.JSONObject> {
        val merged = ArrayList<org.json.JSONObject>()
        val seenIds = HashSet<Long>()
        for (array in arrays) {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optLong("id", Long.MIN_VALUE)
                if (id != Long.MIN_VALUE && !seenIds.add(id)) continue
                merged += item
            }
        }
        return merged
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
            "TVWare-LRCLIB/1.0.87 (+https://github.com/rslnmzhn/tv-ware)"
        const val LRCLIB_ATTRIBUTION = "Текст: LRCLIB"

        private const val TIMEOUT_MS = 6_000
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
        private const val MAX_CACHE_ENTRIES = 64
        private const val POSITIVE_TTL_MS = 30 * 60_000L
        private const val NEGATIVE_TTL_MS = 5 * 60_000L
        private const val DEFAULT_RATE_LIMIT_COOLDOWN_MS = 60_000L
        private const val MAX_DURATION_TOLERANCE_MS = 5_000L
        private const val MIN_DURATION_TOLERANCE_MS = 3_000L
        private const val STRICT_SYNC_TOLERANCE_MS = 3_000L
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
            val records = buildList {
                for (index in 0 until array.length()) {
                    array.optJSONObject(index)?.let(::add)
                }
            }
            return selectLrclibRecords(records, title, artist, album, durationMs)?.data
        }

        private fun selectLrclibRecords(
            records: List<org.json.JSONObject>,
            title: String,
            artist: String,
            album: String,
            durationMs: Long,
        ): Selection? {
            val wantedTitle = normalizeMetadata(title)
            val wantedArtist = normalizeMetadata(artist)
            val wantedAlbum = normalizeMetadata(album)
            if (wantedTitle.isEmpty()) return null
            val duration = durationMs.coerceAtLeast(0L)
            val toleranceMs = (duration / 10L).coerceIn(MIN_DURATION_TOLERANCE_MS, MAX_DURATION_TOLERANCE_MS)

            val scored = buildList {
                records.forEachIndexed { index, item ->
                    val record = parseRecord(item) ?: return@forEachIndexed
                    if (record.instrumental) return@forEachIndexed
                    val recordTitle = normalizeMetadata(record.trackName)
                    if (!metadataMatches(wantedTitle, recordTitle)) return@forEachIndexed
                    val recordArtist = normalizeMetadata(record.artistName)
                    if (wantedArtist.isNotEmpty() && !metadataMatches(wantedArtist, recordArtist)) {
                        return@forEachIndexed
                    }

                    val diffMs = if (duration > 0L && record.durationMs > 0L) {
                        abs(record.durationMs - duration)
                    } else {
                        null
                    }
                    if (diffMs != null && diffMs > toleranceMs) return@forEachIndexed

                    // Something can sit in syncedLyrics without a single timed LRC
                    // line. Only a usable timed result counts as synced.
                    val effectiveDuration = duration.takeIf { it > 0L } ?: record.durationMs
                    val syncedLines = record.syncedLyrics
                        ?.let { parseLrcLyrics(it, effectiveDuration) }
                        .orEmpty()
                    val hasUsableSynced = syncedLines.isNotEmpty()
                    if (!hasUsableSynced && record.plainLyrics == null) return@forEachIndexed

                    val titleExact = recordTitle == wantedTitle
                    val artistExact = wantedArtist.isEmpty() || recordArtist == wantedArtist
                    val strictSynced = hasUsableSynced && titleExact && artistExact &&
                        isStrictDurationMatch(duration, record.durationMs)

                    var score = if (titleExact) 20 else 10
                    if (wantedArtist.isNotEmpty()) {
                        score += if (artistExact) 10 else 5
                    }
                    if (wantedAlbum.isNotEmpty() && metadataMatches(wantedAlbum, normalizeMetadata(record.albumName))) {
                        score += 4
                    }
                    // Reward sync only for a strict match; otherwise a loose or
                    // live/remix synced record can displace an exact plain result.
                    if (strictSynced) score += 8
                    if (diffMs != null) {
                        score += (10L - (diffMs / 1_000L).coerceAtMost(10L)).toInt()
                    }

                    val data = buildLyricsData(record, effectiveDuration, syncedLines) ?: return@forEachIndexed
                    add(ScoredCandidate(index, score, strictSynced, hasUsableSynced, diffMs, data))
                }
            }
            return scored.maxWithOrNull(
                compareBy<ScoredCandidate> { it.strictSynced }
                    .thenBy { it.score }
                    .thenBy { it.hasUsableSynced }
                    .thenBy { -(it.durationDiffMs ?: 0L) }
                    .thenBy { -it.index },
            )?.let { Selection(it.data, it.strictSynced) }
        }

        private fun isStrictDurationMatch(trackDurationMs: Long, recordDurationMs: Long): Boolean =
            trackDurationMs <= 0L ||
                (recordDurationMs > 0L && abs(recordDurationMs - trackDurationMs) <= STRICT_SYNC_TOLERANCE_MS)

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

        private fun buildLyricsData(
            record: LrclibRecord,
            durationMs: Long,
            syncedLines: List<LyricLine>,
        ): LyricsData? {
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
