package com.fenleon.chats

import com.fenleon.chats.server.MatrixRepository
import com.thelightphone.sdk.LightMedia
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.DeflaterOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhotoAttachmentTest {

    @Test
    fun normalizePhotoFileNamePreservesJpegAndRewritesOtherExtensions() {
        assertEquals("IMG_001.jpg", normalizePhotoFileName("IMG_001.jpg"))
        assertEquals("IMG_002.JPEG", normalizePhotoFileName("IMG_002.JPEG"))
        assertEquals("screenshot.jpg", normalizePhotoFileName("screenshot.png"))
        assertEquals("animated.jpg", normalizePhotoFileName("animated.webp"))
        assertEquals("my.vacation.photo.jpg", normalizePhotoFileName("my.vacation.photo.heic"))
        assertEquals("image 42.jpg", normalizePhotoFileName("image 42"))
        assertEquals("photo.jpg", normalizePhotoFileName(""))
        assertEquals("photo.jpg", normalizePhotoFileName("   "))
        assertEquals("photo.jpg", normalizePhotoFileName(null))
        assertEquals("trimmed.jpg", normalizePhotoFileName("  trimmed.png  "))
    }

    @Test
    fun mapGalleryItemsDeduplicatesNormalizesBlankNamesAndCapsLimit() {
        val input = listOf(
            LightMedia.Item.Image(id = 10L, name = "first.jpg", sizeBytes = 1024L),
            LightMedia.Item.Image(id = 10L, name = "duplicate.jpg", sizeBytes = 1024L),
            LightMedia.Item.Image(id = 20L, name = "   ", sizeBytes = 512L),
            LightMedia.Item.Image(id = 30L, name = "  third.png ", sizeBytes = 0L),
            LightMedia.Item.Image(id = 40L, name = "fourth.jpg", sizeBytes = 2048L),
        )

        val mapped = mapGalleryItems(input, maxCount = 3)
        assertEquals(3, mapped.size)
        assertEquals(LightMedia.Item.Image(10L, "first.jpg", 1024L), mapped[0])
        assertEquals(LightMedia.Item.Image(20L, "Photo 20", 512L), mapped[1])
        assertEquals(LightMedia.Item.Image(30L, "third.png", 0L), mapped[2])
        assertEquals(emptyList(), mapGalleryItems(input, maxCount = 0))
    }

    @Test
    fun computePhotoSampleSizeAndBoundedDimensionsRespectBudgetWithoutUpscaling() {
        val maxDim = MatrixRepository.SENT_PHOTO_MAX_DIMENSION // 2048
        assertEquals(1, computePhotoSampleSize(120, 80, maxDim))
        assertEquals(1, computePhotoSampleSize(maxDim, maxDim, maxDim))
        assertEquals(2, computePhotoSampleSize(maxDim + 1, 1000, maxDim))
        assertEquals(2, computePhotoSampleSize(4032, 3024, maxDim))
        assertEquals(2, computePhotoSampleSize(maxDim * 2, 1000, maxDim))
        assertEquals(4, computePhotoSampleSize(1000, maxDim * 4, maxDim))
        assertEquals(1, computePhotoSampleSize(0, 0, maxDim))
        assertEquals(1, computePhotoSampleSize(4096, 3072, 0))

        assertEquals(120 to 80, computeBoundedDimensions(120, 80, maxDim))
        assertEquals(2048 to 1536, computeBoundedDimensions(2048, 1536, maxDim))
        assertEquals(2048 to 1365, computeBoundedDimensions(3000, 2000, maxDim))
        assertEquals(1365 to 2048, computeBoundedDimensions(2000, 3000, maxDim))
        assertEquals(0 to 0, computeBoundedDimensions(0, 100, maxDim))
    }

    @Test
    fun encodePhotoFromStreamsDownsamplesLargeImageAndProducesSmallerBoundedJpeg() = runBlocking {
        // 4096x3072 camera-scale image: must decode with inSampleSize=2 (never native 4096x3072).
        val largeStream = buildTestJpeg(width = 4096, height = 3072, orientation = EXIF_ORIENTATION_NORMAL)
        val rawRgbSize = 4096 * 3072 * 3
        val codec = SyntheticPhotoCodec()

        val payload = encodePhotoFromStreams(
            fileName = "IMG_CAMERA.png",
            maxDimension = MatrixRepository.SENT_PHOTO_MAX_DIMENSION,
            quality = MatrixRepository.SENT_PHOTO_JPEG_QUALITY,
            codec = codec,
        ) { block ->
            ByteArrayInputStream(largeStream).use(block)
        }

        assertNotNull(payload)
        assertEquals(2, codec.lastSampleSize, "4096x3072 must decode with inSampleSize=2, not native res")
        assertEquals("IMG_CAMERA.jpg", payload.fileName)
        assertEquals(SENT_PHOTO_MIME_TYPE, payload.mimeType)
        assertTrue(payload.width <= MatrixRepository.SENT_PHOTO_MAX_DIMENSION)
        assertTrue(payload.height <= MatrixRepository.SENT_PHOTO_MAX_DIMENSION)
        assertEquals(2048, payload.width)
        assertEquals(1536, payload.height)
        assertTrue(
            payload.jpeg.size < rawRgbSize / 100,
            "Encoded JPEG (${payload.jpeg.size} B) must be much smaller than raw image ($rawRgbSize B)",
        )
    }

    @Test
    fun encodePhotoFromStreamsDoesNotUpscaleTinyImage() = runBlocking {
        val tinyStream = buildTestJpeg(width = 120, height = 80, orientation = EXIF_ORIENTATION_NORMAL)
        val codec = SyntheticPhotoCodec()

        val payload = encodePhotoFromStreams(
            fileName = "tiny.jpg",
            maxDimension = MatrixRepository.SENT_PHOTO_MAX_DIMENSION,
            quality = MatrixRepository.SENT_PHOTO_JPEG_QUALITY,
            codec = codec,
        ) { block ->
            ByteArrayInputStream(tinyStream).use(block)
        }

        assertNotNull(payload)
        assertEquals(1, codec.lastSampleSize)
        assertEquals(120, payload.width)
        assertEquals(80, payload.height)
    }

    @Test
    fun encodePhotoFromStreamsReturnsNullOnUnreadableStream() = runBlocking {
        val codec = SyntheticPhotoCodec()
        val payload = encodePhotoFromStreams(
            fileName = "corrupt.jpg",
            codec = codec,
        ) { block ->
            ByteArrayInputStream(byteArrayOf(0x00, 0x01, 0x02)).use(block)
        }
        assertNull(payload)
    }

    @Test
    fun exifOrientationParsesApp1TagsAndTransformsRotatedPhotoUpright() = runBlocking {
        // 40x20 marker image: pixel (0, 0) in top-left quadrant is RED (1); rest is BLUE (0).
        // Orientation 6 (90 deg CW, little-endian EXIF): 40x20 -> 20x40, red moves to top-right.
        val jpeg90 = buildTestJpeg(width = 40, height = 20, orientation = EXIF_ORIENTATION_ROTATE_90, littleEndian = true)
        assertEquals(EXIF_ORIENTATION_ROTATE_90, parseJpegExifOrientation(ByteArrayInputStream(jpeg90)))
        val codec90 = SyntheticPhotoCodec()
        val out90 = encodePhotoFromStreams("portrait.jpg", codec = codec90) { block ->
            ByteArrayInputStream(jpeg90).use(block)
        }
        assertNotNull(out90)
        assertEquals(20, out90.width)
        assertEquals(40, out90.height)
        val r90 = assertNotNull(codec90.lastOutputRaster)
        assertEquals(RED_PIXEL, r90.pixelAt(19, 0), "Top-right should hold top-left marker after 90 CW")
        assertEquals(BLUE_PIXEL, r90.pixelAt(0, 0), "Top-left should be blue after 90 CW")

        // Orientation 8 (270 deg CW, big-endian EXIF): 40x20 -> 20x40, red moves to bottom-left.
        val jpeg270 = buildTestJpeg(width = 40, height = 20, orientation = EXIF_ORIENTATION_ROTATE_270, littleEndian = false)
        assertEquals(EXIF_ORIENTATION_ROTATE_270, parseJpegExifOrientation(ByteArrayInputStream(jpeg270)))
        val codec270 = SyntheticPhotoCodec()
        val out270 = encodePhotoFromStreams("portrait2.jpg", codec = codec270) { block ->
            ByteArrayInputStream(jpeg270).use(block)
        }
        assertNotNull(out270)
        assertEquals(20, out270.width)
        assertEquals(40, out270.height)
        val r270 = assertNotNull(codec270.lastOutputRaster)
        assertEquals(RED_PIXEL, r270.pixelAt(0, 39), "Bottom-left should hold top-left marker after 270 CW")
        assertEquals(BLUE_PIXEL, r270.pixelAt(0, 0), "Top-left should be blue after 270 CW")

        // Orientation 3 (180 deg): 40x20 -> 40x20, red moves to bottom-right.
        val jpeg180 = buildTestJpeg(width = 40, height = 20, orientation = EXIF_ORIENTATION_ROTATE_180, littleEndian = true)
        assertEquals(EXIF_ORIENTATION_ROTATE_180, parseJpegExifOrientation(ByteArrayInputStream(jpeg180)))
        val codec180 = SyntheticPhotoCodec()
        val out180 = encodePhotoFromStreams("upside.jpg", codec = codec180) { block ->
            ByteArrayInputStream(jpeg180).use(block)
        }
        assertNotNull(out180)
        assertEquals(40, out180.width)
        assertEquals(20, out180.height)
        val r180 = assertNotNull(codec180.lastOutputRaster)
        assertEquals(RED_PIXEL, r180.pixelAt(39, 19), "Bottom-right should hold top-left marker after 180")
        assertEquals(BLUE_PIXEL, r180.pixelAt(0, 0), "Top-left should be blue after 180")

        // Orientation 2 (flip horizontal): 40x20 -> 40x20, red moves to top-right.
        val jpegFlipH = buildTestJpeg(width = 40, height = 20, orientation = EXIF_ORIENTATION_FLIP_HORIZONTAL)
        assertEquals(EXIF_ORIENTATION_FLIP_HORIZONTAL, parseJpegExifOrientation(ByteArrayInputStream(jpegFlipH)))
        val codecFlipH = SyntheticPhotoCodec()
        val outFlipH = encodePhotoFromStreams("mirror.jpg", codec = codecFlipH) { block ->
            ByteArrayInputStream(jpegFlipH).use(block)
        }
        assertNotNull(outFlipH)
        assertEquals(40, outFlipH.width)
        assertEquals(20, outFlipH.height)
        val rFlipH = assertNotNull(codecFlipH.lastOutputRaster)
        assertEquals(RED_PIXEL, rFlipH.pixelAt(39, 0))
        assertEquals(BLUE_PIXEL, rFlipH.pixelAt(0, 0))

        // Verify all 8 EXIF orientation mappings.
        assertEquals(ExifTransform(0, false, false), exifTransformFor(EXIF_ORIENTATION_NORMAL))
        assertEquals(ExifTransform(0, true, false), exifTransformFor(EXIF_ORIENTATION_FLIP_HORIZONTAL))
        assertEquals(ExifTransform(180, false, false), exifTransformFor(EXIF_ORIENTATION_ROTATE_180))
        assertEquals(ExifTransform(180, true, false), exifTransformFor(EXIF_ORIENTATION_FLIP_VERTICAL))
        assertEquals(ExifTransform(90, true, true), exifTransformFor(EXIF_ORIENTATION_TRANSPOSE))
        assertEquals(ExifTransform(90, false, true), exifTransformFor(EXIF_ORIENTATION_ROTATE_90))
        assertEquals(ExifTransform(270, true, true), exifTransformFor(EXIF_ORIENTATION_TRANSVERSE))
        assertEquals(ExifTransform(270, false, true), exifTransformFor(EXIF_ORIENTATION_ROTATE_270))
    }

    @Test
    fun resolvePhotoPermissionPreventsPromptLoopOnDenial() {
        assertEquals(
            PhotoPermissionState.Granted,
            resolvePhotoPermission(granted = true, canLaunchPrompt = false, fromPromptReturn = false),
        )
        assertEquals(
            PhotoPermissionState.Requesting,
            resolvePhotoPermission(granted = false, canLaunchPrompt = true, fromPromptReturn = false),
        )
        assertEquals(
            PhotoPermissionState.Denied,
            resolvePhotoPermission(granted = false, canLaunchPrompt = true, fromPromptReturn = true),
        )
        assertEquals(
            PhotoPermissionState.Denied,
            resolvePhotoPermission(granted = false, canLaunchPrompt = false, fromPromptReturn = false),
        )
        assertEquals(
            PhotoPermissionState.Granted,
            resolvePhotoPermission(granted = true, canLaunchPrompt = true, fromPromptReturn = true),
        )
    }

    @Test
    fun localRowsOfferDiscardNeverUnsendAndSentRowsKeepUnsend() {
        assertTrue(isLocalMessageId("local-txn42"))
        assertEquals("txn42", localTransactionId("local-txn42"))
        assertFalse(isLocalMessageId("local-"))
        assertNull(localTransactionId("local-"))
        assertFalse(isLocalMessageId("\$realEvent"))
        assertNull(localTransactionId("\$realEvent"))

        // Local pending or failed photo row: DISCARD only (no UNSEND, no EDIT, no COPY).
        val localPhotoActions = resolveContextMenuActions(
            messageId = "local-txn-photo",
            isMine = true,
            contentType = "image",
            copyText = "sunset.jpg",
            canEdit = true,
            canUnsend = true,
            reactionsOn = true,
            ownReaction = null,
        )
        assertEquals(listOf(ContextMenuAction.DISCARD), localPhotoActions)

        // Local failed text row: COPY + DISCARD, never UNSEND or EDIT.
        val localTextActions = resolveContextMenuActions(
            messageId = "local-txn-text",
            isMine = true,
            contentType = "text",
            copyText = "hello there",
            canEdit = true,
            canUnsend = true,
            reactionsOn = true,
            ownReaction = null,
        )
        assertEquals(listOf(ContextMenuAction.COPY, ContextMenuAction.DISCARD), localTextActions)

        // Already-sent own photo row: UNSEND only, never DISCARD.
        val sentPhotoActions = resolveContextMenuActions(
            messageId = "\$event123",
            isMine = true,
            contentType = "image",
            copyText = "[Photo]",
            canEdit = false,
            canUnsend = true,
            reactionsOn = true,
            ownReaction = null,
        )
        assertEquals(listOf(ContextMenuAction.UNSEND), sentPhotoActions)

        // Already-sent own text row: EDIT, COPY, UNSEND, never DISCARD.
        val sentTextActions = resolveContextMenuActions(
            messageId = "\$event456",
            isMine = true,
            contentType = "text",
            copyText = "sent text",
            canEdit = true,
            canUnsend = true,
            reactionsOn = true,
            ownReaction = null,
        )
        assertEquals(
            listOf(ContextMenuAction.EDIT, ContextMenuAction.COPY, ContextMenuAction.UNSEND),
            sentTextActions,
        )
    }

    @Test
    fun readOnlyRoomDropsReplyButKeepsReactions() {
        assertEquals(
            listOf(ContextMenuAction.LIKE, ContextMenuAction.REACT, ContextMenuAction.COPY),
            resolveContextMenuActions(
                messageId = "\$event789",
                isMine = false,
                contentType = "text",
                copyText = "hi",
                canEdit = false,
                canUnsend = false,
                reactionsOn = true,
                ownReaction = null,
                canReply = false,
            ),
        )
    }

    @Test
    fun missingImageTapResendsFailedLocalPhotoAndRefetchesSentPhoto() {
        // Failed local photo: resend wins over media refetch.
        assertEquals(
            MissingImageTapAction.ResendLocal,
            resolveMissingImageTapAction(
                messageId = "local-txn99",
                sendStatus = FAIL_LOCAL_SEND_STATUS,
                hasBytes = false,
            ),
        )
        // In-flight local photo (still uploading): neither resend nor useless refetch.
        assertEquals(
            MissingImageTapAction.None,
            resolveMissingImageTapAction(
                messageId = "local-txn99",
                sendStatus = null,
                hasBytes = false,
            ),
        )
        // Non-local photo whose media bytes are missing: tap retries media fetch.
        assertEquals(
            MissingImageTapAction.RefetchMedia,
            resolveMissingImageTapAction(
                messageId = "\$evt77",
                sendStatus = null,
                hasBytes = false,
            ),
        )
        // Non-local photo with bytes already loaded: no fallback refetch needed.
        assertEquals(
            MissingImageTapAction.None,
            resolveMissingImageTapAction(
                messageId = "\$evt77",
                sendStatus = null,
                hasBytes = true,
            ),
        )
    }

    // --- Pure-JVM synthetic JPEG + EXIF test harness ------------------------

    private data class TestRaster(val width: Int, val height: Int, val pixels: ByteArray) {
        fun pixelAt(x: Int, y: Int): Byte = pixels[y * width + x]
    }

    private inner class SyntheticPhotoCodec : PhotoCodec<TestRaster> {
        var lastSampleSize: Int = 0
            private set
        var lastOutputRaster: TestRaster? = null
            private set

        override fun readOrientation(input: InputStream): Int =
            parseJpegExifOrientation(input)

        override fun decodeBounds(input: InputStream): Pair<Int, Int>? =
            parseJpegSof0Dimensions(input)

        override fun decodeDownsampled(input: InputStream, inSampleSize: Int): TestRaster? {
            lastSampleSize = inSampleSize
            val (srcW, srcH) = parseJpegSof0Dimensions(input) ?: return null
            val w = (srcW / inSampleSize).coerceAtLeast(1)
            val h = (srcH / inSampleSize).coerceAtLeast(1)
            // Build marker raster at downsampled dimensions (top-left quadrant = RED_PIXEL).
            val pixels = ByteArray(w * h) { BLUE_PIXEL }
            for (y in 0 until (h / 4).coerceAtLeast(1)) {
                for (x in 0 until (w / 4).coerceAtLeast(1)) {
                    pixels[y * w + x] = RED_PIXEL
                }
            }
            return TestRaster(w, h, pixels)
        }

        override fun dimensionsOf(bitmap: TestRaster): Pair<Int, Int> =
            bitmap.width to bitmap.height

        override fun transformAndCompress(
            bitmap: TestRaster,
            targetWidth: Int,
            targetHeight: Int,
            transform: ExifTransform,
            quality: Int,
        ): EncodedPhoto {
            // Scale nearest-neighbor to bounded target dimensions if needed.
            val sized = if (bitmap.width != targetWidth || bitmap.height != targetHeight) {
                val dst = ByteArray(targetWidth * targetHeight)
                for (y in 0 until targetHeight) {
                    val sy = (y * bitmap.height) / targetHeight
                    for (x in 0 until targetWidth) {
                        val sx = (x * bitmap.width) / targetWidth
                        dst[y * targetWidth + x] = bitmap.pixelAt(sx, sy)
                    }
                }
                TestRaster(targetWidth, targetHeight, dst)
            } else {
                bitmap
            }
            // Apply EXIF rotation (CW) followed by optional horizontal flip.
            val oriented = applyExifTransform(sized, transform)
            lastOutputRaster = oriented
            // Compress output raster into a compact synthetic JPEG stream.
            val compressed = ByteArrayOutputStream().apply {
                DeflaterOutputStream(this).use { it.write(oriented.pixels) }
            }.toByteArray()
            val outBytes = buildTestJpeg(
                width = oriented.width,
                height = oriented.height,
                orientation = null,
                scanBody = compressed,
            )
            return EncodedPhoto(bytes = outBytes, width = oriented.width, height = oriented.height)
        }
    }

    private fun applyExifTransform(src: TestRaster, transform: ExifTransform): TestRaster {
        val w = src.width
        val h = src.height
        val rotatedW = if (transform.swapsDimensions) h else w
        val rotatedH = if (transform.swapsDimensions) w else h
        val out = ByteArray(rotatedW * rotatedH)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val (rx, ry) = when (transform.degrees) {
                    90 -> (h - 1 - y) to x
                    180 -> (w - 1 - x) to (h - 1 - y)
                    270 -> y to (w - 1 - x)
                    else -> x to y
                }
                val fx = if (transform.flipHorizontal) (rotatedW - 1 - rx) else rx
                out[ry * rotatedW + fx] = src.pixelAt(x, y)
            }
        }
        return TestRaster(rotatedW, rotatedH, out)
    }

    /** Builds a valid JPEG-framed stream with optional APP1 Exif Orientation + SOF0 dimensions. */
    private fun buildTestJpeg(
        width: Int,
        height: Int,
        orientation: Int?,
        littleEndian: Boolean = true,
        scanBody: ByteArray = byteArrayOf(0x00),
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0xFF); out.write(0xD8) // SOI
        if (orientation != null) {
            val app1 = buildExifApp1(orientation, littleEndian)
            val segLen = app1.size + 2
            out.write(0xFF); out.write(0xE1)
            out.write((segLen shr 8) and 0xFF); out.write(segLen and 0xFF)
            out.write(app1)
        }
        // SOF0 segment carrying precision (8), height (u16), width (u16), components (3).
        out.write(0xFF); out.write(0xC0)
        out.write(0x00); out.write(0x0B) // length = 11
        out.write(0x08) // precision
        out.write((height shr 8) and 0xFF); out.write(height and 0xFF)
        out.write((width shr 8) and 0xFF); out.write(width and 0xFF)
        out.write(0x03) // 3 components
        out.write(0x01); out.write(0x11); out.write(0x00)
        // SOS + scan body + EOI
        out.write(0xFF); out.write(0xDA)
        out.write(0x00); out.write(0x02)
        out.write(scanBody)
        out.write(0xFF); out.write(0xD9)
        return out.toByteArray()
    }

    private fun buildExifApp1(orientation: Int, littleEndian: Boolean): ByteArray {
        val tiff = ByteArrayOutputStream()
        fun writeU16(v: Int) {
            if (littleEndian) {
                tiff.write(v and 0xFF); tiff.write((v shr 8) and 0xFF)
            } else {
                tiff.write((v shr 8) and 0xFF); tiff.write(v and 0xFF)
            }
        }
        fun writeU32(v: Int) {
            if (littleEndian) {
                tiff.write(v and 0xFF); tiff.write((v shr 8) and 0xFF)
                tiff.write((v shr 16) and 0xFF); tiff.write((v shr 24) and 0xFF)
            } else {
                tiff.write((v shr 24) and 0xFF); tiff.write((v shr 16) and 0xFF)
                tiff.write((v shr 8) and 0xFF); tiff.write(v and 0xFF)
            }
        }
        if (littleEndian) {
            tiff.write('I'.code); tiff.write('I'.code)
        } else {
            tiff.write('M'.code); tiff.write('M'.code)
        }
        writeU16(0x002A)
        writeU32(8)
        // 2 IFD0 entries: an unrelated tag before 0x0112 (Orientation) to verify scanning.
        writeU16(2)
        writeU16(0x0100); writeU16(3); writeU32(1); writeU16(40); writeU16(0)
        writeU16(0x0112); writeU16(3); writeU32(1); writeU16(orientation); writeU16(0)
        writeU32(0)

        return ByteArrayOutputStream().apply {
            write("Exif\u0000\u0000".toByteArray(Charsets.US_ASCII))
            write(tiff.toByteArray())
        }.toByteArray()
    }

    /** Parses width and height from a JPEG SOF0/SOF2 marker segment. */
    private fun parseJpegSof0Dimensions(input: InputStream): Pair<Int, Int>? {
        if (input.read() != 0xFF || input.read() != 0xD8) return null
        while (true) {
            var prefix = input.read()
            while (prefix != -1 && prefix != 0xFF) prefix = input.read()
            if (prefix == -1) return null
            var marker = input.read()
            while (marker == 0xFF) marker = input.read()
            if (marker == -1 || marker == 0xDA || marker == 0xD9) return null
            val hi = input.read()
            val lo = input.read()
            if (hi == -1 || lo == -1) return null
            val len = ((hi shl 8) or lo) - 2
            if (len < 0) return null
            if (marker == 0xC0 || marker == 0xC2) {
                if (len < 5) return null
                input.read() // precision
                val h = (input.read() shl 8) or input.read()
                val w = (input.read() shl 8) or input.read()
                return w to h
            } else {
                var remaining = len
                while (remaining > 0) {
                    val skipped = input.skip(remaining.toLong()).toInt()
                    if (skipped > 0) remaining -= skipped
                    else {
                        if (input.read() == -1) return null
                        remaining--
                    }
                }
            }
        }
    }

    private companion object {
        const val BLUE_PIXEL: Byte = 0
        const val RED_PIXEL: Byte = 1
    }
}
