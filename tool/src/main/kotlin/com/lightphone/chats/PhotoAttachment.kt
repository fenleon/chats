package com.lightphone.chats

import com.lightphone.chats.server.MatrixRepository
import com.thelightphone.sdk.LightMedia

/** MIME type produced by [MatrixRepository.compressImage] (always JPEG). */
internal const val SENT_PHOTO_MIME_TYPE = "image/jpeg"

/** Fallback filename when MediaStore reports a blank display name. */
internal const val DEFAULT_PHOTO_FILENAME = "photo.jpg"

/** Upper bound on gallery items listed in the photo picker. */
internal const val MAX_GALLERY_PHOTOS = 200

/** Runtime permission state for the photo picker screen. */
enum class PhotoPermissionState {
    Checking,
    Requesting,
    Granted,
    Denied,
}

/**
 * Pure transition for a READ_MEDIA_IMAGES permission check.
 *
 * When [fromPromptReturn] is true, a non-granted result always resolves to
 * [PhotoPermissionState.Denied] so a denied prompt never re-launches in a loop.
 */
internal fun resolvePhotoPermission(
    granted: Boolean,
    canLaunchPrompt: Boolean,
    fromPromptReturn: Boolean,
): PhotoPermissionState = when {
    granted -> PhotoPermissionState.Granted
    !fromPromptReturn && canLaunchPrompt -> PhotoPermissionState.Requesting
    else -> PhotoPermissionState.Denied
}

/**
 * Normalizes a gallery item's display name for JPEG upload.
 *
 * Preserves `.jpg` / `.jpeg` names, rewrites other image extensions to `.jpg`
 * to match the JPEG-encoded payload, and falls back to [DEFAULT_PHOTO_FILENAME]
 * when blank.
 */
internal fun normalizePhotoFileName(rawName: String?): String {
    val trimmed = rawName?.trim().orEmpty()
    if (trimmed.isEmpty()) return DEFAULT_PHOTO_FILENAME
    val dot = trimmed.lastIndexOf('.')
    if (dot <= 0 || dot == trimmed.lastIndex) return "$trimmed.jpg"
    val ext = trimmed.substring(dot + 1).lowercase()
    return when (ext) {
        "jpg", "jpeg" -> trimmed
        else -> "${trimmed.substring(0, dot)}.jpg"
    }
}

/**
 * Deduplicates gallery items by MediaStore id, normalizes blank display names,
 * and caps the list to [maxCount] entries.
 */
internal fun mapGalleryItems(
    items: List<LightMedia.Item.Image>,
    maxCount: Int = MAX_GALLERY_PHOTOS,
): List<LightMedia.Item.Image> {
    if (maxCount <= 0 || items.isEmpty()) return emptyList()
    val seen = HashSet<Long>(minOf(items.size, maxCount))
    val out = ArrayList<LightMedia.Item.Image>(minOf(items.size, maxCount))
    for (item in items) {
        if (!seen.add(item.id)) continue
        val cleanName = item.name.trim().ifEmpty { "Photo ${item.id}" }
        out += if (cleanName == item.name) item else item.copy(name = cleanName)
        if (out.size >= maxCount) break
    }
    return out
}

/**
 * Power-of-two subsampling factor matching [MatrixRepository.compressImage]
 * for bounding the longest edge to [maxDimension].
 */
internal fun computePhotoSampleSize(width: Int, height: Int, maxDimension: Int): Int {
    val maxDim = maxOf(width, height)
    if (maxDim <= 0 || maxDimension <= 0) return 1
    var sample = 1
    while (maxDim / (sample * 2) >= maxDimension) {
        sample *= 2
    }
    return sample
}

/**
 * Compresses [rawBytes] using [MatrixRepository.SENT_PHOTO_MAX_DIMENSION] and
 * [MatrixRepository.SENT_PHOTO_JPEG_QUALITY], decodes the output dimensions,
 * and returns a [MatrixRepository.PhotoPayload] ready for [MatrixRepository.sendPhoto],
 * or null if the input is empty or cannot be compressed/decoded.
 */
internal fun buildPhotoPayload(
    rawBytes: ByteArray,
    fileName: String?,
    compress: (ByteArray, Int, Int) -> ByteArray?,
    decodeDimensions: (ByteArray) -> Pair<Int, Int>?,
): MatrixRepository.PhotoPayload? {
    if (rawBytes.isEmpty()) return null
    val compressed = compress(
        rawBytes,
        MatrixRepository.SENT_PHOTO_MAX_DIMENSION,
        MatrixRepository.SENT_PHOTO_JPEG_QUALITY,
    ) ?: return null
    if (compressed.isEmpty()) return null
    val (width, height) = decodeDimensions(compressed) ?: return null
    if (width <= 0 || height <= 0) return null
    return MatrixRepository.PhotoPayload(
        jpeg = compressed,
        fileName = normalizePhotoFileName(fileName),
        mimeType = SENT_PHOTO_MIME_TYPE,
        width = width,
        height = height,
    )
}
