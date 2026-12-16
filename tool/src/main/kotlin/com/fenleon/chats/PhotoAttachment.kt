package com.fenleon.chats

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import com.fenleon.chats.server.MatrixRepository
import com.thelightphone.sdk.LightMedia
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.math.roundToInt

/** MIME type produced by the JPEG photo encoder. */
internal const val SENT_PHOTO_MIME_TYPE = "image/jpeg"

/** Fallback filename when MediaStore reports a blank display name. */
internal const val DEFAULT_PHOTO_FILENAME = "photo.jpg"

/** Upper bound on gallery items listed in the photo picker. */
internal const val MAX_GALLERY_PHOTOS = 200

/** Prefix for locally queued / failed outbox rows in the thread list. */
internal const val LOCAL_MESSAGE_PREFIX = "local-"

/** Send status marker for a locally failed outbox send. */
internal const val FAIL_LOCAL_SEND_STATUS = "FAIL_LOCAL_SEND"

internal const val EXIF_ORIENTATION_NORMAL = 1
internal const val EXIF_ORIENTATION_FLIP_HORIZONTAL = 2
internal const val EXIF_ORIENTATION_ROTATE_180 = 3
internal const val EXIF_ORIENTATION_FLIP_VERTICAL = 4
internal const val EXIF_ORIENTATION_TRANSPOSE = 5
internal const val EXIF_ORIENTATION_ROTATE_90 = 6
internal const val EXIF_ORIENTATION_TRANSVERSE = 7
internal const val EXIF_ORIENTATION_ROTATE_270 = 8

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
 * Power-of-two `inSampleSize` so the decoded bitmap's longest edge does not
 * exceed [maxDimension]. Any image larger than [maxDimension] gets
 * `inSampleSize >= 2` so native full-resolution pixels are never decoded.
 */
internal fun computePhotoSampleSize(width: Int, height: Int, maxDimension: Int): Int {
    val maxDim = maxOf(width, height)
    if (maxDim <= 0 || maxDimension <= 0) return 1
    var sample = 1
    while (maxDim / sample > maxDimension) {
        sample *= 2
    }
    return sample
}

/**
 * Target dimensions bounded by [maxDimension] while preserving aspect ratio.
 * Images already within [maxDimension] are returned unchanged (never upscaled).
 */
internal fun computeBoundedDimensions(width: Int, height: Int, maxDimension: Int): Pair<Int, Int> {
    if (width <= 0 || height <= 0 || maxDimension <= 0) return 0 to 0
    val longest = maxOf(width, height)
    if (longest <= maxDimension) return width to height
    val scale = maxDimension.toDouble() / longest.toDouble()
    val targetW = (width * scale).roundToInt().coerceIn(1, maxDimension)
    val targetH = (height * scale).roundToInt().coerceIn(1, maxDimension)
    return targetW to targetH
}

/**
 * Orientation transform to bring an EXIF-tagged image upright:
 * clockwise rotation by [degrees] followed by horizontal mirror if [flipHorizontal].
 */
internal data class ExifTransform(
    val degrees: Int = 0,
    val flipHorizontal: Boolean = false,
    val swapsDimensions: Boolean = false,
) {
    val isIdentity: Boolean get() = degrees == 0 && !flipHorizontal
}

/** Maps an EXIF Orientation tag (1..8) to its upright [ExifTransform]. */
internal fun exifTransformFor(orientation: Int): ExifTransform = when (orientation) {
    EXIF_ORIENTATION_FLIP_HORIZONTAL -> ExifTransform(degrees = 0, flipHorizontal = true, swapsDimensions = false)
    EXIF_ORIENTATION_ROTATE_180 -> ExifTransform(degrees = 180, flipHorizontal = false, swapsDimensions = false)
    EXIF_ORIENTATION_FLIP_VERTICAL -> ExifTransform(degrees = 180, flipHorizontal = true, swapsDimensions = false)
    EXIF_ORIENTATION_TRANSPOSE -> ExifTransform(degrees = 90, flipHorizontal = true, swapsDimensions = true)
    EXIF_ORIENTATION_ROTATE_90 -> ExifTransform(degrees = 90, flipHorizontal = false, swapsDimensions = true)
    EXIF_ORIENTATION_TRANSVERSE -> ExifTransform(degrees = 270, flipHorizontal = true, swapsDimensions = true)
    EXIF_ORIENTATION_ROTATE_270 -> ExifTransform(degrees = 270, flipHorizontal = false, swapsDimensions = true)
    else -> ExifTransform()
}

/**
 * Streaming JPEG EXIF Orientation parser (reads only header segments up to SOS).
 * Returns an EXIF orientation value in 1..8, or [EXIF_ORIENTATION_NORMAL] when absent.
 */
internal fun parseJpegExifOrientation(input: InputStream): Int = runCatching {
    if (input.read() != 0xFF || input.read() != 0xD8) return@runCatching EXIF_ORIENTATION_NORMAL
    while (true) {
        var markerPrefix = input.read()
        while (markerPrefix != -1 && markerPrefix != 0xFF) {
            markerPrefix = input.read()
        }
        if (markerPrefix == -1) return@runCatching EXIF_ORIENTATION_NORMAL
        var marker = input.read()
        while (marker == 0xFF) {
            marker = input.read()
        }
        if (marker == -1 || marker == 0xDA || marker == 0xD9) {
            return@runCatching EXIF_ORIENTATION_NORMAL
        }
        if (marker in 0xD0..0xD7 || marker == 0x01) continue
        val lenHi = input.read()
        val lenLo = input.read()
        if (lenHi == -1 || lenLo == -1) return@runCatching EXIF_ORIENTATION_NORMAL
        val segmentLen = (lenHi shl 8) or lenLo
        if (segmentLen < 2) return@runCatching EXIF_ORIENTATION_NORMAL
        val payloadLen = segmentLen - 2
        if (marker == 0xE1 && payloadLen >= 14) {
            val payload = readExactBytes(input, payloadLen) ?: return@runCatching EXIF_ORIENTATION_NORMAL
            val orientation = parseExifApp1Orientation(payload)
            if (orientation != null) return@runCatching orientation
        } else {
            if (!skipExactBytes(input, payloadLen.toLong())) {
                return@runCatching EXIF_ORIENTATION_NORMAL
            }
        }
    }
    EXIF_ORIENTATION_NORMAL
}.getOrDefault(EXIF_ORIENTATION_NORMAL)

private fun parseExifApp1Orientation(payload: ByteArray): Int? {
    if (payload.size < 14) return null
    if (payload[0] != 'E'.code.toByte() || payload[1] != 'x'.code.toByte() ||
        payload[2] != 'i'.code.toByte() || payload[3] != 'f'.code.toByte() ||
        payload[4] != 0.toByte() || payload[5] != 0.toByte()
    ) {
        return null
    }
    val tiff = 6
    val littleEndian = when {
        payload[tiff] == 'I'.code.toByte() && payload[tiff + 1] == 'I'.code.toByte() -> true
        payload[tiff] == 'M'.code.toByte() && payload[tiff + 1] == 'M'.code.toByte() -> false
        else -> return null
    }
    fun u16(off: Int): Int {
        val b0 = payload[off].toInt() and 0xFF
        val b1 = payload[off + 1].toInt() and 0xFF
        return if (littleEndian) b0 or (b1 shl 8) else (b0 shl 8) or b1
    }
    fun u32(off: Int): Long {
        val b0 = (payload[off].toInt() and 0xFF).toLong()
        val b1 = (payload[off + 1].toInt() and 0xFF).toLong()
        val b2 = (payload[off + 2].toInt() and 0xFF).toLong()
        val b3 = (payload[off + 3].toInt() and 0xFF).toLong()
        return if (littleEndian) {
            b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        } else {
            (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }
    }
    if (u16(tiff + 2) != 0x002A) return null
    val ifdOffset = u32(tiff + 4)
    if (ifdOffset < 8 || tiff + ifdOffset + 2 > payload.size) return null
    val ifd = (tiff + ifdOffset).toInt()
    val entryCount = u16(ifd)
    for (i in 0 until entryCount) {
        val entry = ifd + 2 + i * 12
        if (entry + 12 > payload.size) break
        val tag = u16(entry)
        if (tag == 0x0112) {
            val type = u16(entry + 2)
            val count = u32(entry + 4)
            if (type == 3 && count >= 1L) {
                val value = u16(entry + 8)
                if (value in 1..8) return value
            }
            return null
        }
    }
    return null
}

private fun readExactBytes(input: InputStream, count: Int): ByteArray? {
    val buffer = ByteArray(count)
    var readTotal = 0
    while (readTotal < count) {
        val n = input.read(buffer, readTotal, count - readTotal)
        if (n <= 0) return null
        readTotal += n
    }
    return buffer
}

private fun skipExactBytes(input: InputStream, count: Long): Boolean {
    var remaining = count
    val scratch = ByteArray(1024)
    while (remaining > 0L) {
        val skipped = input.skip(remaining)
        if (skipped > 0L) {
            remaining -= skipped
        } else {
            val toRead = minOf(remaining, scratch.size.toLong()).toInt()
            val n = input.read(scratch, 0, toRead)
            if (n <= 0) return false
            remaining -= n
        }
    }
    return true
}

/** Compressed JPEG bytes together with their upright pixel dimensions. */
internal data class EncodedPhoto(
    val bytes: ByteArray,
    val width: Int,
    val height: Int,
)

/** Codec abstraction for stream-based downsampled decode, EXIF transform, and JPEG encode. */
internal interface PhotoCodec<B> {
    fun readOrientation(input: InputStream): Int
    fun decodeBounds(input: InputStream): Pair<Int, Int>?
    fun decodeDownsampled(input: InputStream, inSampleSize: Int): B?
    fun dimensionsOf(bitmap: B): Pair<Int, Int>
    fun transformAndCompress(
        bitmap: B,
        targetWidth: Int,
        targetHeight: Int,
        transform: ExifTransform,
        quality: Int,
    ): EncodedPhoto?
}

/**
 * Streams a photo through three lightweight passes (EXIF orientation, bounds-only
 * header decode, and `inSampleSize`-downsampled decode) without ever buffering
 * the full-resolution source image into a ByteArray or decoding native camera pixels.
 */
internal suspend fun <B> encodePhotoFromStreams(
    fileName: String?,
    maxDimension: Int = MatrixRepository.SENT_PHOTO_MAX_DIMENSION,
    quality: Int = MatrixRepository.SENT_PHOTO_JPEG_QUALITY,
    codec: PhotoCodec<B>,
    openStream: suspend (block: (InputStream) -> Any?) -> Any?,
): MatrixRepository.PhotoPayload? {
    @Suppress("UNCHECKED_CAST")
    val orientation = (openStream { input -> codec.readOrientation(input) } as? Int)
        ?: EXIF_ORIENTATION_NORMAL
    @Suppress("UNCHECKED_CAST")
    val bounds = openStream { input -> codec.decodeBounds(input) } as? Pair<Int, Int>
        ?: return null
    val (srcWidth, srcHeight) = bounds
    if (srcWidth <= 0 || srcHeight <= 0) return null

    val sampleSize = computePhotoSampleSize(srcWidth, srcHeight, maxDimension)
    @Suppress("UNCHECKED_CAST")
    val decoded = openStream { input -> codec.decodeDownsampled(input, sampleSize) } as? B
        ?: return null
    val (decodedW, decodedH) = codec.dimensionsOf(decoded)
    val (targetW, targetH) = computeBoundedDimensions(decodedW, decodedH, maxDimension)
    if (targetW <= 0 || targetH <= 0) return null

    val transform = exifTransformFor(orientation)
    val encoded = codec.transformAndCompress(
        bitmap = decoded,
        targetWidth = targetW,
        targetHeight = targetH,
        transform = transform,
        quality = quality,
    ) ?: return null
    if (encoded.bytes.isEmpty() || encoded.width <= 0 || encoded.height <= 0) return null

    return MatrixRepository.PhotoPayload(
        jpeg = encoded.bytes,
        fileName = normalizePhotoFileName(fileName),
        mimeType = SENT_PHOTO_MIME_TYPE,
        width = encoded.width,
        height = encoded.height,
    )
}

/** Android production codec using [ExifInterface], [BitmapFactory], and [Matrix]. */
internal object AndroidPhotoCodec : PhotoCodec<Bitmap> {
    override fun readOrientation(input: InputStream): Int = runCatching {
        ExifInterface(input).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
        )
    }.getOrDefault(EXIF_ORIENTATION_NORMAL)

    override fun decodeBounds(input: InputStream): Pair<Int, Int>? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeStream(input, null, options)
        return if (options.outWidth > 0 && options.outHeight > 0) {
            options.outWidth to options.outHeight
        } else {
            null
        }
    }

    override fun decodeDownsampled(input: InputStream, inSampleSize: Int): Bitmap? {
        val options = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize.coerceAtLeast(1)
        }
        return BitmapFactory.decodeStream(input, null, options)
    }

    override fun dimensionsOf(bitmap: Bitmap): Pair<Int, Int> = bitmap.width to bitmap.height

    override fun transformAndCompress(
        bitmap: Bitmap,
        targetWidth: Int,
        targetHeight: Int,
        transform: ExifTransform,
        quality: Int,
    ): EncodedPhoto? {
        var transformed: Bitmap? = null
        return try {
            val needsScale = bitmap.width != targetWidth || bitmap.height != targetHeight
            val toEncode = if (needsScale || !transform.isIdentity) {
                val matrix = Matrix().apply {
                    if (needsScale) {
                        postScale(
                            targetWidth.toFloat() / bitmap.width.toFloat(),
                            targetHeight.toFloat() / bitmap.height.toFloat(),
                        )
                    }
                    if (transform.degrees != 0) {
                        postRotate(transform.degrees.toFloat())
                    }
                    if (transform.flipHorizontal) {
                        postScale(-1f, 1f)
                    }
                }
                Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                    .also { transformed = it }
            } else {
                bitmap
            }
            val output = ByteArrayOutputStream()
            if (!toEncode.compress(Bitmap.CompressFormat.JPEG, quality, output)) return null
            val bytes = output.toByteArray()
            if (bytes.isEmpty()) return null
            EncodedPhoto(bytes = bytes, width = toEncode.width, height = toEncode.height)
        } finally {
            transformed?.let { if (it !== bitmap && !it.isRecycled) it.recycle() }
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }
}

/** True when [messageId] represents a local pending or failed outbox row. */
internal fun isLocalMessageId(messageId: String): Boolean =
    messageId.startsWith(LOCAL_MESSAGE_PREFIX) && messageId.length > LOCAL_MESSAGE_PREFIX.length

/** Extracts the outbox transaction id from a `local-…` message id, or null for real events. */
internal fun localTransactionId(messageId: String): String? =
    if (isLocalMessageId(messageId)) messageId.removePrefix(LOCAL_MESSAGE_PREFIX) else null

/** Tap resolution on an image row whose decoded bitmap is not yet available. */
internal enum class MissingImageTapAction {
    /** Failed local outbox photo: tap retries the outbox send. */
    ResendLocal,

    /** Sent/received photo with missing media bytes: tap opens the viewer,
     *  which fetches the bytes and shows "loading" meanwhile. */
    RefetchMedia,

    /** In-flight local photo or bytes already present: no tap action on fallback text. */
    None,
}

/** Determines whether tapping a fallback image filename should resend, refetch media, or no-op. */
internal fun resolveMissingImageTapAction(
    messageId: String,
    sendStatus: String?,
    hasBytes: Boolean,
): MissingImageTapAction {
    val isLocal = isLocalMessageId(messageId)
    if (isLocal && sendStatus == FAIL_LOCAL_SEND_STATUS) return MissingImageTapAction.ResendLocal
    if (isLocal || hasBytes) return MissingImageTapAction.None
    return MissingImageTapAction.RefetchMedia
}

/** Action entries displayed by the long-press context menu. */
internal enum class ContextMenuAction(val label: String) {
    EDIT("EDIT"),
    COPY("COPY"),
    UNSEND("UNSEND"),
    DISCARD("DISCARD"),
    LIKE("LIKE"),
    REPLY("REPLY"),
    REACT("REACT"),
    EDIT_REACTION("EDIT REACTION"),
    REMOVE_REACTION("REMOVE REACTION"),
}

private val MEDIA_TYPES = setOf("image", "video", "audio")

/**
 * Pure list of context-menu actions for a long-pressed message row.
 *
 * Local pending/failed rows (`local-…`) offer DISCARD (and COPY for non-blank text),
 * never UNSEND or EDIT. Already-sent own rows keep EDIT / COPY / UNSEND and never DISCARD.
 */
internal fun resolveContextMenuActions(
    messageId: String,
    isMine: Boolean,
    contentType: String,
    copyText: String,
    canEdit: Boolean,
    canUnsend: Boolean,
    reactionsOn: Boolean,
    ownReaction: String?,
    canReply: Boolean = true,
): List<ContextMenuAction> = buildList {
    val isLocal = isLocalMessageId(messageId)
    val copyable = copyText.isNotBlank() && contentType !in MEDIA_TYPES
    when {
        isLocal -> {
            if (copyable) add(ContextMenuAction.COPY)
            add(ContextMenuAction.DISCARD)
        }
        isMine -> {
            if (canEdit) add(ContextMenuAction.EDIT)
            if (copyable) add(ContextMenuAction.COPY)
            if (canUnsend) add(ContextMenuAction.UNSEND)
        }
        else -> {
            if (reactionsOn && ownReaction == null) {
                add(ContextMenuAction.LIKE)
            }
            if (canReply) add(ContextMenuAction.REPLY)
            if (reactionsOn) {
                if (ownReaction == null) {
                    add(ContextMenuAction.REACT)
                } else {
                    add(ContextMenuAction.EDIT_REACTION)
                    add(ContextMenuAction.REMOVE_REACTION)
                }
            }
            if (copyable) add(ContextMenuAction.COPY)
        }
    }
}
