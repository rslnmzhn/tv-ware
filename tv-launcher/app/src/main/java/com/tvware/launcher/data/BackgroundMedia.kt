package com.tvware.launcher.data

import java.io.File

enum class BackgroundMediaKind {
    NONE,
    IMAGE,
    VIDEO,
}

enum class MediaScreenBackground {
    ARTWORK,
    LAUNCHER_WALLPAPER,
}

internal fun parseMediaScreenBackgroundOrNull(raw: String?): MediaScreenBackground? =
    MediaScreenBackground.entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) }

internal fun parseMediaScreenBackground(raw: String?): MediaScreenBackground =
    parseMediaScreenBackgroundOrNull(raw) ?: MediaScreenBackground.ARTWORK

internal const val MAX_CUSTOM_IMAGE_BYTES = 20L * 1024L * 1024L
internal const val MAX_CUSTOM_VIDEO_BYTES = 96L * 1024L * 1024L
internal const val MAX_BACKGROUND_BLUR_DP = 48f

internal fun backgroundBlurRadiusDp(percent: Int): Float =
    percent.coerceIn(0, 100) / 100f * MAX_BACKGROUND_BLUR_DP

internal fun backgroundMediaKindName(kind: BackgroundMediaKind): String = when (kind) {
    BackgroundMediaKind.NONE -> "none"
    BackgroundMediaKind.IMAGE -> "image"
    BackgroundMediaKind.VIDEO -> "video"
}

internal fun detectBackgroundMediaKind(file: File): BackgroundMediaKind {
    if (!file.isFile || file.length() <= 0L) return BackgroundMediaKind.NONE
    val header = ByteArray(16)
    val read = runCatching { file.inputStream().use { it.read(header) } }.getOrDefault(-1)
    if (read <= 0) return BackgroundMediaKind.NONE
    return detectBackgroundMediaKind(header, read)
}

internal fun detectBackgroundMediaKind(header: ByteArray, length: Int = header.size): BackgroundMediaKind {
    fun has(offset: Int, bytes: ByteArray): Boolean =
        offset >= 0 && offset + bytes.size <= length && offset + bytes.size <= header.size &&
            bytes.indices.all { header[offset + it] == bytes[it] }

    if (has(0, byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))) {
        return BackgroundMediaKind.IMAGE
    }
    if (has(0, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))) {
        return BackgroundMediaKind.IMAGE
    }
    if (has(0, "GIF87a".toByteArray(Charsets.US_ASCII)) || has(0, "GIF89a".toByteArray(Charsets.US_ASCII))) {
        return BackgroundMediaKind.IMAGE
    }
    if (has(0, "RIFF".toByteArray(Charsets.US_ASCII)) && has(8, "WEBP".toByteArray(Charsets.US_ASCII))) {
        return BackgroundMediaKind.IMAGE
    }
    if (has(4, "ftyp".toByteArray(Charsets.US_ASCII))) {
        return BackgroundMediaKind.VIDEO
    }
    if (has(0, byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()))) {
        return BackgroundMediaKind.VIDEO
    }
    return BackgroundMediaKind.NONE
}
