package com.tvware.launcher.data

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Approximate karaoke timing for plain LRC lines that have line timestamps but
 * no enhanced word/syllable tags. STATIC (plain lyrics) never comes here.
 */
internal object LyricsSyllableTiming {
    private const val MS_PER_WEIGHT = 110.0
    private const val MIN_LINE_SUNG_MS = 350.0
    private const val VOWEL_WEIGHT = 0.55
    private const val PAUSE_COMMA = 1.8
    private const val PAUSE_DASH = 2.4
    private const val PAUSE_SENTENCE = 2.6
    private const val PAUSE_ELLIPSIS = 3.2

    private const val VOWELS = "аеёиоуыэюяaeiouyàáâãäåæèéêëìíîïòóôõöøùúûüýÿœ"
    private const val CLOSING_MARKS = "\"»”’)]}"

    private data class Spec(
        val text: String,
        val joinsNext: Boolean,
        val speechWeight: Double,
        val pauseAfterWeight: Double,
    )

    fun estimate(text: String, startMs: Long, endMs: Long): List<LyricSyllable> {
        val words = text.split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val slotStart = startMs.coerceAtLeast(0L)
        val slotEnd = endMs.coerceAtLeast(slotStart)

        val specs = ArrayList<Spec>()
        words.forEachIndexed { wordIndex, word ->
            val parts = splitWord(word)
            val pauseAfter = if (wordIndex < words.lastIndex) punctuationPauseWeight(word) else 0.0
            parts.forEachIndexed { partIndex, part ->
                val lastPart = partIndex == parts.lastIndex
                specs += Spec(
                    text = part,
                    joinsNext = !lastPart,
                    speechWeight = speechWeight(part),
                    pauseAfterWeight = if (lastPart) pauseAfter else 0.0,
                )
            }
        }
        val totalWeight = specs.sumOf { it.speechWeight + it.pauseAfterWeight }
        val availableMs = (slotEnd - slotStart).toDouble()
        // Use a natural sung span inside the slot and leave the rest as a pause;
        // only compress when the next line/track end leaves less room.
        val desiredMs = max(MIN_LINE_SUNG_MS, totalWeight * MS_PER_WEIGHT)
        val scale = min(desiredMs, availableMs) / totalWeight

        var cursor = slotStart.toDouble()
        return specs.map { spec ->
            val syllableStart = cursor.roundToLong().coerceIn(slotStart, slotEnd)
            cursor += spec.speechWeight * scale
            val syllableEnd = cursor.roundToLong().coerceIn(syllableStart, slotEnd)
            cursor += spec.pauseAfterWeight * scale
            LyricSyllable(
                text = spec.text,
                isPartOfWord = spec.joinsNext,
                startMs = syllableStart,
                endMs = syllableEnd,
            )
        }
    }

    internal fun splitWord(word: String): List<String> {
        if (word.length <= 3) return listOf(word)
        val vowelGroups = ArrayList<IntRange>()
        var index = 0
        while (index < word.length) {
            if (!isVowel(word[index])) {
                index++
                continue
            }
            val first = index
            index++
            while (index < word.length && isVowel(word[index])) index++
            vowelGroups += first until index
        }
        if (vowelGroups.size <= 1) return listOf(word)

        val boundaries = ArrayList<Int>(vowelGroups.size - 1)
        var previous = vowelGroups.first()
        for (groupIndex in 1 until vowelGroups.size) {
            val current = vowelGroups[groupIndex]
            val cluster = (current.first - previous.last - 1).coerceAtLeast(0)
            // Single consonants start the next syllable; split longer clusters in half.
            var boundary = previous.last + 1 + cluster / 2
            boundary = boundary.coerceIn(previous.last + 1, current.first)
            if (boundary in 1 until word.length &&
                word[boundary].isLowSurrogate() && word[boundary - 1].isHighSurrogate()
            ) {
                boundary = (boundary + 1).coerceAtMost(current.first)
            }
            boundaries += boundary
            previous = current
        }

        val parts = ArrayList<String>(boundaries.size + 1)
        var from = 0
        for (boundary in boundaries) {
            if (boundary > from) {
                parts += word.substring(from, boundary)
                from = boundary
            }
        }
        if (from < word.length) parts += word.substring(from)
        return parts.ifEmpty { listOf(word) }
    }

    private fun speechWeight(text: String): Double {
        var letters = 0
        var vowels = 0
        for (ch in text) {
            if (ch.isLetterOrDigit()) letters++
            if (isVowel(ch)) vowels++
        }
        return max(1.0, letters + vowels * VOWEL_WEIGHT)
    }

    private fun punctuationPauseWeight(word: String): Double {
        val core = word.trimEnd { it in CLOSING_MARKS }
        return when {
            core.endsWith("…") || core.endsWith("...") -> PAUSE_ELLIPSIS
            core.endsWith("—") || core.endsWith("–") || core.endsWith("-") -> PAUSE_DASH
            core.endsWith(",") || core.endsWith(";") || core.endsWith(":") -> PAUSE_COMMA
            core.endsWith(".") || core.endsWith("!") || core.endsWith("?") -> PAUSE_SENTENCE
            else -> 0.0
        }
    }

    private fun isVowel(ch: Char): Boolean = ch.lowercaseChar() in VOWELS
}
